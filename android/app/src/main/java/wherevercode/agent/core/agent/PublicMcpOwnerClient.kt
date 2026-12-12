package wherevercode.agent.core.agent

import java.io.IOException
import org.json.JSONArray
import org.json.JSONObject

/**
 * 公开 MCP「已连接应用」owner API 客户端（自托管只读公开版）。
 *
 * 对接服务端 `server/public_mcp.py` 的 handle_owner_api：机主用现有
 * 平台凭证（owner scope）批准/拒绝外部客户端的授权请求、开限时配对
 * 窗口、撤销已连接应用。地址与凭证都来自 App 现有平台连接配置，
 * 用户不需要再填地址或 Token。
 *
 * 请求/响应字段与服务端逐一对齐：
 * - POST /api/open/v1/public-mcp/pairing-window {seconds} → {ok, expires_at}
 * - GET  /api/open/v1/public-mcp/authorization-requests → {ok, requests:[…]}
 * - POST …/authorization-requests/<id>/approve {matching_code, scopes?}
 * - POST …/authorization-requests/<id>/deny {}
 * - GET  /api/open/v1/public-mcp/authorizations → {ok, authorizations:[…]}
 * - POST …/authorizations/<id>/revoke {}
 * 错误体 {ok:false, error, message?}，如实抛给界面显示，不假装成功。
 */
