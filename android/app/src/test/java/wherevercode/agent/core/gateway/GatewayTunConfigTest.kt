package wherevercode.agent.core.gateway

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [GatewayTunConfig.renderTunConfig] 纯逻辑测试：只断言渲染文本的
 * 结构与顺序，不跑内核、不碰网络。节点/域名均为假值或公开服务名。
 * 内核是否接受该配置须另以钉版二进制 `check` + 真机验证，
 * 本测试通过不等于 TUN 已通。
 */
class GatewayTunConfigTest {

    private val anyTlsNode = GatewayNodeConfig(
        server = "node.example.com",
        port = 443,
        sni = "www.example.com",
        type = GatewayNodeType.ANYTLS,
        password = "fake-password",
        tlsVerify = true,
    )

    private val realityNode = GatewayNodeConfig(
        server = "203.0.113.10",
        port = 8443,
        uuid = "11111111-2222-3333-4444-555555555555",
        realityPublicKey = "fake-public-key",
        shortId = "0123abcd",
        sni = "www.example.com",
        type = GatewayNodeType.VLESS_REALITY,
    )

    private fun render(
        node: GatewayNodeConfig = anyTlsNode,
        deviceFd: Int = 42,
        userRules: List<GatewayCustomRule> = emptyList(),
        adBlock: Boolean = true,
    ): String = GatewayTunConfig.renderTunConfig(node, deviceFd, userRules, adBlock)

    @Test
    fun tunInboundCarriesDeviceFdAndSniff() {
        val yaml = render(deviceFd = 42)
        assertTrue(yaml.contains("- device_fd: 42"))
        assertTrue(yaml.contains("mtu: 1500"))
        assertTrue(yaml.contains("tcp_enabled: true"))
        assertTrue(yaml.contains("udp_enabled: true"))
        assertTrue(yaml.contains("dns_hijack: true"))
        // 域名规则在 TUN 下靠 SNI/Host 嗅探，缺了豆包直连全失效。
        assertTrue(yaml.contains("sniff: true"))
        assertTrue(yaml.contains("packet_information: false"))
    }

    @Test
    fun doubaoAndChinaDirectBeforeNodeCatchAll() {
        val yaml = render()
        val catchAll = yaml.indexOf("any_destination: true")
        assertTrue(catchAll > 0)
        // 豆包/字节系与国内直连域名都在兜底节点规则之前。
        for (domain in listOf(
            "doubao.com", "byteimg.com", "zijieapi.com", "bytedance.com",
            "qq.com", "taobao.com", "\"cn\"",
        )) {
            val at = yaml.indexOf(domain)
            assertTrue("$domain 应出现在配置中", at >= 0)
            assertTrue("$domain 应在 any_destination 之前", at < catchAll)
        }
        // 直连链存在（私网/豆包/国内），且在兜底之前。
        assertTrue(yaml.indexOf("type: direct") in 0 until catchAll)
    }

    @Test
    fun privateCidrsDirect() {
        val yaml = render()
        for (cidr in listOf(
            "127.0.0.0/8", "10.0.0.0/8", "172.16.0.0/12",
            "192.168.0.0/16", "100.64.0.0/10",
        )) {
            assertTrue("$cidr 应直连", yaml.contains(cidr))
        }
    }

    @Test
    fun adBlockRejectsWhenEnabledAndAbsentWhenDisabled() {
        val on = render(adBlock = true)
        assertTrue(on.contains("doubleclick.net"))
        assertTrue(on.contains("action: block"))
        // 广告 REJECT 在豆包直连之前（与 GatewayRuleEngine 同序）。
        assertTrue(on.indexOf("doubleclick.net") < on.indexOf("doubao.com"))

        val off = render(adBlock = false)
        assertFalse(off.contains("doubleclick.net"))
        assertFalse(off.contains("action: block"))
    }

