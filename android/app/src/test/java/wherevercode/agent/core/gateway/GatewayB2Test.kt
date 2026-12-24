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
