package wherevercode.agent.core.webseat

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 自助加站一期（与 iOS WebSeatCustomSiteTests /
 * WebSeatGenericDriverTests / WebSeatScriptPackageTests 同一组
 * 用例）：自定义条目校验与记录兼容、通用驱动挑选器、脚本包
 * 校验和（含双端固定测试向量）与安装门。
 */
class WebSeatSelfServiceTest {

    // MARK: 自定义条目校验

    @Test
    fun customSiteValidation() {
        val blank = WebSeatCustomSite.validate("c1", "  ", "https://example.com", "")
        assertNull(blank.first)
        assertNotNull(blank.second)

        val noScheme = WebSeatCustomSite.validate("c1", "测试站", "example.com/chat", "")
        assertNull(noScheme.first)

        val badScheme = WebSeatCustomSite.validate("c1", "测试站", "ftp://example.com/chat", "")
        assertNull(badScheme.first)

        val ok = WebSeatCustomSite.validate("c1", " 测试站 ", " https://example.com/chat ", "")
        assertNotNull(ok.first)
        assertEquals("测试站", ok.first!!.name)
        assertEquals("https://example.com/chat", ok.first!!.homeUrl)
        // 登录网址留空 = 用入口网址。
        assertEquals(ok.first!!.homeUrl, ok.first!!.loginUrl)
        assertEquals("测试站（网页版）", ok.first!!.displayName)
    }

    @Test
    fun customSiteJsonRoundTrip() {
        val site = WebSeatCustomSite(
            id = "custom-1", name = "测试站",
            homeUrl = "https://example.com/chat",
            loginUrl = "https://example.com/login",
            createdAtEpochSeconds = 42,
        )
        val back = WebSeatCustomSite.fromJson(JSONObject(site.toJson().toString()))
        assertEquals(site, back)
    }

    @Test
    fun recordWithoutSelfServiceFieldsDecodesWithDefaults() {
        // 旧版本写下的记录 JSON（没有 customSiteId / verified*）
        // 必须能读出且取默认值，不能升级即丢席位。
        val legacy = JSONObject(
            """{"seatId":"claude-web-ab12","driverId":"claude-web","displayName":"Claude（网页版）","platformAgentId":"claude-web","channelIds":["c1"],"enabled":true,"createdAtEpochSeconds":5}""",
        )
        val record = WebSeatRecord.fromJson(legacy)
        assertNull(record.customSiteId)
        assertFalse(record.verifiedSend)
        assertFalse(record.verifiedExtract)
        assertFalse(record.verifiedCompletion)
        // 内置驱动按构造已验证：verificationReady 对内置恒为 true。
        assertTrue(record.verificationReady)
        assertFalse(record.isGenericDriver)
    }

    @Test
    fun providerThreadsJsonRoundTrip() {
        val record = WebSeatRecord(
            seatId = "gpt-web-1",
            driverId = "gpt-web",
            displayName = "GPT",
            platformAgentId = "gpt-web",
        )
        record.providerThreads["app-conversation:conv-1"] =
            "https://chatgpt.com/c/abc"
        val back = WebSeatRecord.fromJson(JSONObject(record.toJson().toString()))
        assertEquals(
            "https://chatgpt.com/c/abc",
            back.providerThreads["app-conversation:conv-1"],
        )
    }

    @Test
    fun genericSeatVerificationGatesDerive() {
        var record = WebSeatRecord(
            seatId = "generic-web-1",
            driverId = WebSeatDriverKind.GENERIC,
            displayName = "测试站（网页版）",
            platformAgentId = "web-custom-1",
            customSiteId = "custom-1",
        )
        assertTrue(record.isGenericDriver)
        assertFalse(record.verificationReady)
        record.verifiedSend = true
        record.verifiedExtract = true
        assertFalse(record.verificationReady)
        record.verifiedCompletion = true
        assertFalse(record.verificationReady)
        record.verifiedLogin = true
        assertTrue(record.verificationReady)
    }

    @Test
    fun unverifiedDedicatedSeatVerificationGatesDerive() {
        // Grok/Muse 专用驱动未实测前不接单；四门全过才晋升。
        for ((provider, driver) in listOf(
            "grok" to "grok-web", "muse" to "muse-web",
            "doubao" to "doubao-web", "deepseek" to "deepseek-web",
            "qwen" to "qwen-web", "kimi" to "kimi-web")) {
            val record = WebSeatRecord(
                seatId = "$driver-1", driverId = driver,
                displayName = provider, platformAgentId = driver,
                providerId = provider,
            )
            assertFalse(record.isGenericDriver)
            assertTrue(record.requiresLiveVerification)
            assertFalse(record.verificationReady)
            record.verifiedLogin = true
            record.verifiedSend = true
            record.verifiedExtract = true
            assertFalse(record.verificationReady)
            record.verifiedCompletion = true
            assertTrue(record.verificationReady)
        }
        // 已验证预设（GPT）免实测。
        val gpt = WebSeatRecord(
            seatId = "gpt-web-1", driverId = "gpt-web",
            displayName = "GPT", platformAgentId = "gpt-web",
            providerId = "gpt",
        )
        assertFalse(gpt.requiresLiveVerification)
        assertTrue(gpt.verificationReady)
    }

    @Test
    fun resolvedCustomSite() {
        val site = WebSeatCustomSite(
            id = "custom-1", name = "测试站",
            homeUrl = "https://example.com/chat",
            loginUrl = "https://example.com/login",
        )
        val resolved = ResolvedWebSeatSite.custom(site, "web-custom-0001")
        assertEquals(WebSeatDriverKind.GENERIC, resolved.driverId)
        assertTrue(resolved.usesGenericDriver)
        assertTrue(resolved.isCustom)
        assertEquals("测试站（网页版）", resolved.displayName)
        assertEquals("https://example.com/chat", resolved.homeUrl)
        assertEquals("https://example.com/login", resolved.loginUrl)
        assertTrue(resolved.mentionHandles.contains("@测试站（网页版）"))
        assertTrue(resolved.mentionHandles.contains("@web-custom-0001"))

        val builtin = ResolvedWebSeatSite.builtin(WebSeatSite.CLAUDE, "claude-web")
        assertFalse(builtin.usesGenericDriver)
        assertFalse(builtin.isCustom)
    }

