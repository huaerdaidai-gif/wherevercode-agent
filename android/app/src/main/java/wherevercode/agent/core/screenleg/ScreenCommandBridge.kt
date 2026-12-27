package wherevercode.agent.core.screenleg

import android.content.Context
import org.json.JSONObject
import wherevercode.agent.core.agent.PlatformAgent
import wherevercode.agent.core.agent.PlatformAgentCredentialStore
import wherevercode.agent.core.agent.PlatformChannelMcpTransport
import wherevercode.agent.core.agent.PlatformConnectionStore
import wherevercode.agent.core.platform.LocalPlatform
import java.util.concurrent.atomic.AtomicBoolean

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
    private val running = AtomicBoolean(false)
    private val generation = java.util.concurrent.atomic.AtomicLong(0)

    fun start(context: Context) {
        if (!running.compareAndSet(false, true)) return
        val gen = generation.incrementAndGet()
        val appContext = context.applicationContext
        Thread {
            while (running.get() && generation.get() == gen) {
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
        generation.incrementAndGet()
        running.set(false)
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
        if (!running.get() || generation.get() != gen) return
        val command = claimed.optJSONObject("command") ?: return
        val commandId = command.optString("command_id")
        val action = command.optString("action")
        val args = command.optJSONObject("args") ?: JSONObject()
        if (!running.get() || generation.get() != gen) return
        val result = ScreenLegHost.handle(action, args)
        if (!running.get() || generation.get() != gen) return
        transport.callTool(
            "agent_screen_command_result",
            JSONObject().put("command_id", commandId)
                .put("result", result).put("instance_id", instanceId),
        )
    }
}
