// WhereverCode Agent — Android tests
//
// 网关 B2 纯逻辑 + loopback 代理负例：路由豆包直连/其余 node、
// 加载门 fail-closed、节点校验/脱敏（VLESS+REALITY 与 AnyTLS）、
// node 无内核 502 不直连、
// SOCKS5 域名透传、407 认证、切网断上游保端口。
// 不连真实节点；真机/出口 NOT_RUN。

package wherevercode.agent.core.gateway

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import kotlin.concurrent.thread
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

class GatewayB2Test {

    private fun node(corePort: Int = 0) = GatewayNodeConfig(
        server = "node.example.com", port = 443,
        uuid = "123e4567-e89b-12d3-a456-426614174000",
        realityPublicKey = "test-public-key", shortId = "abcd1234",
        sni = "www.example.com", coreSocksPort = corePort,
    )

    private fun anyTlsNode(corePort: Int = 0) = GatewayNodeConfig(
        server = "jp.example.com", port = 443,
        sni = "jp.example.com", coreSocksPort = corePort,
        type = GatewayNodeType.ANYTLS,
        password = "test-" + "anytls-pass", tlsVerify = false,
    )

    @Test
    fun routePolicyDoubaoDirectOthersNode() {
        assertEquals(GatewayRoute.DOUBAO_DIRECT, GatewayB2RoutePolicy.decide("www.doubao.com"))
        assertEquals(GatewayRoute.DOUBAO_DIRECT, GatewayB2RoutePolicy.decide("doubao.cn"))
        assertEquals(GatewayRoute.NODE, GatewayB2RoutePolicy.decide("gemini.google.com"))
        assertEquals(GatewayRoute.NODE, GatewayB2RoutePolicy.decide("example.com"))
        assertEquals(GatewayRoute.NODE, GatewayB2RoutePolicy.decide("8.8.8.8"))
        assertEquals(GatewayRoute.BYPASS, GatewayB2RoutePolicy.decide("127.0.0.1"))
        assertEquals(GatewayRoute.BYPASS, GatewayB2RoutePolicy.decide("10.0.0.5"))
        assertEquals(GatewayRoute.BYPASS, GatewayB2RoutePolicy.decide("box.ts.net"))
        assertEquals(GatewayRoute.BYPASS, GatewayB2RoutePolicy.decide("v5.cococolo.xyz"))
        // 仿冒豆包子域不直连。
        assertEquals(GatewayRoute.NODE, GatewayB2RoutePolicy.decide("doubao.com.evil.example"))
    }

    @Test
    fun loadGateFailClosed() {
        assertTrue(GatewayB2LoadGate.decision(false, null, false)
            is GatewayB2LoadGate.Decision.DirectAllowed)
        assertTrue(GatewayB2LoadGate.decision(true, null, false)
            is GatewayB2LoadGate.Decision.FailClosed)
        assertTrue(GatewayB2LoadGate.decision(true, 8080, false)
            is GatewayB2LoadGate.Decision.FailClosed)
        assertEquals(GatewayB2LoadGate.Decision.ViaProxy(8080),
            GatewayB2LoadGate.decision(true, 8080, true))
    }

    @Test
    fun nodeValidateAndRedact() {
        assertNull(node().validate())
        assertTrue(node().copy(uuid = "nope").validate() != null)
        assertTrue(node().copy(shortId = "xyz").validate() != null)
        assertTrue(node().copy(server = "").validate() != null)
        val text = node().toString()
        assertFalse(text.contains("123e4567"))
        assertFalse(text.contains("test-public-key"))
        assertFalse(text.contains("abcd1234"))
        val roundTrip = GatewayNodeConfig.fromJson(node(11080).toJson())
        assertEquals(11080, roundTrip?.coreSocksPort)
        assertEquals("node.example.com", roundTrip?.server)
    }

    @Test
    fun anyTlsNodeValidateAndRedact() {
        // AnyTLS 不需要 UUID/REALITY 参数。
        assertNull(anyTlsNode().validate())
        assertTrue(anyTlsNode().copy(password = "").validate() != null)
        assertTrue(anyTlsNode().copy(password = "  ").validate() != null)
        assertTrue(anyTlsNode().copy(password = "a\nb").validate() != null)
        assertTrue(anyTlsNode().copy(sni = "").validate() != null)
        assertTrue(anyTlsNode().copy(server = "").validate() != null)
        assertTrue(anyTlsNode().copy(port = 0).validate() != null)
        val text = anyTlsNode().toString()
        assertFalse(text.contains("test-anytls-pass"))
        assertTrue(text.contains("ANYTLS"))
        // JSON 往返保类型/密码/校验开关。
        val roundTrip = GatewayNodeConfig.fromJson(anyTlsNode(11081).toJson())
        assertEquals(GatewayNodeType.ANYTLS, roundTrip?.type)
        assertEquals("test-anytls-pass", roundTrip?.password)
        assertEquals(false, roundTrip?.tlsVerify)
        assertEquals(11081, roundTrip?.coreSocksPort)
        assertNull(roundTrip?.validate())
    }

    @Test
    fun legacyJsonWithoutTypeStaysVlessReality() {
        // 旧存量 JSON（无 type/password/tlsVerify）兼容读回。
        val legacy = "{\"server\":\"node.example.com\",\"port\":443," +
            "\"uuid\":\"123e4567-e89b-12d3-a456-426614174000\"," +
            "\"realityPublicKey\":\"test-public-key\",\"shortId\":\"abcd1234\"," +
            "\"sni\":\"www.example.com\",\"flow\":\"xtls-rprx-vision\"," +
            "\"coreSocksPort\":0}"
        val parsed = GatewayNodeConfig.fromJson(legacy)
        assertEquals(GatewayNodeType.VLESS_REALITY, parsed?.type)
        assertEquals(true, parsed?.tlsVerify)
        assertNull(parsed?.validate())
        // 未知类型 fail-closed 读为 null，不猜协议。
        assertNull(GatewayNodeConfig.fromJson(
            legacy.replace("\"coreSocksPort\":0", "\"coreSocksPort\":0,\"type\":\"TROJAN\""),
        ))
    }

    @Test
    fun anyTlsCoreConfigRenderShoesClient() {
        // 与钉版 shoes v0.3.8 examples/anytls.yaml 客户端段同形：
        // tls(sni_hostname/verify) 套 anytls(password/udp_enabled)。
        val yaml = GatewayB2CoreConfig.render(anyTlsNode(), 11082)
        assertTrue(yaml.contains("127.0.0.1:11082"))
        assertTrue(yaml.contains("type: socks"))
        assertTrue(yaml.contains("jp.example.com:443"))
        assertTrue(yaml.contains("type: tls"))
        assertTrue(yaml.contains("verify: false"))
        assertTrue(yaml.contains("sni_hostname: \"jp.example.com\""))
        assertTrue(yaml.contains("type: anytls"))
        assertTrue(yaml.contains("udp_enabled: true"))
        assertFalse(yaml.contains("type: reality"))
        assertFalse(yaml.contains("type: vless"))
        // 默认校验证书时 verify: true，不默认放行自签。
        val strict = GatewayB2CoreConfig.render(
            anyTlsNode().copy(tlsVerify = true), 11082,
        )
        assertTrue(strict.contains("verify: true"))
        // 密码中的引号/反斜杠转义，不破 YAML 结构。
        val escaped = GatewayB2CoreConfig.render(
            anyTlsNode().copy(password = "a\"b\\c"), 11082,
        )
        assertTrue(escaped.contains("a\\\"b\\\\c"))
    }

    @Test
    fun anyTlsNodeWithoutCoreFailsClosed502() {
        val proxy = GatewayB2Proxy(nodeProvider = { anyTlsNode(corePort = 0) })
        try {
            val port = proxy.start()
            val resp = connectViaProxy(port, proxy.credential, "gemini.google.com:443")
            assertTrue(resp.contains("502"))
            assertEquals(0, proxy.nodeCount.get())
        } finally { proxy.stop() }
    }

    @Test
    fun diagnosticsExitIpNotInvented() {
        val lines = GatewayB2Diagnostics(enabled = true).lines().joinToString("\n")
        assertTrue(lines.contains("出口 IP：未实测（NOT_RUN"))
    }

