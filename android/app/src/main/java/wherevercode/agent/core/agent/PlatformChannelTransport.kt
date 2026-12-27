package wherevercode.agent.core.agent

import java.io.IOException
import java.net.ConnectException
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.net.URL
import java.security.cert.CertificateException
import java.util.UUID
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLPeerUnverifiedException
import javax.net.ssl.SSLSocketFactory
import org.json.JSONArray
import org.json.JSONObject
import wherevercode.agent.core.platform.LocalFirstPlatformHttpClient

/**
 * 从平台频道读回的一条消息。
 * [agentId] 与 [agentName] 都保留：回复匹配优先按 `agent_name`
 * 归一化比对（见 [PlatformAgent.sameAgent]），`agent_id` 备用。
 */
data class PlatformChannelMessage(
    val id: String,
    val agentId: String,
    val agentName: String,
    val text: String,
    val createdAtSeconds: Double,
    /** 回复的消息 id（平台 reply_to，频道补全二期话题串用）。 */
    val replyTo: String? = null,
    /** 已撤回（平台 recalled；正文已被平台清空，界面显示占位）。 */
    val recalled: Boolean = false,
    /** 已置顶（平台 channel_pins）。 */
    val pinned: Boolean = false,
    /** 表情反应聚合（平台 channel_reactions）。 */
    val reactions: List<ChannelReaction> = emptyList(),
    /** 附件引用（频道补全二期·引用制：只存引用，不存二进制）。 */
    val attachmentRef: String? = null,
    /** 转发来源标注（“来源频道 · 原发送者”）。 */
    val forwardOf: String? = null,
    /** Structured recipients; null means absent or JSON null on the wire. */
    val mentions: List<String>? = null,
    /** Malformed wire type/member; the WebSeat gate must reject and log it. */
    val mentionsInvalidReason: String? = null,
    /** Server-authorized @all broadcast marker. */
    val mentionsAll: Boolean = false,
    /** Opaque conversation-thread routing key; never displayed. */
    val threadKey: String? = null,
    /**
     * Server message source (platform `source`); null for ordinary
     * posts. System notices (e.g. `claim_notice` timeout notices
     * that reply_to the trigger) carry a source and must never
     * count as the seat's real reply in duplicate pre-checks.
     */
    val source: String? = null,
)

/** 一条表情反应的聚合（平台 reactions 数组一项）。 */
data class ChannelReaction(
    val emoji: String,
    val count: Int,
    val mine: Boolean = false,
)

/** 频道列表一项（平台 agent_channel_list 输出；kind=dm 为私聊）。 */
data class ChannelSummary(
    val id: String,
    val name: String,
    val kind: String = "channel",
    val archived: Boolean = false,
    /** 新成员可看全部历史（№12；平台 history_visible，缺失时默认可见）。 */
    val historyVisible: Boolean = true,
    val participantIds: List<String> = emptyList(),
    /** 参与者明细（平台为准的频道成员名单，与 iOS ChannelParticipant 同口径）。 */
    val participantDetails: List<ChannelParticipant> = emptyList(),
    /** 最后消息时间（epoch 秒；0 表示无数据，切换器行尾时间用）。 */
    val lastMessageAtSeconds: Double = 0.0,
    /** 最后消息正文（切换器行预览用；空表示无数据）。 */
    val lastMessageText: String = "",
)

/**
 * 频道的一位参与者（平台 `agent_channel_list` 输出的 participants 一项）。
 * 这是平台口径的成员名单：成员以平台为准，不以本机加过的 Agent 为准。
 * [agentName] 缺失时回落 agentId（与 iOS 同口径），不编造名字。
 */
data class ChannelParticipant(
    val agentId: String,
    val agentName: String,
    val role: String? = null,
    val isAgent: Boolean? = null,
    val isSelf: Boolean = false,
    /** 平台聚合在线状态（席位实例登记）：online / background / offline；旧服务端无此字段时为 null。 */
    val presenceState: String? = null,
    val presenceLastSeen: Double? = null,
    val presenceInstanceCount: Int? = null,
)

/** 一位成员对某条消息的已读状态（平台 agent_channel_readers 输出）。 */
data class ChannelReader(
    val agentId: String,
    val agentName: String,
    val read: Boolean,
)

/** 平台消息 JSON → [PlatformChannelMessage]（含二/三期新字段；缺字段按旧形状容错）。 */
fun parsePlatformChannelMessage(obj: JSONObject): PlatformChannelMessage {
    var mentions: List<String>? = null
    var mentionsInvalidReason: String? = null
    if (obj.has("mentions") && !obj.isNull("mentions")) {
        val rawMentions = obj.opt("mentions")
        if (rawMentions !is JSONArray) {
            mentionsInvalidReason = "expected_array"
        } else {
            val ids = mutableListOf<String>()
            var invalidMember = false
            for (index in 0 until rawMentions.length()) {
                val value = rawMentions.opt(index)
                if (value !is String || value.isBlank() || value != value.trim()) {
                    invalidMember = true
                    break
                }
                ids += value
            }
            if (invalidMember) mentionsInvalidReason = "invalid_member_id"
            else mentions = ids
        }
    }
    val reactions = mutableListOf<ChannelReaction>()
    val rawReactions = obj.optJSONArray("reactions")
    if (rawReactions != null) {
        for (i in 0 until rawReactions.length()) {
            val r = rawReactions.optJSONObject(i) ?: continue
            val emoji = r.optString("emoji", "")
            if (emoji.isBlank()) continue
            reactions += ChannelReaction(
                emoji = emoji,
                count = r.optInt("count", 0),
                mine = r.optBoolean("mine", false),
            )
        }
    }
    var mentionsAll = false
    if (obj.has("mentions_all") && !obj.isNull("mentions_all")) {
        val rawMentionsAll = obj.opt("mentions_all")
        if (rawMentionsAll is Boolean) {
            mentionsAll = rawMentionsAll
        } else if (mentionsInvalidReason == null) {
            mentionsInvalidReason = "mentions_all_expected_boolean"
        }
    }
    return PlatformChannelMessage(
        id = obj.optString("id", ""),
        agentId = obj.optString("agent_id", ""),
        agentName = obj.optString("agent_name", ""),
        text = obj.optString("text", ""),
        createdAtSeconds = obj.optDouble("created_at", 0.0),
        replyTo = obj.optString("reply_to", "").takeIf { it.isNotBlank() },
        recalled = obj.optBoolean("recalled", false),
        pinned = obj.optBoolean("pinned", false),
        reactions = reactions,
        attachmentRef = obj.optString("attachment_ref", "").takeIf { it.isNotBlank() },
        forwardOf = obj.optString("forward_of", "").takeIf { it.isNotBlank() },
        mentions = mentions,
        mentionsInvalidReason = mentionsInvalidReason,
        mentionsAll = mentionsAll,
        threadKey = obj.optString("thread_key", "").takeIf { it.isNotBlank() },
        source = obj.optString("source", "").takeIf { it.isNotBlank() },
    )
}

