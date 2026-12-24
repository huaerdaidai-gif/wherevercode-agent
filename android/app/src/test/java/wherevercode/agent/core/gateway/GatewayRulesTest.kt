package wherevercode.agent.core.gateway

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure-logic tests for [GatewayRuleEngine] and friends. All hosts are fake
 * or well-known public service names used only as matching fixtures; no
 * network, Android runtime or repository code is involved.
 */
class GatewayRulesTest {

    private fun rule(
        kind: GatewayRuleKind,
        value: String,
        action: GatewayRuleAction = GatewayRuleAction.DIRECT,
    ) = GatewayRule(kind = kind, value = value, action = action)

    // ------------------------------------------------------------------
    // matches(): normalisation and per-kind semantics
    // ------------------------------------------------------------------

    @Test
    fun domainMatchesExactlyAndNormalisesCaseAndTrailingDot() {
        val r = rule(GatewayRuleKind.DOMAIN, "www.example.com")
        assertTrue(r.matches("www.example.com"))
        assertTrue(r.matches("WWW.Example.COM."))
        assertTrue(r.matches("  www.example.com  "))
        assertFalse(r.matches("example.com"))
        assertFalse(r.matches("sub.www.example.com"))
        assertFalse(r.matches("www.example.com.evil.com"))
    }

    @Test
    fun suffixMatchesBareDomainAndSubdomainsOnly() {
        val r = rule(GatewayRuleKind.DOMAIN_SUFFIX, "byteimg.com")
        assertTrue(r.matches("byteimg.com"))
        assertTrue(r.matches("p1.byteimg.com"))
        assertTrue(r.matches("a.b.byteimg.com"))
        assertTrue(r.matches("P1.BYTEIMG.COM."))
        // Negative cases: label-boundary anchoring must not over-match.
        assertFalse(r.matches("evilbyteimg.com"))
        assertFalse(r.matches("byteimg.com.evil.com"))
        assertFalse(r.matches("notbyteimg.com"))
        assertFalse(r.matches("byteimg.co"))
    }

    @Test
    fun singleLabelSuffixMatchesWholeTld() {
        val r = rule(GatewayRuleKind.DOMAIN_SUFFIX, "cn")
        assertTrue(r.matches("example.cn"))
        assertTrue(r.matches("www.example.cn"))
        assertTrue(r.matches("cn"))
        assertFalse(r.matches("example.com"))
        assertFalse(r.matches("cn.example.com"))
        assertFalse(r.matches("evilcn.com"))
    }

    @Test
    fun keywordMatchesSubstringCaseInsensitively() {
        val r = rule(GatewayRuleKind.DOMAIN_KEYWORD, "ads", GatewayRuleAction.REJECT)
        assertTrue(r.matches("ads.example.com"))
        assertTrue(r.matches("example-ads.com"))
        assertTrue(r.matches("ADS.example.com"))
        assertFalse(r.matches("example.com"))
    }

    @Test
    fun emptyHostOrValueNeverMatches() {
        assertFalse(rule(GatewayRuleKind.DOMAIN_SUFFIX, "example.com").matches(""))
        assertFalse(rule(GatewayRuleKind.DOMAIN_SUFFIX, "").matches("example.com"))
        assertFalse(rule(GatewayRuleKind.DOMAIN_KEYWORD, "").matches("example.com"))
        assertFalse(rule(GatewayRuleKind.DOMAIN, "example.com").matches("   "))
    }

    // ------------------------------------------------------------------
    // IP-CIDR boundaries
    // ------------------------------------------------------------------

    @Test
    fun ipCidrMatchesInsideNetworkIncludingBoundaries() {
        val r = rule(GatewayRuleKind.IP_CIDR, "203.0.113.0/24")
        assertTrue(r.matches("203.0.113.0"))
        assertTrue(r.matches("203.0.113.1"))
        assertTrue(r.matches("203.0.113.255"))
        assertFalse(r.matches("203.0.114.1"))
        assertFalse(r.matches("203.0.112.255"))
    }

