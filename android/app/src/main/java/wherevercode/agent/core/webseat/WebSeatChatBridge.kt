package wherevercode.agent.core.webseat

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import wherevercode.agent.core.agent.AgentRecord
import wherevercode.agent.core.agent.PlatformAgent
import wherevercode.agent.core.agent.PlatformChannelMcpTransport
import wherevercode.agent.core.agent.PlatformChannelMessage
import wherevercode.agent.core.agent.PlatformChatEvent
import wherevercode.agent.core.agent.PlatformChatPort

/**
 * 网页席位聊天桥接——对话消息 → 席位私聊往返（WhereverCode，2026-11-29）。
 *
 * 与 [wherevercode.agent.core.agent.PlatformAgentChatBridge] 对称、
 * 共用 [PlatformChatPort] 事件流，不同的只有通道：平台 Agent 走群
 * 频道 + `@id ` 前缀，网页席位走它自己的私聊（私聊免 @、席位引擎
 * 本就盯着私聊应答）。所以在对话里跟席位说话，进的就是它的私聊，
 * 对话与私聊是同一条会话、两边记录一致（Funk 2026-11-29 问的
 * 「对话和私聊都能用吗」——能，且是同一份）。
 *
 * 流程：
 * - 传输用机主自己的平台连接（[transportProvider] 现取，平台没
 *   连好时为 null → 如实失败，绝不回落大脑）。
 * - 打开与席位的私聊（平台 open_dm，已有则返回原私聊）→ 以机主
 *   身份发消息 → 轮询私聊，取席位（agent_id 比对）在发帖之后的
 *   第一条非空消息当回复。
 * - 超时：席位引擎 2 秒一轮拾取私聊、单聊内嵌直连生成，默认等
 *   180 秒；超时如实报——消息已经在私聊里，它回了会出现在私聊，
 *   不伪装成功、不编造回复。轮询 transient 失败等一轮再试。
 * - 令牌只活在调用方给的传输里，本类不碰、不记。
 */
class WebSeatChatBridge(
    private val transportProvider: () -> PlatformChannelMcpTransport?,
    private val timeoutMs: Long = DEFAULT_TIMEOUT_MS,
    private val pollIntervalMs: Long = DEFAULT_POLL_INTERVAL_MS,
) : PlatformChatPort {

    override fun runChat(
        conversationId: String,
        agent: AgentRecord,
        prompt: String,
    ): Flow<PlatformChatEvent> = flow {
        val targetId = agent.platformAgentId?.trim().takeIf { !it.isNullOrBlank() }
        if (targetId == null) {
            emit(PlatformChatEvent.Failed("该网页席位没有平台身份，无法对话。"))
            return@flow
        }
        if (prompt.isBlank()) {
            emit(PlatformChatEvent.Failed("没有可发给 ${agent.displayName} 的问题：本轮没有用户消息。"))
            return@flow
        }
        if (prompt.length > PlatformAgent.MAX_POST_CHARS) {
            emit(
                PlatformChatEvent.Failed(
                    "问题太长（${prompt.length} 字，平台单条上限 ${PlatformAgent.MAX_POST_CHARS} 字）：请拆短再问。",
                ),
            )
            return@flow
        }
        val transport = transportProvider() ?: run {
            emit(PlatformChatEvent.Failed("平台未连接：先在设置里连好平台，网页席位才能对话。本次消息未发出。"))
            return@flow
        }
        try {
            val dm = withContext(Dispatchers.IO) { transport.openDm(targetId) }
            val channelId = dm.optString("id").trim()
            if (channelId.isBlank()) {
                emit(PlatformChatEvent.Failed("打不开与该席位的私聊通道。"))
                return@flow
            }
            // This App conversation maps to its own provider
            // thread via thread_key; idempotent post retries once
            // on tunnel jitter (server dedupes by effect key).
            val threadKey = "app-conversation:$conversationId"
            val effectKey = "webseat-chat-" + java.util.UUID.randomUUID().toString()
            val postedId = try {
                withContext(Dispatchers.IO) {
                    transport.postMessageEx(
                        channelId = channelId, text = prompt.trim(),
                        effectKey = effectKey, threadKey = threadKey,
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                delay(2000)
                withContext(Dispatchers.IO) {
                    transport.postMessageEx(
                        channelId = channelId, text = prompt.trim(),
                        effectKey = effectKey, threadKey = threadKey,
                    )
                }
            }
            emit(PlatformChatEvent.Progress("${agent.displayName} 直连回复中…"))
            val reply = withTimeoutOrNull(timeoutMs) {
                pollForReply(transport, channelId, postedId, targetId, threadKey)
            }
            if (reply == null) {
                emit(
                    PlatformChatEvent.Failed(
                        "发送失败：直连超时（180 秒内未收到回复），请重试。",
                    ),
                )
            } else {
                emit(PlatformChatEvent.Result(reply.text.trim(), reply.id))
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            emit(PlatformChatEvent.Failed("网页席位通道调用失败：${e.message ?: "未知错误"}"))
        }
    }

    /**
     * 轮询私聊直到席位回复。跑在 [withTimeoutOrNull] 里，超时是
     * 唯一的出口（回复除外）；单次轮询失败（网络抖动）不判整轮
     * 失败，等一轮间隔再试。取消直接抛出。
     */
    private suspend fun pollForReply(
        transport: PlatformChannelMcpTransport,
        channelId: String,
        postedId: String,
        targetId: String,
        threadKey: String,
    ): PlatformChannelMessage? {
        var afterId: String? = postedId.takeIf { it.isNotBlank() }
        while (true) {
            val messages = try {
                transport.pollMessages(channelId, afterId)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                delay(pollIntervalMs)
                continue
            }
            for (msg in messages) {
                if (msg.id.isNotBlank()) afterId = msg.id
                if (msg.agentId == targetId && msg.text.isNotBlank() && msg.id != postedId &&
                    (msg.threadKey == threadKey || msg.replyTo == postedId)
                ) {
                    return msg
                }
            }
            delay(pollIntervalMs)
        }
    }

    companion object {
        /** 一次往返最多等 180 秒：引擎 2 秒拾取 + 直连整轮预算 165 秒
         * （health 10 + ask 135 + post 15 + margin 5）+ 余量。
         * 私聊是传输/历史通道，不是失败兜底；超时显式 Failed，
         * 不假完成，失败通知由引擎 pending+effectKey 幂等重贴，不重问页面。 */
        const val DEFAULT_TIMEOUT_MS: Long = 180_000L

        /** 等回复时每 1 秒轮询一次直连回复。 */
        const val DEFAULT_POLL_INTERVAL_MS: Long = 1_000L
    }
}