/** 平台频道 JSON → [ChannelSummary]。 */
fun parseChannelSummary(obj: JSONObject): ChannelSummary {
    val details = mutableListOf<ChannelParticipant>()
    val raw = obj.optJSONArray("participants")
    if (raw != null) {
        for (i in 0 until raw.length()) {
            when (val item = raw.opt(i)) {
                is JSONObject -> {
                    val pid = item.optString("agent_id", "")
                        .ifBlank { item.optString("id", "") }
                    if (pid.isBlank()) continue
                    details += ChannelParticipant(
                        agentId = pid,
                        agentName = item.optString("agent_name", "")
                            .ifBlank { item.optString("name", "") }
                            .ifBlank { pid },
                        role = item.optString("role", "").takeIf { it.isNotBlank() },
                        isAgent = if (item.has("is_agent") && !item.isNull("is_agent")) {
                            item.optBoolean("is_agent")
                        } else {
                            null
                        },
                        isSelf = item.optBoolean("is_self", false),
                        presenceState = item.optJSONObject("presence")
                            ?.optString("state", "")?.takeIf { it.isNotBlank() },
                        presenceLastSeen = item.optJSONObject("presence")?.let {
                            if (it.has("last_seen") && !it.isNull("last_seen")) {
                                it.optDouble("last_seen")
                            } else {
                                null
                            }
                        },
                        presenceInstanceCount = item.optJSONObject("presence")?.let {
                            if (it.has("instance_count")) it.optInt("instance_count") else null
                        },
                    )
                }
                // 容错：participants 也可能是纯字符串数组（iOS 同口径）。
                is String -> if (item.isNotBlank()) {
                    details += ChannelParticipant(agentId = item, agentName = item)
                }
            }
        }
    }
    return ChannelSummary(
        id = obj.optString("id", ""),
        name = obj.optString("name", ""),
        kind = obj.optString("kind", "channel").ifBlank { "channel" },
        archived = obj.optBoolean("archived", false),
        historyVisible = obj.optBoolean("history_visible", true),
        participantIds = details.map { it.agentId },
        participantDetails = details,
        lastMessageAtSeconds = obj.optDouble("last_message_at", 0.0),
        lastMessageText = obj.optString("last_message_text", "")
            .ifBlank { obj.optJSONObject("last_message")?.optString("text", "") ?: "" },
    )
}

/**
 * 平台频道调用口（App → WhereverCode 平台 MCP 端点）。
 * 本接口只做两件事：往频道发一条消息、轮询读回消息。不派任务、
 * 不碰项目。频道管理（建/改名/归档/删/成员增删）是频道补全一期在
 * [PlatformChannelMcpTransport] 上另加的方法组，不进本接口——
 * 平台服务端尚未提供对应工具，见那里的说明。实现绝不能记令牌日志。
 */
interface PlatformChannelTransport {
    /** 往 [channelId] 发 [text]，返回发出的消息 id（平台不给时返回 ""）。 */
    suspend fun postMessage(channelId: String, text: String): String

    /**
     * 往 [channelId] 发 [text]，可选带结构化收件人 [mentions]（Agent id 数组，与平台 C1 契约对齐）：
     * - `null`（缺省）：不传 `mentions` 字段，走旧正文 `@Name` 文本轨；
     * - 空列表 `emptyList()`：传 `"mentions": []`，显式不唤醒任何席位；
     * - 非空列表：传 `"mentions": [...]`，数组内 Agent id 为唯一收件依据。
     */
    suspend fun postMessage(
        channelId: String,
        text: String,
        mentions: List<String>?,
    ): String = postMessage(channelId, text)

    /**
     * [channelId] 里 [afterId] 之后的消息（null = 最新一页）。
     * [onlyUnread]：只返回已读标记之后的消息（服务端读到哪标到哪，
     * 读完即标为已读）；[markRead]：把已读标记推到本页最后一条。
     * 两者都是服务端 `agent_channel_messages` 的同名参数原样透传。
     */
    suspend fun pollMessages(
        channelId: String,
        afterId: String?,
        limit: Int = 20,
        onlyUnread: Boolean = false,
        markRead: Boolean = false,
    ): List<PlatformChannelMessage>
}

/**
 * 平台 HTTP 非 2xx 异常（继承 [IOException] 保持与既有 catch 完全兼容）。
 * 携带 [statusCode] 与可选 [retryAfterMs]（解析自 `Retry-After` 响应头），供调用方识别 HTTP 429 限流。
 */
class PlatformHttpException(
    val statusCode: Int,
    message: String,
    val retryAfterMs: Long? = null,
) : IOException(message) {
    val isRateLimited: Boolean
        get() = statusCode == 429

    companion object {
        private const val MAX_RETRY_AFTER_MS = 120_000L

        /** 解析 `Retry-After` 响应头（秒数，上限 120s）；无法解析时返回 null。 */
        fun parseRetryAfterMs(raw: String?): Long? {
            val trimmed = raw?.trim().orEmpty()
            if (trimmed.isEmpty()) return null
            val seconds = trimmed.toDoubleOrNull() ?: return null
            if (!seconds.isFinite() || seconds < 0.0) return null
            return (seconds * 1_000.0).toLong().coerceIn(0L, MAX_RETRY_AFTER_MS)
        }
    }
}

/** 原始 HTTP POST（一次 MCP 调用），返回响应体字符串。 */
interface PlatformHttpClient {
    @Throws(IOException::class)
    fun postJson(url: String, bearerToken: String, bodyJson: String): String