    @Test
    fun ipCidrSlash32IsExactAndSlash0MatchesAnyIpv4() {
        val exact = rule(GatewayRuleKind.IP_CIDR, "192.0.2.7/32")
        assertTrue(exact.matches("192.0.2.7"))
        assertFalse(exact.matches("192.0.2.8"))

        val all = rule(GatewayRuleKind.IP_CIDR, "0.0.0.0/0")
        assertTrue(all.matches("1.2.3.4"))
        assertTrue(all.matches("255.255.255.255"))
        assertFalse(all.matches("example.com"))
    }

    @Test
    fun ipCidrNonByteAlignedPrefix() {
        // /25 splits 198.51.100.0-127 from 198.51.100.128-255.
        val low = rule(GatewayRuleKind.IP_CIDR, "198.51.100.0/25")
        assertTrue(low.matches("198.51.100.127"))
        assertFalse(low.matches("198.51.100.128"))
        val high = rule(GatewayRuleKind.IP_CIDR, "198.51.100.128/25")
        assertTrue(high.matches("198.51.100.128"))
        assertFalse(high.matches("198.51.100.127"))
    }

    @Test
    fun ipCidrRejectsHostnamesIpv6AndMalformedCidr() {
        val r = rule(GatewayRuleKind.IP_CIDR, "203.0.113.0/24")
        assertFalse(r.matches("example.com"))
        assertFalse(r.matches("::1"))
        assertFalse(r.matches("203.0.113.999"))
        assertFalse(r.matches("203.0.113"))
        assertFalse(r.matches("203.0.113.1.5"))

        assertFalse(rule(GatewayRuleKind.IP_CIDR, "203.0.113.0/33").matches("203.0.113.1"))
        assertFalse(rule(GatewayRuleKind.IP_CIDR, "203.0.113.0/-1").matches("203.0.113.1"))
        assertFalse(rule(GatewayRuleKind.IP_CIDR, "203.0.113.0").matches("203.0.113.1"))
        assertFalse(rule(GatewayRuleKind.IP_CIDR, "not-a-cidr").matches("203.0.113.1"))
        assertFalse(rule(GatewayRuleKind.IP_CIDR, "999.0.0.0/8").matches("203.0.113.1"))
        assertFalse(rule(GatewayRuleKind.IP_CIDR, "203.0.113.0/").matches("203.0.113.1"))
    }

    // ------------------------------------------------------------------
    // Engine priority: user > ad > doubao > china > null (default NODE)
    // ------------------------------------------------------------------

    @Test
    fun userRuleBeatsAdBlockAndBuiltinDirect() {
        // User explicitly proxies an ad domain: user wins over ad blocking.
        val user = listOf(
            rule(GatewayRuleKind.DOMAIN_SUFFIX, "doubleclick.net", GatewayRuleAction.NODE),
        )
        val hit = GatewayRuleEngine.decide("ads.doubleclick.net", user, adBlockEnabled = true)
        assertEquals(GatewayRuleAction.NODE, hit?.action)
        assertEquals("user", hit?.rule?.source)

        // User explicitly proxies a builtin-direct domain: user wins.
        val userProxy = listOf(
            rule(GatewayRuleKind.DOMAIN_SUFFIX, "taobao.com", GatewayRuleAction.NODE),
        )
        val hit2 = GatewayRuleEngine.decide("www.taobao.com", userProxy, adBlockEnabled = true)
        assertEquals(GatewayRuleAction.NODE, hit2?.action)
    }

    @Test
    fun userRulesAreFirstMatchInListOrder() {
        val user = listOf(
            rule(GatewayRuleKind.DOMAIN, "www.example.com", GatewayRuleAction.REJECT),
            rule(GatewayRuleKind.DOMAIN_SUFFIX, "example.com", GatewayRuleAction.DIRECT),
        )
        assertEquals(
            GatewayRuleAction.REJECT,
            GatewayRuleEngine.decide("www.example.com", user, adBlockEnabled = false)?.action,
        )
        assertEquals(
            GatewayRuleAction.DIRECT,
            GatewayRuleEngine.decide("other.example.com", user, adBlockEnabled = false)?.action,
        )
    }