    @Test
    fun unifiedPresetsAndStableIdentity() {
        assertEquals(
            "gemini-web",
            WebSeatPresets.stableSeatId("https://gemini.google.com/app", ""),
        )
        assertEquals(
            "meta-web",
            WebSeatPresets.stableSeatId("https://www.meta.ai/", ""),
        )
        assertFalse(WebSeatPresets.identify("https://www.meta.ai/")!!.connectorVerified)
        // global preset catalog: candidates are never marked usable
        assertTrue(WebSeatPresets.ALL.size == 27)
        assertTrue(WebSeatPresets.ALL.filter {
            it.providerId !in setOf("claude", "gemini", "gpt")
        }.all { it.verificationLevel != "verified" })
        assertTrue(WebSeatPresets.identify("https://copilot.microsoft.com/")!!.seatId == "copilot-web")
        assertTrue(WebSeatPresets.identify("https://yuanbao.tencent.com/")!!.region == "中国")
        assertNull(WebSeatPresets.identify("https://chatgpt.com.evil.example/"))
        val one = WebSeatPresets.stableSeatId(
            "https://gemini.google.com/app", "免费号1")
        val two = WebSeatPresets.stableSeatId(
            "https://gemini.google.com/app", "免费号2")
        assertTrue(one.startsWith("gemini-web-"))
        assertFalse(one == two)
        assertNull(
            WebSeatCustomSite.validate(
                "c1", "x", "https://user:pass@example.com/chat", "").first)
        assertNull(
            WebSeatCustomSite.validate(
                "c1", "x", "http://example.com/chat", "").first)
    }

    // MARK: 通用驱动挑选器

    @Test
    fun pickerFindsNewReplyAfterQuestion() {
        val before = listOf("你好", "旧回复")
        val after = listOf("你好", "旧回复", "在吗？", "新回复内容")
        assertEquals("新回复内容", GenericReplyPicker.pickReply(before, after, "在吗？"))
    }

    @Test
    fun pickerReturnsNullWhileOnlyQuestionEchoed() {
        val before = listOf("你好")
        val after = listOf("你好", "在吗？")
        assertNull(GenericReplyPicker.pickReply(before, after, "在吗？"))
    }

    @Test
    fun pickerCountsRepeatedBlocks() {
        val before = listOf("好的")
        val after = listOf("好的", "问题", "好的")
        assertEquals("好的", GenericReplyPicker.pickReply(before, after, "问题"))
    }

    @Test
    fun pickerIgnoresEmptyCandidates() {
        assertNull(GenericReplyPicker.pickReply(emptyList(), listOf("", "  "), "q"))
    }

    @Test
    fun settledRule() {
        assertTrue(GenericReplyPicker.isSettled("答", "答", false))
        assertFalse(GenericReplyPicker.isSettled("答", "答", true))
        assertFalse(GenericReplyPicker.isSettled("答", "答案", false))
        assertFalse(GenericReplyPicker.isSettled("", "答", false))
    }

    @Test
    fun genericScriptsCoverSamplePageShapes() {
        assertTrue(GenericSeatScripts.PROBE.contains("textarea"))
        assertTrue(GenericSeatScripts.PROBE.contains("contenteditable"))
        assertTrue(GenericSeatScripts.INSERT_TEMPLATE.contains("contenteditable"))
        assertTrue(GenericSeatScripts.INSERT_TEMPLATE.contains("execCommand"))
        assertTrue(GenericSeatScripts.SEND.contains("发送"))
        assertTrue(GenericSeatScripts.SEND.contains("send"))
        assertTrue(GenericSeatScripts.EXTRACT.contains("candidates"))
        assertTrue(GenericSeatScripts.EXTRACT.contains("message"))
        assertTrue(GenericSeatScripts.INSERT_TEMPLATE.contains("beforeinput"))
        assertFalse(GenericSeatScripts.INSERT_TEMPLATE.contains("slice(0, 20)"))
    }

    @Test
    fun providerIdSelectsDedicatedDriverForStaleGenericRecord() {
        assertEquals("gpt-web", WebSeatDriverKind.forProvider("gpt", "generic-web"))
        assertEquals("gemini-web", WebSeatDriverKind.forProvider("gemini", "generic-web"))
        val stale = WebSeatRecord(
            seatId = "gemini-web-abcd", driverId = "generic-web",
            displayName = "Gemini", platformAgentId = "gemini-web",
            providerId = "gemini",
        )
        assertEquals("gemini-web", stale.effectiveDriverId)
        val gpt = WebSeatScriptLibrary.builtinSet("gpt-web")
        val gemini = WebSeatScriptLibrary.builtinSet("gemini-web")
        // Dedicated drivers are isolated: no cross-provider selectors.
        assertTrue(gpt.probe.contains("#prompt-textarea"))
        assertFalse(gpt.probe.contains("ql-editor"))
        assertTrue(gemini.probe.contains("ql-editor"))
        assertFalse(gemini.probe.contains("#prompt-textarea"))
        assertFalse(gpt.insertTemplate.contains("slice(0, 20)"))
        assertFalse(gemini.insertTemplate.contains("slice(0, 20)"))
        assertTrue(gemini.insertTemplate.contains("ql-blank"))
    }