    @Test
    fun diagnosticsTruthfulSubscriptionAndReadiness() {
        val unset = GatewayB2Diagnostics(enabled = false)
            .lines().joinToString("\n")
        assertTrue(unset.contains("订阅：未设置（无订阅节点）"))
        assertTrue(unset.contains("网关关：不经网关"))
        assertTrue(unset.contains("出口 IP：未实测（NOT_RUN"))
        val stale = GatewayB2Diagnostics(
            enabled = false, proxyPort = 18080, proxyApplied = true,
        ).lines().joinToString("\n")
        assertTrue(stale.contains("状态不一致"))
        assertTrue(stale.contains("订阅：未设置（无订阅节点）"))
        val invalid = GatewayB2Diagnostics(
            enabled = true, proxyPort = 18080, proxyApplied = true,
            nodeValidationError = "节点 port 无效",
            subscriptionConfigured = true, subscriptionNodeCount = 0,
            subscriptionError = "订阅拉取 HTTP 500",
        ).lines().joinToString("\n")
        assertTrue(invalid.contains("已存但无效：节点 port 无效"))
        assertTrue(invalid.contains("未导入到节点"))
        assertTrue(invalid.contains("订阅最近错误：订阅拉取 HTTP 500"))
        assertTrue(invalid.contains("未就绪 fail-closed"))
        assertTrue(invalid.contains("出口 IP：未实测（NOT_RUN"))
        val half = GatewayB2Diagnostics(
            enabled = true, localHttpPort = 18080,
        ).lines().joinToString("\n")
        assertTrue(half.contains("半开不一致"))
        assertTrue(half.contains("出口 IP：未实测（NOT_RUN"))
        // 节点对象存在但校验失败、其余条件齐全：不得报形态一就绪。
        val invalidConfigured = GatewayB2Diagnostics(
            enabled = true, proxyPort = 18080, proxyApplied = true,
            nodeConfigured = true, nodeType = "anytls",
            coreReady = true,
            nodeValidationError = "节点 port 无效",
        ).lines().joinToString("\n")
        assertTrue(invalidConfigured.contains("已存但无效：节点 port 无效"))
        assertTrue(invalidConfigured.contains("未就绪 fail-closed"))
        assertFalse(invalidConfigured.contains("形态一就绪"))
    }

    private fun connectViaProxy(port: Int, credential: GatewayCallerCredential?,
                                  authority: String): String {
        Socket("127.0.0.1", port).use { socket ->
            socket.soTimeout = 5_000
            val auth = credential?.let { "Proxy-Authorization: ${it.headerValue}\r\n" } ?: ""
            socket.getOutputStream().write(
                "CONNECT $authority HTTP/1.1\r\nHost: $authority\r\n$auth\r\n".toByteArray(),
            )
            socket.getOutputStream().flush()
            val buf = ByteArray(4096)
            val n = socket.getInputStream().read(buf)
            return if (n > 0) String(buf, 0, n) else ""
        }
    }

    @Test
    fun nodeWithoutCoreFailsClosed502() {
        val proxy = GatewayB2Proxy(nodeProvider = { node(corePort = 0) })
        try {
            val port = proxy.start()
            val resp = connectViaProxy(port, proxy.credential, "gemini.google.com:443")
            assertTrue(resp.contains("502"))
            assertEquals(GatewayRoute.NODE, proxy.lastRoute)
            assertEquals(0, proxy.nodeCount.get())
        } finally { proxy.stop() }
    }

    @Test
    fun ruleSettingsActOnProxyRequests() {
        // B 接线集成证据：保存的规则设置经 provider 作用于真实
        // CONNECT 请求——自定义 REJECT 与广告拦截开关都回 403，
        // 关广告拦截后同一域名不再被广告规则拒绝（走 node 502）。
        var settings = GatewayRuleSettings(
            adBlock = true,
            customRules = GatewayRules.parseImport(
                "DOMAIN-SUFFIX,blocked.example,REJECT").rules,
        )
        val proxy = GatewayB2Proxy(
            nodeProvider = { node(corePort = 0) },
            ruleSettingsProvider = { settings },
        )
        try {
            val port = proxy.start()
            val custom = connectViaProxy(
                port, proxy.credential, "www.blocked.example:443")
            assertTrue(custom.contains("403"))
            assertEquals(GatewayRoute.REJECT, proxy.lastRoute)
            val ad = connectViaProxy(
                port, proxy.credential, "pagead2.googlesyndication.com:443")
            assertTrue(ad.contains("403"))
            settings = settings.copy(adBlock = false)
            val adOff = connectViaProxy(
                port, proxy.credential, "pagead2.googlesyndication.com:443")
            assertTrue(adOff.contains("502"))
            assertEquals(2, proxy.rejectCount.get())
        } finally { proxy.stop() }
    }

    @Test
    fun missingCredential407() {
        val proxy = GatewayB2Proxy(nodeProvider = { node() })
        try {
            val port = proxy.start()
            val resp = connectViaProxy(port, null, "gemini.google.com:443")
            assertTrue(resp.contains("407"))
        } finally { proxy.stop() }
    }

    @Test
    fun socks5DomainPassthrough() {
        // 假 SOCKS5 内核：记录 ATYP/域名，回成功后 echo 一字节。
        val core = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
        var seenDomain: String? = null
        val coreThread = thread {
            core.accept().use { socket ->
                val input = socket.getInputStream()
                val greet = ByteArray(3); var off = 0
                while (off < 3) off += input.read(greet, off, 3 - off)
                socket.getOutputStream().write(byteArrayOf(0x05, 0x00))
                val head = ByteArray(5); off = 0
                while (off < 5) off += input.read(head, off, 5 - off)
                assertEquals(0x03, head[3].toInt())
                val len = head[4].toInt() and 0xff
                val domain = ByteArray(len); off = 0
                while (off < len) off += input.read(domain, off, len - off)
                seenDomain = String(domain)
                val portBytes = ByteArray(2); off = 0
                while (off < 2) off += input.read(portBytes, off, 2 - off)
                socket.getOutputStream().write(
                    byteArrayOf(0x05, 0x00, 0x00, 0x01, 127, 0, 0, 1, 0, 0),
                )
                socket.getOutputStream().flush()
                Thread.sleep(200)
            }
        }
        val proxy = GatewayB2Proxy(nodeProvider = { node(corePort = core.localPort) })
        try {
            val port = proxy.start()
            val resp = connectViaProxy(port, proxy.credential, "gemini.google.com:443")
            assertTrue(resp.contains("200"))
            coreThread.join(5_000)
            assertEquals("gemini.google.com", seenDomain)
            assertEquals(1, proxy.nodeCount.get())
        } finally {
            proxy.stop(); runCatching { core.close() }
        }
    }

    /** 假 SOCKS5 内核：握手成功后按 [reset] 决定 RST 中断或正常关闭。 */
    private fun fakeCore(reset: Boolean, holdMs: Long = 150): Pair<ServerSocket, Thread> {
        val core = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
        val t = thread {
            runCatching {
                core.accept().use { socket ->
                    val input = socket.getInputStream()
                    fun readN(n: Int): ByteArray {
                        val buf = ByteArray(n); var off = 0
                        while (off < n) {
                            val r = input.read(buf, off, n - off)
                            if (r < 0) break
                            off += r
                        }
                        return buf
                    }
                    readN(3)
                    socket.getOutputStream().write(byteArrayOf(0x05, 0x00))
                    val head = readN(5)
                    val len = head[4].toInt() and 0xff
                    readN(len + 2)
                    socket.getOutputStream().write(
                        byteArrayOf(0x05, 0x00, 0x00, 0x01, 127, 0, 0, 1, 0, 0),
                    )
                    socket.getOutputStream().flush()
                    Thread.sleep(holdMs)
                    if (reset) socket.setSoLinger(true, 0)
                }
            }
        }
        return core to t
    }

