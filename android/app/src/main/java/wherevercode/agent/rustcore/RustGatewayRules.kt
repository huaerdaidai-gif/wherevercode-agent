package wherevercode.agent.rustcore

import com.wherevercode.bindings.CoreHandle
import com.wherevercode.bindings.GatewayAction
import com.wherevercode.bindings.GatewayDecision
import com.wherevercode.bindings.GatewayUserRule
import wherevercode.agent.core.gateway.GatewayRuleAction
import wherevercode.agent.core.gateway.GatewayRuleHit
import wherevercode.agent.core.gateway.GatewayRuleSettings
import wherevercode.agent.core.gateway.GatewayRuleType

/**
 * Real gateway-path wiring from the Android shell into the Rust
 * core (`wc-gateway` via `wc-bindings` / [CoreHandle.gatewayDecide]).
 *
 * Scope is the minimal decide contract only: host + rule-set
 * switches + user suffix rules. Subscription parsing, node
 * selection and health checks do not cross this boundary, and no
 * node/subscription data is passed or logged here.
 *
 *
 * New and old paths coexist: [GatewayRules.decide] (the production
 * entry the route policy calls) consumes the Rust verdict only
 * for a user-rule hit when every custom rule is DOMAIN-SUFFIX
 * (the shape the Rust contract expresses). Builtin tables, the
 * fail-closed final NODE, other custom rule types, invalid input,
 * a missing/unloadable native library and binding errors all stay
 * on / fall back to the pre-existing Kotlin logic unchanged.
 */

/**
 * The slice of [CoreHandle] the gateway path needs. Implementations
 * return `null` for input the core rejects and may throw
 * [LinkageError] when the native library cannot load;
 * [RustGatewayRules] turns both into the legacy fallback.
 * Injectable so JVM unit tests can pin the mapping without loading
 * `libwc_bindings.so`.
 */
interface RustGatewayJudge {
    fun decide(
        host: String,
        cnDirect: Boolean,
        foreignNode: Boolean,
        adBlock: Boolean,
        userRules: List<GatewayUserRule>,
    ): GatewayDecision?
}

/** [RustGatewayJudge] backed by one lazily created, reused [CoreHandle]. */
object CoreHandleGatewayJudge : RustGatewayJudge {
    private var handle: CoreHandle? = null

    @Synchronized
    private fun <T> withHandle(block: (CoreHandle) -> T): T {
        val current = handle ?: CoreHandle().also { handle = it }
        return try {
            block(current)
        } catch (e: RuntimeException) {
            // BindingException and any other recoverable runtime
            // failure from the UniFFI/JNI wrapper or handle state
            // must not poison later calls: drop the handle so the
            // next call recreates one, and surface this call as
            // "no core verdict" to the fallback. VM fatal Errors
            // are deliberately not caught here.
            runCatching { current.close() }
            handle = null
            throw e
        }
    }

    override fun decide(
        host: String,
        cnDirect: Boolean,
        foreignNode: Boolean,
        adBlock: Boolean,
        userRules: List<GatewayUserRule>,
    ): GatewayDecision? = try {
        withHandle { it.gatewayDecide(host, cnDirect, foreignNode, adBlock, userRules) }
    } catch (_: RuntimeException) {
        // Recoverable binding/runtime failure: no core verdict,
        // caller falls back to the legacy Kotlin decision.
        null
    }
}

object RustGatewayRules {

    /** Test seam: when set, replaces the native-backed judge. */
    @Volatile
    var judgeOverride: RustGatewayJudge? = null

    private fun judge(): RustGatewayJudge = judgeOverride ?: CoreHandleGatewayJudge

    /**
     * Rust user-rule verdict for [host] under [settings], or `null`
     * for no core verdict (no custom rules, a custom rule type the
     * contract cannot express, no user-rule hit, invalid input,
     * native load failure, binding error) and the caller must run
     * the legacy Kotlin decision unchanged.
     *
     * Kotlin custom rules are first-match in list order while
     * `wc-gateway` user rules are last-match, so rules are passed
     * reversed to preserve the production semantics exactly.
     */
    fun userRuleHit(host: String, settings: GatewayRuleSettings): GatewayRuleHit? {
        val custom = settings.customRules
        if (custom.isEmpty() || custom.any { it.type != GatewayRuleType.DOMAIN_SUFFIX }) {
            return null
        }
        val rules = custom.asReversed().map {
            GatewayUserRule(
                suffix = it.value,
                action = when (it.action) {
                    GatewayRuleAction.DIRECT -> GatewayAction.DIRECT
                    GatewayRuleAction.NODE -> GatewayAction.NODE
                    GatewayRuleAction.REJECT -> GatewayAction.REJECT
                },
            )
        }
        val decision = try {
            judge().decide(host, settings.cnDirect, settings.foreignNode, settings.adBlock, rules)
        } catch (_: LinkageError) {
            null
        } catch (_: RuntimeException) {
            // Includes BindingException and wrapper/state runtime
            // failures; VM fatal Errors still propagate.
            null
        } ?: return null
        val matched = decision.matchedRule ?: return null
        if (!matched.startsWith(USER_RULE_PREFIX)) return null
        val suffix = matched.removePrefix(USER_RULE_PREFIX)
        if (custom.none { it.value == suffix }) return null
        val action = when (decision.action) {
            GatewayAction.DIRECT -> GatewayRuleAction.DIRECT
            GatewayAction.NODE -> GatewayRuleAction.NODE
            GatewayAction.REJECT -> GatewayRuleAction.REJECT
        }
        return GatewayRuleHit(action, "custom:DOMAIN-SUFFIX,$suffix,${action.name}")
    }

    private const val USER_RULE_PREFIX = "user rule: "
}