    @Test
    fun adBlockBeatsBuiltinDirect() {
        // pos.baidu.com is an ad endpoint under the china-direct baidu.com.
        val hit = GatewayRuleEngine.decide("pos.baidu.com", emptyList(), adBlockEnabled = true)
        assertEquals(GatewayRuleAction.REJECT, hit?.action)
        assertEquals("ad", hit?.rule?.source)
    }

    @Test
    fun adBlockOffDoesNotReject() {
        // With the switch off the ad domain falls through to china-direct.
        val hit = GatewayRuleEngine.decide("pos.baidu.com", emptyList(), adBlockEnabled = false)
        assertEquals(GatewayRuleAction.DIRECT, hit?.action)

        // And a pure ad domain with no direct rule falls through to null.
        assertNull(
            GatewayRuleEngine.decide("ads.doubleclick.net", emptyList(), adBlockEnabled = false),
        )
    }

    @Test
    fun adBlockRejectsWellKnownAdDomainsWhenOn() {
        for (host in listOf(
            "ads.doubleclick.net",
            "pagead2.googlesyndication.com",
            "www.googleadservices.com",
            "aax.amazon-adsystem.com",
            "ads.yahoo.com",
            "adservice.google.com",
        )) {
            val hit = GatewayRuleEngine.decide(host, emptyList(), adBlockEnabled = true)
            assertEquals(host, GatewayRuleAction.REJECT, hit?.action)
        }
    }

    @Test
    fun doubaoBuiltinDirectBeatsChinaDirectAndIsDirect() {
        for (host in listOf(
            "www.doubao.com",
            "api.doubao.cn",
            "p1.byteimg.com",
            "api.zijieapi.com",
            "www.bytedance.com",
        )) {
            val hit = GatewayRuleEngine.decide(host, emptyList(), adBlockEnabled = true)
            assertEquals(host, GatewayRuleAction.DIRECT, hit?.action)
            assertEquals(host, "builtin", hit?.rule?.source)
        }
        // doubao.cn is in the doubao group, not merely the generic .cn rule:
        // the doubao group is consulted before china-direct.
        val hit = GatewayRuleEngine.decide("www.doubao.cn", emptyList(), adBlockEnabled = false)
        assertEquals("doubao.cn", hit?.rule?.value)
    }

    @Test
    fun chinaDirectCoversMainstreamServicesAndDotCn() {
        for (host in listOf(
            "www.qq.com",
            "mp.weixin.qq.com",
            "www.taobao.com",
            "www.tmall.com",
            "www.jd.com",
            "www.bilibili.com",
            "www.zhihu.com",
            "weibo.com",
            "www.baidu.com",
            "mail.163.com",
            "mail.126.com",
            "www.aliyun.com",
            "www.tencent.com",
            "www.douyin.com",
            "www.kuaishou.com",
            "www.xiaohongshu.com",
            "www.meituan.com",
            "www.ele.me",
            "www.didi.com",
            "www.ctrip.com",
            "www.12306.cn",
            "www.gov.cn",
            "www.edu.cn",
            "anything.example.cn",
            "deep.sub.domain.example.cn",
        )) {
            val hit = GatewayRuleEngine.decide(host, emptyList(), adBlockEnabled = true)
            assertEquals(host, GatewayRuleAction.DIRECT, hit?.action)
        }
    }

    @Test
    fun foreignServicesDoNotHitDirect() {
        for (host in listOf(
            "www.google.com",
            "www.youtube.com",
            "chatgpt.com",
            "api.openai.com",
            "www.github.com",
            "en.wikipedia.org",
            "www.netflix.com",
            // Lookalikes must not be swept up by suffix rules either.
            "evilbyteimg.com",
            "byteimg.com.evil.com",
            "nottaobao.com",
            "taobao.com.evil.com",
            "fakecn.com",
        )) {
            assertNull(host, GatewayRuleEngine.decide(host, emptyList(), adBlockEnabled = true))
        }
    }