    @Test
    fun legacyCustomSeatInfersProviderIdentityAndHome() {
        // 289真机形态：providerId=custom、platformAgentId=web-custom-*、
        // driver=generic，靠显示名推断 GPT/Gemini 专用驱动与统一身份。
        val gpt = WebSeatRecord(
            seatId = "web-custom-9aa0bf40", driverId = "generic-web",
            displayName = "GPT Chat（网页版）",
            platformAgentId = "web-custom-9AA0BF40", providerId = "custom",
        )
        assertEquals("gpt", gpt.effectiveProviderId)
        assertEquals("gpt-web", gpt.effectiveDriverId)
        assertFalse(gpt.isGenericDriver)
        assertEquals("gpt-web", gpt.effectivePlatformAgentId)
        assertEquals("https://chatgpt.com/", gpt.effectiveHomeUrl)
        val gemini = WebSeatRecord(
            seatId = "web-custom-0bb600da", driverId = "generic-web",
            displayName = "Gemini（网页版）",
            platformAgentId = "web-custom-0BB600DA", providerId = "custom",
        )
        assertEquals("gemini", gemini.effectiveProviderId)
        assertEquals("gemini-web", gemini.effectiveDriverId)
        assertEquals("gemini-web", gemini.effectivePlatformAgentId)
        assertEquals("https://gemini.google.com/app", gemini.effectiveHomeUrl)
        val grok = WebSeatRecord(
            seatId = "web-custom-grok1", driverId = "generic-web",
            displayName = "Grok（网页版）",
            platformAgentId = "web-custom-GROK1", providerId = "custom",
        )
        assertEquals("grok", grok.effectiveProviderId)
        assertEquals("grok-web", grok.effectiveDriverId)
        assertFalse(grok.isGenericDriver)
        // 专用驱动未实测：验证状态独立于驱动类型，不接单。
        assertTrue(grok.requiresLiveVerification)
        assertFalse(grok.verificationReady)
        assertEquals("grok-web", grok.effectivePlatformAgentId)
        assertEquals("https://grok.com/", grok.effectiveHomeUrl)
        val muse = WebSeatRecord(
            seatId = "web-custom-muse1", driverId = "generic-web",
            displayName = "Muse（网页版）",
            platformAgentId = "web-custom-MUSE1", providerId = "custom",
        )
        assertEquals("muse", muse.effectiveProviderId)
        assertEquals("muse-web", muse.effectiveDriverId)
        assertFalse(muse.isGenericDriver)
        assertTrue(muse.requiresLiveVerification)
        assertFalse(muse.verificationReady)
        assertEquals("muse-web", muse.effectivePlatformAgentId)
        assertEquals("https://muse.ai/", muse.effectiveHomeUrl)
        // 真自定义站不误判、不抢统一身份。
        val custom = WebSeatRecord(
            seatId = "web-custom-1", driverId = "generic-web",
            displayName = "测试站（网页版）",
            platformAgentId = "web-custom-1", providerId = "custom",
        )
        assertEquals("custom", custom.effectiveProviderId)
        assertTrue(custom.isGenericDriver)
        assertEquals("web-custom-1", custom.effectivePlatformAgentId)
        assertNull(custom.effectiveHomeUrl)
    }

