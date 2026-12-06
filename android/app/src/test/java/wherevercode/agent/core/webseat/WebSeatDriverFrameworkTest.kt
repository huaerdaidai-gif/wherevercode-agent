package wherevercode.agent.core.webseat

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 网页席位可插拔驱动框架与八站安全边界单测（f916285d / a6cf3cc4）。
 */
class WebSeatDriverFrameworkTest {

    @Test
    fun defaultRegistryContainsAllNineSitesInObserveOnlyMode() {
        val drivers = WebSeatDriverRegistry.DEFAULT.allDrivers()
        assertEquals(9, drivers.size)
        val expectedIds = setOf(
            "claude-web",
            "chatgpt-web",
            "gemini-web",
            "grok-web",
            "doubao-web",
            "deepseek-web",
            "qianwen-web",
            "kimi-web",
            "trae-web",
        )
        assertEquals(expectedIds, drivers.map { it.site.driverId }.toSet())
        assertEquals(expectedIds, WebSeatSite.ALL.map { it.driverId }.toSet())
        drivers.forEach { driver ->
            assertEquals(DriverGate.OBSERVE_ONLY, driver.capabilities.defaultGate)
            assertFalse(driver.capabilities.canPromoteToReady)
        }
        val gemini = WebSeatDriverRegistry.DEFAULT.driverFor("gemini-web")
        assertNotNull(gemini)
        assertTrue(gemini!!.capabilities.requiresExternalGoogleOAuth)

        val trae = WebSeatDriverRegistry.DEFAULT.driverFor("trae-web")
        assertNotNull(trae)
        assertEquals("TRAE", trae!!.site.shortName)
        assertEquals("https://work.trae.ai/", trae.site.homeUrl)
        assertEquals("https://www.trae.ai/login", trae.site.loginUrl)
        assertEquals("https://work.trae.ai", trae.site.officialOrigin)
        assertTrue(trae.capabilities.requiresExternalGoogleOAuth)
        assertFalse(trae.capabilities.verifiedSend)
        assertFalse(trae.capabilities.verifiedExtract)
        assertFalse(trae.capabilities.verifiedCompletion)
        assertFalse(trae.capabilities.canPromoteToReady)
    }

    @Test
    fun registrySupportsPluggableCustomDrivers() {
        val registry = WebSeatDriverRegistry(emptyList())
        val customSite = WebSeatSite(
            driverId = "custom-web",
            shortName = "Custom",
            displayName = "Custom（网页版）",
            homeUrl = "https://chat.example.com/",
            mentionHandles = listOf("@Custom", "@custom-web"),
            platformAgentId = "custom-web",
            officialOrigin = "https://chat.example.com",
        )
        val customDriver = ObserveOnlyWebDriver(
            site = customSite,
            siteId = SiteId.CHATGPT,
            allowedHosts = setOf("chat.example.com"),
        )
        registry.register(customDriver)
        assertEquals(customDriver, registry.driverFor("custom-web"))
        assertNull(customDriver.insertScript("hello"))
        assertNull(customDriver.sendScript())
        registry.unregister("custom-web")
        assertNull(registry.driverFor("custom-web"))
    }

    @Test
    fun safeUrlStripsQueryFragmentAndUserinfo() {
        assertEquals(
            "https://chatgpt.com/c/abc",
            SafeUrl.sanitize("https://user:secret@chatgpt.com/c/abc?token=wco_123&code=xyz#access_token=999"),
        )
        assertEquals(
            "https://claude.ai/",
            SafeUrl.sanitize("https://claude.ai?state=secret"),
        )
        assertEquals("", SafeUrl.sanitize(""))
        assertEquals("<invalid-url>", SafeUrl.sanitize("not a url :// :::"))
    }

    @Test
    fun originPolicyEnforcesHttpsAllowlistAndDetectsGoogleOAuth() {
        val allowed = setOf("claude.ai", "claude.com")
        assertTrue(SiteOriginPolicy.isAllowedOrigin("https://claude.ai/new", allowed))
        assertTrue(SiteOriginPolicy.isAllowedOrigin("https://sub.claude.ai/chat/1", allowed))
        assertFalse(SiteOriginPolicy.isAllowedOrigin("http://claude.ai/new", allowed))
        assertFalse(SiteOriginPolicy.isAllowedOrigin("https://evil-claude.ai/new", allowed))
        assertFalse(SiteOriginPolicy.isAllowedOrigin("javascript:alert(1)", allowed))

        assertTrue(SiteOriginPolicy.isExternalGoogleOAuthUrl("https://accounts.google.com/o/oauth2/v2/auth?client_id=1"))
        assertTrue(SiteOriginPolicy.isExternalGoogleOAuthUrl("https://consent.google.com/ml"))
        assertFalse(SiteOriginPolicy.isExternalGoogleOAuthUrl("https://gemini.google.com/app"))
    }