    /**
     * 原始 HTTP GET，返回响应体字符串。默认实现抛错——只有需要 GET 的
     * 调用方（如 A2A Agent 卡是公开文档）才用到；[bearerToken] 为 null
     * 时不发 Authorization 头。
     */
    @Throws(IOException::class)
    fun getJson(url: String, bearerToken: String?): String {
        throw IOException("HTTP GET 未实现。")
    }
}

/**
 * [PlatformHttpClient] 的 [HttpURLConnection] 实现（不引入新依赖）。
 *
 * 证书 pin 仅在本地构建配置同时提供目标主机和 SHA-256 指纹时启用。
 * 其它 HTTPS 连接使用 Android 默认信任库和主机名校验；不安装全信任管理器。
 */
class UrlConnectionPlatformHttpClient(
    private val connectTimeoutMs: Int = 30_000,
    private val readTimeoutMs: Int = 60_000,
) : PlatformHttpClient {
    companion object {
        /**
         * 仅固定已配置的主机返回 pinning 工厂；其它主机、
         * 非 https、解析失败的 URL 一律返回 null（走系统默认校验）。
         * 本函数就是“非平台主机不受影响”的接线点，见
         * [PlatformEndpointPinningTest]。公开出来就是为了让测试能
         * 直接断言分发，不用发真实请求。
         */
        fun pinnedSocketFactoryFor(
            url: String,
            pin: PlatformEndpointPinning.Pin? = PlatformEndpointPinning.configuredPin,
        ): SSLSocketFactory? {
            if (pin == null || !PlatformEndpointPinning.isPinnedUrl(url, pin)) return null
            return PlatformEndpointPinning.socketFactory(pin)
        }

        /**
         * 非 2xx 时的错误消息（公开出来就是为了让测试能直接断言，不用发
         * 真实请求）：优先取服务端错误体里的文字（MCP 信封
         * `result.content[0].text`，如“Agent 不存在或已停用”），取不到
         * 再回落到只有状态码。只改消息文本，不改控制流；令牌绝不会出现
         * 在服务端错误体里（服务端只在成功返回里给令牌明文）。
         */
        fun httpErrorMessage(status: Int, body: String): String {
            // 2026-11-28 与 iOS humanErrorText 同口径：result.content
            // 的 text 取不到时，再取 JSON-RPC error.message，两种信封
            // 都只给人话，绝不把整段协议报文糊到界面上。
            val detail = try {
                val obj = JSONObject(body)
                obj.optJSONObject("result")
                    ?.optJSONArray("content")
                    ?.optJSONObject(0)?.optString("text", "")
                    ?.takeIf { it.isNotBlank() }
                    ?: obj.optJSONObject("error")
                        ?.optString("message", "")
                        ?.takeIf { it.isNotBlank() }
                    // 公开 MCP owner API 错误体 {ok:false,error,message}：
                    // 顶层 message/error 字符串同样如实透出。
                    ?: obj.optString("message", "").takeIf { it.isNotBlank() }
                    ?: obj.optString("error", "").takeIf { it.isNotBlank() }
            } catch (_: Exception) {
                null
            }?.take(200)
            return if (detail != null) "平台返回 HTTP $status：$detail"
            else "平台返回 HTTP $status"
        }

        /** Translate common connection failures without exposing raw URLs or request data. */
        fun networkFailureMessage(error: IOException): String? {
            var cause: Throwable? = error
            while (cause != null) {
                if (cause is CertificateException) {
                    val detail = cause.message.orEmpty().lowercase()
                    return when {
                        cause is java.security.cert.CertificateExpiredException ->
                            "平台 TLS 证书已过期，请检查服务器证书。"
                        cause is java.security.cert.CertificateNotYetValidException ->
                            "平台 TLS 证书尚未生效，请检查服务器时间和证书有效期。"
                        "pin did not match" in detail || "pin mismatch" in detail ->
                            "平台 TLS 证书指纹与本地配置不一致，请核对 pin 配置。"
                        else -> "平台 TLS 证书验证失败；系统证书链校验未通过。"
                    }
                }
                if (cause is SSLPeerUnverifiedException) {
                    return "平台 TLS 主机名校验失败，请确认平台地址与证书域名一致。"
                }
                if (cause is UnknownHostException) return "无法解析平台地址，请检查主机名和网络连接。"
                if (cause is SocketTimeoutException) return "连接平台超时，请检查网络后重试。"
                if (cause is ConnectException) return "无法连接平台，请检查地址、端口和服务状态。"
                if (cause is SSLHandshakeException) return "平台 TLS 握手失败，请检查证书链和服务器 TLS 配置。"
                cause = cause.cause
            }
            return null
        }
    }

    override fun postJson(url: String, bearerToken: String, bodyJson: String): String {
        val connection = URL(url).openConnection() as HttpURLConnection
        if (connection is HttpsURLConnection) {
            pinnedSocketFactoryFor(url)?.let { connection.sslSocketFactory = it }
        }
        try {
            connection.requestMethod = "POST"
            connection.connectTimeout = connectTimeoutMs
            connection.readTimeout = readTimeoutMs
            connection.doOutput = true
            connection.setRequestProperty("Content-Type", "application/json")
            connection.setRequestProperty("Accept", "application/json")
            connection.setRequestProperty("Authorization", "Bearer $bearerToken")
            connection.setRequestProperty(
                "User-Agent",
                "WhereverCode-Android/1.0 (PlatformAgent)",
            )
            connection.outputStream.use { it.write(bodyJson.toByteArray(Charsets.UTF_8)) }
            val status = connection.responseCode
            val body = (if (status in 200..299) connection.inputStream else connection.errorStream)
                ?.bufferedReader(Charsets.UTF_8)?.readText().orEmpty()
            if (status !in 200..299) {
                throw PlatformHttpException(
                    statusCode = status,
                    message = httpErrorMessage(status, body),
                    retryAfterMs = PlatformHttpException.parseRetryAfterMs(connection.getHeaderField("Retry-After")),
                )
            }
            return body
        } catch (e: IOException) {
            val message = networkFailureMessage(e) ?: throw e
            throw IOException(message, e)
        } finally {
            connection.disconnect()
        }
    }

    override fun getJson(url: String, bearerToken: String?): String {
        val connection = URL(url).openConnection() as HttpURLConnection
        if (connection is HttpsURLConnection) {
            pinnedSocketFactoryFor(url)?.let { connection.sslSocketFactory = it }
        }
        try {
            connection.requestMethod = "GET"
            connection.connectTimeout = connectTimeoutMs
            connection.readTimeout = readTimeoutMs
            connection.setRequestProperty("Accept", "application/json")
            if (!bearerToken.isNullOrBlank()) {
                connection.setRequestProperty("Authorization", "Bearer $bearerToken")
            }
            connection.setRequestProperty(
                "User-Agent",
                "WhereverCode-Android/1.0 (PlatformAgent)",
            )
            val status = connection.responseCode
            val body = (if (status in 200..299) connection.inputStream else connection.errorStream)
                ?.bufferedReader(Charsets.UTF_8)?.readText().orEmpty()
            if (status !in 200..299) {
                throw PlatformHttpException(
                    statusCode = status,
                    message = httpErrorMessage(status, body),
                    retryAfterMs = PlatformHttpException.parseRetryAfterMs(connection.getHeaderField("Retry-After")),
                )
            }
            return body
        } catch (e: IOException) {
            val message = networkFailureMessage(e) ?: throw e
            throw IOException(message, e)
        } finally {
            connection.disconnect()
        }
    }
}

