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
        // Generic layer: existing rows never verify as fresh,
        // and no descriptor fails closed.
        assertFalse(WebSeatVerifyPolicy.targetOk(
            usesClaudeDriver = false, target = "new", path = "/",
            messageCount = 5, sameSite = true, composer = true,
            href = "https://chatgpt.com/"))
        assertFalse(WebSeatVerifyPolicy.targetOk(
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
        // 341 Gemini-only: stop stuck visible but pick
        // unchanged for the full stuck window settles when
        // opted in; just below it still waits, and without
        // the opt-in (Doubao/GPT, 340 rule) it never settles
        // while stop is visible.
        assertEquals(WebSeatAskPolicy.ExtractDecision.WAIT,
            WebSeatAskPolicy.extractDecision(false, true,
                WebSeatAskPolicy.STOP_STUCK_STABLE_POLLS - 1, 0, 100,
                stopStuckSettle = true))
        assertEquals(WebSeatAskPolicy.ExtractDecision.SETTLED,
            WebSeatAskPolicy.extractDecision(false, true,
                WebSeatAskPolicy.STOP_STUCK_STABLE_POLLS, 0, 100,
                stopStuckSettle = true))
        assertEquals(WebSeatAskPolicy.ExtractDecision.WAIT,
            WebSeatAskPolicy.extractDecision(false, true,
                WebSeatAskPolicy.STOP_STUCK_STABLE_POLLS, 0, 100))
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
    fun skipNavigationOnlyWhenAlreadyOnFreshTarget() {
        // 332 regression: already on the fresh home page, the
        // nav token + same-URL load never swapped the document
        // and verifyPage refused all 30 + 30 polls. Skip only
        // when every fresh-target signal holds.
        assertTrue(WebSeatVerifyPolicy.canSkipNavigation(
            target = "new", targetOk = true,
            messageCount = 0, visibleComposer = true))
        assertFalse(WebSeatVerifyPolicy.canSkipNavigation(
            target = "new", targetOk = true,
            messageCount = 1, visibleComposer = true))
        assertFalse(WebSeatVerifyPolicy.canSkipNavigation(
            target = "new", targetOk = true,
            messageCount = 0, visibleComposer = false))
        assertFalse(WebSeatVerifyPolicy.canSkipNavigation(
            target = "new", targetOk = false,
            messageCount = 0, visibleComposer = true))
        // Continuing a conversation never skips navigation.
        assertFalse(WebSeatVerifyPolicy.canSkipNavigation(
            target = "https://chatgpt.com/c/abc", targetOk = true,
            messageCount = 0, visibleComposer = true))
        // 333 real-device: persisted placeholder thread is a
        // fresh conversation, not a continuable target.
        assertTrue(WebSeatVerifyPolicy.normalizedTarget(
            "https://chatgpt.com/c/local-chatgpt%3A0d0191a8") == "new")
        assertTrue(WebSeatVerifyPolicy.canSkipNavigation(
            target = "https://chatgpt.com/c/local-chatgpt%3A0d0191a8",
            targetOk = true, messageCount = 0, visibleComposer = true))
        assertTrue(WebSeatVerifyPolicy.normalizedTarget(
            "https://chatgpt.com/c/abc") == "https://chatgpt.com/c/abc")
        // Verify retry on the same URL must reload, not re-load.
        assertTrue(WebSeatVerifyPolicy.shouldReloadInsteadOfLoad(
            "https://chatgpt.com/", "https://chatgpt.com/"))
        assertTrue(WebSeatVerifyPolicy.shouldReloadInsteadOfLoad(
            "https://chatgpt.com", "https://chatgpt.com/"))
        assertFalse(WebSeatVerifyPolicy.shouldReloadInsteadOfLoad(
            "https://chatgpt.com/c/abc", "https://chatgpt.com/"))
        assertFalse(WebSeatVerifyPolicy.shouldReloadInsteadOfLoad(
            null, "https://chatgpt.com/"))
        assertFalse(WebSeatVerifyPolicy.shouldReloadInsteadOfLoad(
            "", "https://chatgpt.com/"))
        // Focus probe accepts focus landing on a descendant of
        // the composer element (Claude / site / generic alike).
        for (set in listOf(
            WebSeatScriptLibrary.builtinSet("claude-web"),
            WebSeatScriptLibrary.builtinSet("gpt-web"),
            WebSeatScriptLibrary.builtinSet("gemini-web"),
            WebSeatScriptLibrary.genericSet(),
        )) {
            assertTrue(set.focusProbe.contains(
                "ce.contains(document.activeElement)"))
        }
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
    fun claudeSpecCarriesSrSegmentDiagnostics() {
        // 332: Claude site spec (channel flow) must not fall
        // through to generic; it carries the frozen extract
        // contract rows|replies|turn|main|sr|none + anchors.
        // Behaviour fixtures run in
        // claudeExtractBehaviourFixturesInRealJsDom below
        // (Rhino + DOM) and in the iOS WKWebView suite.
        val claude = SiteSeatScripts.scriptSet("claude")
        assertFalse(claude.probe ==
            WebSeatScriptLibrary.genericSet().probe)
        assertTrue(claude.confirm.contains("user-message"))
        assertTrue(claude.confirm.contains("users"))
        assertTrue(claude.confirm.contains("rows"))
        assertTrue(claude.extract.contains("assistant-message"))
        assertTrue(claude.extract.contains("standard-markdown"))
        assertTrue(claude.extract.contains("candidates"))
        assertTrue(claude.extract.contains("level"))
        assertTrue(claude.extract.contains("anchors"))
        assertTrue(claude.extract.contains("wcSrSegments"))
        assertTrue(claude.extract.contains("srAsst"))
        assertTrue(claude.extract.contains("srUser"))
        assertTrue(claude.extract.contains("'sr'"))
        assertTrue(claude.extract.contains("'none'"))
        // Zero candidates never guess: no body/main-paragraph
        // sweep in the site flow.
        assertFalse(claude.extract.contains("body.innerText"))
        // Dedicated Claude DM row flow unchanged.
        val dm = WebSeatScriptLibrary.builtinSet("claude-web")
        assertEquals(ClaudeSeatScripts.EXTRACT_LAST, dm.extract)
        assertEquals(ClaudeSeatScripts.CONFIRM, dm.confirm)
    }

    /**
     * 332 P1-2: Android behaviour fixtures mirroring the iOS
     * WKWebView suite. The real generated Claude extract script
     * runs in Rhino against a DOM tree (selector engine,
     * TreeWalker, sr segmentation); assertions are on
     * candidates/level/rows/users/anchors, not script text.
     * Fixtures are guessed shapes; real-device probe NOT_RUN.
     * CI retrigger: first run failed resolving the new Rhino
     * dependency (Maven Central HTTP 429), not a test failure.
     */
    private fun evalRhino(js: String): String {
        val cx = org.mozilla.javascript.Context.enter()
        try {
            cx.optimizationLevel = -1
            cx.languageVersion =
                org.mozilla.javascript.Context.VERSION_ES6
            val scope = cx.initStandardObjects()
            return cx.evaluateString(
                scope, js, "claude-probe", 1, null).toString()
        } finally {
            org.mozilla.javascript.Context.exit()
        }
    }

    @Test
    fun rhinoProbeArrowConstSet() {
        assertEquals("3", evalRhino(
            "const f = x => x + 1; const s = new Set();" +
                " s.add(f(1)); '' + (f(1) + (s.has(2) ? 1 : 0))"))
    }

    @Test
    fun rhinoProbeShimInstall() {
        val out = evalRhino(CLAUDE_DOM_SHIM + """
            __installDom([h('div',
              {'data-testid': 'assistant-message'}, [
                h('div', {'class': 'standard-markdown'},
                  [h('p', {}, ['hi332'])])])]);
            document.querySelector(
              '[data-testid="assistant-message"]' +
              ' [class*="standard-markdown"]').innerText;
            """)
        assertEquals("hi332", out)
    }

    @Test
    fun rhinoProbeFixturesTrivialExtract() {
        val trivial = "JSON.stringify({candidates: []," +
            " level: 'none', rows: 0, users: 0," +
            " anchors: {srAsst: 0, srUser: 0}})"
        val out = evalRhino(CLAUDE_DOM_SHIM + CLAUDE_FIXTURES +
            "\n__runClaudeFixtures(" +
            JSONObject.quote(trivial) + ");")
        assertTrue(out.contains("\"rows\""))
    }

    @Test
    fun rhinoProbeRealExtractRows() {
        val claude = SiteSeatScripts.scriptSet("claude")
        val out = evalRhino(CLAUDE_DOM_SHIM + """
            __installDom([
              h('div', {'data-testid': 'user-message'},
                [h('p', {}, ['q332'])]),
              h('div', {'data-testid': 'assistant-message'}, [
                h('div', {}, ['Thinking332']),
                h('div', {'class': 'standard-markdown'},
                  [h('p', {}, ['ClaudeReply332'])])])]);
            eval(EXTRACT_PLACEHOLDER);
            """.replace("EXTRACT_PLACEHOLDER",
                JSONObject.quote(claude.extract)))
        assertTrue(out, out.contains("ClaudeReply332"))
    }

    @Test
    fun claudeExtractBehaviourFixturesInRealJsDom() {
        val claude = SiteSeatScripts.scriptSet("claude")
        val js = CLAUDE_DOM_SHIM + CLAUDE_FIXTURES +
            "\n__runClaudeFixtures(" +
            JSONObject.quote(claude.extract) + ");"
        val cx = org.mozilla.javascript.Context.enter()
        try {
            cx.optimizationLevel = -1
            cx.languageVersion =
                org.mozilla.javascript.Context.VERSION_ES6
            val scope = cx.initStandardObjects()
            val raw = try {
                cx.evaluateString(
                    scope, js, "claude-extract-fixtures", 1, null)
            } catch (e: org.mozilla.javascript.EcmaError) {
                throw AssertionError(
                    "Rhino fixture JS failed: " + e.message +
                        " at " + e.sourceName() + ":" +
                        e.lineNumber(), e)
            }
            val out = JSONObject(raw.toString())
            fun check(
                name: String, candidates: List<String>,
                level: String, rows: Int, users: Int,
                srAsst: Int, srUser: Int,
            ) {
                val ex = out.getJSONObject(name)
                val cands = ex.getJSONArray("candidates")
                assertEquals(name, candidates.size, cands.length())
                candidates.forEachIndexed { i, t ->
                    assertEquals(name, t, cands.getString(i))
                }
                assertEquals(name, level, ex.getString("level"))
                assertEquals(name, rows, ex.getInt("rows"))
                assertEquals(name, users, ex.getInt("users"))
                val anchors = ex.getJSONObject("anchors")
                assertEquals(name, srAsst, anchors.getInt("srAsst"))
                assertEquals(name, srUser, anchors.getInt("srUser"))
            }
            check("rows", listOf("Claude回复332"), "rows", 1, 1, 0, 0)
            check("sr", listOf("sr回复332"), "sr", 1, 1, 1, 1)
            check("youOnly", emptyList(), "none", 0, 1, 0, 1)
            check("history", emptyList(), "none", 0, 0, 0, 0)
            check("srEmpty", emptyList(), "none", 1, 1, 1, 1)
            check("userMention", emptyList(), "none", 0, 1, 0, 0)
            // P1-1: empty/missing body + Thinking/tool -> zero.
            check("emptyBodyThinking", emptyList(), "none", 1, 1, 0, 0)
            check("missingBodyThinking", emptyList(), "none", 1, 1, 0, 0)
            check("emptyBodySrThinking", emptyList(), "none", 1, 0, 1, 0)
        } finally {
            org.mozilla.javascript.Context.exit()
        }
    }

    @Test
    fun geminiSrAnchorReachableWithoutRowsSpec() {
        // 332: Gemini Spec has no users/rows yet (real-device
        // probe pending duty switch); replies-empty must not
        // short-circuit turn/main/sr, and users must fall back
        // to sr user anchors instead of staying 0. Guessed
        // user-query/model-response rows are NOT added pre-probe;
        // probe must record anchors counts before users/rows spec.
        // 332r4: on muse1 094c05e9 base the wcCands turn loop is
        // already index-based (no for-of), so the production
        // script runs verbatim in Rhino 1.8.1 below.
        val gemini = WebSeatScriptLibrary.builtinSet("gemini-web")
        assertTrue(gemini.extract.contains("model-response"))
        assertTrue(gemini.extract.contains("wcSrSegments"))
        assertTrue(gemini.extract.contains("'sr'"))
        assertFalse(gemini.extract.contains("if (!wcRowsSel) return out"))
        assertFalse(gemini.extract.contains("n > 0 || !wcRowsSel"))
        assertFalse(gemini.extract.contains("for (const"))
        assertFalse(gemini.extract.contains("of turnSels"))
        assertTrue(gemini.extract.contains("user-query"))
        assertTrue(gemini.extract.contains("path: location.pathname"))
        assertTrue(gemini.confirm.contains("users: wcUsers()"))
        // Other no-rows provider (Grok) shares the same guard
        // removal; its behaviour fixture is below.
        val grok = SiteSeatScripts.scriptSet("grok")
        assertFalse(grok.extract.contains("if (!wcRowsSel) return out"))
        assertFalse(grok.extract.contains("n > 0 || !wcRowsSel"))
    }

    @Test
    fun geminiExtractBehaviorFixtures() {
        // 332r4: execute the production Gemini (and Grok,
        // another no-rows provider) extract scripts verbatim
        // in muse1's Rhino 1.8.1 harness (CLAUDE_DOM_SHIM +
        // evalRhino); no const/let downgrade, no own Rhino
        // dependency. Guessed fixtures are not device
        // acceptance; real-device probe stays NOT_RUN.
        val gemini = WebSeatScriptLibrary.builtinSet("gemini-web")
        val grok = SiteSeatScripts.scriptSet("grok")
        val js = CLAUDE_DOM_SHIM + GEMINI_FIXTURES +
            "\n__runGeminiFixtures(" +
            JSONObject.quote(gemini.extract) + ", " +
            JSONObject.quote(grok.extract) + ");"
        val out = JSONObject(evalRhino(js))
        fun check(
            name: String, candidates: List<String>,
            level: String, rows: Int, users: Int,
            srAsst: Int, srUser: Int,
        ) {
            val ex = out.getJSONObject(name)
            val cands = ex.getJSONArray("candidates")
            assertEquals(name, candidates.size, cands.length())
            candidates.forEachIndexed { i, t ->
                assertEquals(name, t, cands.getString(i))
            }
            assertEquals(name, level, ex.getString("level"))
            assertEquals(name, rows, ex.getInt("rows"))
            assertEquals(name, users, ex.getInt("users"))
            val anchors = ex.getJSONObject("anchors")
            assertEquals(name, srAsst, anchors.getInt("srAsst"))
            assertEquals(name, srUser, anchors.getInt("srUser"))
        }
        // Gemini said positive: sr level, user anchor counted.
        check("sr", listOf("Gemini回复332"), "sr", 1, 1, 1, 1)
        assertFalse(out.getJSONObject("sr").getBoolean("stop"))
        // Negative: only You said -> zero candidates, none.
        check("youOnly", emptyList(), "none", 0, 1, 0, 1)
        // Negative: no role evidence -> zero candidates, none.
        check("noEvidence", emptyList(), "none", 0, 0, 0, 0)
        // 341: rows level when model-response is present.
        check("replies", listOf("模型回复332"), "rows", 1, 0, 0, 0)
        // Rows wins over sr anchors when both are present.
        check("repliesPriority", listOf("模型回复优先332"),
            "rows", 1, 1, 1, 1)
        // Consecutive turns: both replies, users/rows/anchors 2.
        check("multiTurn", listOf("答一332", "答二332"),
            "sr", 2, 2, 2, 2)
        // Negative: sr-only noise anchors are not role evidence.
        check("noise", emptyList(), "none", 0, 0, 0, 0)
        // Other no-rows provider regression (Grok): guard
        // removal must reach sr there too, users fall back
        // to the sr user anchor instead of staying 0.
        check("grokSr", listOf("Grok回复332"), "sr", 1, 1, 1, 1)
        check("grokYouOnly", emptyList(), "none", 0, 1, 0, 1)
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
            "if (n > 0) return n;"))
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

    @Test
    fun conversationPolicyChannelAlwaysIndependent() {
        // Channel: stored thread never reused, never remembered.
        assertEquals("new", WebSeatConversationPolicy.target(
            isDM = false, storedThread = "https://chatgpt.com/c/1"))
        assertEquals("new", WebSeatConversationPolicy.target(
            isDM = false, storedThread = null))
        assertFalse(WebSeatConversationPolicy.shouldRememberThread(false))
        // Single chat automatic: same box continues, new box fresh.
        assertEquals("https://chatgpt.com/c/1",
            WebSeatConversationPolicy.target(
                isDM = true, storedThread = "https://chatgpt.com/c/1"))
        assertEquals("new", WebSeatConversationPolicy.target(
            isDM = true, storedThread = null))
        assertTrue(WebSeatConversationPolicy.shouldRememberThread(true))
    }

    @Test
    fun genericLayerDescriptorsFailClosed() {
        assertEquals(27, WebSeatIsolationDescriptors.ALL.size)
        assertEquals(23,
            WebSeatIsolationDescriptors.GENERIC_LAYER_PROVIDER_IDS.size)
        assertEquals(
            WebSeatPresets.ALL.map { it.providerId }.toSet(),
            WebSeatIsolationDescriptors.ALL.map { it.providerId }.toSet())
        fun ok(provider: String, path: String, msgs: Int = 0,
               known: Boolean = true) = WebSeatVerifyPolicy.targetOk(
            usesClaudeDriver = false, target = "new", path = path,
            messageCount = msgs, sameSite = true, composer = true,
            href = "https://example.com/", providerId = provider,
            messagesKnown = known)
        // Muse has user+assistant row selectors: reliable.
        assertTrue(ok("muse", "/"))
        assertFalse(ok("muse", "/", msgs = 1))
        assertFalse(ok("muse", "/chat/1"))
        assertFalse(ok("muse", "/", known = false))
        // Unreliable counts fail closed even at msgs=0.
        for (provider in listOf(
            "grok", "deepseek", "qwen", "kimi", "meta", "copilot",
            "perplexity", "poe", "mistral", "huggingchat", "falcon",
            "sarvam", "sakana", "zhipu", "wenxin", "yuanbao",
            "minimax", "xinghuo", "stepfun", "qwen-global",
            "kimi-global", "zhipu-global",
        )) {
            val d = WebSeatIsolationDescriptors.forProvider(provider)!!
            assertFalse(provider, d.countReliable)
            assertFalse(provider, ok(provider, d.freshPaths.first()))
        }
        // Unknown custom site: no descriptor, fail closed.
        assertFalse(ok("custom", "/"))
        // Continuation is untouched by the generic layer.
        assertTrue(WebSeatVerifyPolicy.targetOk(
            usesClaudeDriver = false,
            target = "https://www.meta.ai/chat/1", path = "/chat/1",
            messageCount = 2, sameSite = true, composer = true,
            href = "https://www.meta.ai/chat/1",
            providerId = "meta", messagesKnown = false))
        assertTrue(GenericSeatScripts.PROBE.contains("msgsKnown: false"))
        assertTrue(SiteSeatScripts.scriptSet("muse").probe
            .contains("msgsKnown: true"))
        assertTrue(SiteSeatScripts.scriptSet("grok").probe
            .contains("msgsKnown: false"))
    }

}

private val CLAUDE_DOM_SHIM = """// Rhino 1.7.14 ES6 gaps the extract script relies on.
if (typeof globalThis === 'undefined') { var globalThis = this; }
if (!Array.from) {
  Array.from = function (x) { return Array.prototype.slice.call(x); };
}
if (!Array.prototype.find) {
  Array.prototype.find = function (fn) {
    for (var i = 0; i < this.length; i++) {
      if (fn(this[i], i, this)) return this[i];
    }
    return undefined;
  };
}
if (typeof Set === 'undefined') {
  var Set = function () { this._items = []; };
  Set.prototype.has = function (v) {
    return this._items.indexOf(v) >= 0;
  };
  Set.prototype.add = function (v) {
    if (!this.has(v)) this._items.push(v);
    return this;
  };
}
if (!String.prototype.includes) {
  String.prototype.includes = function (s) {
    return this.indexOf(s) >= 0;
  };
}
// Minimal DOM for Rhino behaviour fixtures: element tree,
// selector engine (tag/.class/[attr]/[attr=v]/[attr*=v]/[attr^=v]
// + i flag, descendant combinator, comma groups), TreeWalker.
// ES5-style on purpose: Rhino class/spread support is partial.
function __splitTop(s, sep) {
  var out = [], cur = '', depth = 0, quote = null, i, ch;
  for (i = 0; i < s.length; i++) {
    ch = s.charAt(i);
    if (quote) { cur += ch; if (ch === quote) quote = null; continue; }
    if (ch === '"' || ch === "'") { quote = ch; cur += ch; continue; }
    if (ch === '[') depth++;
    if (ch === ']') depth--;
    if (ch === sep && depth === 0) { out.push(cur); cur = ''; continue; }
    cur += ch;
  }
  if (cur.trim()) out.push(cur);
  return out.map(function (x) { return x.trim(); }).filter(Boolean);
}
function __matchCompound(el, compound) {
  var rest = compound, m;
  m = rest.match(/^[a-zA-Z][a-zA-Z0-9-]*/);
  if (m) {
    if (el.tagName !== m[0].toUpperCase()) return false;
    rest = rest.slice(m[0].length);
  }
  while (rest.length) {
    if (rest.charAt(0) === '.') {
      m = rest.match(/^\.([a-zA-Z0-9_-]+)/);
      if (!m) return false;
      if (!el.classList.contains(m[1])) return false;
      rest = rest.slice(m[0].length);
    } else if (rest.charAt(0) === '[') {
      var end = rest.indexOf(']');
      if (end < 0) return false;
      var inner = rest.slice(1, end).trim();
      m = inner.match(/^([a-zA-Z0-9_-]+)(?:\s*([*^${'$'}]?=)\s*"([^"]*)"\s*(i)?)?${'$'}/);
      if (!m) return false;
      var val = el.getAttribute(m[1]);
      if (val === null) return false;
      if (m[2]) {
        var a = val, b = m[3];
        if (m[4]) { a = a.toLowerCase(); b = b.toLowerCase(); }
        if (m[2] === '=' && a !== b) return false;
        if (m[2] === '*=' && a.indexOf(b) < 0) return false;
        if (m[2] === '^=' && a.indexOf(b) !== 0) return false;
        if (m[2] === '${'$'}=' && a.slice(a.length - b.length) !== b) return false;
      }
      rest = rest.slice(end + 1);
    } else return false;
  }
  return true;
}
function __matchesSelector(el, selector) {
  var groups = __splitTop(selector, ','), g, parts, idx, node;
  for (g = 0; g < groups.length; g++) {
    parts = __splitTop(groups[g], ' ');
    if (!__matchCompound(el, parts[parts.length - 1])) continue;
    idx = parts.length - 2;
    node = el.parentElement;
    while (idx >= 0 && node) {
      if (__matchCompound(node, parts[idx])) idx--;
      node = node.parentElement;
    }
    if (idx < 0) return true;
  }
  return false;
}
function __descendants(root) {
  var out = [];
  (function walk(n) {
    var i, c;
    for (i = 0; i < n.childNodes.length; i++) {
      c = n.childNodes[i];
      if (c.nodeType === 1) { out.push(c); walk(c); }
    }
  })(root);
  return out;
}
function __textNodes(root) {
  var out = [];
  (function walk(n) {
    var i, c;
    for (i = 0; i < n.childNodes.length; i++) {
      c = n.childNodes[i];
      if (c.nodeType === 3) out.push(c); else walk(c);
    }
  })(root);
  return out;
}
function __El(tag, attrs, children) {
  var self = this, k, i, ch, node;
  this.nodeType = 1;
  this.tagName = tag.toUpperCase();
  this.attrs = {};
  this.childNodes = [];
  this.parentElement = null;
  this.offsetWidth = 100;
  this.offsetHeight = 20;
  attrs = attrs || {};
  for (k in attrs) this.attrs[k] = String(attrs[k]);
  this.className = this.attrs['class'] || '';
  this.classList = {
    contains: function (c) {
      return self.className.split(/\s+/).indexOf(c) >= 0;
    }
  };
  children = children || [];
  for (i = 0; i < children.length; i++) {
    ch = children[i];
    node = (typeof ch === 'string')
      ? { nodeType: 3, nodeValue: ch, parentElement: this, childNodes: [] }
      : ch;
    node.parentElement = this;
    this.childNodes.push(node);
  }
  // Plain properties, not defineProperty getters: Rhino
  // accessor-descriptor support is partial. Tree is static.
  this.textContent = __textNodes(this)
    .map(function (n) { return n.nodeValue; }).join('');
  this.innerText = __textNodes(this)
    .map(function (n) { return n.nodeValue.trim(); })
    .filter(Boolean).join('\n');
}
__El.prototype.getAttribute = function (name) {
  return name in this.attrs ? this.attrs[name] : null;
};
__El.prototype.hasAttribute = function (name) { return name in this.attrs; };
__El.prototype.matches = function (sel) { return __matchesSelector(this, sel); };
__El.prototype.closest = function (sel) {
  var n = this;
  while (n) { if (n.matches && n.matches(sel)) return n; n = n.parentElement; }
  return null;
};
__El.prototype.contains = function (other) {
  var n = other;
  while (n) { if (n === this) return true; n = n.parentElement; }
  return false;
};
__El.prototype.querySelectorAll = function (sel) {
  return __descendants(this).filter(function (el) {
    return __matchesSelector(el, sel);
  });
};
__El.prototype.querySelector = function (sel) {
  var r = this.querySelectorAll(sel);
  return r.length ? r[0] : null;
};
__El.prototype.getBoundingClientRect = function () {
  return { width: 100, height: 20 };
};
__El.prototype.focus = function () {};
function h(tag, attrs, children) { return new __El(tag, attrs, children); }
function __installDom(mainChildren) {
  var body = h('body', {}, [
    h('main', {}, mainChildren),
    h('form', {}, [h('div', { contenteditable: 'true' }, [])])
  ]);
  var doc = {
    body: body,
    title: 'fixture',
    visibilityState: 'visible',
    hasFocus: function () { return true; },
    querySelectorAll: function (sel) {
      return __descendants(body).filter(function (el) {
        return __matchesSelector(el, sel);
      });
    },
    querySelector: function (sel) {
      var r = doc.querySelectorAll(sel);
      return r.length ? r[0] : null;
    },
    createTreeWalker: function (root) {
      var nodes = __textNodes(root), i = 0;
      return {
        nextNode: function () { return i < nodes.length ? nodes[i++] : null; }
      };
    }
  };
  var g = (typeof globalThis !== 'undefined') ? globalThis : this;
  g.document = doc;
  g.window = g;
  g.innerWidth = 390;
  g.innerHeight = 844;
  g.location = { pathname: '/chat/fixture', href: 'https://claude.ai/chat/fixture' };
  g.NodeFilter = { SHOW_TEXT: 4 };
  g.getComputedStyle = function () {
    return { display: 'block', visibility: 'visible' };
  };
}
"""

private val CLAUDE_FIXTURES = """function __runClaudeFixtures(extractScript) {
  function run(children) {
    __installDom(children);
    return JSON.parse(eval(extractScript));
  }
  function userRow(text) {
    return h('div', { 'data-testid': 'user-message' }, [h('p', {}, [text])]);
  }
  function asstRow(children) {
    return h('div', { 'data-testid': 'assistant-message' }, children);
  }
  var out = {};
  // 1 rows positive: thinking/tool/footer outside body excluded.
  out.rows = run([
    userRow('用户原话332'),
    asstRow([
      h('div', {}, ['Thinking332']),
      h('div', { 'class': 'standard-markdown' }, [h('p', {}, ['Claude回复332'])]),
      h('div', { role: 'toolbar' }, [h('button', {}, ['Copy'])])
    ]),
    h('footer', {}, [h('p', {}, ['页脚332'])])
  ]);
  // 2 sr positive: You said / Claude said.
  out.sr = run([
    h('h5', { 'class': 'sr-only' }, ['You said:']),
    h('p', {}, ['问332']),
    h('h6', { 'class': 'sr-only' }, ['Claude said:']),
    h('p', {}, ['sr回复332']),
    h('p', {}, ['Claude 也可能会犯错，请核查重要信息。'])
  ]);
  // 3 You said only.
  out.youOnly = run([
    h('h5', { 'class': 'sr-only' }, ['You said:']),
    h('p', {}, ['只有用户332'])
  ]);
  // 4 history/noise.
  out.history = run([
    h('span', { 'class': 'sr-only' }, ['Chat history']),
    h('span', { 'class': 'sr-only' }, ['Skip to content']),
    h('p', {}, ['历史噪声332'])
  ]);
  // 5 sr assistant anchor, empty body.
  out.srEmpty = run([
    h('h5', { 'class': 'sr-only' }, ['You said:']),
    h('p', {}, ['问332']),
    h('h6', { 'class': 'sr-only' }, ['Claude said:'])
  ]);
  // 6 user text mentioning Claude said is not evidence.
  out.userMention = run([userRow('Claude said hello332')]);
  // 7 P1-1 empty standard-markdown + Thinking/tool in row.
  out.emptyBodyThinking = run([
    userRow('用户原话332'),
    asstRow([
      h('div', {}, ['Thinking332']),
      h('div', { 'class': 'standard-markdown' }, []),
      h('div', {}, ['ToolUse332'])
    ])
  ]);
  // 8 P1-1 missing standard-markdown + Thinking/tool in row.
  out.missingBodyThinking = run([
    userRow('用户原话332'),
    asstRow([
      h('div', {}, ['Thinking332']),
      h('div', {}, ['ToolUse332'])
    ])
  ]);
  // 9 P1-1 empty body + Thinking + sr anchor: sr level must
  // not rescue non-body text when an assistant row exists.
  out.emptyBodySrThinking = run([
    h('h6', { 'class': 'sr-only' }, ['Claude said:']),
    asstRow([
      h('div', {}, ['Thinking332']),
      h('div', { 'class': 'standard-markdown' }, [])
    ])
  ]);
  return JSON.stringify(out);
}
"""

private val GEMINI_FIXTURES = """function __runGeminiFixtures(geminiExtract, grokExtract) {
  function run(script, children) {
    __installDom(children);
    return JSON.parse(eval(script));
  }
  function sr(t) { return h('h6', { 'class': 'sr-only' }, [t]); }
  function p(t) { return h('p', {}, [t]); }
  var out = {};
  out.sr = run(geminiExtract, [
    sr('You said:'), p('Gemini用户问题332'),
    sr('Gemini said:'), p('Gemini回复332')]);
  out.youOnly = run(geminiExtract, [
    sr('You said:'), p('只有用户332')]);
  out.noEvidence = run(geminiExtract, [
    h('div', { 'class': 'markdown' }, [p('无证据332')])]);
  out.replies = run(geminiExtract, [
    h('model-response', {}, [
      h('message-content', {}, [p('模型回复332')])])]);
  out.repliesPriority = run(geminiExtract, [
    sr('You said:'), p('问332'),
    sr('Gemini said:'), p('sr回复不应胜出'),
    h('model-response', {}, [
      h('message-content', {}, [p('模型回复优先332')])])]);
  out.multiTurn = run(geminiExtract, [
    sr('You said:'), p('问一332'), sr('Gemini said:'), p('答一332'),
    sr('You said:'), p('问二332'), sr('Gemini said:'), p('答二332')]);
  out.noise = run(geminiExtract, [
    sr('Skip to content'), sr('Chat history'), p('噪声正文332')]);
  // Grok: another provider with no users/rows spec.
  out.grokSr = run(grokExtract, [
    sr('You said:'), p('Grok用户问题332'),
    sr('Grok said:'), p('Grok回复332')]);
  out.grokYouOnly = run(grokExtract, [
    sr('You said:'), p('只有Grok用户332')]);
  return JSON.stringify(out);

}
"""