    @Test
    fun unmatchedHostReturnsNullForCallerDefaultNode() {
        assertNull(GatewayRuleEngine.decide("example.org", emptyList(), adBlockEnabled = true))
        assertNull(GatewayRuleEngine.decide("203.0.113.9", emptyList(), adBlockEnabled = true))
    }

    @Test
    fun builtinSetsHaveNoForeignDirectOrDuplicateEntries() {
        val directSuffixes = GatewayBuiltinRules.chinaDirectSuffixes +
            GatewayBuiltinRules.doubaoDirect.map { it.value }
        for (foreign in listOf("google.com", "youtube.com", "chatgpt.com", "openai.com")) {
            assertFalse(foreign, directSuffixes.contains(foreign))
        }
        assertEquals(
            GatewayBuiltinRules.chinaDirectSuffixes.size,
            GatewayBuiltinRules.chinaDirectSuffixes.toSet().size,
        )
        assertEquals(
            GatewayBuiltinRules.adSuffixes.size,
            GatewayBuiltinRules.adSuffixes.toSet().size,
        )
        assertTrue(GatewayBuiltinRules.chinaDirectRules().all {
            it.action == GatewayRuleAction.DIRECT && it.source == "builtin"
        })
        assertTrue(GatewayBuiltinRules.adRules().all {
            it.action == GatewayRuleAction.REJECT && it.source == "ad"
        })
    }

    // ------------------------------------------------------------------
    // Clash text import
    // ------------------------------------------------------------------

    @Test
    fun parseSupportsAllClashKindsAndActionAliases() {
        val result = GatewayRuleTextParser.parse(
            """
            # a comment

            DOMAIN,example.com,DIRECT
            DOMAIN-SUFFIX,example.org,PROXY
            DOMAIN-KEYWORD,ads,REJECT
            IP-CIDR,203.0.113.0/24,DIRECT
            """.trimIndent(),
        )
        assertTrue(result.errors.toString(), result.errors.isEmpty())
        assertEquals(4, result.rules.size)
        assertEquals(
            GatewayRule(GatewayRuleKind.DOMAIN, "example.com", GatewayRuleAction.DIRECT),
            result.rules[0],
        )
        assertEquals(GatewayRuleAction.NODE, result.rules[1].action)
        assertEquals(GatewayRuleKind.DOMAIN_KEYWORD, result.rules[2].kind)
        assertEquals(GatewayRuleAction.REJECT, result.rules[2].action)
        assertEquals(GatewayRuleKind.IP_CIDR, result.rules[3].kind)
        assertTrue(result.rules.all { it.source == "user" })
    }

    @Test
    fun parseIsCaseInsensitiveAndSkipsCommentsAndBlankLines() {
        val result = GatewayRuleTextParser.parse(
            "\n  # comment with leading spaces\n\ndomain-suffix,Example.COM,proxy\n",
        )
        assertTrue(result.errors.toString(), result.errors.isEmpty())
        assertEquals(1, result.rules.size)
        assertEquals("example.com", result.rules[0].value)
        assertEquals(GatewayRuleAction.NODE, result.rules[0].action)
    }

