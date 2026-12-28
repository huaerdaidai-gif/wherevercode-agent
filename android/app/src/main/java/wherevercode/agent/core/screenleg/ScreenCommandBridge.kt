package wherevercode.agent.core.screenleg

import android.content.Context
import org.json.JSONObject
import wherevercode.agent.core.agent.PlatformAgent
import wherevercode.agent.core.agent.PlatformAgentCredentialStore
import wherevercode.agent.core.agent.PlatformChannelMcpTransport
import wherevercode.agent.core.agent.PlatformConnectionStore
import wherevercode.agent.core.platform.LocalPlatform

/**
 * P0 Native Tool Bridge (Funk 2026-12-27): the brain seat queues a
 * screen command on the platform; this long-poll claims it over the
 * App's existing platform connection and executes ScreenLegHost
 * internally, then posts the result back. No relay, no inbound
 * Hand port. Confirmation gate and emergency stop stay in the
 * screen leg; a PIN lock surfaces in the result, never bypassed.
 */
object ScreenCommandBridge {
    private val instanceId: String =
        java.util.UUID.randomUUID().toString()
    private val gate = BridgeGenerationGate()

    fun start(context: Context) {
        val gen = gate.start()
        if (gen < 0) return
        val appContext = context.applicationContext
        Thread {
            while (gate.isCurrent(gen)) {
                try {
                    pollOnce(appContext, gen)
                } catch (_: Exception) {
                    // Platform unreachable: back off, never crash the host.
                    try { Thread.sleep(5000) } catch (_: InterruptedException) { break }
                }
                try { Thread.sleep(50) } catch (_: InterruptedException) { break }
            }
        }.apply { isDaemon = true; name = "screen-command-bridge" }.start()
    }

    fun stop() {
        gate.stop()
    }

    private fun pollOnce(context: Context, gen: Long) {
        val credentialStore = PlatformAgentCredentialStore.create(context)
        val token = credentialStore.loadPlatformToken()?.takeIf { it.isNotBlank() }
            ?: return
        val host = try {
            PlatformConnectionStore(context).platformHost(
                firstPlatformAgentHost = null,
                buildDefaultHost = PlatformAgent.DEFAULT_PLATFORM_HOST,
            )
        } catch (_: Exception) {
            PlatformAgent.DEFAULT_PLATFORM_HOST
        }
        if (LocalPlatform.isLocalHost(host)) return
        val transport = PlatformChannelMcpTransport(
            tokenProvider = { credentialStore.loadPlatformToken() },
            endpoint = PlatformAgent.mcpEndpoint(host),
        )
        val claimed = transport.callTool(
            "agent_screen_command_claim",
            JSONObject().put("instance_id", instanceId).put("wait_seconds", 25))
        val command = claimed.optJSONObject("command") ?: return
        val commandId = command.optString("command_id")
        val action = command.optString("action")
        val args = command.optJSONObject("args") ?: JSONObject()
        // tryBegin atomically checks the generation and marks the
        // command started under the same lock stop() invalidates
        // with: no stop can slip between check and handle start.
        if (BridgeClaimDecision.afterClaim(gate.tryBegin(gen)) ==
            BridgeClaimDecision.Action.RELEASE) {
            // stop() landed while the long-poll was in flight: the
            // command is claimed but never started, so release it
            // back to the queue for the next generation instead of
            // losing it until expiry.
            transport.callTool(
                "agent_screen_command_release",
                JSONObject().put("command_id", commandId)
                    .put("instance_id", instanceId),
            )
            return
        }
        val result = ScreenLegHost.handle(action, args)
        // Already executed: always report, even if stop() landed
        // during execution (see BridgeClaimDecision semantics).
        transport.callTool(
            "agent_screen_command_result",
            JSONObject().put("command_id", commandId)
                .put("result", result).put("instance_id", instanceId),
        )
    }
}
