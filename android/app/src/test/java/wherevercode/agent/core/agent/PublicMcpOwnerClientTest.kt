package wherevercode.agent.core.agent

import java.io.IOException
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * 公开 MCP owner API 客户端：请求构造、响应解析、状态映射。
 * 假 HTTP 客户端，不发真实调用；字段形状与服务端
 * server/public_mcp.py handle_owner_api 对齐。
 */
class PublicMcpOwnerClientTest {

    private class FakeHttp : PlatformHttpClient {
        val calls = mutableListOf<Triple<String, String, String?>>()
        var postResponse = """{"ok":true}"""
        var getResponse = """{"ok":true}"""

        override fun postJson(url: String, bearerToken: String, bodyJson: String): String {
            calls.add(Triple("POST", url, bodyJson))
            assertEquals("owner-token", bearerToken)
            return postResponse
        }

        override fun getJson(url: String, bearerToken: String?): String {
            calls.add(Triple("GET", url, null))
            assertEquals("owner-token", bearerToken)
            return getResponse
        }
    }

    private fun client(http: FakeHttp, bearer: String? = "owner-token") =
        PublicMcpOwnerClient(
            baseUrlProvider = { "https://example.com/" },
            tokenProvider = { bearer },
            httpClient = http,
        )

    @Test
    fun `pairing window posts seconds and returns expiry`() {
        val http = FakeHttp().apply {
            postResponse = """{"ok":true,"expires_at":1893456000}"""
        }
        assertEquals(1893456000L, client(http).openPairingWindow(300))
        val (method, url, body) = http.calls.single()
        assertEquals("POST", method)
        assertEquals("https://example.com/api/open/v1/public-mcp/pairing-window", url)
        assertEquals(300, JSONObject(body!!).getInt("seconds"))
        // 超出服务端上限时本地先夹紧，不发注定被拒的请求。
        assertEquals(600, PublicMcpOwnerClient.pairingWindowBody(9999).getInt("seconds"))
        assertEquals(30, PublicMcpOwnerClient.pairingWindowBody(1).getInt("seconds"))
    }

    @Test
    fun `approve defaults to read only and trims matching code`() {
        val http = FakeHttp()
        client(http).approve("req-1", " 123456 ", grantMessagesRead = false)
        val (_, url, body) = http.calls.single()
        assertEquals(
            "https://example.com/api/open/v1/public-mcp/authorization-requests/req-1/approve",
            url,
        )
        val payload = JSONObject(body!!)
        assertEquals("123456", payload.getString("matching_code"))
        assertEquals(
            listOf("wherevercode.read"),
            payload.getJSONArray("scopes").let { arr ->
                (0 until arr.length()).map { arr.getString(it) }
            },
        )
    }

    @Test
    fun `approve with messages read adds second scope`() {
        val body = PublicMcpOwnerClient.approveBody("654321", grantMessagesRead = true)
        val scopes = body.getJSONArray("scopes")
        assertEquals(2, scopes.length())
        assertEquals("wherevercode.read", scopes.getString(0))
        assertEquals("wherevercode.messages.read", scopes.getString(1))
    }

    @Test
    fun `deny and revoke hit exact paths`() {
        val http = FakeHttp()
        val c = client(http)
        c.deny("req-2")
        c.revoke("auth-3")
        assertEquals(
            "https://example.com/api/open/v1/public-mcp/authorization-requests/req-2/deny",
            http.calls[0].second,
        )
        assertEquals(
            "https://example.com/api/open/v1/public-mcp/authorizations/auth-3/revoke",
            http.calls[1].second,
        )
    }

    @Test
    fun `pending requests parse server fields`() {
        val http = FakeHttp().apply {
            getResponse = """
                {"ok":true,"requests":[{
                  "id":"req-1","client_id":"cid","client_name":"ChatGPT",
                  "client_verified":false,"callback_host":"chatgpt.com",
                  "requested_scopes":["wherevercode.read","wherevercode.messages.read"],
                  "created_at":100,"expires_at":700,
                  "available_channels":[{"id":"ch1","name":"WhereverCode"}]
                }]}
            """.trimIndent()
        }
        val pending = client(http).pendingRequests()
        assertEquals(1, pending.size)
        assertEquals("ChatGPT", pending[0].clientName)
        assertFalse(pending[0].clientVerified)
        assertEquals("chatgpt.com", pending[0].callbackHost)
        assertEquals(2, pending[0].requestedScopes.size)
        assertEquals(700L, pending[0].expiresAtEpochSec)
    }

    @Test
    fun `authorizations parse channel count and null last used`() {
        val http = FakeHttp().apply {
            getResponse = """
                {"ok":true,"authorizations":[{
                  "id":"auth-1","client_id":"cid","client_name":"Claude",
                  "client_verified":true,"callback_host":"claude.ai",
                  "granted_scopes":["wherevercode.read"],
                  "channel_ids":["ch1","ch2"],"status":"active",
                  "created_at":100,"decided_at":110,"last_used_at":null,
                  "revoked_at":null
                }]}
            """.trimIndent()
        }
        val auths = client(http).authorizations()
        assertEquals(1, auths.size)
        assertEquals(2, auths[0].channelCount)
        assertEquals(null, auths[0].lastUsedAtEpochSec)
        assertTrue(PublicMcpOwnerClient.isRevocable(auths[0].status))
    }

    @Test
    fun `server error surfaces message instead of fake success`() {
        val http = FakeHttp().apply {
            postResponse = """{"ok":false,"error":"matching_mismatch","message":"matching code mismatch"}"""
        }
        try {
            client(http).approve("req-1", "000000", grantMessagesRead = false)
            fail("should throw")
        } catch (e: IOException) {
            assertEquals("matching code mismatch", e.message)
        }
    }

    @Test
    fun `missing platform credential fails before any request`() {
        val http = FakeHttp()
        try {
            client(http, bearer = null).pendingRequests()
            fail("should throw")
        } catch (e: IOException) {
            assertTrue(e.message!!.contains("未配置平台凭证"))
        }
        assertTrue(http.calls.isEmpty())
    }

    @Test
    fun `labels map scopes and statuses`() {
        assertEquals("只读查看", PublicMcpOwnerClient.scopeLabel("wherevercode.read"))
        assertEquals(
            "读取频道消息",
            PublicMcpOwnerClient.scopeLabel("wherevercode.messages.read"),
        )
        assertEquals("无", PublicMcpOwnerClient.scopesLabel(emptyList()))
        assertEquals("已连接", PublicMcpOwnerClient.statusLabel("active"))
        assertEquals("已撤销", PublicMcpOwnerClient.statusLabel("revoked"))
        assertFalse(PublicMcpOwnerClient.isRevocable("revoked"))
        assertTrue(PublicMcpOwnerClient.isRevocable("approved"))
    }

    @Test
    fun `http error message surfaces owner api error body`() {
        val message = UrlConnectionPlatformHttpClient.httpErrorMessage(
            403,
            """{"ok":false,"error":"pairing_window_closed","message":"pairing window is not open"}""",
        )
        assertTrue(message.contains("pairing window is not open"))
        val fallback = UrlConnectionPlatformHttpClient.httpErrorMessage(
            403,
            """{"ok":false,"error":"owner_required"}""",
        )
        assertTrue(fallback.contains("owner_required"))
    }

    @Test
    fun `empty arrays parse to empty lists`() {
        assertTrue(PublicMcpOwnerClient.parsePendingRequests(JSONArray()).isEmpty())
        assertTrue(PublicMcpOwnerClient.parseAuthorizations(null).isEmpty())
    }
}