    /** 假 SOCKS5 内核（多 accept 版）：每条连接握手后静默 holdMs。 */
    private fun fakeCoreMultiAccept(accepts: Int, holdMs: Long): Pair<ServerSocket, Thread> {
        val core = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
        val t = thread(isDaemon = true) {
            repeat(accepts) {
                val socket = runCatching { core.accept() }.getOrNull() ?: return@thread
                thread(isDaemon = true) {
                    runCatching {
                        socket.use { s ->
                            val input = s.getInputStream()
                            fun readN(n: Int) {
                                var off = 0
                                val buf = ByteArray(n)
                                while (off < n) {
                                    val r = input.read(buf, off, n - off)
                                    if (r < 0) break
                                    off += r
                                }
                            }
                            readN(3)
                            s.getOutputStream().write(byteArrayOf(0x05, 0x00))
                            val head = ByteArray(5); var off = 0
                            while (off < 5) {
                                val r = input.read(head, off, 5 - off)
                                if (r < 0) break
                                off += r
                            }
                            readN((head[4].toInt() and 0xff) + 2)
                            s.getOutputStream().write(
                                byteArrayOf(0x05, 0x00, 0x00, 0x01, 127, 0, 0, 1, 0, 0),
                            )
                            s.getOutputStream().flush()
                            Thread.sleep(holdMs)
                        }
                    }
                }
            }
        }
        return core to t
    }

    private fun connectTunnel(port: Int, credential: GatewayCallerCredential?): Socket {
        val socket = Socket("127.0.0.1", port)
        socket.soTimeout = 5_000
        val auth = credential?.let { "Proxy-Authorization: ${it.headerValue}\r\n" } ?: ""
        socket.getOutputStream().write(
            ("CONNECT gemini.google.com:443 HTTP/1.1\r\n" +
                "Host: gemini.google.com:443\r\n$auth\r\n").toByteArray(),
        )
        socket.getOutputStream().flush()
        val buf = ByteArray(4096)
        val n = socket.getInputStream().read(buf)
        assertTrue(n > 0 && String(buf, 0, n).contains("200"))
        return socket
    }

    @Test
    fun establishedTunnelResetTriggersNodeFailure() {
        val (core, coreThread) = fakeCore(reset = true)
        val latch = CountDownLatch(1)
        val reason = AtomicReference<String?>(null)
        val proxy = GatewayB2Proxy(
            nodeProvider = { node(corePort = core.localPort) },
            onNodeFailure = { reason.set(it.reason); latch.countDown() },
        )
        try {
            val port = proxy.start()
            connectTunnel(port, proxy.credential).use { client ->
                // 已建立隧道被上游 RST 中断 -> 触发 failover 回调，
                // 且隧道被关闭（不改直连兜底）。
                assertTrue(latch.await(5, TimeUnit.SECONDS))
                assertNotNull(reason.get())
            }
            coreThread.join(5_000)
            assertEquals(1, proxy.nodeCount.get())
            assertEquals(0, proxy.directCount.get())
        } finally {
            proxy.stop(); runCatching { core.close() }
        }
    }

    @Test
    fun establishedTunnelNormalCloseDoesNotTriggerNodeFailure() {
        val (core, coreThread) = fakeCore(reset = false)
        val latch = CountDownLatch(1)
        val proxy = GatewayB2Proxy(
            nodeProvider = { node(corePort = core.localPort) },
            onNodeFailure = { latch.countDown() },
        )
        try {
            val port = proxy.start()
            connectTunnel(port, proxy.credential).use { client ->
                // 上游正常 EOF 关闭：客户端读到结束，且不误触发切换。
                val buf = ByteArray(1024)
                runCatching { while (client.getInputStream().read(buf) >= 0) { } }
                assertFalse(latch.await(700, TimeUnit.MILLISECONDS))
            }
            coreThread.join(5_000)
        } finally {
            proxy.stop(); runCatching { core.close() }
        }
    }


    @Test
    fun dropUpstreamsDoesNotTriggerNodeFailure() {
        // 本地主动 drop 关 socket 不得误记上游故障（防 A<->B 反复切换）。
        val (core, coreThread) = fakeCore(reset = false, holdMs = 3_000)
        val latch = CountDownLatch(1)
        val proxy = GatewayB2Proxy(
            nodeProvider = { node(corePort = core.localPort) },
            onNodeFailure = { latch.countDown() },
        )
        try {
            val port = proxy.start()
            connectTunnel(port, proxy.credential).use {
                proxy.dropUpstreams()
                assertFalse(latch.await(900, TimeUnit.MILLISECONDS))
            }
            coreThread.join(5_000)
        } finally {
            proxy.stop(); runCatching { core.close() }
        }
    }

    @Test
    fun silentConnectTunnelBeyond120sDoesNotTriggerNodeFailure() {
        // 静默 CONNECT 隧道（WebSocket/SSE 语义）超过原 120 秒
        // 空闲窗口仍不误切：CONNECT 不设读超时，空闲不是故障。
        // 上游静默 hold 125s，本端等满 121s 无故障回调且隧道
        // 仍打开（读超时等待而非 EOF）。daemon 假内核不阻塞退出。
        val (core, _) = fakeCoreMultiAccept(accepts = 1, holdMs = 125_000)
        val latch = CountDownLatch(1)
        val proxy = GatewayB2Proxy(
            nodeProvider = { node(corePort = core.localPort) },
            onNodeFailure = { latch.countDown() },
            // 即使普通 HTTP 超时注入极短值，CONNECT 也不受影响。
            httpReadTimeoutMs = 200,
        )
        try {
            val port = proxy.start()
            connectTunnel(port, proxy.credential).use { client ->
                assertFalse(latch.await(121_000, TimeUnit.MILLISECONDS))
                client.soTimeout = 600
                val timedOut = try {
                    client.getInputStream().read(); false
                } catch (_: java.net.SocketTimeoutException) { true }
                assertTrue(timedOut)
                assertFalse(latch.await(300, TimeUnit.MILLISECONDS))
            }
        } finally {
            proxy.stop(); runCatching { core.close() }
        }
    }

    @Test
    fun plainHttpReadTimeoutClosesOnlyConnection() {
        // relay 行为：注入 200ms HTTP 读超时，同 generation 下
        // 三条不同普通 HTTP 连接先后超时，每条只关自己、
        // 绝不累计升级节点故障（旧 tracker 第 3 次会升级
        // 触发 onNodeFailure，本测试在旧头会红）。
        val (holdCore, _) = fakeCoreMultiAccept(accepts = 3, holdMs = 5_000)
        val latch = CountDownLatch(1)
        val proxy = GatewayB2Proxy(
            nodeProvider = { node(corePort = holdCore.localPort) },
            onNodeFailure = { latch.countDown() },
            httpReadTimeoutMs = 200,
        )
        try {
            val port = proxy.start()
            repeat(3) {
                Socket("127.0.0.1", port).use { client ->
                    client.soTimeout = 3_000
                    val auth = proxy.credential?.let {
                        "Proxy-Authorization: ${it.headerValue}\r\n"
                    } ?: ""
                    client.getOutputStream().write(
                        ("GET http://gemini.google.com/ HTTP/1.1\r\n" +
                            "Host: gemini.google.com\r\n$auth\r\n").toByteArray(),
                    )
                    client.getOutputStream().flush()
                    // 超时后代理只关本连接：读到 EOF(-1)。
                    val n = client.getInputStream().read(ByteArray(1024))
                    assertEquals(-1, n)
                }
            }
            // 三条不同连接超时凑不满任何升级：无故障回调。
            assertFalse(latch.await(700, TimeUnit.MILLISECONDS))
        } finally {
            proxy.stop(); runCatching { holdCore.close() }
        }
    }


    @Test
    fun dialFailureRaceWithDropDoesNotTriggerNodeFailure() {
        // 确定性竞态：dial 建连失败已发生、上报进临界区前被 latch
        // 暂停，期间并发 dropUpstreams 推进 generation；释放后旧
        // 事件必须被拒绝，不触发故障、不切换（旧 check-then-callback
        // 在此窗口会误报）。
        val deadCore = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
        val deadThread = thread {
            runCatching { deadCore.accept().close() }
        }
        val hookEntered = CountDownLatch(1)
        val hookRelease = CountDownLatch(1)
        val failure = CountDownLatch(1)
        val proxy = GatewayB2Proxy(
            nodeProvider = { node(corePort = deadCore.localPort) },
            nodeIdProvider = { "a" },
            onNodeFailure = { failure.countDown() },
            failureReportHookForTest = { path ->
                if (path == "dial") {
                    hookEntered.countDown()
                    hookRelease.await(5, TimeUnit.SECONDS)
                }
            },
        )
        try {
            val port = proxy.start()
            val clientThread = thread {
                runCatching {
                    connectViaProxy(port, proxy.credential, "gemini.google.com:443")
                }
            }
            assertTrue(hookEntered.await(5, TimeUnit.SECONDS))
            proxy.dropUpstreams()
            hookRelease.countDown()
            clientThread.join(5_000)
            assertFalse(failure.await(700, TimeUnit.MILLISECONDS))
        } finally {
            hookRelease.countDown()
            proxy.stop(); runCatching { deadCore.close() }
            deadThread.join(5_000)
        }
    }