    @Test
    fun finalRuleIsNodeChainWithNoDirectFallback() {
        val yaml = render()
        // 恰一条 any_destination，且是最后一条规则。
        assertEquals(1, yaml.split("any_destination: true").size - 1)
        val tail = yaml.substring(yaml.indexOf("any_destination: true"))
        // 兜底走节点链：地址 + AnyTLS 出站齐全。
        assertTrue(tail.contains("client_chain:"))
        assertTrue(tail.contains("\"node.example.com:443\""))
        assertTrue(tail.contains("type: tls"))
        assertTrue(tail.contains("type: anytls"))
        assertTrue(tail.contains("udp_enabled: true"))
        // fail-closed：兜底之后绝无直连链，也无 allow-all-direct。
        assertFalse(tail.contains("type: direct"))
        assertFalse(yaml.contains("allow-all-direct"))
    }

    @Test
    fun realityNodeChainRendered() {
        val yaml = render(node = realityNode)
        val tail = yaml.substring(yaml.indexOf("any_destination: true"))
        assertTrue(tail.contains("\"203.0.113.10:8443\""))
        assertTrue(tail.contains("type: reality"))
        assertTrue(tail.contains("public_key: \"fake-public-key\""))
        assertTrue(tail.contains("short_id: \"0123abcd\""))
        assertTrue(tail.contains("type: vless"))
        assertTrue(tail.contains("user_id: \"11111111-2222-3333-4444-555555555555\""))
        assertFalse(tail.contains("type: direct"))
    }

    @Test
    fun userRulesMapKindsActionsAndComeFirst() {
        val yaml = render(
            userRules = listOf(
                GatewayCustomRule(GatewayRuleType.DOMAIN, "exact.example.org", GatewayRuleAction.NODE),
                GatewayCustomRule(GatewayRuleType.DOMAIN_SUFFIX, "Direct.Example.org.", GatewayRuleAction.DIRECT),
                GatewayCustomRule(GatewayRuleType.DOMAIN_KEYWORD, "tracker", GatewayRuleAction.REJECT),
                GatewayCustomRule(GatewayRuleType.IP_CIDR, "198.51.100.0/24", GatewayRuleAction.DIRECT),
            ),
        )
        assertTrue(yaml.contains("domain: ["))
        assertTrue(yaml.contains("\"exact.example.org\""))
        // 后缀值归一化：小写、去尾点。
        assertTrue(yaml.contains("\"direct.example.org\""))
        assertTrue(yaml.contains("domain_keyword: ["))
        assertTrue(yaml.contains("\"tracker\""))
        assertTrue(yaml.contains("\"198.51.100.0/24\""))
        // 用户规则在内置广告/豆包之前（用户可覆盖内置）。
        assertTrue(yaml.indexOf("exact.example.org") < yaml.indexOf("doubleclick.net"))
        assertTrue(yaml.indexOf("tracker") < yaml.indexOf("doubao.com"))
        // 用户 NODE 规则带节点链（与兜底同链，出现两次节点地址）。
        assertEquals(2, yaml.split("\"node.example.com:443\"").size - 1)
    }

    @Test
    fun invalidInputsThrowInsteadOfRenderingFallback() {
        assertThrows(IllegalArgumentException::class.java) { render(deviceFd = -1) }
        assertThrows(IllegalArgumentException::class.java) {
            render(node = anyTlsNode.copy(password = ""))
        }
        assertThrows(IllegalArgumentException::class.java) {
            render(node = realityNode.copy(uuid = "not-a-uuid"))
        }
        assertThrows(IllegalArgumentException::class.java) {
            render(
                userRules = listOf(
                    GatewayCustomRule(GatewayRuleType.IP_CIDR, "999.0.0.0/24", GatewayRuleAction.DIRECT),
                ),
            )
        }
        assertThrows(IllegalArgumentException::class.java) {
            render(
                userRules = listOf(
                    GatewayCustomRule(GatewayRuleType.DOMAIN_SUFFIX, "bad domain.com", GatewayRuleAction.DIRECT),
                ),
            )
        }
    }

    @Test
    fun secretsAreYamlQuoted() {
        val yaml = render(node = anyTlsNode.copy(password = "a\"b\\c"))
        // 引号与反斜杠被转义，不破坏 YAML 结构。
        assertTrue(yaml.contains("\"a\\\"b\\\\c\""))
    }
}
