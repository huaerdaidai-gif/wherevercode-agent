package wherevercode.agent.rustcore

import com.wherevercode.bindings.CoreHandle
import com.wherevercode.bindings.GatewayCustomRule
import com.wherevercode.bindings.GatewayParsedNode
import com.wherevercode.bindings.GatewayRouteDecision
import com.wherevercode.bindings.GatewayRuleImport
import com.wherevercode.bindings.GatewaySelectionDecision
import com.wherevercode.bindings.GatewaySelectionNode
import com.wherevercode.bindings.GatewaySubscriptionParse
import com.wherevercode.bindings.GatewayTlsProbePlan
import wherevercode.agent.core.gateway.GatewayCustomRule as LegacyRule
import wherevercode.agent.core.gateway.GatewayNodeConfig
import wherevercode.agent.core.gateway.GatewayNodeEntry
import wherevercode.agent.core.gateway.GatewayNodeLatency
import wherevercode.agent.core.gateway.GatewayNodeType
import wherevercode.agent.core.gateway.GatewayParseError
import wherevercode.agent.core.gateway.GatewayParseResult
import wherevercode.agent.core.gateway.GatewayRoute
import wherevercode.agent.core.gateway.GatewayRuleAction
import wherevercode.agent.core.gateway.GatewayRuleHit
import wherevercode.agent.core.gateway.GatewayRuleSettings
import wherevercode.agent.core.gateway.GatewayRuleType
import wherevercode.agent.core.gateway.GatewayRules
import wherevercode.agent.core.gateway.GatewayTlsProbePlan as LegacyTlsPlan

/** Whole-gateway Rust wiring; every entry returns null on core
 * unavailable/rejection so callers run the legacy Kotlin path. */
interface RustGatewayWholeJudge {
    fun parseSubscription(input: String): GatewaySubscriptionParse?
    fun judgeSelection(nodes: List<GatewaySelectionNode>, manualId: String?, currentId: String?, failedCurrent: Boolean): GatewaySelectionDecision?
    fun judgeRoute(host: String, settings: GatewayRuleSettings): GatewayRouteDecision?
    fun parseRuleImport(input: String): GatewayRuleImport?
    fun tlsProbePlan(server: String, sni: String, tlsVerify: Boolean): GatewayTlsProbePlan?
    fun isPublicAddress(ip: String): Boolean?
}

object CoreHandleGatewayWholeJudge : RustGatewayWholeJudge {
    private var handle: CoreHandle? = null
    @Synchronized private fun <T> withHandle(block: (CoreHandle) -> T): T {
        val current = handle ?: CoreHandle().also { handle = it }
        return try { block(current) } catch (e: RuntimeException) {
            runCatching { current.close() }; handle = null; throw e
        }
    }
    override fun parseSubscription(input: String) = runCatching { withHandle { it.gatewayParseSubscription(input) } }.getOrNull()
    override fun judgeSelection(nodes: List<GatewaySelectionNode>, manualId: String?, currentId: String?, failedCurrent: Boolean) =
        runCatching { withHandle { it.gatewayJudgeSelection(nodes, manualId, currentId, failedCurrent) } }.getOrNull()
    override fun judgeRoute(host: String, settings: GatewayRuleSettings) = runCatching {
        withHandle { it.gatewayJudgeRoute(host, settings.cnDirect, settings.foreignNode, settings.adBlock,
            settings.customRules.map { r -> GatewayCustomRule(r.type.name, r.value, r.action.name) },
            GatewayRules.byteDanceDirectSuffixes, GatewayRules.cnDirectSuffixes,
            GatewayRules.foreignNodeSuffixes, GatewayRules.adBlockSuffixes) }
    }.getOrNull()
    override fun parseRuleImport(input: String) = runCatching { withHandle { it.gatewayParseRuleImport(input) } }.getOrNull()
    override fun tlsProbePlan(server: String, sni: String, tlsVerify: Boolean) =
        runCatching { withHandle { it.gatewayTlsProbePlan(server, sni, tlsVerify) } }.getOrNull()
    override fun isPublicAddress(ip: String) = runCatching { withHandle { it.gatewayIsPublicAddress(ip) } }.getOrNull()
}