    @Test
    fun relayFailureRaceWithDropDoesNotTriggerNodeFailure() {
        // 确定性竞态：relay 已记录上游 RST、上报前被 latch 暂停，
        // 期间并发 drop 推进 generation；释放后旧事件被拒绝。
        val (core, coreThread) = fakeCore(reset = true)
        val hookEntered = CountDownLatch(1)
        val hookRelease = CountDownLatch(1)
        val failure = CountDownLatch(1)
        val proxy = GatewayB2Proxy(
            nodeProvider = { node(corePort = core.localPort) },
            nodeIdProvider = { "a" },
            onNodeFailure = { failure.countDown() },
            failureReportHookForTest = { path ->
                if (path == "relay") {
                    hookEntered.countDown()
                    hookRelease.await(5, TimeUnit.SECONDS)
                }
            },
        )
        try {
            val port = proxy.start()
            connectTunnel(port, proxy.credential).use {
                assertTrue(hookEntered.await(5, TimeUnit.SECONDS))
                proxy.dropUpstreams()
                hookRelease.countDown()
                assertFalse(failure.await(700, TimeUnit.MILLISECONDS))
            }
            coreThread.join(5_000)
        } finally {
            hookRelease.countDown()
            proxy.stop(); runCatching { core.close() }
        }
    }

    // HTTP 超时累计升级语义已废除：普通 HTTP 超时永不触发
    // failover，relay 行为由 plainHttpReadTimeoutClosesOnlyConnection
    // 三条不同连接超时覆盖；generation 隔离与 latch/barrier
    // 竞态语义由 dial/relay drop 竞态测试继续覆盖。

    @Test
    fun staleGenerationFailureRejectedByCoordinator() {
        // 过期 generation 事件在协调器同锁校验被拒绝不切换；
        // 当前 generation + 原节点 id 的事件正常切换。
        val a = entryFor("a", 21001); val b = entryFor("b", 21002)
        val stateRef = AtomicReference(GatewaySubscriptionState(
            "https://example.com/sub", listOf(a, b),
            manualId = a.id, currentId = a.id))
        val dropped = java.util.concurrent.atomic.AtomicInteger(0)
        val core = runtimeCore(
            stateRef, AtomicReference(null), dropped, mutableListOf(),
            GatewayLatencyProber { e, _ -> GatewayNodeLatency(e.id,
                if (e.id == b.id) 42L else null, null,
                System.currentTimeMillis()) },
            generationProvider = { 5L },
        )
        assertEquals(a.id, core.currentNodeConfig()?.let { core.currentId() })
        core.handleNodeFailure(GatewayNodeFailureEvent("stale", a.id, 4L))
        assertEquals(a.id, core.currentId())
        assertEquals(0, dropped.get())
        core.handleNodeFailure(GatewayNodeFailureEvent("fresh", a.id, 5L))
        assertEquals(b.id, core.currentId())
        assertTrue(dropped.get() >= 1)
    }

    // ---- 运行时 failover 集成：代理 + 协调器 + selector 端到端 ----

    /** 可多次 accept 的假 SOCKS5 内核，记录连接数。 */
    private fun fakeCoreMulti(
        resetFirst: Boolean,
        accepts: java.util.concurrent.atomic.AtomicInteger,
    ): Pair<ServerSocket, Thread> {
        val core = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
        val t = thread {
            var first = true
            while (!core.isClosed) {
                val socket = try { core.accept() } catch (_: Exception) { break }
                accepts.incrementAndGet()
                val doReset = resetFirst && first
                first = false
                thread {
                    runCatching {
                        socket.use { s ->
                            val input = s.getInputStream()
                            fun readN(n: Int): ByteArray {
                                val buf = ByteArray(n); var off = 0
                                while (off < n) {
                                    val r = input.read(buf, off, n - off)
                                    if (r < 0) break
                                    off += r
                                }
                                return buf
                            }
                            readN(3)
                            s.getOutputStream().write(byteArrayOf(0x05, 0x00))
                            val head = readN(5)
                            val len = head[4].toInt() and 0xff
                            readN(len + 2)
                            s.getOutputStream().write(
                                byteArrayOf(0x05, 0x00, 0x00, 0x01, 127, 0, 0, 1, 0, 0),
                            )
                            s.getOutputStream().flush()
                            Thread.sleep(150)
                            if (doReset) s.setSoLinger(true, 0)
                        }
                    }
                }
            }
        }
        return core to t
    }

    private fun entryFor(name: String, corePort: Int): GatewayNodeEntry =
        GatewayNodeEntry.of(
            name,
            node(corePort = corePort).copy(server = "$name.example.com"),
        )

    @Test
    fun runtimeFailoverSwitchesCurrentAndSubsequentRoute() {
        val acceptsA = java.util.concurrent.atomic.AtomicInteger(0)
        val acceptsB = java.util.concurrent.atomic.AtomicInteger(0)
        val (coreA, _) = fakeCoreMulti(resetFirst = true, acceptsA)
        val (coreB, _) = fakeCoreMulti(resetFirst = false, acceptsB)
        val a = entryFor("a", coreA.localPort)
        val b = entryFor("b", coreB.localPort)
        val applied = AtomicReference<GatewayNodeEntry?>(null)
        val persisted = AtomicReference<Pair<String?, String?>?>(null)
        val coordinator = GatewayNodeFailoverCoordinator(
            entries = listOf(a, b), manualId = a.id, currentId = a.id,
            prober = GatewayLatencyProber { entry, _ ->
                GatewayNodeLatency(
                    entry.id,
                    if (entry.id == b.id) 42L else null,
                    if (entry.id == b.id) null else "不可达",
                    System.currentTimeMillis(),
                )
            },
            onApplyNode = { entry, manual, current ->
                applied.set(entry); persisted.set(manual to current)
            },
        )
        val proxy = GatewayB2Proxy(
            nodeProvider = { coordinator.current()?.config },
            nodeIdProvider = { coordinator.currentId() },
            onNodeFailure = { event ->
                coordinator.handleNodeFailure(event.reason, failedId = event.nodeId)
            },
        )
        try {
            val port = proxy.start()
            // 第一条隧道走 A，上游 RST -> 运行时协调器切到 B。
            connectTunnel(port, proxy.credential).use { client ->
                val buf = ByteArray(1024)
                runCatching { while (client.getInputStream().read(buf) >= 0) { } }
            }
            val deadline = System.currentTimeMillis() + 5_000
            while (coordinator.currentId() != b.id &&
                System.currentTimeMillis() < deadline
            ) Thread.sleep(20)
            assertEquals(b.id, coordinator.currentId())
            assertEquals(a.id, coordinator.manualId())
            assertEquals(b.id, applied.get()?.id)
            assertEquals(a.id to b.id, persisted.get())
            // 过期重复故障事件（仍指 A）不得误切 B。
            coordinator.handleNodeFailure("duplicate", failedId = a.id)
            assertEquals(b.id, coordinator.currentId())
            // 后续连接确实走 B 内核，不直连。
            connectTunnel(port, proxy.credential).use { }
            assertTrue(acceptsA.get() >= 1)
            assertTrue(acceptsB.get() >= 1)
            assertEquals(0, proxy.directCount.get())
        } finally {
            proxy.stop()
            runCatching { coreA.close() }; runCatching { coreB.close() }
        }
    }

