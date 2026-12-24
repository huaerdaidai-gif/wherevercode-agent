// WhereverCode Agent — Android
//
// 本地模型席 B：统一判断接口的纯逻辑层（无 Android 依赖，可 JVM 单测）。
//
// 契约：输入「活状态 + 规则」文本，输出结构化 JSON：
//   {"action":"等待|催领|改派|升级","message":"短消息",
//    "should_send":true|false,"reason":"机器可读原因"}
// 安全口径（任务单硬要求）：超时 / 模型输出不合格 / 无模型或运行时
// 不可用，一律 action=等待 且 should_send=false，绝不发消息；
// 非等待结论有防刷屏冷却（同结论 10 分钟、任意发送间隔 60 秒）。

package wherevercode.agent.core.localmodel

import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

enum class JudgeAction(val wire: String) {
    WAIT("等待"),
    NUDGE("催领"),
    REASSIGN("改派"),
    ESCALATE("升级"),
    ;

    companion object {
        fun parse(raw: String?): JudgeAction? = when (raw?.trim()?.lowercase()) {
            "等待", "wait", "waiting", "none" -> WAIT
            "催领", "nudge", "remind", "urge" -> NUDGE
            "改派", "reassign", "reassignment" -> REASSIGN
            "升级", "escalate", "escalation" -> ESCALATE
            else -> null
        }
    }
}

data class JudgeDecision(
    val action: JudgeAction,
    val message: String,
    val shouldSend: Boolean,
    val reason: String,
) {
    fun toJson(): String = buildString {
        append("{\"action\":\"").append(action.wire)
        append("\",\"message\":\"").append(escapeJson(message))
        append("\",\"should_send\":").append(shouldSend)
        append(",\"reason\":\"").append(escapeJson(reason))
        append("\"}")
    }

    companion object {
        fun wait(reason: String): JudgeDecision =
            JudgeDecision(JudgeAction.WAIT, "", shouldSend = false, reason = reason)

        internal fun escapeJson(s: String): String = buildString {
            for (c in s) {
                when (c) {
                    '"' -> append("\\\"")
                    '\\' -> append("\\\\")
                    '\n' -> append("\\n")
                    '\r' -> append("\\r")
                    '\t' -> append("\\t")
                    else -> if (c.code < 0x20) {
                        append("\\u%04x".format(c.code))
                    } else {
                        append(c)
                    }
                }
            }
        }
    }
}

/** 解析模型原始输出；不合格（无 JSON / action 不认识 / 非等待无消息）返回 null。 */
object JudgeDecisionParser {
    const val MAX_MESSAGE_CHARS: Int = 120

