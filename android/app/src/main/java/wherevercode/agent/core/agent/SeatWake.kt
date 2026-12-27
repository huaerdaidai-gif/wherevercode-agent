package wherevercode.agent.core.agent

import java.io.IOException
import java.net.URI

/** 席位唤醒方式：webhook 签名通知，或 API Bearer key 叫醒。 */
enum class SeatWakeMethod { WEBHOOK, API }

/**
 * 派单唤醒（双端同口径）：只负责叫醒，不代替领单。
 * 载荷明确要求被叫醒席位用自己的连接器领平台单，领单后进监督面板；
 * key/secret 只以参数传入组装请求头，绝不进载荷、日志与返回值。
 */
object SeatWakeDispatcher {
    fun payloadJson(seatId: String, taskId: String, title: String): String =
        "{" +
            "\"event\":\"task_assigned\"," +
            "\"source\":\"wherevercode-app\"," +
            "\"seat_id\":\"${escape(seatId)}\"," +
            "\"task_id\":\"${escape(taskId)}\"," +
            "\"title\":\"${escape(title)}\"," +
            "\"action\":\"claim_via_connector\"," +
            "\"supervisor\":\"supervision_panel\"" +
            "}"

    // URL 解析后 host 精确匹配：https 放行，HTTP 仅 localhost/127.0.0.1。
    fun isAllowedApiUrl(url: String): Boolean {
        val uri = try {
            URI(url.trim())
        } catch (e: Exception) {
            return false
        }
        if (uri.userInfo != null) return false
        val host = uri.host?.lowercase()?.takeIf { it.isNotBlank() } ?: return false
        return when (uri.scheme?.lowercase()) {
            "https" -> true
            "http" -> host == "localhost" || host == "127.0.0.1"
            else -> false
        }
    }

    /** 成功门禁：派单 ok=false 绝不唤醒；ok=true 只唤醒一次。 */
    fun dispatchIfAssigned(
        assignedOk: Boolean,
        record: AgentRecord,
        taskId: String,
        title: String,
        webhookSecret: String?,
        apiKey: String?,
        client: WebhookHttpClient = UrlConnectionWebhookHttpClient(),
    ): WebhookTestResult? =
        if (!assignedOk) null else dispatch(record, taskId, title, webhookSecret, apiKey, client)

    fun dispatch(
        record: AgentRecord,
        taskId: String,
        title: String,
        webhookSecret: String?,
        apiKey: String?,
        client: WebhookHttpClient = UrlConnectionWebhookHttpClient(),
    ): WebhookTestResult {
        val seatId = record.platformAgentId?.trim().orEmpty()
        if (seatId.isBlank()) return WebhookTestResult.NetworkError("平台 Agent ID 为空，未发送唤醒")
        if (taskId.isBlank()) return WebhookTestResult.NetworkError("task_id 为空，未发送唤醒")
        val body = payloadJson(seatId, taskId, title)
        val url: String
        val headers = mutableMapOf<String, String>()
        when (record.wakeMethod) {
            SeatWakeMethod.WEBHOOK -> {
                url = record.webhookUrl?.trim().orEmpty()
                if (url.isBlank()) return WebhookTestResult.NetworkError("webhook 地址为空，未发送唤醒")
                if (!webhookSecret.isNullOrBlank()) {
                    headers["X-WhereverCode-Signature"] =
                        "sha256=" + PlatformWebhookTester.hmacSha256Hex(webhookSecret, body)
                }
            }
            SeatWakeMethod.API -> {
                url = record.wakeApiUrl?.trim().orEmpty()
                if (!isAllowedApiUrl(url)) {
                    return WebhookTestResult.NetworkError("API 唤醒地址须为 https（本机允许 http://127.0.0.1/localhost），未发送")
                }
                if (apiKey.isNullOrBlank()) {
                    return WebhookTestResult.NetworkError("API key 未保存（加密存储里没有），未发送唤醒")
                }
                headers["Authorization"] = "Bearer $apiKey"
            }
        }
        return try {
            val (status, preview) = client.postJson(url, headers, body)
            val safe = preview.take(200)
            if (status in 200..299) WebhookTestResult.Ok(status, safe)
            else WebhookTestResult.HttpError(status, safe)
        } catch (e: IOException) {
            WebhookTestResult.NetworkError(e.message ?: "网络错误")
        } catch (e: Exception) {
            WebhookTestResult.NetworkError(e.message ?: "发送失败")
        }
    }

    private fun escape(s: String): String = buildString {
        for (c in s) when (c) {
            '"' -> append("\\\"")
            '\\' -> append("\\\\")
            '\n' -> append("\\n")
            '\r' -> append("\\r")
            '\t' -> append("\\t")
            else -> if (c.code < 0x20) append("\\u%04x".format(c.code)) else append(c)
        }
    }
}

// 派单叫醒双端同口径（87bb）。
