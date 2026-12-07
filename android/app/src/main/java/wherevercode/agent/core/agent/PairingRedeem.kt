package wherevercode.agent.core.agent

import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.Base64

/**
 * 扫码配对连接：平台签发一次性配对码（地址 + 配对码，不含长期 Token），
 * App 扫码/粘贴后向平台 redeem 接口换取本机凭证。
 *
 * 载荷两形态：
 * - `wherevercode://pair?u=<base64url(平台地址)>&c=<code>`
 * - JSON `{"base_url": "...", "code": "..."}`
 * code 必须以 `v5pair_` 开头；地址必须过 [PlatformConnectionStore.hostFromAddress]。
 */
object PairingPayload {
    data class Parsed(val baseUrl: String, val code: String) {
        /** 规范化后的 host-only 平台地址（存 PlatformConnectionStore 用）。 */
        val host: String get() = PlatformConnectionStore.hostFromAddress(baseUrl) ?: baseUrl
    }

    /** Base64url 解码（java.util.Base64，JVM 单测可跑；自动补 padding）。 */
    fun decodeBase64Url(value: String): String? {
        val padded = value.trim().let { it + "=".repeat((4 - it.length % 4) % 4) }
        return runCatching { String(Base64.getUrlDecoder().decode(padded), Charsets.UTF_8) }.getOrNull()
    }

    fun parse(raw: String): Parsed? {
        val text = raw.trim()
        if (text.isEmpty()) return null
        val (base, code) = when {
            text.startsWith("{") -> {
                val json = runCatching { JSONObject(text) }.getOrNull() ?: return null
                json.optString("base_url").trim() to json.optString("code").trim()
            }
            text.startsWith("wherevercode://pair", ignoreCase = true) -> {
                val query = text.substringAfter('?', "")
                if (query.isEmpty()) return null
                val params = query.split('&').mapNotNull { part ->
                    val idx = part.indexOf('=')
                    if (idx <= 0) null else part.substring(0, idx) to part.substring(idx + 1)
                }.toMap()
                val encoded = params["u"]?.let {
                    runCatching { java.net.URLDecoder.decode(it, "UTF-8") }.getOrDefault(it)
                } ?: return null
                val decoded = decodeBase64Url(encoded) ?: return null
                decoded.trim() to (params["c"]?.trim().orEmpty())
            }
            else -> return null
        }
        if (!code.startsWith("v5pair_")) return null
        val host = PlatformConnectionStore.hostFromAddress(base) ?: return null
        val baseUrl = if (PlatformAgent.isLanAddress(host)) "http://$host" else "https://$host"
        return Parsed(baseUrl = baseUrl, code = code)
    }
}

/** redeem 结果：成功带回平台签发的 token 与 agent_id；失败带人话错误。 */
sealed class PairingRedeemResult {
    data class Success(val token: String, val agentId: String) : PairingRedeemResult()
    data class Failure(val message: String) : PairingRedeemResult()
}

object PairingRedeemClient {
    const val REDEEM_PATH: String = "/api/open/v1/pairing/redeem"

    /** 端点 URL：与 PlatformAgent.mcpEndpoint 同口径（内网 http、公网 https）。 */
    fun redeemUrl(baseUrl: String): String {
        val host = PlatformConnectionStore.hostFromAddress(baseUrl) ?: return ""
        return "${if (PlatformAgent.isLanAddress(host)) "http" else "https"}://$host$REDEEM_PATH"
    }

    fun humanError(status: Int, serverMessage: String?): String = when (status) {
        404 -> "配对码无效或已被使用"
        410 -> "配对码已过期，请重新生成"
        else -> serverMessage?.takeIf { it.isNotBlank() } ?: "连接失败，请检查网络"
    }

    /** 同步阻塞调用，调用方须在后台线程执行。 */
    fun redeem(baseUrl: String, code: String): PairingRedeemResult {
        val url = redeemUrl(baseUrl)
        if (url.isEmpty()) return PairingRedeemResult.Failure("平台地址无效")
        var connection: HttpURLConnection? = null
        return try {
            connection = (URL(url).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 15_000
                readTimeout = 15_000
                doOutput = true
                setRequestProperty("Content-Type", "application/json")
                setRequestProperty("Accept", "application/json")
                setRequestProperty("User-Agent", "WhereverCode-Android/1.0 (Pairing)")
            }
            val body = JSONObject().put("code", code).toString()
            connection.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            val status = connection.responseCode
            val responseBody = (if (status in 200..299) connection.inputStream else connection.errorStream)
                ?.bufferedReader(Charsets.UTF_8)?.readText().orEmpty()
            val json = runCatching { JSONObject(responseBody) }.getOrNull()
            if (status in 200..299 && json != null && (json.optBoolean("ok", true))) {
                val token = json.optString("token").trim()
                    .ifBlank { json.optString("agent_token").trim() }
                val agentId = json.optString("agent_id").trim()
                if (token.isNotBlank()) PairingRedeemResult.Success(token, agentId)
                else PairingRedeemResult.Failure("连接失败，请检查网络")
            } else {
                PairingRedeemResult.Failure(humanError(status, json?.optString("message")?.trim()))
            }
        } catch (e: IOException) {
            PairingRedeemResult.Failure("连接失败，请检查网络")
        } catch (e: Exception) {
            PairingRedeemResult.Failure("连接失败，请检查网络")
        } finally {
            connection?.disconnect()
        }
    }
}
