// WhereverCode Agent — Android tests
//
// 网关一包 D 纯逻辑负例：分区/节点测速排序与手动优先、订阅校验
// 脱敏与到期、自定义规则 Clash 导入/报错/导出/最高优先命中、
// 空密码保留、保存自动重启计划、内核真实错误分类脱敏、切换记录
// 封顶、设置 JSON 往返不露订阅 URL。不连真实节点；真机 NOT_RUN。
// 假数据均为 example 域与假令牌。

package wherevercode.agent.core.gateway

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GatewaySubUiTest {

    private fun entry(id: String, latency: Int?) = GatewayUiNodeEntry(
        id = id, name = id, typeLabel = "ANYTLS",
        server = "$id.example.com", port = 443, latencyMs = latency,
    )

    @Test
    fun sectionsCoverAllPanels() {
        assertEquals(
            listOf("总览", "订阅", "节点", "规则", "TUN", "诊断"),
            GatewayUiSection.values().map { it.label },
        )
    }

    @Test
    fun latencySortAndAutoPickFastest() {
        val entries = listOf(entry("slow", 300), entry("unmeasured", null), entry("fast", 40))
        assertEquals(
            listOf("fast", "slow", "unmeasured"),
            GatewayNodeSelection.sortedByLatency(entries).map { it.id },
        )
        assertEquals("fast", GatewayNodeSelection.pickAuto(entries)?.id)
        // 全未测速不编造最快节点。
        assertNull(GatewayNodeSelection.pickAuto(listOf(entry("a", null))))
        assertEquals("未测速", entry("a", null).latencyLabel())
    }

    @Test
    fun manualSelectionBeatsAuto() {
        val entries = listOf(entry("fast", 40), entry("slow", 300))
        val manual = GatewayNodeSelection.resolve(
            entries, GatewaySelectionMode.MANUAL, "slow",
        )
        assertEquals("slow", manual.entry?.id)
        val auto = GatewayNodeSelection.resolve(
            entries, GatewaySelectionMode.AUTO, "slow",
        )
        assertEquals("fast", auto.entry?.id)
        // 手动节点消失：回退自动并明说，不静默。
        val fallback = GatewayNodeSelection.resolve(
            entries, GatewaySelectionMode.MANUAL, "gone",
        )
        assertEquals("fast", fallback.entry?.id)
        assertTrue(fallback.reason.contains("重新手动选择"))
    }

    @Test
    fun subscriptionValidateMaskAndDue() {
        val sub = GatewaySubscriptionSettings(
            url = "https://sub.example.com/path?token=fake-token-123",
            intervalHours = 24,
            lastUpdatedAtMs = 1_000_000L,
        )
        assertNull(sub.validate())
        assertFalse(sub.maskedUrl().contains("fake-token-123"))
        assertFalse(sub.toString().contains("fake-token-123"))
        assertTrue(sub.maskedUrl().contains("sub.example.com"))
        assertTrue(GatewaySubscriptionSettings(url = "").validate() != null)
        assertTrue(
            GatewaySubscriptionSettings(url = "ftp://sub.example.com/x")
                .validate() != null,
        )
        assertTrue(
            GatewaySubscriptionSettings(
                url = "https://sub.example.com/x", intervalHours = 0,
            ).validate() != null,
        )
        // 审查建议：自动更新关时间隔不校验，不挡 URL 保存。
        assertNull(
            GatewaySubscriptionSettings(
                url = "https://sub.example.com/x",
                autoUpdate = false, intervalHours = 0,
            ).validate(),
        )
        // 审查建议：订阅 https-only，明文 http 拒绝（令牌防泄露）。
        assertTrue(
            GatewaySubscriptionSettings(url = "http://sub.example.com/x")
                .validate() != null,
        )
        // 审查阻断（8d65caef round2）：user-info 凭据不得进脱敏展示/toString，
        // 只露 scheme+host(+port)，path/query/fragment 一并剥离。
        // URL 由片段拼接，避免字面凭据串被工具脱敏占位污染成非法 URI。
        val withUserInfo = GatewaySubscriptionSettings(
            url = listOf(
                "https://", "fake-user", ":", "fake-secret",
                "@sub.example.com:8443/path", "?t=", "fake-token-123", "#frag",
            ).joinToString(""),
        )
        assertNull("user-info URL 应合法", withUserInfo.validate())
        assertEquals(
            "https://sub.example.com:8443/<已脱敏>",
            withUserInfo.maskedUrl(),
        )
        assertFalse(withUserInfo.maskedUrl().contains("fake-user"))
        assertFalse(withUserInfo.maskedUrl().contains("fake-secret"))
        assertFalse(withUserInfo.toString().contains("fake-user"))
        assertFalse(withUserInfo.toString().contains("fake-secret"))
        assertFalse(withUserInfo.toString().contains("fake-token-123"))
        // authority 非法（无主机/坏端口）拒绝；解析失败的脱敏不回显原文。
        assertTrue(
            GatewaySubscriptionSettings(url = "https:///path?token=x")
                .validate() != null,
        )
        assertTrue(
            GatewaySubscriptionSettings(
                url = "https://sub.example.com:99999/path",
            ).validate() != null,
        )
        assertEquals(
            "<已设置·已脱敏>",
            GatewaySubscriptionSettings(url = "not a url fake-secret")
                .maskedUrl(),
        )
        assertFalse(sub.isDue(1_000_000L + 23L * 3_600_000L))
        assertTrue(sub.isDue(1_000_000L + 24L * 3_600_000L))
        assertFalse(sub.copy(autoUpdate = false).isDue(Long.MAX_VALUE / 2))
        // 空链接保留已存链接。
        assertEquals(
            sub.url,
            GatewaySaveMerge.mergeSubscriptionUrl(sub.url, "  "),
        )
    }

    @Test
    fun customRulesParseImportErrorsAndExport() {
        val parsed = GatewayUiCustomRules.parse(
            """
            # 注释行
            DOMAIN,exact.example.com,DIRECT
            - DOMAIN-SUFFIX,example.org,PROXY
            DOMAIN-KEYWORD,tracker,REJECT
            IP-CIDR,203.0.113.0/24,DIRECT
            BOGUS,x.example.com,DIRECT
            DOMAIN,bad_domain,DIRECT
            IP-CIDR,203.0.113.0/99,DIRECT
            DOMAIN,ok.example.com,FLY
            """.trimIndent(),
        )
        assertEquals(4, parsed.rules.size)
        assertEquals(4, parsed.errors.size)
        assertTrue(parsed.errors.all { it.startsWith("第") })
        val exported = GatewayUiCustomRules.export(parsed.rules)
        assertTrue(exported.contains("DOMAIN-SUFFIX,example.org,PROXY"))
        // 导出再导入往返一致。
        val reparsed = GatewayUiCustomRules.parse(exported)
        assertEquals(parsed.rules, reparsed.rules)
        assertTrue(reparsed.errors.isEmpty())
        // 审查建议：DOMAIN-SUFFIX 前导点规范化，存储/导出不带点。
        val dotted = GatewayUiCustomRules.parse(
            "DOMAIN-SUFFIX,.example.net,PROXY",
        )
        assertTrue(dotted.errors.isEmpty())
        assertEquals("example.net", dotted.rules.single().value)
        assertEquals(
            "DOMAIN-SUFFIX,example.net,PROXY",
            GatewayUiCustomRules.export(dotted.rules),
        )
        // 已落盘带点旧规则导出同样去点。
        assertEquals(
            "DOMAIN-SUFFIX,example.net,DIRECT",
            GatewayUiCustomRules.export(
                listOf(
                    GatewayUiCustomRule(
                        GatewayUiCustomRuleKind.DOMAIN_SUFFIX,
                        ".example.net", GatewayUiRuleAction.DIRECT,
                    ),
                ),
            ),
        )
        // 审查建议：IP-CIDR6 明确报不支持，不误导为 IPv4 错误。
        val v6 = GatewayUiCustomRules.parse("IP-CIDR6,2001:db8::/32,DIRECT")
        assertTrue(v6.rules.isEmpty())
        assertTrue(v6.errors.single().contains("IP-CIDR6 暂不支持"))
    }

    @Test
    fun customRulesMatchHighestPriority() {
        val rules = GatewayUiCustomRules.parse(
            """
            DOMAIN-SUFFIX,doubao.com,PROXY
            DOMAIN-KEYWORD,ads,REJECT
            IP-CIDR,203.0.113.0/24,DIRECT
            """.trimIndent(),
        ).rules
        // 自定义覆盖内置豆包直连（最高优先）。
        val explained = GatewayRouteExplain.explain("www.doubao.com", rules)
        assertEquals(GatewayUiRuleAction.NODE, explained.action)
        assertTrue(explained.source.contains("自定义"))
        assertEquals(
            GatewayUiRuleAction.REJECT,
            GatewayRouteExplain.explain("ads.example.com", rules).action,
        )
        assertEquals(
            GatewayUiRuleAction.DIRECT,
            GatewayRouteExplain.explain("203.0.113.9", rules).action,
        )
        assertEquals(
            GatewayUiRuleAction.NODE,
            GatewayRouteExplain.explain("203.0.114.9", rules).action,
        )
        // 无自定义时内置口径：豆包直连、私网绕过、其余节点。
        assertEquals(
            GatewayUiRuleAction.DIRECT,
            GatewayRouteExplain.explain("www.doubao.com", emptyList()).action,
        )
        assertEquals(
            GatewayUiRuleAction.DIRECT,
            GatewayRouteExplain.explain("127.0.0.1", emptyList()).action,
        )
        assertEquals(
            GatewayUiRuleAction.NODE,
            GatewayRouteExplain.explain("gemini.google.com", emptyList()).action,
        )
        // 仿冒后缀不命中 DOMAIN-SUFFIX。
        assertNull(GatewayUiCustomRules.match("doubao.com.evil.example", rules))
    }

    @Test
    fun routeExplainUsesSavedRuleTogglesAndBypassFirst() {
        // 广告开关开：诊断须与运行时一致报 REJECT，不得只算自定义。
        val ad = GatewayRouteExplain.explain(
            "pagead2.googlesyndication.com",
            GatewayRuleSettings(adBlock = true),
        )
        assertEquals(GatewayUiRuleAction.REJECT, ad.action)
        assertTrue(ad.ruleText.startsWith("builtin:ad-block"))
        // 国内直连关：国内域名走 NODE；开：DIRECT。
        assertEquals(
            GatewayUiRuleAction.NODE,
            GatewayRouteExplain.explain(
                "www.baidu.com", GatewayRuleSettings(cnDirect = false),
            ).action,
        )
        assertEquals(
            GatewayUiRuleAction.DIRECT,
            GatewayRouteExplain.explain(
                "www.baidu.com", GatewayRuleSettings(cnDirect = true),
            ).action,
        )
        // 国外节点关：已知国外域名按用户选择直连。
        assertEquals(
            GatewayUiRuleAction.DIRECT,
            GatewayRouteExplain.explain(
                "chatgpt.com", GatewayRuleSettings(foreignNode = false),
            ).action,
        )
        // bypass 先行：自定义 REJECT 不得劫持本机。
        val bypass = GatewayRouteExplain.explain(
            "localhost",
            GatewayRuleSettings(
                customRules = GatewayRules.parseImport(
                    "DOMAIN,localhost,REJECT",
                ).rules,
            ),
        )
        assertEquals(GatewayUiRuleAction.DIRECT, bypass.action)
        assertTrue(bypass.ruleText.startsWith("builtin:bypass"))
    }

    private fun anyTls(password: String) = GatewayNodeConfig(
        server = "jp.example.com", port = 443, sni = "jp.example.com",
        type = GatewayNodeType.ANYTLS, password = password, tlsVerify = false,
    )

    @Test
    fun emptyPasswordPreservesStoredSecret() {
        val existing = anyTls("stored-fake-pass")
        val edited = anyTls("").copy(server = "hk.example.com")
        val merged = GatewaySaveMerge.mergeSecrets(existing, edited)
        assertEquals("stored-fake-pass", merged.node.password)
        assertEquals("hk.example.com", merged.node.server)
        assertEquals(listOf("AnyTLS 密码"), merged.preservedFields)
        assertNull(merged.node.validate())
        // 填了新密码则覆盖，不保留旧的。
        val replaced = GatewaySaveMerge.mergeSecrets(existing, anyTls("new-fake-pass"))
        assertEquals("new-fake-pass", replaced.node.password)
        assertTrue(replaced.preservedFields.isEmpty())
        // 换类型不串用旧密钥：VLESS 空 UUID 仍校验失败。
        val switched = GatewaySaveMerge.mergeSecrets(
            existing,
            GatewayNodeConfig(
                server = "node.example.com", port = 443, sni = "www.example.com",
                type = GatewayNodeType.VLESS_REALITY,
            ),
        )
        assertTrue(switched.node.validate() != null)
        // 无已存节点时空密码不编造。
        val fresh = GatewaySaveMerge.mergeSecrets(null, anyTls(""))
        assertTrue(fresh.node.validate() != null)
    }

    @Test
    fun savePlanRestartsCoreWhenEnabled() {
        assertTrue(GatewaySavePlan.plan(enabled = true).restartCore)
        assertTrue(GatewaySavePlan.plan(enabled = true).message.contains("自动重启"))
        assertFalse(GatewaySavePlan.plan(enabled = false).restartCore)
    }

    @Test
    fun coreErrorClassifiesAndSanitizes() {
        val cert = "tls handshake failed: certificate verify failed for jp.example.com"
        assertEquals(
            GatewayCoreError.Category.CERT_VERIFY,
            GatewayCoreError.classify(cert),
        )
        assertTrue(GatewayCoreError.display(cert).contains("证书校验失败"))
        assertTrue(GatewayCoreError.display(cert).contains("certificate verify failed"))
        assertEquals(
            GatewayCoreError.Category.AUTH,
            GatewayCoreError.classify("anytls auth failed: unauthorized"),
        )
        assertEquals(
            GatewayCoreError.Category.TIMEOUT,
            GatewayCoreError.classify("connect timed out"),
        )
        // 已知密钥与 password= 形态脱敏，原文其余保留。
        val dirty = "auth failed password=stored-fake-pass node=jp.example.com"
        val clean = GatewayCoreError.sanitize(dirty, listOf("stored-fake-pass"))
        assertFalse(clean.contains("stored-fake-pass"))
        assertTrue(clean.contains("jp.example.com"))
        // 审查建议：短密钥整词打码，普通词内子串不误伤。
        val shortClean = GatewayCoreError.sanitize(
            "auth failed short_id=ab1 host jp.example.com code xab1y",
            listOf("ab1"),
        )
        assertFalse(shortClean.contains("ab1 host"))
        assertTrue(shortClean.contains("<redacted>"))
        assertTrue(shortClean.contains("xab1y"))
        assertEquals("-", GatewayCoreError.display(null))
        assertEquals("-", GatewayCoreError.display("  "))
    }

    @Test
    fun switchHistoryCappedAndStateRoundTrip() {
        var history = emptyList<GatewayUiSwitchRecord>()
        repeat(60) { i ->
            history = GatewaySwitchHistory.append(
                history, GatewayUiSwitchRecord(i.toLong(), "a$i", "b$i", "测试"),
            )
        }
        assertEquals(GatewaySwitchHistory.CAP, history.size)
        assertEquals("b59", history.last().toLabel)

        val state = GatewaySubUiState(
            selectionMode = GatewaySelectionMode.MANUAL,
            manualNodeId = "manual",
            subscription = GatewaySubscriptionSettings(
                url = "https://sub.example.com/x?token=fake-token-123",
                intervalHours = 12,
            ),
            customRulesText = "DOMAIN,example.com,DIRECT",
            tunEnabled = true,
            switchHistory = history.takeLast(2),
        )
        val restored = GatewaySubUiState.fromJson(state.toJson())
        assertEquals(state.selectionMode, restored?.selectionMode)
        assertEquals(state.subscription.url, restored?.subscription?.url)
        assertEquals(12, restored?.subscription?.intervalHours)
        assertEquals(state.customRulesText, restored?.customRulesText)
        assertEquals(true, restored?.tunEnabled)
        assertEquals(2, restored?.switchHistory?.size)
        assertFalse(state.toString().contains("fake-token-123"))
        assertNull(GatewaySubUiState.fromJson("not-json"))
    }

    @Test
    fun nullFieldsRoundTripAsNullNotStringNull() {
        // 审查 P1：manualNodeId/lastError 为 null 时 toJson 写
        // JSONObject.NULL，fromJson 必须 isNull 判断读回真 null；
        // AOSP org.json 的 optString 对 NULL 返回字符串 "null"，
        // 读成 "null" 会丢手动选择并挂假订阅错误。
        val state = GatewaySubUiState(
            selectionMode = GatewaySelectionMode.AUTO,
            manualNodeId = null,
            subscription = GatewaySubscriptionSettings(lastError = null),
        )
        val restored = GatewaySubUiState.fromJson(state.toJson())
        assertNull(restored?.manualNodeId)
        assertNull(restored?.subscription?.lastError)
        // 已落盘的显式 null JSON 同样读回真 null。
        val raw = GatewaySubUiState.fromJson(
            "{\"manualNodeId\":null,\"subscription\":{\"lastError\":null}}",
        )
        assertNull(raw?.manualNodeId)
        assertNull(raw?.subscription?.lastError)
        // 非空值不受影响。
        val filled = GatewaySubUiState.fromJson(
            GatewaySubUiState(
                manualNodeId = "node-1",
                subscription = GatewaySubscriptionSettings(lastError = "boom"),
            ).toJson(),
        )
        assertEquals("node-1", filled?.manualNodeId)
        assertEquals("boom", filled?.subscription?.lastError)
    }

    @Test
    fun tunToggleFailureRollsBack() {
        // 审查 P2：宿主开启失败必须回滚，不冒充已开，记录记失败。
        val failedOn = GatewayTunToggle.resolve(
            previous = false, requested = true,
            applierPresent = true, applierError = "VPN 权限被拒",
        )
        assertFalse(failedOn.tunEnabled)
        assertFalse(failedOn.applied)
        assertTrue(failedOn.status.contains("失败"))
        assertTrue(failedOn.status.contains("回滚"))
        assertTrue(failedOn.recordReason.contains("失败"))
        // 关闭失败同样保持开。
        val failedOff = GatewayTunToggle.resolve(
            previous = true, requested = false,
            applierPresent = true, applierError = "宿主异常",
        )
        assertTrue(failedOff.tunEnabled)
        // 成功才保存新状态。
        val ok = GatewayTunToggle.resolve(
            previous = false, requested = true,
            applierPresent = true, applierError = null,
        )
        assertTrue(ok.tunEnabled)
        assertTrue(ok.applied)
        // 宿主未接线：只保存设置，明说不冒充生效。
        val unwired = GatewayTunToggle.resolve(
            previous = false, requested = true,
            applierPresent = false, applierError = null,
        )
        assertTrue(unwired.tunEnabled)
        assertFalse(unwired.applied)
        assertTrue(unwired.status.contains("不冒充"))
    }

    @Test
    fun riskCopyExplainsSkipCertVerify() {
        assertTrue(GatewayUiCopy.SKIP_CERT_VERIFY_RISK.contains("中间人"))
        assertTrue(GatewayUiCopy.TUN_NOTE.contains("不冒充"))
        assertTrue(GatewayUiCopy.IOS_NOTE.contains("iOS"))
    }
}