    private fun testSendDriver(
        verifiedSend: Boolean,
        verifiedExtract: Boolean,
        verifiedCompletion: Boolean,
    ): WebSeatDriver = object : WebSeatDriver {
        override val site: WebSeatSite = WebSeatSite.CLAUDE
        override val capabilities: WebSeatDriverCapabilities = WebSeatDriverCapabilities(
            siteId = SiteId.CLAUDE,
            driverId = site.driverId,
            allowedHosts = setOf("claude.ai", "claude.com"),
            officialOrigin = site.officialOrigin,
            defaultGate = DriverGate.OBSERVE_ONLY,
            verifiedSend = verifiedSend,
            verifiedExtract = verifiedExtract,
            verifiedCompletion = verifiedCompletion,
        )

        override fun probeScript(): String = ClaudeSeatScripts.PROBE
        override fun healthScript(): String = ClaudeSeatScripts.HEALTH
        override fun navTokenScript(stamp: String): String = ClaudeSeatScripts.navToken(stamp)
        override fun insertScript(question: String): String = ClaudeSeatScripts.insert(question)
        override fun sendScript(): String = ClaudeSeatScripts.SEND
    }

    @Test
    fun sendGuardEnforcesAllSafetyConditionsAndSubmissionUnknownLock() {
        val verifiedDriver = testSendDriver(
            verifiedSend = true,
            verifiedExtract = true,
            verifiedCompletion = true,
        )
        val claudeDriver = ClaudeWebDriver()
        val baseSeat = WebSeatRecord(
            seatId = "claude-web-0001",
            driverId = "claude-web",
            displayName = "Claude（网页版）",
            platformAgentId = "claude-web",
            enabled = true,
            driverGate = DriverGate.READY,
            killSwitch = false,
            manualHandoff = false,
            consentGrantId = "grant-1234",
            consentScope = WebSeatConsentScope.ALLOW_SEND,
        )

        // Verified driver with READY + ALLOW_SEND is allowed
        assertTrue(WebSeatSendGuard.evaluate(baseSeat, verifiedDriver, "t1") is SendGuardDecision.Allowed)

        // Claude driver currently has all three verified flags false, so READY + ALLOW_SEND must be rejected
        assertFalse(claudeDriver.capabilities.verifiedSend)
        assertFalse(claudeDriver.capabilities.verifiedExtract)
        assertFalse(claudeDriver.capabilities.verifiedCompletion)
        assertFalse(claudeDriver.capabilities.canPromoteToReady)
        val claudeBlocked = WebSeatSendGuard.evaluate(baseSeat, claudeDriver, "t1")
        assertTrue(claudeBlocked is SendGuardDecision.Blocked)
        assertEquals(DriverErrorCode.UNSUPPORTED_HOST, (claudeBlocked as SendGuardDecision.Blocked).code)

        // Default observe_only must block auto-send
        val observeSeat = baseSeat.copy(driverGate = DriverGate.OBSERVE_ONLY)
        assertTrue(WebSeatSendGuard.evaluate(observeSeat, verifiedDriver, "t1") is SendGuardDecision.Blocked)

        // Kill switch blocks
        val killedSeat = baseSeat.copy(killSwitch = true)
        assertTrue(WebSeatSendGuard.evaluate(killedSeat, verifiedDriver, "t1") is SendGuardDecision.Blocked)

        // Manual handoff blocks
        val handoffSeat = baseSeat.copy(manualHandoff = true)
        assertTrue(WebSeatSendGuard.evaluate(handoffSeat, verifiedDriver, "t1") is SendGuardDecision.Blocked)

        // Observe-only consent blocks
        val observeConsentSeat = baseSeat.copy(consentScope = WebSeatConsentScope.OBSERVE_ONLY)
        assertTrue(WebSeatSendGuard.evaluate(observeConsentSeat, verifiedDriver, "t1") is SendGuardDecision.Blocked)

        // SUBMISSION_UNKNOWN lock blocks that specific thread even when enabled, ready & verified
        val lockedSeat = baseSeat.copy(submissionUnknownThreads = listOf("t1"))
        val blocked = WebSeatSendGuard.evaluate(lockedSeat, verifiedDriver, "t1")
        assertTrue(blocked is SendGuardDecision.Blocked)
        assertEquals(DriverErrorCode.SUBMISSION_UNKNOWN, (blocked as SendGuardDecision.Blocked).code)
        // Other unrelated thread is not locked
        assertTrue(WebSeatSendGuard.evaluate(lockedSeat, verifiedDriver, "t2") is SendGuardDecision.Allowed)

        // Unverified observe-only driver blocks even if record were flipped to READY
        val deepseekDriver = WebSeatDriverRegistry.DEFAULT.driverFor("deepseek-web")
        assertTrue(WebSeatSendGuard.evaluate(baseSeat.copy(driverId = "deepseek-web"), deepseekDriver, "t1") is SendGuardDecision.Blocked)
    }

