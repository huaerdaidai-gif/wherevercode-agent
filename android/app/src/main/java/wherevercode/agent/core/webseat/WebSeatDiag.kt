// WhereverCode Agent — Android
//
// WebSeat 诊断上报（350）：阶段事件（POLL/CLAIM/TYPE/SEND/
// CONFIRM/EXTRACT/REPLY/HEALTH/HEARTBEAT）先落本机持久队列，再批量上传服务端
// 诊断端点，失败保留队列续传。用途是定位「席位没轮询/没认领/
// 熄屏没回帖」这类故障发生在哪一阶段，而不是收集内容。
//
// 脱敏纪律（构造上保证，不是事后过滤）：
// - 事件没有任何自由文本字段：不传消息原文、回复原文、页面
//   正文、cookie、令牌、对话网址。能传的只有阶段/事件名、
//   结果码、计数（长度/条数）、耗时、席位/频道/消息编号与
//   screen_state。
// - 编号字段过形状校验：不像编号的值（带空格/超长等）只传
//   其 SHA-256 前缀哈希，原文永不进队列、永不上传。
// - 结果码/认领状态/错误码只许小写 token 形状，其余降为
//   "unknown"/省略；错误只记异常类名，不记异常消息。
// - screen_state 只认显式探测值（PowerManager.isInteractive）；
//   探测不到就是 UNKNOWN，绝不从前台/后台、页面可见性等
//   信号推断亮屏/熄屏。
//
// 服务端约定（与 server 现有 /api/open/v1/hand/turn-reports
// 同风格的 bearer 批量上报）：
//   POST /api/open/v1/webseat-diag
//   Authorization: Bearer <席位令牌>（与 MCP 同一把，只进请求头）
//   Body: {"schema_version":1,"batch_id":"<uuid>",
//          "sent_at_ms":<epoch ms>,"dropped_count":<队列溢出丢弃数>,
//          "events":[<事件对象>, ...]}
//   事件对象字段见 [WebSeatDiagEvent.toJson]。一批只含同一席位
//   的事件（按 seat_id 分组、各自用该席位令牌上传），服务端以
//   令牌归属为准、event_id 幂等去重。2xx = 整批已收，客户端
//   才删队列；非 2xx/网络失败整批保留，退避后续传（429 认
//   Retry-After）。服务端未上线（404）同样保留，队列有上限
//   兜底，不会无界增长。
//
// 本文件纯 JVM（java.io + org.json），可本地单测；Android 侧
// 探测（screen_state、队列目录、HTTP）在 WebSeatStore /
// WebSeatEngine 注入。

package wherevercode.agent.core.webseat

import java.io.File
import java.security.MessageDigest
import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject

/** 诊断阶段：与任务口径一致，只此九个，不另造。 */
enum class WebSeatDiagStage {
    POLL, CLAIM, TYPE, SEND, CONFIRM, EXTRACT, REPLY, HEALTH, HEARTBEAT,
}

/**
 * 阶段事件。POLL_SCHEDULED/POLL_STARTED/POLL_RESPONSE/
 * CLAIM_SUBMITTED 是 Claude 席位轮询链路的必备事件（所有席位
 * 同口径发出，Claude 不例外）；其余为认领结果与提问/回帖各
 * 阶段的终局事件（每阶段一条，不逐 poll 刷屏，poll 次数进
 * counts）。
 */
enum class WebSeatDiagEventType(val stage: WebSeatDiagStage) {
    POLL_SCHEDULED(WebSeatDiagStage.POLL),
    POLL_STARTED(WebSeatDiagStage.POLL),
    POLL_RESPONSE(WebSeatDiagStage.POLL),
    CLAIM_SUBMITTED(WebSeatDiagStage.CLAIM),
    CLAIM_RESULT(WebSeatDiagStage.CLAIM),
    TYPE_RESULT(WebSeatDiagStage.TYPE),
    SEND_RESULT(WebSeatDiagStage.SEND),
    CONFIRM_RESULT(WebSeatDiagStage.CONFIRM),
    EXTRACT_RESULT(WebSeatDiagStage.EXTRACT),
    REPLY_POSTED(WebSeatDiagStage.REPLY),
    REPLY_DEDUP_SKIPPED(WebSeatDiagStage.REPLY),
    REPLY_FAILED(WebSeatDiagStage.REPLY),
    HEALTH_RESULT(WebSeatDiagStage.HEALTH),
    HEARTBEAT_RESULT(WebSeatDiagStage.HEARTBEAT),
}