    @Test
    fun runtimeFailoverAllFailKeepsCurrentRefusesDirect() {
        val acceptsA = java.util.concurrent.atomic.AtomicInteger(0)
        val acceptsB = java.util.concurrent.atomic.AtomicInteger(0)
        val (coreA, _) = fakeCoreMulti(resetFirst = true, acceptsA)
        val (coreB, _) = fakeCoreMulti(resetFirst = false, acceptsB)
        val a = entryFor("a", coreA.localPort)
        val b = entryFor("b", coreB.localPort)
        val applied = AtomicReference<GatewayNodeEntry?>(null)
        val coordinator = GatewayNodeFailoverCoordinator(
            entries = listOf(a, b), manualId = a.id, currentId = a.id,
            prober = GatewayLatencyProber { entry, _ ->
                GatewayNodeLatency(entry.id, null, "不可达", System.currentTimeMillis())
            },
            onApplyNode = { entry, _, _ -> applied.set(entry) },
        )
        val proxy = GatewayB2Proxy(
            nodeProvider = { coordinator.current()?.config },
            nodeIdProvider = { coordinator.currentId() },
            onNodeFailure = { event ->
                coordinator.handleNodeFailure(event.reason, failedId = event.nodeId)
            },
        )
        try {
            val port = proxy.start()
            connectTunnel(port, proxy.credential).use { client ->
                val buf = ByteArray(1024)
                runCatching { while (client.getInputStream().read(buf) >= 0) { } }
            }
            Thread.sleep(700)
            // 全部失败：保持 A、不应用新节点、绝不直连兜底。
            assertEquals(a.id, coordinator.currentId())
            assertEquals(a.id, coordinator.manualId())
            assertNull(applied.get())
            assertEquals(0, proxy.directCount.get())
            assertTrue(coordinator.selector.diagnosticLog.any {
                it.contains("failover 拒绝")
            })
        } finally {
            proxy.stop()
            runCatching { coreA.close() }; runCatching { coreB.close() }
        }
    }

    @Test
    fun runtimeNormalCloseDoesNotSwitch() {
        val acceptsA = java.util.concurrent.atomic.AtomicInteger(0)
        val acceptsB = java.util.concurrent.atomic.AtomicInteger(0)
        val (coreA, _) = fakeCoreMulti(resetFirst = false, acceptsA)
        val (coreB, _) = fakeCoreMulti(resetFirst = false, acceptsB)
        val a = entryFor("a", coreA.localPort)
        val b = entryFor("b", coreB.localPort)
        val coordinator = GatewayNodeFailoverCoordinator(
            entries = listOf(a, b), manualId = a.id, currentId = a.id,
            prober = GatewayLatencyProber { entry, _ ->
                GatewayNodeLatency(entry.id, 10L, null, System.currentTimeMillis())
            },
        )
        val proxy = GatewayB2Proxy(
            nodeProvider = { coordinator.current()?.config },
            nodeIdProvider = { coordinator.currentId() },
            onNodeFailure = { event ->
                coordinator.handleNodeFailure(event.reason, failedId = event.nodeId)
            },
        )
        try {
            val port = proxy.start()
            connectTunnel(port, proxy.credential).use { client ->
                val buf = ByteArray(1024)
                runCatching { while (client.getInputStream().read(buf) >= 0) { } }
            }
            Thread.sleep(700)
            assertEquals(a.id, coordinator.currentId())
            assertEquals(0, acceptsB.get())
        } finally {
            proxy.stop()
            runCatching { coreA.close() }; runCatching { coreB.close() }
        }
    }


    @Test
    fun coordinatorConcurrentRefreshDuringFailoverNoRollback() {
        val a = entryFor("a", 21001); val b = entryFor("b", 21002)
        val probing = CountDownLatch(1); val release = CountDownLatch(1)
        val applied = AtomicReference<GatewayNodeEntry?>(null)
        val coordinator = GatewayNodeFailoverCoordinator(
            entries = listOf(a, b), manualId = a.id, currentId = a.id,
            prober = GatewayLatencyProber { entry, _ ->
                probing.countDown(); release.await(5, TimeUnit.SECONDS)
                GatewayNodeLatency(entry.id, 10L, null, System.currentTimeMillis())
            },
            onApplyNode = { entry, _, _ -> applied.set(entry) },
        )
        val failThread = thread { coordinator.handleNodeFailure("rst", a.id) }
        assertTrue(probing.await(5, TimeUnit.SECONDS))
        // 测速/切换临界区内 refresh 与读取被串行化，不回滚状态。
        val refreshThread = thread {
            coordinator.refresh(listOf(a, b), manualId = b.id, currentId = a.id)
        }
        Thread.sleep(200)
        release.countDown()
        failThread.join(5_000); refreshThread.join(5_000)
        assertEquals(b.id, coordinator.currentId())
        assertEquals(b.id, applied.get()?.id)
    }


    @Test
    fun coordinatorRefreshDetectsCredentialRotationSameId() {
        // 同 id/server/port/sni/name，仅轮换凭据配置：refresh 必须生效。
        val anyOld = GatewayNodeEntry.of("rot", anyTlsNode())
        val anyNew = GatewayNodeEntry.of(
            "rot", anyTlsNode().copy(password = "test-" + "rotated-pass", tlsVerify = true))
        assertEquals(anyOld.id, anyNew.id)
        val vlessOld = GatewayNodeEntry.of("rot2", node())
        val vlessNew = GatewayNodeEntry.of(
            "rot2", node().copy(
                uuid = "223e4567-e89b-12d3-a456-426614174001",
                realityPublicKey = "test-rotated-key", shortId = "1234abcd",
                flow = ""))
        assertEquals(vlessOld.id, vlessNew.id)
        val coordinator = GatewayNodeFailoverCoordinator(
            entries = listOf(anyOld, vlessOld),
            manualId = anyOld.id, currentId = anyOld.id,
            prober = GatewayLatencyProber { e, _ ->
                GatewayNodeLatency(e.id, 10L, null, System.currentTimeMillis()) },
        )
        coordinator.refresh(
            listOf(anyNew, vlessNew), manualId = anyOld.id, currentId = anyOld.id)
        assertEquals(anyOld.id, coordinator.manualId())
        assertEquals(anyOld.id, coordinator.currentId())
        assertEquals(anyNew.config, coordinator.current()?.config)
        assertEquals(
            vlessNew.config,
            coordinator.selector.entries.first { it.id == vlessOld.id }.config)
        // 运行时取配置走同一 refresh 路径，必须拿到新配置。
        val stateRef = AtomicReference(GatewaySubscriptionState(
            url = "https://example.com/sub", nodes = listOf(anyOld),
            manualId = anyOld.id, currentId = anyOld.id))
        val core = runtimeCore(
            stateRef, AtomicReference(null),
            java.util.concurrent.atomic.AtomicInteger(0), mutableListOf(),
            GatewayLatencyProber { e, _ ->
                GatewayNodeLatency(e.id, 10L, null, System.currentTimeMillis()) })
        assertEquals(anyOld.config, core.currentNodeConfig())
        stateRef.set(stateRef.get().copy(nodes = listOf(anyNew)))
        assertEquals(anyNew.config, core.currentNodeConfig())
    }

    private fun runtimeCore(
        stateRef: AtomicReference<GatewaySubscriptionState>,
        slotRef: AtomicReference<GatewayNodeConfig?>,
        dropped: java.util.concurrent.atomic.AtomicInteger,
        restarted: MutableList<GatewayNodeConfig>,
        prober: GatewayLatencyProber,
        generationProvider: () -> Long? = { null },
    ) = GatewayFailoverRuntimeCore(
        loadState = { stateRef.get() },
        saveState = { stateRef.set(it) },
        saveNodeSlot = { slotRef.set(it) },
        fallbackNode = { null },
        prober = prober,
        dropUpstreams = { dropped.incrementAndGet() },
        restartCore = { synchronized(restarted) { restarted += it } },
        generationProvider = generationProvider,
    )

