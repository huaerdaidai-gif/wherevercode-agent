package wherevercode.agent.core.gateway

import java.util.Base64
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * GatewaySubscriptionParser / regionOf / GatewaySubscriptionSchedule 的纯逻辑测试。
 * 全部使用假密码、假 uuid、假域名（example.com 等），不含任何真实节点信息。
 */
class GatewaySubscriptionTest {

    private val fakeUuid = "11111111-2222-3333-4444-555555555555"
    private val fakePublicKey = "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA" // 43 字符假 key

    private fun anytlsLink(
        name: String = "日本东京 01",
        server: String = "jp1.example.com",
        port: Int = 443,
        secret: String = "fake-password-1",
        query: String = "sni=jp1.example.com",
    ): String = "anytls://$secret@$server:$port?$query#$name"

    private fun vlessLink(
        name: String = "新加坡 01",
        server: String = "sg1.example.com",
        port: Int = 8443,
        query: String = "security=reality&pbk=$fakePublicKey&sid=abcd1234" +
            "&sni=sg1.example.com&flow=xtls-rprx-vision",
    ): String = "vless://$fakeUuid@$server:$port?$query#$name"

    @Test
    fun base64StandardMixedAnytlsAndVless() {
        val plain = anytlsLink() + "\n" + vlessLink()
        val encoded = Base64.getEncoder().encodeToString(plain.toByteArray(Charsets.UTF_8))

        val result = GatewaySubscriptionParser.parse(encoded)

        assertEquals(emptyList<String>(), result.errors)
        assertEquals(2, result.nodes.size)

        val anytls = result.nodes[0]
        assertEquals("日本东京 01", anytls.name)
        assertEquals(GatewayNodeType.ANYTLS, anytls.config.type)
        assertEquals("jp1.example.com", anytls.config.server)
        assertEquals(443, anytls.config.port)
        assertEquals("fake-password-1", anytls.config.password)
        assertEquals("jp1.example.com", anytls.config.sni)
        assertTrue(anytls.config.tlsVerify)

        val vless = result.nodes[1]
        assertEquals("新加坡 01", vless.name)
        assertEquals(GatewayNodeType.VLESS_REALITY, vless.config.type)
        assertEquals(fakeUuid, vless.config.uuid)
        assertEquals(fakePublicKey, vless.config.realityPublicKey)
        assertEquals("abcd1234", vless.config.shortId)
        assertEquals("xtls-rprx-vision", vless.config.flow)
    }

    @Test
    fun base64UrlSafeWithoutPadding() {
        val plain = anytlsLink() + "\n" + vlessLink()
        val encoded = Base64.getUrlEncoder().withoutPadding()
            .encodeToString(plain.toByteArray(Charsets.UTF_8))

        val result = GatewaySubscriptionParser.parse(encoded)

        assertEquals(emptyList<String>(), result.errors)
        assertEquals(listOf("日本东京 01", "新加坡 01"), result.nodes.map { it.name })
    }

    @Test
    fun plainLinkListWithUrlEncodedNameAndPassword() {
        val link = "anytls://p%40ss%3Aword@hk1.example.com:443" +
            "?sni=hk1.example.com#%E9%A6%99%E6%B8%AF%2001"

        val result = GatewaySubscriptionParser.parse(link)

        assertEquals(emptyList<String>(), result.errors)
        assertEquals(1, result.nodes.size)
        assertEquals("香港 01", result.nodes[0].name)
        assertEquals("p@ss:word", result.nodes[0].config.password)
    }

    @Test
    fun emptyNameFallsBackToServerPortAndSniDefaultsToServer() {
        val result = GatewaySubscriptionParser.parse(
            "anytls://fake-password-1@kr1.example.com:9443",
        )

        assertEquals(emptyList<String>(), result.errors)
        assertEquals("kr1.example.com:9443", result.nodes[0].name)
        assertEquals("kr1.example.com", result.nodes[0].config.sni)
    }

