package wherevercode.agent.ui.supervisor

import org.json.JSONObject

/**
 * 会话直播（轮询快照）数据面：模型、解析与 payload 构建均为纯函数，可单测。
 *
 * 平台契约：
 * - `session_live_snapshot {agent_id, after_seq?, limit?}` 返回会话、帧、最近输入与任务动态；
 * - `session_live_input {agent_id, kind, text?, x?, y?, key?, session_id?, idempotency_key?}`
 *   下发指令 / 点按（x/y 为 0..1 归一化坐标）/ 按键。
 *
 * 这是轮询刷新，不是推送直播；界面文案须如实标注。时间字段平台可能给数值或字符串，
 * 这里统一保留为字符串原样展示，不臆测时区或格式。
 */
enum class SessionLiveInputKind(val wireName: String) {
    INSTRUCTION("instruction"),
    TAP("tap"),
    KEY("key"),
}

data class SessionLiveSession(
    val sessionId: String,
    val title: String?,
    val state: String?,
    val startedAt: String?,
    val lastFrameAt: String?,
    val lastSeq: Long?,
)

data class SessionLiveFrame(
    val seq: Long,
    val kind: String?,
    val text: String,
    val at: String?,
    val source: String?,
)

data class SessionLiveInputRecord(
    val inputId: String,
    val kind: String?,
    val status: String?,
    val createdAt: String?,
    val deliveredAt: String?,
    val ackedAt: String?,
)

data class SessionLiveActivity(
    val taskId: String?,
    val title: String?,
    val kind: String?,
    val text: String,
    val at: String?,
)

data class SessionLiveSnapshot(
    val agentId: String,
    val session: SessionLiveSession?,
    val frames: List<SessionLiveFrame>,
    val nextAfterSeq: Long?,
    val inputs: List<SessionLiveInputRecord>,
    val activity: List<SessionLiveActivity>,
    val asOf: String?,
)

data class SessionLiveInputResult(
    val ok: Boolean,
    val inputId: String?,
    val agentId: String?,
    val kind: String?,
    val status: String?,
    val createdAt: String?,
    val replayed: Boolean,
)

object SessionLivePayload {
    fun buildSnapshotArgs(agentId: String, afterSeq: Long? = null, limit: Int? = null): JSONObject {
        require(agentId.isNotBlank()) { "agent_id 不能为空" }
        val args = JSONObject().put("agent_id", agentId.trim())
        afterSeq?.let { args.put("after_seq", it) }
        limit?.let {
            require(it > 0) { "limit 必须为正数" }
            args.put("limit", it)
        }
        return args
    }

    fun buildInputArgs(
        agentId: String,
        kind: SessionLiveInputKind,
        text: String? = null,
        x: Double? = null,
        y: Double? = null,
        key: String? = null,
        sessionId: String? = null,
        idempotencyKey: String? = null,
    ): JSONObject {
        require(agentId.isNotBlank()) { "agent_id 不能为空" }
        val args = JSONObject()
            .put("agent_id", agentId.trim())
            .put("kind", kind.wireName)
        when (kind) {
            SessionLiveInputKind.INSTRUCTION -> {
                val value = text?.trim().orEmpty()
                require(value.isNotEmpty()) { "指令文本不能为空" }
                args.put("text", value)
            }
            SessionLiveInputKind.TAP -> {
                require(x != null && y != null) { "点按必须带 x/y 坐标" }
                require(x in 0.0..1.0 && y in 0.0..1.0) { "点按坐标必须在 0..1 之间" }
                args.put("x", x).put("y", y)
            }
            SessionLiveInputKind.KEY -> {
                val value = key?.trim().orEmpty()
                require(value.isNotEmpty()) { "按键不能为空" }
                args.put("key", value)
            }
        }
        sessionId?.trim()?.takeIf { it.isNotEmpty() }?.let { args.put("session_id", it) }
        idempotencyKey?.trim()?.takeIf { it.isNotEmpty() }?.let { args.put("idempotency_key", it) }
        return args
    }
}