    @Test
    fun legacyCustomSiteIdResolvesToDedicatedPreset() {
        // 真实遗留形态：customSiteId 指向仍然存在的旧条目（网址
        // 不是预设站），最终 session 仍须用专用驱动/脚本/预设 URL。
        val oldGptEntry = WebSeatCustomSite(
            id = "legacy-gpt", name = "GPT Chat",
            homeUrl = "https://example.com/old-gpt",
            loginUrl = "https://example.com/old-gpt/login",
        )
        val gpt = WebSeatRecord(
            seatId = "web-custom-9aa0bf40", driverId = "generic-web",
            displayName = "GPT Chat（网页版）",
            platformAgentId = "web-custom-9AA0BF40", providerId = "custom",
            customSiteId = "legacy-gpt",
        )
        val gptResolved = ResolvedWebSeatSite.forRecord(gpt, oldGptEntry)!!
        assertEquals("gpt-web", gptResolved.driverId)
        assertFalse(gptResolved.usesGenericDriver)
        assertEquals("https://chatgpt.com/", gptResolved.homeUrl)
        assertEquals("https://chatgpt.com/", gptResolved.loginUrl)
        assertEquals("gpt-web", gptResolved.platformAgentId)
        val gptScripts = WebSeatScriptLibrary.builtinSet(gptResolved.driverId)
        assertTrue(gptScripts.probe.contains("#prompt-textarea"))
        assertFalse(gptScripts.probe.contains("ql-editor"))

        val oldGeminiEntry = WebSeatCustomSite(
            id = "legacy-gemini", name = "Gemini",
            homeUrl = "https://example.com/old-gemini",
            loginUrl = "https://example.com/old-gemini/login",
        )
        val gemini = WebSeatRecord(
            seatId = "web-custom-0bb600da", driverId = "generic-web",
            displayName = "Gemini（网页版）",
            platformAgentId = "web-custom-0BB600DA", providerId = "custom",
            customSiteId = "legacy-gemini",
        )
        val geminiResolved = ResolvedWebSeatSite.forRecord(gemini, oldGeminiEntry)!!
        assertEquals("gemini-web", geminiResolved.driverId)
        assertFalse(geminiResolved.usesGenericDriver)
        assertEquals("https://gemini.google.com/app", geminiResolved.homeUrl)
        assertEquals("https://gemini.google.com/app", geminiResolved.loginUrl)
        assertEquals("gemini-web", geminiResolved.platformAgentId)
        val geminiScripts = WebSeatScriptLibrary.builtinSet(geminiResolved.driverId)
        assertTrue(geminiScripts.probe.contains("ql-editor"))
        assertFalse(geminiScripts.probe.contains("#prompt-textarea"))

        // 条目本身就是对应预设站时保留其网址，驱动仍专用。
        val matchingEntry = WebSeatCustomSite(
            id = "legacy-gpt-2", name = "GPT Chat",
            homeUrl = "https://chatgpt.com/c/abc",
            loginUrl = "https://chatgpt.com/c/abc",
        )
        val matching = ResolvedWebSeatSite.forRecord(
            gpt.copy(customSiteId = "legacy-gpt-2"), matchingEntry)!!
        assertEquals("gpt-web", matching.driverId)
        assertEquals("https://chatgpt.com/c/abc", matching.homeUrl)

        // 真自定义站不被抢占：通用驱动、原网址、原身份。
        val customEntry = WebSeatCustomSite(
            id = "custom-1", name = "测试站",
            homeUrl = "https://example.com/chat",
            loginUrl = "https://example.com/login",
        )
        val custom = WebSeatRecord(
            seatId = "web-custom-1", driverId = "generic-web",
            displayName = "测试站（网页版）",
            platformAgentId = "web-custom-1", providerId = "custom",
            customSiteId = "custom-1",
        )
        val customResolved = ResolvedWebSeatSite.forRecord(custom, customEntry)!!
        assertEquals(WebSeatDriverKind.GENERIC, customResolved.driverId)
        assertEquals("https://example.com/chat", customResolved.homeUrl)
        assertEquals("https://example.com/login", customResolved.loginUrl)
        assertEquals("web-custom-1", customResolved.platformAgentId)
        assertTrue(customResolved.usesGenericDriver)
        assertTrue(customResolved.isCustom)

        // Grok/Muse 同形态：专用驱动/脚本/预设 URL/统一身份。
        for ((name, provider, home, marker) in listOf(
            listOf("Grok", "grok", "https://grok.com/", "ProseMirror"),
            listOf("Muse", "muse", "https://muse.ai/", "message"),
            listOf("豆包", "doubao", "https://www.doubao.com/chat/", "dbx"),
            listOf("DeepSeek", "deepseek", "https://chat.deepseek.com/", "chat-input"),
            listOf("千问", "qwen", "https://www.qianwen.com/", "千问"),
            listOf("Kimi", "kimi", "https://www.kimi.com/", "segment"),
        )) {
            val entry = WebSeatCustomSite(
                id = "legacy-$provider", name = name,
                homeUrl = "https://example.com/old-$provider",
                loginUrl = "https://example.com/old-$provider/login",
            )
            val record = WebSeatRecord(
                seatId = "web-custom-$provider", driverId = "generic-web",
                displayName = "$name（网页版）",
                platformAgentId = "web-custom-$provider", providerId = "custom",
                customSiteId = "legacy-$provider",
            )
            val resolved = ResolvedWebSeatSite.forRecord(record, entry)!!
            assertEquals("$provider-web", resolved.driverId)
            assertFalse(resolved.usesGenericDriver)
            assertEquals(home, resolved.homeUrl)
            assertEquals(home, resolved.loginUrl)
            assertEquals("$provider-web", resolved.platformAgentId)
            val scripts = WebSeatScriptLibrary.builtinSet(resolved.driverId)
            assertTrue(scripts.probe.contains(marker))
            assertFalse(scripts.probe.contains("ql-editor"))
            assertFalse(scripts.probe.contains("#prompt-textarea"))
        }

        // DeepSeek 发送钮回归：不得用无语义的通用图标按钮兜底，须明确发送标识。
        val deepseekScripts = WebSeatScriptLibrary.builtinSet("deepseek-web")
        assertFalse(deepseekScripts.probe.contains("ds-icon-button"))
        assertTrue(deepseekScripts.probe.contains("aria-label*=\\\"发送\\\""))

        // Claude 同形态：专用驱动不被误判为通用。
        val oldClaudeEntry = WebSeatCustomSite(
            id = "legacy-claude", name = "Claude",
            homeUrl = "https://example.com/old-claude",
            loginUrl = "https://example.com/old-claude/login",
        )
        val claude = WebSeatRecord(
            seatId = "web-custom-claude1", driverId = "generic-web",
            displayName = "Claude（网页版）",
            platformAgentId = "web-custom-CLAUDE1", providerId = "custom",
            customSiteId = "legacy-claude",
        )
        val claudeResolved = ResolvedWebSeatSite.forRecord(claude, oldClaudeEntry)!!
        assertEquals("claude-web", claudeResolved.driverId)
        assertFalse(claudeResolved.usesGenericDriver)
        assertEquals("https://claude.ai/new", claudeResolved.homeUrl)
        assertEquals("claude-web", claudeResolved.platformAgentId)
    }

    @Test
    fun dutyErrorPersistsInRecordJson() {
        val record = WebSeatRecord(
            seatId = "gemini-web-abcd", driverId = "gemini-web",
            displayName = "Gemini", platformAgentId = "gemini-web",
            providerId = "gemini", pendingDutySelf = true,
            createdAtEpochSeconds = 1,
            pendingDutyAtEpochSeconds = 999_999,
            dutyError = "instance_offline", dutyErrorAtEpochSeconds = 123,
        )
        val restored = WebSeatRecord.fromJson(record.toJson())
        assertEquals("instance_offline", restored.dutyError)
        assertEquals(123L, restored.dutyErrorAtEpochSeconds)
        // Old seat, freshly chosen for duty: pending timestamp is
        // independent of creation time and round-trips.
        assertTrue(restored.pendingDutySelf)
        assertEquals(1L, restored.createdAtEpochSeconds)
        assertEquals(999_999L, restored.pendingDutyAtEpochSeconds)
    }

    @Test
    fun genericInsertEscapesQuestion() {
        val script = GenericSeatScripts.insert("你好 \"世界\"")
        assertFalse(script.contains(WebSeatScriptSet.QUESTION_PLACEHOLDER))
        assertTrue(script.contains("你好"))
        assertTrue(script.contains("\\\""))
    }

    // MARK: 脚本包校验与安装门

    /** 双端固定测试向量：两端必须算出完全相同的校验和。 */
    private fun vectorPackage(checksum: String): WebSeatScriptPackage =
        WebSeatScriptPackage(
            version = 7,
            checksum = checksum,
            drivers = mapOf(
                "claude-web" to WebSeatScriptOverrides(extract = "E"),
                "generic-web" to WebSeatScriptOverrides(probe = "P", send = "S"),
            ),
        )