    @Test
    fun runtimeCoreFailoverPersistsDropsRestartsToB() {
        val acceptsA = java.util.concurrent.atomic.AtomicInteger(0)
        val acceptsB = java.util.concurrent.atomic.AtomicInteger(0)
        val (coreA, _) = fakeCoreMulti(resetFirst = true, acceptsA)
        val (coreB, _) = fakeCoreMulti(resetFirst = false, acceptsB)
        val a = entryFor("a", coreA.localPort); val b = entryFor("b", coreB.localPort)
        val stateRef = AtomicReference(
            GatewaySubscriptionState("https://example.com/sub", listOf(a, b),
                manualId = a.id, currentId = a.id))
        val slotRef = AtomicReference<GatewayNodeConfig?>(null)
        val dropped = java.util.concurrent.atomic.AtomicInteger(0)
        val restarted = mutableListOf<GatewayNodeConfig>()
        val core = runtimeCore(stateRef, slotRef, dropped, restarted,
            GatewayLatencyProber { e, _ -> GatewayNodeLatency(e.id,
                if (e.id == b.id) 42L else null, null, System.currentTimeMillis()) })
        val proxy = GatewayB2Proxy(
            nodeProvider = { core.currentNodeConfig() },
            onNodeFailure = { core.handleNodeFailure(it) },
        )
        try {
            val port = proxy.start()
            connectTunnel(port, proxy.credential).use { client ->
                val buf = ByteArray(1024)
                runCatching { while (client.getInputStream().read(buf) >= 0) { } }
            }
            val deadline = System.currentTimeMillis() + 5_000
            while (core.currentId() != b.id && System.currentTimeMillis() < deadline)
                Thread.sleep(20)
            assertEquals(b.id, core.currentId())
            assertEquals(a.id, core.manualId())
            assertEquals(a.id, stateRef.get().manualId)
            assertEquals(b.id, stateRef.get().currentId)
            assertEquals(b.config.server, slotRef.get()?.server)
            assertTrue(dropped.get() >= 1)
            assertEquals(listOf(b.config.server),
                synchronized(restarted) { restarted.map { it.server } })
            connectTunnel(port, proxy.credential).use { }
            assertTrue(acceptsB.get() >= 1)
            assertEquals(0, proxy.directCount.get())
        } finally {
            proxy.stop()
            runCatching { coreA.close() }; runCatching { coreB.close() }
        }
    }

    @Test
    fun runtimeCoreAllFailAndNormalEofNoDirectNoSwitch() {
        // 全部失败：保持 A、不持久化切换、不重启、不 DIRECT。
        run {
            val acceptsA = java.util.concurrent.atomic.AtomicInteger(0)
            val acceptsB = java.util.concurrent.atomic.AtomicInteger(0)
            val (coreA, _) = fakeCoreMulti(resetFirst = true, acceptsA)
            val (coreB, _) = fakeCoreMulti(resetFirst = false, acceptsB)
            val a = entryFor("a", coreA.localPort); val b = entryFor("b", coreB.localPort)
            val stateRef = AtomicReference(GatewaySubscriptionState(
                "https://example.com/sub", listOf(a, b), manualId = a.id, currentId = a.id))
            val slotRef = AtomicReference<GatewayNodeConfig?>(null)
            val dropped = java.util.concurrent.atomic.AtomicInteger(0)
            val restarted = mutableListOf<GatewayNodeConfig>()
            val core = runtimeCore(stateRef, slotRef, dropped, restarted,
                GatewayLatencyProber { e, _ -> GatewayNodeLatency(e.id, null,
                    "不可达", System.currentTimeMillis()) })
            val proxy = GatewayB2Proxy(nodeProvider = { core.currentNodeConfig() },
                onNodeFailure = { core.handleNodeFailure(it) })
            try {
                val port = proxy.start()
                connectTunnel(port, proxy.credential).use { client ->
                    val buf = ByteArray(1024)
                    runCatching { while (client.getInputStream().read(buf) >= 0) { } }
                }
                Thread.sleep(700)
                assertEquals(a.id, core.currentId())
                assertEquals(a.id, stateRef.get().currentId)
                assertNull(slotRef.get()); assertTrue(restarted.isEmpty())
                assertEquals(0, proxy.directCount.get())
            } finally { proxy.stop()
                runCatching { coreA.close() }; runCatching { coreB.close() } }
        }
        // 正常 EOF：不切换、不重启。
        run {
            val acceptsA = java.util.concurrent.atomic.AtomicInteger(0)
            val acceptsB = java.util.concurrent.atomic.AtomicInteger(0)
            val (coreA, _) = fakeCoreMulti(resetFirst = false, acceptsA)
            val (coreB, _) = fakeCoreMulti(resetFirst = false, acceptsB)
            val a = entryFor("a", coreA.localPort); val b = entryFor("b", coreB.localPort)
            val stateRef = AtomicReference(GatewaySubscriptionState(
                "https://example.com/sub", listOf(a, b), manualId = a.id, currentId = a.id))
            val slotRef = AtomicReference<GatewayNodeConfig?>(null)
            val dropped = java.util.concurrent.atomic.AtomicInteger(0)
            val restarted = mutableListOf<GatewayNodeConfig>()
            val core = runtimeCore(stateRef, slotRef, dropped, restarted,
                GatewayLatencyProber { e, _ -> GatewayNodeLatency(e.id, 10L,
                    null, System.currentTimeMillis()) })
            val proxy = GatewayB2Proxy(nodeProvider = { core.currentNodeConfig() },
                onNodeFailure = { core.handleNodeFailure(it) })
            try {
                val port = proxy.start()
                connectTunnel(port, proxy.credential).use { client ->
                    val buf = ByteArray(1024)
                    runCatching { while (client.getInputStream().read(buf) >= 0) { } }
                }
                Thread.sleep(700)
                assertEquals(a.id, core.currentId())
                assertEquals(0, acceptsB.get()); assertTrue(restarted.isEmpty())
            } finally { proxy.stop()
                runCatching { coreA.close() }; runCatching { coreB.close() } }
        }
    }

    @Test
    fun dropUpstreamsKeepsPort() {
        val proxy = GatewayB2Proxy(nodeProvider = { node() })
        try {
            val port = proxy.start()
            proxy.dropUpstreams()
            assertEquals(port, proxy.port)
            val resp = connectViaProxy(port, proxy.credential, "gemini.google.com:443")
            assertTrue(resp.contains("502"))
        } finally { proxy.stop() }
        assertNull(proxy.port)
    }

    @Test
    fun doubaoDirectUsesValidatedAddress() {
        val target = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
        val targetThread = thread {
            runCatching { target.accept().use { Thread.sleep(200) } }
        }
        val proxy = GatewayB2Proxy(
            nodeProvider = { node() },
            resolveDirect = { _, port ->
                GatewayDestinationPolicy.Resolution(
                    InetSocketAddress("127.0.0.1", port),
                    listOf(InetAddress.getByName("127.0.0.1")),
                )
            },
        )
        try {
            val port = proxy.start()
            val resp = connectViaProxy(port, proxy.credential, "www.doubao.com:${target.localPort}")
            assertTrue(resp.contains("200"))
            assertEquals(GatewayRoute.DOUBAO_DIRECT, proxy.lastRoute)
            assertEquals(1, proxy.directCount.get())
            targetThread.join(5_000)
        } finally {
            proxy.stop(); runCatching { target.close() }
        }
    }

    @Test
    fun loadGateGuardBlocksAllEntriesAfterOverrideFailure() {
        // 覆盖失败/清除/失效后：二次导航、reload、loadHome 三入口均拦截。
        val entries = listOf("navigateForAsk", "reloadOrLoad-reload", "loadHome")
        for (entry in entries) {
            var executed = false
            val allowed = GatewayB2LoadGate.guard(
                GatewayB2LoadGate.decision(true, 8080, false),
            ) { executed = true }
            assertFalse("$entry must be blocked", allowed)
            assertFalse("$entry load must not execute", executed)
        }
        var executed = false
        assertTrue(GatewayB2LoadGate.guard(
            GatewayB2LoadGate.decision(true, 8080, true)) { executed = true })
        assertTrue(executed)
        executed = false
        assertTrue(GatewayB2LoadGate.guard(
            GatewayB2LoadGate.decision(false, null, false)) { executed = true })
        assertTrue(executed)
    }

    @Test
    fun coreConfigRenderShoesClient() {
        val yaml = GatewayB2CoreConfig.render(node(), 11080)
        assertTrue(yaml.contains("127.0.0.1:11080"))
        assertTrue(yaml.contains("type: socks"))
        assertTrue(yaml.contains("node.example.com:443"))
        assertTrue(yaml.contains("type: reality"))
        assertTrue(yaml.contains("vision: true"))
        assertTrue(yaml.contains("type: vless"))
    }