/**
 * [PlatformChannelTransport] 的平台 MCP 实现（JSON-RPC `tools/call`，
 * 与 `custom.wherevercode` 连接器同一端点、同一信封形状）。
 * 令牌每次调用时向 [tokenProvider] 现取，只进 Authorization 请求头，
 * 永不进请求体、日志与错误消息。
 *
 * 参数口径（与平台 `wherevercode_server.py` / C1 契约对齐）：
 * - `agent_channel_post`：`channel_id` + `text`（最长 20000 字）+
 *   可选 `reply_to` + 可选 `mentions`（结构化收件人 Agent id 数组）。
 *   三态语义与接收侧 `WebSeatGate.shouldRespond` 严格一致：
 *   - 缺省/`null`：不传 `mentions` 字段，走旧正文 `@Name` 文本轨（未知收件人 id 时保持不回归）；
 *   - 空数组 `[]`：显式不唤醒任何席位，不回落文本轨；
 *   - 非空数组：数组内 Agent id 为唯一收件依据，优先级高于正文 `@Name` 文本轨。
 * - `agent_channel_messages`：`channel_id`，可选 `limit` / `after_id` /
 *   `only_unread` / `mark_read`（已读标记，见 [pollMessages]）。
 * 响应形状：MCP 信封 `{"jsonrpc":"2.0","result":{"content":
 * [{"type":"text","text":"{…工具 JSON…}"}],"isError":false}}`；
 * 工具 JSON 里 `messages` 数组每项含 `id` / `agent_id` /
 * `agent_name` / `text` / `created_at`。信封已解包的形状也接受。
 */