    @Test
    fun insecureVariantsDisableTlsVerify() {
        val text = listOf(
            anytlsLink(name = "A", server = "a.example.com", query = "insecure=1"),
            anytlsLink(name = "B", server = "b.example.com", query = "allowInsecure=true"),
            anytlsLink(name = "C", server = "c.example.com", query = "skip-cert-verify=1"),
            anytlsLink(name = "D", server = "d.example.com", query = "insecure=0"),
            anytlsLink(name = "E", server = "e.example.com", query = "sni=e.example.com"),
        ).joinToString("\n")

        val result = GatewaySubscriptionParser.parse(text)

        assertEquals(emptyList<String>(), result.errors)
        assertEquals(
            listOf(false, false, false, true, true),
            result.nodes.map { it.config.tlsVerify },
        )
    }

    @Test
    fun nonRealityVlessRejectedPerLine() {
        val text = listOf(
            vlessLink(name = "tls 节点", server = "tls.example.com",
                query = "security=tls&sni=tls.example.com"),
            vlessLink(name = "无 security", server = "none.example.com",
                query = "sni=none.example.com"),
            anytlsLink(),
        ).joinToString("\n")

        val result = GatewaySubscriptionParser.parse(text)

        assertEquals(1, result.nodes.size)
        assertEquals("日本东京 01", result.nodes[0].name)
        assertEquals(2, result.errors.size)
        assertTrue(result.errors.all { it.contains("非 reality") })
    }

    @Test
    fun badLinesReportedPerLineWithoutDroppingGoodNodesOrLeakingSecret() {
        val text = listOf(
            anytlsLink(),
            "ss://Zm9vOmJhcg@ss.example.com:8388#旧协议节点",
            "这不是一行链接",
            "anytls://fake-secret-xyz@bad.example.com:notaport#坏端口",
            vlessLink(),
        ).joinToString("\n")

        val result = GatewaySubscriptionParser.parse(text)

        assertEquals(listOf("日本东京 01", "新加坡 01"), result.nodes.map { it.name })
        assertEquals(3, result.errors.size)
        assertTrue(result.errors.none { it.contains("fake-secret-xyz") })
        assertTrue(result.errors.none { it.contains("fake-password-1") })
    }

    @Test
    fun clashYamlAnytlsAndVlessReality() {
        val yaml = """
            mixed-port: 7890
            proxies:
              - name: "日本东京 Clash"
                type: anytls
                server: jp2.example.com
                port: 443
                password: "fake-clash-password"
                sni: jp2.example.com
                skip-cert-verify: true
                udp: true
              - name: 德国法兰克福 Clash
                type: vless
                server: de1.example.com
                port: 8443
                uuid: $fakeUuid
                flow: xtls-rprx-vision
                servername: de1.example.com
                reality-opts:
                  public-key: $fakePublicKey
                  short-id: abcd1234
            proxy-groups:
              - name: 自动选择
                type: url-test
                proxies:
                  - 日本东京 Clash
            """.trimIndent()

        val result = GatewaySubscriptionParser.parse(yaml)

        assertEquals(emptyList<String>(), result.errors)
        assertEquals(2, result.nodes.size)

        val anytls = result.nodes[0]
        assertEquals("日本东京 Clash", anytls.name)
        assertEquals(GatewayNodeType.ANYTLS, anytls.config.type)
        assertEquals("fake-clash-password", anytls.config.password)
        assertFalse(anytls.config.tlsVerify)

        val vless = result.nodes[1]
        assertEquals(GatewayNodeType.VLESS_REALITY, vless.config.type)
        assertEquals(fakeUuid, vless.config.uuid)
        assertEquals(fakePublicKey, vless.config.realityPublicKey)
        assertEquals("abcd1234", vless.config.shortId)
        assertEquals("de1.example.com", vless.config.sni)
        assertEquals("xtls-rprx-vision", vless.config.flow)
    }

