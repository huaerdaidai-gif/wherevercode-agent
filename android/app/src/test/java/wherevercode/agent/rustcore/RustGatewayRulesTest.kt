package wherevercode.agent.rustcore

import com.wherevercode.bindings.GatewayAction
import com.wherevercode.bindings.GatewayDecision
import com.wherevercode.bindings.GatewayUserRule
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test
import wherevercode.agent.core.gateway.GatewayCustomRule
import wherevercode.agent.core.gateway.GatewayRuleAction
import wherevercode.agent.core.gateway.GatewayRuleSettings
import wherevercode.agent.core.gateway.GatewayRules
import wherevercode.agent.core.gateway.GatewayRuleType

/**
 * Minimal decide scope only (chair ruling A): subscription
 * parsing, node selection and health checks are separate tasks.
 * Pins the Android -> Rust gateway wiring mapping and the
 * production entry consumption without loading libwc_bindings.so:
 * a fake judge stands in for CoreHandle with the wc-gateway decide
 * contract (user suffix rules, last-match wins, invalid input
 * rejected). The real handle path is compile-checked by Android
 * CI and covered on the Rust side by wc-bindings tests; on-device
 * loading is NOT_RUN.
 */
class RustGatewayRulesTest {

    /** Faithful stand-in for the core contract, not production logic. */
    private class FakeGatewayJudge : RustGatewayJudge {
        var calls = 0

        override fun decide(
            host: String,
            cnDirect: Boolean,
            foreignNode: Boolean,
            adBlock: Boolean,
            userRules: List<GatewayUserRule>,
        ): GatewayDecision? {
            calls++
            val h = host.trim().lowercase().removeSuffix(".")
            if (h.isEmpty() || h.any { it.isWhitespace() || it == '/' || it == ':' }) return null
            val hit = userRules.asReversed().firstOrNull {
                h == it.suffix || h.endsWith(".${it.suffix}")
            } ?: return GatewayDecision(GatewayAction.DIRECT, null)
            return GatewayDecision(hit.action, "user rule: ${hit.suffix}")
        }
    }

    private fun suffixRule(value: String, action: GatewayRuleAction) =
        GatewayCustomRule(GatewayRuleType.DOMAIN_SUFFIX, value, action)

    @After
    fun resetJudge() {
        RustGatewayRules.judgeOverride = null
    }

    @Test
    fun productionEntryConsumesRustUserRuleVerdict() {
        val fake = FakeGatewayJudge()
        RustGatewayRules.judgeOverride = fake
        val settings = GatewayRuleSettings(
            customRules = listOf(suffixRule("example.com", GatewayRuleAction.REJECT)),
        )
        val hit = GatewayRules.decide("mail.example.com", settings)
        assertEquals(GatewayRuleAction.REJECT, hit.action)
        assertEquals("custom:DOMAIN-SUFFIX,example.com,REJECT", hit.rule)
        assertEquals(1, fake.calls)
        // Suffix boundary: no false match, legacy final NODE stands.
        val miss = GatewayRules.decide("notexample.com", settings)
        assertEquals(GatewayRuleAction.NODE, miss.action)
        assertEquals("final:NODE", miss.rule)
    }

    @Test
    fun productionEntryReturnsRustVerdictNotLegacyAction() {
        // Legacy custom logic would REJECT this host. The judge
        // verdict deliberately differs (DIRECT for the same matched
        // suffix), so a DIRECT result can only come from the
        // production entry consuming the Rust-contract verdict.
        RustGatewayRules.judgeOverride = object : RustGatewayJudge {
            override fun decide(
                host: String,
                cnDirect: Boolean,
                foreignNode: Boolean,
                adBlock: Boolean,
                userRules: List<GatewayUserRule>,
            ): GatewayDecision = GatewayDecision(
                GatewayAction.DIRECT,
                "user rule: example.com",
            )
        }
        val settings = GatewayRuleSettings(
            customRules = listOf(suffixRule("example.com", GatewayRuleAction.REJECT)),
        )
        val hit = GatewayRules.decide("mail.example.com", settings)
        assertEquals(GatewayRuleAction.DIRECT, hit.action)
        assertEquals("custom:DOMAIN-SUFFIX,example.com,DIRECT", hit.rule)
    }