object RustGatewaySubscription {
    @Volatile var judgeOverride: RustGatewayWholeJudge? = null
    private fun judge() = judgeOverride ?: CoreHandleGatewayWholeJudge
    private fun <T> guard(block: () -> T?): T? = try { block() } catch (_: LinkageError) { null } catch (_: RuntimeException) { null }

    fun parse(input: String): GatewayParseResult? = guard {
        val r = judge().parseSubscription(input) ?: return@guard null
        val nodes = r.nodes.mapNotNull { n -> nodeOf(n) }
        // Any unmappable/invalid node means contract drift: fall back whole.
        if (nodes.size != r.nodes.size) return@guard null
        GatewayParseResult(GatewayNodeEntry.disambiguate(nodes),
            r.errors.map { GatewayParseError(it.line.toInt(), it.reason) })
    }
    private fun nodeOf(n: GatewayParsedNode): GatewayNodeEntry? {
        val type = runCatching { GatewayNodeType.valueOf(n.nodeType) }.getOrNull() ?: return null
        val config = GatewayNodeConfig(server = n.server, port = n.port.toInt(), uuid = n.uuid,
            realityPublicKey = n.realityPublicKey, shortId = n.shortId, sni = n.sni,
            flow = n.flow, type = type, password = n.password, tlsVerify = n.tlsVerify)
        if (config.validate() != null) return null
        return GatewayNodeEntry.of(n.name, config)
    }
    fun selection(entries: List<GatewayNodeEntry>, results: List<GatewayNodeLatency>,
                  failures: Map<String, Int>, manualId: String?, currentId: String?,
                  failedCurrent: Boolean): GatewaySelectionDecision? = guard {
        val byId = results.groupBy { it.entryId }.mapNotNull { (id, l) ->
            l.singleOrNull()?.takeIf { (it.latencyMs ?: -1) >= 0 }?.let { id to it } }.toMap()
        judge().judgeSelection(entries.map { e -> GatewaySelectionNode(e.id, e.name,
            byId[e.id]?.latencyMs?.coerceAtMost(UInt.MAX_VALUE.toLong())?.toUInt(),
            (failures[e.id] ?: 0).coerceAtLeast(0).toUInt()) }, manualId, currentId, failedCurrent)
            ?.takeIf { d ->
                val ids = entries.map { it.id }.toSet()
                d.rankedIds.toSet() == ids && d.rankedIds.size == ids.size &&
                    d.healthyIds.all { it in ids } &&
                    (d.selectedId == null || d.selectedId in ids) &&
                    d.reason in setOf("MANUAL", "MANUAL_RECOVERY", "AUTO_FASTEST", "FAILOVER", "KEEP_CURRENT")
            }
    }
    fun route(host: String, settings: GatewayRuleSettings): Pair<GatewayRoute, String>? = guard {
        val d = judge().judgeRoute(host, settings) ?: return@guard null
        val route = runCatching { GatewayRoute.valueOf(d.route) }.getOrNull() ?: return@guard null
        route to d.rule
    }
    fun ruleHit(host: String, settings: GatewayRuleSettings): GatewayRuleHit? = guard {
        val (route, rule) = route(host, settings) ?: return@guard null
        val action = when (route) { GatewayRoute.DIRECT, GatewayRoute.DOUBAO_DIRECT, GatewayRoute.BYPASS -> GatewayRuleAction.DIRECT
            GatewayRoute.NODE -> GatewayRuleAction.NODE; GatewayRoute.REJECT -> GatewayRuleAction.REJECT }
        GatewayRuleHit(action, rule)
    }
    fun parseRuleImport(input: String): GatewayRules.ImportResult? = guard {
        val r = judge().parseRuleImport(input) ?: return@guard null
        val rules = r.rules.map { x -> LegacyRule(GatewayRuleType.valueOf(x.ruleType), x.value, GatewayRuleAction.valueOf(x.action)) }
        GatewayRules.ImportResult(rules, r.errors)
    }
    fun tlsProbePlan(server: String, sni: String, tlsVerify: Boolean): LegacyTlsPlan? = guard {
        judge().tlsProbePlan(server, sni, tlsVerify)?.let { LegacyTlsPlan(it.sniHostName, it.endpointAlgorithm, it.peerHost) }
    }
    fun isPublicAddress(ip: String): Boolean? = guard { judge().isPublicAddress(ip) }
}

// Whole-gateway Rust-first wiring; legacy Kotlin fallback retained.