/** 亮屏状态：只认显式探测，探测不到为 [UNKNOWN]，不推断。 */
enum class WebSeatScreenState(val wire: String) {
    ON("on"),
    OFF("off"),
    UNKNOWN("unknown"),
    ;

    companion object {
        /** 线上值解析：认不出的（含 null）一律 UNKNOWN，不猜。 */
        fun fromWire(value: String?): WebSeatScreenState =
            values().firstOrNull { it.wire == value } ?: UNKNOWN
    }
}

/** 一次提问的频道/消息引用（只编号，不带正文）。 */
data class WebSeatDiagRef(
    val channelId: String? = null,
    val messageId: String? = null,
)

/**
 * 诊断事件。字段全部是编号/码/计数/耗时——没有文本字段，
 * 原文与 cookie 无处可放。[toJson] 出口再做一遍形状校验，
 * 即使调用方误传文本形状的值也只会以哈希/unknown 出门。
 */
data class WebSeatDiagEvent(
    val eventId: String,
    val tsMs: Long,
    val type: WebSeatDiagEventType,
    val seatId: String,
    val providerId: String,
    val driverId: String,
    val channelId: String? = null,
    val messageId: String? = null,
    /** ok / fail / unknown / skipped / fallback / submitted 等小写码。 */
    val outcome: String = "unknown",
    /** 平台认领状态原样小写码（claimed/completed/...），仅 CLAIM。 */
    val claimState: String? = null,
    /** 异常类名等小写码；不记异常消息原文。 */
    val errorCode: String? = null,
    val durationMs: Long? = null,
    val screenState: WebSeatScreenState = WebSeatScreenState.UNKNOWN,
    /** 纯计数：条数/长度/次数。键只许小写 token。 */
    val counts: Map<String, Int> = emptyMap(),
) {
    val stage: WebSeatDiagStage get() = type.stage

    fun toJson(): JSONObject {
        val obj = JSONObject()
        obj.put("event_id", WebSeatDiagSanitize.safeId(eventId) ?: eventId)
        obj.put("ts_ms", tsMs)
        obj.put("stage", stage.name)
        obj.put("event", type.name)
        obj.put("seat_id", WebSeatDiagSanitize.safeId(seatId) ?: "unknown")
        obj.put("provider_id", WebSeatDiagSanitize.safeCode(providerId) ?: "unknown")
        obj.put("driver_id", WebSeatDiagSanitize.safeId(driverId) ?: "unknown")
        WebSeatDiagSanitize.safeId(channelId)?.let { obj.put("channel_id", it) }
        WebSeatDiagSanitize.safeId(messageId)?.let { obj.put("message_id", it) }
        obj.put("outcome", WebSeatDiagSanitize.safeCode(outcome) ?: "unknown")
        WebSeatDiagSanitize.safeCode(claimState)?.let { obj.put("claim_state", it) }
        WebSeatDiagSanitize.safeCode(errorCode)?.let { obj.put("error_code", it) }
        // 服务端 elapsed_ms 上限 3600000，超了整条会被拒：钳住。
        durationMs?.let {
            obj.put("duration_ms", it.coerceIn(0L, MAX_DURATION_MS))
        }
        obj.put("screen_state", screenState.wire)
        val countsObj = JSONObject()
        for ((key, value) in counts) {
            val safeKey = WebSeatDiagSanitize.safeCode(key) ?: continue
            countsObj.put(safeKey, value.coerceIn(-1, MAX_COUNT))
        }
        obj.put("counts", countsObj)
        return obj
    }

    companion object {
        const val MAX_COUNT: Int = 10_000_000
        const val MAX_DURATION_MS: Long = 3_600_000L

        /** 队列回读：形状不对的整条丢弃（null），不猜不补。 */
        fun fromJson(obj: JSONObject): WebSeatDiagEvent? {
            val type = try {
                WebSeatDiagEventType.valueOf(obj.optString("event", ""))
            } catch (_: Exception) {
                return null
            }
            val eventId = obj.optString("event_id", "")
            val seatId = obj.optString("seat_id", "")
            if (eventId.isBlank() || seatId.isBlank()) return null
            val counts = mutableMapOf<String, Int>()
            val rawCounts = obj.optJSONObject("counts")
            if (rawCounts != null) {
                val keys = rawCounts.keys()
                while (keys.hasNext()) {
                    val key = keys.next()
                    counts[key] = rawCounts.optInt(key, 0)
                }
            }
            return WebSeatDiagEvent(
                eventId = eventId,
                tsMs = obj.optLong("ts_ms", 0L),
                type = type,
                seatId = seatId,
                providerId = obj.optString("provider_id", "unknown"),
                driverId = obj.optString("driver_id", "unknown"),
                channelId = obj.optString("channel_id", "").ifBlank { null },
                messageId = obj.optString("message_id", "").ifBlank { null },
                outcome = obj.optString("outcome", "unknown"),
                claimState = obj.optString("claim_state", "").ifBlank { null },
                errorCode = obj.optString("error_code", "").ifBlank { null },
                durationMs = if (obj.has("duration_ms")) {
                    obj.optLong("duration_ms", 0L)
                } else {
                    null
                },
                screenState = WebSeatScreenState.fromWire(
                    obj.optString("screen_state", null),
                ),
                counts = counts,
            )
        }
    }
}