    @Test
    fun checksumTestVector() {
        val pkg = vectorPackage("9f3c3dc3efb99404fa0b28a94c65f61ffb9e29ea202d4c072b679c6728b3199e")
        assertTrue(WebSeatScriptPackageVerifier.isValid(pkg))
    }

    @Test
    fun tamperedPackageFailsChecksum() {
        var pkg = vectorPackage("9f3c3dc3efb99404fa0b28a94c65f61ffb9e29ea202d4c072b679c6728b3199e")
        pkg = pkg.copy(
            drivers = mapOf(
                "claude-web" to WebSeatScriptOverrides(extract = "E"),
                "generic-web" to WebSeatScriptOverrides(probe = "PX", send = "S"),
            ),
        )
        assertFalse(WebSeatScriptPackageVerifier.isValid(pkg))
    }

    @Test
    fun installGating() {
        val v2 = WebSeatScriptPackage(
            version = 2, checksum = "",
            drivers = mapOf("generic-web" to WebSeatScriptOverrides(probe = "OVERRIDE-PROBE")),
        )
        val signed = v2.copy(checksum = WebSeatScriptPackageVerifier.checksum(v2))
        // 比内置版（1）新且校验通过 → 可装。
        assertTrue(WebSeatScriptPackageRules.shouldInstall(signed, 1))
        // 同版本不重装、旧版本不装。
        assertFalse(WebSeatScriptPackageRules.shouldInstall(signed, 2))
        assertFalse(WebSeatScriptPackageRules.shouldInstall(signed, 3))
        // 篡改过的包哪怕版本号更高也不装。
        val tampered = signed.copy(version = 3)
        assertFalse(WebSeatScriptPackageRules.shouldInstall(tampered, 2))
    }

    @Test
    fun overrideMergesOnlyGivenFields() {
        val base = WebSeatScriptLibrary.builtinSet(WebSeatDriverKind.GENERIC)
        val merged = WebSeatScriptOverrides(probe = "OVERRIDE-PROBE").mergedInto(base)
        assertEquals("OVERRIDE-PROBE", merged.probe)
        assertEquals(base.send, merged.send)
        assertEquals(base.extract, merged.extract)
        assertEquals(base.insertTemplate, merged.insertTemplate)
    }

    @Test
    fun packageJsonRoundTrip() {
        val pkg = vectorPackage("9f3c3dc3efb99404fa0b28a94c65f61ffb9e29ea202d4c072b679c6728b3199e")
        val back = WebSeatScriptPackage.fromJson(JSONObject(pkg.toJson().toString()))
        assertEquals(pkg, back)
        assertTrue(WebSeatScriptPackageVerifier.isValid(back))
    }

    // MARK: 322 — dedicated site flow + canonical display names

    @Test
    fun dedicatedProvidersShowCanonicalNameWithoutWebSuffix() {
        val expected = mapOf(
            "claude" to "Claude", "gemini" to "Gemini",
            "gpt" to "ChatGPT", "grok" to "Grok", "muse" to "Muse",
            "doubao" to "豆包", "deepseek" to "DeepSeek",
            "qwen" to "千问", "kimi" to "Kimi",
        )
        assertEquals(expected.keys, WebSeatPresets.DEDICATED_PROVIDER_IDS)
        for ((provider, name) in expected) {
            assertEquals(name, WebSeatPresets.canonicalName(provider))
            val preset = WebSeatPresets.ALL
                .first { it.providerId == provider }
            assertEquals(name, preset.name)
            assertEquals(name, preset.displayName)
            assertFalse(preset.displayName.contains("网页版"))
            // Canonical handle first; legacy suffixed alias kept.
            assertEquals("@$name", preset.mentionHandles.first())
            assertTrue(
                preset.mentionHandles.any { it.contains("（网页版）") })
        }
        // Non-dedicated presets keep the suffix; custom sites too.
        assertNull(WebSeatPresets.canonicalName("meta"))
        assertNull(WebSeatPresets.canonicalName("custom"))
        val meta = WebSeatPresets.ALL.first { it.providerId == "meta" }
        assertEquals("Meta AI（网页版）", meta.displayName)
    }

    @Test
    fun legacyRecordDisplayNameNormalizesToCanonical() {
        // 321 installed shape: legacy stored name, provider known.
        val gpt = WebSeatRecord(
            seatId = "gpt-web-ab12", driverId = "gpt-web",
            displayName = "GPT Chat（网页版）",
            platformAgentId = "gpt-web", providerId = "gpt",
        )
        assertEquals("ChatGPT", gpt.effectiveDisplayName)
        val resolved = ResolvedWebSeatSite.forRecord(gpt, null)!!
        assertEquals("ChatGPT", resolved.displayName)
        assertTrue(resolved.mentionHandles.contains("@ChatGPT"))
        assertTrue(
            resolved.mentionHandles.contains("@GPT Chat（网页版）"))
        assertEquals(
            resolved.mentionHandles.distinct(), resolved.mentionHandles)
        // Account label survives, from the field or the legacy name.
        val labelled = gpt.copy(
            displayName = "GPT Chat（网页版） · 工作号",
            accountLabel = "工作号",
        )
        assertEquals("ChatGPT · 工作号", labelled.effectiveDisplayName)
        val legacyLabelOnly = gpt.copy(
            displayName = "GPT Chat（网页版） · 旧备注",
        )
        assertEquals("ChatGPT · 旧备注", legacyLabelOnly.effectiveDisplayName)
        // Truly custom seats keep their stored name.
        val custom = WebSeatRecord(
            seatId = "web-custom-1", driverId = "generic-web",
            displayName = "测试站（网页版）",
            platformAgentId = "web-custom-1", providerId = "custom",
        )
        assertEquals("测试站（网页版）", custom.effectiveDisplayName)
        // Custom entry pointing at a dedicated site: canonical.
        val entry = WebSeatCustomSite(
            id = "c-gpt", name = "GPT Chat",
            homeUrl = "https://chatgpt.com/",
            loginUrl = "https://chatgpt.com/",
        )
        assertEquals("ChatGPT", entry.displayName)
    }

