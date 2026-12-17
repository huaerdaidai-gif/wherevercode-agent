package wherevercode.agent.core.agent

import kotlinx.coroutines.runBlocking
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
 * WhereverCode 频道消息流（P3，2026-11-11）：WS 推送为主，轮询只作断线兜底。
 *
 * 规则（maintainer 19:43、21:01 两次定过：不搞过时的技术，轮询不留作主路径）：
 * - 正常时：先拉一页最新消息，再起 WS；新消息由服务端推过来，
 *   [onMessages] 在工作线程回调，调用方自己切 UI 线程。
 * - WS 一断：状态切 POLLING，每 15 秒轮询一次（after_id = 已见的
 *   最新一条，断档的消息靠游标捡回来——与 example-agent 回复游标修复
 *   同款思路），45 秒后重新连 WS；连上立刻回 LIVE。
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
    private val liveCatchUpIntervalMs: Long = LIVE_CATCH_UP_INTERVAL_MS,
    private val staleSocketTimeoutMs: Long = STALE_SOCKET_TIMEOUT_MS,
    private val onTyping: (ChannelTypingEvent) -> Unit = {},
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
    private var catchUpWorker: Thread? = null

    @Volatile
    private var currentWs: WsConnection? = null

    private val seenIds = LinkedHashSet<String>()
    private var lastSeenId: String? = null

    @Volatile
    private var lastWsFrameAtMs: Long = 0L

    fun start() {
        if (running) return
        running = true
        setState(ChannelConnectionState.CONNECTING, null)
        worker = Thread({ loop() }, "channel-feed-$channelId").also {
            it.isDaemon = true
            it.start()
        }
        catchUpWorker = Thread({ catchUpLoop() }, "channel-feed-catch-up-$channelId").also {
            it.isDaemon = true
            it.start()
        }
    }

    fun stop() {
        running = false
        currentWs?.close()
        worker?.interrupt()
        catchUpWorker?.interrupt()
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
            lastWsFrameAtMs = System.currentTimeMillis()
            try {
                ws.run(::onWsText) // 阻塞直到关闭/出错/本地 close
            } catch (e: Exception) {
                lastError = (e.message ?: e.javaClass.simpleName).take(200)
            } finally {
                currentWs = null
            }
            if (!running) break
            setState(ChannelConnectionState.POLLING, lastError)
            pollFallback()
        }
        setState(ChannelConnectionState.STOPPED, null)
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

    /**
     * LIVE 态兜底：WS 推送仍是主路径；这里只做短周期补读，防止半开套接字、
     * 订阅进程漂移或推送帧丢失时，新帖一直等到断线后的 15 秒/45 秒重连节奏。
     */
    private fun catchUpLoop() {
        while (running) {
            try {
                Thread.sleep(liveCatchUpIntervalMs)
            } catch (_: InterruptedException) {
                return
            }
            // Quiet-but-open socket: state stays CONNECTING until first
            // frame, but catch-up must still run while a WS is attached
            // (otherwise half-open push delays new posts indefinitely).
            if (!running || currentWs == null ||
                connectionState == ChannelConnectionState.POLLING ||
                connectionState == ChannelConnectionState.STOPPED) continue
            val lastFrame = lastWsFrameAtMs
            if (lastFrame > 0 && System.currentTimeMillis() - lastFrame > staleSocketTimeoutMs) {
                currentWs?.close()
                continue
            }
            pollOnce()
        }
    }

    private fun pollOnce() {
        val messages = try {
            runBlocking { transport.pollMessages(channelId, lastSeenId, POLL_LIMIT) }
        } catch (e: Exception) {
            lastError = (e.message ?: e.javaClass.simpleName).take(200)
            return
        }
        deliver(messages)
    }

    private fun onWsText(text: String) {
        lastWsFrameAtMs = System.currentTimeMillis()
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

    /** 去重 + 更新游标 + 交给调用方（调用方在工作线程收到回调）。 */
    private fun deliver(messages: List<PlatformChannelMessage>) {
        if (messages.isEmpty()) return
        val fresh = synchronized(seenIds) {
            val result = messages.filter { it.id.isNotBlank() && seenIds.add(it.id) }
            if (result.isEmpty()) return
            if (seenIds.size > MAX_SEEN_IDS) {
                val drop = seenIds.size - MAX_SEEN_IDS
                val iterator = seenIds.iterator()
                repeat(drop) { if (iterator.hasNext()) { iterator.next(); iterator.remove() } }
            }
            result
        }
        lastSeenId = fresh.maxWithOrNull(
            compareBy({ it.createdAtSeconds }, { it.id }),
        )?.id
        onMessages(fresh)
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
        const val LIVE_CATCH_UP_INTERVAL_MS: Long = 5_000L
        const val STALE_SOCKET_TIMEOUT_MS: Long = 35_000L
        const val MAX_SEEN_IDS: Int = 1000
    }
}