    private val actionRegex = Regex(""""action"\s*:\s*"([^"]*)"""")
    private val messageRegex = Regex(""""message"\s*:\s*"((?:\\.|[^"\\])*)"""")

    fun parse(raw: String?): JudgeDecision? {
        if (raw.isNullOrBlank()) return null
        val start = raw.indexOf('{')
        val end = raw.lastIndexOf('}')
        if (start < 0 || end <= start) return null
        val json = raw.substring(start, end + 1)
        val action = JudgeAction.parse(
            actionRegex.find(json)?.groupValues?.get(1),
        ) ?: return null
        val message = messageRegex.find(json)?.groupValues?.get(1)
            ?.let { unescapeJson(it) }?.trim().orEmpty()
        if (action != JudgeAction.WAIT && message.isBlank()) return null
        return JudgeDecision(
            action = action,
            message = message.take(MAX_MESSAGE_CHARS),
            shouldSend = action != JudgeAction.WAIT,
            reason = "model",
        )
    }

    private fun unescapeJson(s: String): String {
        if ('\\' !in s) return s
        val out = StringBuilder(s.length)
        var i = 0
        while (i < s.length) {
            val c = s[i]
            if (c == '\\' && i + 1 < s.length) {
                when (val n = s[i + 1]) {
                    'n' -> { out.append('\n'); i += 2 }
                    'r' -> { out.append('\r'); i += 2 }
                    't' -> { out.append('\t'); i += 2 }
                    '"', '\\', '/' -> { out.append(n); i += 2 }
                    'u' -> {
                        val hex = s.substring(i + 2, minOf(i + 6, s.length))
                        val code = hex.toIntOrNull(16)
                        if (code != null && hex.length == 4) {
                            out.append(code.toChar()); i += 6
                        } else {
                            out.append(n); i += 2
                        }
                    }
                    else -> { out.append(n); i += 2 }
                }
            } else {
                out.append(c); i += 1
            }
        }
        return out.toString()
    }
}

object JudgePrompt {
    const val MAX_STATE_CHARS: Int = 4_000
    const val MAX_RULES_CHARS: Int = 2_000

    fun build(taskState: String, rules: String): String = buildString {
        append("你是任务调度判断器。根据活状态与规则，只输出一个 JSON 对象，不要解释。\n")
        append("格式：{\"action\":\"等待|催领|改派|升级\",\"message\":\"不超过60字的短消息\"}\n")
        append("拿不准、信息不足或无需动作时，action 必须是「等待」。\n")
        append("规则：\n").append(rules.trim().take(MAX_RULES_CHARS)).append('\n')
        append("活状态：\n").append(taskState.trim().take(MAX_STATE_CHARS)).append('\n')
        append("只输出 JSON：")
    }
}

/**
 * 带护栏的判断器。[generate] 返回 null 表示无模型/运行时不可用；
 * 抛错、超时、输出不合格全部降级为等待且不发。同步阻塞调用，
 * 调用方负责线程与 WakeLock（见 LocalModelJudgeApi）。
 */
class GuardedJudge(
    private val generate: (prompt: String) -> String?,
    private val nowMs: () -> Long = System::currentTimeMillis,
    private val timeoutMs: Long = DEFAULT_TIMEOUT_MS,
    private val sameDecisionCooldownMs: Long = DEFAULT_SAME_COOLDOWN_MS,
    private val minSendIntervalMs: Long = DEFAULT_MIN_SEND_INTERVAL_MS,
) {
    private var lastSentKey: String? = null
    private var lastSentAtMs: Long = Long.MIN_VALUE

    @Synchronized
    fun judge(taskState: String, rules: String): JudgeDecision {
        val prompt = JudgePrompt.build(taskState, rules)
        val raw: String? = try {
            runWithTimeout { generate(prompt) }
        } catch (_: TimeoutException) {
            return JudgeDecision.wait("timeout")
        } catch (_: Exception) {
            return JudgeDecision.wait("runtime_error")
        }
        if (raw == null) return JudgeDecision.wait("no_model_or_runtime")
        val decision = JudgeDecisionParser.parse(raw)
            ?: return JudgeDecision.wait("invalid_output")
        if (!decision.shouldSend) return decision.copy(shouldSend = false)

        val now = nowMs()
        val key = decision.action.wire + "|" + decision.message
        val sinceLast = now - lastSentAtMs
        if (key == lastSentKey && sinceLast < sameDecisionCooldownMs) {
            return JudgeDecision.wait("suppressed_duplicate")
        }
        if (lastSentAtMs != Long.MIN_VALUE && sinceLast < minSendIntervalMs) {
            return JudgeDecision.wait("suppressed_rate_limit")
        }
        lastSentKey = key
        lastSentAtMs = now
        return decision
    }

    private fun runWithTimeout(block: () -> String?): String? {
        // 每判断一个新线程：native 推理可能不响应 interrupt，
        // 卡死线程不拖住下一次判断（旧线程随进程回收）。
        val executor = Executors.newSingleThreadExecutor { r ->
            Thread(r, "local-model-judge").apply { isDaemon = true }
        }
        try {
            return executor.submit(Callable { block() })
                .get(timeoutMs, TimeUnit.MILLISECONDS)
        } finally {
            executor.shutdownNow()
        }
    }

    companion object {
        const val DEFAULT_TIMEOUT_MS: Long = 20_000L
        const val DEFAULT_SAME_COOLDOWN_MS: Long = 10 * 60_000L
        const val DEFAULT_MIN_SEND_INTERVAL_MS: Long = 60_000L
    }
}
