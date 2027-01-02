// WhereverCode Agent — Android tests
//
// 网关阶段 A 探针纯逻辑：默认关、fail-closed 决策、
// CONNECT 解析、绝对 URI 改写、随机串 echo URL、allowlist/私网/stop 隧道中断负例。
// 不起真代理、不发真请求；真机覆盖结论待 Funk 验（NOT_RUN）。

package wherevercode.agent.core.gateway

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket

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

    @Test
    fun destinationAllowlistRejectsEverythingElse() {
        assertTrue(GatewayDestinationPolicy.isAllowed("httpbin.org", 443, false))
        assertTrue(GatewayDestinationPolicy.isAllowed("ws.postman-echo.com", 443, false))
        assertTrue(GatewayDestinationPolicy.isAllowed("HTTPBIN.ORG.", 443, false))
        assertTrue(GatewayDestinationPolicy.isAllowed("httpbin.org", 80, true))
        // 任意公网域名 / IP 字面量 / 私网 / 非允许端口 / 明文非探针目标
        assertFalse(GatewayDestinationPolicy.isAllowed("example.com", 443, false))
        assertFalse(GatewayDestinationPolicy.isAllowed("8.8.8.8", 443, false))
        assertFalse(GatewayDestinationPolicy.isAllowed("127.0.0.1", 443, false))
        assertFalse(GatewayDestinationPolicy.isAllowed("192.168.1.1", 443, false))
        assertFalse(GatewayDestinationPolicy.isAllowed("10.0.0.1", 80, true))
        assertFalse(GatewayDestinationPolicy.isAllowed("::1", 443, false))
        assertFalse(GatewayDestinationPolicy.isAllowed("fe80::1", 443, false))
        assertFalse(GatewayDestinationPolicy.isAllowed("httpbin.org", 8443, false))
        assertFalse(GatewayDestinationPolicy.isAllowed("httpbin.org", 80, false))
        assertFalse(GatewayDestinationPolicy.isAllowed("ws.postman-echo.com", 80, true))
        assertFalse(GatewayDestinationPolicy.isAllowed("example.com", 80, true))
        assertFalse(GatewayDestinationPolicy.isAllowed("httpbin.org.evil.com", 443, false))
    }

    @Test
    fun resolvedPrivateAddressRejectsWholeDestination() {
        val public = InetAddress.getByName("93.184.216.34")
        assertTrue(GatewayDestinationPolicy.isPublicAddress(public))
        for (ip in listOf(
            "127.0.0.1", "10.1.2.3", "172.16.0.1", "192.168.0.1",
            "169.254.1.1", "100.64.0.1", "0.0.0.0", "224.0.0.1",
            "::1", "fe80::1", "fd00::1", "ff02::1", "::ffff:127.0.0.1",
        )) {
            assertFalse(ip, GatewayDestinationPolicy.isPublicAddress(InetAddress.getByName(ip)))
            // 私网条目永不被选中；混入时只选已校验公网并钉死直连
            assertEquals(public, GatewayDestinationPolicy.validatedAddress(
                listOf(InetAddress.getByName(ip), public)))
            // 只有私网结果时拒绝
            assertNull(GatewayDestinationPolicy.validatedAddress(
                listOf(InetAddress.getByName(ip))))
        }
        assertEquals(public, GatewayDestinationPolicy.validatedAddress(listOf(public)))
        assertNull(GatewayDestinationPolicy.validatedAddress(emptyList()))
    }

    @Test
    fun publicAddressSpecialPurposeBoundariesMatchRustTable() {
        // Same table as Rust judge.rs public_address_special_purpose_boundaries.
        for (ip in listOf(
            "0.1.2.3", "100.127.255.254", "172.31.255.254",
            "192.0.0.0", "192.0.0.8", "192.0.0.9", "192.0.0.170", "192.0.0.255",
            "192.0.2.1", "192.88.99.1", "198.19.255.254", "198.51.100.1",
            "203.0.113.1", "239.255.255.255", "240.0.0.1", "255.255.255.255",
            "::", "::ffff:192.0.0.8", "64:ff9b::8.8.8.8", "64:ff9b:1::1",
            "100::1", "2001::1", "2001:1::1", "2001:2::1", "2001:3::1",
            "2001:4:112::1", "2001:20::1", "2001:db8::1", "2001:1ff:ffff::1",
            "2002:0808:0808::1", "3fff::1", "3fff:fff:ffff::1", "5f00::1",
            "fc00::1", "febf::1", "4000::1",
        )) {
            assertFalse(ip, GatewayDestinationPolicy.isPublicAddress(
                InetAddress.getByName(ip)))
        }
        for (ip in listOf(
            "8.8.8.8", "100.63.255.255", "100.128.0.1", "172.15.0.1",
            "172.32.0.1", "192.0.1.1", "192.31.196.1", "192.52.193.1",
            "192.175.48.1", "198.17.0.1", "198.20.0.1", "223.255.255.255",
            "::ffff:8.8.8.8", "2001:200::1", "2001:4860:4860::8888",
            "2606:4700:4700::1111", "2620:4f:8000::1", "3fff:1000::1",
        )) {
            assertTrue(ip, GatewayDestinationPolicy.isPublicAddress(
                InetAddress.getByName(ip)))
        }
    }

    @Test
    fun proxyRejectsNonAllowlistedConnectAndHttp() {
        val proxy = GatewayLoopbackProxy()
        val port = proxy.start()
        val auth = "Proxy-Authorization: ${proxy.credential!!.headerValue}\r\n"
        try {
            Socket("127.0.0.1", port).use { client ->
                client.soTimeout = 5_000
                client.getOutputStream().write(
                    ("CONNECT example.com:443 HTTP/1.1\r\nHost: example.com:443\r\n" +
                        auth + "\r\n").toByteArray())
                val response = client.getInputStream().bufferedReader().readLine()
                assertTrue(response, response.contains("403"))
            }
            Socket("127.0.0.1", port).use { client ->
                client.soTimeout = 5_000
                client.getOutputStream().write(
                    ("GET http://127.0.0.1:8080/ HTTP/1.1\r\n" +
                        "Host: 127.0.0.1\r\n" + auth + "\r\n").toByteArray())
                val response = client.getInputStream().bufferedReader().readLine()
                assertTrue(response, response.contains("403"))
            }
            assertEquals(0, proxy.snapshot().connectCount)
            assertEquals(0, proxy.snapshot().httpCount)
        } finally {
            proxy.stop()
        }
    }

    @Test
    fun stopClosesEstablishedTunnelImmediately() {
        val targetServer = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
        val proxy = GatewayLoopbackProxy(
            resolveTarget = { _, _ ->
                GatewayDestinationPolicy.Resolution(
                    InetSocketAddress("127.0.0.1", targetServer.localPort),
                    listOf(InetAddress.getByName("127.0.0.1")),
                )
            },
        )
        val port = proxy.start()
        val auth = "Proxy-Authorization: ${proxy.credential!!.headerValue}\r\n"
        val client = Socket("127.0.0.1", port)
        try {
            client.soTimeout = 5_000
            client.getOutputStream().write(
                ("CONNECT httpbin.org:443 HTTP/1.1\r\nHost: httpbin.org:443\r\n" +
                    auth + "\r\n").toByteArray())
            client.getOutputStream().flush()
            val reader = client.getInputStream().bufferedReader()
            assertTrue(reader.readLine().contains("200"))
            assertEquals("", reader.readLine())
            val target = targetServer.accept()
            client.getOutputStream().write("ping".toByteArray())
            client.getOutputStream().flush()
            val buf = ByteArray(4)
            assertEquals(4, target.getInputStream().read(buf))
            assertEquals(1, proxy.snapshot().connectCount)
            val bytesBefore = proxy.snapshot().bytesFromClient
            proxy.stop()
            // 已建立隧道立即中断：客户端读到 EOF/异常，计数不再增长
            val after = runCatching { client.getInputStream().read() }.getOrDefault(-1)
            assertEquals(-1, after)
            Thread.sleep(200)
            assertEquals(bytesBefore, proxy.snapshot().bytesFromClient)
            target.close()
        } finally {
            runCatching { client.close() }
            proxy.stop()
            targetServer.close()
        }
    }

    @Test
    fun callerCredentialRequiredBeforeForwarding() {
        val targetServer = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
        val proxy = GatewayLoopbackProxy(
            resolveTarget = { _, _ ->
                GatewayDestinationPolicy.Resolution(
                    InetSocketAddress("127.0.0.1", targetServer.localPort),
                    listOf(InetAddress.getByName("127.0.0.1")),
                )
            },
        )
        val port = proxy.start()
        try {
            val credential = proxy.credential!!
            assertEquals(64, credential.password.length) // 32 字节 hex
            fun connect(authHeader: String): String =
                Socket("127.0.0.1", port).use { client ->
                    client.soTimeout = 5_000
                    client.getOutputStream().write(
                        ("CONNECT httpbin.org:443 HTTP/1.1\r\n" +
                            "Host: httpbin.org:443\r\n" + authHeader +
                            "\r\n").toByteArray())
                    client.getInputStream().bufferedReader().readLine()
                }
            // 无凭证 / 错误凭证：407，不连目标、不计数
            assertTrue(connect("").contains("407"))
            val wrong = GatewayCallerCredential("gwprobe", "wrong-test-password")
            assertTrue(
                connect("Proxy-Authorization: ${wrong.headerValue}\r\n")
                    .contains("407"))
            assertEquals(0, proxy.snapshot().connectCount)
            // 正确凭证才建立隧道
            assertTrue(
                connect("Proxy-Authorization: ${credential.headerValue}\r\n")
                    .contains("200"))
            targetServer.accept().close()
            assertEquals(1, proxy.snapshot().connectCount)
            // 明文 HTTP 无凭证同样 407
            Socket("127.0.0.1", port).use { client ->
                client.soTimeout = 5_000
                client.getOutputStream().write(
                    ("GET http://httpbin.org/get HTTP/1.1\r\n" +
                        "Host: httpbin.org\r\n\r\n").toByteArray())
                assertTrue(
                    client.getInputStream().bufferedReader().readLine()
                        .contains("407"))
            }
            assertEquals(0, proxy.snapshot().httpCount)
        } finally {
            proxy.stop()
            targetServer.close()
        }
    }

    @Test
    fun vpnFakeIpAcceptedButRealPrivateStillRejects() {
        // Clash/sing-box/mihomo fake-ip：allowlist 主机解析到此段不误判 403
        for (ip in listOf(
            "198.18.0.1", "198.19.255.254", "fc00::1", "fc3f::1",
            "fdfe:dcba:9876::1", "fdfe:dcba:9876:1234::5",
        )) {
            assertTrue(ip, GatewayDestinationPolicy.isVpnFakeIp(InetAddress.getByName(ip)))
            assertEquals(
                InetAddress.getByName(ip),
                GatewayDestinationPolicy.validatedAddress(listOf(InetAddress.getByName(ip))),
            )
        }
        // 366 真机形态：A fake-ip + AAAA mihomo fake-ip 并存，
        // 优先选 IPv4 fake-ip（TUN 未必有 IPv6 路由）
        assertEquals(
            InetAddress.getByName("198.18.0.7"),
            GatewayDestinationPolicy.validatedAddress(listOf(
                InetAddress.getByName("fdfe:dcba:9876::7"),
                InetAddress.getByName("198.18.0.7"),
            )),
        )
        // 真私网混入永不选中，只选 fake-ip/公网
        assertEquals(
            InetAddress.getByName("198.18.0.1"),
            GatewayDestinationPolicy.validatedAddress(listOf(
                InetAddress.getByName("192.168.1.1"),
                InetAddress.getByName("198.18.0.1"),
            )),
        )
        // 只有真私网/ULA 时拒绝
        assertNull(GatewayDestinationPolicy.validatedAddress(listOf(
            InetAddress.getByName("192.168.1.1"),
            InetAddress.getByName("fd00::1"),
        )))
        assertFalse(GatewayDestinationPolicy.isVpnFakeIp(InetAddress.getByName("fd00::1")))
        assertFalse(GatewayDestinationPolicy.isVpnFakeIp(InetAddress.getByName("fdfe:dcba:9877::1")))
        assertFalse(GatewayDestinationPolicy.isVpnFakeIp(InetAddress.getByName("198.20.0.1")))
    }

    @Test
    fun connectTunnelSendsProxyAuthorizationHeader() {
        // 365 真机 407 根因回归：CONNECT 必须显式带凭证头
        val server = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
        val credential = GatewayCallerCredential.make()
        var seenHeader = ""
        val thread = Thread {
            server.accept().use { client ->
                val reader = client.getInputStream().bufferedReader()
                val lines = mutableListOf<String>()
                while (true) {
                    val line = reader.readLine() ?: break
                    if (line.isEmpty()) break
                    lines.add(line)
                }
                seenHeader = lines.joinToString("\r\n")
                client.getOutputStream().write(
                    "HTTP/1.1 200 Connection Established\r\n\r\n".toByteArray())
                client.getOutputStream().flush()
                Thread.sleep(200)
            }
        }.apply { isDaemon = true; start() }
        try {
            GatewayProbeClient.connectTunnel(
                "httpbin.org", server.localPort, credential).use { }
            thread.join(5_000)
            assertTrue(seenHeader, seenHeader.startsWith("CONNECT httpbin.org:443"))
            assertTrue(
                seenHeader,
                seenHeader.contains("Proxy-Authorization: ${credential.headerValue}"),
            )
        } finally {
            server.close()
        }
    }

    @Test
    fun callerCredentialGeneratedUnpredictablePerStart() {
        val first = GatewayCallerCredential.make()
        val second = GatewayCallerCredential.make()
        assertEquals(64, first.password.length)
        assertFalse(first.password == second.password)
        assertFalse(first.isAuthorized(
            "CONNECT httpbin.org:443 HTTP/1.1\r\n" +
                "Proxy-Authorization: ${second.headerValue}"))
        assertFalse(first.isAuthorized(
            "CONNECT httpbin.org:443 HTTP/1.1\r\n" +
                "Proxy-Authorization: ${first.headerValue}\r\n" +
                "Proxy-Authorization: ${first.headerValue}"))
        assertTrue(first.isAuthorized(
            "CONNECT httpbin.org:443 HTTP/1.1\r\n" +
                "Proxy-Authorization: ${first.headerValue}"))
    }

    @Test
    fun webViewApplyGateSettlesOnceAsync() {
        // 真机死锁回归：设置全异步结算，成功只交付一次。
        val gate = GatewayWebViewApplyGate()
        val first = gate.begin()
        assertEquals(
            GatewayWebViewApplyGate.CallbackAction.DELIVER_SUCCESS,
            gate.onCallback(first),
        )
        assertEquals(
            GatewayWebViewApplyGate.TimeoutAction.IGNORE,
            gate.onTimeout(first),
        )
        // 超时先到交付失败，迟到回调必须清覆盖、不许变成功。
        val second = gate.begin()
        assertEquals(
            GatewayWebViewApplyGate.TimeoutAction.DELIVER_TIMEOUT,
            gate.onTimeout(second),
        )
        assertEquals(
            GatewayWebViewApplyGate.CallbackAction.CLEAR_LATE,
            gate.onCallback(second),
        )
        // 设置中 clear：迟到回调只清不交付；超时到先清已取消的。
        val third = gate.begin()
        gate.cancelLatestPending()
        assertEquals(
            GatewayWebViewApplyGate.CallbackAction.CLEAR_LATE,
            gate.onCallback(third),
        )
        val fourth = gate.begin()
        gate.cancelLatestPending()
        assertEquals(
            GatewayWebViewApplyGate.TimeoutAction.CLEAR_CANCELLED,
            gate.onTimeout(fourth),
        )
        // 已被新设置取代的迟到回调不许清新覆盖。
        val fifth = gate.begin()
        gate.cancelLatestPending()
        val sixth = gate.begin()
        assertEquals(
            GatewayWebViewApplyGate.CallbackAction.IGNORE,
            gate.onCallback(fifth),
        )
        assertEquals(
            GatewayWebViewApplyGate.CallbackAction.DELIVER_SUCCESS,
            gate.onCallback(sixth),
        )
        // 同步失败只结算一次。
        val seventh = gate.begin()
        assertTrue(gate.onSyncFailure(seventh))
        assertFalse(gate.onSyncFailure(seventh))
    }
}
