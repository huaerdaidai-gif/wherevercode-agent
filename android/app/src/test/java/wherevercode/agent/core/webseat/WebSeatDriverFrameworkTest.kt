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
    fun defaultRegistryContainsAllEightSitesInObserveOnlyMode() {
        val drivers = WebSeatDriverRegistry.DEFAULT.allDrivers()
        assertEquals(8, drivers.size)
        val expectedIds = setOf(
            "claude-web",
            "chatgpt-web",
            "gemini-web",
            "grok-web",
            "doubao-web",
            "deepseek-web",
            "qianwen-web",
            "kimi-web",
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

    @Test
    fun sendGuardEnforcesAllSafetyConditionsAndSubmissionUnknownLock() {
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

        assertTrue(WebSeatSendGuard.evaluate(baseSeat, claudeDriver, "t1") is SendGuardDecision.Allowed)

        // Default observe_only must block auto-send
        val observeSeat = baseSeat.copy(driverGate = DriverGate.OBSERVE_ONLY)
        assertTrue(WebSeatSendGuard.evaluate(observeSeat, claudeDriver, "t1") is SendGuardDecision.Blocked)

        // Kill switch blocks
        val killedSeat = baseSeat.copy(killSwitch = true)
        assertTrue(WebSeatSendGuard.evaluate(killedSeat, claudeDriver, "t1") is SendGuardDecision.Blocked)

        // Manual handoff blocks
        val handoffSeat = baseSeat.copy(manualHandoff = true)
        assertTrue(WebSeatSendGuard.evaluate(handoffSeat, claudeDriver, "t1") is SendGuardDecision.Blocked)

        // Observe-only consent blocks
        val observeConsentSeat = baseSeat.copy(consentScope = WebSeatConsentScope.OBSERVE_ONLY)
        assertTrue(WebSeatSendGuard.evaluate(observeConsentSeat, claudeDriver, "t1") is SendGuardDecision.Blocked)

        // SUBMISSION_UNKNOWN lock blocks that specific thread even when enabled & ready
        val lockedSeat = baseSeat.copy(submissionUnknownThreads = listOf("t1"))
        val blocked = WebSeatSendGuard.evaluate(lockedSeat, claudeDriver, "t1")
        assertTrue(blocked is SendGuardDecision.Blocked)
        assertEquals(DriverErrorCode.SUBMISSION_UNKNOWN, (blocked as SendGuardDecision.Blocked).code)
        // Other unrelated thread is not locked
        assertTrue(WebSeatSendGuard.evaluate(lockedSeat, claudeDriver, "t2") is SendGuardDecision.Allowed)

        // Unverified observe-only driver blocks even if record were flipped to READY
        val deepseekDriver = WebSeatDriverRegistry.DEFAULT.driverFor("deepseek-web")
        assertTrue(WebSeatSendGuard.evaluate(baseSeat.copy(driverId = "deepseek-web"), deepseekDriver, "t1") is SendGuardDecision.Blocked)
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
}