/** 脱敏形状校验：编号与小写码的唯一出口。 */
object WebSeatDiagSanitize {
    private val ID_SHAPE = Regex("[A-Za-z0-9][A-Za-z0-9._:-]{0,127}")
    private val CODE_SHAPE = Regex("[a-z0-9][a-z0-9_.-]{0,63}")

    /**
     * 编号原样通过；不像编号的值只回哈希前缀（可关联、不可读）；
     * 空值回 null。消息原文误入编号字段时走哈希分支，原文不外传。
     */
    fun safeId(value: String?): String? {
        val trimmed = value?.trim().orEmpty()
        if (trimmed.isEmpty()) return null
        if (ID_SHAPE.matches(trimmed)) return trimmed
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(trimmed.toByteArray(Charsets.UTF_8))
        val hex = digest.take(8).joinToString("") { "%02x".format(it) }
        return "h:$hex"
    }

    // 与服务端敏感词表同口径：码里含这些词整条会被服务端拒，
    // 客户端先丢弃该码（降 unknown/省略），不连累整条事件。
    private val SENSITIVE_WORDS = listOf(
        "cookie", "token", "password", "passwd", "secret",
        "authorization", "bearer", "api_key", "apikey",
        "session_id", "credential",
    )

    /** 小写码原样通过（先小写化）；其余回 null，调用方降 unknown/省略。 */
    fun safeCode(value: String?): String? {
        val lowered = value?.trim()?.lowercase().orEmpty()
        if (lowered.isEmpty()) return null
        if (SENSITIVE_WORDS.any { lowered.contains(it) }) return null
        return lowered.takeIf { CODE_SHAPE.matches(it) }
    }

    /** 异常只记类名小写码，不记消息。 */
    fun errorCodeOf(error: Throwable?): String? =
        safeCode(error?.javaClass?.simpleName)
}

/** 会话层诊断出口：引擎按席位绑定上下文后注入 WebSeatSession。 */
fun interface WebSeatDiagSink {
    fun record(
        type: WebSeatDiagEventType,
        outcome: String,
        counts: Map<String, Int>,
        durationMs: Long?,
        errorCode: String?,
        ref: WebSeatDiagRef?,
    )

    companion object {
        val NONE: WebSeatDiagSink = WebSeatDiagSink { _, _, _, _, _, _ -> }
    }
}

/**
 * 持久队列：JSONL 文件，一行一事件，进程被杀/重启后原样续传。
 * 上限 [maxEvents]，溢出丢最旧并累计 dropped（随批上报，
 * 服务端能看出有缺口，不假装完整）。损坏行跳过并在下次
 * 重写时清掉。全部操作同步串行，调用方可在任意线程 record。
 */