class PublicMcpOwnerClient(
    private val baseUrlProvider: () -> String,
    private val tokenProvider: () -> String?,
    private val httpClient: PlatformHttpClient = UrlConnectionPlatformHttpClient(),
) {
    data class PendingRequest(
        val id: String,
        val clientName: String,
        val clientVerified: Boolean,
        val callbackHost: String,
        val requestedScopes: List<String>,
        val expiresAtEpochSec: Long,
        val createdAtEpochSec: Long = 0L,
    )

    data class Authorization(
        val id: String,
        val clientName: String,
        val clientVerified: Boolean,
        val callbackHost: String,
        val grantedScopes: List<String>,
        val channelCount: Int,
        val status: String,
        val lastUsedAtEpochSec: Long?,
    )

    /** 开启限时配对窗口，返回窗口到期时刻（epoch 秒）。 */
    fun openPairingWindow(seconds: Int = DEFAULT_PAIRING_SECONDS): Long {
        val body = post("pairing-window", pairingWindowBody(seconds))
        return body.optLong("expires_at", 0L)
    }

    /** 配对窗口状态：返回到期时刻（epoch 秒），0 = 未开启。 */
    fun pairingWindowExpiry(): Long {
        val body = get("pairing-window")
        return if (body.optBoolean("open", false)) body.optLong("expires_at", 0L) else 0L
    }

    fun pendingRequests(): List<PendingRequest> {
        val body = get("authorization-requests")
        return parsePendingRequests(body.optJSONArray("requests"))
    }

    /**
     * 批准一条待确认请求。匹配码是网页上显示的一次性码；
     * [grantMessagesRead] 为 false 时只给 wherevercode.read（默认），
     * 为 true 时才附带 wherevercode.messages.read（须在申请范围内，
     * 否则服务端拒绝并如实报错）。
     */
    fun approve(requestId: String, matchingCode: String, grantMessagesRead: Boolean) {
        post(
            "authorization-requests/$requestId/approve",
            approveBody(matchingCode, grantMessagesRead),
        )
    }

    fun deny(requestId: String) {
        post("authorization-requests/$requestId/deny", JSONObject())
    }

    fun authorizations(): List<Authorization> {
        val body = get("authorizations")
        return parseAuthorizations(body.optJSONArray("authorizations"))
    }

    fun cleanupAuthorizations() {
        post("authorizations/cleanup", JSONObject())
    }

    fun revoke(authorizationId: String) {
        post("authorizations/$authorizationId/revoke", JSONObject())
    }

    private fun get(path: String): JSONObject {
        val bearer = requireToken()
        val text = httpClient.getJson(url(path), bearer)
        return parseOk(text)
    }

    private fun post(path: String, payload: JSONObject): JSONObject {
        val bearer = requireToken()
        val text = httpClient.postJson(url(path), bearer, payload.toString())
        return parseOk(text)
    }

    private fun url(path: String): String =
        baseUrlProvider().trimEnd('/') + OWNER_API_PREFIX + path

    private fun requireToken(): String =
        tokenProvider()?.takeIf { it.isNotBlank() }
            ?: throw IOException("未配置平台凭证，无法管理已连接应用。请先在 MCP / 插件页完成平台连接。")

    companion object {
        const val OWNER_API_PREFIX = "/api/open/v1/public-mcp/"
        const val SCOPE_READ = "wherevercode.read"
        const val SCOPE_MESSAGES_READ = "wherevercode.messages.read"
        const val DEFAULT_PAIRING_SECONDS = 300

        fun pairingWindowBody(seconds: Int): JSONObject =
            JSONObject().put("seconds", seconds.coerceIn(30, 600))

        fun approveBody(matchingCode: String, grantMessagesRead: Boolean): JSONObject {
            val scopes = JSONArray().put(SCOPE_READ)
            if (grantMessagesRead) scopes.put(SCOPE_MESSAGES_READ)
            return JSONObject()
                .put("matching_code", matchingCode.trim())
                .put("scopes", scopes)
        }

        /** 服务端 ok=false 或非 JSON 时抛错，错误文案优先用服务端 message。 */
        fun parseOk(text: String): JSONObject {
            val body = try {
                JSONObject(text)
            } catch (_: Exception) {
                throw IOException("平台返回了无法解析的响应")
            }
            if (!body.optBoolean("ok", false)) {
                val message = body.optString("message", "")
                    .ifBlank { body.optString("error", "") }
                    .ifBlank { "平台拒绝了请求" }
                throw IOException(message)
            }
            return body
        }

        fun parsePendingRequests(array: JSONArray?): List<PendingRequest> {
            if (array == null) return emptyList()
            return (0 until array.length()).mapNotNull { i ->
                val row = array.optJSONObject(i) ?: return@mapNotNull null
                PendingRequest(
                    id = row.optString("id", ""),
                    clientName = row.optString("client_name", "")
                        .ifBlank { row.optString("client_id", "未知应用") },
                    clientVerified = row.optBoolean("client_verified", false),
                    callbackHost = row.optString("callback_host", ""),
                    requestedScopes = stringList(row.optJSONArray("requested_scopes")),
                    expiresAtEpochSec = row.optLong("expires_at", 0L),
                    createdAtEpochSec = row.optLong("created_at", 0L),
                )
            }.filter { it.id.isNotBlank() }
        }

        fun parseAuthorizations(array: JSONArray?): List<Authorization> {
            if (array == null) return emptyList()
            return (0 until array.length()).mapNotNull { i ->
                val row = array.optJSONObject(i) ?: return@mapNotNull null
                Authorization(
                    id = row.optString("id", ""),
                    clientName = row.optString("client_name", "")
                        .ifBlank { row.optString("client_id", "未知应用") },
                    clientVerified = row.optBoolean("client_verified", false),
                    callbackHost = row.optString("callback_host", ""),
                    grantedScopes = stringList(row.optJSONArray("granted_scopes")),
                    channelCount = row.optJSONArray("channel_ids")?.length() ?: 0,
                    status = row.optString("status", ""),
                    lastUsedAtEpochSec = if (row.isNull("last_used_at")) {
                        null
                    } else {
                        row.optLong("last_used_at", 0L).takeIf { it > 0 }
                    },
                )
            }.filter { it.id.isNotBlank() }
        }

        private fun stringList(array: JSONArray?): List<String> {
            if (array == null) return emptyList()
            return (0 until array.length()).mapNotNull { i ->
                array.optString(i, "").takeIf { it.isNotBlank() }
            }
        }

        /** 范围短标签（界面文案）。 */
        fun scopeLabel(scope: String): String = when (scope) {
            SCOPE_READ -> "只读查看"
            SCOPE_MESSAGES_READ -> "读取频道消息"
            else -> scope
        }

        fun scopesLabel(scopes: List<String>): String =
            if (scopes.isEmpty()) "无" else scopes.joinToString("、") { scopeLabel(it) }

        /** 授权状态短标签。 */
        fun statusLabel(status: String): String = when (status) {
            "approved" -> "已批准，等待连接"
            "code_issued" -> "已批准，等待连接"
            "active" -> "已连接"
            "revoked" -> "已撤销"
            "pending" -> "待确认"
            "denied" -> "已拒绝"
            "expired" -> "已过期"
            else -> status.ifBlank { "未知" }
        }

        fun isRevocable(status: String): Boolean =
            status in setOf("approved", "code_issued", "active")
    }
}
