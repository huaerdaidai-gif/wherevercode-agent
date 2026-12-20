package wherevercode.agent.brain.muse

import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import wherevercode.agent.brain.BrainAdapter
import wherevercode.agent.brain.BrainCapabilities
import wherevercode.agent.brain.BrainEvent
import wherevercode.agent.brain.BrainKind
import wherevercode.agent.brain.ChatRequest
import wherevercode.agent.brain.ModelInfo
import wherevercode.agent.core.agent.PlatformAgent
import wherevercode.agent.core.agent.PlatformChannelTransport

/**
 * Muse seat adapter for the existing BrainEngine. Each inference request is
 * posted to the user's currently selected platform channel with a structured
 * recipient mention; the adapter waits for the seat reply before returning.
 * Platform credentials are obtained from the app's existing Keystore store.
 */
private class MuseSeatBrainException(
    val code: String,
    message: String,
    val retryable: Boolean,
) : Exception(message)

class MuseSeatBrainAdapter(
    private val seatAgentIdProvider: () -> String?,
    private val channelIdProvider: () -> String?,
    private val transportProvider: () -> PlatformChannelTransport?,
    private val timeoutMillis: Long = DEFAULT_TIMEOUT_MILLIS,
    private val pollIntervalMillis: Long = DEFAULT_POLL_INTERVAL_MILLIS,
) : BrainAdapter {

    override val adapterId: String = ADAPTER_ID
    override val kind: BrainKind = BrainKind.PLATFORM_AGENT
    override val label: String = "Muse 席位"

    override fun capabilities() = BrainCapabilities(
        streaming = false,
        toolCalling = true,
        vision = false,
        maxContextTokens = null,
        notes = "经当前平台频道以结构化 mentions 定向派给 Muse 席位并等待回复（最长 180 秒）。工具调用由 BrainEngine 在本机执行，沿用现有 96 项工具注册表与审批策略；平台凭证沿用本机 Keystore。",
    )

    override suspend fun validateCredentials(): Result<Unit> = runCatching {
        val seat = nonBlank(seatAgentIdProvider())
            ?: throw notConfigured("请在大脑设置中填写 Muse 席位 Agent ID。")
        val channel = nonBlank(channelIdProvider())
            ?: throw notConfigured("尚未选择平台频道：请先在连接平台设置中选择频道。")
        val transport = transportProvider()
            ?: throw notConfigured("平台频道未就绪：请检查平台地址与本机凭证。")
        transport.pollMessages(channel, null, limit = 1)
        // Keep the local reference to make a completely empty target fail before I/O.
        seat.length
    }.map { Unit }

    override suspend fun listModels(): Result<List<ModelInfo>> {
        val seat = nonBlank(seatAgentIdProvider())
            ?: return Result.failure(notConfigured("未配置 Muse 席位 Agent ID。"))
        return Result.success(listOf(ModelInfo(id = seat, displayName = "Muse 席位 · $seat")))
    }

    override fun chatStream(request: ChatRequest): Flow<BrainEvent> = flow {
        try {
            val seat = nonBlank(seatAgentIdProvider())
                ?: throw notConfigured("未配置 Muse 席位 Agent ID。")
            val channel = nonBlank(channelIdProvider())
                ?: throw notConfigured("尚未选择平台频道。")
            val transport = transportProvider()
                ?: throw notConfigured("平台频道未就绪：请检查平台地址与本机凭证。")
            val requestId = java.util.UUID.randomUUID().toString()
            val prompt = renderPrompt(request, seat, requestId)
            if (prompt.length > MAX_POST_LENGTH) {
                throw notConfigured("本轮上下文过长（${prompt.length} 字）；平台频道单条消息上限为 $MAX_POST_LENGTH 字，请缩短对话后重试。")
            }

            // Snapshot the latest message before dispatch to avoid accepting an
            // unrelated earlier response from the same seat.
            val baseline = transport.pollMessages(channel, null, limit = 1)
            val cursor = baseline.lastOrNull()?.id
            val postedId = transport.postMessage(channel, prompt, mentions = listOf(seat))
            val afterId = postedId.takeIf { it.isNotBlank() } ?: cursor

            val reply = withTimeoutOrNull(timeoutMillis) {
                while (true) {
                    val messages = transport.pollMessages(channel, afterId, limit = 50)
                    val found = messages.firstOrNull { message ->
                        isFromSeat(message.agentId, message.agentName, seat) &&
                            isCorrelatedReply(message.replyTo, postedId, message.text, requestId)
                    }
                    if (found != null) return@withTimeoutOrNull found
                    delay(pollIntervalMillis)
                }
                @Suppress("UNREACHABLE_CODE")
                null
            }
            if (reply == null) {
                emit(BrainEvent.Error(
                    code = "muse_seat_timeout",
                    message = "Muse 席位在 ${timeoutMillis / 1000} 秒内没有回复；请检查席位在线状态、频道成员关系与 mentions 路由。",
                    retryable = true,
                ))
                emit(BrainEvent.Done("error"))
                return@flow
            }
            parseReply(reply.text, request).forEach { emit(it) }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            val brainError = e as? MuseSeatBrainException
            emit(BrainEvent.Error(
                code = brainError?.code ?: "muse_seat_dispatch_failed",
                message = brainError?.message ?: "Muse 席位派发失败：${e.message ?: e.javaClass.simpleName}",
                retryable = brainError?.retryable ?: true,
            ))
            emit(BrainEvent.Done("error"))
        }
    }

    private fun isCorrelatedReply(
        replyTo: String?,
        postedId: String,
        text: String,
        requestId: String,
    ): Boolean {
        val echoedRequestId = extractRequestId(text)
        if (echoedRequestId != null && echoedRequestId != requestId) return false
        if (postedId.isNotBlank()) {
            return replyTo == postedId || (replyTo == null && echoedRequestId == requestId)
        }
        return replyTo == null && echoedRequestId == requestId
    }

    private fun extractRequestId(raw: String): String? {
        val body = raw.trim().removeSurrounding("```json", "```").removeSurrounding("```", "```").trim()
        return runCatching { JSONObject(body).optString("request_id").takeIf { it.isNotBlank() } }.getOrNull()
    }

    private fun parseReply(raw: String, request: ChatRequest): List<BrainEvent> {
        val body = raw.trim().removeSurrounding("```json", "```").removeSurrounding("```", "```").trim()
        val obj = runCatching { JSONObject(body) }.getOrNull()
        val type = obj?.optString("type").orEmpty()
        if (type == "tool_call" || type == "tool_use") {
            val name = obj?.optString("name")?.takeIf { it.isNotBlank() }
            if (name == null || request.tools.none { it.name == name }) {
                return listOf(
                    BrainEvent.Error(
                        "muse_seat_tool_not_allowed",
                        "Muse 席位返回了未注册的工具名，已由本机工具注册表拒绝。",
                        false,
                    ),
                    BrainEvent.Done("error"),
                )
            }
            val args = obj?.optJSONObject("arguments") ?: obj?.optJSONObject("input") ?: JSONObject()
            val arguments = mutableMapOf<String, Any?>()
            args.keys().forEach { key -> arguments[key] = args.opt(key) }
            val id = obj?.optString("id")?.takeIf { it.isNotBlank() } ?: "muse-seat-${java.util.UUID.randomUUID()}"
            return listOf(BrainEvent.ToolCall(id, name, arguments), BrainEvent.Done("tool_calls"))
        }
        val text = obj?.optString("content")?.takeIf { it.isNotEmpty() }
            ?: obj?.optString("text")?.takeIf { it.isNotEmpty() }
            ?: raw
        return listOf(BrainEvent.TextDelta(text), BrainEvent.Done("stop"))
    }

    private fun isFromSeat(agentId: String, agentName: String, seatId: String): Boolean =
        agentId == seatId || PlatformAgent.sameAgent(agentName, seatId)

    private fun renderPrompt(request: ChatRequest, seat: String, requestId: String): String {
        val toolNames = request.tools.joinToString(",") { it.name }.take(1_400)
        val system = request.messages.asSequence()
            .filter { it.role == "system" }
            .map { it.content.trim() }
            .filter { it.isNotEmpty() }
            .joinToString("\n")
            .take(500)
        val history = request.messages.asSequence()
            .filter { it.role != "system" }
            .toList()
            .takeLast(8)
            .mapIndexed { index, message ->
                val isLatest = index == request.messages.count { it.role != "system" } - 1
                val text = if (isLatest) message.content.take(1_400) else message.content.take(240)
                buildString {
                    append(message.role).append(": ").append(text)
                    message.toolCallId?.let { append(" [tool_call_id=").append(it).append(']') }
                    message.name?.let { append(" [name=").append(it).append(']') }
                    if (message.toolCalls.isNotEmpty()) {
                        append(" [tool_calls=")
                        append(message.toolCalls.joinToString(",") {
                            "{id=${it.id},name=${it.name},arguments=${it.argumentsJson}}"
                        })
                        append(']')
                    }
                }
            }
        return buildString {
            append("[MuseSeatBrain v1] request_id=").append(requestId).append('\n')
            append("You are Muse seat ").append(seat).append(". Answer the app inference request.\n")
            append("Return exactly one JSON object with top-level request_id equal to the request_id above in every response; final {\"type\":\"final\",\"content\":\"...\"}; tool {\"type\":\"tool_call\",\"id\":\"call-id\",\"name\":\"tool_name\",\"arguments\":{...}}. Use only listed tool names, one call at a time. Tool execution and approvals are local.\n")
            if (toolNames.isNotBlank()) append("TOOLS: ").append(toolNames).append('\n')
            if (system.isNotBlank()) append("SYSTEM: ").append(system).append('\n')
            append("CONVERSATION:\n").append(history.joinToString("\n"))
        }
    }

    private fun notConfigured(message: String) =
        MuseSeatBrainException("muse_seat_not_configured", message, false)

    private fun nonBlank(value: String?): String? = value?.trim()?.takeIf { it.isNotEmpty() }

    companion object {
        const val ADAPTER_ID = "muse-seat"
        const val BRAIN_ID = "muse-seat"
        const val LEGACY_BRAIN_ID = "muse-spark"
        const val MAX_POST_LENGTH = 20_000
        const val DEFAULT_TIMEOUT_MILLIS = 180_000L
        const val DEFAULT_POLL_INTERVAL_MILLIS = 1_500L
    }
}
