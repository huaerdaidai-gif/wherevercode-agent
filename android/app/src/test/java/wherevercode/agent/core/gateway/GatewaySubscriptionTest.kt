// WhereverCode Agent — Android tests
//
// 网关一包模块 A 单测：订阅解析（base64/anytls/vless/Clash YAML
// 逐条报错负例）、测速排序、自动选最快/故障切换/手动优先、
// 订阅自动更新失败保留旧节点。全假数据，不连真实节点/订阅；
// 真机 NOT_RUN。

package wherevercode.agent.core.gateway

import java.io.ByteArrayInputStream
import java.io.IOException
import java.util.Base64
import javax.net.ssl.SNIHostName
import javax.net.ssl.SSLParameters
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GatewaySubscriptionTest {

    private val anyTlsLine =
        "anytls://fake-pass-1@jp.example.com:443?sni=jp.example.com" +
            "&insecure=1#JP%2001"
    private val vlessLine =
        "vless://123e4567-e89b-12d3-a456-426614174000@us.example.com:8443" +
            "?security=reality&pbk=fake-public-key&sid=abcd1234" +
            "&sni=www.example.com&flow=xtls-rprx-vision#US%2001"

    // ---- 解析 ----

    @Test
    fun parseUriLinesAnyTlsAndVless() {
        val result = GatewaySubscriptionParser.parse("$anyTlsLine\n$vlessLine\n")
        assertEquals(2, result.nodes.size)
        assertTrue(result.errors.isEmpty())
        val any = result.nodes[0]
        assertEquals("JP 01", any.name)
        assertEquals(GatewayNodeType.ANYTLS, any.config.type)
        assertEquals("fake-pass-1", any.config.password)
        assertEquals(false, any.config.tlsVerify)
        val vless = result.nodes[1]
        assertEquals("US 01", vless.name)
        assertEquals(8443, vless.config.port)
        assertEquals("fake-public-key", vless.config.realityPublicKey)
        assertEquals("xtls-rprx-vision", vless.config.flow)
        // toString 不泄凭据。
        assertFalse(any.toString().contains("fake-pass-1"))
        assertFalse(vless.toString().contains("123e4567"))
    }

    @Test
    fun parseBase64Subscription() {
        val body = "$anyTlsLine\n$vlessLine"
        val encoded = Base64.getEncoder()
            .encodeToString(body.toByteArray(Charsets.UTF_8))
        val result = GatewaySubscriptionParser.parse(encoded)
        assertEquals(2, result.nodes.size)
        // urlsafe + 缺 padding 也认。
        val urlSafe = Base64.getUrlEncoder().withoutPadding()
            .encodeToString(body.toByteArray(Charsets.UTF_8))
        assertEquals(2, GatewaySubscriptionParser.parse(urlSafe).nodes.size)
    }

    @Test
    fun parsePerLineErrorsDoNotDropWholeBatch() {
        val text = listOf(
            anyTlsLine,
            "trojan://fake@x.example.com:443#nope",
            "anytls://@bad.example.com:443#missing-password",
            "vless://123e4567-e89b-12d3-a456-426614174000@x.example.com:443" +
                "?security=tls&sni=x.example.com#not-reality",
            "not-a-link",
            anyTlsLine, // 重复
            vlessLine,
        ).joinToString("\n")
        val result = GatewaySubscriptionParser.parse(text)
        assertEquals(2, result.nodes.size)
        assertEquals(5, result.errors.size)
        // 错误不回显凭据原文。
        val joined = result.errors.joinToString { it.reason }
        assertFalse(joined.contains("fake-pass-1"))
        assertTrue(joined.contains("不支持的协议"))
        assertTrue(joined.contains("重复节点"))
    }

    @Test
    fun parseClashYamlCommonFields() {
        val yaml = """
            port: 7890
            proxies:
              - name: "JP 01"
                type: anytls
                server: jp.example.com
                port: 443
                password: "fake-pass-1"
                sni: jp.example.com
                skip-cert-verify: true
              - name: US 01
                type: vless
                server: us.example.com
                port: 8443
                uuid: 123e4567-e89b-12d3-a456-426614174000
                flow: xtls-rprx-vision
                servername: www.example.com
                reality-opts:
                  public-key: fake-public-key
                  short-id: abcd1234
              - {name: HK 01, type: anytls, server: hk.example.com, port: 443, password: fake-pass-2}
              - name: SS 01
                type: ss
                server: ss.example.com
                port: 8388
                password: fake
                cipher: aes-128-gcm
            proxy-groups:
              - name: auto
                type: url-test
        """.trimIndent()
        val result = GatewaySubscriptionParser.parse(yaml)
        assertEquals(3, result.nodes.size)
        assertEquals(1, result.errors.size)
        assertTrue(result.errors[0].reason.contains("不支持的 Clash"))
        val vless = result.nodes.first { it.name == "US 01" }
        assertEquals("fake-public-key", vless.config.realityPublicKey)
        assertEquals("abcd1234", vless.config.shortId)
        assertEquals("www.example.com", vless.config.sni)
        val hk = result.nodes.first { it.name == "HK 01" }
        assertEquals(true, hk.config.tlsVerify)
        assertEquals("hk.example.com", hk.config.sni)
    }

    @Test
    fun parseRejectsEmptyGarbageAndOversize() {
        assertTrue(GatewaySubscriptionParser.parse("").nodes.isEmpty())
        assertTrue(GatewaySubscriptionParser.parse("   ").errors.isNotEmpty())
        assertTrue(
            GatewaySubscriptionParser.parse("!!!not-base64!!!")
                .nodes.isEmpty(),
        )
        val big = "a".repeat(GatewaySubscriptionParser.MAX_INPUT_CHARS + 1)
        val result = GatewaySubscriptionParser.parse(big)
        assertTrue(result.nodes.isEmpty())
        assertTrue(result.errors[0].reason.contains("过大"))
        val emptyClash = GatewaySubscriptionParser.parse("proxies: []\n")
        assertTrue(emptyClash.nodes.isEmpty())
        assertTrue(emptyClash.errors.isNotEmpty())
    }

    // ---- 测速排序 ----

    private fun entry(name: String, server: String) = GatewayNodeEntry.of(
        name,
        GatewayNodeConfig(
            server = server, port = 443, sni = server,
            type = GatewayNodeType.ANYTLS, password = "fake-$name",
        ),
    )

    private fun latency(id: String, ms: Long?) =
        GatewayNodeLatency(id, ms, if (ms == null) "连接超时" else null, 1_000)

    @Test
    fun latencySortReachableFirstUnreachableLast() {
        val a = entry("A", "a.example.com")
        val b = entry("B", "b.example.com")
        val c = entry("C", "c.example.com")
        val sorted = GatewayLatency.sort(
            listOf(a, b, c),
            listOf(latency(a.id, 300), latency(b.id, null), latency(c.id, 50)),
        )
        assertEquals(listOf("C", "A", "B"), sorted.map { it.first.name })
    }

    @Test
    fun duplicateQueryAndClashFieldsRejected() {
        val dupQuery = GatewaySubscriptionParser.parse(
            "anytls://fake@jp.example.com:443?insecure=0&insecure=1#JP",
        )
        assertEquals(0, dupQuery.nodes.size)
        assertTrue(dupQuery.errors.single().reason.contains("重复"))
        val dupClash = GatewaySubscriptionParser.parse(
            """
            proxies:
              - name: JP
                type: anytls
                server: jp.example.com
                server: evil.example.com
                port: 443
                password: fake
            """.trimIndent(),
        )
        assertEquals(0, dupClash.nodes.size)
        assertTrue(dupClash.errors.single().reason.contains("重复"))
    }

    @Test
    fun invalidAndDuplicateLatenciesNeverSelect() {
        val a = entry("A", "a.example.com")
        val b = entry("B", "b.example.com")
        val selector = GatewayNodeSelector(
            listOf(a, b), currentId = a.id, clock = { 0L },
        )
        // 负延迟与重复结果（后值翻可达）都不得把 B 选为最快。
        selector.applyLatencies(
            listOf(
                latency(a.id, 100), latency(b.id, -1),
            ),
        )
        assertEquals(a.id, selector.currentId)
        selector.applyLatencies(
            listOf(
                latency(a.id, 100), latency(b.id, null),
                latency(b.id, 1),
            ),
        )
        assertEquals(a.id, selector.currentId)
        val measured = GatewayLatency.measureAll(
            listOf(b),
            GatewayLatencyProber { _, _ -> latency(a.id, 1) },
        )
        assertNull(measured.single().latencyMs)
    }

    @Test
    fun coordinatorSpeedTestSelectsAndExposesLatencies() {
        val a = entry("A", "a.example.com")
        val b = entry("B", "b.example.com")
        var applied: String? = null
        val coordinator = GatewayNodeFailoverCoordinator(
            listOf(a, b), currentId = a.id,
            prober = GatewayLatencyProber { e, _ ->
                latency(e.id, if (e.id == b.id) 20 else 200)
            },
            onApplyNode = { entry, _, _ -> applied = entry.id },
        )
        val results = coordinator.speedTestAndSelect()
        assertEquals(2, results.size)
        assertEquals(b.id, coordinator.currentId())
        assertEquals(b.id, applied)
        assertEquals(2, coordinator.latencies().size)
    }

    @Test
    fun measureAllIsolatesFailures() {
        val a = entry("A", "a.example.com")
        val b = entry("B", "b.example.com")
        val results = GatewayLatency.measureAll(
            listOf(a, b),
            GatewayLatencyProber { e, _ ->
                if (e.id == a.id) throw RuntimeException("boom")
                latency(e.id, 42)
            },
        )
        assertEquals(2, results.size)
        assertNull(results.first { it.entryId == a.id }.latencyMs)
        assertEquals(42L, results.first { it.entryId == b.id }.latencyMs)
    }

    // ---- 选择 / 切换 ----

    @Test
    fun selectorAutoFastestWithHysteresis() {
        val a = entry("A", "a.example.com")
        val b = entry("B", "b.example.com")
        var now = 0L
        val selector = GatewayNodeSelector(listOf(a, b), clock = { now })
        selector.applyLatencies(listOf(latency(a.id, 200), latency(b.id, 100)))
        assertEquals(b.id, selector.currentId)
        // A 只快一点点（迟滞内）不抖动切换。
        now = 1_000
        selector.applyLatencies(listOf(latency(a.id, 90), latency(b.id, 100)))
        assertEquals(b.id, selector.currentId)
        // A 明显更快才切。
        selector.applyLatencies(listOf(latency(a.id, 40), latency(b.id, 100)))
        assertEquals(a.id, selector.currentId)
        assertEquals(2, selector.switchLog.size)
        assertEquals(
            GatewaySwitchReason.AUTO_FASTEST, selector.switchLog.last().reason,
        )
    }

    @Test
    fun selectorManualPriorityFailoverAndRecovery() {
        val a = entry("A", "a.example.com")
        val b = entry("B", "b.example.com")
        val selector = GatewayNodeSelector(listOf(a, b), clock = { 5_000L })
        assertTrue(selector.selectManual(a.id))
        // B 更快也不抢手动。
        selector.applyLatencies(listOf(latency(a.id, 300), latency(b.id, 50)))
        assertEquals(a.id, selector.currentId)
        // 手动不可达 -> 故障切换到 B，保留手动偏好。
        selector.applyLatencies(listOf(latency(a.id, null), latency(b.id, 50)))
        assertEquals(b.id, selector.currentId)
        assertEquals(a.id, selector.manualId)
        assertEquals(
            GatewaySwitchReason.FAILOVER, selector.switchLog.last().reason,
        )
        // 手动恢复 -> 切回。
        selector.applyLatencies(listOf(latency(a.id, 300), latency(b.id, 50)))
        assertEquals(a.id, selector.currentId)
        assertEquals(
            GatewaySwitchReason.MANUAL_RECOVERY,
            selector.switchLog.last().reason,
        )
        // 手动选不存在的节点被拒。
        assertFalse(selector.selectManual("no-such-id"))
        assertEquals(a.id, selector.currentId)
    }

    @Test
    fun selectorAllUnreachableKeepsCurrentFailClosed() {
        val a = entry("A", "a.example.com")
        val b = entry("B", "b.example.com")
        val selector = GatewayNodeSelector(
            listOf(a, b), currentId = a.id, clock = { 0L },
        )
        selector.applyLatencies(listOf(latency(a.id, null), latency(b.id, null)))
        assertEquals(a.id, selector.currentId)
        assertNotNull(selector.lastError)
        // 当前故障且无备选：保持当前，不直连兜底。
        selector.onCurrentFailure(
            listOf(latency(a.id, null), latency(b.id, null)),
        )
        assertEquals(a.id, selector.currentId)
        // 有备选时故障切换。
        selector.onCurrentFailure(
            listOf(latency(a.id, null), latency(b.id, 80)),
        )
        assertEquals(b.id, selector.currentId)
    }

    @Test
    fun tunnelInterruptedTriggersFailoverKeepsManualAndDiagnoses() {
        val a = entry("A", "a.example.com")
        val b = entry("B", "b.example.com")
        val c = entry("C", "c.example.com")
        val selector = GatewayNodeSelector(
            listOf(a, b, c), manualId = a.id, currentId = a.id,
            clock = { 7_000L },
        )
        // 已建立隧道中断：切其余最快可达（C），手动偏好保留。
        val next = selector.onTunnelInterrupted(
            listOf(latency(a.id, null), latency(b.id, 120), latency(c.id, 60)),
            detail = "Connection reset",
        )
        assertEquals(c.id, next?.id)
        assertEquals(c.id, selector.currentId)
        assertEquals(a.id, selector.manualId)
        assertEquals(
            GatewaySwitchReason.FAILOVER, selector.switchLog.last().reason,
        )
        assertTrue(selector.diagnosticLog.any {
            it.contains("隧道中断触发 failover") && it.contains("Connection reset")
        })
        assertTrue(selector.diagnosticLog.any {
            it.contains("failover 切换") && it.contains("手动偏好=${a.id} 保留")
        })
        // 手动节点恢复后仍切回（手动优先不变）。
        selector.applyLatencies(
            listOf(latency(a.id, 300), latency(b.id, 120), latency(c.id, 60)),
        )
        assertEquals(a.id, selector.currentId)
    }

    @Test
    fun tunnelInterruptedAllFailRefusesDirectFallback() {
        val a = entry("A", "a.example.com")
        val b = entry("B", "b.example.com")
        val selector = GatewayNodeSelector(
            listOf(a, b), manualId = a.id, currentId = a.id,
            clock = { 8_000L },
        )
        val next = selector.onTunnelInterrupted(
            listOf(latency(a.id, null), latency(b.id, null)),
            detail = "Read timed out",
        )
        // 全部失败：保持当前、拒绝直连兜底、诊断留痕。
        assertEquals(a.id, next?.id)
        assertEquals(a.id, selector.currentId)
        assertEquals(a.id, selector.manualId)
        assertNotNull(selector.lastError)
        assertTrue(selector.switchLog.isEmpty())
        assertTrue(selector.diagnosticLog.any {
            it.contains("failover 拒绝") && it.contains("不直连")
        })
    }

    // ---- 订阅更新 ----

    @Test
    fun updaterDueIntervalAndOff() {
        val updater = GatewaySubscriptionUpdater({ "" }, clock = { 10_000L })
        val base = GatewaySubscriptionState(
            url = "https://sub.example.com/fake-token",
            intervalHours = 24, updatedAtMs = 0,
        )
        assertTrue(updater.isDue(base))
        val fresh = base.copy(updatedAtMs = 10_000L)
        assertFalse(updater.isDue(fresh, 10_000L + 3_600_000L))
        assertTrue(updater.isDue(fresh, 10_000L + 24 * 3_600_000L))
        assertFalse(updater.isDue(base.copy(intervalHours = 0)))
        assertFalse(updater.isDue(base.copy(intervalHours = 9999)))
    }

    @Test
    fun updaterFailureKeepsOldNodesAndShowsError() {
        val old = entry("OLD", "old.example.com")
        val state = GatewaySubscriptionState(
            url = "https://sub.example.com/fake-token",
            nodes = listOf(old), updatedAtMs = 123L,
            manualId = old.id, currentId = old.id,
        )
        val throwing = GatewaySubscriptionUpdater(
            { throw RuntimeException("fetch https://sub.example.com/fake-token failed") },
            clock = { 999L },
        )
        val failed = throwing.update(state)
        assertTrue(failed is GatewaySubscriptionUpdater.Result.Failed)
        val kept = (failed as GatewaySubscriptionUpdater.Result.Failed).state
        assertEquals(listOf(old), kept.nodes)
        assertEquals(123L, kept.updatedAtMs)
        assertNotNull(kept.lastError)
        // 错误脱敏：不带订阅 URL/token。
        assertFalse(kept.lastError!!.contains("fake-token"))

        // 拉到垃圾内容同样保留旧节点。
        val garbage = GatewaySubscriptionUpdater({ "garbage" }, clock = { 999L })
        val kept2 = (garbage.update(state)
            as GatewaySubscriptionUpdater.Result.Failed).state
        assertEquals(listOf(old), kept2.nodes)
        assertEquals(123L, kept2.updatedAtMs)
    }

    @Test
    fun updaterSuccessReplacesAndPreservesSelection() {
        val parsed = GatewaySubscriptionParser.parse("$anyTlsLine\n$vlessLine")
        val jp = parsed.nodes[0]
        val state = GatewaySubscriptionState(
            url = "https://sub.example.com/fake-token",
            nodes = listOf(entry("OLD", "old.example.com")),
            updatedAtMs = 1L, lastError = "old error",
            manualId = jp.id, currentId = jp.id,
        )
        val updater = GatewaySubscriptionUpdater(
            { "$anyTlsLine\n$vlessLine\ntrojan://fake@x.example.com:443#x" },
            clock = { 777L },
        )
        val result = updater.update(state)
        assertTrue(result is GatewaySubscriptionUpdater.Result.Updated)
        val updatedResult =
            result as GatewaySubscriptionUpdater.Result.Updated
        val updated = updatedResult.state
        assertEquals(2, updated.nodes.size)
        assertEquals(777L, updated.updatedAtMs)
        assertNull(updated.lastError)
        assertEquals(jp.id, updated.manualId)
        assertEquals(1, updatedResult.parseErrors.size)
    }

    @Test
    fun codecRoundTripAndCorruptRejected() {
        val parsed = GatewaySubscriptionParser.parse("$anyTlsLine\n$vlessLine")
        val state = GatewaySubscriptionState(
            url = "https://sub.example.com/fake-token",
            nodes = parsed.nodes, intervalHours = 12, updatedAtMs = 42L,
            manualId = parsed.nodes[0].id,
        )
        val decoded = GatewaySubscriptionCodec.decode(
            GatewaySubscriptionCodec.encode(state),
        )
        assertNotNull(decoded)
        assertEquals(state.url, decoded!!.url)
        assertEquals(2, decoded.nodes.size)
        assertEquals("fake-pass-1", decoded.nodes[0].config.password)
        assertEquals(state.manualId, decoded.manualId)
        assertFalse(state.toString().contains("fake-token"))
        assertNull(GatewaySubscriptionCodec.decode("not json"))
        assertNull(GatewaySubscriptionCodec.decode("{}"))
    }

    // ---- 返工 ede8b0cf：ID 碰撞 / 字节上限 / 主机名验证 ----

    @Test
    fun sameEndpointDifferentCredentialsGetUniqueStableIds() {
        val line1 = "anytls://fake-pass-1@jp.example.com:443" +
            "?sni=jp.example.com#JP%2001"
        val line2 = "anytls://fake-pass-2@jp.example.com:443" +
            "?sni=jp.example.com#JP%2001"
        val parsed = GatewaySubscriptionParser.parse("$line1\n$line2")
        assertEquals(2, parsed.nodes.size)
        assertTrue(parsed.nodes[0].id != parsed.nodes[1].id)
        // id 不含凭据原文。
        assertFalse(parsed.nodes.any { it.id.contains("fake-pass") })
        // VLESS 同端点不同 UUID 同样消歧。
        val vless2 = vlessLine.replace(
            "123e4567-e89b-12d3-a456-426614174000",
            "123e4567-e89b-12d3-a456-426614174001",
        )
        val vlessParsed =
            GatewaySubscriptionParser.parse("$vlessLine\n$vless2")
        assertEquals(2, vlessParsed.nodes.size)
        assertTrue(vlessParsed.nodes[0].id != vlessParsed.nodes[1].id)
        // 编解码持久化 id：消歧后缀跨重启不变。
        val state = GatewaySubscriptionState(
            url = "https://sub.example.com/fake-token",
            nodes = parsed.nodes,
            manualId = parsed.nodes[1].id,
            currentId = parsed.nodes[1].id,
        )
        val decoded = GatewaySubscriptionCodec.decode(
            GatewaySubscriptionCodec.encode(state),
        )!!
        assertEquals(
            parsed.nodes.map { it.id }, decoded.nodes.map { it.id },
        )
        // 订阅更新重排：按完整 config 复用旧 id，手动偏好仍
        // 指向 fake-pass-2 那个节点，不被同端点节点混淆。
        val updater = GatewaySubscriptionUpdater(
            { "$line2\n$line1" }, clock = { 999L },
        )
        val updated = (updater.update(state)
            as GatewaySubscriptionUpdater.Result.Updated).state
        assertEquals(state.manualId, updated.manualId)
        assertEquals(
            "fake-pass-2",
            updated.nodes.first { it.id == updated.manualId }
                .config.password,
        )
        assertEquals(2, updated.nodes.map { it.id }.toSet().size)
    }

    @Test
    fun limitedReaderCountsBytesNotChars() {
        // 10 个三字节字符 = 30 字节：上限 30 放行、29 拒绝。
        val text = "界".repeat(10)
        assertEquals(
            text,
            GatewayLimitedUtf8Reader.read(
                ByteArrayInputStream(text.toByteArray(Charsets.UTF_8)),
                30,
            ),
        )
        var rejected = false
        try {
            GatewayLimitedUtf8Reader.read(
                ByteArrayInputStream(text.toByteArray(Charsets.UTF_8)),
                29,
            )
        } catch (_: IOException) {
            rejected = true
        }
        assertTrue(rejected)
        // 字符数远低于 2,000,000 但字节数超限，同样拒绝。
        val big = "界".repeat(700_000)
        assertTrue(big.length < 2_000_000)
        rejected = false
        try {
            GatewayLimitedUtf8Reader.read(
                ByteArrayInputStream(big.toByteArray(Charsets.UTF_8)),
                2_000_000,
            )
        } catch (_: IOException) {
            rejected = true
        }
        assertTrue(rejected)
    }

    @Test
    fun tlsProbePlanHostnameVerification() {
        // server 为 IP、SNI 为证书域名：peerHost 采用 SNI。
        val verify = GatewayTlsProbeParameters.plan(
            "203.0.113.7", "jp.example.com", tlsVerify = true,
        )
        assertEquals("jp.example.com", verify.sniHostName)
        assertEquals("jp.example.com", verify.peerHost)
        assertEquals("HTTPS", verify.endpointIdentificationAlgorithm)
        // 显式 skip-cert-verify：明确例外，不设主机名验证。
        val skip = GatewayTlsProbeParameters.plan(
            "203.0.113.7", "jp.example.com", tlsVerify = false,
        )
        assertEquals("jp.example.com", skip.sniHostName)
        assertEquals("jp.example.com", skip.peerHost)
        assertNull(skip.endpointIdentificationAlgorithm)
        // SNI 为 IP 字面量：peerHost 为该 IP 按 IP SAN 校验，
        // 不发送 SNI（peerhost 严格口径）。
        val ipSni = GatewayTlsProbeParameters.plan(
            "jp.example.com", "203.0.113.7", tlsVerify = true,
        )
        assertNull(ipSni.sniHostName)
        assertEquals("203.0.113.7", ipSni.peerHost)
        assertEquals("HTTPS", ipSni.endpointIdentificationAlgorithm)
        // SNI 为空/非法：回退 server 为验证主机，域名 server
        // 发送其 SNI。
        for (badSni in listOf("", "bad host!")) {
            val ip = GatewayTlsProbeParameters.plan(
                "jp.example.com", badSni, tlsVerify = true,
            )
            assertEquals("jp.example.com", ip.sniHostName)
            assertEquals("jp.example.com", ip.peerHost)
            assertEquals("HTTPS", ip.endpointIdentificationAlgorithm)
        }
    }

    /**
     * 本地假证书 TLS 握手：server=127.0.0.1、SNI=jp.example.com
     * （证书 SAN），tlsVerify=true 应成功（peerHost=SNI）；SNI
     * 不匹配应失败；skip-cert-verify 明确例外应成功。假证书
     * PKCS12（口令 fake-test-pass）仅单测用，非真实凭据。
     */
    @Test
    fun tlsProbeHandshakePeerHostUsesSni() {
        val keyStore = java.security.KeyStore.getInstance("PKCS12")
        keyStore.load(
            ByteArrayInputStream(
                Base64.getDecoder().decode(FAKE_TLS_P12_B64),
            ),
            "fake-test-pass".toCharArray(),
        )
        val kmf = javax.net.ssl.KeyManagerFactory.getInstance(
            javax.net.ssl.KeyManagerFactory.getDefaultAlgorithm(),
        ).apply { init(keyStore, "fake-test-pass".toCharArray()) }
        // 私钥条目不能直接作信任锚：抽证书建独立信任库。
        val trustStore = java.security.KeyStore.getInstance(
            java.security.KeyStore.getDefaultType(),
        ).apply {
            load(null, null)
            setCertificateEntry("fake", keyStore.getCertificate("fake"))
        }
        val tmf = javax.net.ssl.TrustManagerFactory.getInstance(
            javax.net.ssl.TrustManagerFactory.getDefaultAlgorithm(),
        ).apply { init(trustStore) }
        val serverCtx = javax.net.ssl.SSLContext.getInstance("TLS")
            .apply { init(kmf.keyManagers, null, null) }
        val clientCtx = javax.net.ssl.SSLContext.getInstance("TLS")
            .apply { init(null, tmf.trustManagers, null) }
        val prober = GatewayTcpTlsLatencyProber(
            socketFactory = { clientCtx.socketFactory },
        )

        fun probeOnce(sni: String, tlsVerify: Boolean): GatewayNodeLatency {
            val listener = java.net.ServerSocket(
                0, 1, java.net.InetAddress.getByName("127.0.0.1"),
            )
            val serverThread = Thread {
                runCatching {
                    listener.accept().use { raw ->
                        val ssl = serverCtx.socketFactory.createSocket(
                            raw, raw.inetAddress.hostAddress,
                            raw.port, true,
                        ) as javax.net.ssl.SSLSocket
                        // createSocket 默认 client 模式，服务端须显式切换。
                        ssl.useClientMode = false
                        ssl.use { it.startHandshake() }
                    }
                }
            }.apply { isDaemon = true; start() }
            try {
                val entry = GatewayNodeEntry.of(
                    "fake",
                    GatewayNodeConfig(
                        server = "127.0.0.1",
                        port = listener.localPort,
                        sni = sni,
                        type = GatewayNodeType.ANYTLS,
                        password = "fake-pass",
                        tlsVerify = tlsVerify,
                    ),
                )
                return prober.probe(entry, 5_000)
            } finally {
                runCatching { listener.close() }
                serverThread.join(2_000)
            }
        }

        // server 与 SNI 不同 + 校验开：按 SNI 校验证书成功。
        val ok = probeOnce("jp.example.com", true)
        assertNotNull("握手应成功，error=${ok.error}", ok.latencyMs)
        // 主机名不匹配 + 校验开：判不可达。
        assertNull(probeOnce("other.example.com", true).latencyMs)
        // skip-cert-verify 明确例外：不匹配也放行握手。
        assertNotNull(probeOnce("other.example.com", false).latencyMs)
    }

    // ---- SNI / endpoint identification（CI返修A round3）----

    @Test
    fun sniParametersUseSniHostNameAndHttpsEndpointIdentification() {
        val prober = GatewayTcpTlsLatencyProber()
        fun node(sni: String, tlsVerify: Boolean) = GatewayNodeConfig(
            server = "203.0.113.10", port = 443, sni = sni,
            type = GatewayNodeType.ANYTLS, password = "fake",
            tlsVerify = tlsVerify,
        )

        val params = prober.sslParametersFor(
            node("jp.example.com", tlsVerify = true), SSLParameters(),
        )
        // serverNames 元素须为 SNIHostName（SNIServerName 子类），
        // ASCII 主机名原样保留，不依赖 encoded。
        assertEquals(1, params.serverNames.size)
        val serverName = params.serverNames[0]
        assertTrue(serverName is SNIHostName)
        assertEquals(
            "jp.example.com", (serverName as SNIHostName).asciiName,
        )
        // tlsVerify=true：HTTPS endpoint identification 主机名校验。
        assertEquals("HTTPS", params.endpointIdentificationAlgorithm)

        // AnyTLS 显式关校验：不设算法，与 skip-cert-verify 一致，
        // 但 SNI 仍发送。
        val unverified = prober.sslParametersFor(
            node("jp.example.com", tlsVerify = false), SSLParameters(),
        )
        assertNull(unverified.endpointIdentificationAlgorithm)
        assertEquals(
            "jp.example.com",
            (unverified.serverNames[0] as SNIHostName).asciiName,
        )

        // IP 字面 SNI：不写 serverNames（SNI 不承载 IP），
        // tlsVerify=true 仍设 HTTPS 算法按 IP SAN 校验。
        val ipSni = prober.sslParametersFor(
            node("203.0.113.10", tlsVerify = true), SSLParameters(),
        )
        assertTrue(
            ipSni.serverNames == null || ipSni.serverNames.isEmpty(),
        )
        assertEquals("HTTPS", ipSni.endpointIdentificationAlgorithm)
    }

    @Test
    fun peerHostIsVerificationHostNotConnectionServer() {
        val prober = GatewayTcpTlsLatencyProber()
        fun node(
            server: String, sni: String, tlsVerify: Boolean = true,
        ) = GatewayNodeConfig(
            server = server, port = 443, sni = sni,
            type = GatewayNodeType.ANYTLS, password = "fake",
            tlsVerify = tlsVerify,
        )
        fun sniSent(node: GatewayNodeConfig): String? =
            prober.sslParametersFor(node, SSLParameters())
                .serverNames?.firstOrNull()
                ?.let { (it as SNIHostName).asciiName }

        // 审查阻断回归：server 为 IP、sni 为证书域名时，证书
        // 校验目标/peerHost 必须是 jp.example.com 而非连接 IP，
        // 发送的 SNI 与之一致。
        val ipServer = node("203.0.113.10", "jp.example.com")
        assertEquals("jp.example.com", prober.peerHostFor(ipServer))
        assertEquals("jp.example.com", sniSent(ipServer))
        assertEquals(
            "HTTPS",
            prober.sslParametersFor(ipServer, SSLParameters())
                .endpointIdentificationAlgorithm,
        )

        // server 与 sni 为不同域名：仍以 sni 为验证主机。
        val diffDomain = node("origin.example.net", "jp.example.com")
        assertEquals("jp.example.com", prober.peerHostFor(diffDomain))
        assertEquals("jp.example.com", sniSent(diffDomain))

        // IP 字面 sni：peerHost 为该 IP 按 IP SAN 校验，不发送 SNI。
        val ipSni = node("origin.example.net", "198.51.100.20")
        assertEquals("198.51.100.20", prober.peerHostFor(ipSni))
        assertNull(sniSent(ipSni))

        // IPv6 字面 sni（方括号去除）：peerHost 为该 IP，不发送 SNI。
        val v6Sni = node("203.0.113.10", "[2001:db8::10]")
        assertEquals("2001:db8::10", prober.peerHostFor(v6Sni))
        assertNull(sniSent(v6Sni))

        // sni 为空：回退 server 为验证主机，域名 server 发送其 SNI。
        val emptySni = node("origin.example.net", "")
        assertEquals("origin.example.net", prober.peerHostFor(emptySni))
        assertEquals("origin.example.net", sniSent(emptySni))

        // sni 非法：回退 server；server 为 IP 时 peerHost 为该 IP、
        // 不发送 SNI，HTTPS 校验不降级。
        val badSni = node("203.0.113.10", "bad_host!.example")
        assertEquals("203.0.113.10", prober.peerHostFor(badSni))
        assertNull(sniSent(badSni))
        assertEquals(
            "HTTPS",
            prober.sslParametersFor(badSni, SSLParameters())
                .endpointIdentificationAlgorithm,
        )

        // 非法 IPv6 SNI（::: / 2001:::1）不得误分类为 IP：
        // 回退域名 server 为验证主机并发送 server SNI。
        for (badV6 in listOf(":::", "2001:::1", "12345::1")) {
            val fallbackDomain = node("origin.example.net", badV6)
            assertEquals(
                "origin.example.net",
                prober.peerHostFor(fallbackDomain),
            )
            assertEquals(
                "origin.example.net",
                sniSent(fallbackDomain),
            )
        }

        // 非法 IPv6 SNI 回退 IP server：peerHost 为该 IP 按
        // IP SAN 校验、不发送 SNI，HTTPS 校验不降级。
        val fallbackIp = node("203.0.113.10", ":::")
        assertEquals("203.0.113.10", prober.peerHostFor(fallbackIp))
        assertNull(sniSent(fallbackIp))
        assertEquals(
            "HTTPS",
            prober.sslParametersFor(fallbackIp, SSLParameters())
                .endpointIdentificationAlgorithm,
        )

        // 合法展开/内嵌 v4 IPv6 仍为 IP：peerHost 为该 IP、
        // 不发送 SNI（保留压缩形态覆盖见上 v6Sni）。
        for (validV6 in listOf(
            "2001:0db8:0000:0000:0000:ff00:0042:8329",
            "::ffff:192.0.2.1",
        )) {
            val validNode = node("origin.example.net", validV6)
            assertEquals(validV6, prober.peerHostFor(validNode))
            assertNull(sniSent(validNode))
        }

        // AnyTLS tlsVerify=false：不设 endpoint identification，
        // 但 peerHost/SNI 口径不变，不冒充校验通过。
        val unverified = node(
            "203.0.113.10", "jp.example.com", tlsVerify = false,
        )
        assertEquals("jp.example.com", prober.peerHostFor(unverified))
        assertEquals("jp.example.com", sniSent(unverified))
        assertNull(
            prober.sslParametersFor(unverified, SSLParameters())
                .endpointIdentificationAlgorithm,
        )
    }

    private companion object {
        const val FAKE_TLS_P12_B64 =
            "MIIKOAIBAzCCCe4GCSqGSIb3DQEHAaCCCd8EggnbMIIJ1zCCBDIGCSqGSIb3DQEH" +
            "BqCCBCMwggQfAgEAMIIEGAYJKoZIhvcNAQcBMFcGCSqGSIb3DQEFDTBKMCkGCSqG" +
            "SIb3DQEFDDAcBAhrLoa+dkG/jwICCAAwDAYIKoZIhvcNAgkFADAdBglghkgBZQME" +
            "ASoEENGk5rVEqLdzqoOC0e4EtQ2AggOweppTLAWWwaBwGXDQnowcWvrUV8Uzgr/m" +
            "pxgHOYe9rg4TcXhNg4kEbKYaISok55Rh3+hhCpboICpjrNqdr8KIP8cgWcMJGAmT" +
            "r3SoKRMuiaJ20KuaYn4c7e3hebMOR3WG/zTTdhSOgOP2ugK2T7zpKPyX/r26Z23U" +
            "jIyDEaj0fPnTOZgFReCLVVyKmJVb+hCU4Il/KVUqgyQOHs2/bHHT/C1hxh6F0SVP" +
            "9bGccrF7Tu0PIVdXmKVF+P5d97PIClhG66oVzwPzHNnF+YPODehO34qbE7u0MnmX" +
            "g6IC56XhFnLnuwm7P2RiLVA8tvKQei8m7YABSZjHYFpzMgxsN/2ZKw2sW0lXBe6Z" +
            "8xhc3eV2rMuSEn0v3lK/xGUHXcZ9ksd2Th8wIx7+D3Ea8YzubcguJhASehNd76FG" +
            "TnuiXtpmptF2A/tl1CejVwwLk/6CLo9/wz0ldje6soI3Gt/pt/65vTehwj+35RsB" +
            "ZyvWU4h+CeImiG8mpGgBl5ge3ymJF6tUUToLsx8lD4nlrlghjvJYbhrPVRTyu9L6" +
            "Se4Ds+8V8ZhzAnSkqZY9rmOmqUbCr/geweERoKb2ZynfsN3xM0IYqSvF3V4OsNQk" +
            "svuHHm7yy0MYXHkXHlGDblXgdeeam31caPhu1uIfGr3l4B9bp7QN8N3hgdiykM7C" +
            "fAwcsHDq3oSPRb3VpVGpjDu0kY92L+vI3oNQQ9yU2LxLDQA27T2cTnr8a0/aQU+F" +
            "DJ2LZbGSldzTO7EFOxfz2CLNKzdo3M5zZ8uF907Ls1SsY7kE2GhaBLFkZ93lpCmO" +
            "er6R6IyyyMASKxIkPuaBfCqpU6NMajJxYxMYetie3QYF92rRObUEa4AQNRhz9OF6" +
            "3oCVmAlHLMrO8eQ4hSQb7P2sSUU/gaqYlfntTSdBxgkddn8VHQjTtJmOmMMS2U31" +
            "6oTpgJ91ljbJ3yOsaAnGIWpuYLPvoCDLzUaqLwmcRjS/9oUo4kXkLU+4FLhhV5TQ" +
            "mqWoCHEQA1oZeyVsbOf00d2gNUXhwO/7sqmBGez2P1zyAdvyE+XnnU/B1WN+MvIt" +
            "33cR3Q03hiODFaSNOxP24BuzOsye/iQmEfuRJrb9CU9eJCPwtPgI0/l92ma39JYU" +
            "YedE8VDW6L+z3I3iRq0iYP4EabPrbw2SczEPtedgkw4RjOzK4eNXqslAWZJsk6uf" +
            "zZCIEJ2TggloXKLHzMhdXGqADQeTtZtGabEacVLJlPgIoIEjXOSytZA9fzLk95CQ" +
            "b5w8dQHXZa8wggWdBgkqhkiG9w0BBwGgggWOBIIFijCCBYYwggWCBgsqhkiG9w0B" +
            "DAoBAqCCBTEwggUtMFcGCSqGSIb3DQEFDTBKMCkGCSqGSIb3DQEFDDAcBAhv+udt" +
            "TKwp4QICCAAwDAYIKoZIhvcNAgkFADAdBglghkgBZQMEASoEEGxEIuXdA6J5m8g6" +
            "/6rXNx4EggTQhz4O2jRF2zK8z+ImeY08y/vxZ9NAPw/mKLvnNPBwrUvfRfB3N8Dh" +
            "N4bGkakBSpoBlwDfOzOkJOODrBNmvdvLymL12TlcV7g29qEwRaBcyyUJxcshMHVw" +
            "PdbIQ86RnIoSVXsIOu1nz4DPxRZjwBdSw0dgqRz93p3wCvl4dllrSk/8bMfcY/Jo" +
            "Z9e0tpk4tHXfJNKbcZybjmpGFgQLruKfuZ2z6VIBNrsaksKekIZx0iuCEWEXuqWe" +
            "w4gLS4Hpmkg6SpOb704zx84Jpc8EB2G5ZHJtiF2rZAfAai2MQ+ZdO0sacXp0qBjO" +
            "y000dmGqqiXk1r0i44XDoq+KzU8+0g5MggAbfPRlDk/pB4G96bEMm9H9YDJBkArY" +
            "ShoWYvC6G56lXC6JRYEHPUHCC7xmsTU80WeR+Ow//2SU/BJMPcdSaPJ3XPu70kp/" +
            "sdZuG0V1+QCwzEBaLUvJQLi+43kMldQLkcbYPLYqSu7miGeLD+9N/pbaPflBeg6E" +
            "WLCkQHuH7af0GsNmiuBGtmyvn/pONJ+UQzWkZ0XSeVrQD9/w/AVkjPtoS/zYjhGF" +
            "IIoXGh3fpRFMZV81hwhzP2gX3EIYxzjQlD2RslKDBKjOM5rsLQu1BKP/vE2SXuQl" +
            "8h9nr4CCxVberO0mRaWCvrTlecIOcmyiRkiHEYQ85V0q+F7BQYEyapy2o3GZJ3S6" +
            "ZBjEqw3rqFT/VV3GgP/dReMglqpya/Yo/rTel7KcGwKwz7Jcs9ygYtpYagm7Tv1t" +
            "t9Ye3SdH2bdgi+o88g8g0pdhBJpGbHi1S8SYH+wQsIQmQQ8g1lhh3WIZ/mGfPGjy" +
            "nJyshtZoH9fWQSPbPsJrXgjWKWVr2R5aalSAGmLNPQ/EFQ9odvMefa8oKIWGjA6j" +
            "VVvi4ykGlaPWzpPnOIkhiSXRhWa+nlvdENWOpTs5/W6KKJZOB5OnghryHVcFB5d2" +
            "sWnxU1n73zW+9k1kV07BgDwG4fplK/G1/0IefrDbCJY4VUlKA6B9k9qAyQq6rTFT" +
            "NxBn2rCn+6HdU+MIft4hCUh18MNcpp6F1QXSu8YpxC9hfaE6Ij7IjoMZPDYC09iW" +
            "AynQ2LqHHeGE8wlEd4yAxUzsNa2YHtSAbcuau7obWmQ6DgRyn3GRvbbp0/32IG87" +
            "9PESQPlGriHQke+rcgse86LMArEoUlRg+uDtohalPfrh/GY9WS7OKkFtT2zroup0" +
            "2nNRv+XmUELs+Lt3K2zOTdUrXUsS+/Vjz2YzWg+Sq0QwxexX23tbwYHi/nHz7UTK" +
            "zEFJ+2xAXmKiMS3JGFY07qpvP/O4LO2KrG+v/BjL+UbR4LQ99DfAPYvM+64SjJ76" +
            "2yiPgFevc0ydnmi+tb1uTBk0UsIokLK2zu4iRJze26hWuitkTJ+O4fxA4Ydp4o0u" +
            "2IsQij8dCWx5iCx6ZVK308XCVk5fFtl2qV2tqkyDgWH8cjN8QkbkkmdpYmdb4Bwm" +
            "vZWdQ/Q2h95TDWRtWkY2fVv9gURTKYEua56b1ZKKq1EV+5RD7kBH2n1CqvW5vaFk" +
            "YKztbwDD6Eh+jc7TLFWvJheOE0KA+3WVYx50aJowU0Mw8+M57W4Kn81Pu0/IqCT+" +
            "qV34WARUt8NTQnhWhiksSAun6dYkjDvmbf1orXdQ8K47f5YupdmbYs8xPjAXBgkq" +
            "hkiG9w0BCRQxCh4IAGYAYQBrAGUwIwYJKoZIhvcNAQkVMRYEFDBsY6j5GG3IPQQY" +
            "rktCJpUcawSDMEEwMTANBglghkgBZQMEAgEFAAQgTAYZWpjS28ua1HARnZUjGx+o" +
            "4ML+i5+MZjgx/pDuMToECKCh6FJAlCgwAgIIAA=="
    }
}