class WebSeatDiagQueue(
    private val dir: File,
    private val maxEvents: Int = DEFAULT_MAX_EVENTS,
) {
    private val queueFile: File get() = File(dir, QUEUE_FILE_NAME)
    private val metaFile: File get() = File(dir, META_FILE_NAME)

    // 已知条数缓存：append 不必每次全量读文件判溢出；
    // readAll/rewrite 时校准。单进程单队列，同步串行下可靠。
    private var knownCount: Int? = null

    @Synchronized
    fun append(event: WebSeatDiagEvent) {
        if (!dir.exists()) dir.mkdirs()
        queueFile.appendText(event.toJson().toString() + "\n", Charsets.UTF_8)
        knownCount = knownCount?.plus(1)
        if (knownCount == null || knownCount!! > maxEvents) trimLocked()
    }

    /** 最旧的 [limit] 条（上传顺序即发生顺序）。 */
    @Synchronized
    fun peek(limit: Int): List<WebSeatDiagEvent> =
        readAllLocked().take(limit.coerceAtLeast(0))

    /** 服务端确认收下后才删；未确认的一条不动（续传）。 */
    @Synchronized
    fun ack(eventIds: Set<String>) {
        if (eventIds.isEmpty()) return
        val kept = readAllLocked().filter { it.eventId !in eventIds }
        rewriteLocked(kept)
    }

    @Synchronized
    fun size(): Int = readAllLocked().size

    @Synchronized
    fun droppedCount(): Long {
        val raw = try {
            if (metaFile.exists()) metaFile.readText(Charsets.UTF_8) else ""
        } catch (_: Exception) {
            ""
        }
        if (raw.isBlank()) return 0L
        return try {
            JSONObject(raw).optLong("dropped", 0L).coerceAtLeast(0L)
        } catch (_: Exception) {
            0L
        }
    }

    private fun readAllLocked(): List<WebSeatDiagEvent> {
        if (!queueFile.exists()) return emptyList()
        val out = mutableListOf<WebSeatDiagEvent>()
        try {
            queueFile.forEachLine(Charsets.UTF_8) { line ->
                val trimmed = line.trim()
                if (trimmed.isNotEmpty()) {
                    val event = try {
                        WebSeatDiagEvent.fromJson(JSONObject(trimmed))
                    } catch (_: Exception) {
                        null
                    }
                    if (event != null) out.add(event)
                }
            }
        } catch (_: Exception) {
            // 读失败按空处理：诊断绝不拖垮席位主流程。
            return emptyList()
        }
        knownCount = out.size
        return out
    }

    private fun trimLocked() {
        val all = readAllLocked()
        if (all.size <= maxEvents) return
        val droppedNow = all.size - maxEvents
        rewriteLocked(all.drop(droppedNow))
        val total = droppedCount() + droppedNow
        try {
            if (!dir.exists()) dir.mkdirs()
            metaFile.writeText(
                JSONObject().put("dropped", total).toString(),
                Charsets.UTF_8,
            )
        } catch (_: Exception) {
            // dropped 计数写失败只影响上报完整性标注，不拦主流程。
        }
    }

    /** 原子重写：先写临时文件再改名，崩溃不留半截队列。 */
    private fun rewriteLocked(events: List<WebSeatDiagEvent>) {
        if (!dir.exists()) dir.mkdirs()
        val tmp = File(dir, "$QUEUE_FILE_NAME.tmp")
        val body = events.joinToString("") { it.toJson().toString() + "\n" }
        tmp.writeText(body, Charsets.UTF_8)
        if (!tmp.renameTo(queueFile)) {
            queueFile.writeText(body, Charsets.UTF_8)
            tmp.delete()
        }
        knownCount = events.size
    }

    companion object {
        const val DEFAULT_MAX_EVENTS: Int = 2_000
        const val QUEUE_FILE_NAME: String = "webseat-diag-queue.jsonl"
        const val META_FILE_NAME: String = "webseat-diag-meta.json"
    }
}

/**
 * 诊断上报器：record 只落队列（永不抛错、永不联网），flush
 * 按席位分组批量 POST，成功才 ack，失败整组保留并退避。
 * [sender] 为 (url, bearer, bodyJson) -> 响应体，非 2xx 抛错
 * （与 PlatformHttpClient.postJson 同口径）；[bearerProvider]
 * 按 seatId 现取席位令牌，只进请求头。
 */
