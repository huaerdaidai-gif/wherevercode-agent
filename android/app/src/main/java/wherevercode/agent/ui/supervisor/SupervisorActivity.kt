package wherevercode.agent.ui.supervisor

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.platform.ComposeView
import wherevercode.agent.core.agent.PlatformAgent
import wherevercode.agent.core.agent.PlatformAgentCredentialStore
import wherevercode.agent.core.agent.PlatformChannelMcpTransport
import wherevercode.agent.core.agent.PlatformConnectionStore

/**
 * 席位监督看板宿主（控制页「监督」卡进入）。
 * 取数走 [PlatformSupervisorProvider]：频道名册 + list_tasks 组合，
 * 凭证只从本机凭证库现取，不落日志、不进代码。
 */
class SupervisorActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val credentialStore = PlatformAgentCredentialStore.create(applicationContext)
        val host = try {
            PlatformConnectionStore(applicationContext).platformHost(
                firstPlatformAgentHost = null,
                buildDefaultHost = PlatformAgent.DEFAULT_PLATFORM_HOST,
            )
        } catch (e: Exception) {
            PlatformAgent.DEFAULT_PLATFORM_HOST
        }
        val endpoint = PlatformAgent.mcpEndpoint(host)
        val tokenProvider: () -> String? = { credentialStore.loadPlatformToken() }
        val transport = PlatformChannelMcpTransport(
            tokenProvider = tokenProvider,
            endpoint = endpoint,
        )
        val provider = PlatformSupervisorProvider(
            transport = transport,
            streamEndpoint = endpoint,
            tokenProvider = tokenProvider,
        )

        val composeView = ComposeView(this)
        composeView.setContent {
            MaterialTheme {
                SupervisorRoot(
                    provider = provider,
                    // 任务模块在主界面内；从本页只能先回到主界面。
                    onOpenTasks = { finish() },
                )
            }
        }
        setContentView(composeView)
    }
}
