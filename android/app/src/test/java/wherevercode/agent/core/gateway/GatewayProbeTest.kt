// WhereverCode Agent — Android tests
//
// 网关阶段 A 探针纯逻辑：默认关、fail-closed 决策、
// CONNECT 解析、绝对 URI 改写、随机串 echo URL。
// 不起真代理、不发真请求；真机覆盖结论待 Funk 验（NOT_RUN）。

package wherevercode.agent.core.gateway

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GatewayProbeTest {

    @Test
    fun defaultOffAndFailClosedDecision() {
        assertFalse(GatewayProbePolicy.DEFAULT_ENABLED)
        assertEquals(
            GatewayProbePolicy.Decision.Disabled,
            GatewayProbePolicy.decision(enabled = false, proxyPort = 8080),
        )
        assertEquals(
            GatewayProbePolicy.Decision.ViaProxy(8080),
            GatewayProbePolicy.decision(enabled = true, proxyPort = 8080),
        )
        // 开关开但代理没起来：拒绝加载，绝不退回直连。
        assertTrue(
            GatewayProbePolicy.decision(enabled = true, proxyPort = null)
                is GatewayProbePolicy.Decision.FailClosed,
        )
        assertTrue(
            GatewayProbePolicy.decision(enabled = true, proxyPort = 0)
                is GatewayProbePolicy.Decision.FailClosed,
        )
    }

    @Test
    fun connectParse() {
        assertEquals(
            GatewayConnectRequest("httpbin.org", 443),
            GatewayConnectRequest.parse(
                "CONNECT httpbin.org:443 HTTP/1.1\r\nHost: httpbin.org:443",
            ),
        )
        assertEquals(
            GatewayConnectRequest("::1", 8443),
            GatewayConnectRequest.parseAuthority("[::1]:8443"),
        )
        assertNull(GatewayConnectRequest.parse("GET https://httpbin.org/ HTTP/1.1"))
        assertNull(GatewayConnectRequest.parseAuthority("httpbin.org"))
        assertNull(GatewayConnectRequest.parseAuthority("httpbin.org:0"))
        assertNull(GatewayConnectRequest.parseAuthority(":443"))
    }

    @Test
    fun absoluteHttpRewriteStripsProxyHeaders() {
        val rewritten = GatewayHttpRewrite.rewriteAbsoluteHttp(
            "GET http://example.com/a?b=1 HTTP/1.1\r\n" +
                "Host: example.com\r\nProxy-Connection: keep-alive",
        )
        assertEquals("example.com", rewritten?.host)
        assertEquals(80, rewritten?.port)
        assertEquals("/a?b=1", rewritten?.path)
        assertTrue(rewritten!!.head.startsWith("GET /a?b=1 HTTP/1.1\r\n"))
        assertFalse(rewritten.head.contains("Proxy-Connection"))
        assertNull(
            GatewayHttpRewrite.rewriteAbsoluteHttp(
                "GET https://example.com/ HTTP/1.1\r\nHost: example.com",
            ),
        )
    }

    @Test
    fun tokenEchoUrl() {
        val token = GatewayProbeToken.make()
        assertEquals(16, token.length)
        assertEquals(token, token.lowercase())
        assertTrue(GatewayProbeToken.echoUrl(token).contains("gwprobe=$token"))
        assertTrue(GatewayProbeToken.delayUrl(token).contains("gwprobe=$token"))
    }
}