class WebSeatDiagReporter(
    private val queue: WebSeatDiagQueue,
    private val endpointProvider: () -> String,
    private val bearerProvider: (String) -> String?,
    private val sender: (String, String, String) -> String,
    private val screenStateProvider: () -> WebSeatScreenState =
        { WebSeatScreenState.UNKNOWN },
    private val nowMs: () -> Long = { System.currentTimeMillis() },
    private val retryAfterMsOf: (Exception) -> Long? = { null },
    private val minFlushIntervalMs: Long = DEFAULT_MIN_FLUSH_INTERVAL_MS,
    private val batchSize: Int = DEFAULT_BATCH_SIZE,
) {
    private var nextFlushMs: Long = 0L
    // 失败退避截止：积压再大也不许绕过它锤服务端。
    private var backoffUntilMs: Long = 0L
    private var consecutiveFailures: Int = 0

    /**
     * 最近一批被服务端逐条拒绝的条数（毒事件不阻塞整批 ack，
     * 服务端口径）。只计数不留内容，供上层打日志可见。
     */
    @Volatile
    var lastRejectedCount: Int = 0
        private set

    /**
     * 记一条阶段事件。screen_state 现场显式探测；探测抛错或
     * 拿不到一律 UNKNOWN，绝不按其他信号推断。永不抛错。
     */
    fun record(
        type: WebSeatDiagEventType,
        seatId: String,
        providerId: String,
        driverId: String,
        outcome: String = "unknown",
        channelId: String? = null,
        messageId: String? = null,
        claimState: String? = null,
        errorCode: String? = null,
        durationMs: Long? = null,
        counts: Map<String, Int> = emptyMap(),
    ) {
        try {
            val screen = try {
                screenStateProvider()
            } catch (_: Exception) {
                WebSeatScreenState.UNKNOWN
            }
            queue.append(
                WebSeatDiagEvent(
                    eventId = UUID.randomUUID().toString(),
                    tsMs = nowMs(),
                    type = type,
                    seatId = seatId,
                    providerId = providerId,
                    driverId = driverId,
                    channelId = channelId,
                    messageId = messageId,
                    outcome = outcome,
                    claimState = claimState,
                    errorCode = errorCode,
                    durationMs = durationMs,
                    screenState = screen,
                    counts = counts,
                ),
            )
        } catch (_: Exception) {
            // 诊断落盘失败只丢这一条，绝不影响席位应答。
        }
    }

    /**
     * 到点或积压达批大小才上传；返回本次确认删除的条数。
     * 积压只绕过最小间隔，失败退避（含 Retry-After）不绕过。
     */
    @Synchronized
    fun flushIfDue(): Int {
        val now = nowMs()
        if (now < backoffUntilMs) return 0
        if (now < nextFlushMs && queue.size() < batchSize) return 0
        return flushLocked(now)
    }

    /** 强制上传一轮（仍受单批上限；失败退避照常记）。 */
    @Synchronized
    fun flush(): Int = flushLocked(nowMs())

    private fun flushLocked(now: Long): Int {
        val batch = queue.peek(batchSize)
        if (batch.isEmpty()) {
            nextFlushMs = now + minFlushIntervalMs
            return 0
        }
        val url = diagEndpoint(endpointProvider())
        if (url == null) {
            // 平台未配置/本地平台：保留队列，等端点可用再续传。
            nextFlushMs = now + minFlushIntervalMs
            return 0
        }
        var acked = 0
        var anyFailure = false
        var retryAfterMs: Long? = null
        for ((seatId, events) in batch.groupBy { it.seatId }) {
            val bearer = try {
                bearerProvider(seatId)?.takeIf { it.isNotBlank() }
            } catch (_: Exception) {
                null
            }
            if (bearer == null) {
                // 该席位令牌暂不可用：只留这一组，其他席位照常传。
                anyFailure = true
                continue
            }
            val body = JSONObject()
                .put("schema_version", SCHEMA_VERSION)
                .put("batch_id", UUID.randomUUID().toString())
                .put("sent_at_ms", now)
                .put("dropped_count", queue.droppedCount())
                .put(
                    "events",
                    JSONArray().also { arr ->
                        events.forEach { arr.put(it.toJson()) }
                    },
                )
                .toString()
            try {
                val response = sender(url, bearer, body)
                lastRejectedCount = try {
                    JSONObject(response).optJSONArray("rejected")
                        ?.length() ?: 0
                } catch (_: Exception) {
                    0
                }
                queue.ack(events.map { it.eventId }.toSet())
                acked += events.size
            } catch (e: Exception) {
                // 整组保留续传；event_id 幂等，服务端重复收到可去重。
                anyFailure = true
                val hinted = try {
                    retryAfterMsOf(e)
                } catch (_: Exception) {
                    null
                }
                if (hinted != null && hinted > 0) {
                    retryAfterMs = maxOf(retryAfterMs ?: 0L, hinted)
                }
            }
        }
        if (anyFailure) {
            consecutiveFailures += 1
            val backoff = backoffMs(consecutiveFailures)
            backoffUntilMs = now + maxOf(backoff, retryAfterMs ?: 0L)
            nextFlushMs = backoffUntilMs
        } else {
            consecutiveFailures = 0
            backoffUntilMs = 0L
            nextFlushMs = now + minFlushIntervalMs
        }
        return acked
    }

    companion object {
        const val SCHEMA_VERSION: Int = 1
        const val DIAG_PATH: String = "/api/open/v1/webseat-diag"
        const val MCP_PATH: String = "/api/open/v1/mcp"
        const val DEFAULT_MIN_FLUSH_INTERVAL_MS: Long = 30_000L
        const val DEFAULT_BATCH_SIZE: Int = 100
        const val MAX_BACKOFF_MS: Long = 15 * 60_000L

        /** 失败退避：30s 起翻倍，封顶 15 分钟。 */
        fun backoffMs(consecutiveFailures: Int): Long {
            if (consecutiveFailures <= 0) return DEFAULT_MIN_FLUSH_INTERVAL_MS
            var delay = DEFAULT_MIN_FLUSH_INTERVAL_MS
            repeat(consecutiveFailures - 1) {
                delay = minOf(delay * 2, MAX_BACKOFF_MS)
            }
            return minOf(delay, MAX_BACKOFF_MS)
        }

        /**
         * 由平台 MCP 端点推导诊断端点：同主机同协议，只换路径。
         * 端点为空、非 http(s)、或带 userinfo（凭证进 URL）一律
         * 回 null（不上传、队列保留），绝不把令牌拼进地址。
         */
        fun diagEndpoint(mcpEndpoint: String?): String? {
            val endpoint = mcpEndpoint?.trim().orEmpty()
            if (endpoint.isEmpty()) return null
            if (endpoint.endsWith(MCP_PATH)) {
                val base = endpoint.dropLast(MCP_PATH.length)
                return base.takeIf { isHttpOrigin(it) }?.plus(DIAG_PATH)
            }
            val schemeEnd = endpoint.indexOf("://")
            if (schemeEnd <= 0) return null
            val authorityEnd = endpoint.indexOf('/', schemeEnd + 3)
            val origin = if (authorityEnd < 0) {
                endpoint
            } else {
                endpoint.substring(0, authorityEnd)
            }
            return origin.takeIf { isHttpOrigin(it) }?.plus(DIAG_PATH)
        }

        private fun isHttpOrigin(origin: String): Boolean {
            val lower = origin.lowercase()
            if (!lower.startsWith("http://") && !lower.startsWith("https://")) {
                return false
            }
            val authority = origin.substringAfter("://")
            return authority.isNotEmpty() &&
                !authority.contains('@') &&
                authority.none { it.isWhitespace() }
        }
    }
}