    @Test
    fun sendGuardRejectsConsentedButUnverifiedDrivers() {
        val consentedReadySeat = WebSeatRecord(
            seatId = "seat-ready-0001",
            driverId = "claude-web",
            displayName = "Claude（网页版）",
            platformAgentId = "claude-web",
            enabled = true,
            driverGate = DriverGate.READY,
            killSwitch = false,
            manualHandoff = false,
            consentGrantId = "grant-consented",
            consentScope = WebSeatConsentScope.ALLOW_SEND,
        )

        // All 8 default drivers are unverified and must be rejected even when READY + ALLOW_SEND
        WebSeatDriverRegistry.DEFAULT.allDrivers().forEach { driver ->
            val decision = WebSeatSendGuard.evaluate(
                consentedReadySeat.copy(driverId = driver.site.driverId),
                driver,
                "t-default",
            )
            assertTrue(
                "Expected default unverified driver ${driver.site.driverId} to be blocked",
                decision is SendGuardDecision.Blocked,
            )
            assertEquals(DriverErrorCode.UNSUPPORTED_HOST, (decision as SendGuardDecision.Blocked).code)
        }

        // Missing any one of verifiedSend / verifiedExtract / verifiedCompletion must block even with scripts present
        val partialCases = listOf(
            testSendDriver(verifiedSend = false, verifiedExtract = true, verifiedCompletion = true),
            testSendDriver(verifiedSend = true, verifiedExtract = false, verifiedCompletion = true),
            testSendDriver(verifiedSend = true, verifiedExtract = true, verifiedCompletion = false),
            testSendDriver(verifiedSend = false, verifiedExtract = false, verifiedCompletion = false),
        )
        partialCases.forEach { driver ->
            assertFalse(driver.capabilities.canPromoteToReady)
            val decision = WebSeatSendGuard.evaluate(consentedReadySeat, driver, "t-partial")
            assertTrue(decision is SendGuardDecision.Blocked)
            assertEquals(DriverErrorCode.UNSUPPORTED_HOST, (decision as SendGuardDecision.Blocked).code)
        }

        // Only when all three verified flags are true is auto-send allowed
        val fullyVerified = testSendDriver(
            verifiedSend = true,
            verifiedExtract = true,
            verifiedCompletion = true,
        )
        assertTrue(fullyVerified.capabilities.canPromoteToReady)
        assertTrue(WebSeatSendGuard.evaluate(consentedReadySeat, fullyVerified, "t-ok") is SendGuardDecision.Allowed)
    }

    @Test
    fun recordJsonRoundTripAndLegacyBackwardsCompatibility() {
        val legacyJson = JSONObject().apply {
            put("seatId", "claude-web-old")
            put("driverId", "claude-web")
            put("displayName", "Claude（网页版）")
            put("platformAgentId", "claude-web")
            put("enabled", true)
        }
        val parsedLegacy = WebSeatRecord.fromJson(legacyJson)
        assertEquals(DriverGate.OBSERVE_ONLY, parsedLegacy.driverGate)
        assertFalse(parsedLegacy.killSwitch)
        assertFalse(parsedLegacy.manualHandoff)
        assertEquals(WebSeatConsentScope.OBSERVE_ONLY, parsedLegacy.consentScope)
        assertTrue(parsedLegacy.submissionUnknownThreads.isEmpty())

        val rich = parsedLegacy.copy(
            driverGate = DriverGate.READY,
            killSwitch = true,
            manualHandoff = true,
            consentGrantId = "grant-abcd",
            consentScope = WebSeatConsentScope.ALLOW_SEND,
            submissionUnknownThreads = listOf("thread-9"),
        )
        val roundTrip = WebSeatRecord.fromJson(rich.toJson())
        assertEquals(rich, roundTrip)
    }