    @Test
    fun clashYamlFlowStyleAndUnsupportedType() {
        val yaml = """
            proxies:
              - {name: 英国伦敦 Flow, type: anytls, server: uk1.example.com, port: 443, password: fake-flow-password, sni: uk1.example.com}
              - name: 旧协议节点
                type: trojan
                server: tj.example.com
                port: 443
                password: fake-trojan-password
              - name: 无 reality 的 vless
                type: vless
                server: plain.example.com
                port: 443
                uuid: $fakeUuid
            """.trimIndent()

        val result = GatewaySubscriptionParser.parse(yaml)

        assertEquals(1, result.nodes.size)
        assertEquals("英国伦敦 Flow", result.nodes[0].name)
        assertEquals(2, result.errors.size)
        assertTrue(result.errors.any { it.contains("trojan") })
        assertTrue(result.errors.any { it.contains("非 reality") })
        assertTrue(result.errors.none { it.contains("fake-trojan-password") })
    }

    @Test
    fun deduplicatesByNameAndByEndpointKeepingFirst() {
        val text = listOf(
            anytlsLink(name = "同名节点", server = "one.example.com"),
            anytlsLink(name = "同名节点", server = "two.example.com"),
            anytlsLink(name = "另一个名字", server = "one.example.com"),
            // 同 server:port 但类型不同，不算重复
            vlessLink(name = "同端点 vless", server = "one.example.com", port = 443),
        ).joinToString("\n")

        val result = GatewaySubscriptionParser.parse(text)

        assertEquals(emptyList<String>(), result.errors)
        assertEquals(listOf("同名节点", "同端点 vless"), result.nodes.map { it.name })
        assertEquals("one.example.com", result.nodes[0].config.server)
    }

    @Test
    fun emptyInputReportsError() {
        val result = GatewaySubscriptionParser.parse("  \n  ")

        assertTrue(result.nodes.isEmpty())
        assertEquals(1, result.errors.size)
    }

    @Test
    fun regionOfRecognizesCommonRegions() {
        assertEquals("日本", regionOf("日本东京 01"))
        assertEquals("日本", regionOf("JP-Tokyo 02"))
        assertEquals("香港", regionOf("🇭🇰 香港 01"))
        assertEquals("香港", regionOf("HK-01"))
        assertEquals("新加坡", regionOf("Singapore SG 01"))
        assertEquals("新加坡", regionOf("sg-01"))
        assertEquals("美国", regionOf("美国洛杉矶 01"))
        assertEquals("美国", regionOf("US-01"))
        assertEquals("韩国", regionOf("韩国首尔"))
        assertEquals("台湾", regionOf("TW 台北"))
        assertEquals("德国", regionOf("Frankfurt DE"))
        assertEquals("英国", regionOf("英国伦敦"))
        assertEquals("法国", regionOf("FR Paris"))
        assertEquals("荷兰", regionOf("荷兰阿姆斯特丹"))
        assertEquals("加拿大", regionOf("CA Toronto"))
        assertEquals("澳大利亚", regionOf("澳大利亚悉尼"))
        assertEquals("其他", regionOf("火星节点 01"))
        assertEquals("其他", regionOf("BUSINESS 专线"))
        assertEquals("其他", regionOf(""))
        // 对象上的入口与顶层函数一致
        assertEquals("日本", GatewaySubscriptionParser.regionOf("东京 03"))
    }

    @Test
    fun scheduleIsDue() {
        val hourMs = 60L * 60L * 1000L
        val last = 1_700_000_000_000L

        // interval <= 0：不自动更新
        assertFalse(GatewaySubscriptionSchedule.isDue(last, 0, last + 1000 * hourMs))
        assertFalse(GatewaySubscriptionSchedule.isDue(last, -6, last + 1000 * hourMs))
        assertFalse(GatewaySubscriptionSchedule.isDue(0L, 0, last))

        // 从未更新过：到期
        assertTrue(GatewaySubscriptionSchedule.isDue(0L, 12, last))

        // 未到期 / 恰好到期 / 已过期
        assertFalse(GatewaySubscriptionSchedule.isDue(last, 12, last + 11 * hourMs))
        assertTrue(GatewaySubscriptionSchedule.isDue(last, 12, last + 12 * hourMs))
        assertTrue(GatewaySubscriptionSchedule.isDue(last, 12, last + 13 * hourMs))

        // 时钟回拨：未到期
        assertFalse(GatewaySubscriptionSchedule.isDue(last, 12, last - hourMs))
    }
}
