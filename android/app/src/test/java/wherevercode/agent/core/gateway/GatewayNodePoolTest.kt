// WhereverCode Agent — Android tests
//
// 网关节点池纯逻辑单测：测速注入假 connect 函数，不真连网；
// 选择/故障切换 fail-closed；切换日志容量与并发；豆包直连域名
// 正例/负例（仿冒域名不误放）。真机/真实节点 NOT_RUN。

package wherevercode.agent.core.gateway

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.ConnectException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class GatewayNodePoolTest {

    private fun config(
        server: String = "node.example.com",
        port: Int = 443,
        type: GatewayNodeType = GatewayNodeType.VLESS_REALITY,
        tlsVerify: Boolean = true,
    ): GatewayNodeConfig = GatewayNodeConfig(
        server = server,
        port = port,
        uuid = "00000000-0000-0000-0000-000000000001",
        realityPublicKey = "test-public-key",
        shortId = "abcd",
        sni = "www.example.com",
        flow = "xtls-rprx-vision",
        coreSocksPort = 0,
        type = type,
        password = "test-only-value",
        tlsVerify = tlsVerify,
    )

    private fun node(name: String, server: String = "$name.example.com"): GatewaySubscriptionNode =
        GatewaySubscriptionNode(name, config(server = server))

    private fun latency(name: String, ms: Long?): GatewayNodeLatency =
        GatewayNodeLatency(name, ms, if (ms == null) "ConnectException" else null)

    // ---- 测速 measure ----

    @Test
    fun measureSuccessReturnsInjectedLatencyAndPassesArgs() {
        var seenHost: String? = null
        var seenPort = -1
        var seenTimeout = -1
        val result = GatewayNodeSpeedTest.measure(
            "n1", config(server = "a.example.com", port = 8443), timeoutMs = 1234,
        ) { host, port, timeout ->
            seenHost = host
            seenPort = port
            seenTimeout = timeout
            42L
        }
        assertEquals("n1", result.nodeName)
        assertEquals(42L, result.latencyMs)
        assertNull(result.error)
        assertTrue(result.ok)
        assertEquals("a.example.com", seenHost)
        assertEquals(8443, seenPort)
        assertEquals(1234, seenTimeout)
    }

    @Test
    fun measureFailureReturnsNullLatencyAndSanitizedError() {
        val result = GatewayNodeSpeedTest.measure("n1", config()) { _, _, _ ->
            throw ConnectException("refused by secret-node.example.com token-xyz")
        }
        assertNull(result.latencyMs)
        assertFalse(result.ok)
        // 只报异常类名，message 里的 server/敏感串不得透出。
        assertEquals("ConnectException", result.error)
        assertFalse(result.error!!.contains("secret-node"))
        assertFalse(result.error!!.contains("token-xyz"))
    }

    @Test
    fun measureInvalidTimeoutDoesNotConnect() {
        var calls = 0
        val connect: (String, Int, Int) -> Long = { _, _, _ -> calls++; 1L }
        assertEquals(
            "invalid_timeout",
            GatewayNodeSpeedTest.measure("n1", config(), timeoutMs = 0, connect = connect).error,
        )
        assertEquals(
            "invalid_timeout",
            GatewayNodeSpeedTest.measure("n1", config(), timeoutMs = -5, connect = connect).error,
        )
        assertEquals(0, calls)
    }

    @Test
    fun measureInvalidConfigDoesNotConnect() {
        var calls = 0
        val connect: (String, Int, Int) -> Long = { _, _, _ -> calls++; 1L }
        assertEquals(
            "invalid_config",
            GatewayNodeSpeedTest.measure("n1", config(server = "  "), connect = connect).error,
        )
        assertEquals(
            "invalid_config",
            GatewayNodeSpeedTest.measure("n1", config(port = 0), connect = connect).error,
        )
        assertEquals(
            "invalid_config",
            GatewayNodeSpeedTest.measure("n1", config(port = 65536), connect = connect).error,
        )
        assertEquals(0, calls)
    }

    @Test
    fun measureNegativeLatencyIsFailureZeroIsOk() {
        val negative = GatewayNodeSpeedTest.measure("n1", config()) { _, _, _ -> -1L }
        assertNull(negative.latencyMs)
        assertEquals("invalid_latency", negative.error)
        val zero = GatewayNodeSpeedTest.measure("n1", config()) { _, _, _ -> 0L }
        assertEquals(0L, zero.latencyMs)
        assertNull(zero.error)
    }

    @Test
    fun measureConfigOnlyOverloadHasBlankName() {
        val result = GatewayNodeSpeedTest.measure(config()) { _, _, _ -> 7L }
        assertEquals("", result.nodeName)
        assertEquals(7L, result.latencyMs)
    }

    @Test
    fun measureSubscriptionNodeUsesNodeName() {
        val result = GatewayNodeSpeedTest.measure(node("tokyo-1")) { _, _, _ -> 9L }
        assertEquals("tokyo-1", result.nodeName)
        assertEquals(9L, result.latencyMs)
    }

    @Test
    fun measureAnyTlsWithInjectedConnectSkipsRealTls() {
        // 注入假 connect 时 AnyTLS 也不真做 TLS 握手。
        val anyTls = config(type = GatewayNodeType.ANYTLS, tlsVerify = false)
        val result = GatewayNodeSpeedTest.measure("any1", anyTls) { _, _, _ -> 15L }
        assertEquals(15L, result.latencyMs)
        assertNull(result.error)
    }

    @Test
    fun sniParametersUsesSniServerNameListAndHttpsAlgorithm() {
        val params = GatewayNodeSpeedTest.sniParameters("www.example.com", tlsVerify = true)
        assertEquals(1, params.serverNames.size)
        assertEquals("www.example.com", (params.serverNames[0] as javax.net.ssl.SNIHostName).asciiName)
        assertEquals("HTTPS", params.endpointIdentificationAlgorithm)
        val blank = GatewayNodeSpeedTest.sniParameters("  ", tlsVerify = false)
        assertTrue(blank.serverNames.isNullOrEmpty())
        assertNull(blank.endpointIdentificationAlgorithm)
    }

    // ---- 批量测速 measureAll ----

    @Test
    fun measureAllSortsSuccessAscFailuresLastTieByName() {
        val nodes = listOf(node("slow"), node("fast"), node("dead"), node("mid"), node("also-fast"), node("aaa-dead"))
        val byHost = mapOf(
            "slow.example.com" to 300L,
            "fast.example.com" to 50L,
            "mid.example.com" to 120L,
            "also-fast.example.com" to 50L,
        )
        val results = GatewayNodeSpeedTest.measureAll(nodes, connect = { host, _, _ ->
            byHost[host] ?: throw ConnectException("down")
        })
        assertEquals(
            listOf("also-fast", "fast", "mid", "slow", "aaa-dead", "dead"),
            results.map { it.nodeName },
        )
        assertEquals(listOf(50L, 50L, 120L, 300L), results.take(4).map { it.latencyMs })
        assertTrue(results.drop(4).all { it.latencyMs == null && it.error == "ConnectException" })
    }

    @Test
    fun measureAllEmptyReturnsEmpty() {
        assertEquals(
            emptyList<GatewayNodeLatency>(),
            GatewayNodeSpeedTest.measureAll(emptyList(), connect = { _, _, _ -> 1L }),
        )
    }

    @Test
    fun measureAllParallelismClamped() {
        val nodes = listOf(node("a"), node("b"))
        val connect: (String, Int, Int) -> Long = { _, _, _ -> 10L }
        assertEquals(2, GatewayNodeSpeedTest.measureAll(nodes, connect = connect, parallelism = 0).size)
        assertEquals(2, GatewayNodeSpeedTest.measureAll(nodes, connect = connect, parallelism = -3).size)
        assertEquals(2, GatewayNodeSpeedTest.measureAll(nodes, connect = connect, parallelism = 1000).size)
    }

    @Test
    fun measureAllRunsConcurrently() {
        val nodes = (1..4).map { node("n$it") }
        val inFlight = AtomicInteger(0)
        val maxInFlight = AtomicInteger(0)
        val results = GatewayNodeSpeedTest.measureAll(nodes, parallelism = 4, connect = { _, _, _ ->
            val now = inFlight.incrementAndGet()
            maxInFlight.updateAndGet { maxOf(it, now) }
            try {
                Thread.sleep(100)
                10L
            } finally {
                inFlight.decrementAndGet()
            }
        })
        assertEquals(4, results.size)
        assertTrue("expected concurrent connects, max=${maxInFlight.get()}", maxInFlight.get() >= 2)
    }

    @Test
    fun sortResultsOrdersSuccessThenFailures() {
        val sorted = GatewayNodeSpeedTest.sortResults(
            listOf(latency("b", null), latency("a", 30), latency("c", 10), latency("a-dead", null)),
        )
        assertEquals(listOf("c", "a", "a-dead", "b"), sorted.map { it.nodeName })
    }

    // ---- 节点选择 ----

    @Test
    fun pickFastestPicksLowestIgnoringFailures() {
        val latencies = listOf(latency("slow", 300), latency("dead", null), latency("fast", 40))
        assertEquals("fast", GatewayNodeSelection.pickFastest(latencies))
    }

    @Test
    fun pickFastestNullWhenNoneUsable() {
        assertNull(GatewayNodeSelection.pickFastest(emptyList()))
        assertNull(GatewayNodeSelection.pickFastest(listOf(latency("a", null), latency("b", null))))
        // 空名字的结果（config-only 测速）不进选择。
        assertNull(GatewayNodeSelection.pickFastest(listOf(latency("", 1))))
    }

    @Test
    fun pickFastestTieBreaksByName() {
        val latencies = listOf(latency("zeta", 50), latency("alpha", 50))
        assertEquals("alpha", GatewayNodeSelection.pickFastest(latencies))
    }

    @Test
    fun nextAfterFailureExcludesCurrentAndFailed() {
        val latencies = listOf(
            latency("cur", 10), latency("failed-fast", 20),
            latency("next", 30), latency("later", 40),
        )
        assertEquals(
            "next",
            GatewayNodeSelection.nextAfterFailure("cur", latencies, setOf("failed-fast")),
        )
    }

    @Test
    fun nextAfterFailureExcludesCurrentEvenIfNotMarkedFailed() {
        val latencies = listOf(latency("cur", 10), latency("other", 20))
        assertEquals(
            "other",
            GatewayNodeSelection.nextAfterFailure("cur", latencies, emptySet()),
        )
    }

    @Test
    fun nextAfterFailureNullWhenAllExcludedFailClosed() {
        val latencies = listOf(latency("cur", 10), latency("dead", null))
        // 无可用节点返回 null（fail-closed），绝不回退直连/复用当前。
        assertNull(GatewayNodeSelection.nextAfterFailure("cur", latencies, setOf("dead")))
        assertNull(GatewayNodeSelection.nextAfterFailure(null, emptyList(), emptySet()))
    }

    @Test
    fun nextAfterFailureWithNullCurrentPicksFastestNotFailed() {
        val latencies = listOf(latency("a", 10), latency("b", 20))
        assertEquals("b", GatewayNodeSelection.nextAfterFailure(null, latencies, setOf("a")))
    }

    @Test
    fun resolveManualWinsOverAuto() {
        assertEquals(
            "manual-node",
            GatewayNodeSelection.resolve("manual-node", "auto-node", setOf("manual-node", "auto-node")),
        )
    }

    @Test
    fun resolveFallsBackToAutoWhenManualMissingOrBlank() {
        val available = setOf("auto-node")
        assertEquals("auto-node", GatewayNodeSelection.resolve("gone", "auto-node", available))
        assertEquals("auto-node", GatewayNodeSelection.resolve(null, "auto-node", available))
        assertEquals("auto-node", GatewayNodeSelection.resolve("  ", "auto-node", available))
    }

    @Test
    fun resolveNullWhenNeitherAvailable() {
        assertNull(GatewayNodeSelection.resolve("gone", "also-gone", setOf("other")))
        assertNull(GatewayNodeSelection.resolve(null, null, setOf("other")))
        assertNull(GatewayNodeSelection.resolve("x", "y", emptySet()))
    }

    @Test
    fun resolveTrimsNames() {
        assertEquals(
            "node-a",
            GatewayNodeSelection.resolve("  node-a ", "node-b", setOf("node-a", "node-b")),
        )
    }

    // ---- 切换记录 ----

    @Test
    fun switchLogLinesFormatWithNulls() {
        val log = GatewaySwitchLog()
        log.record(1000L, null, "node-a", "auto_fastest")
        log.record(GatewaySwitchRecord(2000L, "node-a", "node-b", "failover"))
        log.record(3000L, "node-b", null, "all_failed")
        assertEquals(
            listOf(
                "1000 - -> node-a : auto_fastest",
                "2000 node-a -> node-b : failover",
                "3000 node-b -> - : all_failed",
            ),
            log.lines(),
        )
        assertEquals(3, log.size())
        assertEquals(listOf(1000L, 2000L, 3000L), log.snapshot().map { it.atMs })
    }

    @Test
    fun switchLogEvictsOldestBeyondCapacity() {
        val log = GatewaySwitchLog(capacity = 3)
        for (i in 1..5) log.record(i.toLong(), "n${i - 1}", "n$i", "switch")
        assertEquals(3, log.size())
        assertEquals(listOf(3L, 4L, 5L), log.snapshot().map { it.atMs })
    }

    @Test
    fun switchLogCapacityClampedToAtLeastOne() {
        val log = GatewaySwitchLog(capacity = 0)
        log.record(1L, null, "a", "x")
        log.record(2L, "a", "b", "y")
        assertEquals(1, log.size())
        assertEquals(2L, log.snapshot().single().atMs)
    }

    @Test
    fun switchLogClearEmpties() {
        val log = GatewaySwitchLog()
        log.record(1L, null, "a", "x")
        log.clear()
        assertEquals(0, log.size())
        assertEquals(emptyList<String>(), log.lines())
    }

    @Test
    fun switchLogFlattensNewlinesToOneLine() {
        val log = GatewaySwitchLog()
        log.record(1L, "a\nb", "c\rd", "reason\nwith newline")
        val lines = log.lines()
        assertEquals(1, lines.size)
        assertFalse(lines.single().contains("\n"))
        assertFalse(lines.single().contains("\r"))
        assertEquals("1 a b -> c d : reason with newline", lines.single())
    }

    @Test
    fun switchLogThreadSafeUnderConcurrentRecords() {
        val log = GatewaySwitchLog(capacity = 50)
        val threads = 8
        val perThread = 200
        val pool = Executors.newFixedThreadPool(threads)
        val done = CountDownLatch(threads)
        repeat(threads) { t ->
            pool.execute {
                repeat(perThread) { i ->
                    log.record((t * perThread + i).toLong(), "from-$t", "to-$i", "concurrent")
                    log.lines()
                }
                done.countDown()
            }
        }
        assertTrue(done.await(30, TimeUnit.SECONDS))
        pool.shutdownNow()
        assertEquals(50, log.size())
        assertEquals(50, log.lines().size)
    }

    // ---- 豆包直连域名 ----

    @Test
    fun doubaoDirectExactDomains() {
        for (host in listOf(
            "doubao.com", "doubao.cn", "byteimg.com", "zijieapi.com", "bytedance.com",
        )) {
            assertTrue(host, GatewayDoubaoDirectPolicy.isDirect(host))
        }
    }

    @Test
    fun doubaoDirectSubdomains() {
        for (host in listOf(
            "www.doubao.com", "api.doubao.cn", "p3.byteimg.com",
            "a.b.zijieapi.com", "open.bytedance.com", "deep.sub.domain.doubao.com",
        )) {
            assertTrue(host, GatewayDoubaoDirectPolicy.isDirect(host))
        }
    }

    @Test
    fun doubaoDirectRejectsLookalikes() {
        for (host in listOf(
            "evilbyteimg.com", "byteimg.com.evil.com", "notdoubao.com",
            "fakedoubao.cn", "doubao.com.evil.cn", "bytedance.com.cn",
            "doubao.co", "example.com", "google.com", "zijieapi.com.attacker.io",
        )) {
            assertFalse(host, GatewayDoubaoDirectPolicy.isDirect(host))
        }
    }

    @Test
    fun doubaoDirectNormalizesCaseTrailingDotPortAndSpace() {
        assertTrue(GatewayDoubaoDirectPolicy.isDirect("WWW.DOUBAO.COM"))
        assertTrue(GatewayDoubaoDirectPolicy.isDirect("doubao.com."))
        assertTrue(GatewayDoubaoDirectPolicy.isDirect("www.byteimg.com."))
        assertTrue(GatewayDoubaoDirectPolicy.isDirect("www.doubao.com:443"))
        assertTrue(GatewayDoubaoDirectPolicy.isDirect("  api.zijieapi.com  "))
        // 归一化不得把仿冒域名放进来。
        assertFalse(GatewayDoubaoDirectPolicy.isDirect("byteimg.com.evil.com."))
        assertFalse(GatewayDoubaoDirectPolicy.isDirect("evilbyteimg.com:443"))
        assertFalse(GatewayDoubaoDirectPolicy.isDirect("NOTDOUBAO.COM."))
    }

    @Test
    fun doubaoDirectRejectsEmptyAndIp() {
        assertFalse(GatewayDoubaoDirectPolicy.isDirect(""))
        assertFalse(GatewayDoubaoDirectPolicy.isDirect("   "))
        assertFalse(GatewayDoubaoDirectPolicy.isDirect("127.0.0.1"))
        assertFalse(GatewayDoubaoDirectPolicy.isDirect("."))
    }
}
