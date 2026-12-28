package wherevercode.agent.ui.supervisor

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import wherevercode.agent.MainActivity
import wherevercode.agent.ui.flagship.EXTRA_FLAGSHIP_ENTRY
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.platform.ComposeView
import wherevercode.agent.core.agent.PlatformAgent
import wherevercode.agent.core.agent.PlatformAgentCredentialStore
import wherevercode.agent.core.agent.PlatformChannelMcpTransport
import wherevercode.agent.core.agent.PlatformConnectionStore
import wherevercode.agent.core.agent.SeatWakeDispatcher
import wherevercode.agent.core.agent.SeatWakeMethod
import wherevercode.agent.core.agent.SharedPreferencesAgentStore
import wherevercode.agent.core.agent.WebhookTestResult
import wherevercode.agent.core.platform.LocalPlatform

const val EXTRA_SUPERVISION_TASK_ID = "wherevercode.agent.extra.SUPERVISION_TASK_ID"
/** N2：控制页「席位管理」卡进入——同一监督宿主，标题/引导切席位管理落点。 */
const val EXTRA_SEAT_MANAGEMENT = "wherevercode.agent.extra.SEAT_MANAGEMENT"
const val EXTRA_SUPERVISION_PENDING_APPROVALS = "wherevercode.agent.extra.SUPERVISION_PENDING_APPROVALS"

/**
 * 席位监督看板宿主（控制页「监督」卡进入）。
 * 取数走 [PlatformSupervisorProvider]：有远程平台凭证时连云端/自托管/局域网平台，
 * 纯本地模式（未配平台凭证或指向本机伪主机）自动走内嵌 [LocalPlatform]，
 * 凭证只从本机凭证库现取，不落日志、不进代码。
 */
class SupervisorActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val credentialStore = PlatformAgentCredentialStore.create(applicationContext)
        val savedToken = credentialStore.loadPlatformToken()?.takeIf { it.isNotBlank() }
        val configuredHost = try {
            PlatformConnectionStore(applicationContext).platformHost(
                firstPlatformAgentHost = null,
                buildDefaultHost = PlatformAgent.DEFAULT_PLATFORM_HOST,
            )
        } catch (e: Exception) {
            PlatformAgent.DEFAULT_PLATFORM_HOST
        }
        val useLocal = savedToken == null || LocalPlatform.isLocalHost(configuredHost)
        if (useLocal) {
            LocalPlatform.install(applicationContext)
        }
        val endpoint = PlatformAgent.mcpEndpoint(
            if (useLocal) LocalPlatform.LOCAL_HOST else configuredHost,
        )
        val tokenProvider: () -> String? = if (useLocal) {
            { LocalPlatform.LOCAL_TOKEN }
        } else {
            { credentialStore.loadPlatformToken() }
        }
        val transport = PlatformChannelMcpTransport(
            tokenProvider = tokenProvider,
            endpoint = endpoint,
        )
        val provider = PlatformSupervisorProvider(
            transport = transport,
            isLocalSource = useLocal,
            streamEndpoint = endpoint,
            tokenProvider = tokenProvider,
            wakeAfterAssign = { seatId, taskId ->
                val record = SharedPreferencesAgentStore(applicationContext).listAgents()
                    .firstOrNull { it.platformAgentId == seatId || it.agentId == seatId }
                if (record == null) {
                    null
                } else {
                    val webhookSecret = if (record.wakeMethod == SeatWakeMethod.API) null
                        else credentialStore.loadWebhookSecret(record.agentId)
                    val apiKey = if (record.wakeMethod == SeatWakeMethod.API)
                        credentialStore.loadWakeApiKey(record.agentId) else null
                    when (val r = SeatWakeDispatcher.dispatch(record, taskId, "", webhookSecret, apiKey)) {
                        is WebhookTestResult.Ok -> "已按 ${record.wakeMethod} 叫醒席位（HTTP ${r.httpStatus}），等它用连接器领单进监督面板。"
                        is WebhookTestResult.HttpError -> "叫醒未通：HTTP ${r.httpStatus}（派单已生效，可在监督面板催办）。"
                        is WebhookTestResult.NetworkError -> "叫醒未发出：${r.message}（派单已生效）。"
                    }
                }
            },
        )

        val composeView = ComposeView(this)
        composeView.setContent {
            MaterialTheme {
                SupervisorRoot(
                    provider = provider,
                    onOpenTasks = { openMainActivity(pendingApprovals = true) },
                    onOpenTask = { taskId -> openMainActivity(taskId = taskId) },
                    seatManagementMode = intent.getBooleanExtra(EXTRA_SEAT_MANAGEMENT, false),
                )
            }
        }
        setContentView(composeView)
    }

    private fun openMainActivity(entryId: String? = null, taskId: String? = null, pendingApprovals: Boolean = false) {
        val intent = Intent(this, MainActivity::class.java).addFlags(
            Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP,
        )
        entryId?.let { intent.putExtra(EXTRA_FLAGSHIP_ENTRY, it) }
        taskId?.let { intent.putExtra(EXTRA_SUPERVISION_TASK_ID, it) }
        if (pendingApprovals) intent.putExtra(EXTRA_SUPERVISION_PENDING_APPROVALS, true)
        startActivity(intent)
        finish()
    }
}