    @Test
    fun askFlowRoutesOnlyClaudeToClaudeRowFlow() {
        fun resolved(driverId: String) = ResolvedWebSeatSite(
            driverId = driverId, displayName = driverId,
            homeUrl = "https://example.com/",
            loginUrl = "https://example.com/",
            mentionHandles = emptyList(),
            platformAgentId = driverId, isCustom = false,
        )
        assertEquals(
            WebSeatAskFlow.CLAUDE, resolved("claude-web").askFlow)
        for (driver in listOf(
            "gpt-web", "gemini-web", "grok-web", "muse-web",
            "doubao-web", "deepseek-web", "qwen-web", "kimi-web",
            "generic-web",
        )) {
            assertEquals(
                driver, WebSeatAskFlow.SITE, resolved(driver).askFlow)
        }
    }

    @Test
    fun verifyTargetOnlyClaudeDemandsEmptyNewPage() {
        // ChatGPT home: path /, past conversations listed.
        assertTrue(WebSeatVerifyPolicy.targetOk(
            usesClaudeDriver = false, target = "new", path = "/",
            messageCount = 5, sameSite = true, composer = true,
            href = "https://chatgpt.com/"))
        // Gemini home: /app.
        assertTrue(WebSeatVerifyPolicy.targetOk(
            usesClaudeDriver = false, target = "new", path = "/app",
            messageCount = 3, sameSite = true, composer = true,
            href = "https://gemini.google.com/app"))
        // Off-site or no composer never verifies.
        assertFalse(WebSeatVerifyPolicy.targetOk(
            usesClaudeDriver = false, target = "new", path = "/",
            messageCount = 0, sameSite = false, composer = true,
            href = "https://example.com/"))
        assertFalse(WebSeatVerifyPolicy.targetOk(
            usesClaudeDriver = false, target = "new", path = "/",
            messageCount = 0, sameSite = true, composer = false,
            href = "https://chatgpt.com/"))
        // Claude unchanged: empty /new only.
        assertTrue(WebSeatVerifyPolicy.targetOk(
            usesClaudeDriver = true, target = "new", path = "/new",
            messageCount = 0, sameSite = true, composer = true,
            href = "https://claude.ai/new"))
        assertFalse(WebSeatVerifyPolicy.targetOk(
            usesClaudeDriver = true, target = "new", path = "/",
            messageCount = 0, sameSite = true, composer = true,
            href = "https://claude.ai/"))
        assertFalse(WebSeatVerifyPolicy.targetOk(
            usesClaudeDriver = true, target = "new", path = "/new",
            messageCount = 2, sameSite = true, composer = true,
            href = "https://claude.ai/new"))
        // Continuing: target href for every driver.
        assertTrue(WebSeatVerifyPolicy.targetOk(
            usesClaudeDriver = false,
            target = "https://chatgpt.com/c/abc", path = "/c/abc",
            messageCount = 2, sameSite = true, composer = true,
            href = "https://chatgpt.com/c/abc"))
        assertFalse(WebSeatVerifyPolicy.targetOk(
            usesClaudeDriver = false,
            target = "https://chatgpt.com/c/abc", path = "/",
            messageCount = 0, sameSite = true, composer = true,
            href = "https://chatgpt.com/"))
    }

    @Test
    fun dedicatedScriptFormatsMatchCandidateFlow() {
        // The candidate flow reads confirm.blocks and
        // extract.candidates; every non-Claude dedicated set
        // must emit exactly those, with no claude.ai selectors.
        for (driver in listOf(
            "gpt-web", "gemini-web", "grok-web", "muse-web",
            "doubao-web", "deepseek-web", "qwen-web", "kimi-web",
        )) {
            val set = WebSeatScriptLibrary.builtinSet(driver)
            assertTrue(driver, set.confirm.contains("blocks"))
            assertTrue(driver, set.extract.contains("candidates"))
            // 326: GPT/Muse confirm carries its own user-row
            // count; other dedicated sites must not borrow it.
            if (driver == "gpt-web" || driver == "muse-web") {
                assertTrue(driver, set.confirm.contains("users: wcUsers()"))
            } else {
                assertFalse(driver,
                    set.confirm.contains("data-message-author-role"))
            }
            for (script in listOf(
                set.probe, set.focusProbe, set.insertTemplate,
                set.send, set.sendEnter, set.confirm, set.extract,
                set.health,
            )) {
                assertFalse(driver, script.contains("assistant-message"))
                assertFalse(driver, script.contains("user-message"))
                assertFalse(driver, script.contains("standard-markdown"))
            }
        }
        // Claude keeps its row formats.
        val claude = WebSeatScriptLibrary.builtinSet("claude-web")
        assertTrue(claude.confirm.contains("users"))
        assertTrue(claude.extract.contains("assistant-message"))
        // Unknown driver/provider never borrows Claude/Gemini DOM.
        val unknown = WebSeatScriptLibrary.builtinSet("nope-web")
        assertEquals(
            WebSeatScriptLibrary.genericSet().probe, unknown.probe)
        val unknownProvider = SiteSeatScripts.scriptSet("nope")
        assertEquals(
            WebSeatScriptLibrary.genericSet().probe,
            unknownProvider.probe)
    }

    // MARK: 326 ask/confirm/extract 全链路

    @Test
    fun pickerUsesAssistantRowDeltaForRepeatedReply() {
        // Same short answer as an earlier round: text counting
        // alone would miss it, the new assistant row proves it.
        assertEquals("在，我在。", GenericReplyPicker.pickReply(
            before = listOf("在，我在。"),
            after = listOf("在，我在。"),
            question = "在吗", beforeRows = 1, afterRows = 2))
        assertNull(GenericReplyPicker.pickReply(
            before = listOf("在，我在。"),
            after = listOf("在，我在。"),
            question = "在吗", beforeRows = 1, afterRows = 1))
    }

