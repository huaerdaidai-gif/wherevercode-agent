// WhereverCode Agent — Android tests
//
// 网关一包模块 B 规则引擎单测：规则集开关、自定义规则
// 匹配/优先级、Clash/sing-box 粘贴导入逐条报错、豆包字节系
// 直连补全 + 负例防误伤、fail-closed final NODE、诊断命中。
// 纯逻辑，不连真实节点；真机/出口 NOT_RUN。

package wherevercode.agent.core.gateway

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GatewayRulesTest {

    private fun act(host: String, s: GatewayRuleSettings = GatewayRuleSettings()) =
        GatewayRules.decide(host, s).action

    @Test
    fun byteDanceDirectAndNegatives() {
        for (h in listOf(
            "www.doubao.com", "doubao.cn", "p1.byteimg.com",
            "api.zijieapi.com", "www.bytedance.com", "x.bytecdn.cn",
            "sf1.pstatp.com", "api.snssdk.com",
            "ark.cn-beijing.volces.com", "www.volcengine.com",
        )) {
            assertEquals(h, GatewayRuleAction.DIRECT, act(h))
            assertEquals(
                h, GatewayRoute.DOUBAO_DIRECT,
                GatewayB2RoutePolicy.decide(h),
            )
        }
        // 负例：仿冒后缀/前缀不直连，走节点 fail-closed。
        for (h in listOf(
            "doubao.com.evil.example", "notdoubao.com",
            "fakebyteimg.com", "byteimg.com.evil.example",
            "evilzijieapi.com", "bytedance.com.attacker.example",
        )) {
            assertEquals(h, GatewayRuleAction.NODE, act(h))
            assertEquals(h, GatewayRoute.NODE, GatewayB2RoutePolicy.decide(h))
        }
    }

    @Test
    fun ruleSetSwitches() {
        // 国内直连开/关。
        assertEquals(GatewayRuleAction.DIRECT, act("www.baidu.com"))
        assertEquals(GatewayRuleAction.DIRECT, act("example.com.cn"))
        assertEquals(
            GatewayRuleAction.NODE,
            act("www.baidu.com", GatewayRuleSettings(cnDirect = false)),
        )
        // 仿冒国内后缀不直连。
        assertEquals(GatewayRuleAction.NODE, act("baidu.com.evil.example"))
        assertEquals(GatewayRuleAction.NODE, act("notbaidu.com"))
        // 国外节点开/关（关=已知国外直连，未知仍 NODE）。
        assertEquals(GatewayRuleAction.NODE, act("gemini.google.com"))
        assertEquals(
            GatewayRuleAction.DIRECT,
            act("gemini.google.com", GatewayRuleSettings(foreignNode = false)),
        )
        assertEquals(
            GatewayRuleAction.NODE,
            act("unknown.example", GatewayRuleSettings(foreignNode = false)),
        )
        // 广告拦截默认关、开后 REJECT。
        assertEquals(GatewayRuleAction.NODE, act("pagead2.googlesyndication.com"))
        assertEquals(
            GatewayRuleAction.REJECT,
            act("pagead2.googlesyndication.com", GatewayRuleSettings(adBlock = true)),
        )
        // 未知域名 final NODE，不直连兜底。
        val hit = GatewayRules.decide("whatever.example.org", GatewayRuleSettings())
        assertEquals(GatewayRuleAction.NODE, hit.action)
        assertEquals("final:NODE", hit.rule)
    }

    @Test
    fun customRulesHighestPriorityAndOrder() {
        val s = GatewayRuleSettings(
            adBlock = true,
            customRules = listOf(
                GatewayCustomRule(
                    GatewayRuleType.DOMAIN_SUFFIX, "doubao.com",
                    GatewayRuleAction.NODE,
                ),
                GatewayCustomRule(
                    GatewayRuleType.DOMAIN_SUFFIX, "googlesyndication.com",
                    GatewayRuleAction.DIRECT,
                ),
                GatewayCustomRule(
                    GatewayRuleType.DOMAIN, "www.baidu.com",
                    GatewayRuleAction.REJECT,
                ),
            ),
        )
        // 自定义压过字节系直连/广告拦截/国内直连。
        assertEquals(GatewayRuleAction.NODE, act("www.doubao.com", s))
        assertEquals(
            GatewayRuleAction.DIRECT, act("pagead2.googlesyndication.com", s),
        )
        assertEquals(GatewayRuleAction.REJECT, act("www.baidu.com", s))
        // DOMAIN 精确：子域不命中，落回国内直连。
        assertEquals(GatewayRuleAction.DIRECT, act("api.baidu.com", s))
        // 列表顺序首命中。
        val ordered = GatewayRuleSettings(
            customRules = listOf(
                GatewayCustomRule(
                    GatewayRuleType.DOMAIN_KEYWORD, "example",
                    GatewayRuleAction.REJECT,
                ),
                GatewayCustomRule(
                    GatewayRuleType.DOMAIN_SUFFIX, "example.com",
                    GatewayRuleAction.DIRECT,
                ),
            ),
        )
        assertEquals(GatewayRuleAction.REJECT, act("www.example.com", ordered))
        // 诊断命中规则文本。
        val hit = GatewayRules.decide("www.doubao.com", s)
        assertEquals("custom:DOMAIN-SUFFIX,doubao.com,NODE", hit.rule)
    }

    @Test
    fun customKeywordAndIpCidr() {
        val s = GatewayRuleSettings(
            customRules = listOf(
                GatewayCustomRule(
                    GatewayRuleType.DOMAIN_KEYWORD, "tracker",
                    GatewayRuleAction.REJECT,
                ),
                GatewayCustomRule(
                    GatewayRuleType.IP_CIDR, "203.0.113.0/24",
                    GatewayRuleAction.DIRECT,
                ),
                GatewayCustomRule(
                    GatewayRuleType.IP_CIDR, "198.51.100.7/32",
                    GatewayRuleAction.REJECT,
                ),
            ),
        )
        assertEquals(GatewayRuleAction.REJECT, act("ads.tracker.example", s))
        assertEquals(GatewayRuleAction.DIRECT, act("203.0.113.9", s))
        assertEquals(GatewayRuleAction.NODE, act("203.0.114.9", s))
        assertEquals(GatewayRuleAction.REJECT, act("198.51.100.7", s))
        assertEquals(GatewayRuleAction.NODE, act("198.51.100.8", s))
        // 路由层：公网 IP 自定义直连走 DIRECT，私网仍 BYPASS 不被劫持。
        assertEquals(GatewayRoute.DIRECT, GatewayB2RoutePolicy.decide("203.0.113.9", s))
        assertEquals(GatewayRoute.BYPASS, GatewayB2RoutePolicy.decide("192.168.1.1", s))
        assertEquals(GatewayRoute.BYPASS, GatewayB2RoutePolicy.decide("localhost", s))
    }

    @Test
    fun importClashLinesWithPerLineErrors() {
        val r = GatewayRules.parseImport(
            """
            # comment
            DOMAIN,exact.example.com,DIRECT
            - DOMAIN-SUFFIX,example.org,PROXY
            DOMAIN-KEYWORD,ads,REJECT
            IP-CIDR,203.0.113.5/24,DIRECT,no-resolve
            DOMAIN-SUFFIX,bad_domain!,DIRECT
            GEOIP,CN,DIRECT
            DOMAIN-SUFFIX,example.net,策略组A
            MATCH,PROXY
            example.com
            DOMAIN-SUFFIX,only-two
            IP-CIDR,999.0.0.0/24,DIRECT
            IP-CIDR,203.0.113.0/33,DIRECT
            """.trimIndent(),
        )
        assertEquals(4, r.rules.size)
        assertEquals(GatewayRuleAction.NODE, r.rules[1].action) // PROXY 别名
        assertEquals("203.0.113.0/24", r.rules[3].value) // 主机位清零
        // 逐条报错带行号，不静默吞。
        assertEquals(8, r.errors.size)
        assertTrue(r.errors[0].startsWith("第6行"))
        assertTrue(r.errors.any { it.contains("GEOIP") || it.contains("不支持") })
        assertTrue(r.errors.any { it.contains("策略组") })
    }

    @Test
    fun importSingBoxLines() {
        val r = GatewayRules.parseImport(
            """
            {"domain_suffix":["example.com","example.org"],"outbound":"direct"}
            {"domain":["exact.example.net"],"outbound":"block"}
            {"ip_cidr":"203.0.113.0/24","outbound":"proxy"}
            {"domain_keyword":["tracker"],"outbound":"unknown-out"}
            {"outbound":"direct"}
            {"domain_suffix":["bad_domain!"],"outbound":"direct"}
            """.trimIndent(),
        )
        assertEquals(4, r.rules.size)
        assertEquals(GatewayRuleAction.DIRECT, r.rules[0].action)
        assertEquals(GatewayRuleAction.REJECT, r.rules[2].action)
        assertEquals(GatewayRuleAction.NODE, r.rules[3].action)
        assertEquals(3, r.errors.size)
    }

    @Test
    fun settingsEncodeDecodeRoundTrip() {
        val s = GatewayRuleSettings(
            cnDirect = false, foreignNode = true, adBlock = true,
            customRules = listOf(
                GatewayCustomRule(
                    GatewayRuleType.DOMAIN_SUFFIX, "example.com",
                    GatewayRuleAction.DIRECT,
                ),
                GatewayCustomRule(
                    GatewayRuleType.IP_CIDR, "203.0.113.0/24",
                    GatewayRuleAction.REJECT,
                ),
            ),
        )
        assertEquals(s, GatewayRuleSettings.decode(s.encode()))
        assertEquals(GatewayRuleSettings(), GatewayRuleSettings.decode(null))
        assertEquals(GatewayRuleSettings(), GatewayRuleSettings.decode(""))
        // 损坏行跳过不崩。
        val broken = GatewayRuleSettings.decode(
            "cnDirect=0 foreignNode=1 adBlock=1\nGARBAGE\n" +
                "DOMAIN-SUFFIX,example.com,DIRECT",
        )
        assertFalse(broken.cnDirect)
        assertTrue(broken.adBlock)
        assertEquals(1, broken.customRules.size)
    }

    @Test
    fun diagnosticsShowsHitRule() {
        val (route, rule) = GatewayB2RoutePolicy.decideWithHit(
            "p1.byteimg.com", GatewayRuleSettings(),
        )
        assertEquals(GatewayRoute.DOUBAO_DIRECT, route)
        assertEquals("builtin:bytedance-direct:byteimg.com", rule)
        val diag = GatewayB2Diagnostics(
            lastHost = "p1.byteimg.com", lastRoute = route, lastRule = rule,
            ruleSummary = GatewayRuleSettings().summary(),
        )
        assertTrue(diag.lines().any { it.contains("命中规则") && it.contains(rule) })
        assertTrue(diag.lines().any { it.contains("规则集") })
    }
}