    @Test
    fun baselineOptInNoticeContainsRequiredDisclosures() {
        val notice = WebSeatConsent.baselineNotice(WebSeatSite.GEMINI)
        assertTrue(notice.contains("https://gemini.google.com"))
        assertTrue(notice.contains("密码"))
        assertTrue(notice.contains("Cookie"))
        assertTrue(notice.contains("Google"))
        assertTrue(notice.contains("人工接管"))
    }

    @Test
    fun traeDriverEnforcesOriginAllowlistLoginClassificationAndObserveOnlyGuard() {
        val trae = TraeWebDriver()
        assertEquals(SiteId.TRAE, trae.capabilities.siteId)
        assertEquals(DriverGate.OBSERVE_ONLY, trae.capabilities.defaultGate)
        assertFalse(trae.capabilities.canPromoteToReady)

        // Official origins allowed (global + CN mirrors); untrusted / non-HTTPS rejected
        assertTrue(trae.isUrlAllowed("https://work.trae.ai/"))
        assertTrue(trae.isUrlAllowed("https://www.trae.ai/login"))
        assertTrue(trae.isUrlAllowed("https://work.trae.cn/"))
        assertTrue(trae.isUrlAllowed("https://www.trae.cn/login"))
        assertFalse(trae.isUrlAllowed("http://work.trae.ai/"))
        assertFalse(trae.isUrlAllowed("https://evil-trae.ai/"))

        // Login state classification
        assertEquals(
            LoginStateKind.LOGIN_REQUIRED,
            trae.classifyLoginState("https://www.trae.ai/login", composerPresent = false),
        )
        assertEquals(
            LoginStateKind.LOGIN_REQUIRED,
            trae.classifyLoginState("https://work.trae.ai/login", composerPresent = true),
        )
        assertEquals(
            LoginStateKind.RESTRICTED,
            trae.classifyLoginState("https://www.trae.cn/login", composerPresent = false, bodyHint = "抱歉，您当前区域不支持访问"),
        )
        assertEquals(
            LoginStateKind.CHALLENGE,
            trae.classifyLoginState("https://accounts.google.com/o/oauth2/v2/auth", composerPresent = false),
        )
        assertEquals(
            LoginStateKind.AUTHENTICATED,
            trae.classifyLoginState("https://work.trae.ai/project/1", composerPresent = true),
        )
        assertEquals(
            LoginStateKind.UNKNOWN,
            trae.classifyLoginState("https://work.trae.ai/", composerPresent = false),
        )

        // Message read/write scripts are implemented, but unverified guard still blocks auto-send
        assertNotNull(trae.insertScript("你好 TRAE"))
        assertNotNull(trae.sendScript())
        assertNotNull(trae.confirmScript())
        assertNotNull(trae.extractLastScript())

        val readyTraeSeat = WebSeatRecord(
            seatId = "trae-web-0001",
            driverId = "trae-web",
            displayName = "TRAE（网页版）",
            platformAgentId = "trae-web",
            enabled = true,
            driverGate = DriverGate.READY,
            killSwitch = false,
            manualHandoff = false,
            consentGrantId = "grant-trae",
            consentScope = WebSeatConsentScope.ALLOW_SEND,
        )
        val unverifiedDecision = WebSeatSendGuard.evaluate(readyTraeSeat, trae, "t-trae")
        assertTrue(unverifiedDecision is SendGuardDecision.Blocked)
        assertEquals(DriverErrorCode.UNSUPPORTED_HOST, (unverifiedDecision as SendGuardDecision.Blocked).code)

        // Pluggable replacement: once a verified TraeWebDriver instance is registered, SendGuard allows sending
        val verifiedTrae = TraeWebDriver(
            verifiedSend = true,
            verifiedExtract = true,
            verifiedCompletion = true,
        )
        assertTrue(verifiedTrae.capabilities.canPromoteToReady)
        assertTrue(WebSeatSendGuard.evaluate(readyTraeSeat, verifiedTrae, "t-trae") is SendGuardDecision.Allowed)

        // Trigger gate recognizes @TRAE（网页版） / @trae-web
        assertTrue(
            WebSeatGate.shouldRespond(
                senderId = "app",
                ownerAgentId = "app",
                seatAgentId = "trae-web",
                text = "@TRAE（网页版）请帮我看看这个问题",
                threadRoot = null,
                isDM = false,
                handles = WebSeatSite.TRAE.mentionHandles,
                otherHandles = WebSeatSite.TRAE.otherHandles(),
            ),
        )
    }
}