    @Test
    fun confirmNeedsSiteEvidence() {
        // New user row (GPT) confirms even if composer not empty.
        assertTrue(WebSeatAskPolicy.confirmOk(0, 0, 0, 1, false, false))
        // Conversation path change confirms.
        assertTrue(WebSeatAskPolicy.confirmOk(0, 0, 0, 0, false, true))
        // Composer really cleared confirms.
        assertTrue(WebSeatAskPolicy.confirmOk(0, 0, 0, 0, true, false))
        // Nothing changed: not confirmed.
        assertFalse(WebSeatAskPolicy.confirmOk(1, 1, 1, 1, false, false))
    }

    @Test
    fun extractDecisionNormalSlowStructureTimeout() {
        // Normal: stable twice, no stop -> settled.
        assertEquals(WebSeatAskPolicy.ExtractDecision.SETTLED,
            WebSeatAskPolicy.extractDecision(false, false, 2, 0, 5))
        // Slow generation: stop visible, pick present -> wait,
        // never misjudged as empty/structure failure.
        assertEquals(WebSeatAskPolicy.ExtractDecision.WAIT,
            WebSeatAskPolicy.extractDecision(false, true, 0, 0, 100))
        // f9143f50 P2: stable text while stop is still visible
        // is streaming, never settled; empty pick never settles.
        assertEquals(WebSeatAskPolicy.ExtractDecision.WAIT,
            WebSeatAskPolicy.extractDecision(false, true, 2, 0, 5))
        assertEquals(WebSeatAskPolicy.ExtractDecision.WAIT,
            WebSeatAskPolicy.extractDecision(true, false, 2, 0, 5))
        assertEquals(WebSeatAskPolicy.ExtractDecision.WAIT,
            WebSeatAskPolicy.extractDecision(true, true, 0, 30, 100))
        // Structure changed: confirmed submit, no reply row,
        // no stop for a long streak -> explicit failure.
        assertEquals(WebSeatAskPolicy.ExtractDecision.STRUCTURE_CHANGED,
            WebSeatAskPolicy.extractDecision(true, false, 0, 20, 30))
        // Deadline with an unsettled partial: unknown, the
        // caller must not post the partial as final.
        assertEquals(WebSeatAskPolicy.ExtractDecision.TIMEOUT_UNKNOWN,
            WebSeatAskPolicy.extractDecision(false, true, 0, 0,
                WebSeatAskPolicy.EXTRACT_MAX_POLLS))
    }

    @Test
    fun extractDiagFieldsNoText() {
        // 329: every GPT field present, decision named, and
        // no reply text can appear (lengths only).
        val d = WebSeatAskPolicy.extractDiag(
            poll = 7, rows = 0, candidates = 0,
            lastCandidateLength = 0, picked = false,
            stopVisible = true, stable = 0,
            href = "https://chatgpt.com/c/x",
            decision = WebSeatAskPolicy.ExtractDecision.WAIT)
        assertEquals(
            "extractDiag poll=7 rows=0 candidates=0 " +
                "lastCandidateLength=0 picked=false " +
                "stopVisible=true stable=0 level= anchors= " +
                "href=https://chatgpt.com/c/x extractDecision=WAIT", d)
        assertTrue(WebSeatAskPolicy.extractDiag(
            20, 3, 1, 9, true, false, 2, "h",
            WebSeatAskPolicy.ExtractDecision.SETTLED)
            .endsWith("extractDecision=SETTLED"))
        assertTrue(WebSeatAskPolicy.extractDiag(
            20, 0, 0, 0, false, false, 0, "h",
            WebSeatAskPolicy.ExtractDecision.STRUCTURE_CHANGED)
            .endsWith("extractDecision=STRUCTURE_CHANGED"))
        assertTrue(WebSeatAskPolicy.extractDiag(
            300, 1, 1, 4, true, true, 0, "h",
            WebSeatAskPolicy.ExtractDecision.TIMEOUT_UNKNOWN)
            .endsWith("extractDecision=TIMEOUT_UNKNOWN"))
    }

    @Test
    fun claimOutcomeNeverHandsOverSubmitted() {
        assertEquals("submitted_unknown",
            WebSeatAskPolicy.claimOutcome(true, 1))
        assertEquals("submitted_unknown",
            WebSeatAskPolicy.claimOutcome(true, 3))
        assertEquals("not_submitted",
            WebSeatAskPolicy.claimOutcome(false, 1))
        assertEquals("failed_final",
            WebSeatAskPolicy.claimOutcome(false, 3))
    }

    @Test
    fun verifyGptFreshConversationMustBeHomePath() {
        assertTrue(WebSeatVerifyPolicy.targetOk(
            usesClaudeDriver = false, target = "new", path = "/",
            messageCount = 0, sameSite = true, composer = true,
            href = "https://chatgpt.com/", driverId = "gpt-web"))
        // Still on the old conversation: not a fresh ask page.
        assertFalse(WebSeatVerifyPolicy.targetOk(
            usesClaudeDriver = false, target = "new", path = "/c/abc",
            messageCount = 2, sameSite = true, composer = true,
            href = "https://chatgpt.com/c/abc", driverId = "gpt-web"))
        assertTrue(WebSeatVerifyPolicy.targetOk(
            usesClaudeDriver = false, target = "new", path = "/app",
            messageCount = 0, sameSite = true, composer = true,
            href = "https://gemini.google.com/app", driverId = "gemini-web"))
        assertFalse(WebSeatVerifyPolicy.targetOk(
            usesClaudeDriver = false, target = "new", path = "/app/abc",
            messageCount = 2, sameSite = true, composer = true,
            href = "https://gemini.google.com/app/abc",
            driverId = "gemini-web"))
    }

