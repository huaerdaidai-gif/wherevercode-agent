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
    fun importSingBoxStrictUnknownAndAndKeys() {
        // 未知字段 process_name 不静默忽略：整行不导入 + 逐条报错。
        val unknown = GatewayRules.parseImport(
            """{"domain_suffix":["example.com"],"process_name":["curl"],"outbound":"direct"}""",
        )
        assertEquals(0, unknown.rules.size)
        assertEquals(1, unknown.errors.size)
        assertTrue(unknown.errors[0].contains("process_name"))
        // 多匹配字段是 AND，拆 OR 会扩大命中：整行拒绝。
        val andKeys = GatewayRules.parseImport(
            """{"domain_suffix":["example.com"],"domain_keyword":["ads"],"outbound":"block"}""",
        )
        assertEquals(0, andKeys.rules.size)
        assertEquals(1, andKeys.errors.size)
        assertTrue(andKeys.errors[0].contains("AND"))
        // 值字符串里的冒号不误判顶层键，单匹配键照常导入。
        val ok = GatewayRules.parseImport(
            """{"domain_keyword":["a:b"],"outbound":"direct"}""",
        )
        assertEquals(1, ok.rules.size)
        assertEquals(0, ok.errors.size)
    }

    @Test
    fun importSingBoxStrictJsonSyntax() {
        // 严格 JSON：尾随垃圾/第二个对象、重复键、缺逗号、畸形
        // JSON、错误类型一律整行不导入 + 逐行报错，不部分接受。
        val badLines = listOf(
            // 尾随垃圾与第二个根对象
            """{"domain_suffix":["example.com"],"outbound":"direct"} garbage""",
            """{"domain_suffix":["example.com"],"outbound":"direct"}{"domain_suffix":["example.org"],"outbound":"direct"}""",
            // 重复匹配键 / 重复 outbound（parser putOnce 拒绝）
            """{"domain_suffix":["example.com"],"domain_suffix":["example.org"],"outbound":"direct"}""",
            """{"domain_suffix":["example.com"],"outbound":"direct","outbound":"block"}""",
            // 缺逗号 / 缺冒号 / 未闭合
            """{"domain_suffix":["example.com"] "outbound":"direct"}""",
            """{"domain_suffix" ["example.com"],"outbound":"direct"}""",
            """{"domain_suffix":["example.com"],"outbound":"direct"""",
            """{"domain_suffix":["example.com",],"outbound":"direct"}""",
            // 错误类型：outbound 数字、匹配值数字、数组含数字/混合
            """{"domain_suffix":["example.com"],"outbound":123}""",
            """{"domain_suffix":123,"outbound":"direct"}""",
            """{"domain_suffix":[123],"outbound":"direct"}""",
            """{"domain_suffix":["example.com",123],"outbound":"direct"}""",
            """{"domain_suffix":[],"outbound":"direct"}""",
            // 非标准 JSON 写法：单引号、未加引号、尾随逗号
            """{'domain_suffix':['example.com'],'outbound':'direct'}""",
            """{"domain_suffix":["example.com"],"outbound":direct}""",
            """{"domain_suffix":["example.com"],"outbound":"direct",}""",
            // 数组内一值无效整行原子拒绝，不部分导入
            """{"domain_suffix":["example.com","bad_domain!"],"outbound":"direct"}""",
        )
        for (line in badLines) {
            val r = GatewayRules.parseImport(line)
            assertEquals("应整行拒绝: $line", 0, r.rules.size)
            assertEquals("应逐行报错: $line", 1, r.errors.size)
        }
        // 合法严格 JSON（含转义冒号值）照常导入。
        val ok = GatewayRules.parseImport(
            """{"domain_keyword":["a:b"],"outbound":"direct"}""",
        )
        assertEquals(1, ok.rules.size)
        assertEquals(0, ok.errors.size)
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

    @Test
    fun adBlockDefaultsOffAndExplicitSettingKept() {
        // 豆包打回项1：广告拦截默认关（显式断言，不只靠行为推断）。
        assertFalse(GatewayRuleSettings().adBlock)
        assertFalse(GatewayRuleSettings.decode(null).adBlock)
        assertFalse(GatewayRuleSettings.decode("").adBlock)
        // 存量无 adBlock 键 / 显式 0 均关；用户显式开（=1）不被覆盖。
        assertFalse(
            GatewayRuleSettings.decode("cnDirect=1 foreignNode=1").adBlock,
        )
        assertFalse(
            GatewayRuleSettings.decode(
                "cnDirect=1 foreignNode=1 adBlock=0",
            ).adBlock,
        )
        assertTrue(
            GatewayRuleSettings.decode(
                "cnDirect=1 foreignNode=1 adBlock=1",
            ).adBlock,
        )
        assertTrue(
            GatewayRuleSettings.decode(
                GatewayRuleSettings(adBlock = true).encode(),
            ).adBlock,
        )
    }

    @Test
    fun domainSuffixWildcardNormalizedNotDeadRule() {
        // 豆包打回项2口径：*.example.com 规范化为 example.com，
        // 导入无错且真命中；*example.com/空后缀/残留* 逐条报错。
        val r = GatewayRules.parseImport(
            """
            DOMAIN-SUFFIX,*.example.com,DIRECT
            DOMAIN-SUFFIX,.example.org,DIRECT
            DOMAIN-SUFFIX,*example.net,DIRECT
            DOMAIN-SUFFIX,*.,DIRECT
            DOMAIN-SUFFIX,*,DIRECT
            DOMAIN-SUFFIX,foo.*.example.com,DIRECT
            DOMAIN,*.exact.example.com,DIRECT
            {"domain_suffix":["*.sing.example.com"],"outbound":"direct"}
            """.trimIndent(),
        )
        assertEquals(3, r.rules.size)
        assertEquals("example.com", r.rules[0].value)
        assertEquals("example.org", r.rules[1].value)
        assertEquals("sing.example.com", r.rules[2].value)
        assertEquals(5, r.errors.size)
        val s = GatewayRuleSettings(customRules = r.rules)
        assertEquals(GatewayRuleAction.DIRECT, act("www.example.com", s))
        assertEquals(GatewayRuleAction.DIRECT, act("example.com", s))
        assertEquals(GatewayRuleAction.NODE, act("badexample.com", s))
        assertEquals(GatewayRuleAction.NODE, act("example.com.evil.example", s))
        // matcher 直构未归一化值同口径；非法值永不命中。
        assertTrue(
            GatewayCustomRule(
                GatewayRuleType.DOMAIN_SUFFIX, "*.example.com",
                GatewayRuleAction.DIRECT,
            ).matches("www.example.com"),
        )
        assertFalse(
            GatewayCustomRule(
                GatewayRuleType.DOMAIN_SUFFIX, "*example.com",
                GatewayRuleAction.DIRECT,
            ).matches("www.example.com"),
        )
    }

    @Test
    fun keywordAndIpCidrParserMatcherSameCalibre() {
        // 豆包打回项3：纯数字 KEYWORD 不误伤 IP 字面量，只匹配域名。
        val kw = GatewayRules.parseImport("DOMAIN-KEYWORD,113,REJECT")
        assertEquals(1, kw.rules.size)
        assertEquals(0, kw.errors.size)
        val s = GatewayRuleSettings(customRules = kw.rules)
        assertEquals(GatewayRuleAction.NODE, act("203.0.113.9", s))
        assertEquals(GatewayRuleAction.REJECT, act("host113.example.com", s))
        assertEquals(GatewayRuleAction.REJECT, act("113.example.com", s))
        assertFalse(
            GatewayCustomRule(
                GatewayRuleType.DOMAIN_KEYWORD, "113",
                GatewayRuleAction.REJECT,
            ).matches("203.0.113.9"),
        )
        // IP-CIDR 尾点等非法值：导入逐条报错 + 直构 matcher 不命中。
        val bad = GatewayRules.parseImport(
            """
            IP-CIDR,203.0.113.0/24.,DIRECT
            IP-CIDR,203.0.113.0./24,DIRECT
            IP-CIDR,203.0.113.0/+24,DIRECT
            IP-CIDR,+203.0.113.0/24,DIRECT
            DOMAIN-KEYWORD,*,REJECT
            """.trimIndent(),
        )
        assertEquals(0, bad.rules.size)
        assertEquals(5, bad.errors.size)
        for (v in listOf(
            "203.0.113.0/24.", "203.0.113.0./24", "203.0.113.0/+24",
        )) {
            assertFalse(
                v,
                GatewayCustomRule(
                    GatewayRuleType.IP_CIDR, v, GatewayRuleAction.DIRECT,
                ).matches("203.0.113.9"),
            )
            assertTrue(GatewayRules.normalizeCidr(v) == null)
        }
        // 合法 CIDR 仍命中；host 带根尾点归一化后命中（同口径）。
        val ok = GatewayRules.parseImport(
            "IP-CIDR,203.0.113.0/24,DIRECT\n" +
                "{\"ip_cidr\":[\"198.51.100.0/24.\"],\"outbound\":\"direct\"}",
        )
        assertEquals(1, ok.rules.size)
        assertEquals(1, ok.errors.size)
        val okSettings = GatewayRuleSettings(customRules = ok.rules)
        assertEquals(GatewayRuleAction.DIRECT, act("203.0.113.9", okSettings))
        assertEquals(GatewayRuleAction.DIRECT, act("203.0.113.9.", okSettings))
        assertEquals(GatewayRuleAction.NODE, act("198.51.100.9", okSettings))
    }

    @Test
    fun ipv6PrivateLoopbackBypassNotHijackedByCustom() {
        // 审查打回项2：IPv6 回环/ULA/link-local bypass 先行，
        // 自定义规则（哪怕 DOMAIN-KEYWORD/后缀全劫持写法）
        // 不能把本机/私网 IPv6 目的地改走节点或直连。
        val hijack = GatewayRuleSettings(
            customRules = GatewayRules.parseImport(
                "DOMAIN-KEYWORD,fe80,NODE\n" +
                    "DOMAIN-KEYWORD,fc,NODE\n" +
                    "IP-CIDR,0.0.0.0/0,NODE",
            ).rules,
        )
        for (h in listOf(
            "::1", "[::1]", "::", "fc00::1", "fd12:3456::1",
            "fe80::1", "fe80::1%wlan0", "febf::ffff",
            "0:0:0:0:0:0:0:1", "::ffff:127.0.0.1",
            "::ffff:192.168.1.1", "::ffff:10.0.0.5",
        )) {
            assertTrue(h, GatewayRules.isPrivateOrLoopbackIpv6(h))
            assertEquals(h, GatewayRoute.BYPASS, GatewayB2RoutePolicy.decide(h))
            assertEquals(
                h, GatewayRoute.BYPASS,
                GatewayB2RoutePolicy.decide(h, hijack),
            )
        }
        // 公网 IPv6 不 bypass、不跑域名规则，final NODE；
        // 非法冒号字面同样 NODE fail-closed，不直连。
        for (h in listOf(
            "2606:4700:4700::1111", "2001:4860:4860::8888",
            "::ffff:8.8.8.8", "fe70::1", "fec0::1", "1::2::3",
            "gggg::1", "12345::",
        )) {
            assertFalse(h, GatewayRules.isPrivateOrLoopbackIpv6(h))
            assertEquals(h, GatewayRoute.NODE, GatewayB2RoutePolicy.decide(h))
            assertEquals(
                h, GatewayRoute.NODE,
                GatewayB2RoutePolicy.decide(h, hijack),
            )
        }
        // 解析器口径：压缩/全写/内嵌 v4 等价，非法返回 null。
        assertEquals(
            GatewayRules.parseIpv6("fe80::1")?.toList(),
            GatewayRules.parseIpv6("fe80:0:0:0:0:0:0:1")?.toList(),
        )
        assertTrue(GatewayRules.parseIpv6("example.com") == null)
        assertTrue(GatewayRules.parseIpv6("1:2:3") == null)
    }

    @Test
    fun offlineDatasetManifestAndAdBlockSubset() {
        // 审查打回项1：离线开源数据集清单字段齐全（来源/
        // 版本/许可/抽取/体积），内嵌条目下限钉住防误删，
        // 且子集条目在 adBlock 开时真命中、关时不拦截。
        assertEquals("v2fly/domain-list-community", GatewayRuleData.SOURCE)
        assertEquals("MIT", GatewayRuleData.LICENSE)
        assertEquals(
            "2bf8665122405d576138a21d3c7d98858850b3ef",
            GatewayRuleData.UPSTREAM_COMMIT,
        )
        assertTrue(GatewayRuleData.embeddedEntryCount >= 100)
        assertTrue(GatewayRuleData.embeddedBytes > 1000)
        assertTrue(
            GatewayRuleData.manifestSummary().contains("MIT"),
        )
        assertTrue(
            GatewayRules.adBlockSuffixes.containsAll(
                GatewayRuleData.adBlockSuffixes,
            ),
        )
        assertEquals(
            GatewayRules.adBlockSuffixes.size,
            GatewayRules.adBlockSuffixes.distinct().size,
        )
        // 上游 category-ads 直接条目抽样（后缀命中）。
        for (h in listOf(
            "applovin.com", "x.applvn.com", "decide.mixpanel.com",
            "static.hotjar.com", "ad.12306.cn", "pub.network",
        )) {
            assertEquals(
                h, GatewayRuleAction.REJECT,
                act(h, GatewayRuleSettings(adBlock = true)),
            )
        }
        assertEquals(
            GatewayRuleAction.NODE,
            act("applovin.com", GatewayRuleSettings(adBlock = false)),
        )
        // full: 精确条目未按后缀内嵌，不误杀其子域/父域外。
        assertFalse(
            GatewayRuleData.adBlockSuffixes.contains("logs.ads.vungle.com"),
        )
    }

    @Test
    fun ipCidrLiteralOnlySemanticsExplicit() {
        // 语义边界：IP-CIDR 仅 IPv4 字面命中，域名不解析后
        // 匹配；IP-CIDR6 导入逐条报错不静默降级。
        val s = GatewayRuleSettings(
            customRules = GatewayRules.parseImport(
                "IP-CIDR,203.0.113.0/24,DIRECT,no-resolve",
            ).rules,
        )
        assertEquals(GatewayRuleAction.DIRECT, act("203.0.113.9", s))
        assertEquals(GatewayRuleAction.NODE, act("host203.example", s))
        val v6 = GatewayRules.parseImport("IP-CIDR6,fd00::/8,DIRECT")
        assertEquals(0, v6.rules.size)
        assertEquals(1, v6.errors.size)
        assertTrue(v6.errors[0].contains("IP-CIDR6"))
    }
}