object SessionLiveJson {
    fun parseSnapshot(root: JSONObject): SessionLiveSnapshot {
        val sessionObj = root.optJSONObject("session")
        val session = sessionObj?.let {
            SessionLiveSession(
                sessionId = stringOrNull(it, "session_id").orEmpty(),
                title = stringOrNull(it, "title"),
                state = stringOrNull(it, "state"),
                startedAt = stringOrNull(it, "started_at"),
                lastFrameAt = stringOrNull(it, "last_frame_at"),
                lastSeq = longOrNull(it, "last_seq"),
            )
        }
        val frames = mutableListOf<SessionLiveFrame>()
        root.optJSONArray("frames")?.let { arr ->
            for (i in 0 until arr.length()) {
                val item = arr.optJSONObject(i) ?: continue
                frames += SessionLiveFrame(
                    seq = longOrNull(item, "seq") ?: continue,
                    kind = stringOrNull(item, "kind"),
                    text = stringOrNull(item, "text").orEmpty(),
                    at = stringOrNull(item, "at"),
                    source = stringOrNull(item, "source"),
                )
            }
        }
        val inputs = mutableListOf<SessionLiveInputRecord>()
        root.optJSONArray("inputs")?.let { arr ->
            for (i in 0 until arr.length()) {
                val item = arr.optJSONObject(i) ?: continue
                inputs += SessionLiveInputRecord(
                    inputId = stringOrNull(item, "input_id").orEmpty(),
                    kind = stringOrNull(item, "kind"),
                    status = stringOrNull(item, "status"),
                    createdAt = stringOrNull(item, "created_at"),
                    deliveredAt = stringOrNull(item, "delivered_at"),
                    ackedAt = stringOrNull(item, "acked_at"),
                )
            }
        }
        val activity = mutableListOf<SessionLiveActivity>()
        root.optJSONArray("activity")?.let { arr ->
            for (i in 0 until arr.length()) {
                val item = arr.optJSONObject(i) ?: continue
                activity += SessionLiveActivity(
                    taskId = stringOrNull(item, "task_id"),
                    title = stringOrNull(item, "title"),
                    kind = stringOrNull(item, "kind"),
                    text = stringOrNull(item, "text").orEmpty(),
                    at = stringOrNull(item, "at"),
                )
            }
        }
        return SessionLiveSnapshot(
            agentId = stringOrNull(root, "agent_id").orEmpty(),
            session = session,
            frames = frames.sortedBy { it.seq },
            nextAfterSeq = longOrNull(root, "next_after_seq"),
            inputs = inputs,
            activity = activity,
            asOf = stringOrNull(root, "as_of"),
        )
    }

    fun parseInputResult(root: JSONObject): SessionLiveInputResult = SessionLiveInputResult(
        ok = if (root.has("ok") && !root.isNull("ok")) root.optBoolean("ok", false) else false,
        inputId = stringOrNull(root, "input_id"),
        agentId = stringOrNull(root, "agent_id"),
        kind = stringOrNull(root, "kind"),
        status = stringOrNull(root, "status"),
        createdAt = stringOrNull(root, "created_at"),
        replayed = root.optBoolean("replayed", false),
    )

    private fun stringOrNull(obj: JSONObject, key: String): String? {
        if (!obj.has(key) || obj.isNull(key)) return null
        val value = obj.opt(key) ?: return null
        val text = when (value) {
            is String -> value
            is Number, is Boolean -> value.toString()
            else -> return null
        }
        return text.takeIf { it.isNotBlank() }
    }

    private fun longOrNull(obj: JSONObject, key: String): Long? {
        if (!obj.has(key) || obj.isNull(key)) return null
        return when (val value = obj.opt(key)) {
            is Number -> value.toLong()
            is String -> value.trim().toLongOrNull()
            else -> null
        }
    }
}

/** 把画面区内的像素点按换算为 0..1 归一化坐标；尺寸无效时返回 null。 */
fun normalizeSessionLiveTap(offsetX: Float, offsetY: Float, widthPx: Int, heightPx: Int): Pair<Double, Double>? {
    if (widthPx <= 0 || heightPx <= 0) return null
    val x = (offsetX / widthPx).toDouble().coerceIn(0.0, 1.0)
    val y = (offsetY / heightPx).toDouble().coerceIn(0.0, 1.0)
    return x to y
}

/** 增量轮询合并帧：按 seq 去重、升序，只保留最近 [cap] 帧。 */
fun mergeSessionLiveFrames(
    existing: List<SessionLiveFrame>,
    incoming: List<SessionLiveFrame>,
    cap: Int = 100,
): List<SessionLiveFrame> {
    val bySeq = LinkedHashMap<Long, SessionLiveFrame>()
    (existing + incoming).forEach { bySeq[it.seq] = it }
    val merged = bySeq.values.sortedBy { it.seq }
    return if (cap > 0 && merged.size > cap) merged.takeLast(cap) else merged
}