    @Test
    fun gptScriptsCarryOwnConfirmExtractCriteria() {
        val gpt = WebSeatScriptLibrary.builtinSet("gpt-web")
        assertTrue(gpt.confirm.contains("data-message-author-role"))
        assertTrue(gpt.confirm.contains("users"))
        assertTrue(gpt.extract.contains("rows"))
        assertTrue(gpt.extract.contains("wcStopVis"))
        assertFalse(gpt.extract.contains("claude"))
        // 327: .markdown 缺失/为空时取 assistant 行可见正文，
        // 排除按钮/工具栏/隐藏/sr-only，不读 body。
        assertTrue(gpt.extract.contains("wcRowText"))
        assertTrue(gpt.extract.contains("createTreeWalker"))
        assertTrue(gpt.extract.contains("sr-only"))
        assertTrue(gpt.extract.contains("toolbar"))
        assertFalse(gpt.extract.contains("body.innerText"))
        // 330: rows=0 (row selector dead on device) falls back
        // to spec.replies, then conversation-turn wrappers,
        // then main .markdown; user turns excluded.
        assertTrue(gpt.extract.contains("wcRepliesSel"))
        assertTrue(gpt.extract.contains("conversation-turn"))
        assertTrue(gpt.extract.contains("data-turn"))
        assertTrue(gpt.extract.contains("main .markdown"))
        assertTrue(gpt.extract.contains("wcCands().length"))
        // 330r2: every fallback level role-filtered; last
        // main .markdown level requires confirmable assistant.
        assertTrue(gpt.extract.contains("wcRole"))
        assertTrue(gpt.extract.contains("wcUserMark"))
        assertTrue(gpt.extract.contains("needAsst"))
        assertTrue(gpt.extract.contains("wcRole(t) === 'user'"))
        assertTrue(gpt.extract.contains("antwortet"))
        assertTrue(gpt.extract.contains("data-role"))
        // Claude 条件1: sr-only 判 assistant 必须带助手名字，
        // "You said:" 不得命中；AI 加单词边界防命中 said。
        assertFalse(gpt.extract.contains("(说|said|says)[:：]"))
        assertTrue(gpt.extract.contains("\\bAI\\b"))
        // 331 sr 分段最后一级（行为夹具在 iOS WKWebView）
        assertTrue(gpt.extract.contains("wcSrSegments"))
        assertTrue(gpt.extract.contains("anchors.every"))
        assertTrue(gpt.extract.contains("srAsst"))
        assertTrue(gpt.extract.contains("'sr'"))
        // 328: prelude newlines flatten to spaces; a // line
        // comment would comment out the whole script.
        assertFalse(gpt.probe.contains("// 327"))
        assertFalse(gpt.extract.contains("// 327"))
        // 328 ownership: only exact failed-ask draft clears;
        // user/unknown draft kept (not-owned), focused kept.
        val clearOwned = WebSeatDraftScripts.clearIfOwned("326残留")
        assertTrue(clearOwned.contains("activeElement"))
        assertTrue(clearOwned.contains("focused"))
        assertTrue(clearOwned.contains("not-owned"))
        assertTrue(clearOwned.contains("326残留"))
        // Marker lifecycle: mismatch checked before focus, so a
        // focused-but-changed draft reports not-owned and the
        // marker is destroyed; focused-exact keeps it.
        assertTrue(clearOwned.indexOf("not-owned") <
            clearOwned.indexOf("focused"))
        assertTrue(WebSeatDraftScripts.shouldDestroyMarker(
            "not-owned", false))
        assertTrue(WebSeatDraftScripts.shouldDestroyMarker(
            "empty", false))
        assertTrue(WebSeatDraftScripts.shouldDestroyMarker(
            "owned", true))
        assertFalse(WebSeatDraftScripts.shouldDestroyMarker(
            "focused", false))
        assertFalse(WebSeatDraftScripts.shouldDestroyMarker(
            "no-composer", false))
        // Claude set unchanged: row flow scripts.
        val claude = WebSeatScriptLibrary.builtinSet("claude-web")
        assertEquals(ClaudeSeatScripts.EXTRACT_LAST, claude.extract)
        assertEquals(ClaudeSeatScripts.CONFIRM, claude.confirm)
    }

    @Test
    fun doubaoScriptsCarryReceiveRowExtractCriteria() {
        // f9143f50 negative fixtures (script-shape level;
        // real-device DOM probe still NOT_RUN): user,
        // history, thinking/tool and footer markdown must
        // never become candidates, and a zero-candidate
        // page stays level=none instead of guessing.
        val doubao = SiteSeatScripts.scriptSet("doubao")
        assertTrue(doubao.extract.contains("receive_message"))
        assertTrue(doubao.extract.contains("message_text_content"))
        // B3: no send_message users guess by default.
        assertFalse(doubao.extract.contains("send_message"))
        assertFalse(doubao.confirm.contains("send_message"))
        assertTrue(doubao.confirm.contains("receive_message"))
        assertTrue(doubao.extract.contains("users: wcUsers()"))
        assertTrue(doubao.extract.contains("rows: wcRows()"))
        assertTrue(doubao.extract.contains("wcStrictRowText"))
        assertTrue(doubao.extract.contains("wcRowTextSel"))
        // B3 muse1 strict mechanism: only rowText containers
        // count (missing/empty -> ''), sr rescue guarded when
        // an assistant row exists; users falls back to
        // data-turn/SR counting (no send_message guess).
        assertTrue(doubao.extract.contains(
            "if (!(wcStrictRowText && wcRowsSel &&"))
        assertTrue(doubao.extract.contains(
            "if (n > 0 || !wcRowsSel) return n;"))
        assertTrue(doubao.extract.contains("停止生成"))
        // No unscoped markdown fallback left in the spec:
        // replies are scoped inside the receive row.
        assertFalse(doubao.extract.contains(
            "[class*=\"markdown-body\" i]"))
        assertFalse(doubao.extract.contains(
            "[data-testid*=\"message\" i]"))
        // Other providers never carry Doubao selectors.
        val gpt = SiteSeatScripts.scriptSet("gpt")
        assertFalse(gpt.extract.contains("receive_message"))
        assertFalse(gpt.extract.contains("message_text_content"))
        val gemini = SiteSeatScripts.scriptSet("gemini")
        assertFalse(gemini.extract.contains("receive_message"))
    }
}