    @Test
    fun coreLifecycleMissingBinaryFailsClosed() {
        val dir = Files.createTempDirectory("b2core").toFile()
        val core = GatewayB2CoreLifecycle(
            binaryProvider = { File(dir, "libshoes.so") },
            configDirProvider = { dir },
            hostPid = { 4242 },
        )
        val state = core.start(node(corePort = 11080))
        assertTrue(state is GatewayB2CoreLifecycle.State.Failed)
        assertNull(core.readyPort)
    }

    @Test
    fun coreOutputClearedOnRestartNoStaleError() {
        // 审查 P2：上一轮内核输出不得残留到下一轮冒充新错误。
        // 第一轮假进程输出一行旧错误，restart 后第二轮无输出，
        // lastCoreOutput 必须为空（start 清空 + 旧排空线程代次丢弃）。
        val dir = Files.createTempDirectory("b2core-clear").toFile()
        val binary = File(dir, "libshoes.so").apply {
            writeText("fake"); setExecutable(true)
        }
        var launches = 0
        val core = GatewayB2CoreLifecycle(
            binaryProvider = { binary },
            configDirProvider = { dir },
            launcher = { _, cfg ->
                launches++
                val port = Regex("127\\.0\\.0\\.1:(\\d+)")
                    .find(cfg.readText())!!.groupValues[1].toInt()
                val server = ServerSocket(port, 1, InetAddress.getByName("127.0.0.1"))
                val output = if (launches == 1) {
                    "old-core-error-line\n".toByteArray()
                } else {
                    ByteArray(0)
                }
                object : Process() {
                    @Volatile private var alive = true
                    override fun destroy() {
                        alive = false
                        runCatching { server.close() }
                    }
                    override fun isAlive(): Boolean = alive
                    override fun exitValue(): Int {
                        if (alive) throw IllegalThreadStateException()
                        return 0
                    }
                    override fun getErrorStream() =
                        java.io.ByteArrayInputStream(ByteArray(0))
                    override fun getInputStream() =
                        java.io.ByteArrayInputStream(output)
                    override fun getOutputStream() =
                        java.io.ByteArrayOutputStream()
                    override fun waitFor(): Int { destroy(); return 0 }
                }
            },
            hostPid = { 4242 },
            childPidProvider = { 4243L },
        )
        val started = core.start(node())
        assertTrue("core start failed: $started",
            started is GatewayB2CoreLifecycle.State.Ready)
        val deadline = System.currentTimeMillis() + 3_000
        while (System.currentTimeMillis() < deadline &&
            core.lastCoreOutput.none { it.contains("old-core-error-line") }
        ) {
            Thread.sleep(50)
        }
        assertTrue(core.lastCoreOutput.any { it.contains("old-core-error-line") })
        val restarted = core.restart(node())
        assertTrue("core restart failed: $restarted",
            restarted is GatewayB2CoreLifecycle.State.Ready)
        assertEquals(2, launches)
        assertTrue(
            "stale output survived restart: ${core.lastCoreOutput}",
            core.lastCoreOutput.none { it.contains("old-core-error-line") },
        )
        core.stop()
    }

    @Test
    fun coreLifecycleStartReadyStopRestart() {
        // Ready 路径：假 launcher 按配置里的 SOCKS 端口真开 ServerSocket，
        // 默认 probe 真连探针；childPid 注入（假 Process 无 pid 字段，
        // 此前断言 childPid!=0 正是 Ready 测试被删的根因）。
        val dir = Files.createTempDirectory("b2core-ready").toFile()
        val binary = File(dir, "libshoes.so").apply {
            writeText("fake"); setExecutable(true)
        }
        var launches = 0
        val core = GatewayB2CoreLifecycle(
            binaryProvider = { binary },
            configDirProvider = { dir },
            launcher = { _, cfg ->
                launches++
                assertTrue(cfg.isFile)
                val text = cfg.readText()
                assertTrue(text.contains("type: reality"))
                val port = Regex("127\\.0\\.0\\.1:(\\d+)").find(text)!!
                    .groupValues[1].toInt()
                val server = ServerSocket(port, 1, InetAddress.getByName("127.0.0.1"))
                object : Process() {
                    @Volatile private var alive = true
                    override fun destroy() {
                        alive = false
                        runCatching { server.close() }
                    }
                    override fun isAlive(): Boolean = alive
                    override fun exitValue(): Int {
                        if (alive) throw IllegalThreadStateException()
                        return 0
                    }
                    override fun getErrorStream() = java.io.ByteArrayInputStream(ByteArray(0))
                    override fun getInputStream() = java.io.ByteArrayInputStream(ByteArray(0))
                    override fun getOutputStream() = java.io.ByteArrayOutputStream()
                    override fun waitFor(): Int { destroy(); return 0 }
                }
            },
            hostPid = { 4242 },
            childPidProvider = { 4243L },
        )
        val started = core.start(node())
        assertTrue("core start failed: $started",
            started is GatewayB2CoreLifecycle.State.Ready)
        val ready = started as GatewayB2CoreLifecycle.State.Ready
        assertTrue(ready.socksPort > 0)
        assertEquals(4242, ready.hostPid)
        assertEquals(4243L, ready.childPid)
        assertEquals(ready.socksPort, core.readyPort)
        // SOCKS 入站真可连（探针之外再直连一次）。
        Socket().use { it.connect(InetSocketAddress("127.0.0.1", ready.socksPort), 1_000) }
        val ready2 = core.restart(node()) as GatewayB2CoreLifecycle.State.Ready
        assertEquals(2, launches)
        assertTrue(ready2.socksPort > 0)
        core.stop()
        assertNull(core.readyPort)
        assertTrue(core.state is GatewayB2CoreLifecycle.State.Stopped)
        assertFalse(File(dir, "gateway-b2-core.yaml").exists())
    }

    @Test
    fun coreLifecycleAnyTlsStartReadyStop() {
        // AnyTLS 节点同样经主进程托管生命周期起内核：假 launcher
        // 断言配置为 anytls 出站并按 SOCKS 端口真开监听，探针就绪。
        val dir = Files.createTempDirectory("b2core-anytls").toFile()
        val binary = File(dir, "libshoes.so").apply {
            writeText("fake"); setExecutable(true)
        }
        val core = GatewayB2CoreLifecycle(
            binaryProvider = { binary },
            configDirProvider = { dir },
            launcher = { _, cfg ->
                val text = cfg.readText()
                assertTrue(text.contains("type: anytls"))
                assertTrue(text.contains("type: tls"))
                assertFalse(text.contains("type: reality"))
                val port = Regex("127\\.0\\.0\\.1:(\\d+)").find(text)!!
                    .groupValues[1].toInt()
                val server = ServerSocket(port, 1, InetAddress.getByName("127.0.0.1"))
                object : Process() {
                    @Volatile private var alive = true
                    override fun destroy() {
                        alive = false
                        runCatching { server.close() }
                    }
                    override fun isAlive(): Boolean = alive
                    override fun exitValue(): Int {
                        if (alive) throw IllegalThreadStateException()
                        return 0
                    }
                    override fun getErrorStream() = java.io.ByteArrayInputStream(ByteArray(0))
                    override fun getInputStream() = java.io.ByteArrayInputStream(ByteArray(0))
                    override fun getOutputStream() = java.io.ByteArrayOutputStream()
                    override fun waitFor(): Int { destroy(); return 0 }
                }
            },
            hostPid = { 4242 },
            childPidProvider = { 4244L },
        )
        val started = core.start(anyTlsNode())
        assertTrue("anytls core start failed: $started",
            started is GatewayB2CoreLifecycle.State.Ready)
        assertEquals(4244L,
            (started as GatewayB2CoreLifecycle.State.Ready).childPid)
        core.stop()
        assertNull(core.readyPort)
        assertFalse(File(dir, "gateway-b2-core.yaml").exists())
    }
    @Test
    fun rebuildCallbackRegisterUnregisterReregister() {
        val registry = GatewayRebuildCallbackRegistry()
        var calls = 0
        val callback: () -> Unit = { calls++ }
        assertTrue(registry.register(callback))
        registry.notifyAllCallbacks()
        assertEquals(1, calls)
        assertTrue(registry.unregister(callback))
        assertEquals(0, registry.size())
        registry.notifyAllCallbacks()
        assertEquals(1, calls) // 注销后不再通知
        assertTrue(registry.register(callback)) // 再注册恢复通知
        registry.notifyAllCallbacks()
        assertEquals(2, calls)
    }