/** 已有回帖引用（只编号与作者，不带正文）。 */
data class WebSeatReplyRef(
    val replyTo: String?,
    val agentId: String,
    val recalled: Boolean = false,
    /** Server message source; system notices carry one. */
    val source: String? = null,
)

/**
 * 内嵌回帖前防重复判定（纯函数）：触发消息之后已有本席位
 * （含合并后的 canonical id）对它的未撤回回复，且条数不少于
 * 本次要发的分片数，才算「已回帖」跳过重发。分片不全（上次
 * 发一半崩了）不跳过，靠 effectKey 幂等补齐缺片、已发片
 * 服务端只落一条。查不到/查失败由调用方 fail-open 到
 * effectKey 幂等，绝不因防重复检查把回复吞掉。
 */
object WebSeatReplyDedup {
    /**
     * System notices (server timeout `claim_notice` and any
     * `*_notice` source) reply_to the trigger but are not the
     * seat's real reply: counting one would swallow a late real
     * reply in the pre-post check.
     */
    fun isSystemNotice(source: String?): Boolean {
        val value = source?.trim()?.lowercase() ?: return false
        return value == "claim_notice" || value.endsWith("_notice")
    }

    /** Server 409 duplicate_reply: the other leg already replied. */
    fun isDuplicateReplyError(message: String?): Boolean {
        val text = message ?: return false
        return text.contains("duplicate_reply") ||
            text.contains("已被本席位回复")
    }

    fun existingReplyCount(
        refs: List<WebSeatReplyRef>,
        triggerMessageId: String,
        selfAgentIds: Set<String>,
    ): Int = refs.count { ref ->
        !ref.recalled &&
            !isSystemNotice(ref.source) &&
            ref.replyTo == triggerMessageId &&
            ref.agentId in selfAgentIds
    }

    fun alreadyReplied(
        refs: List<WebSeatReplyRef>,
        triggerMessageId: String,
        selfAgentIds: Set<String>,
        expectedChunks: Int,
    ): Boolean = expectedChunks >= 1 &&
        existingReplyCount(refs, triggerMessageId, selfAgentIds) >= expectedChunks
}