    @Test
    fun parseReportsEachBadLineWithoutDroppingGoodOnes() {
        val result = GatewayRuleTextParser.parse(
            """
            DOMAIN,good.example.com,DIRECT
            GEOIP,CN,DIRECT
            DOMAIN-SUFFIX,example.com,MAYBE
            IP-CIDR,999.0.0.0/8,DIRECT
            DOMAIN-KEYWORD,,REJECT
            not-a-rule
            DOMAIN-SUFFIX,also-good.example.com,PROXY
            """.trimIndent(),
        )
        assertEquals(2, result.rules.size)
        assertEquals("good.example.com", result.rules[0].value)
        assertEquals("also-good.example.com", result.rules[1].value)
        assertEquals(5, result.errors.size)
        // Errors carry their 1-based line numbers.
        assertTrue(result.errors[0].contains("line 2"))
        assertTrue(result.errors[1].contains("line 3"))
        assertTrue(result.errors[2].contains("line 4"))
        assertTrue(result.errors[3].contains("line 5"))
        assertTrue(result.errors[4].contains("line 6"))
    }

    @Test
    fun parseIgnoresTrailingClashOptions() {
        val result = GatewayRuleTextParser.parse("IP-CIDR,203.0.113.0/24,DIRECT,no-resolve")
        assertTrue(result.errors.toString(), result.errors.isEmpty())
        assertEquals(1, result.rules.size)
        assertEquals("203.0.113.0/24", result.rules[0].value)
    }

    // ------------------------------------------------------------------
    // Serialisation round-trip
    // ------------------------------------------------------------------

    @Test
    fun toLineWritesClashFormWithProxyForNode() {
        assertEquals(
            "DOMAIN,example.com,DIRECT",
            rule(GatewayRuleKind.DOMAIN, "example.com", GatewayRuleAction.DIRECT).toLine(),
        )
        assertEquals(
            "DOMAIN-SUFFIX,example.com,PROXY",
            rule(GatewayRuleKind.DOMAIN_SUFFIX, "example.com", GatewayRuleAction.NODE).toLine(),
        )
        assertEquals(
            "DOMAIN-KEYWORD,ads,REJECT",
            rule(GatewayRuleKind.DOMAIN_KEYWORD, "ads", GatewayRuleAction.REJECT).toLine(),
        )
        assertEquals(
            "IP-CIDR,203.0.113.0/24,DIRECT",
            rule(GatewayRuleKind.IP_CIDR, "203.0.113.0/24", GatewayRuleAction.DIRECT).toLine(),
        )
    }

    @Test
    fun parseAndToLineRoundTrip() {
        val original = listOf(
            rule(GatewayRuleKind.DOMAIN, "example.com", GatewayRuleAction.DIRECT),
            rule(GatewayRuleKind.DOMAIN_SUFFIX, "example.org", GatewayRuleAction.NODE),
            rule(GatewayRuleKind.DOMAIN_SUFFIX, "cn", GatewayRuleAction.DIRECT),
            rule(GatewayRuleKind.DOMAIN_KEYWORD, "ads", GatewayRuleAction.REJECT),
            rule(GatewayRuleKind.IP_CIDR, "203.0.113.0/24", GatewayRuleAction.NODE),
            rule(GatewayRuleKind.IP_CIDR, "0.0.0.0/0", GatewayRuleAction.REJECT),
        )
        val text = original.joinToString("\n") { it.toLine() }
        val reparsed = GatewayRuleTextParser.parse(text)
        assertTrue(reparsed.errors.toString(), reparsed.errors.isEmpty())
        assertEquals(original, reparsed.rules)
        // Serialising the reparsed rules reproduces the same text.
        assertEquals(text, reparsed.rules.joinToString("\n") { it.toLine() })
    }

    @Test
    fun importedUserRulesDriveEngineDecision() {
        val imported = GatewayRuleTextParser.parse(
            "DOMAIN-SUFFIX,example.com,REJECT\nIP-CIDR,203.0.113.0/24,DIRECT",
        )
        assertTrue(imported.errors.isEmpty())
        assertEquals(
            GatewayRuleAction.REJECT,
            GatewayRuleEngine.decide("www.example.com", imported.rules, adBlockEnabled = false)
                ?.action,
        )
        assertEquals(
            GatewayRuleAction.DIRECT,
            GatewayRuleEngine.decide("203.0.113.9", imported.rules, adBlockEnabled = false)
                ?.action,
        )
    }
}