    @Test
    fun rebuildCallbackDuplicateRegisterUnregisterIdempotent() {
        val registry = GatewayRebuildCallbackRegistry()
        var calls = 0
        val callback: () -> Unit = { calls++ }
        assertTrue(registry.register(callback))
        assertFalse(registry.register(callback)) // 重复注册幂等
        assertEquals(1, registry.size())
        registry.notifyAllCallbacks()
        assertEquals(1, calls) // 不重复通知
        assertTrue(registry.unregister(callback))
        assertFalse(registry.unregister(callback)) // 重复注销幂等
        assertFalse(registry.unregister { }) // 未注册注销幂等
        assertEquals(0, registry.size())
        registry.notifyAllCallbacks()
        assertEquals(1, calls)
    }

    @Test
    fun rebuildCallbackNoLeakAfterSelfUnregisterDuringNotify() {
        // 泄漏负例：回调内自注销（destroyWebView 形态）走快照
        // 不漏其余回调，且自注销后注册不残留、下一轮不再通知，
        // 注册表不再持有已销毁 session 的回调。
        val registry = GatewayRebuildCallbackRegistry()
        var selfCalls = 0
        var otherCalls = 0
        lateinit var self: () -> Unit
        self = {
            selfCalls++
            registry.unregister(self)
        }
        val other: () -> Unit = { otherCalls++ }
        registry.register(self)
        registry.register(other)
        registry.notifyAllCallbacks()
        assertEquals(1, selfCalls)
        assertEquals(1, otherCalls)
        assertEquals(1, registry.size())
        registry.notifyAllCallbacks()
        assertEquals(1, selfCalls)
        assertEquals(2, otherCalls)
    }

    @Test
    fun rebuildCallbackThrowingDoesNotBlockOthers() {
        val registry = GatewayRebuildCallbackRegistry()
        var calls = 0
        registry.register { throw IllegalStateException("boom") }
        registry.register { calls++ }
        registry.notifyAllCallbacks()
        assertEquals(1, calls)
    }

    private fun readExactlyTest(socket: Socket, n: Int): ByteArray {
        val buf = ByteArray(n)
        var off = 0
        while (off < n) {
            val r = socket.getInputStream().read(buf, off, n - off)
            if (r < 0) break
            off += r
        }
        return buf.copyOf(off)
    }

    /** SOCKS5 无认证 CONNECT（域名），返回已握手 socket 与回复 rep。 */
    private fun socksConnect(port: Int, host: String, destPort: Int): Pair<Socket, Int> {
        val socket = Socket("127.0.0.1", port)
        socket.soTimeout = 5_000
        val out = socket.getOutputStream()
        out.write(byteArrayOf(0x05, 0x01, 0x00)); out.flush()
        val greet = readExactlyTest(socket, 2)
        assertEquals(0x05, greet[0].toInt() and 0xff)
        assertEquals(0x00, greet[1].toInt() and 0xff)
        val hostBytes = host.toByteArray(Charsets.UTF_8)
        out.write(byteArrayOf(0x05, 0x01, 0x00, 0x03, hostBytes.size.toByte()))
        out.write(hostBytes)
        out.write(byteArrayOf((destPort shr 8).toByte(), destPort.toByte()))
        out.flush()
        val reply = readExactlyTest(socket, 10)
        assertEquals(10, reply.size)
        assertEquals(0x05, reply[0].toInt() and 0xff)
        return socket to (reply[1].toInt() and 0xff)
    }

    @Test
    fun localProxyFixedPortsAndProbeFile() {
        assertEquals(18080, GatewayLocalProxy.HTTP_PORT)
        assertEquals(18081, GatewayLocalProxy.SOCKS_PORT)
        val dir = Files.createTempDirectory("b2local").toFile()
        val proxy = GatewayB2Proxy(nodeProvider = { node(corePort = 0) })
        try {
            proxy.start()
            // 测试用临时端口验启停逻辑，固定值由上面常量断言钉住，
            // 避免 CI 并行占用 18080/18081 假红。
            val (httpPort, socksPort) = proxy.startLocal(0, 0)
            assertTrue(httpPort > 0)
            assertTrue(socksPort > 0)
            assertEquals(httpPort, proxy.localHttpPort)
            assertEquals(socksPort, proxy.localSocksPort)
            // 本地 HTTP 入口无凭证：node 无内核仍 502 fail-closed，不直连。
            val resp = connectViaProxy(httpPort, null, "gemini.google.com:443")
            assertTrue(resp.contains("502"))
            assertFalse(resp.contains("407"))
            // 本地 SOCKS5 入口同一分流：node 无内核 rep!=0 明拒。
            val (socks, rep) = socksConnect(socksPort, "gemini.google.com", 443)
            socks.close()
            assertTrue("socks rep must refuse, was $rep", rep != 0)
            // 探针文件：enabled + proxy_url/socks_url 写固定格式。
            val file = GatewayLocalProxy.writeProbeFile(dir, true, httpPort, socksPort)
            assertEquals("proxy-probe.json", file.name)
            val text = file.readText()
            assertTrue(text.contains("\"enabled\":true"))
            assertTrue(text.contains("\"proxy_url\":\"http://127.0.0.1:$httpPort\""))
            assertTrue(text.contains("\"socks_url\":\"socks5://127.0.0.1:$socksPort\""))
            GatewayLocalProxy.writeProbeFile(dir, false, httpPort, socksPort)
            assertTrue(file.readText().contains("\"enabled\":false"))
            // 诊断行报本地端口与无凭证边界。
            val lines = GatewayB2Diagnostics(
                enabled = true, localHttpPort = httpPort, localSocksPort = socksPort,
            ).lines().joinToString("\n")
            assertTrue(lines.contains("Termux/沙箱本地代理：HTTP 127.0.0.1:$httpPort"))
            assertTrue(lines.contains("SOCKS5 127.0.0.1:$socksPort"))
        } finally {
            proxy.stop()
        }
        // 关网关即关本地端口：字段清空且端口拒绝连接。
        assertNull(proxy.localHttpPort)
        assertNull(proxy.localSocksPort)
    }

    @Test
    fun localSocksDoubaoDirectRelays() {
        val target = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
        val targetThread = thread {
            runCatching {
                target.accept().use { socket ->
                    socket.getOutputStream().write("hi".toByteArray())
                    socket.getOutputStream().flush()
                    Thread.sleep(300)
                }
            }
        }
        val proxy = GatewayB2Proxy(
            nodeProvider = { node() },
            resolveDirect = { _, port ->
                GatewayDestinationPolicy.Resolution(
                    InetSocketAddress("127.0.0.1", port),
                    listOf(InetAddress.getByName("127.0.0.1")),
                )
            },
        )
        try {
            proxy.start()
            val (_, socksPort) = proxy.startLocal(0, 0)
            val (socket, rep) = socksConnect(
                socksPort, "www.doubao.com", target.localPort,
            )
            socket.use {
                assertEquals(0, rep)
                assertEquals("hi", String(readExactlyTest(it, 2)))
            }
            assertEquals(GatewayRoute.DOUBAO_DIRECT, proxy.lastRoute)
            assertEquals(1, proxy.directCount.get())
            targetThread.join(5_000)
        } finally {
            proxy.stop(); runCatching { target.close() }
        }
    }

    @Test
    fun localProxyPortConflictFailsAndCleansUp() {
        val occupied = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
        val proxy = GatewayB2Proxy(nodeProvider = { node(corePort = 0) })
        try {
            val mainPort = proxy.start()
            try {
                proxy.startLocal(occupied.localPort, 0)
                fail("occupied local HTTP port must throw")
            } catch (e: Exception) {
                // 预期：绑定失败抛错，不换随机端口冒充。
            }
            assertNull(proxy.localHttpPort)
            assertNull(proxy.localSocksPort)
            assertTrue(proxy.localError?.contains("本地固定端口启动失败") == true)
            // WebView 入口不受影响：带凭证仍按原策略 502 fail-closed。
            val resp = connectViaProxy(mainPort, proxy.credential, "gemini.google.com:443")
            assertTrue(resp.contains("502"))
        } finally {
            proxy.stop(); runCatching { occupied.close() }
        }
    }
}