    @Test
    fun productionEntryPreservesFirstMatchOrder() {
        RustGatewayRules.judgeOverride = FakeGatewayJudge()
        val settings = GatewayRuleSettings(
            customRules = listOf(
                suffixRule("example.com", GatewayRuleAction.DIRECT),
                suffixRule("example.com", GatewayRuleAction.REJECT),
            ),
        )
        assertEquals(
            GatewayRuleAction.DIRECT,
            GatewayRules.decide("mail.example.com", settings).action,
        )
    }

    @Test
    fun nonSuffixCustomRulesStayOnLegacyPath() {
        val fake = FakeGatewayJudge()
        RustGatewayRules.judgeOverride = fake
        val settings = GatewayRuleSettings(
            customRules = listOf(
                GatewayCustomRule(
                    GatewayRuleType.DOMAIN_KEYWORD,
                    "tracker",
                    GatewayRuleAction.REJECT,
                ),
            ),
        )
        assertEquals(
            GatewayRuleAction.REJECT,
            GatewayRules.decide("tracker.example.org", settings).action,
        )
        assertEquals(0, fake.calls)
    }

    @Test
    fun coreUnavailableFallsBackToLegacyDecision() {
        RustGatewayRules.judgeOverride = object : RustGatewayJudge {
            override fun decide(
                host: String,
                cnDirect: Boolean,
                foreignNode: Boolean,
                adBlock: Boolean,
                userRules: List<GatewayUserRule>,
            ): GatewayDecision? = throw UnsatisfiedLinkError("libwc_bindings.so not found")
        }
        val settings = GatewayRuleSettings(
            customRules = listOf(suffixRule("example.com", GatewayRuleAction.REJECT)),
        )
        // Legacy custom-rule logic still decides; nothing is
        // silently treated as a core verdict.
        assertEquals(
            GatewayRuleAction.REJECT,
            GatewayRules.decide("mail.example.com", settings).action,
        )
        assertEquals(
            GatewayRuleAction.NODE,
            GatewayRules.decide("unknown.example.org", settings).action,
        )
    }

    @Test
    fun judgeRuntimeExceptionFallsBackToLegacyDecision() {
        RustGatewayRules.judgeOverride = object : RustGatewayJudge {
            override fun decide(
                host: String,
                cnDirect: Boolean,
                foreignNode: Boolean,
                adBlock: Boolean,
                userRules: List<GatewayUserRule>,
            ): GatewayDecision? = throw IllegalStateException("core handle state unavailable")
        }
        val settings = GatewayRuleSettings(
            customRules = listOf(suffixRule("example.com", GatewayRuleAction.REJECT)),
        )
        // Production entry must not let a recoverable runtime
        // failure escape: legacy custom rule and final NODE stand.
        assertEquals(
            GatewayRuleAction.REJECT,
            GatewayRules.decide("mail.example.com", settings).action,
        )
        assertEquals(
            GatewayRuleAction.NODE,
            GatewayRules.decide("unknown.example.org", settings).action,
        )
    }

    @Test
    fun invalidHostFallsBackToLegacyDecision() {
        RustGatewayRules.judgeOverride = FakeGatewayJudge()
        val settings = GatewayRuleSettings(
            customRules = listOf(suffixRule("example.com", GatewayRuleAction.REJECT)),
        )
        val hit = GatewayRules.decide("", settings)
        assertEquals(GatewayRuleAction.NODE, hit.action)
        assertEquals("final:NODE(empty-host)", hit.rule)
    }
}