class PlatformChannelMcpTransport(
    private val tokenProvider: () -> String?,
    private val httpClient: PlatformHttpClient = LocalFirstPlatformHttpClient(),
    private val endpoint: String = PlatformAgent.mcpEndpoint(null),
) : PlatformChannelTransport {

    override suspend fun postMessage(channelId: String, text: String): String =
        postMessageEx(channelId, text)

    override suspend fun postMessage(
        channelId: String,
        text: String,
        mentions: List<String>?,
    ): String = postMessageEx(channelId, text, mentions = mentions)

    /**
     * 发帖（频道补全二/四期 + C1 结构化 mentions 扩展）：[replyTo] 回复引用、
     * [effectKey] 幂等键（同键重复发帖平台只落一条，返回原消息）、[attachmentRef]
     * 附件引用（引用制：网盘/投递引用，不传二进制）、[forwardOf] 转发来源标注、
     * [mentions] 可选结构化收件人 Agent id 数组（`null` 省略走文本轨、`[]` 显式不唤醒、
     * 非空数组为唯一收件依据）。
     */
    fun postMessageEx(
        channelId: String,
        text: String,
        replyTo: String? = null,
        effectKey: String? = null,
        attachmentRef: String? = null,
        forwardOf: String? = null,
        claimMessageId: String? = null,
        claimVersion: Int? = null,
        instance: String? = null,
        mentions: List<String>? = null,
        threadKey: String? = null,
        logicalRequestId: String? = null,
        replyPart: Int? = null,
    ): String {
        val result = toolsCall(
            "agent_channel_post",
            JSONObject().apply {
                put("channel_id", channelId)
                put("text", text)
                if (!replyTo.isNullOrBlank()) put("reply_to", replyTo)
                if (!effectKey.isNullOrBlank()) { put("effect_key", effectKey); put("idempotency_key", effectKey) }
                if (!attachmentRef.isNullOrBlank()) put("attachment_ref", attachmentRef)
                if (!forwardOf.isNullOrBlank()) put("forward_of", forwardOf)
                if (!claimMessageId.isNullOrBlank()) put("claim_message_id", claimMessageId)
                if (claimVersion != null) put("claim_version", claimVersion)
                if (!instance.isNullOrBlank()) put("instance", instance)
                if (mentions != null) put("mentions", JSONArray(mentions))
                if (!threadKey.isNullOrBlank()) put("thread_key", threadKey)
                if (!logicalRequestId.isNullOrBlank()) {
                    put("logical_request_id", logicalRequestId)
                }
                // Explicit chunk declaration: the server never
                // infers parts from the effectKey shape.
                if (replyPart != null) put("reply_part", replyPart)
            },
        )
        return result.optString("id", "").ifBlank {
            result.optJSONObject("message")?.optString("id", "").orEmpty()
        }
    }

    /** 真上传附件到频道共享存储（分片 begin/32KB/finish，与 iOS 同口径）：
     * 服务端校验大小+sha256 后才返回 att:<id> 引用；同内容重试幂等去重。 */
    fun uploadAttachment(channelId: String, fileName: String, data: ByteArray): String {
        val sha = java.security.MessageDigest.getInstance("SHA-256")
            .digest(data).joinToString("") { "%02x".format(it) }
        var result = toolsCall(
            "agent_channel_attachment_upload",
            JSONObject().apply {
                put("channel_id", channelId); put("file_name", fileName)
                put("total_size", data.size); put("sha256", sha)
            },
        )
        result.optString("attachment_ref", "").takeIf { it.isNotBlank() }
            ?.let { return it }
        val uploadId = result.optString("upload_id", "")
        require(uploadId.isNotBlank()) { "附件上传未返回会话" }
        var offset = 0
        while (offset < data.size) {
            val end = minOf(offset + 32 * 1024, data.size)
            result = toolsCall(
                "agent_channel_attachment_upload",
                JSONObject().apply {
                    put("channel_id", channelId); put("upload_id", uploadId)
                    put("chunk_base64", android.util.Base64.encodeToString(
                        data.copyOfRange(offset, end), android.util.Base64.NO_WRAP))
                },
            )
            offset = end
        }
        result = toolsCall(
            "agent_channel_attachment_upload",
            JSONObject().apply {
                put("channel_id", channelId); put("upload_id", uploadId)
                put("finish", true)
            },
        )
        return result.optString("attachment_ref", "")
            .ifBlank { throw IllegalStateException("附件上传未返回引用") }
    }

    /** 认领结果（平台侧原子仲裁，见 agent_channel_claim 系列工具）。 */
    data class ClaimResult(
        val state: String,
        val claimVersion: Int = 0,
        val expiresIn: Int = 0,
        val attempts: Int = 0,
        val retryAfter: Int = 0,
    )

    private fun parseClaim(result: JSONObject): ClaimResult = ClaimResult(
        state = result.optString("state", ""),
        claimVersion = result.optInt("claim_version", 0),
        expiresIn = result.optInt("expires_in", 0),
        attempts = result.optInt("attempts", 0),
        retryAfter = result.optInt("retry_after", 0),
    )

    /**
     * 认领一条触发消息（同一席位身份同一时刻只许一台设备应答）。
     * [probeOnly] 只登记跳过并读状态，不真正认领（健康门挡住时用）。
     */
    fun claimMessage(
        channelId: String,
        messageId: String,
        instance: String? = null,
        origin: Boolean = false,
        probeOnly: Boolean = false,
    ): ClaimResult = parseClaim(
        toolsCall(
            "agent_channel_claim",
            JSONObject().apply {
                put("channel_id", channelId)
                put("message_id", messageId)
                if (!instance.isNullOrBlank()) put("instance", instance)
                if (origin) put("origin", true)
                if (probeOnly) put("probe_only", true)
            },
        ),
    )

    /**
     * 续租认领（生成期间每 15 秒一次，平台总封顶 180 秒）。
     * [submitted] 为 true 时同时把认领标记为「已提交」：此后租约
     * 过期也不许其他设备接手（防重复提问），只能等迟到结果。
     */
    fun renewClaim(
        channelId: String,
        messageId: String,
        claimVersion: Int,
        submitted: Boolean = false,
    ): ClaimResult =
        parseClaim(
            toolsCall(
                "agent_channel_claim_renew",
                JSONObject().apply {
                    put("channel_id", channelId)
                    put("message_id", messageId)
                    put("claim_version", claimVersion)
                    if (submitted) put("submitted", true)
                },
            ),
        )

    /** 释放认领：not_submitted 可转交 / submitted_unknown 不可转交 / failed_final 终局。 */
    fun releaseClaim(
        channelId: String,
        messageId: String,
        claimVersion: Int,
        outcome: String,
    ): ClaimResult = parseClaim(
        toolsCall(
            "agent_channel_claim_release",
            JSONObject().apply {
                put("channel_id", channelId)
                put("message_id", messageId)
                put("claim_version", claimVersion)
                put("outcome", outcome)
            },
        ),
    )

    /** 席位的一个设备实例（平台 agent_channel_seat_instances 输出；明细仅本人可见）。 */
    data class SeatInstanceInfo(
        val instanceId: String,
        val alias: String = "",
        val platform: String = "",
        val state: String = "offline",
        val healthy: Boolean = false,
        val accepting: Boolean = false,
        val lastSeen: Double = 0.0,
        val answering: Boolean = false,
        val isActive: Boolean = false,
    )

    /** 登记本机为席位身份的一个实例（上岗）。alias 只传泛化标签，不传系统设备名（常含真名）。 */
    fun seatRegister(
        instance: String,
        alias: String,
        platform: String,
        state: String = "online",
        healthy: Boolean,
        accepting: Boolean,
    ) {
        toolsCall(
            "agent_channel_seat_register",
            JSONObject().apply {
                put("instance", instance)
                put("alias", alias)
                put("platform", platform)
                put("state", state)
                put("healthy", healthy)
                put("accepting", accepting)
            },
        )
    }

    /** 实例心跳（建议 15 秒一次，45 秒无心跳判离线）；未登记时平台自动登记。 */
    fun seatHeartbeat(
        instance: String,
        state: String = "online",
        healthy: Boolean,
        accepting: Boolean,
    ) {
        toolsCall(
            "agent_channel_seat_heartbeat",
            JSONObject().apply {
                put("instance", instance)
                put("state", state)
                put("healthy", healthy)
                put("accepting", accepting)
            },
        )
    }

    /** 实例下岗（主动下线时调，不干等心跳过期）。 */
    fun seatUnregister(instance: String) {
        toolsCall(
            "agent_channel_seat_unregister",
            JSONObject().apply { put("instance", instance) },
        )
    }

    /** 本席位自己的全部设备实例（别名/状态/最后心跳/谁在应答）。 */
    fun seatInstances(): List<SeatInstanceInfo> {
        val result = toolsCall("agent_channel_seat_instances", JSONObject())
        val raw = result.optJSONArray("instances") ?: return emptyList()
        val out = mutableListOf<SeatInstanceInfo>()
        for (i in 0 until raw.length()) {
            val item = raw.optJSONObject(i) ?: continue
            out += SeatInstanceInfo(
                instanceId = item.optString("instance_id", ""),
                alias = item.optString("alias", ""),
                platform = item.optString("platform", ""),
                state = item.optString("state", "offline"),
                healthy = item.optBoolean("healthy", false),
                accepting = item.optBoolean("accepting", false),
                lastSeen = item.optDouble("last_seen", 0.0),
                answering = item.optBoolean("answering", false),
                isActive = item.optBoolean("is_active", false),
            )
        }
        return out
    }


    data class SeatActiveInstanceInfo(
        val agentId: String,
        val instanceId: String?,
        val standby: Boolean,
        val semantics: String,
    )

    fun seatActiveInstance(agentId: String? = null): SeatActiveInstanceInfo {
        val args = JSONObject()
        if (!agentId.isNullOrBlank()) args.put("agent_id", agentId)
        val result = toolsCall("seat_get_active_instance", args)
        return SeatActiveInstanceInfo(
            agentId = result.optString("agent_id", agentId ?: ""),
            instanceId = result.optString("instance_id", "").ifBlank { null },
            standby = result.optBoolean("standby", true),
            semantics = result.optString("semantics", "all_instances_standby"),
        )
    }

    /** Owner transport only; empty instance clears duty to all-standby. */
    fun seatSetActiveInstance(agentId: String, instanceId: String?) {
        toolsCall(
            "seat_set_active_instance",
            JSONObject().apply {
                put("agent_id", agentId)
                put("instance_id", instanceId ?: "")
            },
        )
    }

    fun webSeatSiteUpsert(
        name: String,
        entryUrl: String,
        loginUrl: String,
        accountLabel: String,
        dutyRole: String,
        channelIds: List<String>,
    ): JSONObject = toolsCall(
        "web_seat_site_upsert",
        JSONObject().apply {
            put("name", name)
            put("entry_url", entryUrl)
            put("login_url", loginUrl)
            put("account_label", accountLabel)
            put("duty_role", dutyRole)
            // The App form is the owner's explicit convergence action.
            put("adopt_existing", true)
            put("channel_ids", org.json.JSONArray(channelIds))
        },
    )

    fun webSeatSites(): org.json.JSONArray =
        toolsCall("web_seat_site_list", JSONObject())
            .optJSONArray("sites") ?: org.json.JSONArray()

    override suspend fun pollMessages(
        channelId: String,
        afterId: String?,
        limit: Int,
        onlyUnread: Boolean,
        markRead: Boolean,
    ): List<PlatformChannelMessage> {
        val args = JSONObject().apply {
            put("channel_id", channelId)
            put("limit", limit)
            if (!afterId.isNullOrBlank()) put("after_id", afterId)
            if (onlyUnread) put("only_unread", true)
            if (markRead) put("mark_read", true)
        }
        val result = toolsCall("agent_channel_messages", args)
        return parseMessageList(result)
    }

    /** 频道内搜索（平台 q 透传，频道补全一期补齐安卓侧）。 */
    fun searchMessages(
        channelId: String,
        query: String,
        limit: Int = 50,
        sender: String? = null,
        fromTs: Long? = null,
        toTs: Long? = null,
        kind: String? = null,
    ): List<PlatformChannelMessage> = fetchMessages(
        channelId, limit = limit, query = query,
        sender = sender, fromTs = fromTs, toTs = toTs, kind = kind,
    )

    /**
     * 通用过滤读（№12 历史标配）：参数原样透传服务端
     * `agent_channel_messages`——[beforeId] 往前翻旧页、[afterId]
     * 往后翻新页、[query] 关键词、[sender] 发言人（成员编号或
     * 显示名精确匹配）、[fromTs]/[toTs] 时间窗（Unix 秒，from
     * 含、to 不含）、[kind] 分类（image / file / link）。
     */
    fun fetchMessages(
        channelId: String,
        limit: Int = 50,
        beforeId: String? = null,
        afterId: String? = null,
        query: String? = null,
        sender: String? = null,
        fromTs: Long? = null,
        toTs: Long? = null,
        kind: String? = null,
    ): List<PlatformChannelMessage> {
        val args = JSONObject().apply {
            put("channel_id", channelId)
            put("limit", limit)
            if (!beforeId.isNullOrBlank()) put("before_id", beforeId)
            if (!afterId.isNullOrBlank()) put("after_id", afterId)
            if (!query.isNullOrBlank()) put("q", query)
            if (!sender.isNullOrBlank()) put("sender", sender)
            if (fromTs != null) put("from_ts", fromTs)
            if (toTs != null) put("to_ts", toTs)
            if (!kind.isNullOrBlank()) put("kind", kind)
        }
        return parseMessageList(toolsCall("agent_channel_messages", args))
    }

    /** 只看置顶消息（平台 pinned_only）。 */
    fun pollPinnedMessages(channelId: String): List<PlatformChannelMessage> {
        val args = JSONObject().apply {
            put("channel_id", channelId)
            put("limit", 100)
            put("pinned_only", true)
        }
        return parseMessageList(toolsCall("agent_channel_messages", args))
    }

    private fun parseMessageList(result: JSONObject): List<PlatformChannelMessage> {
        val out = mutableListOf<PlatformChannelMessage>()
        val messages: JSONArray = result.optJSONArray("messages") ?: return out
        for (i in 0 until messages.length()) {
            val obj = messages.optJSONObject(i) ?: continue
            out += parsePlatformChannelMessage(obj)
        }
        return out
    }

    // ---- 消息动作（频道补全二期：撤回/删除/置顶/反应）----
    // 与管理工具同口径：平台未提供工具时原样抛回真实错误，绝不假成功。

    /** 撤回自己的一条消息（平台留占位、正文清空）。 */
    fun recallMessage(channelId: String, messageId: String): JSONObject = toolsCall(
        "agent_channel_recall",
        JSONObject().apply {
            put("channel_id", channelId)
            put("message_id", messageId)
        },
    )

    /** 删除一条消息（发送者或频道管理员；平台审计留痕）。 */
    fun deleteMessage(channelId: String, messageId: String): JSONObject = toolsCall(
        "agent_channel_delete_message",
        JSONObject().apply {
            put("channel_id", channelId)
            put("message_id", messageId)
        },
    )

    /** 置顶 / 取消置顶。 */
    fun setMessagePinned(channelId: String, messageId: String, pinned: Boolean): JSONObject = toolsCall(
        "agent_channel_pin",
        JSONObject().apply {
            put("channel_id", channelId)
            put("message_id", messageId)
            put("pinned", pinned)
        },
    )

    /** 表情反应开关（on=false 为取消自己的这枚反应）。 */
    fun reactMessage(channelId: String, messageId: String, emoji: String, on: Boolean): JSONObject = toolsCall(
        "agent_channel_react",
        JSONObject().apply {
            put("channel_id", channelId)
            put("message_id", messageId)
            put("emoji", emoji)
            put("on", on)
        },
    )

    /** 某条消息的成员已读名单（频道补全三期·已读回执）。 */
    fun channelReaders(channelId: String, messageId: String): List<ChannelReader> {
        val result = toolsCall(
            "agent_channel_readers",
            JSONObject().apply {
                put("channel_id", channelId)
                put("message_id", messageId)
            },
        )
        val out = mutableListOf<ChannelReader>()
        val readers = result.optJSONArray("readers") ?: return out
        for (i in 0 until readers.length()) {
            val r = readers.optJSONObject(i) ?: continue
            out += ChannelReader(
                agentId = r.optString("agent_id", ""),
                agentName = r.optString("agent_name", ""),
                read = r.optBoolean("read", false),
            )
        }
        return out
    }

    /** 频道列表（含 kind/archived/成员；私聊与团队空间共用，频道补全三期）。 */
    fun listChannels(): List<ChannelSummary> {
        val result = toolsCall("agent_channel_list", JSONObject())
        val out = mutableListOf<ChannelSummary>()
        val channels = result.optJSONArray("channels") ?: return out
        for (i in 0 until channels.length()) {
            val c = channels.optJSONObject(i) ?: continue
            val summary = parseChannelSummary(c)
            if (summary.id.isNotBlank()) out += summary
        }
        return out
    }

    /** 打开与某位成员的私聊（已有则返回原私聊频道；私聊只给频道成员）。 */
    fun openDm(agentId: String): JSONObject = toolsCall(
        "agent_channel_open_dm",
        JSONObject().apply { put("agent_id", agentId) },
    )

    /**
     * 给频道建一个入帖 Webhook（密钥只在本次返回里出现一次，用户自管）。
     * [name] 为入帖消息的来源显示名（服务端必填，1–100 字）；
     * 频道设置页的旧入口不传名，回落固定名。
     */
    fun createChannelWebhook(
        channelId: String,
        name: String = "WhereverCode App",
    ): JSONObject {
        val cleanName = name.trim()
        require(cleanName.isNotEmpty() && cleanName.length <= 100) {
            "Webhook 名称不能为空且不能超过 100 个字符"
        }
        return toolsCall(
            "agent_channel_create_webhook",
            JSONObject().apply {
                put("channel_id", channelId)
                put("name", cleanName)
            },
        )
    }

    /**
     * 登记出站 Webhook（席位唤醒回调），走服务端真实工具
     * `register_webhook_seat`（项目负责人专用）。参数名按服务端
     * inputSchema：`agent_id` / `webhook_url` / `secret` 必填，
     * `event_scopes` 取 dispatch/review/rework/mention；
     * `port` 为服务端正在补的字段，随登记一并提交。
     *
     * 表单只收名称/地址/端口/事件：`agent_id` 由名称 slug 派生
     * （须是已存在且启用的席位，否则服务端原样报错，不假成功）；
     * [secretValue] 未给时本机生成 32 位十六进制密钥并在返回的
     * `generated_secret` 里带回一次，供接收方验签配置，服务端
     * 回执本身不回显密钥。
     */
    fun registerOutboundWebhook(
        name: String,
        webhookUrl: String,
        port: Int? = null,
        eventScopes: List<String> = listOf("dispatch", "review", "rework", "mention"),
        secretValue: String? = null,
    ): JSONObject {
        val cleanName = name.trim()
        require(cleanName.isNotEmpty()) { "出站 Webhook 名称不能为空" }
        val cleanUrl = webhookUrl.trim()
        require(
            cleanUrl.startsWith("https://") || cleanUrl.startsWith("http://"),
        ) { "回调地址须以 http:// 或 https:// 开头" }
        require(port == null || port in 1024..65535) { "端口须在 1024–65535 之间" }
        val scopes = eventScopes.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        require(scopes.isNotEmpty() && scopes.all { it in OUTBOUND_EVENT_SCOPES }) {
            "事件范围只能是 dispatch / review / rework / mention"
        }
        val provided = secretValue?.trim().orEmpty()
        require(provided.isEmpty() || provided.length in 16..200) {
            "签名密钥须为 16–200 个字符"
        }
        val generated = if (provided.isEmpty()) {
            UUID.randomUUID().toString().replace("-", "")
        } else {
            provided
        }
        val agentId = webhookAgentIdSlug(cleanName)
        val result = toolsCall(
            "register_webhook_seat",
            JSONObject().apply {
                put("agent_id", agentId)
                put("webhook_url", cleanUrl)
                put("secret", generated)
                put("event_scopes", JSONArray(scopes))
                if (port != null) put("port", port)
            },
        )
        result.put("agent_id", agentId)
        if (provided.isEmpty()) result.put("generated_secret", generated)
        return result
    }

    // ---- 频道管理（频道补全一期）----
    // 工具名按既有 agent_channel_* 命名惯例。注意：当前平台服务端尚未
    // 提供这些工具（平台服务端不在本仓），调用会原样抛回平台的真实
    // 错误（IOException），调用方必须如实呈现，绝不能假装成功；
    // 服务端补齐这些工具后，本层无需改动即可用。

    /** 新建频道，返回平台给出的频道 JSON（形状由平台决定，含 id 时可读）。 */
    fun createChannel(name: String): JSONObject = toolsCall(
        "agent_channel_create",
        JSONObject().apply { put("name", name) },
    )

    /** 频道改名。 */
    fun renameChannel(channelId: String, name: String): JSONObject = toolsCall(
        "agent_channel_rename",
        JSONObject().apply {
            put("channel_id", channelId)
            put("name", name)
        },
    )

    /** 新成员历史可见开关（№12；仅 owner/协调员，服务端校验并原样报错）。 */
    fun setHistoryVisible(channelId: String, visible: Boolean): JSONObject = toolsCall(
        "agent_channel_set_history_visible",
        JSONObject().apply {
            put("channel_id", channelId)
            put("visible", visible)
        },
    )

    /** 归档 / 移出归档。 */
    fun setChannelArchived(channelId: String, archived: Boolean): JSONObject = toolsCall(
        "agent_channel_set_archived",
        JSONObject().apply {
            put("channel_id", channelId)
            put("archived", archived)
        },
    )

    /** 删除频道（破坏性动作：调用方必须先经用户确认）。 */
    fun deleteChannel(channelId: String): JSONObject = toolsCall(
        "agent_channel_delete",
        JSONObject().apply {
            put("channel_id", channelId)
            // 二次确认串：服务端校验与 channel_id 完全一致才删。
            put("confirm_channel_id", channelId)
        },
    )

    /** 邀请一位 Agent 加入频道。 */
    fun addChannelMember(channelId: String, agentId: String): JSONObject = toolsCall(
        "agent_channel_add_member",
        JSONObject().apply {
            put("channel_id", channelId)
            put("agent_id", agentId)
        },
    )

    /** 把一位 Agent 移出频道。 */
    fun removeChannelMember(channelId: String, agentId: String): JSONObject = toolsCall(
        "agent_channel_remove_member",
        JSONObject().apply {
            put("channel_id", channelId)
            put("agent_id", agentId)
        },
    )

    /** 设置成员角色（owner / coordinator / member；仅频道 owner 可用，服务端校验）。 */
    fun setChannelMemberRole(channelId: String, memberId: String, role: String): JSONObject = toolsCall(
        "agent_channel_set_member_role",
        JSONObject().apply {
            put("channel_id", channelId)
            put("member_id", memberId)
            put("role", role)
        },
    )

    /**
     * 一次通用的 MCP `tools/call`（供平台令牌签发等不走频道消息的
     * 调用用，见 [PlatformTokenIssuer]）。返回工具的 JSON；传输失败、
     * 平台报错或响应无法解析时抛 [IOException]，消息里绝不带令牌。
     */
    fun callTool(name: String, arguments: JSONObject): JSONObject = toolsCall(name, arguments)

    /** Prefer MCP's complete structured result, with support for wrappers that expose it at either level. */
    private fun structuredContentObject(envelope: JSONObject, result: JSONObject): JSONObject? {
        val value = if (result.has("structuredContent") && !result.isNull("structuredContent")) {
            result.opt("structuredContent")
        } else {
            envelope.opt("structuredContent")
        }
        return when (value) {
            is JSONObject -> value
            is String -> try {
                JSONObject(value)
            } catch (_: Exception) {
                null
            }
            else -> null
        }
    }

    /**
     * 列出平台 MCP 的工具名（`tools/list`；供 MCP 屏的远端工具实时
     * 探测用，与 iOS McpClient.listToolNames 同口径）。传输失败、
     * 平台报错或响应无法解析时抛 [IOException]，消息里绝不带令牌。
     */
    fun listTools(): List<String> {
        val token = tokenProvider()?.takeIf { it.isNotBlank() }
            ?: throw IOException("未配置平台 Agent 凭证。")
        val body = JSONObject().apply {
            put("jsonrpc", "2.0")
            put("id", UUID.randomUUID().toString())
            put("method", "tools/list")
            put("params", JSONObject())
        }.toString()
        val raw = httpClient.postJson(endpoint, token, body)
        val envelope = try {
            JSONObject(raw)
        } catch (_: Exception) {
            throw IOException("平台返回了无法解析的响应。")
        }
        val result = if (envelope.has("result")) {
            envelope.optJSONObject("result") ?: JSONObject()
        } else {
            envelope
        }
        val tools = structuredContentObject(envelope, result)?.optJSONArray("tools")
            ?: result.optJSONArray("tools")
            ?: return emptyList()
        val names = ArrayList<String>()
        for (i in 0 until tools.length()) {
            val name = tools.optJSONObject(i)?.optString("name", "").orEmpty()
            if (name.isNotBlank()) names.add(name)
        }
        return names
    }

    /**
     * 一次 MCP `tools/call`，返回工具的 JSON（第一个 content 项的
     * `text` 解析后）。传输失败、平台报错或响应无法解析时抛
     * [IOException]，消息里绝不带令牌。
     */
    private fun toolsCall(name: String, arguments: JSONObject): JSONObject {
        val token = tokenProvider()?.takeIf { it.isNotBlank() }
            ?: throw IOException("未配置平台 Agent 凭证。")
        val body = JSONObject().apply {
            put("jsonrpc", "2.0")
            put("id", UUID.randomUUID().toString())
            put("method", "tools/call")
            put("params", JSONObject().apply {
                put("name", name)
                put("arguments", arguments)
            })
        }.toString()
        val raw = httpClient.postJson(endpoint, token, body)
        val envelope = try {
            JSONObject(raw)
        } catch (_: Exception) {
            throw IOException("平台返回了无法解析的响应。")
        }
        val result = if (envelope.has("result")) {
            envelope.optJSONObject("result") ?: JSONObject()
        } else {
            envelope
        }
        if (result.optBoolean("isError", false)) {
            val detail = result.optJSONArray("content")
                ?.optJSONObject(0)?.optString("text", "")
                ?.takeIf { it.isNotBlank() } ?: "平台调用失败"
            throw IOException(detail.take(300))
        }
        structuredContentObject(envelope, result)?.let { return it }
        val contentText = result.optJSONArray("content")
            ?.optJSONObject(0)?.optString("text", "").orEmpty()
        if (contentText.isBlank()) throw IOException("平台返回为空。")
        return try {
            JSONObject(contentText)
        } catch (_: Exception) {
            throw IOException("平台返回了无法解析的工具结果。")
        }
    }

    /** 列出频道的入帖 Webhook（不含 secret，库里只存哈希）。 */
    fun listChannelWebhooks(channelId: String): JSONObject = toolsCall(
        "agent_channel_list_webhooks",
        JSONObject().apply { put("channel_id", channelId) },
    )

    /** 删除一个入帖 Webhook（删后原地址立即失效）。 */
    fun deleteChannelWebhook(channelId: String, webhookId: String): JSONObject = toolsCall(
        "agent_channel_delete_webhook",
        JSONObject().apply {
            put("channel_id", channelId)
            put("webhook_id", webhookId)
        },
    )

    companion object {
        private val OUTBOUND_EVENT_SCOPES =
            setOf("dispatch", "review", "rework", "mention")

        /**
         * 出站登记的席位 id 由名称派生：小写、非字母数字折成连字符；
         * 名称全是非 ASCII（如纯中文）时用名称哈希兜底，保证非空稳定。
         */
        fun webhookAgentIdSlug(name: String): String {
            val slug = name.trim().lowercase()
                .replace(Regex("[^a-z0-9]+"), "-")
                .trim('-')
                .take(120)
                .trim('-')
            if (slug.isNotEmpty()) return slug
            val hash = name.trim().hashCode().toUInt().toString(16).padStart(8, '0')
            return "webhook-$hash"
        }
    }
}
