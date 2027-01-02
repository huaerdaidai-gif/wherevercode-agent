package wherevercode.agent

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.text.Editable
import android.text.InputFilter
import android.text.InputType
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.TextPaint
import android.text.TextWatcher
import android.text.method.LinkMovementMethod
import android.text.style.ClickableSpan
import android.util.Base64
import android.util.Log
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.PopupWindow
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AppCompatDelegate
import androidx.browser.customtabs.CustomTabsIntent
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.lifecycleScope
import java.io.File
import org.json.JSONObject
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import wherevercode.agent.brain.AgentChatRoute
import wherevercode.agent.brain.AgentChatRouter
import wherevercode.agent.brain.BrainAdapterRegistry
import wherevercode.agent.brain.BrainConfig
import wherevercode.agent.brain.BrainConfigValidator
import wherevercode.agent.brain.BrainKeyStore
import wherevercode.agent.brain.EngineEvent
import wherevercode.agent.brain.BrainKind
import wherevercode.agent.brain.cli.CliMembershipBrainAdapter
import wherevercode.agent.brain.claude.ClaudeBrainAdapter
import wherevercode.agent.brain.cloudflare.CloudflareBrainAdapter
import wherevercode.agent.brain.deepseek.DeepSeekApiClient
import wherevercode.agent.brain.deepseek.DeepSeekBrainAdapter
import wherevercode.agent.brain.devicecode.DeviceCodeConfigs
import wherevercode.agent.brain.ModelRouting
import wherevercode.agent.brain.SharedPreferencesModelRoutingStore
import wherevercode.agent.models.ModelConfigStore
import wherevercode.agent.models.ModelEntry
import wherevercode.agent.models.ConfigDeletionPolicy
import wherevercode.agent.brain.generic.CustomFreeProviders
import wherevercode.agent.brain.generic.SharedPreferencesCustomFreeProviderStore
import wherevercode.agent.brain.generic.DeviceModelDiscovery
import wherevercode.agent.brain.generic.FreeModelListMode
import wherevercode.agent.brain.generic.FreeProviderPreset
import wherevercode.agent.brain.generic.FreeProviderPresets
import wherevercode.agent.brain.generic.GenericOpenAiApiClient
import wherevercode.agent.brain.generic.GenericOpenAiPresets
import wherevercode.agent.brain.grok.GrokBrainAdapter
import wherevercode.agent.brain.muse.MuseSeatBrainAdapter
import wherevercode.agent.brain.siwc.BrainBootstrap
import wherevercode.agent.brain.siwc.SiwcM2BrainAdapter
import wherevercode.agent.core.agent.AgentAccess
import wherevercode.agent.core.agent.AgentBrainWiring
import wherevercode.agent.core.agent.AgentConnectionTester
import wherevercode.agent.core.agent.AgentKind
import wherevercode.agent.core.agent.CloudAgent
import wherevercode.agent.core.agent.CloudAgentCredentialStore
import wherevercode.agent.core.agent.CloudAgentForm
import wherevercode.agent.core.agent.CloudAgentMcpEndpoint
import wherevercode.agent.core.agent.CloudAgentSetupSheet
import wherevercode.agent.core.agent.DeviceAgentDiscovery
import wherevercode.agent.core.agent.DeviceAgentForm
import wherevercode.agent.core.agent.AgentLoginState
import wherevercode.agent.core.agent.AgentRecord
import wherevercode.agent.core.agent.DeviceProbeResult
import wherevercode.agent.core.agent.enabledAgents
import wherevercode.agent.core.agent.setAgentEnabled
import wherevercode.agent.core.agent.AgentSecretEdit
import wherevercode.agent.core.screenleg.ScreenLegHost
import wherevercode.agent.core.agent.AgentStore
import wherevercode.agent.core.agent.AgentSecretReferencePolicy
import wherevercode.agent.core.autonomy.AutonomyMode
import wherevercode.agent.core.autonomy.AutonomyPolicy
import wherevercode.agent.core.autonomy.AutonomyStore
import wherevercode.agent.core.autonomy.ExecutionLevel
import wherevercode.agent.core.autonomy.Initiative
import wherevercode.agent.core.autonomy.UiFreedom
import wherevercode.agent.core.agent.ManusChatBridge
import wherevercode.agent.core.agent.ManusChatPort
import wherevercode.agent.core.agent.ManusTaskAdapter
import wherevercode.agent.core.agent.ChannelConnectionState
import wherevercode.agent.core.agent.channelConnectionStateLabel
import wherevercode.agent.core.agent.ChannelSummary
import wherevercode.agent.core.agent.parseChannelSummary
import wherevercode.agent.core.agent.channelFeedRebindNeeded
import wherevercode.agent.core.agent.McpChannelEventFeed
import wherevercode.agent.core.agent.PlatformAgent
import wherevercode.agent.core.agent.PlatformAgentChatBridge
import wherevercode.agent.core.agent.PlatformAgentCredentialStore
import wherevercode.agent.core.agent.PlatformConnectionStore
import wherevercode.agent.core.agent.DiscoveredPlatform
import wherevercode.agent.core.agent.PairingPayload
import wherevercode.agent.core.agent.PairingRedeemClient
import wherevercode.agent.core.agent.PairingRedeemResult
import wherevercode.agent.core.agent.PlatformConnectionSummary
import wherevercode.agent.core.agent.PlatformDiscovery
import wherevercode.agent.ui.PairingScanActivity
import wherevercode.agent.core.agent.PlatformAgentForm
import wherevercode.agent.core.agent.PlatformChannelMessage
import wherevercode.agent.core.agent.PlatformChannelMcpTransport
import wherevercode.agent.core.agent.PlatformEndpointPinning
import wherevercode.agent.core.agent.PlatformTokenIssuer
import wherevercode.agent.core.agent.BrainKeyStoreAgentSecretStore
import wherevercode.agent.core.webseat.WebSeatEngine
import wherevercode.agent.core.webseat.WebSeatStore
import wherevercode.agent.core.webseat.WebSeatStatus
import wherevercode.agent.ui.SeatPoolManager
import wherevercode.agent.ui.WebSeatHost
import wherevercode.agent.ui.WebSeatManager
import wherevercode.agent.core.agent.IssueTokenResult
import wherevercode.agent.core.agent.SeatPoolRepository
import wherevercode.agent.core.agent.PlatformChatPort
import wherevercode.agent.core.agent.PlatformProbeResult
import wherevercode.agent.core.agent.PlatformWebhookTester
import wherevercode.agent.core.agent.SeatWakeDispatcher
import wherevercode.agent.core.agent.SeatWakeMethod
import wherevercode.agent.core.agent.WebhookTestResult
import wherevercode.agent.core.agent.SharedPreferencesAgentStore
import wherevercode.agent.core.agent.SharedPreferencesManusTaskIdStore
import wherevercode.agent.core.agent.SharedPreferencesPlatformReplyCursorStore
import wherevercode.agent.core.control.ControlAction
import wherevercode.agent.ui.CreateTaskDialog
import wherevercode.agent.ui.DeviceControlLogic
import wherevercode.agent.ui.TaskComposer
import wherevercode.agent.ui.TaskControlActions
import wherevercode.agent.ui.PlatformTasksDialog
import wherevercode.agent.ui.PlatformTaskSummary
import wherevercode.agent.core.control.HandRemoteControlSender
import wherevercode.agent.core.hand.HandDiagnostics
import wherevercode.agent.core.hand.SandboxLocalAcpChatPort
import wherevercode.agent.core.hand.HandRuntime
import wherevercode.agent.core.install.AssetReader
import wherevercode.agent.core.install.DeviceInstallController
import wherevercode.agent.core.install.HandInstallBundleLoader
import wherevercode.agent.core.install.InstallGuide
import wherevercode.agent.core.install.JschSshSessionFactory
import wherevercode.agent.core.mcp.HandAdminResult
import wherevercode.agent.core.mcp.HandClient
import wherevercode.agent.core.mcp.HandEvent
import wherevercode.agent.core.mcp.HandRemoteAgentChatPort
import wherevercode.agent.core.mcp.RemoteAgentChatPort
import wherevercode.agent.core.mcp.RemoteTarget
import wherevercode.agent.core.mcp.WsTokenResult
import wherevercode.agent.core.project.ChatProjectBinding
import wherevercode.agent.core.project.activeGitHome
import wherevercode.agent.core.project.checkoutCandidates
import wherevercode.agent.core.project.DeviceProjectSource
import wherevercode.agent.core.project.GitHost
import wherevercode.agent.core.project.GitHostCredentialStore
import wherevercode.agent.core.project.GitHostProjectPort
import wherevercode.agent.core.project.GitRepoRef
import wherevercode.agent.core.project.KeystoreGitHostCredentialStore
import wherevercode.agent.core.project.KeystoreProjectFolderAuthorizationReceiptStore
import wherevercode.agent.core.project.OpenFolderLocationKind
import wherevercode.agent.core.project.Project
import wherevercode.agent.core.project.ProjectHomeKind
import wherevercode.agent.core.project.ProjectLocation
import wherevercode.agent.core.project.ProjectStore
import wherevercode.agent.core.project.RemoteFolderEntry
import wherevercode.agent.core.project.dispatchBlockedReason
import wherevercode.agent.core.project.resolveDispatchFolderForProject
import wherevercode.agent.core.project.DispatchFolderResult
import wherevercode.agent.core.project.SharedPreferencesProjectStore
import wherevercode.agent.core.project.deviceProjectSources
import wherevercode.agent.core.project.deviceSourceAvailability
import wherevercode.agent.core.project.folderBasename
import wherevercode.agent.core.project.hostProjectListing
import wherevercode.agent.core.project.remoteFolderPickerListing
import wherevercode.agent.core.project.isValidLocalWorkspacePath
import wherevercode.agent.core.project.openFolderEntryOptions
import wherevercode.agent.core.project.parseFolderListJson
import wherevercode.agent.core.project.verifyAndRecordProjectFolderAuthorization
import wherevercode.agent.core.project.GitRepoKind
import wherevercode.agent.core.project.parseGitHostRepoUrl
import wherevercode.agent.core.project.parseGitRepoUrl
import wherevercode.agent.core.project.syncFolderWarning
import wherevercode.agent.core.project.projectHostUsableDevices
import wherevercode.agent.core.project.resolveProjectRelativePath
import wherevercode.agent.core.project.slugProjectId
import wherevercode.agent.core.project.uniqueProjectDisplayName
import wherevercode.agent.core.security.DeviceIdentityStore
import wherevercode.agent.core.security.DeviceKeys
import wherevercode.agent.core.security.KeyValueSecrets
import wherevercode.agent.core.security.RemoteCredentialKeys
import wherevercode.agent.core.security.MigratingPairingTrustStore
import wherevercode.agent.core.security.PairingManager
import wherevercode.agent.core.security.PairingTrustStore
import wherevercode.agent.core.security.PairingRecord
import wherevercode.agent.core.security.PairingSnapshotCache
import wherevercode.agent.core.security.PairingState
import wherevercode.agent.core.team.ChannelExtras
import wherevercode.agent.core.team.ScheduledChannelPost
import wherevercode.agent.core.team.RemotePipelineAgentCaller
import wherevercode.agent.core.team.RemoteTaskDispatcher
import wherevercode.agent.core.team.RemoteTaskPump
import wherevercode.agent.core.team.TeamChannelMember
import wherevercode.agent.core.team.TeamChatLimits
import wherevercode.agent.core.team.TeamChatRules
import wherevercode.agent.core.team.buildChannelMembers
import wherevercode.agent.core.team.channelRosterMembers
import wherevercode.agent.core.team.channelSelfIsMember
import wherevercode.agent.core.team.mergePlatformChannelMembers
import wherevercode.agent.core.team.dmCandidates
import wherevercode.agent.core.team.visibleTeamChannelMembers
import wherevercode.agent.core.dispatch.McpDispatchRuntime
import wherevercode.agent.core.team.loadPairingRecord
import wherevercode.agent.core.team.resolveRemoteTargetFromRecords
import wherevercode.agent.core.transport.DirectTransport
import wherevercode.agent.core.transport.HandDiscovery
import wherevercode.agent.core.transport.HandPairingPayload
import wherevercode.agent.core.transport.HostCapabilities
import wherevercode.agent.core.transport.PairConfirmResult
import wherevercode.agent.core.transport.PairingClient
import wherevercode.agent.core.transport.RemoteAgentInfo
import wherevercode.agent.core.transport.RemoteDevice
import wherevercode.agent.core.transport.RemoteDeviceRow
import wherevercode.agent.core.transport.handServerCapabilities
import wherevercode.agent.core.transport.handServerProtocolCapabilities
import wherevercode.agent.core.transport.RemoteDeviceStore
import wherevercode.agent.core.transport.RemoteDeviceValidation
import wherevercode.agent.core.transport.RemoteHello
import wherevercode.agent.core.transport.SharedPreferencesRemoteDeviceStore
import wherevercode.agent.core.transport.DEVICE_PICKER_ADD_ID
import wherevercode.agent.core.transport.agentCountsByDevice
import wherevercode.agent.core.transport.buildDevicePickerRows
import wherevercode.agent.core.transport.buildRemoteDeviceRows
import wherevercode.agent.core.transport.deleteDeviceRecords
import wherevercode.agent.core.security.SecretRedactor
import wherevercode.agent.core.team.ChannelSenderPolicy
import wherevercode.agent.core.session.SessionKind
import wherevercode.agent.core.task.CapabilityCards
import wherevercode.agent.core.task.CapabilityRouter
import wherevercode.agent.core.task.DeliveryCard
import wherevercode.agent.core.task.DeliveryCardView
import wherevercode.agent.core.task.DeliveryRoundResult
import wherevercode.agent.core.task.DeliveryTestVerdict
import wherevercode.agent.core.task.EvalLogRecorder
import wherevercode.agent.core.task.EvalScorecard
import wherevercode.agent.core.task.MechanicalCheckResult
import wherevercode.agent.core.task.PipelineOrchestrator
import wherevercode.agent.core.task.PipelineRunnerHookImpl
import wherevercode.agent.core.task.PipelineState
import wherevercode.agent.core.task.PipelineTestVerdict
import wherevercode.agent.core.task.PlanArtifact
import wherevercode.agent.core.task.ReviewVerdict
import wherevercode.agent.core.task.RoutingDecision
import wherevercode.agent.core.task.RoutingRequirement
import wherevercode.agent.core.task.SharedPreferencesCapabilityCardStore
import wherevercode.agent.core.task.SharedPreferencesEvalLogStore
import wherevercode.agent.core.task.SharedPreferencesRouterSettings
import wherevercode.agent.core.task.SharedPreferencesRoutingDecisionLog
import wherevercode.agent.core.task.TaskDatabase
import wherevercode.agent.core.task.TaskDatabaseProvider
import wherevercode.agent.core.team.RoomTeamMemberStore
import wherevercode.agent.core.task.TaskLibraryGrouping
import wherevercode.agent.core.task.TaskRecord
import wherevercode.agent.core.task.TaskRetry
import wherevercode.agent.core.task.TaskStates
import wherevercode.agent.core.task.TaskStep
import wherevercode.agent.core.task.TaskStepStatus
import wherevercode.agent.core.task.TaskType
import wherevercode.agent.core.task.TriageRouter
import wherevercode.agent.core.transport.DiscoveredPeer
import wherevercode.agent.core.transport.LanTransport
import wherevercode.agent.ui.SessionListController
import wherevercode.agent.ui.SessionDeletion
import wherevercode.agent.ui.SessionDeletionOutcome
import wherevercode.agent.ui.PipelineAction
import wherevercode.agent.ui.TaskDetailArtifacts
import wherevercode.agent.ui.TaskDetailController
import wherevercode.agent.ui.TurnTaskRecorder
import wherevercode.agent.ui.TaskCenterFilter
import wherevercode.agent.ui.TaskCenterScope
import wherevercode.agent.ui.taskStateLabel
import wherevercode.agent.ui.approvalOutcomeLabel
import wherevercode.agent.ui.buildSessionListItems
import wherevercode.agent.core.extension.ExtensionEntry
import wherevercode.agent.core.extension.ExtensionKind
import wherevercode.agent.core.extension.mcp.McpConfigException
import wherevercode.agent.core.extension.mcp.McpServerState
import wherevercode.agent.core.extension.mcp.McpServersConfig
import wherevercode.agent.ui.AgentScreenController
import wherevercode.agent.ui.AppUpdateSettings
import wherevercode.agent.ui.BrainDisplayName
import wherevercode.agent.ui.BrainListRowView
import wherevercode.agent.ui.BrainLoginRows
import wherevercode.agent.ui.ModelListRows
import wherevercode.agent.ui.ChatHistoryStore
import wherevercode.agent.ui.ChatSessionRestore
import wherevercode.agent.ui.ChatTurnView
import wherevercode.agent.ui.ChatUiState
import wherevercode.agent.ui.ChannelDeleteRules
import wherevercode.agent.ui.ChatViewModel
import wherevercode.agent.ui.ConversationContinuity
import wherevercode.agent.ui.ChatAttachment
import wherevercode.agent.ui.ChatAttachmentKind
import wherevercode.agent.ui.ChatAttachments
import wherevercode.agent.ui.ConsoleScreenController
import wherevercode.agent.ui.WebhookActions
import wherevercode.agent.ui.WebhookChannelOption
import wherevercode.agent.ui.WebhookCreated
import wherevercode.agent.ui.WebhookPageRules
import wherevercode.agent.ui.WebhookRegistration
import wherevercode.agent.ui.PrivacyScreenController
import wherevercode.agent.ui.ProfileScreenController
import wherevercode.agent.ui.UsageScreenController
import wherevercode.agent.ui.SettingsBackupCodec
import wherevercode.agent.ui.SettingsBackupScreenController
import wherevercode.agent.ui.SettingsMemoryScreenController
import wherevercode.agent.ui.SettingsTextScreenController
import wherevercode.agent.ui.ChatComposerView
import wherevercode.agent.ui.MessageListView
import wherevercode.agent.ui.AgentPickerLabels
import wherevercode.agent.ui.NewProjectForm
import wherevercode.agent.ui.SettingsHomeController
import wherevercode.agent.ui.SettingsSections
import wherevercode.agent.ui.TeamChannelController
import wherevercode.agent.core.platform.LanPlatformServer
import wherevercode.agent.core.platform.LocalChannelWsConnection
import wherevercode.agent.core.platform.LocalPlatform
import wherevercode.agent.ui.TeamChannelSnapshot
import wherevercode.agent.ui.MessageCenterController
import wherevercode.agent.core.message.MessageCenterChannelSource
import wherevercode.agent.core.message.MessageCenterEntry
import wherevercode.agent.core.message.MessageCenterLoader
import wherevercode.agent.core.message.MessageCenterSnapshot
import wherevercode.agent.ui.ConsoleSnapshot
import wherevercode.agent.ui.ConsoleWsFeed
import wherevercode.agent.ui.EventGroupViews
import wherevercode.agent.ui.EventLogGrouping
import wherevercode.agent.core.agent.PublicMcpOwnerClient
import wherevercode.agent.ui.ConnectedAppsScreenController
import wherevercode.agent.ui.McpPluginScreenController
import wherevercode.agent.ui.DrawerBadges
import wherevercode.agent.ui.DrawerController
import wherevercode.agent.ui.ActivityNavigationCoordinator
import wherevercode.agent.ui.DrawerRouter
import wherevercode.agent.ui.DrawerView
import wherevercode.agent.ui.EntryRegistry
import wherevercode.agent.ui.EntryScreen
import wherevercode.agent.ui.HandUpdateController
import wherevercode.agent.ui.SharedPrefsHandSyncSettingsStore
import wherevercode.agent.ui.HomeScreenController
import wherevercode.agent.ui.ListDialog
import wherevercode.agent.ui.PlusMenuSheet
import wherevercode.agent.ui.OnboardingController
import wherevercode.agent.ui.OnboardingView
import wherevercode.agent.ui.RoomDrawerPrefsStore
import wherevercode.agent.ui.ProjectScreenController
import wherevercode.agent.ui.RemoteFolderPicker
import wherevercode.agent.ui.ResultsAggregation
import wherevercode.agent.ui.ResultsScreenController
import wherevercode.agent.ui.ToolCallStatus
import wherevercode.agent.ui.TurnStatus
import wherevercode.agent.ui.UiKit
import wherevercode.agent.ui.VersionInfo
import wherevercode.agent.ui.WorkMode

/**
 * UI V2: a native Android development workbench for the standalone super
 * Agent. WhereverCode Phase B C2: a single minimal chat home plus a nestable left
 * drawer (see UI.md); the four page controllers (projects / tasks /
 * agents / session list) and the settings sheet are mounted on drawer
 * entries via showEntry() / DrawerRouter, not on bottom tabs.
 *
 * What is reused, not reimplemented:
 * - DeepSeek / Cloudflare / ChatGPT inference: [BrainBootstrap] and
 *   [wherevercode.agent.brain.BrainEngine], unchanged.
 * - Tool calls + approval popups: the engine's `BrainEvent` stream and the
 *   process-wide [AndroidApprovalGate].
 * - Pause / stop / change-goal: [wherevercode.agent.brain.TurnController].
 * - Project files: the real `filesDir/workspace`, read-only viewer here;
 *   writes remain the Agent's approved `write_file` / `run_command` path.
 * - Agent registry + device data: [AgentDiscovery] and Build/package facts.
 * - Local Python / shell / Node: [RuntimeEnv] and [AgentRunner].
 *
 * Deliberately not present: any connection to the old WhereverCode platform,
 * a re-designed collaboration layer, a fake editor, a fake online-device list,
 * or a fixed Agent role.
 */
class MainActivity : AppCompatActivity() {

    private val toolApprovalGate by lazy { AndroidApprovalGate.get(this) }
    @Volatile private var relayAutoFetchStarted = false

    private lateinit var chatViewModel: ChatViewModel
    private lateinit var runtime: RuntimeEnv
    private lateinit var runner: AgentRunner
    /** 阶段 3（U1）：默认会话历史快照（SharedPreferences）。 */
    private val chatHistoryStore by lazy { ChatHistoryStore(this) }

    private lateinit var screenContainer: View
    private lateinit var screenChat: View
    private lateinit var screenProjects: View
    private lateinit var screenTasks: View
    private lateinit var screenAgents: View
    private lateinit var screenSettings: View
    private lateinit var screenModels: View

    /** 设置首页（照片批 F）：分节菜单，与 iOS 设置页同构；进设置先落首页。 */
    private lateinit var settingsHomeController: SettingsHomeController

    /** 当前打开的设置分节；null = 在设置首页（或不在设置页）。 */
    private var settingsSection: SettingsSections.Section? = null

    /**
     * A15 子链接下沉的父分节：从连接管理子链接进仓库授权 / 令牌签发
     * 时记 CONNECTIONS，返回先回连接管理（对齐 iOS NavigationLink
     * 返回栈）；从设置首页直达等其余入口为 null，返回语义不变。
     */
    private var settingsSectionParent: SettingsSections.Section? = null

    /** WhereverCode 应用更新（2026-11-11）：设置页“关于”分节的更新控制器。 */
    private lateinit var appUpdateSettings: AppUpdateSettings

    /** 自主度（2026-11-11，maintainer 22:43 两种模式）：设置页“自主度”分节四行。 */
    private val autonomyStore by lazy { AutonomyStore(applicationContext) }
    private lateinit var autonomyModeRow: TextView
    private lateinit var autonomyInitiativeRow: TextView
    private lateinit var autonomyExecutionRow: TextView
    private lateinit var autonomyUiFreedomRow: TextView

    /** WhereverCode C2-3-R4c：大脑显示名只存 SharedPreferences（见 [BrainDisplayName]）。 */

    /** WhereverCode Phase B C2（批 2，第 3 步）：成果占位屏与静态帮助页（程序化拼装）。 */
    private lateinit var screenResults: View
    private lateinit var resultsController: ResultsScreenController
    private lateinit var screenHelp: View

    /** WhereverCode 控制台（2026-11-11）：按需展开的专业工作台（抽屉“控制台”进入）。 */
    private lateinit var screenConsole: View
    private lateinit var consoleController: ConsoleScreenController
    /** 抽屉深链带入的控制台目标模块（待审批/运行日志）；渲染后清掉。 */
    private var consoleSection: ConsoleSnapshot.ConsoleSection? = null
    /** 上次渲染的控制台快照签名（内容不变不重建，避免 5 秒刷新打断阅读）。 */
    private var lastConsoleSig: String? = null

    /** 270：平台监督汇总（与监督详情同一 provider）；null = 未拉到，角标显示「—」。 */
    @Volatile
    private var consolePlatformSummary: ConsoleSnapshot.PlatformSummary? = null

    @Volatile
    private var consolePlatformSummaryFetchedAtMs: Long = 0L

    @Volatile
    private var consolePlatformFetchRunning = false
    /** 正在进行的控制台刷新（后台线程）；进行中时新刷新跳过，等下一轮。 */
    @Volatile
    private var consoleRefreshRunning = false

    /** WhereverCode MCP / 插件（2026-11-11）：扩展管理屏（抽屉“扩展与资源”分组进入）。 */
    private lateinit var screenMcpPlugins: View
    private lateinit var mcpPluginController: McpPluginScreenController
    /** 公开 MCP「已连接应用」确认屏（MCP / 插件页与控制页双入口进入）。 */
    private lateinit var connectedAppsController: ConnectedAppsScreenController
    private var connectedAppsState = ConnectedAppsScreenController.State()
    /** N2：已连接应用从控制页进入时返回控制页，否则回 MCP / 插件页。 */
    private var connectedAppsReturnToConsole = false
    /** 正在进行的 MCP/插件刷新（后台线程）；进行中时新刷新跳过，等下一轮。 */
    @Volatile
    private var mcpPluginsRefreshRunning = false

    // MCP 屏平台节（控制对齐批四）：远端探测/真实调用的会话内结果，
    // 只存结果不存令牌；令牌本体只在 PlatformAgentCredentialStore。
    private var mcpPlatformTools: List<String>? = null
    private var mcpPlatformProbing = false
    private var mcpPlatformError: String? = null
    private var mcpPlatformCalling = false
    private var mcpPlatformCallTool: String? = null
    private var mcpPlatformCallSuccess: Boolean? = null
    private var mcpPlatformCallResult: String? = null

    /** WhereverCode 团队频道（P3，2026-11-11）：有界团队聊天。 */
    private lateinit var screenTeamChannel: View
    private lateinit var teamChannelController: TeamChannelController

    /** P3-MSG 三期（2026-11-20）：消息中心（@我 / 未读 / 任务回执聚合，只读）。 */
    private lateinit var screenMessageCenter: View
    private lateinit var messageCenterController: MessageCenterController
    /** 正在进行的消息中心刷新（后台线程）；进行中时新刷新跳过。 */
    @Volatile
    private var messageCenterRefreshRunning = false
    private var teamChannelFeed: McpChannelEventFeed? = null
    /**
     * 当前 feed 实际订阅的频道 id（推送主模式整改，2026-11-20）：feed 绑
     * 「当前打开的频道/私聊」，切换即重绑；与 [teamChannelActiveId] 的
     * 关系是——active 是用户正在看的，feedChannelId 是 WS 正在订的，
     * 两者应当一致，不一致时由 startTeamChannelFeed 重绑拉齐。
     */
    @Volatile
    private var teamChannelFeedChannelId: String? = null
    /** 频道消息（feed 推送 + 首轮轮询攒的，时间升序；最多留 100 条）。 */
    private val teamChannelMessages = mutableListOf<PlatformChannelMessage>()
    /** 消息缓冲所属频道；停止订阅时保留，换频道时清空。 */
    private var teamChannelBufferId: String? = null
    private val teamChannelOwnPostIds =
        java.util.Collections.synchronizedSet(mutableSetOf<String>())
    private val teamChannelSelfAgentIds =
        java.util.Collections.synchronizedSet(mutableSetOf<String>())

    /** 频道 feed 最近一次上报的连接状态（按频道记；设置摘要与频道页共用同一口径）。 */
    @Volatile
    private var teamChannelLastConnectionState: ChannelConnectionState? = null

    @Volatile
    private var teamChannelLastConnectionChannelId: String? = null
    /** 本会话已发轮次（发一条消息计一轮；上限见 TeamChatLimits.MAX_ROUNDS）。 */
    private var teamChannelRoundsUsed = 0
    /** 频道补全一期：本会话从频道显式派发的任务卡（回显用，任务本体在任务列表）。 */
    /**
     * 全量对齐批一：频道任务卡按频道持久化（关联卡带任务字段落盘，
     * 重启不丢；派发回显卡同账）。快照构建时用派单任务实时状态刷新卡面。
     */
    private val channelTaskCardsByChannel: MutableMap<String, MutableList<wherevercode.agent.core.team.ChannelTaskCard>> by lazy {
        wherevercode.agent.core.team.ChannelTaskCardStore.load(
            wherevercode.agent.core.team.ChannelTaskCardStore.fileIn(filesDir),
        )
    }

    private fun persistChannelTaskCards() {
        wherevercode.agent.core.team.ChannelTaskCardStore.save(
            wherevercode.agent.core.team.ChannelTaskCardStore.fileIn(filesDir),
            channelTaskCardsByChannel,
        )
    }

    /** 全量对齐批二：频道已移除文件 id 集合（按频道落盘，聚合时过滤）。 */
    private val removedChannelFilesByChannel: MutableMap<String, MutableSet<String>> by lazy {
        wherevercode.agent.core.team.ChannelRemovedFilesStore.load(
            wherevercode.agent.core.team.ChannelRemovedFilesStore.fileIn(filesDir),
        )
    }

    private fun removedChannelFilesFor(channelId: String): Set<String> =
        removedChannelFilesByChannel[channelId] ?: emptySet()

    private fun removeChannelFile(messageId: String) {
        val channelId = teamChannelFilesChannelId ?: return
        val set = removedChannelFilesByChannel.getOrPut(channelId) { mutableSetOf() }
        if (set.add(messageId)) {
            wherevercode.agent.core.team.ChannelRemovedFilesStore.save(
                wherevercode.agent.core.team.ChannelRemovedFilesStore.fileIn(filesDir),
                removedChannelFilesByChannel,
            )
        }
        refreshTeamChannel()
    }

    /** 当前频道的任务卡（以派单任务实时状态刷新标题/状态/负责人/轮次）。 */
    private fun channelTaskCardsFor(
        channelId: String,
        liveTasks: List<wherevercode.agent.ui.DispatchTaskItem>,
    ): List<wherevercode.agent.core.team.ChannelTaskCard> {
        val stored = synchronized(channelTaskCardsByChannel) {
            channelTaskCardsByChannel[channelId]?.toList().orEmpty()
        }
        if (stored.isEmpty()) return stored
        val liveById = liveTasks.associateBy { it.taskId }
        return stored.map { card ->
            val live = liveById[card.taskId] ?: return@map card
            card.copy(
                goal = live.title.ifBlank { card.goal },
                state = live.state,
                stateLabel = live.stateLabel,
                assigneeName = live.assigneeName,
                round = live.round,
            )
        }
    }
    /** 频道页一次性提示（发帖失败原因等；下次刷新时由快照带出）。 */
    private var teamChannelNotice: String? = null
    /** 频道补全二/三期：当前查看的频道（null = 端点默认频道；切换频道/私聊时置位）。 */
    @Volatile
    private var teamChannelActiveId: String? = null
    /** 私聊分段是否选中（方案 A 分段切换的状态在本机，不进服务端）。 */
    private var teamChannelDmMode = false
    /** 全量对齐批四：会话级「忽略消息」集合（与 iOS 内存态同口径，不落盘）。 */
    private val teamChannelIgnoredIds = mutableSetOf<String>()
    /** 全量对齐批四：已删除私聊集合（服务端删除成功后本地隐藏兜底，与 iOS 删除私聊同口径，不落盘）。 */
    private val teamChannelClosedDmIds = mutableSetOf<String>()
    /** 频道区第一层列表页（对齐 iOS，Funk 2026-11-25 批）：true = 列表层，点频道/私聊行才进对话层。 */
    private var teamChannelListMode = true
    /** 深链/消息中心直达对话时置位：showScreen 的频道分支消费一次，不把落点弹回列表层。 */
    private var teamChannelKeepConversation = false
    /** 最近一次从平台拉到的频道列表缓存（团队空间切换行与私聊列表共用）。 */
    private var teamChannelChannelsCache: List<ChannelSummary> = emptyList()

    /** 238：频道列表至少成功加载过一次（活动频道存在性校验的云端依据）。 */
    @Volatile
    private var teamChannelListLoaded = false
    /** 云端层频道缓存（237 切换面板用）：当前端点在云端时随列表刷新同步更新。 */
    private var teamChannelCloudCache: List<ChannelSummary> = emptyList()
    /** 频道内搜索状态（词 + 最近一次结果；null 结果 = 未在搜索）。 */
    private var teamChannelSearchQuery = ""
    private var teamChannelSearchResults: List<wherevercode.agent.core.agent.PlatformChannelMessage>? = null
    /** №12 历史浏览窗口（搜索跳原文/日期跳转；null = 实时消息）。 */
    private var teamChannelBrowseMessages: List<wherevercode.agent.core.agent.PlatformChannelMessage>? = null
    private var teamChannelBrowseHighlightId: String? = null
    private var teamChannelBrowseHasOlder = false
    private var teamChannelBrowseHasNewer = false
    /** 输入中信令：正在输入成员名称（零 token）。 */
    private var teamChannelTypingSender: String? = null
    /** 激活的自由话题根消息 id（非空时仅聚焦该话题串）。 */
    private var teamChannelActiveTopicRootId: String? = null
    /** 218 分段二（0 消息 1 文件 2 任务）与文件分段缓存（按频道 id）。 */
    private var teamChannelSectionTab = 0
    private var teamChannelFiles: List<wherevercode.agent.core.agent.PlatformChannelMessage> = emptyList()
    private var teamChannelFilesChannelId: String? = null
    private var teamChannelFilesLoaded = false
    /** 频道刷新在后台运行，期间收到的刷新请求合并为下一轮。 */
    private var teamChannelRefreshRunning = false
    private var teamChannelRefreshPending = false

    /** WhereverCode C2-3-R4 (v4.3-01)：顶栏是品牌行，不再有会话标题/大脑 pill；
     * 会话状态在聊天屏内，大脑状态在设置页大脑分节。 */

    /** 对话组件收敛：消息列表宿主（与频道页共用 MessageListView）。 */
    private lateinit var chatListHost: MessageListView
    /** 对话组件收敛：输入区（与频道页共用 ChatComposerView，STACKED）。 */
    private lateinit var chatComposer: ChatComposerView
    private lateinit var chatScroll: ScrollView
    private lateinit var messageList: LinearLayout
    private lateinit var inputPrompt: EditText
    /** WhereverCode Phase B C2（批 2）：发送按钮与 + 号按钮（输入状态驱动发送）。 */
    private lateinit var buttonSend: View
    private val dictateDraft = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        if (result.resultCode == RESULT_OK) {
            val words = result.data?.getStringArrayListExtra(android.speech.RecognizerIntent.EXTRA_RESULTS)?.firstOrNull()
            if (!words.isNullOrBlank()) inputPrompt.append(words)
        }
    }

    private val pairingScanLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        if (result.resultCode == RESULT_OK) {
            val text = result.data?.getStringExtra(PairingScanActivity.EXTRA_PAIRING_TEXT)
            if (!text.isNullOrBlank()) {
                val handPayload = HandPairingPayload.parse(text)
                if (handPayload != null) {
                    autoPairHandFromPayload(handPayload)
                } else {
                    redeemPairingText(text)
                }
            }
        }
    }


    /** P3: import a user-downloaded opencode tarball (no adb, no typing). */
    private val channelAttachmentLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri == null) return@registerForActivityResult
        uploadChannelAttachment(uri)
    }

    private val p3ImportLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri == null) return@registerForActivityResult
        Thread {
            try {
                val dst = File(filesDir, "p3-import.tar.gz")
                val tmp = File(filesDir, "p3-import.tar.gz.tmp")
                contentResolver.openInputStream(uri)?.use { input ->
                    tmp.outputStream().use { input.copyTo(it) }
                } ?: error("无法打开所选文件")
                require(tmp.length() > 0) { "所选文件为空（0 字节）" }
                if (dst.exists()) dst.delete()
                check(tmp.renameTo(dst)) { "导入文件落盘失败" }
                runOnUiThread {
                    val prefs = getSharedPreferences(HandHostService.PREFS, MODE_PRIVATE)
                    if (prefs.getBoolean("enabled", false)) {
                        toast("opencode 已导入，解压校验中")
                        HandHostService.prepareP3(this) { r ->
                            runOnUiThread {
                                toast("opencode $r")
                                bindLocalDeviceDiagnostics()
                            }
                        }
                    } else {
                        toast("opencode 已导入，开启本机当主机后校验")
                    }
                    bindLocalDeviceDiagnostics()
                }
            } catch (e: Exception) {
                runOnUiThread { toast("导入失败：${e.message}") }
            }
        }.start()
    }
    private lateinit var buttonPlus: View
    /** WhereverCode 按主流改（maintainer 2026-11-11）：“+”菜单附件——待发送的附件与输入框上方条带。 */
    private val pendingAttachments = mutableListOf<ChatAttachment>()
    private var pendingStrip: LinearLayout? = null
    private var pendingPhotoFile: File? = null
    private var pendingPhotoUri: Uri? = null
    private lateinit var takePhotoLauncher: ActivityResultLauncher<Uri>
    private lateinit var pickImageLauncher: ActivityResultLauncher<String>
    private lateinit var pickFileLauncher: ActivityResultLauncher<String>
    private lateinit var requestCameraPermissionLauncher: ActivityResultLauncher<String>
    /** WhereverCode 按主流改：网页搜索开关（SharedPreferences 持久化，默认关）。 */
    private val chatPrefs: SharedPreferences by lazy { getSharedPreferences(PREFS_CHAT, MODE_PRIVATE) }
    private var webSearchEnabled: Boolean = false
    /** WhereverCode C2-3-R1：输入行 Agent 选择器（原型图输入行，点开已有选 Agent 对话框）。 */
    private lateinit var buttonAgentSelect: TextView
    private lateinit var contextPill: TextView
    private lateinit var buttonTaskMark: TextView
    /** 设置清理 2（2026-11-11，Claude 标准）：聊天输入框里的当前大脑胶囊。 */
    private lateinit var brainCapsule: TextView
    /** 阶段 3（U4/U6）：审批等待条、聊天页内控制行、回到底部按钮。 */
    private lateinit var approvalBanner: TextView
    private lateinit var chatControls: View
    private lateinit var buttonChatPause: TextView
    private lateinit var buttonChatStop: TextView
    private lateinit var buttonChatResume: TextView
    /** WhereverCode C2-3-R1：控制行补齐改目标/控制台（照 v2-02，一行等宽 pill）。 */
    private lateinit var buttonChatChangeGoal: TextView
    private lateinit var buttonChatConsole: TextView
    private lateinit var buttonScrollBottom: TextView
    private lateinit var buttonScrollTop: TextView

    private lateinit var brainStatus: TextView
    private lateinit var brainDisplayNameView: TextView
    /** 直连 Agent 开关 chip（项目 chip 下方，仅远程设备 Agent 对话出现）。 */
    private lateinit var buttonDirectMode: TextView
    private lateinit var buttonModelSelect: TextView
    private lateinit var buttonSignInChatGpt: Button
    private lateinit var buttonSignOut: Button
    private lateinit var cloudflareStatus: TextView
    private lateinit var cfAccountId: EditText
    private lateinit var cfApiToken: EditText
    private lateinit var cfModel: EditText
    private lateinit var deepseekStatus: TextView
    private lateinit var dsBaseUrl: EditText
    private lateinit var dsModel: EditText
    private lateinit var dsApiKey: EditText
    private lateinit var deepseekModels: TextView
    /** Grok / Muse 席位 / Claude 大脑设置节。 */
    private lateinit var grokStatus: TextView
    private lateinit var grokBaseUrl: EditText
    private lateinit var grokModel: EditText
    private lateinit var grokApiKey: EditText
    private lateinit var grokModels: TextView
    private lateinit var museStatus: TextView
    private lateinit var museModel: EditText
    private lateinit var museModels: TextView
    private lateinit var claudeStatus: TextView
    private lateinit var claudeBaseUrl: EditText
    private lateinit var claudeModel: EditText
    private lateinit var claudeApiKey: EditText
    private lateinit var claudeModels: TextView
    /** git 家授权（2026-11-11）：设置页每站一行授权（GitHub / GitLab / Gitee）。 */
    private data class GitHostAuthRow(
        val host: GitHost,
        val statusView: TextView,
        val tokenInput: EditText,
        val saveButton: View,
        val clearButton: View,
    )

    private val gitHostAuthRows = mutableListOf<GitHostAuthRow>()

    /** 平台令牌（2026-11-12，maintainer：App 没有 token 生成按钮）：设置页“平台令牌”分节。 */
    private lateinit var platformTokenStatus: TextView
    private lateinit var platformTokenAgentId: EditText
    private lateinit var platformTokenName: EditText
    private lateinit var platformConnectionAddressField: EditText
    private lateinit var platformConnectionAddressState: TextView
    private lateinit var platformConnectionCredentialInput: EditText
    private lateinit var platformConnectionCredentialState: TextView
    private lateinit var platformConnectionChannelState: TextView
    private lateinit var platformManualChannelId: EditText
    private lateinit var platformConnectionSummaryAddress: TextView
    private lateinit var platformConnectionSummaryConnectionState: TextView
    private lateinit var platformConnectionSummaryCredentialState: TextView
    private lateinit var buttonDiscoverPlatforms: Button
    private lateinit var discoveredPlatformsContainer: LinearLayout
    private lateinit var discoveredPlatformsEmpty: TextView
    private lateinit var buttonPairingCode: Button
    private var discoveredPlatforms: List<DiscoveredPlatform> = emptyList()
    private var discoveryRunning: Boolean = false

    // WhereverCode C3-C：设置页大脑多模式登陆（统一列表 / SIWC 模型选择 /
    // 通用 MODEL_API 表单 / CLI 行 / 换号·取消）。
    private lateinit var brainListContainer: LinearLayout
    private lateinit var siwcModelStatus: TextView
    private lateinit var buttonRefreshSiwcModels: Button
    private lateinit var buttonPickSiwcModel: Button
    private lateinit var buttonSwitchChatGptAccount: Button
    private lateinit var buttonCancelSignIn: Button
    private lateinit var genericBrainLabel: EditText
    private lateinit var genericBaseUrl: EditText
    private lateinit var genericModel: EditText
    private lateinit var genericApiKey: EditText
    private lateinit var genericModels: TextView
    private lateinit var cliBrainSection: View
    private lateinit var cliBrainStatus: TextView
    private lateinit var cliBrainBinary: TextView
    private lateinit var cliBrainNote: TextView
    private lateinit var buttonVerifyCli: Button
    /** 设置清理 2（2026-11-11）：大脑高级配置折叠容器与开关。 */
    private lateinit var brainAdvancedContainer: View
    private lateinit var buttonBrainAdvanced: TextView
    private var siwcSigningIn = false
    private var siwcSignInCancelled = false
    /** 设备码登录进行中时为 true：用户点“取消登录”即停轮询。 */
    private var deviceCodeLoginCancelled = false
    private var siwcModels: List<String> = emptyList()
    /** 阶段 3（U6）：设置分节——工作区路径与关于版本。 */
    private lateinit var workspacePath: TextView
    private lateinit var workspaceAdvancedDetails: TextView
    private lateinit var buttonAdvancedInfo: TextView
    private lateinit var aboutVersion: TextView

    private lateinit var currentStatusDot: TextView
    private lateinit var currentStatusText: TextView
    private lateinit var currentStatusChip: TextView
    private lateinit var currentBrain: TextView
    private lateinit var currentStarted: TextView
    private lateinit var currentNote: TextView
    private lateinit var buttonPause: Button
    private lateinit var buttonStop: Button
    private lateinit var buttonChangeGoal: Button
    private lateinit var eventList: LinearLayout
    private lateinit var taskList: LinearLayout
    /** 270：任务中心与 iOS 对齐的来源/状态筛选。 */
    private var taskCenterScope = TaskCenterScope.LOCAL
    private var taskCenterFilter = TaskCenterFilter.ALL
    private lateinit var taskScopeLocal: TextView
    private lateinit var taskScopePlatform: TextView
    private lateinit var taskFilterAll: TextView
    private lateinit var taskFilterQueue: TextView
    private lateinit var taskFilterPending: TextView
    private lateinit var taskFilterHistory: TextView
    /** 阶段 3（U4）：任务页审批等待条 + 审批历史列表。 */
    private lateinit var taskApprovalBanner: TextView
    private lateinit var approvalHistoryList: LinearLayout
    private var lastApprovalHistorySig: String? = null

    /** 阶段 3（U4）：审批倒计时 ticker（1 秒一跳；仅运行中或有等待审批时续跑）。 */
    private val approvalHandler = Handler(Looper.getMainLooper())
    private var approvalTickerActive = false
    private val approvalTick = Runnable { tickApproval() }

    /** Dangerous hand action awaiting in-app human approval:
     * dialog shown once per confirmation id (exact action +
     * package); approve/reject are explicit human taps. */
    private var handConfirmDialogId: Long? = null
    private val handConfirmHandler = Handler(Looper.getMainLooper())
    private val handConfirmTick = Runnable { pollHandConfirmation() }

    private fun pollHandConfirmation() {
        if (isFinishing || isDestroyed) return
        val pending = ScreenLegHost.pendingHandConfirmationForHuman()
        if (pending == null) {
            handConfirmDialogId = null
        } else if (handConfirmDialogId != pending.id) {
            handConfirmDialogId = pending.id
            AlertDialog.Builder(this)
                .setTitle("危险动作待批准")
                .setMessage(
                    "动作：${pending.action}\n" +
                        "包名：${pending.packageName}\n" +
                        "批准后 60 秒内重试一次有效，一次性消费；" +
                        "拒绝后该动作不会执行。")
                .setCancelable(false)
                .setPositiveButton("批准一次") { _, _ ->
                    ScreenLegHost.approveHandConfirmationByHuman(
                        pending.id)
                    handConfirmDialogId = null
                }
                .setNegativeButton("拒绝") { _, _ ->
                    ScreenLegHost.rejectHandConfirmationByHuman(
                        pending.id)
                    handConfirmDialogId = null
                }
                .show()
        }
        handConfirmHandler.postDelayed(handConfirmTick, 1_000L)
    }

    /** 控制台自动刷新 ticker：控制台打开时每 5 秒重读一次快照，切走即停。 */
    private val consoleHandler = Handler(Looper.getMainLooper())
    private var consoleTickerActive = false
    private val consoleTick = Runnable { tickConsole() }

    /**
     * 控制台 WS 订阅（WhereverCode 控制台实时推送，2026-11-11）：
     * WS 只是加速器——事件到了立即刷新，不等 5 秒轮询；
     * 5 秒轮询 ticker 是安全网，永远保持运行（不关），WS 断了轮询照样
     * 每 5 秒更新，控制台绝不因此变空白。WS 状态只做内部状态，
     * 绝不据此在界面上写设备“在线/离线”。
     */
    private var consoleWsFeed: ConsoleWsFeed? = null

    private lateinit var agentList: LinearLayout
    private lateinit var deviceInfo: LinearLayout

    /** 阶段 3（A1 P1）：已添加的 Agent 记录（SharedPreferences 持久化）。 */
    private lateinit var agentStore: AgentStore

    /** 阶段 3（A1 P1）：Agent 连接测试（MODEL_API 走 /models，CLI 走 --version）。 */
    private lateinit var agentTester: AgentConnectionTester

    /** 密钥值只进 Keystore（与 BrainConfig 同款规则）。 */
    private val brainKeyStore by lazy { BrainKeyStore(applicationContext) }

    /**
     * 差异 9（B3）：独立模型存储（模型页专用）。与大脑存储彻底
     * 分家：模型页增删改只读写这里，设置页「大脑」分节只读大脑
     * 存储；运行时消费经 BrainComponents.runtimeConfigStore 合并。
     * 与装配层（BrainBootstrap.build）持有的实例是同一 prefs 文件。
     */
    private val modelConfigStore: ModelConfigStore by lazy { ModelConfigStore(applicationContext) }

    private lateinit var projectController: ProjectScreenController
    private lateinit var agentController: AgentScreenController
    /** Hand 自更新控制器（2026-11-12）：设备卡“更新 Hand”与设置页入口。 */
    private var handUpdateController: HandUpdateController? = null
    /** App 内置安装包的 Hand 版本（SHA-256 前 12 位），读不到为 ""。 */
    private var cachedBundledHandVersion: String? = null

    private var brainComponents: BrainBootstrap.BrainComponents? = null
    /** 阶段 1（U3）：任务列表自动刷新的去重签名（见 maybeRefreshTasks）。 */
    private var lastTaskRefreshSig: String? = null
    private val turnViews = LinkedHashMap<String, ChatTurnView>()
    private val turnRevisions = HashMap<String, Long>()
    private var welcomeView: View? = null
    private var lastTurnCount = 0
    /**
     * WhereverCode Phase B C2（批 2，第 3 步）：当前抽屉入口 id——路由状态的唯一
     * 来源，默认首页（新对话）。从设置页返回的上一个非设置入口记在
     * [lastEntry]。旧的 Tab int 状态（currentTab/lastTab/settingsVisible）
     * 已删除，不留两种状态源（方案 §1.2）。
     */
    private var currentEntry: String = DrawerController.ID_NEW_CONVERSATION
    private var consoleSubpageBackTarget: String? = null
    private var lastEntry: String = DrawerController.ID_NEW_CONVERSATION
    /** 阶段 3（U3/批 3a）：任务详情浮层（复用设置浮层的宿主模式）。 */
    private var taskDetailVisible = false
    private var taskDetailTaskId: String? = null
    private var pendingTaskDetailId: String? = null
    /** 2026-11-11（事件密度）：任务屏“运行事件”分组的展开状态（刷新后不丢）。 */
    private val expandedEventGroupKeys = mutableSetOf<String>()
    private var showAllEventGroups = false
    private lateinit var profileScreenController: ProfileScreenController
    private lateinit var privacyScreenController: PrivacyScreenController
    private lateinit var usageScreenController: UsageScreenController
    private lateinit var backupScreenController: SettingsBackupScreenController
    private lateinit var memoryScreenController: SettingsMemoryScreenController
    private lateinit var contextScreenController: SettingsTextScreenController
    private lateinit var personasScreenController: SettingsTextScreenController

    /** 当前盖在最上面的信息屏（个人资料/隐私与安全/用量）根布局；null = 没开。 */
    private var infoScreenRoot: View? = null

    private lateinit var taskDetailController: TaskDetailController
    /** 阶段 3（U5/批 3c）：会话列表（聊天 Tab 首屏）与是否在对话内。 */
    private lateinit var sessionListController: SessionListController
    private var inConversation = false
    /**
     * WhereverCode Phase B C2（批 2）：抽屉模型与视图。定制经 Room 持久化
     * （[RoomDrawerPrefsStore]）；[drawerPrefsStore] 为 null 表示
     * Room 打不开，抽屉用默认 10 项继续跑，不崩溃、不删库。
     */
    private val drawerController = DrawerController()
    private var drawerView: DrawerView? = null
    private var cachedRecentSessions: List<DrawerView.SessionItem> = emptyList()
    private var drawerPrefsStore: RoomDrawerPrefsStore? = null
    private var drawerOpen = false
    private lateinit var drawerContainer: android.widget.FrameLayout
    private lateinit var drawerScrim: View

    /** WhereverCode Phase B C2（批 2）：首页状态模型（问候开关、输入与发送状态机、+ 号菜单）。 */
    private val homeScreenController = HomeScreenController()
    /**
     * WhereverCode Phase B C2（批 3，R3）：首次使用引导三屏。模型 + 视图在
     * ui/OnboardingController.kt 与 ui/OnboardingView.kt；这里只做
     * 接线（首次启动才出现、持久化、3/3 真实状态、ADB 引导动作）。
     * 引导不是抽屉入口，不进 EntryRegistry；设置页不加“重新查看
     * 引导”回看入口（后续批次 TODO，见 maybeShowOnboarding）。
     */
    private val onboardingController by lazy {
        OnboardingController(
            SharedPrefsOnboardingStore(getSharedPreferences(PREFS_ONBOARDING, MODE_PRIVATE)),
        )
    }
    private var onboardingView: OnboardingView? = null
    /**
     * 阶段 3（U5/批 3c）：LAN 发现 + 配对。WhereverCode C1：配对记录已 Room 持久化
     * （BrainBootstrap.roomStoresOrMemory，经 BrainComponents.pairingTrustStore），
     * 重启后仍在。WhereverCode 加设备修复（2026-11-11）：不再按首次访问时大脑是
     * 否建好二选一缓存内存/ Room——大脑建好前配对先写内存，大脑建好
     * 后自动迁进 Room（见 MigratingPairingTrustStore）；旧写法首次
     * 访问即缓存内存，重启后配对全丢，是“添加设备不能用”的根因之一。
     */
    private val lanTransport by lazy { LanTransport(applicationContext) }
    private val pairingStore: PairingTrustStore by lazy {
        MigratingPairingTrustStore(resolvePersistent = { brainComponents?.pairingTrustStore })
    }
    private val pairingManager by lazy { PairingManager(pairingStore) }

    /**
     * 配对记录的内存快照（WhereverCode 修复，2026-11-11）：Room 默认禁止主线程
     * 查询（TaskDatabase.create 不开 allowMainThreadQueries），而对话
     * 路由判定跑在 UI 线程——旧代码在 UI 线程直接读 pairingStore，
     * Room 抛 IllegalStateException，被 resolveRemoteTarget 的
     * catch 当成“未配对”吞掉，于是同一台设备测试（后台线程）说可用、
     * 对话（UI 线程）说未配对。快照由后台线程刷新（见
     * refreshPairingSnapshot），UI 线程只读快照，不碰 Room。
     */
    private val pairingSnapshot = PairingSnapshotCache()
    private val brainLoading = AtomicBoolean(false)

    /**
     * 阶段 B（WhereverCode 紧急开发）：远端设备直连接线。
     *
     * - [remoteDeviceStore]：手动添加的远程设备（显示名/主机/端口）；
     * - [deviceIdentityStore]：本机设备身份（X25519 密钥对，私钥只进
     *   BrainKeyStore，见 DeviceIdentityStore）；
     * - [directTransport]：Tailnet 内明文 TCP 直连（无需 Tailscale SDK）；
     * - [remoteChatPort]：Hand 直连口（聊天/分派/控制共用）；
     * - [remoteControlSender]：ControlPlane 的远端控制投递；
     * - [remoteTaskPump]：排队里远程任务的认领 + 执行泵（组件加载后启动，
     *   onDestroy 停）。
     */
    private val remoteDeviceStore: RemoteDeviceStore by lazy {
        SharedPreferencesRemoteDeviceStore(applicationContext)
    }

    /**
     * 项目添加（WhereverCode 项目添加，2026-11-11）：项目 = 名 + 家（设备 + 文件夹），
     * 一个项目可以有多个家（主流模型：家的列表），源码留在家设备上，绝不克隆/复制
     * （复用老项目 device+project 模型，见 ProjectStore）。
     */
    private val projectStore: ProjectStore by lazy {
        SharedPreferencesProjectStore(applicationContext)
    }

    /** Verified Hand grant evidence is encrypted at rest and excludes credentials/raw envelopes. */
    private val handAuthorizationReceipts by lazy {
        KeystoreProjectFolderAuthorizationReceiptStore.create(applicationContext)
    }

    /**
     * git 家（2026-11-11）：家可以是 GitHub / GitLab / Gitee 仓库本身。
     * 授权存在本机 Keystore，用户自己在 App 里填，绝不经过聊天。
     * Agent 经 [GitHostProjectPort] 调该站 API 读/改/推分支/开 PR
     * （GitLab 叫合并请求）。
     */
    private val gitHostCredentialStore: GitHostCredentialStore by lazy {
        KeystoreGitHostCredentialStore.create(applicationContext)
    }
    private val gitHostProjectPort: GitHostProjectPort by lazy {
        GitHostProjectPort(credentialStore = gitHostCredentialStore)
    }

    /**
     * GitHub 闭环（2026-11-11）：聊天项目 = 最后在项目页打开的项目。
     * 只存项目 id（SharedPreferences `wherevercode_chat`，重启后仍记得）；
     * 新对话保留上次的项目（2026-11-11 修：之前新对话清空绑定，maintainer
     * 开新对话发测试消息时绑定被悄悄清掉，聊天里又没选项目入口，直接
     * 卡死；见 ChatProjectBinding.onNewConversation）。git 家的任
     * 务由大脑经该站 API 执行，见 [resolveChatGitHostProject]。
     */
    private val chatProjectBinding: ChatProjectBinding by lazy {
        ChatProjectBinding(
            load = {
                try {
                    getSharedPreferences("wherevercode_chat", MODE_PRIVATE)
                        .getString("chat_project_id", null)
                } catch (_: Exception) {
                    null
                }
            },
            save = { id ->
                try {
                    getSharedPreferences("wherevercode_chat", MODE_PRIVATE).edit()
                        .putString("chat_project_id", id).apply()
                } catch (_: Exception) {
                    // 存不住也不挡对话：内存里的值仍有效。
                }
            },
        )
    }

    /** 远端文件夹选择器（Hand list；列出失败时如实报错，不存假项目）。 */
    private val remoteFolderPicker: RemoteFolderPicker by lazy {
        RemoteFolderPicker(this) { target, relativePath, callback ->
            listRemoteFolderEntries(target, relativePath, callback)
        }
    }
    private val deviceIdentityStore by lazy {
        DeviceIdentityStore(object : KeyValueSecrets {
            override fun get(ref: String): String? = brainKeyStore.getSecret(ref)
            override fun put(ref: String, value: String) = brainKeyStore.putSecret(ref, value)
        })
    }
    // NAT 打洞向中继注册需本机 device id：现取身份（与 hello 自报同一 id）。
    private val directTransport by lazy {
        DirectTransport(ownDeviceIdProvider = { deviceIdentityStore.getOrCreate().deviceId })
    }
    private val remoteChatPort: RemoteAgentChatPort by lazy {
        val identity = deviceIdentityStore.getOrCreate()
        HandRemoteAgentChatPort(
            transport = directTransport,
            ownDeviceId = identity.deviceId,
            ownKeyPair = DeviceKeys.KeyPair(identity.publicKey, identity.privateKey),
            trustChecker = pairingManager,
        )
    }
    private val remoteControlSender by lazy { HandRemoteControlSender(remoteChatPort) }
    private var remoteTaskPump: RemoteTaskPump? = null
    /**
     * P2：每任务最近一次机械检查结果（内存，重启即丢；审查 verdict 行
     * 里另有快照）。详情页“通过审查”须先有它且无 FAILED 才放行。
     */
    private val lastMechanicalByTask = HashMap<String, MechanicalCheckResult>()

    /**
     * 阶段 C（WhereverCode 紧急开发）：Manus 聊天桥接。Key 在调用时现取
     * （authRef → BrainKeyStore），绝不缓存、不记日志、不进记录；
     * 任务 id 持久化在 SharedPreferences（跟进同一任务用）。
     */
    private val manusChatPort: ManusChatPort by lazy {
        ManusChatBridge(
            adapter = ManusTaskAdapter(),
            apiKeyProvider = { agent -> agent.authRef?.let { brainKeyStore.getSecret(it) } },
            taskIdStore = SharedPreferencesManusTaskIdStore(applicationContext),
            // 回复落在非 assistant_message 字段时记一条诊断（不静默丢掉）。
            onDiagnostic = { android.util.Log.d("ManusChatBridge", SecretRedactor.redact(it)) },
        )
    }

    /** 阶段 C：该 Manus Agent 是否已配置 API Key（Keystore 里有值）。 */
    private fun isManusConfigured(agent: AgentRecord): Boolean =
        ManusTaskAdapter.isManusRecord(agent) &&
            agent.authRef?.let { brainKeyStore.getSecret(it) } != null

    /**
     * 平台 Agent 凭证存储（WhereverCode，2026-11-11）：App 的平台凭证（App 在
     * 平台上注册的 Agent 的 Bearer 令牌）+ 每平台 Agent 的 webhook
     * 签名密钥，全走本机 Keystore，绝不进记录、不进日志。
     */
    private val platformCredentialStore: PlatformAgentCredentialStore by lazy {
        PlatformAgentCredentialStore.create(applicationContext)
    }
    private val platformConnectionStore: PlatformConnectionStore by lazy {
        PlatformConnectionStore(applicationContext)
    }

    /**
     * 网页版 Agent 席位（2026-11-28，与 iOS 同构）：记录在
     * [WebSeatStore]、令牌只进 Keystore；引擎在前台跑、退后台
     * 停转如实标「休息中」；管理页与浏览器页在 [WebSeatManager]。
     */
    private val webSeatStore: WebSeatStore by lazy {
        WebSeatStore(
            applicationContext,
            { BrainKeyStoreAgentSecretStore(brainKeyStore) },
        )
    }
    private val webSeatHost: WebSeatHost by lazy { WebSeatHost(this) }
    private val webSeatEngineDelegate = lazy {
        WebSeatEngine(
            store = webSeatStore,
            host = webSeatHost,
            endpointProvider = { PlatformAgent.mcpEndpoint(resolvedPlatformHost()) },
            appTransportProvider = {
                if (platformCredentialStore.loadPlatformToken() != null) mcpPlatformTransport() else null
            },
            agentStore = agentStore,
        )
    }
    private val webSeatEngine: WebSeatEngine
        by webSeatEngineDelegate
    private val webSeatManager: WebSeatManager by lazy {
        WebSeatManager(
            activity = this,
            engine = webSeatEngine,
            store = webSeatStore,
            host = webSeatHost,
            appTransportProvider = {
                if (platformCredentialStore.loadPlatformToken() != null) mcpPlatformTransport() else null
            },
        )
    }
    private val seatPoolManager: SeatPoolManager by lazy {
        SeatPoolManager(this) {
            if (platformCredentialStore.loadPlatformToken() == null) {
                null
            } else {
                SeatPoolRepository(mcpPlatformTransport())
            }
        }
    }

    /** 云端 Agent 凭证存储（WhereverCode，2026-11-11）：每云端 Agent 一把随机 Bearer 钥匙，只存本机 Keystore。 */
    private val cloudCredentialStore: CloudAgentCredentialStore by lazy {
        CloudAgentCredentialStore.create(applicationContext)
    }

    /**
     * 平台 Agent 聊天桥接（WhereverCode，2026-11-11）。平台凭证在调用时现取
     * （Keystore 固定引用名），绝不缓存、不记日志、不进记录；只发
     * 任务消息，不传代码、不推代码。
     */
    private val platformChatPort: PlatformChatPort by lazy {
        PlatformAgentChatBridge(
            tokenProvider = { platformCredentialStore.loadPlatformToken() },
            cursorStore = SharedPreferencesPlatformReplyCursorStore(applicationContext),
        )
    }

    /** 该平台 Agent 是否已配置平台凭证（Keystore 里有 App 的平台凭证）。 */
    private fun isPlatformAgentConfigured(agent: AgentRecord): Boolean =
        PlatformAgent.isPlatformAgentRecord(agent) &&
            platformCredentialStore.loadPlatformToken() != null

    /**
     * 网页席位聊天桥接（WhereverCode，2026-11-29）：对话消息借机主自己的平台
     * 连接发进席位私聊、轮询私聊收回复。传输现取现用，平台没连好
     * 时给 null，桥里如实失败。
     */
    private val webSeatChatPort: PlatformChatPort by lazy {
        wherevercode.agent.core.webseat.WebSeatChatBridge(
            transportProvider = {
                if (platformCredentialStore.loadPlatformToken() != null) mcpPlatformTransport() else null
            },
        )
    }

    /** 该网页席位能否对话（App 平台连接已配好凭证）。 */
    private fun isWebSeatConfigured(agent: AgentRecord): Boolean =
        wherevercode.agent.core.agent.WebSeatAgent.isWebSeatRecord(agent) &&
            platformCredentialStore.loadPlatformToken() != null

    /**
     * 平台 Agent 连接探针（WhereverCode，2026-11-11）：只读探查平台频道一页
     * 消息，不发消息、不唤醒对方。调用方在后台线程调用（见
     * testAgentConnection）；401/403 单独报凭证被拒，其他失败报原因。
     */
    private fun probePlatformAgent(record: AgentRecord): PlatformProbeResult {
        val token = platformCredentialStore.loadPlatformToken()
            ?: return PlatformProbeResult.Unreachable("未配置平台凭证：请先在平台 Agent 表单的平台凭证栏填入 App 的平台凭证。")
        val channelId = PlatformAgent.effectiveChannelId(record.platformChannelId)
        val transport = PlatformChannelMcpTransport(
            tokenProvider = { token },
            endpoint = PlatformAgent.mcpEndpoint(record.platformHost),
        )
        return try {
            kotlinx.coroutines.runBlocking { transport.pollMessages(channelId, null, 1) }
            PlatformProbeResult.ChannelReadable
        } catch (e: Exception) {
            val message = e.message.orEmpty()
            if ("401" in message || "403" in message) PlatformProbeResult.Unauthorized
            else PlatformProbeResult.Unreachable(message.ifBlank { "未知错误" }.take(200))
        }
    }

    /**
     * 阶段 B：由 Agent 记录找到它的远端目标（设备已配对才返回，否则 null）。
     *
     * WhereverCode 修复（2026-11-11）：配对记录改读内存快照 [pairingSnapshot]，
     * 不再在 UI 线程直读 [pairingStore]。根因——Room 默认禁止主线程
     * 查询（TaskDatabase.create 不开 allowMainThreadQueries），而本
     * 方法经横幅/发送跑在 UI 线程：旧代码的 pairingStore.load 在 UI
     * 线程抛 IllegalStateException，被这里的 catch 当成“未配对”吞
     * 掉；同一台设备，测试在后台线程读库能通过，对话在 UI 线程读库
     * 永远失败。快照由后台线程刷新（refreshPairingSnapshot）。
     * 另：旧代码的 pairingManager.isTrusted 二次读库是空转——它拿
     * 记录里的指纹跟记录自己比，恒真；本轮改判对方公钥非空（建
     * HandClient 真正需要的条件，与 blockedReason 口径统一），判定
     * 本身见纯函数 resolveRemoteTargetFromRecords。
     *
     * WhereverCode 跨设备开发（2026-11-12，A3）：[projectId] 非空时派活文件夹
     * 取该项目在目标设备上的检出文件夹（[resolveDispatchFolderForProject]）；
     * 无检出时回落 Agent 文件夹并在 target.folderSource 上标明。
     * projectId 为空时即今日行为（Agent 文件夹）。调用方传任务时传
     * `task.projectId`；只有当前聊天绑定可用时（如远端聊天轮次）传
     * 绑定。注意：这里不自动取当前聊天绑定——浏览文件夹等非执行用途
     * 也走本函数，自动取绑定会把浏览的相对路径算错；绑定只由各调用
     * 方显式传入。
     */
    private fun resolveRemoteTarget(agent: AgentRecord, projectId: String? = null): RemoteTarget? {
        val deviceId = agent.deviceId ?: return null
        val device = try {
            remoteDeviceStore.getDevice(deviceId)
        } catch (_: Exception) {
            null
        } ?: return null
        val record = pairingSnapshot.load(deviceId)
        val folderOverride = try {
            when (val result = resolveDispatchFolderForProject(projectStore, projectId, agent)) {
                is DispatchFolderResult.Resolved -> result.folder
                // D7 的“不可派”只由任务泵执行（留 queued + needs_attention）；
                // 聊天/流水线/扇出/中转等无任务可留队的调用方仍回落
                // Agent 文件夹（今日行为），不把对话也拦下来。
                is DispatchFolderResult.NotDispatchable -> null
                null -> null
            }
        } catch (_: Exception) {
            null
        }
        val target = resolveRemoteTargetFromRecords(agent, device, record, folderOverride)
        if (target == null) {
            Log.d(
                "RemoteTarget",
                "resolveRemoteTarget null: agent=${agent.agentId} deviceId=$deviceId " +
                    "pairingState=${record?.state} " +
                    "peerKey=${record?.peerPublicKey != null} " +
                    "folderBlank=${agent.deviceFolder.isNullOrBlank()}",
            )
        }
        return target
    }

    /** 当前聊天绑定的项目 id（取不到时 null；调用方传给解析函数作 projectId）。 */
    private fun currentChatProjectId(): String? = try {
        chatViewModel.currentProjectId()
    } catch (_: Exception) {
        null
    }

    /** 阶段 B：该 Agent 是否已接入远端（路由判定用，与 resolveRemoteTarget 同口径）。 */
    private fun isRemoteAgent(agent: AgentRecord): Boolean = resolveRemoteTarget(agent) != null

    /**
     * 后台刷一遍配对快照（WhereverCode 修复，2026-11-11）。Room I/O 只能在后台
     * 线程做；刷完回到 UI 线程刷新一次路由横幅，让“未接入”在配对
     * 实际已就绪时自己翻过来。任何线程都可调。
     */
    private fun refreshPairingSnapshot() {
        Thread {
            try {
                pairingSnapshot.refresh(pairingStore)
            } catch (_: Exception) {
                return@Thread
            }
            // 2026-11-11 真机根因：旧存储记录没有 capabilities 键，
            // projectHost 缺省 false 会把真能托管的设备挡在加项目门外。
            // 已配对 CONFIRMED 的设备就是一台 Hand 服务端（配对只在
            // hello 成功后确认），给它补上 Hand 能力位，让存储收敛到
            // 真实。回填失败不影响快照本身。
            try {
                backfillHandCapabilities()
            } catch (_: Exception) {
                // 忽略：下次刷新时再试。
            }
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                updateChatRouteBanner()
            }
        }.start()
    }

    /**
     * 回填 Hand 能力位（2026-11-11 真机根因，K70）：存储记录是全缺省
     * 能力位（没有 capabilities 键）但配对已 CONFIRMED 的设备，补上
     * [handServerCapabilities]。只补已确认配对的——未配对/待确认/已拒
     * 绝的设备不动，不伪造能力。
     */
    private fun backfillHandCapabilities() {
        val devices = try {
            remoteDeviceStore.listDevices()
        } catch (_: Exception) {
            return
        }
        for (device in devices) {
            if (device.capabilities != HostCapabilities()) continue
            val record = pairingSnapshot.load(device.deviceId) ?: continue
            if (record.state != PairingState.CONFIRMED) continue
            val updated = device.copy(
                capabilities = handServerCapabilities(),
                protocolCapabilities = handServerProtocolCapabilities(),
            )
            try {
                remoteDeviceStore.saveDevice(updated)
            } catch (_: Exception) {
                // 保留旧记录：门已不靠静态位，下次刷新时再试。
            }
        }
    }

    /**
     * 远端 Agent 路由报“未接入”后的后台重验（WhereverCode 修复，2026-11-11）。
     * 对话判定只信本地快照；快照若因启动窗口/陈旧而缺记录，即使用户
     * 的配对实际在库里，发送也会被拒。本方法用测试同款探针
     * （probeRemoteDeviceAgent：读库 + live hello）重验一次，并刷
     * 新快照：探针说 Available 且路由翻转为可达时，刷新横幅并提示
     * 用户重新发送。探针只读不写，不新建任何信任；配对记录缺失时
     * verdict 不变，用户仍须先走配对流程。
     */
    private fun reverifyRemoteAgent(agent: AgentRecord) {
        Thread {
            val probe = try {
                probeRemoteDeviceAgent(agent)
            } catch (_: Exception) {
                null
            }
            try {
                pairingSnapshot.refresh(pairingStore)
            } catch (_: Exception) {
                // 快照失败不影响重验结论；下次刷新/发送时再试。
            }
            if (probe is DeviceProbeResult.Available) {
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    if (isRemoteAgent(agent)) {
                        updateChatRouteBanner()
                        toast("已重新核对：${agent.displayName} 已接入，可以重新发送。")
                    }
                }
            }
        }.start()
    }

    /**
     * 阶段 B：由分派任务的 assignedAgentId 找到它的远端目标（ControlPlane/泵共用）。
     * [task] 非空时按任务的 projectId 解析派活文件夹（WhereverCode 跨设备开发，
     * 2026-11-12，A3）；为空时沿用 Agent 文件夹。ControlPlane 与流水线
     * 调用方无任务上下文，传空即今日行为（控制指令按 task_id 找在途执行，
     * folder 只须是已授权文件夹）。
     */
    private fun resolveRemoteTargetForMember(agentId: String?, task: TaskRecord? = null): RemoteTarget? {
        if (agentId == null) return null
        val agent = try {
            agentStore.getAgent(agentId)
        } catch (_: Exception) {
            null
        } ?: return null
        return resolveRemoteTarget(agent, task?.projectId)
    }

    /** 阶段 B：该成员是否属于远程设备（泵的取活判定用）。 */
    private fun isRemoteMember(agentId: String): Boolean {
        return try {
            agentStore.getAgent(agentId)?.deviceId != null
        } catch (_: Exception) {
            false
        }
    }

    /**
     * P2 自动执行（2026-11-11）：远端审查者候选——agentStore 里已配对
     * 设备、且能解析到远端目标的 Agent。解析不到目标的不进候选（审查
     * 者选不到它，runner 如实报无审查者可用，不编一个）。本机大脑候选
     * 由 BrainBootstrap 从已配置大脑里取，不在这里。
     */
    private fun pipelineRemoteReviewerCandidates(): List<PipelineOrchestrator.ReviewerCandidate> {
        val out = ArrayList<PipelineOrchestrator.ReviewerCandidate>()
        try {
            agentStore.listAgents().forEach { agent ->
                // Agent 开关（2026-11-12）：停用的 Agent 不做审查者候选。
                if (!agent.enabled) return@forEach
                val deviceId = agent.deviceId ?: return@forEach
                if (resolveRemoteTargetForMember(agent.agentId) == null) return@forEach
                out += PipelineOrchestrator.ReviewerCandidate(
                    agentId = agent.agentId,
                    deviceId = deviceId,
                    label = agent.displayName,
                )
            }
        } catch (_: Exception) {
            // 候选读失败：只剩本机大脑候选，不杀 runner。
        }
        return out
    }

    private val themePrefs by lazy { getSharedPreferences("ui_v2_theme", MODE_PRIVATE) }
    private val lanPrefs by lazy { getSharedPreferences("lan_platform", MODE_PRIVATE) }
    private val brainNamePrefs by lazy { getSharedPreferences(BrainDisplayName.PREFS_FILE, MODE_PRIVATE) }

    override fun onCreate(savedInstanceState: Bundle?) {
        applyStoredTheme()
        super.onCreate(savedInstanceState)
        // 频道三层一期·本地层：装好 App 内嵌的本地平台（零配置频道底座），
        // 必须赶在任何频道链路调用之前。
        LocalPlatform.install(applicationContext)
        // 内网层（二期）：上次开着就随启动恢复监听；进程被杀服务即停，
        // 设置页状态如实显示，不假装常驻。
        if (lanPrefs.getBoolean("service_enabled", false)) {
            LocalPlatform.startLanServer()
        }
        // 跨设备层（三期）：有平台凭证就武装席位上行（云端派单落本地、
        // 本地事件回流云端镜像）；没配凭证就不连，不假装在线。
        LocalPlatform.armSeatUplink(applicationContext)
        // 入站 Webhook 本机监听：上次在控制 → Webhook 页设过端口就
        // 随启动恢复（console_prefs/webhook_port）；没设过不开，
        // 不占端口。进程被杀监听即停，下次启动再恢复。
        restoreWebhookListener()
        setContentView(R.layout.activity_main)
        // Dangerous hand confirmation UI: poll for a pending
        // request and surface approve/reject in-app.
        window.decorView.post { pollHandConfirmation() }
        // 70 屏旗舰导航深链（双端组装第一轮）：FlagshipActivity 经 extra 指定
        // 要打开的既有入口；等首帧后再分发，保证各屏控制器已绑定完成。
        window.decorView.post { handleFlagshipEntryIntent(intent) }
        window.decorView.post { handleSupervisionTaskDetailIntent(intent) }
        window.decorView.post { handleSupervisionPendingApprovalsIntent(intent) }
        window.decorView.post { handleChannelDeepLink(intent) }
        window.decorView.post { handlePairingDeepLink(intent) }
        // WhereverCode 按主流改（maintainer 2026-11-11）：“+”菜单附件选择器与相机权限。
        // 必须在 onCreate 里注册（Activity 结果回调的注册点）。
        registerAttachmentLaunchers()
        webSearchEnabled = chatPrefs.getBoolean(KEY_WEB_SEARCH_ENABLED, false)
        bindShell()
        inflateScreens()
        bindChat()
        bindProjects()
        bindTasks()
        bindAgents()
        bindSettings()
        bindModels()
        bindDrawer()
        loadDrawerPrefs()
        // GitHub 闭环（2026-11-11）：恢复上次的聊天项目（重启后仍记得）。
        loadChatProjectId()

        runtime = RuntimeEnv(applicationContext)
        runner = AgentRunner(applicationContext, runtime)
        toolApprovalGate.attach(this)
        startService(Intent(this, AgentService::class.java))
        // 原生 Hand 阶段1：启动决策走 HandRuntime——用户停止落盘后
        // 重启不自动拉起；enabled 且未停止才拉前台服务。
        val handHostPrefs = getSharedPreferences(HandHostService.PREFS, MODE_PRIVATE)
        if (HandRuntime.onAppStart(
                enabledPersisted = handHostPrefs.getBoolean(HandHostService.KEY_ENABLED, false),
                userStoppedPersisted = handHostPrefs.getBoolean(HandHostService.KEY_USER_STOPPED, false),
            )
        ) {
            startService(Intent(this, HandHostService::class.java))
        }

        chatViewModel = ViewModelProvider(this)[ChatViewModel::class.java]
        chatViewModel.attachRunner(runner)
        // git 家（2026-11-11）：聊天项目的 git 家提供方；新对话
        // 保留上次的项目绑定（ChatProjectBinding.onNewConversation 故意
        // 不清空，之前清掉是 bug，见 ChatProjectBinding）。
        chatViewModel.gitHostProjectRefProvider = ::resolveChatGitHostRef
        // WhereverCode 跨设备开发（2026-11-12，派活丢绑定根因）：当前聊天绑定的
        // 项目 id（全局聊天绑定）。会话级绑定缺失时 currentProjectId()
        // 回落到它，派活才带得上项目；两个都没有时返回 null（走回落）。
        chatViewModel.chatProjectIdProvider = { chatProjectBinding.projectId }
        // WhereverCode 跨设备开发（2026-11-12，D4）：远端轮次回落时时间线备注的
        // 项目名来源；查不到时 ViewModel 用项目 id，未绑定时写“未绑定项目”。
        chatViewModel.projectNameProvider = { projectId ->
            try {
                projectStore.getProject(projectId)?.name
            } catch (_: Exception) {
                null
            }
        }
        chatViewModel.onNewConversation = { chatProjectBinding.onNewConversation() }
        // WhereverCode C2-3-R4c：大脑显示名（默认 WhereverCode）同步到默认会话标签
        // 与会话列表行名；设置页行值在 bindSettings 里已绑，这里只同步标签。
        applyBrainDisplayName()
        // 阶段 3（U1）：默认会话快照——轮次结束时保存，启动时恢复。
        chatViewModel.onTurnFinished = {
            if (chatViewModel.isDefaultSession()) {
                chatHistoryStore.save(chatViewModel.defaultTurns())
                // WhereverCode C3 chat-bugfix：记下默认会话 id，重启后从 Room 恢复
                // 完整历史；快照是回退（修前建的对话没有 id）。
                chatViewModel.currentSessionId()?.let { chatHistoryStore.saveCurrentSessionId(it) }
            }
        }
        // 主流补齐（2026-11-11）：会话 → 项目绑定持久化。
        // 绑定变化时写 ChatHistoryStore；启动时恢复（会话切回来还能看到它挂的项目）。
        chatViewModel.onSessionProjectsChanged = { bindings ->
            chatHistoryStore.saveSessionProjects(bindings)
        }
        chatViewModel.restoreSessionProjects(chatHistoryStore.loadSessionProjects())
        // 大脑/Agent 边界（maintainer 2026-11-12）：会话 → 直连 Agent 开关持久化。
        // 开关变化时写 ChatHistoryStore；启动时恢复（会话切回来开关还在）。
        chatViewModel.onConversationContinuityChanged = { modes ->
            chatHistoryStore.saveConversationContinuity(modes)
        }
        chatViewModel.restoreConversationContinuity(chatHistoryStore.loadConversationContinuity())
        // 通用模型切换（ACP）：按 Agent 的模型选择持久化与恢复。
        chatViewModel.onAcpModelChoiceChanged = { choices ->
            chatHistoryStore.saveAcpModelChoices(choices)
        }
        chatViewModel.restoreAcpModelChoices(chatHistoryStore.loadAcpModelChoices())
        chatViewModel.state.observe(this) { state ->
            renderChat(state)
            updateChatRouteBanner()
            // WhereverCode C2（批 2）：轮次到终态时才 finishSend（方案 §1.5 的决定：
            // 不在 beginSend 后立即 finishSend，避免“发送中”一闪而过；
            // 输入框早已在发送接受时清空，这里只同步模型状态，并把
            // 发送中用户又敲的字（仍在输入框里）写回模型，不丢字）。
            if (homeScreenController.state().isSending && !state.running) {
                homeScreenController.finishSend()
                homeScreenController.setInput(inputPrompt.text.toString())
                updateSendButton()
            }
            updateTaskStatus(state)
            maybeRefreshTasks(state)
        }
        // WhereverCode C2（批 2，第 3 步）：旋转恢复当前抽屉入口（String）+ 是否在
        // 对话内；进程被杀后重开时 savedInstanceState 为空，自然落首页。
        val startEntry = savedInstanceState?.getString(KEY_ENTRY)
            ?: DrawerController.ID_NEW_CONVERSATION
        inConversation = savedInstanceState?.getBoolean(KEY_IN_CONVERSATION, false) ?: false
        pendingTaskDetailId = savedInstanceState?.getString(KEY_TASK_DETAIL)
        showEntry(startEntry)
        loadBrainComponents()
        maybeShowOnboarding(savedInstanceState?.getString(KEY_ONBOARDING_STEP))
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putString(KEY_ENTRY, currentEntry)
        outState.putBoolean(KEY_IN_CONVERSATION, inConversation)
        taskDetailTaskId?.let { outState.putString(KEY_TASK_DETAIL, it) }
        onboardingView?.let { outState.putString(KEY_ONBOARDING_STEP, onboardingController.step().name) }
        super.onSaveInstanceState(outState)
    }

    // ------------------------------------------------------------------
    // Shell / navigation
    // ------------------------------------------------------------------

    private fun bindShell() {
        screenContainer = findViewById(R.id.screenContainer)
        drawerContainer = findViewById(R.id.drawerContainer)
        drawerScrim = findViewById(R.id.drawerScrim)
        drawerScrim.setOnClickListener { closeDrawer() }
        findViewById<View>(R.id.buttonMenu).setOnClickListener { openDrawer() }
        // WhereverCode C2-3-R1c：顶栏搜索（v4.3-01）→ 会话（真实入口）。
        findViewById<View>(R.id.buttonSearch).setOnClickListener {
            showEntry(DrawerController.ID_HISTORY_SEARCH)
        }
        // Historical resource id retained; this is the real new-conversation action.
        findViewById<View>(R.id.buttonBell).setOnClickListener {
            newConversationAndShow()
        }
    }

    // ------------------------------------------------------------------
    // Drawer (WhereverCode Phase B C2, batch 2)
    // ------------------------------------------------------------------

    private fun bindDrawer() {
        drawerView = DrawerView(
            this,
            drawerController,
            onEntrySelected = { id -> onDrawerEntrySelected(id) },
            onPrefsChanged = { saveDrawerPrefs() },
            activeTargetProvider = { currentEntry },
            userLabelProvider = { "开发者" },
            themeLabelProvider = { currentThemeLabel() },
            recentSessionsProvider = { cachedRecentSessions },
            onDeleteSession = { sessionId -> confirmDeleteSession(sessionId, "") },
            onNewConversation = { newConversationAndShow() },
        ).also { view ->
            drawerContainer.addView(view.root)
        }
        drawerContainer.visibility = View.GONE
        drawerContainer.post {
            drawerContainer.translationX = -drawerContainer.width.toFloat()
        }
    }

    /**
     * 后台读抽屉定制：读到之前先渲染默认 10 项，读到后再
     * applyPrefs() + 刷新抽屉（定制晚到可接受，不得为等持久化阻塞
     * 首屏）。Room 打不开时用默认 10 项继续跑，当次定制不持久化。
     *
     * 注意：这里单独建一个 TaskDatabase 实例。BrainComponents 不
     * 暴露数据库（BrainBootstrap 是 C1 文件，批 2 不碰）；同一进程
     * 内多个 Room 实例共用一个库文件是 Room 支持的做法，抽屉定制
     * 只经过这一个实例读写，不与大脑实例的缓存互相干扰。
     */
    private fun loadDrawerPrefs() {
        Thread {
            val store = try {
                RoomDrawerPrefsStore(TaskDatabase.create(applicationContext))
            } catch (_: Exception) {
                null
            }
            val prefs = try {
                store?.load()
            } catch (_: Exception) {
                null
            }
            runOnUiThread {
                if (store != null && prefs != null) {
                    drawerPrefsStore = store
                    drawerController.applyPrefs(prefs)
                }
                drawerView?.refresh()
            }
        }.start()
    }

    private fun saveDrawerPrefs() {
        val store = drawerPrefsStore ?: return
        val prefs = drawerController.toPrefs()
        Thread {
            try {
                store.save(prefs)
            } catch (_: Exception) {
                // 下一次定制再重试；抽屉在内存模型上继续跑，绝不崩溃。
            }
        }.start()
    }

    private fun openDrawer() {
        if (drawerOpen) return
        drawerOpen = true
        refreshSessionList()
        drawerView?.refresh()
        refreshDrawerBadges()
        drawerContainer.visibility = View.VISIBLE
        drawerScrim.visibility = View.VISIBLE
        drawerScrim.alpha = 0f
        drawerContainer.post {
            drawerContainer.animate().translationX(0f).setDuration(220).start()
        }
        drawerScrim.animate().alpha(1f).setDuration(220).start()
    }

    private fun closeDrawer() {
        if (!drawerOpen) return
        drawerOpen = false
        drawerScrim.animate().alpha(0f).setDuration(200).start()
        drawerContainer.animate()
            .translationX(-drawerContainer.width.toFloat())
            .setDuration(200)
            .withEndAction {
                if (!drawerOpen) {
                    drawerContainer.visibility = View.GONE
                    drawerScrim.visibility = View.GONE
                }
            }
            .start()
    }

    /**
     * WhereverCode Phase B C2（批 3，R2）：抽屉入口点按——入口 id 是注册表 id
     * （见 [EntryRegistry]），不再是旧扁平抽屉的 10 项 id。
     * 待开发：只 toast 提示，不关抽屉、不伪装已实现。已实现：对话
     * （→新对话动作，建新对话再回首页）；“界面与主题”走
     * [openRegistryEntry] 的 ACTION 分支调 cycleTheme()；其余按
     * 注册表目标路由（见 showEntry）。注册表外的控制器 id（嵌套
     * 的自定义入口）按旧路由兜底。
     */
    private fun onDrawerEntrySelected(registryId: String) {
        if (registryId == "drawer_close") {
            closeDrawer()
            return
        }
        if (registryId.startsWith("session:")) {
            closeDrawer()
            val sid = registryId.removePrefix("session:")
            openSession(sid, "")
            return
        }
        if (registryId == "nav_feature_center") {
            closeDrawer()
            showFeatureCenterDialog()
            return
        }
        val entry = EntryRegistry.find(registryId)
        if (entry == null) {
            closeDrawer()
            if (registryId == DrawerController.ID_NEW_CONVERSATION) {
                newConversationAndShow()
            } else {
                showEntry(registryId)
            }
            return
        }
        if (entry.status == EntryRegistry.Status.TODO) {
            toast(entry.todoMessage ?: "${entry.title}待开发")
            return
        }
        if (registryId == "nav_chat") {
            closeDrawer()
            newConversationAndShow()
            return
        }
        closeDrawer()
        openRegistryEntry(registryId)
    }

    /**
     * 顶栏“新建”与抽屉“新对话”共用：运行中拒绝并 toast（与
     * newConversationFromList 同款文案；ChatViewModel 也会在聊天里
     * 写一条系统说明）。成功才 reset 首页状态并回首页。
     */
    private fun newConversationAndShow() {
        if (chatViewModel.newConversation()) {
            openNewConversationSession()
        } else {
            offerForceNewConversation()
        }
    }

    /** 各新对话入口共用默认对话方绑定；无保存的默认 Agent 时回到本机大脑会话。 */
    private fun openNewConversationSession() {
        // WhereverCode C3 chat-bugfix：新对话不再是旧默认会话，旧 id 作废。
        chatHistoryStore.clearCurrentSessionId()
        homeScreenController.reset()
        inConversation = true
        val defaultPartner = loadDefaultConversationPartner()
        if (defaultPartner != null) {
            openAgentSession(defaultPartner, forceNewSession = true)
        } else {
            showEntry(DrawerController.ID_NEW_CONVERSATION)
        }
    }

    /**
     * WhereverCode 修复（2026-11-11，CodeBuddy 卡死轮次）：新对话被“上一轮
     * 还在执行”拦住时，给用户“强制开新对话”逃生口——旧轮次卡死
     * 也不让用户永远开不了新对话（ViewModel 的 forceNewConversation
     * 会取消在跑 job、掐断远端连接、清掉轮次状态）。
     */
    private fun offerForceNewConversation() {
        AlertDialog.Builder(this)
            .setTitle("上一轮还在执行")
            .setMessage("上一轮还没结束。如果它已经卡住（长时间没反应、停止也不管用），可以强制结束它并开新对话；旧轮次会被丢弃。")
            .setPositiveButton("强制开新对话") { _, _ ->
                if (chatViewModel.forceNewConversation()) {
                    openNewConversationSession()
                } else {
                    toast("强制开新对话失败，请重试。")
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    // ------------------------------------------------------------------
    // Onboarding (WhereverCode Phase B C2, batch 3, R3)
    // ------------------------------------------------------------------

    /**
     * 首次启动才出现引导三屏（遮罩盖在整个壳之上，含顶栏与抽屉）；
     * 已完成过的用户直接进聊天首页。旋转重建时按 savedInstanceState
     * 恢复当前屏（方向已随选随存，不丢）。
     * TODO（后续批次）：设置页加“重新查看引导”回看入口；本步只留
     * 首次自动出现，不做回看入口。
     */
    private fun maybeShowOnboarding(savedStep: String?) {
        if (!onboardingController.shouldShow() || onboardingView != null) return
        savedStep?.let { name ->
            runCatching { OnboardingController.Step.valueOf(name) }.getOrNull()?.let {
                onboardingController.setStep(it)
            }
        }
        val view = OnboardingView(
            this,
            onboardingController,
            readinessProvider = { onboardingReadiness() },
            onFinished = { hideOnboarding() },
            onAdbGuide = { openAdbGuideSettings() },
            onImportRestore = { toast(OnboardingController.IMPORT_TODO) },
        )
        onboardingView = view
        findViewById<ViewGroup>(android.R.id.content).addView(view.root)
    }

    private fun hideOnboarding() {
        val view = onboardingView ?: return
        onboardingView = null
        (view.root.parent as? ViewGroup)?.removeView(view.root)
        showEntry(DrawerController.ID_NEW_CONVERSATION)
    }

    /**
     * 3/3 三行状态（诚实三态；没有检测手段的一律 NOT_CHECKED）。
     * - 大脑：大脑组件未加载完 → 未检测；否则按当前大脑是否已配置
     *   （与 refreshBrainStatus 同一判定：isBrainConfigured）。
     * - 基础执行环境：工作区目录可写探针（mkdirs + canWrite；只证
     *   明工作区可写，Shell/Python/Node 的逐项探针是后续批次），
     *   探针异常或不可写 → 未检测，绝不写死可用。
     * - 设备连接：大脑未加载 → 未检测；否则已确认配对 ≥1 条 → 可用，
     *   否则未配置（配对读失败 → 未检测）。
     */
    private fun onboardingReadiness(): OnboardingController.ReadinessRows {
        val components = brainComponents
            ?: return OnboardingController.ReadinessRows(
                OnboardingController.Readiness.NOT_CHECKED,
                OnboardingController.Readiness.NOT_CHECKED,
                OnboardingController.Readiness.NOT_CHECKED,
            )
        val currentBrainId = components.runtimeConfigStore.currentBrainId()
        val brain = if (currentBrainId != null && components.isBrainConfigured(currentBrainId)) {
            OnboardingController.Readiness.AVAILABLE
        } else {
            OnboardingController.Readiness.NOT_CONFIGURED
        }
        val execEnv = try {
            val dir = java.io.File(filesDir, "workspace").apply { mkdirs() }
            if (dir.isDirectory && dir.canWrite()) {
                OnboardingController.Readiness.AVAILABLE
            } else {
                OnboardingController.Readiness.NOT_CHECKED
            }
        } catch (_: Exception) {
            OnboardingController.Readiness.NOT_CHECKED
        }
        val device = try {
            val confirmed = pairingStore.all().any { it.state == PairingState.CONFIRMED }
            if (confirmed) {
                OnboardingController.Readiness.AVAILABLE
            } else {
                OnboardingController.Readiness.NOT_CONFIGURED
            }
        } catch (_: Exception) {
            OnboardingController.Readiness.NOT_CHECKED
        }
        return OnboardingController.ReadinessRows(brain, execEnv, device)
    }

    /**
     * 2/3 “一键引导设置”：只做引导动作——打开系统开发者设置，让
     * 用户按三步开启无线调试；点按后留在 2/3 屏（视图不推进），
     * 不声称已配对。真正的无线配对接线是 C3/A1 的活。
     * 打不开开发者设置时退到系统设置页，再打不开只给提示。
     */
    private fun openAdbGuideSettings() {
        val devIntent = Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS)
        val fallbackIntent = Intent(Settings.ACTION_SETTINGS)
        try {
            startActivity(devIntent)
            toast("已打开开发者设置：按上面三步开启无线调试；无线配对接线待开发")
        } catch (_: Exception) {
            try {
                startActivity(fallbackIntent)
                toast("开发者设置打不开，已打开系统设置：请手动进开发者选项开启无线调试")
            } catch (_: Exception) {
                toast("打不开系统设置：请手动进设置 → 开发者选项，开启无线调试")
            }
        }
    }

    /** 引导完成态 + 方向 id 的 SharedPreferences 实现（最轻，不新建 Room 表）。 */
    private class SharedPrefsOnboardingStore(
        private val prefs: SharedPreferences,
    ) : OnboardingController.Store {
        override fun isCompleted(): Boolean = prefs.getBoolean(KEY_ONBOARDING_DONE, false)
        override fun setCompleted() {
            prefs.edit().putBoolean(KEY_ONBOARDING_DONE, true).apply()
        }
        override fun directionId(): String? = prefs.getString(KEY_ONBOARDING_DIRECTION, null)
        override fun setDirectionId(id: String?) {
            prefs.edit().putString(KEY_ONBOARDING_DIRECTION, id).apply()
        }
    }

    private fun inflateScreens() {
        val inflater = LayoutInflater.from(this)
        val container = screenContainer as android.widget.FrameLayout
        screenChat = inflater.inflate(R.layout.screen_chat, container, false)
        screenProjects = inflater.inflate(R.layout.screen_projects, container, false)
        screenTasks = inflater.inflate(R.layout.screen_tasks, container, false)
        screenAgents = inflater.inflate(R.layout.screen_agents, container, false)
        screenSettings = inflater.inflate(R.layout.screen_settings, container, false)
        screenModels = inflater.inflate(R.layout.screen_models, container, false)
        container.addView(screenChat)
        container.addView(screenProjects)
        container.addView(screenTasks)
        container.addView(screenAgents)
        container.addView(screenSettings)
        container.addView(screenModels)
        // 设置首页（照片批 F）：插进设置页根布局首位，与旧长表单的各块
        // 共用同一 ScrollView；可见性由 SettingsSections 按形态切换。
        settingsHomeController = SettingsHomeController(
            this,
            onBack = { hideSettings() },
            onOpenSection = { section -> openSettingsSection(section) },
            onOpenScreen = { entryId ->
                when (entryId) {
                    "settings_profile" -> showProfileScreen()
                    "settings_privacy" -> showPrivacyScreen()
                    "settings_usage" -> showUsageScreen()
                    "settings_backup" -> { backupScreenController.refresh(); showInfoScreen(backupScreenController.root) }
                    "settings_memory" -> { memoryScreenController.refresh(); showInfoScreen(memoryScreenController.root) }
                    "settings_context" -> { contextScreenController.refresh(); showInfoScreen(contextScreenController.root) }
                    "settings_personas" -> { personasScreenController.refresh(); showInfoScreen(personasScreenController.root) }
                    "settings_gateway" -> startActivity(Intent(this@MainActivity, wherevercode.agent.ui.GatewayB2Activity::class.java))
                    "seat_pool" -> seatPoolManager.show()
                    // A14：设置行直达真实落点——Webhook 控制台一页、语音听写。
                    "settings_webhook" -> {
                        showEntry(DrawerController.ID_CONSOLE)
                        consoleController.openWebhookPage()
                    }
                    "settings_voice" -> {
                        showEntry(DrawerController.ID_NEW_CONVERSATION)
                        launchVoiceDictation()
                    }
                    else -> showEntry(entryId)
                }
            },
            onCycleTheme = { cycleTheme() },
            // 待开发行自带逐行诚实说明（不会备份/保存/生效什么），原样展示。
            onTodo = { message -> toast(message) },
            profileName = {
                getSharedPreferences(PREFS_PROFILE, MODE_PRIVATE)
                    .getString(KEY_PROFILE_NICKNAME, null)
                    ?.takeIf { it.isNotBlank() } ?: "WhereverCode 用户"
            },
            platformAddress = ::normalizedConsolePlatformRoot,
            platformStatus = {
                if (platformCredentialStore.loadPlatformToken() != null) "平台已配置（凭证已存本机）"
                else "平台未配置（本地优先）"
            },
        )
        settingsRootLayout().addView(settingsHomeController.root, 0)
        // 设置信息三屏（批五）：个人资料/隐私与安全/用量，盖在当前页之上
        // 的覆盖层（与任务详情同法），返回即揭开，来源页原样不动。
        profileScreenController = ProfileScreenController(
            this,
            onBack = { hideInfoScreens() },
            initial = {
                val p = getSharedPreferences(PREFS_PROFILE, MODE_PRIVATE)
                (p.getString(KEY_PROFILE_NICKNAME, "") ?: "") to
                    (p.getString(KEY_PROFILE_EMAIL, "") ?: "")
            },
            onSave = { nickname, email ->
                getSharedPreferences(PREFS_PROFILE, MODE_PRIVATE).edit()
                    .putString(KEY_PROFILE_NICKNAME, nickname)
                    .putString(KEY_PROFILE_EMAIL, email)
                    .apply()
                toast("个人资料已保存")
            },
        )
        container.addView(profileScreenController.root)
        privacyScreenController = PrivacyScreenController(
            this,
            onBack = { hideInfoScreens() },
        )
        container.addView(privacyScreenController.root)
        usageScreenController = UsageScreenController(
            this,
            onBack = { hideInfoScreens() },
        )
        container.addView(usageScreenController.root)
        // 设置对齐（09165bfa）：备份/长期记忆/项目上下文/Agent偏好四屏与 iOS 同名同保存口径，本机持久。
        val alignPrefs = { getSharedPreferences("settings_align_prefs", MODE_PRIVATE) }
        backupScreenController = SettingsBackupScreenController(this,
            onBack = { hideInfoScreens() },
            exportJson = { SettingsBackupCodec.export(SettingsBackupCodec.WHITELIST.associateWith { alignPrefs().getString(it, "") ?: "" }) },
            onRestore = { json ->
                val parsed = SettingsBackupCodec.parse(json)
                if (parsed == null) "恢复失败：非法备份内容，未写入。"
                else {
                    val e = alignPrefs().edit()
                    parsed.forEach { (k, v) -> e.putString(k, v) }
                    e.apply(); "已恢复 ${parsed.size} 项白名单设置。"
                }
            })
        container.addView(backupScreenController.root)
        memoryScreenController = SettingsMemoryScreenController(this,
            onBack = { hideInfoScreens() },
            entries = { (alignPrefs().getString("long_term_memory", "") ?: "").split("\n").filter { it.isNotBlank() } },
            onAdd = { v ->
                val cur = alignPrefs().getString("long_term_memory", "") ?: ""
                alignPrefs().edit().putString("long_term_memory", if (cur.isBlank()) v else cur + "\n" + v).apply()
            })
        container.addView(memoryScreenController.root)
        contextScreenController = SettingsTextScreenController(this, "项目上下文规则", "项目上下文规则",
            onBack = { hideInfoScreens() },
            initial = { alignPrefs().getString("project_context_rules", "") ?: "" },
            onSave = { alignPrefs().edit().putString("project_context_rules", it).apply(); toast("项目上下文规则已保存") })
        container.addView(contextScreenController.root)
        personasScreenController = SettingsTextScreenController(this, "Agent 偏好与技能", "Agent 偏好",
            onBack = { hideInfoScreens() },
            initial = { alignPrefs().getString("agent_preferences", "") ?: "" },
            onSave = { alignPrefs().edit().putString("agent_preferences", it).apply(); toast("Agent 偏好已保存") })
        container.addView(personasScreenController.root)
        taskDetailController = TaskDetailController(
            this,
            onBack = { hideTaskDetail() },
            onOpenFile = { path -> openDetailFile(path) },
            onRefresh = { taskDetailTaskId?.let { openTaskDetail(it) } },
            controlsProvider = { task -> taskControls(task) },
        )
        container.addView(taskDetailController.root)
        taskDetailController.root.visibility = View.GONE
        sessionListController = SessionListController(
            this,
            onOpenDefault = { openDefaultConversation() },
            onOpenSession = { sessionId, label -> openSession(sessionId, label) },
            onNewConversation = { newConversationFromList() },
            // WhereverCode C3 chat-bugfix：删除入口（二次确认见 confirmDeleteSession）。
            onDeleteSession = { sessionId, label -> confirmDeleteSession(sessionId, label) },
            onDeleteDefault = { confirmDeleteDefaultConversation() },
        )
        container.addView(sessionListController.root)
        sessionListController.root.visibility = View.GONE
        resultsController = ResultsScreenController(
            this,
            onOpenFile = { path -> openDetailFile(path) },
            onOpenTasks = { showEntry(DrawerController.ID_TASKS) },
        )
        screenResults = resultsController.root
        container.addView(screenResults)
        screenResults.visibility = View.GONE
        screenHelp = buildHelpPage()
        container.addView(screenHelp)
        screenHelp.visibility = View.GONE
        consoleController = ConsoleScreenController(
            this,
            onOpenTask = { taskId -> openTaskDetail(taskId) },
            onOpenFile = { path -> openDetailFile(path) },
            onOpenChat = { showEntry(DrawerController.ID_NEW_CONVERSATION) },
            onOpenDevices = { openConsoleSubpage(DrawerController.ID_DEVICES) },
            onOpenAgents = { openConsoleSubpage(DrawerController.ID_AGENTS_TEAM) },
            onOpenModels = { openConsoleSubpage(DrawerController.ID_MODELS) },
            modelsCount = {
                // 差异 9（B3）：角标只数独立模型存储中模型页会显示的
                // 条目（与 refreshModelList 同一份 buildRows 可见性
                // 过滤，角标数严格等于模型页条目数）；不再数大脑存储。
                // buildRows 的可见性与 isConfigured / siwcSignedIn 无关
                //（那两个只影响状态文案），故此处传占位值不影响计数。
                ModelListRows.buildRows(
                    configs = modelConfigStore.listEntries().map { it.toBrainConfig() },
                    currentBrainId = modelConfigStore.currentModelId(),
                    isConfigured = { false },
                    siwcSignedIn = false,
                ).size
            },
            onRefresh = { refreshConsole() },
            onOpenTasks = { openConsoleSubpage(DrawerController.ID_TASKS) },
            onOpenMcp = { openConsoleSubpage(DrawerController.ID_MCP_PLUGINS) },
            onOpenUsage = { showUsageScreen() },
            onOpenConnections = { openConsoleConnectionManagement() },
            onOpenSupervision = {
                startActivity(Intent(this, wherevercode.agent.ui.supervisor.SupervisorActivity::class.java))
            },
            // N2：席位管理卡复用监督页「管理席位」rename/delete，以席位
            // 管理模式打开同一监督宿主（标题/引导区分落点），不新做能力。
            onOpenSeatManagement = {
                startActivity(
                    Intent(this, wherevercode.agent.ui.supervisor.SupervisorActivity::class.java)
                        .putExtra(
                            wherevercode.agent.ui.supervisor.EXTRA_SEAT_MANAGEMENT,
                            true,
                        ),
                )
            },
            // N2：已连接应用卡复用 MCP 页既有已连接应用屏，返回控制页。
            onOpenConnectedApps = { openConnectedApps(fromConsole = true) },
            onToast = { msg -> toast(msg) },
            platformRoot = { normalizedConsolePlatformRoot() },
            hasPlatformToken = { hasSavedPlatformToken() },
            webhookActions = webhookConsoleActions(),
        )
        screenConsole = consoleController.root
        container.addView(screenConsole)
        screenConsole.visibility = View.GONE
        mcpPluginController = McpPluginScreenController(
            this,
            onToggleServer = { serverId, enabled -> toggleMcpServer(serverId, enabled) },
            onConnectServer = { serverId -> connectMcpServer(serverId) },
            onTogglePlugin = { pluginId, enabled -> togglePlugin(pluginId, enabled) },
            onRefresh = { refreshMcpPlugins() },
            onEditServer = { serverId -> editMcpServer(serverId) },
            onDeleteServer = { serverId -> deleteMcpServer(serverId) },
            onSaveServer = { form, existingId -> saveMcpServer(form, existingId) },
            onImportServers = { json -> importMcpServers(json) },
            onManifests = { showExtensionManifests() },
            onSavePlatformToken = { token -> saveMcpPlatformToken(token) },
            onClearPlatformToken = { clearMcpPlatformToken() },
            onProbePlatformTools = { probeMcpPlatformTools() },
            onCallPlatformTool = { tool -> callMcpPlatformTool(tool) },
            onOpenConnectedApps = { openConnectedApps() },
        )
        screenMcpPlugins = mcpPluginController.root
        container.addView(screenMcpPlugins)
        screenMcpPlugins.visibility = View.GONE
        connectedAppsController = ConnectedAppsScreenController(
            this,
            onBack = { closeConnectedApps() },
            onRefresh = { refreshConnectedApps() },
            onOpenPairingWindow = { openPublicMcpPairingWindow() },
            onApprove = { id, code, grant -> approveConnectedApp(id, code, grant) },
            onDeny = { id -> denyConnectedApp(id) },
            onRevoke = { id -> revokeConnectedApp(id) },
            onCleanup = { cleanupConnectedApps() },
        )
        container.addView(connectedAppsController.root)
        teamChannelController = TeamChannelController(
            this,
            onOpenChatWithAgent = { agentId ->
                agentStore.getAgent(agentId)?.let { openAgentSession(it) }
            },
            onPost = { text -> postTeamChannelMessage(text) },
            onCreateTask = { goal, created ->
                showCreateTaskDialog(
                    initialGoal = goal,
                    onCreated = {
                        recordChannelTaskCard(goal)
                        created()
                    },
                )
            },
            onMarkRead = { markTeamChannelRead() },
            onNewRound = {
                teamChannelRoundsUsed = 0
                refreshTeamChannel()
            },
            onRefresh = { refreshTeamChannel() },
            onReconnect = {
                stopTeamChannelFeed()
                startTeamChannelFeed()
                refreshTeamChannel()
            },
            onOpenAgentManagement = { showEntry(DrawerController.ID_AGENTS_TEAM) },
            onCreateNew = { anchor -> showChannelCreateMenu(anchor) },
            onCreateChannelDirect = { showCreateChannelPage() },
            onOpenDrawer = { openDrawer() },
            onSwitchChannel = { channelId ->
                teamChannelListMode = false
                teamChannelActiveId = channelId
                if (!teamChannelDmMode) saveActiveChannelId(channelId)
                teamChannelSearchResults = null
                teamChannelBrowseMessages = null
                teamChannelBrowseHighlightId = null
                // 推送跟看的频道走：重订 WS（阻塞①修法），再刷新。
                startTeamChannelFeed()
                refreshTeamChannel()
            },
            onToggleDmMode = { dm ->
                teamChannelDmMode = dm
                if (dm) {
                    // 私聊分段落私聊列表层（237：频道分段回对话层，私聊仍走列表）。
                    teamChannelListMode = true
                } else {
                    teamChannelActiveId = null
                    teamChannelListMode = !hasResolvableChannelConversation()
                }
                startTeamChannelFeed()
                refreshTeamChannel()
            },
            onShowChannelList = { handleChannelBack() },
            onOpenChannelSwitcher = { showChannelSwitcherPanel() },
            onStartDm = { agentId ->
                teamChannelListMode = false
                startTeamChannelDm(agentId)
            },
            onMessageRecall = { messageId -> runTeamChannelAction("撤回") { t, ch -> t.recallMessage(ch, messageId) } },
            onMessageDelete = { messageId ->
                runTeamChannelAction("删除", evictMessageId = messageId) { t, ch -> t.deleteMessage(ch, messageId) }
            },
            onTogglePin = { messageId, pinned ->
                runTeamChannelAction(if (pinned) "置顶" else "取消置顶") { t, ch ->
                    t.setMessagePinned(ch, messageId, pinned)
                }
            },
            onReact = { messageId, emoji, on ->
                runTeamChannelAction("反应") { t, ch -> t.reactMessage(ch, messageId, emoji, on) }
            },
            onForward = { message -> showForwardChannelPicker(message) },
            onShowReaders = { messageId -> showChannelReaders(messageId) },
            onPostEx = { text, replyToId, attachmentRef ->
                postTeamChannelMessage(text, replyToId, attachmentRef)
            },
            onSchedulePost = { text, delaySeconds -> scheduleTeamChannelPost(text, delaySeconds) },
            onCancelScheduled = { id -> cancelTeamChannelScheduled(id) },
            onNotifyModeChange = { mode -> setChannelNotifyMode(activeTeamChannelId(), mode) },
            onChannelSettings = { id -> showChannelSettings(id) },
            onDmSettings = { id -> showDmSettings(id) },
            onSetChannelNotify = { id, mode -> setChannelNotifyMode(id, mode) },
            onToggleChannelIgnored = { id ->
                if (!teamChannelIgnoredIds.add(id)) teamChannelIgnoredIds.remove(id)
                refreshTeamChannel()
            },
            onCloseDm = { id -> confirmDeleteDm(id) },
            onToggleChannelArchived = { id, archived -> confirmArchiveChannel(id, archived) },
            onShowLinkTasks = { sourceId -> showLinkTasksDialog(sourceId) },
            onRemoveChannelFile = { messageId -> removeChannelFile(messageId) },
            onSearch = { query -> searchTeamChannel(query) },
            onSearchFiltered = { query, sender, fromTs, toTs, kind ->
                searchTeamChannel(query, sender, fromTs, toTs, kind)
            },
            onJumpToMessage = { message -> jumpToTeamChannelMessage(message) },
            onBrowseLoadOlder = { browseTeamChannelOlder() },
            onBrowseLoadNewer = { browseTeamChannelNewer() },
            onExitBrowse = {
                teamChannelBrowseMessages = null
                teamChannelBrowseHighlightId = null
                refreshTeamChannel()
            },
            onJumpToDate = { fromTs -> jumpToTeamChannelDate(fromTs) },
            onHistoryVisibleChange = { visible -> setTeamChannelHistoryVisible(visible) },
            onSectionTabChange = { tab ->
                teamChannelSectionTab = tab
                if (tab == 1) ensureChannelFilesLoaded()
                refreshTeamChannel()
            },
            onClearSearch = {
                teamChannelSearchQuery = ""
                teamChannelSearchResults = null
                teamChannelBrowseMessages = null
                teamChannelBrowseHighlightId = null
                refreshTeamChannel()
            },
            onOpenAttachmentRef = { ref -> openAttachmentRef(ref) },
            onRequestAttachmentRef = { showAttachmentRefInput() },
            onRequestAttachmentUpload = { channelAttachmentLauncher.launch(arrayOf("*/*")) },
            onSelectTopicThread = { rootId ->
                teamChannelActiveTopicRootId = rootId
                refreshTeamChannel()
            },
        )
        screenTeamChannel = teamChannelController.root
        container.addView(screenTeamChannel)
        screenTeamChannel.visibility = View.GONE
        // P3-MSG：消息中心屏（只读聚合；注册表 feature_message_center 仍
        // TODO，翻转留到组装步；入口走频道页“＋ 新建”菜单与字面 id 路由）。
        messageCenterController = MessageCenterController(
            this,
            onRefresh = { refreshMessageCenter() },
            onOpenEntry = { entry -> openMessageCenterEntry(entry) },
            onLandTask = { task -> showLandingChannelPicker(task) },
            onClose = {
                teamChannelKeepConversation = true
                showEntry(DrawerController.ID_TEAM_CHANNEL)
            },
        )
        screenMessageCenter = messageCenterController.root
        container.addView(screenMessageCenter)
        screenMessageCenter.visibility = View.GONE
        screenChat.visibility = View.VISIBLE
        screenProjects.visibility = View.GONE
        screenTasks.visibility = View.GONE
        screenAgents.visibility = View.GONE
        screenSettings.visibility = View.GONE
        screenModels.visibility = View.GONE
    }

    /**
     * WhereverCode C2（批 2，第 3 步）：静态帮助页。只写已实现功能的用法；
     * “教我使用”交互式导师留批 3，这里只是一段静态文本。
     */
    private fun buildHelpPage(): View {
        val scroll = ScrollView(this)
        val root = UiKit.vertical(this).apply {
            setPadding(dp(16), dp(16), dp(16), dp(24))
        }
        scroll.addView(root)
        root.addView(UiKit.text(this, "帮助", 20f, R.color.text_primary, bold = true))
        val sections = listOf(
            "聊天" to "在首页输入框发一句话，${brainDisplayName()}会推理并调用工具。写文件与命令执行前会弹审批，通过才执行；拒绝或界面销毁后授权立即作废。",
            "暂停 / 停止 / 改目标" to "运行中的轮次可在聊天页控制行点“暂停/停止”，或在任务页点“暂停/停止/改目标”。停止会二次确认；停止后本轮不会自动续跑。",
            "抽屉" to "点左上角 ☰ 打开抽屉：对话、项目、频道、控制四大父级入口，下方包含最近会话列表与搜索，底部包含账号设置与「＋ 新对话」操作，并可展开「全部功能（${EntryRegistry.ENTRIES.size} 项）」。",
            "项目" to "项目页可浏览工作区文件、查看与编辑代码（保存前二次确认，可撤销/保留）、问 Agent。终端页未实现，不在项目页里伪装。",
            "Agent 与团队" to "Agent 页可添加云端模型 API、订阅授权 Agent、本机 CLI Agent、设备上的 Agent、平台 Agent（webhook 唤醒）或云端 Agent（MCP 连接器），可对话、指派、测试、编辑、移除。设备管理在独立的设备页；未配对设备标“不可用”。",
            "教我使用" to "交互式导师尚未实现。先按上面几节用；遇到问题回首页直接问${brainDisplayName()}。",
        )
        sections.forEach { (title, body) ->
            root.addView(
                UiKit.text(this, title, 14f, R.color.text_primary, bold = true).apply {
                    setPadding(0, dp(16), 0, dp(4))
                },
            )
            root.addView(UiKit.text(this, body, 12f, R.color.text_secondary))
        }
        return scroll
    }

    private fun showFeatureCenterDialog() {
        val dialogView = ScrollView(this).apply {
            setPadding(dp(16), dp(16), dp(16), dp(24))
        }
        val root = UiKit.vertical(this)
        dialogView.addView(root)
        root.addView(
            UiKit.text(this, "全部功能（${EntryRegistry.ENTRIES.size} 项）", 18f, R.color.text_primary, bold = true).apply {
                setPadding(0, 0, 0, dp(12))
            }
        )
        // 注册表口径行（与 iOS 全部功能页同文案同计数口径，双端统一为「双端功能注册表」）。
        val implementedCount = EntryRegistry.ENTRIES.count { it.status == EntryRegistry.Status.IMPLEMENTED }
        val todoCount = EntryRegistry.ENTRIES.size - implementedCount
        root.addView(
            UiKit.text(this, "双端功能注册表：已实现 ${implementedCount} 项，待开发 ${todoCount} 项。点按已实现项直接跳转，待开发项展示诚实说明。", 11f, R.color.text_tertiary).apply {
                setPadding(0, 0, 0, dp(4))
            }
        )

        var dialog: AlertDialog? = null

        val groups = EntryRegistry.Group.values()
        groups.forEach { group ->
            val entries = EntryRegistry.ENTRIES.filter { it.group == group }
            if (entries.isNotEmpty()) {
                root.addView(
                    UiKit.text(this, "${group.label} (${entries.size})", 14f, R.color.accent, bold = true).apply {
                        setPadding(0, dp(12), 0, dp(6))
                    }
                )
                entries.forEach { entry ->
                    val row = UiKit.horizontal(this).apply {
                        setPadding(dp(8), dp(8), dp(8), dp(8))
                        background = UiKit.rounded(this@MainActivity, R.color.bg_card, 8)
                        layoutParams = LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.MATCH_PARENT,
                            LinearLayout.LayoutParams.WRAP_CONTENT,
                        ).apply {
                            bottomMargin = dp(4)
                        }
                        setOnClickListener {
                            dialog?.dismiss()
                            closeDrawer()
                            openRegistryEntry(entry.id)
                        }
                    }
                    val iconName = entry.iconDrawable
                    row.addView(
                        if (iconName != null) {
                            UiKit.namedIcon(this, iconName, 28)
                        } else {
                            UiKit.text(this, entry.iconGlyph, 16f, R.color.text_primary).apply {
                                layoutParams = LinearLayout.LayoutParams(dp(28), LinearLayout.LayoutParams.WRAP_CONTENT)
                            }
                        }
                    )
                    val textCol = UiKit.vertical(this).apply {
                        layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                    }
                    val titleRow = UiKit.horizontal(this)
                    titleRow.addView(
                        UiKit.text(this, entry.title, 14f, R.color.text_primary, bold = true)
                    )
                    if (entry.status == EntryRegistry.Status.TODO) {
                        titleRow.addView(
                            UiKit.text(this, " 待开发", 11f, R.color.home_text_secondary).apply {
                                setPadding(dp(4), 0, 0, 0)
                            }
                        )
                    }
                    textCol.addView(titleRow)
                    val subtitle = EntryRegistry.listSubtitle(entry)
                    if (subtitle.isNotEmpty()) {
                        textCol.addView(
                            UiKit.text(this, subtitle, 11f, R.color.text_secondary)
                        )
                    }
                    row.addView(textCol)
                    row.addView(
                        UiKit.text(this, "›", 14f, R.color.text_tertiary).apply {
                            setPadding(dp(4), 0, 0, 0)
                        }
                    )
                    root.addView(row)
                }
            }
        }

        dialog = AlertDialog.Builder(this)
            .setView(dialogView)
            .setPositiveButton("关闭", null)
            .show()
    }

    /**
     * WhereverCode Phase B C2（批 2，第 3 步）：抽屉路由表（唯一事实来源见
     * [DrawerRouter]）。各屏控制器本体一字不动，只换挂载点；
     * 路由时执行对应屏的刷新动作（原 showTab() 的 when 分支原样平移）。
     * 未知 id 路由到首页，不崩溃。路由前先关任务详情浮层（原语义）。
     * 注意：showEntry(new_conversation) 只显示首页聊天屏，不新建对话；
     * 建新对话是 newConversationAndShow() 的动作（抽屉“新对话”点按、
     * 顶栏“新建”按钮、会话列表“新对话”各走自己的 newConversation()）。
     */
    /**
     * 270：Activity 导航协调器（页面可见性/顶栏/信息覆盖层/设置返回
     * 的唯一执行处，Robolectric 可用真实 View 驱动同一套代码）。
     */
    private fun navigationCoordinator(): ActivityNavigationCoordinator =
        ActivityNavigationCoordinator(
            screens = listOf(
                screenChat to setOf(EntryScreen.HOME),
                screenProjects to setOf(EntryScreen.PROJECTS),
                screenTasks to setOf(EntryScreen.TASKS),
                screenAgents to setOf(EntryScreen.AGENTS, EntryScreen.DEVICES),
                screenSettings to setOf(EntryScreen.SETTINGS, EntryScreen.TOOLS),
                screenModels to setOf(EntryScreen.MODELS),
                sessionListController.root to setOf(EntryScreen.HISTORY),
                screenResults to setOf(EntryScreen.RESULTS),
                screenHelp to setOf(EntryScreen.HELP),
                screenConsole to setOf(EntryScreen.CONSOLE),
                screenMcpPlugins to setOf(EntryScreen.MCP_PLUGINS),
                screenTeamChannel to setOf(EntryScreen.TEAM_CHANNEL),
                screenMessageCenter to setOf(EntryScreen.MESSAGE_CENTER),
            ),
            topBar = findViewById(R.id.topBar),
            homeTopBarActions = listOf(
                findViewById(R.id.buttonSearch),
                findViewById(R.id.buttonBell),
            ),
        )

    private fun showEntry(entryId: String) {
        hideTaskDetail()
        // 270：切屏先收信息覆盖层（用量等），不让覆盖层残留到新屏叠层。
        if (infoScreenRoot != null) hideInfoScreens()
        val screen = DrawerRouter.screenFor(entryId)
        val entry = when (screen) {
            EntryScreen.HOME -> DrawerController.ID_NEW_CONVERSATION
            EntryScreen.HISTORY -> DrawerController.ID_HISTORY_SEARCH
            EntryScreen.PROJECTS -> DrawerController.ID_PROJECTS
            EntryScreen.TASKS -> DrawerController.ID_TASKS
            EntryScreen.AGENTS -> DrawerController.ID_AGENTS_TEAM
            EntryScreen.DEVICES -> DrawerController.ID_DEVICES
            EntryScreen.MODELS -> DrawerController.ID_MODELS
            EntryScreen.TOOLS -> DrawerController.ID_TOOLS_CONNECTIONS
            EntryScreen.RESULTS -> DrawerController.ID_RESULTS
            EntryScreen.HELP -> DrawerController.ID_HELP
            EntryScreen.SETTINGS -> DrawerController.ID_SETTINGS
            EntryScreen.CONSOLE -> DrawerController.ID_CONSOLE
            EntryScreen.MCP_PLUGINS -> DrawerController.ID_MCP_PLUGINS
            EntryScreen.TEAM_CHANNEL -> DrawerController.ID_TEAM_CHANNEL
            EntryScreen.MESSAGE_CENTER -> DrawerRouter.ID_MESSAGE_CENTER
        }
        if (entry != consoleSubpageBackTarget) consoleSubpageBackTarget = null
        if (!isSettingsEntry(entry)) lastEntry = entry
        currentEntry = entry
        if (::consoleController.isInitialized && entry != DrawerController.ID_CONSOLE) {
            consoleController.clearLogsOverlayState()
        }
        // 270：屏幕可见性/顶栏/搜索新建收放统一走导航协调器
        // （项目页/频道页自带页眉藏全局顶栏、搜索新建只在对话页，
        // 规则与原逐屏赋值一致，见 ActivityNavigationCoordinator）。
        navigationCoordinator().applyEntry(screen)
        if (screen == EntryScreen.AGENTS || screen == EntryScreen.DEVICES) {
            configureAgentScreenForDevices(screen == EntryScreen.DEVICES)
        }
        // 离开控制台即停自动刷新（不空转耗电）；进入时由 CONSOLE 分支起 ticker。
        if (screen != EntryScreen.CONSOLE) stopConsoleTicker()
        // 离开频道即停 WS 订阅与兜底轮询（不空转耗电）；进入时由 TEAM_CHANNEL 分支重起。
        if (screen != EntryScreen.TEAM_CHANNEL) stopTeamChannelFeed()
        when (screen) {
            EntryScreen.HOME -> {
                if (inConversation) {
                    chatListHost.scrollToBottom()
                }
            }
            EntryScreen.HISTORY -> refreshSessionList()
            EntryScreen.PROJECTS -> projectController.refresh()
            EntryScreen.TASKS -> {
                updateTaskStatus(chatViewModel.stateNow())
                refreshEvents()
                refreshTasks()
            }
            EntryScreen.AGENTS -> refreshAgents()
            EntryScreen.DEVICES -> refreshAgents()
            EntryScreen.MODELS -> {
                // 模型页是独立一页（screenModels）：添加块在上、已添加
                // 模型在下，进页刷新列表与路由开关状态，从页顶开始。
                refreshModelPage()
                screenModels.post { (screenModels as ScrollView).scrollTo(0, 0) }
            }
            EntryScreen.TOOLS -> {
                refreshBrainStatus()
                // 照片批 F：进设置先落设置首页（分节菜单），不再直接摊长表单。
                showSettingsHome()
            }
            EntryScreen.SETTINGS -> {
                refreshBrainStatus()
                // WhereverCode 应用更新：设置页打开时，已登录且上次检查超过 5 分钟就自动检查一次。
                if (::appUpdateSettings.isInitialized) appUpdateSettings.onSettingsShown()
                showSettingsHome()
            }
            EntryScreen.RESULTS -> refreshResults()
            EntryScreen.HELP -> Unit
            EntryScreen.CONSOLE -> {
                // 270：汇总过期先清旧值（显示「—」），拉到新汇总再显示。
                if (System.currentTimeMillis() - consolePlatformSummaryFetchedAtMs > 60_000L) {
                    consolePlatformSummary = null
                    lastConsoleSig = null
                }
                refreshConsole()
                startConsoleTicker()
            }
            EntryScreen.MCP_PLUGINS -> refreshMcpPlugins()
            EntryScreen.TEAM_CHANNEL -> {
                // 237（Issue #22）：进频道先落当前频道对话（上次看的/唯一/
                // 默认频道）；列表降为「切换频道」面板，无频道可落时才落
                // 列表层（空态）。深链/消息中心直达对话的一次性标记在则
                // 保留对话层，消费即清。
                if (!teamChannelKeepConversation) {
                    teamChannelListMode = !hasResolvableChannelConversation()
                }
                teamChannelKeepConversation = false
                refreshTeamChannel()
                startTeamChannelFeed()
            }
            EntryScreen.MESSAGE_CENTER -> refreshMessageCenter()
        }
    }

    private fun openConsoleConnectionManagement() {
        // 270：与其它控制子页一样记返回目标，返回回控制页而非设置首页。
        consoleSubpageBackTarget = navigationCoordinator().openConnectionManagement(
            currentEntry = currentEntry,
            consoleEntryId = DrawerController.ID_CONSOLE,
            toolsEntryId = DrawerController.ID_TOOLS_CONNECTIONS,
            showEntry = { showEntry(it) },
            openConnectionsSection = {
                openSettingsSection(SettingsSections.Section.CONNECTIONS)
            },
        )
    }

    private fun openConsoleSubpage(entryId: String) {
        val supported = setOf(
            DrawerController.ID_DEVICES,
            DrawerController.ID_AGENTS_TEAM,
            DrawerController.ID_MODELS,
            DrawerController.ID_MCP_PLUGINS,
            DrawerController.ID_TASKS,
        )
        consoleSubpageBackTarget = entryId.takeIf {
            currentEntry == DrawerController.ID_CONSOLE && it in supported
        }
        showEntry(entryId)
    }

    /** 设置页与“工具与连接”入口共用同一屏；返回键与 lastEntry 按设置处理。
     * 模型页是独立一页（与设备、Agent 并列），不按设置处理。 */
    private fun isSettingsEntry(entry: String): Boolean =
        entry == DrawerController.ID_SETTINGS || entry == DrawerController.ID_TOOLS_CONNECTIONS

    // ── 设置首页与分节（照片批 F） ──────────────────────────────────

    private fun settingsRootLayout(): LinearLayout =
        (screenSettings as ScrollView).getChildAt(0) as LinearLayout

    /** 落设置首页：旧长表单各块全隐，只显首页菜单；平台状态现取刷新。 */
    private fun showSettingsHome() {
        settingsSection = null
        settingsSectionParent = null
        SettingsSections.applyHome(settingsRootLayout())
        settingsHomeController.render()
        (screenSettings as ScrollView).scrollTo(0, 0)
    }

    /**
     * 从首页进行一节：只显该节的块（内容与接线一字不动）+ 页头
     * （标题换成本节名）。[parent] 非空表示经子链接下沉进入（A15
     * 连接管理 → 仓库授权 / 令牌签发），返回先回父分节。
     */
    private fun openSettingsSection(
        section: SettingsSections.Section,
        parent: SettingsSections.Section? = null,
    ) {
        settingsSection = section
        settingsSectionParent = parent
        settingsHomeController.root.visibility = View.GONE
        SettingsSections.apply(settingsRootLayout(), section)
        setSettingsHeaderTitle(section.title)
        if (section == SettingsSections.Section.CONNECTIONS) {
            refreshPlatformConnectionSummary()
            runPlatformDiscovery()
        }
        if (section == SettingsSections.Section.TOKEN) refreshPlatformConnectionForm()
        (screenSettings as ScrollView).scrollTo(0, 0)
    }

    /** 页头标题换名（分节形态）：页头是根布局第一个非主页子级，标题/副标题在其内层布局的前两个 TextView。 */
    private fun setSettingsHeaderTitle(title: String) {
        val root = settingsRootLayout()
        val header = (0 until root.childCount)
            .map { root.getChildAt(it) }
            .firstOrNull { it.tag != SettingsSections.HOME_TAG } as? LinearLayout ?: return
        val titleBox = (0 until header.childCount)
            .map { header.getChildAt(it) }
            .filterIsInstance<LinearLayout>()
            .firstOrNull() ?: return
        (titleBox.getChildAt(0) as? TextView)?.text = title
        (titleBox.getChildAt(1) as? TextView)?.visibility = View.GONE
    }

    /** 设置页头返回键：子链接分节先回父分节，普通分节回首页，首页才离开设置。 */
    private fun onSettingsBack() {
        // A15：连接管理子链接下沉的分节，返回先回连接管理；回到连接
        // 管理后再返回，才走下面的协调器语义（控制页进的回控制页，
        // 设置首页进的回设置首页）。
        val parent = settingsSectionParent
        if (parent != null && settingsSection != null) {
            openSettingsSection(parent)
            return
        }
        // 270：从控制页进的连接管理，返回直接回控制页（协调器执行）。
        navigationCoordinator().handleSettingsBack(
            consoleBackTarget = consoleSubpageBackTarget,
            currentEntry = currentEntry,
            hasSection = settingsSection != null,
            clearConsoleBack = {
                consoleSubpageBackTarget = null
                settingsSection = null
            },
            showConsole = { showEntry(DrawerController.ID_CONSOLE) },
            showSettingsHome = { showSettingsHome() },
            leaveSettings = { hideSettings() },
        )
    }

    private fun hideSettings() {
        // 离开设置页即放弃未保存的通用大脑编辑（恢复新增模式、表单
        // 清空），否则下次回来名称栏还禁用着、表单还填着旧值。
        if (editingGenericBrainId != null) exitGenericEditMode()
        refreshBrainStatus()
        showEntry(lastEntry)
    }

    private fun configureAgentScreenForDevices(devicesOnly: Boolean) {
        screenAgents.findViewById<View>(R.id.buttonAddAgent).visibility =
            if (devicesOnly) View.GONE else View.VISIBLE
        // 设备页与 Agent 页共用头部行：设备模式下页内标题改「设备」
        // （入口与页标题前后一致，2026-11-18 定版）；刷新钮是
        // Agent 列表专用，设备模式隐藏。
        screenAgents.findViewById<TextView>(R.id.agentScreenTitle).text =
            if (devicesOnly) "设备" else "Agent"
        screenAgents.findViewById<View>(R.id.buttonAgentRefresh).visibility =
            if (devicesOnly) View.GONE else View.VISIBLE
        screenAgents.findViewById<View>(R.id.deviceSectionHeader).visibility = View.GONE
        deviceInfo.visibility = View.GONE
        if (devicesOnly) {
            screenAgents.post { (screenAgents as ScrollView).scrollTo(0, 0) }
        }
    }

    // ------------------------------------------------------------------
    // Session centre (stage 3, U5 / batch 3c)
    // ------------------------------------------------------------------

    /** 打开默认对话（当前时间线，不切换会话）。 */
    private fun openDefaultConversation() {
        inConversation = true
        showEntry(DrawerController.ID_NEW_CONVERSATION)
    }

    private fun openSession(sessionId: String, label: String) {
        // Replying never locks switching; switchSession stops the
        // current turn first.
        // WhereverCode C3 chat-bugfix：时间线从 Room 恢复，不只读内存。
        // switchSession 只读内存时间线，重启后点开会话曾是空时间线。
        val components = brainComponents
        if (components == null) {
            showSessionReadError("会话存储尚未就绪，请稍后重试。", "storage_not_ready")
            return
        }
        Thread {
            val restored = try {
                val session = components.sessionLedger.getSession(sessionId)
                val sessionName = session?.name.orEmpty()
                val conversationId = if (sessionName.startsWith("chat:")) {
                    sessionName.removePrefix("chat:")
                } else {
                    sessionId
                }
                // 阶段 A：会话账本 members 里除 owner 外的第一位就是该会话的
                // Agent（openAgentSession 建会话时写入）；有则恢复绑定，
                // 无则为默认/任务会话，selectedAgent 清空，不残留。
                val agent = session?.members?.firstOrNull { it != "user" }
                    ?.let { agentStore.getAgent(it) }
                Triple(
                    conversationId,
                    ChatSessionRestore.messagesToTurns(
                        components.conversationStore.listMessages(conversationId),
                    ),
                    agent,
                )
            } catch (error: Exception) {
                runOnUiThread {
                    if (!isFinishing && !isDestroyed) {
                        showSessionReadError(
                            "历史消息读取失败。请重试；当前会话未被切换。",
                            error.javaClass.simpleName,
                        )
                    }
                }
                return@Thread
            }
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                val (conversationId, turns, agent) = restored
                if (!chatViewModel.switchSession(conversationId, label, agent)) return@runOnUiThread
                chatViewModel.replaceSessionTurns(turns)
                if (turns.isEmpty()) {
                    toast("这是一个空会话，没有保存的消息。")
                }
                inConversation = true
                showEntry(DrawerController.ID_NEW_CONVERSATION)
            }
        }.start()
    }

    private fun showSessionReadError(message: String, diagnosticCode: String) {
        AlertDialog.Builder(this)
            .setTitle("无法打开会话")
            .setMessage("$message\n诊断码：$diagnosticCode")
            .setPositiveButton("知道了", null)
            .show()
    }

    /**
     * WhereverCode C3 chat-bugfix：删除一个会话（二次确认）。删 ledger 会话行 +
     * conversation 历史；当前会话被删时切回新空对话并刷新列表。
     * 运行中拒绝删除（与切换/新建同一口径）。
     */
    private fun confirmDeleteSession(sessionId: String, label: String) {
        AlertDialog.Builder(this)
            .setTitle("删除会话")
            .setMessage("删除会话“$label”？该对话的全部消息记录都会删除，无法恢复。")
            .setPositiveButton("删除") { _, _ -> deleteSession(sessionId) }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun deleteSession(sessionId: String) {
        if (chatViewModel.isRunning() &&
            chatViewModel.currentSessionId() == sessionId
        ) {
            chatViewModel.stopTurnForNavigation()
        }
        val components = brainComponents
        Thread {
            val sessionName = try {
                components?.sessionLedger?.getSession(sessionId)?.name.orEmpty()
            } catch (_: Exception) {
                ""
            }
            val conversationId = if (sessionName.startsWith("chat:")) {
                sessionName.removePrefix("chat:")
            } else {
                sessionId
            }
            val relatedSessionIds = try {
                components?.sessionLedger?.listSessions("user")
                    ?.filter { it.name == "chat:$conversationId" }
                    ?.map { it.sessionId }
                    .orEmpty()
                    .plus(sessionId)
                    .plus(conversationId)
                    .distinct()
            } catch (_: Exception) {
                listOf(sessionId, conversationId).distinct()
            }
            // Pre-fix rows used random metadata ids while their ledger
            // messages used the chat conversation id. Clear every matching
            // alias only after the explicit delete confirmation above.
            // 存储失败/删后仍在 = FAILED，不假成功、不切走当前会话。
            val outcome = if (components == null) {
                SessionDeletionOutcome.FAILED
            } else {
                SessionDeletion.deleteAll(
                    relatedSessionIds,
                    deleteOne = { relatedId ->
                        var removed = components.sessionLedger.deleteSession(relatedId)
                        if (relatedId == conversationId) {
                            removed = components.conversationStore
                                .deleteConversation(conversationId) || removed
                        }
                        removed
                    },
                    stillExists = { relatedId ->
                        components.sessionLedger.getSession(relatedId) != null ||
                            (relatedId == conversationId &&
                                components.conversationStore
                                    .getConversation(conversationId) != null)
                    },
                )
            }
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                if (outcome != SessionDeletionOutcome.FAILED &&
                    chatViewModel.currentSessionId() == conversationId
                ) {
                    chatViewModel.newConversation()
                }
                refreshSessionList()
                toast(
                    when (outcome) {
                        SessionDeletionOutcome.DELETED -> "已删除会话。"
                        SessionDeletionOutcome.ALREADY_GONE -> "该会话已不存在。"
                        SessionDeletionOutcome.FAILED -> "删除会话失败：记录仍在，请重试。"
                    },
                )
            }
        }.start()
    }

    /**
     * WhereverCode C3 chat-bugfix：删除当前默认对话（二次确认）。删 Room 记录 +
     * 快照 + 已存会话 id，切回新空对话。
     */
    private fun confirmDeleteDefaultConversation() {
        AlertDialog.Builder(this)
            .setTitle("删除当前对话")
            .setMessage("删除当前默认对话？该对话的全部消息记录与快照都会删除，无法恢复。")
            .setPositiveButton("删除") { _, _ -> deleteDefaultConversation() }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun deleteDefaultConversation() {
        // 默认卡是合成行：删的必须是存下的默认会话 id，而不是当前
        // 正在看的会话。之前只删 currentSessionId，用户在别的会话
        // 时点默认卡删除，默认记录还在，卡看起来删不掉。
        val wasDefault = chatViewModel.isDefaultSession()
        if (wasDefault && chatViewModel.isRunning()) {
            chatViewModel.stopTurnForNavigation()
        }
        val ids = listOfNotNull(
            chatHistoryStore.loadCurrentSessionId(),
            chatViewModel.currentSessionId()?.takeIf { wasDefault },
        ).distinct()
        val components = brainComponents
        Thread {
            // 真删并复核：失败时不报已删除、不清快照/已存 id、
            // 不切走当前对话——快照清了记录还在，重启还会恢复
            // 出来，看起来就是「删不掉」。
            val outcome = when {
                ids.isEmpty() -> SessionDeletionOutcome.ALREADY_GONE
                components == null -> SessionDeletionOutcome.FAILED
                else -> SessionDeletion.deleteAll(
                    ids,
                    deleteOne = { id ->
                        var removed = false
                        components.sessionLedger.listSessions("user")
                            .filter { it.sessionId == id || it.name == "chat:$id" }
                            .forEach {
                                removed = components.sessionLedger
                                    .deleteSession(it.sessionId) || removed
                            }
                        removed = components.sessionLedger.deleteSession(id) || removed
                        removed = components.conversationStore
                            .deleteConversation(id) || removed
                        removed
                    },
                    stillExists = { id ->
                        components.sessionLedger.getSession(id) != null ||
                            components.sessionLedger.listSessions("user")
                                .any { it.name == "chat:$id" } ||
                            components.conversationStore.getConversation(id) != null
                    },
                )
            }
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                if (outcome == SessionDeletionOutcome.FAILED) {
                    refreshSessionList()
                    toast("删除默认对话失败：记录仍在，请重试。")
                    return@runOnUiThread
                }
                chatHistoryStore.clear()
                chatHistoryStore.clearCurrentSessionId()
                if (wasDefault) chatViewModel.newConversation()
                refreshSessionList()
                toast("已删除默认对话。")
            }
        }.start()
    }

    private fun backToSessionList() {
        inConversation = false
        showEntry(DrawerController.ID_HISTORY_SEARCH)
    }

    private fun newConversationFromList() {
        if (chatViewModel.newConversation()) {
            openNewConversationSession()
        }
    }

    private fun refreshSessionList() {
        val components = brainComponents
        if (components == null) {
            sessionListController.render("大脑加载中，稍候再看会话列表。", emptyList())
            return
        }
        Thread {
            val sessions = try {
                components.sessionLedger.listSessions("user")
            } catch (error: Exception) {
                runOnUiThread {
                    if (!isFinishing && !isDestroyed && currentEntry == DrawerController.ID_HISTORY_SEARCH) {
                        sessionListController.renderError(
                            "历史会话读取失败，当前没有显示为空列表。诊断码：${error.javaClass.simpleName}",
                        )
                    }
                }
                return@Thread
            }
            // WhereverCode C3 chat-bugfix：`chat:<id>` 碎片行用首条用户消息作显示名，
            // 裸 uuid 片段没法认。单条失败不影响整表。
            val titles = mutableMapOf<String, String>()
            val summaries = mutableMapOf<String, String>()
            for (session in sessions) {
                if (!session.name.startsWith("chat:")) continue
                try {
                    val conversationId = session.name.removePrefix("chat:")
                    val messages = components.conversationStore.listMessages(conversationId)
                    val first = messages.firstOrNull { it.role == "user" }
                    val lastReply = messages.lastOrNull { it.role == "assistant" }
                    val text = first?.content?.trim().orEmpty()
                    lastReply?.content?.trim()?.takeIf { it.isNotEmpty() }?.let {
                        summaries[session.sessionId] = it.replace(Regex("\\s+"), " ").take(64)
                    }
                    titles[session.sessionId] = when {
                        text.isNotEmpty() -> text.take(40)
                        messages.isEmpty() -> "空会话"
                        else -> "没有可显示的对话"
                    }
                } catch (_: Exception) {
                    titles[session.sessionId] = "暂时无法读取"
                }
            }
            val recentList = sessions.map { session ->
                val title = titles[session.sessionId] ?: session.name
                DrawerView.SessionItem(session.sessionId, title)
            }
            cachedRecentSessions = recentList
            val items = buildSessionListItems(
                sessions,
                titleOverrides = titles,
                summaryOverrides = summaries,
                memberLabel = { id ->
                    if (id == TurnTaskRecorder.LOCAL_AGENT_ID) LocalPlatform.APP_AGENT_NAME
                    else runCatching { agentStore.getAgent(id)?.displayName }.getOrNull() ?: id
                },
                timeLabel = { epochSeconds -> UiKit.shortTime(epochSeconds) },
            )
            val defaultSubtitle = "当前：${chatViewModel.currentSessionLabel()}"
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                sessionListController.render(defaultSubtitle, items)
                drawerView?.refresh()
            }
        }.start()
    }

    // ------------------------------------------------------------------
    // Chat
    // ------------------------------------------------------------------

    private fun bindChat() {
        chatListHost = screenChat.findViewById(R.id.messageListHost)
        // 内层视图改走宿主真实存在的公开属性：R.id.chatScroll /
        // R.id.messageList 在布局里已无声明，findViewById 查不到
        // （A3 曾在此引用导致编译失败，见 run 记录）。
        chatScroll = chatListHost.scrollView
        messageList = chatListHost.content
        // 对话组件收敛：列表呈现从 screen_chat.xml 挪到这里配置，
        // 与原 XML 逐项一致（无滚动条、clipToPadding=false、内容
        // padding 14/4/14/16）。
        chatScroll.clipToPadding = false
        chatScroll.isVerticalScrollBarEnabled = false
        chatScroll.isHorizontalScrollBarEnabled = false
        messageList.setPadding(dp(14), dp(4), dp(14), dp(16))
        // 对话组件收敛：输入区骨架由 ChatComposerView 承载；外壳
        // 控件仍在 screen_chat.xml 里声明、充气时由组件收编进插槽，
        // 下面的 findViewById 接线照旧。
        chatComposer = screenChat.findViewById(R.id.inputBox)
        inputPrompt = screenChat.findViewById(R.id.inputPrompt)
        approvalBanner = screenChat.findViewById(R.id.approvalBanner)
        buttonDirectMode = screenChat.findViewById(R.id.buttonDirectMode)
        buttonDirectMode.setOnClickListener {
            // 直连开关：关了就是真的关了（大脑不再拦截该对话的
            // 消息）；开了就只跟该 Agent 说话。切换后立刻刷新，
            // 状态马上可见。
            if (::chatViewModel.isInitialized) {
                chatViewModel.toggleConversationContinuity()
                updateChatRouteBanner()
            }
        }
        buttonModelSelect = screenChat.findViewById(R.id.buttonModelSelect)
        buttonModelSelect.setOnClickListener { showAcpModelPicker() }
        chatControls = screenChat.findViewById(R.id.chatControls)
        buttonChatPause = screenChat.findViewById(R.id.buttonChatPause)
        buttonChatStop = screenChat.findViewById(R.id.buttonChatStop)
        buttonChatResume = screenChat.findViewById(R.id.buttonChatResume)
        buttonChatChangeGoal = screenChat.findViewById(R.id.buttonChatChangeGoal)
        buttonChatConsole = screenChat.findViewById(R.id.buttonChatConsole)
        buttonAgentSelect = screenChat.findViewById(R.id.buttonAgentSelect)
        contextPill = screenChat.findViewById(R.id.contextPill)
        contextPill.setOnClickListener { showChatProjectPicker() }
        updateContextPill()
        brainCapsule = screenChat.findViewById(R.id.brainCapsule)
        buttonTaskMark = screenChat.findViewById(R.id.buttonTaskMark)
        buttonTaskMark.visibility = View.GONE
        updateTaskMarkChip()
        buttonScrollBottom = screenChat.findViewById(R.id.buttonScrollBottom)
        buttonScrollTop = screenChat.findViewById(R.id.buttonScrollTop)
        buttonSend = screenChat.findViewById(R.id.buttonSend)
        buttonPlus = screenChat.findViewById(R.id.buttonPlus)
        buttonSend.setOnClickListener { sendPrompt() }
        buttonPlus.setOnClickListener { showPlusMenu() }
        screenChat.findViewById<View>(R.id.buttonDictateDraft).setOnClickListener {
            launchVoiceDictation()
        }
        screenChat.findViewById<View>(R.id.buttonVoiceWaveform).setOnClickListener {
            toast("语音模式暂未开放")
        }
        // WhereverCode C2（批 2）：输入框状态驱动发送按钮（HomeScreenController）。
        inputPrompt.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(
                s: CharSequence?,
                start: Int,
                count: Int,
                after: Int,
            ) = Unit

            override fun onTextChanged(
                s: CharSequence?,
                start: Int,
                before: Int,
                count: Int,
            ) = Unit

            override fun afterTextChanged(s: Editable?) {
                homeScreenController.setInput(s?.toString().orEmpty())
                updateSendButton()
            }
        })
        // WhereverCode C2（批 2，第 4 步）：聊天屏内标题行已删（标题与新建功能
        // 原在 activity 顶栏；WhereverCode C2-3-R4 起顶栏改为品牌行，新建走抽屉
        // “对话”入口，见 bindShell）。
        // 阶段 3（U6）：键盘发送键（IME actionSend）直接发送。
        inputPrompt.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEND) {
                sendPrompt()
                true
            } else {
                false
            }
        }
        // 阶段 3（U4）：聊天页内控制——暂停/停止/继续。
        buttonChatPause.setOnClickListener {
            toast(chatViewModel.pause())
            updateTaskStatus(chatViewModel.stateNow())
        }
        buttonChatStop.setOnClickListener {
            // WhereverCode C1：停止二次确认——确认后才走原有停止逻辑。
            confirmStopDialog("停止执行？", "确定要停止当前正在执行的轮次吗？停止后本轮不会自动续跑。") {
                toast(chatViewModel.stop())
                updateTaskStatus(chatViewModel.stateNow())
            }
        }
        buttonChatResume.setOnClickListener {
            toast(chatViewModel.resume())
            updateTaskStatus(chatViewModel.stateNow())
        }
        // WhereverCode C2-3-R1：控制行补齐改目标/控制台（照 v2-02，一行等宽 pill）。
        // 改目标与任务页按钮同一语义（见 bindTasks）：先改目标，再回聊天输新目标。
        buttonChatChangeGoal.setOnClickListener {
            toast(chatViewModel.changeGoal())
            inConversation = true
            showEntry(DrawerController.ID_NEW_CONVERSATION)
            inputPrompt.requestFocus()
        }
        buttonChatConsole.setOnClickListener {
            // 控制父级落地：已实现并接现有 ConsoleScreenController。
            showEntry(DrawerController.ID_CONSOLE)
        }
        // WhereverCode C2-3-R1：原型图输入行里的 Agent 选择器（已有选 Agent 对话框）。
        buttonAgentSelect.setOnClickListener { showSelectAgentDialog() }
        // 设置清理 2（2026-11-11，Claude 标准）：当前大脑胶囊，点按打开
        // 设置页大脑列表切换（列表本身就是干净的切换器）。
        brainCapsule.setOnClickListener { showEntry(DrawerController.ID_SETTINGS) }
        // WhereverCode C2-3-R1 / maintainer 02:42：工作模式 id 持久化位（接线口子）。
        // 当前只有对话协作已实现；切换 UI 是第二步的活，这里只读存量、
        // 不展示切换、不改模式。
        homeScreenController.setWorkModeId(
            WorkMode.loadModeId(getSharedPreferences(WorkMode.PREFS_FILE, MODE_PRIVATE)).id,
        )
        // 阶段 3（U6）：回到底部按钮；仅在用户上滑离开底部时显示。
        buttonScrollBottom.setOnClickListener {
            chatListHost.scrollToBottom()
        }
        // 回到顶部按钮（Funk 2026-11-28 令，与回到底部反向成对）；
        // 仅在用户下滑离开顶部时显示。
        buttonScrollTop.setOnClickListener {
            chatListHost.scrollToTop()
        }
        chatScroll.viewTreeObserver.addOnScrollChangedListener { updateScrollBottomButton() }
        updateSendButton()
    }

    /** WhereverCode C2（批 2）：发送按钮跟随 HomeScreenController.canSend()。 */
    private fun updateSendButton() {
        if (!::buttonSend.isInitialized) return
        // WhereverCode 按主流改：有待发附件时即使输入框为空也可以发送（只发一张图也行）。
        val canSend = homeScreenController.canSend(allowEmptyText = pendingAttachments.isNotEmpty())
        // 对话组件收敛：发送状态呈现走共用输入区组件（enabled + alpha）。
        chatComposer.setSendEnabled(canSend)
        val showWaveform = inputPrompt.text.isNullOrBlank() && pendingAttachments.isEmpty()
        screenChat.findViewById<View>(R.id.buttonVoiceWaveform).visibility =
            if (showWaveform) View.VISIBLE else View.GONE
        buttonSend.visibility = if (showWaveform) View.GONE else View.VISIBLE
    }

    /** UI：+ 号菜单是底部抽屉“添加到对话”（Claude 参照），只放真实可用的操作。 */
    private fun showPlusMenu() {
        homeScreenController.togglePlusMenu()
        val dialog = PlusMenuSheet.show(
            activity = this,
            onDismiss = { homeScreenController.closePlusMenu() },
            onAction = { action ->
                homeScreenController.closePlusMenu()
                onPlusMenuAction(action)
            },
            webSearchEnabled = webSearchEnabled,
        )
        dialog.show()
    }

    private fun onPlusMenuAction(action: HomeScreenController.PlusMenuAction) {
        when (action) {
            HomeScreenController.PlusMenuAction.OPEN_PROJECTS -> showChatProjectPicker()
            HomeScreenController.PlusMenuAction.OPEN_TOOLS -> showEntry(DrawerController.ID_TOOLS_CONNECTIONS)
            HomeScreenController.PlusMenuAction.SELECT_AGENT -> showSelectAgentDialog()
            HomeScreenController.PlusMenuAction.SELECT_DEVICE -> showSelectDeviceDialog()
            // WhereverCode 按主流改（maintainer 2026-11-11）：第一批——相机 / 照片 / 文件 / 网页搜索。
            HomeScreenController.PlusMenuAction.TAKE_PHOTO -> launchCamera()
            HomeScreenController.PlusMenuAction.PICK_IMAGE -> pickImageLauncher.launch("image/*")
            HomeScreenController.PlusMenuAction.PICK_FILE -> pickFileLauncher.launch("*/*")
            HomeScreenController.PlusMenuAction.TOGGLE_WEB_SEARCH -> {
                webSearchEnabled = !webSearchEnabled
                chatPrefs.edit().putBoolean(KEY_WEB_SEARCH_ENABLED, webSearchEnabled).apply()
                toast(if (webSearchEnabled) "网页搜索已开启：大脑回答前会先联网搜" else "网页搜索已关闭")
            }
        }
    }

    /**
     * + 号菜单“选 Agent”：列真实已添加 Agent（agentStore），选后开私聊。
     * P1 确定性自动派活（2026-11-11）：先在后台算一遍路由（要读 Room
     * 任务库算负载，主线程不碰 Room），有首选时在列表顶部加一行
     * “★ 建议：…”——点它就是确认建议，点别的行就是改派；用户自己
     * 选 Agent 仍是功能，不是缺口。建议只按当前聊天项目 + 开发任务
     * 类型算（还没输入任务内容，类型未知时按开发任务算）。
     */
    private fun showSelectAgentDialog() {
        Thread {
            val agents = try {
                agentStore.listAgents()
            } catch (_: Exception) {
                emptyList()
            }
            // Agent 开关（2026-11-12）：选择器只列启用的 Agent——停用
            // 的不在这里出现（也不进建议）；全停用时如实提示去 Agent 页
            // 重新启用，不假装“暂无已添加 Agent”。
            val enabled = agents.enabledAgents().filter { it.kind != AgentKind.LOCAL_MODEL }
            val suggestion = suggestAgentForCurrentChat(enabled)
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                showSelectAgentDialogWithSuggestion(enabled, suggestion, allDisabled = agents.isNotEmpty() && enabled.isEmpty())
            }
        }.start()
    }

    private sealed interface AgentPickerRow {
        data class Suggested(val decision: RoutingDecision, val agent: AgentRecord) : AgentPickerRow
        data class Plain(val agent: AgentRecord) : AgentPickerRow
    }

    private fun showSelectAgentDialogWithSuggestion(
        agents: List<AgentRecord>,
        suggestion: AgentPickerRow.Suggested?,
        allDisabled: Boolean = false,
    ) {
        // 对齐 iOS 选择器结构（2026-11-25 Funk 定：安卓照 iOS 改）：
        // 分节面板——「智能建议」节（有建议给建议行、没有就明说暂无）、
        // 「可选 Agent（设备 / 平台 / 云端）」节、「管理 Agent」入口，
        // 节脚注是「单选规则」一行。选择器里不放模型入口。
        val density = resources.displayMetrics.density
        fun dp(v: Int): Int = (v * density).toInt()
        val gray = ContextCompat.getColor(this, android.R.color.darker_gray)
        val accentValue = android.util.TypedValue()
        theme.resolveAttribute(android.R.attr.colorPrimary, accentValue, true)
        val accent = accentValue.data
        fun tappable(view: View) {
            val tv = android.util.TypedValue()
            theme.resolveAttribute(android.R.attr.selectableItemBackground, tv, true)
            view.setBackgroundResource(tv.resourceId)
            view.isClickable = true
            view.isFocusable = true
        }
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(4), dp(20), dp(8))
        }
        fun header(text: String) = TextView(this).apply {
            this.text = text
            textSize = 13f
            setTextColor(gray)
            typeface = android.graphics.Typeface.DEFAULT_BOLD
            setPadding(0, dp(12), 0, dp(4))
        }
        fun note(text: String) = TextView(this).apply {
            this.text = text
            textSize = 14f
            setTextColor(gray)
            setPadding(0, dp(2), 0, dp(2))
        }
        fun row(name: String, sub: String?, onClick: () -> Unit): LinearLayout {
            val box = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(2), dp(8), dp(2), dp(8))
            }
            box.addView(TextView(this).apply { text = name; textSize = 16f })
            if (sub != null) {
                box.addView(TextView(this).apply {
                    text = sub
                    textSize = 12f
                    setTextColor(gray)
                    setPadding(0, dp(2), 0, 0)
                })
            }
            tappable(box)
            box.setOnClickListener { onClick() }
            return box
        }
        val dialog = AlertDialog.Builder(this)
            .setTitle("选择对话方")
            .setView(ScrollView(this).apply { addView(content) })
            .setNegativeButton("取消", null)
            .create()

        content.addView(row(
            "本机大脑（不使用 Agent）",
            "清除 Agent 默认对话方；新对话回到本机大脑",
        ) {
            dialog.dismiss()
            rememberDefaultConversationPartner(null)
            newConversationAndShow()
        })

        content.addView(header("智能建议"))
        if (suggestion != null) {
            content.addView(row(
                "★ " + suggestion.agent.displayName,
                suggestion.decision.shortReason,
            ) {
                dialog.dismiss()
                // A09：点行只选当前对话方，不顺手改默认；设为默认走
                // 下方每行的「设为默认」按钮（与 iOS 同口径）。
                // 点建议行 = 确认建议：记下决策，下一条任务建行时绑定。
                chatViewModel.acceptSuggestedAgent(suggestion.decision.decisionId, suggestion.agent.agentId)
                openAgentSession(suggestion.agent)
            })
        } else {
            content.addView(note("暂无明确建议，请手动选择 Agent。"))
        }

        content.addView(header("可选 Agent（设备 / 平台 / 云端）"))
        if (agents.isEmpty()) {
            content.addView(note("暂无已启用的 Agent：可在「Agent 与团队」中添加，或在设备配对后连接。"))
        } else {
            var defaultPartnerId = getSharedPreferences("chat_partner_prefs", MODE_PRIVATE)
                .getString("default_agent_id", null)
            // A09：每行独立「设为默认」按钮 + 本地/云端/远程设备标签
            // （AgentPickerLabels）；点行只选当前对话方，不改默认。
            val defaultButtons = mutableMapOf<String, Button>()
            val subtitleViews = mutableMapOf<String, TextView>()
            fun refreshDefaultMarks() {
                agents.forEach { other ->
                    val isDefault = other.agentId == defaultPartnerId
                    defaultButtons[other.agentId]?.apply {
                        text = AgentPickerLabels.setDefaultLabel(isDefault)
                        isEnabled = !isDefault
                    }
                    subtitleViews[other.agentId]?.text =
                        AgentPickerLabels.subtitle(other, isDefault)
                }
            }
            agents.forEach { agent ->
                val line = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = android.view.Gravity.CENTER_VERTICAL
                }
                val texts = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(dp(2), dp(8), dp(2), dp(8))
                    layoutParams = LinearLayout.LayoutParams(
                        0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f,
                    )
                }
                texts.addView(TextView(this).apply {
                    text = AgentPickerLabels.title(agent)
                    textSize = 16f
                })
                val subtitle = TextView(this).apply {
                    text = AgentPickerLabels.subtitle(agent, agent.agentId == defaultPartnerId)
                    textSize = 12f
                    setTextColor(gray)
                    setPadding(0, dp(2), 0, 0)
                }
                subtitleViews[agent.agentId] = subtitle
                texts.addView(subtitle)
                tappable(texts)
                texts.setOnClickListener {
                    dialog.dismiss()
                    // 点普通行 = 改派/手动选：建议作废，不再绑定；
                    // 不顺手改默认（设为默认走右侧按钮）。
                    chatViewModel.clearPendingRouting()
                    openAgentSession(agent)
                }
                line.addView(texts)
                val setDefault = Button(this).apply {
                    text = AgentPickerLabels.setDefaultLabel(agent.agentId == defaultPartnerId)
                    isEnabled = agent.agentId != defaultPartnerId
                    textSize = 12f
                    setOnClickListener {
                        rememberDefaultConversationPartner(agent.agentId)
                        defaultPartnerId = agent.agentId
                        refreshDefaultMarks()
                        toast("已将 ${agent.displayName} 设为默认对话方")
                    }
                }
                defaultButtons[agent.agentId] = setDefault
                line.addView(setDefault)
                content.addView(line)
            }
        }

        val manage = TextView(this).apply {
            text = "管理 Agent"
            textSize = 16f
            setTextColor(accent)
            setPadding(dp(2), dp(12), dp(2), dp(8))
        }
        tappable(manage)
        manage.setOnClickListener {
            dialog.dismiss()
            showEntry(DrawerController.ID_AGENTS_TEAM)
        }
        content.addView(manage)
        content.addView(TextView(this).apply {
            text = "单选规则：对话框仅保留一个勾选的 Agent，由用户自选对话方。"
            textSize = 12f
            setTextColor(gray)
            setPadding(0, dp(2), 0, dp(4))
        })

        dialog.show()
    }


    /**
     * P1 建议：按当前聊天项目 + 开发任务类型跑一遍确定性路由。
     * 任何一步失败都返回 null（无建议、对话框照旧），绝不因建议
     * 算不出来就挡住选 Agent。路由决策记进日志（供 eval 回看），
     * 只有算出首选时才返回。
     */
    private fun suggestAgentForCurrentChat(agents: List<AgentRecord>): AgentPickerRow.Suggested? {
        if (agents.isEmpty()) return null
        return try {
            val comps = brainComponents
            val evalLogStore = comps?.evalLogStore ?: SharedPreferencesEvalLogStore(this)
            val routingLog = comps?.routingDecisionLog ?: SharedPreferencesRoutingDecisionLog(this)
            val cardStore = comps?.capabilityCardStore ?: SharedPreferencesCapabilityCardStore(this)
            val devices = try {
                remoteDeviceStore.listDevices()
            } catch (_: Exception) {
                emptyList()
            }
            val pairedDeviceIds = devices.mapNotNull { device ->
                device.deviceId.takeIf {
                    pairingSnapshot.load(it)?.state == PairingState.CONFIRMED
                }
            }.toSet()
            val projectId = try {
                chatViewModel.currentProjectId()
            } catch (_: Exception) {
                null
            }
            val projectLocations = if (projectId != null) {
                try {
                    projectStore.locationsForProject(projectId)
                } catch (_: Exception) {
                    emptyList()
                }
            } else {
                emptyList()
            }
            val allLocations = try {
                projectStore.listProjects().flatMap { project ->
                    projectStore.locationsForProject(project.projectId)
                }
            } catch (_: Exception) {
                emptyList()
            }
            val tasks = try {
                comps?.taskStore?.listTasks() ?: emptyList()
            } catch (_: Exception) {
                emptyList()
            }
            val evalEntries = try {
                evalLogStore.listEntries()
            } catch (_: Exception) {
                emptyList()
            }
            val now = System.currentTimeMillis() / 1000
            val cards = CapabilityCards.build(
                agents = agents,
                devices = devices,
                pairedDeviceIds = pairedDeviceIds,
                allLocations = allLocations,
                tasks = tasks,
                evalEntries = evalEntries,
                helloRepos = try {
                    cardStore.helloRepos()
                } catch (_: Exception) {
                    emptyMap()
                },
                nowEpochSeconds = now,
            )
            val requirement = RoutingRequirement(
                projectId = projectId,
                taskType = TaskType.CODE,
                allowMetered = false,
                nowEpochSeconds = now,
            )
            val cooldowns = EvalScorecard.consecutiveFailures(evalEntries, now)
            val decision = CapabilityRouter.route(
                cards = cards,
                requirement = requirement,
                cooldowns = cooldowns,
                projectHasDeviceLocation = projectLocations.any { it.homeKind == ProjectHomeKind.DEVICE },
            )
            try {
                routingLog.record(decision)
            } catch (_: Exception) {
                // 决策日志记失败不影响建议本身。
            }
            val chosenId = decision.chosenAgentId ?: return null
            val agent = agents.firstOrNull { it.agentId == chosenId } ?: return null
            AgentPickerRow.Suggested(decision, agent)
        } catch (_: Exception) {
            null
        }
    }

    /**
     * P1 能力卡：hello 成功一次，就把 Hand 广播的仓库快照存下来
     * （分支/commit 实测值，供下次路由建卡用）。存失败不影响配对 /
     * 探测主流程。调用点：配对成功、重新发现、远端探针、发起配对。
     */
    private fun noteHelloForCapabilityCards(hello: RemoteHello) {
        try {
            val store = brainComponents?.capabilityCardStore
                ?: SharedPreferencesCapabilityCardStore(this)
            store.noteHello(hello.deviceId, hello)
            // 通用模型切换：hello 带 ACP 模型清单时喂给单聊选择器。
            if (::chatViewModel.isInitialized) {
                for (agent in hello.agents) {
                    chatViewModel.noteAcpModels(
                        agent.agentId, agent.acpModels, agent.selectedModel)
                }
            }
        } catch (_: Exception) {
            // 快照存失败不影响主流程。
        }
    }

    /**
     * + 号菜单“选设备”：后台做一次真实 LAN 发现（5 秒 mDNS，与
     * refreshAgents 同一数据源）+ 已配对记录；未接入设备一律标
     * “不可用”，绝不伪造在线态。已配对设备目前路由到 Agent 页内
     * 的设备区段（设备独立入口是批 2 第 3 步的 showEntry 路由）。
     */
    private fun showSelectDeviceDialog() {
        toast("正在发现局域网设备…")
        Thread {
            val discovered = try {
                runBlocking { lanTransport.discover(5000) }
            } catch (_: Exception) {
                emptyList()
            }
            val pairings = try {
                pairingStore.all()
            } catch (_: Exception) {
                emptyList()
            }
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                showDevicePicker(discovered, pairings)
            }
        }.start()
    }

    private fun showDevicePicker(
        discovered: List<DiscoveredPeer>,
        pairings: List<PairingRecord>,
    ) {
        // 名单组装走 buildDevicePickerRows（与设备页同一合并口径：
        // 配对记录与远程设备记录按 deviceId 合并，同机只出一行）。
        // 取远程设备名单失败时按空名单组装，不让整张对话框打不开。
        val devices = try {
            remoteDeviceStore.listDevices()
        } catch (_: Exception) {
            emptyList()
        }
        val rows = buildDevicePickerRows(pairings, discovered, devices)
        AlertDialog.Builder(this)
            .setTitle("选设备")
            .setItems(rows.map { it.label }.toTypedArray()) { _, which ->
                val remoteId = rows[which].remoteDeviceId
                if (remoteId == DEVICE_PICKER_ADD_ID) {
                    showAddRemoteDeviceDialog()
                    return@setItems
                }
                if (rows[which].enabled) {
                    showEntry(DrawerController.ID_DEVICES)
                    toast(
                        if (remoteId != null) "远程设备已接入，可在 Agent 页选它的 Agent 对话"
                        else "设备在 Agent 页内查看",
                    )
                } else {
                    toast("该设备未接入，跨设备对话尚未实现")
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    /**
     * 阶段 B（WhereverCode 紧急开发）：添加远程设备（手动填主机/端口，如远程设备）。
     *
     * 流程：填显示名 + 主机 + 端口 → 后台 hello 探测（拿对方真实
     * device_id、公钥与 Agent 清单；探测本身不建立任何信任）→
     * 弹窗请用户核对服务端指纹 → 确认后存设备、配对、保存发现的
     * Agent 记录。指纹须与 VPS 上 `hand_server.py fingerprint`
     * 的输出一致，否则不要确认。
     */
    /**
     * 添加设备入口（WhereverCode 配对集成，2026-11-11；maintainer 10:30 定：主流通用
     * 技术优先，三条路按顺序排）。
     *
     * 路 1（先走）：局域网发现（5 秒 mDNS，`_wherevercode._tcp`；
     * Hand 启动后广播，没广播的设备这里看不到）→ 点一台进配对
     * （指纹核对 + 6 位配对码，双向确认）；没发现就手输 IP（同屏入口）。
     * 路 2 / 路 3（后走）：“在新设备上安装 Hand”→ 通用一键运行脚本
     * 在前、WhereverCode 一键安装（App 直连 SSH）在后（DeviceInstallController
     * 的路线选择）。两个入口（聊天设备选择器 + 设备页 onAddRemote）
     * 都汇到这里。
     */
    private fun showAddRemoteDeviceDialog() {
        toast("正在发现局域网设备…")
        Thread {
            // 并行执行零依赖 UDP 广播发现（UDP 48766）与 mDNS 发现，按 deviceId 合并去重。
            var udpPeers: List<DiscoveredPeer> = emptyList()
            val udpThread = Thread {
                udpPeers = try {
                    HandDiscovery.discover(2000)
                } catch (_: Exception) {
                    emptyList()
                }
            }.apply { start() }
            val mdnsPeers = try {
                runBlocking { lanTransport.discover(2500) }
            } catch (_: Exception) {
                emptyList()
            }
            try {
                udpThread.join(2500)
            } catch (_: InterruptedException) {
            }
            val discovered = HandDiscovery.mergePeers(udpPeers, mdnsPeers)
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                showAddDeviceSheet(discovered)
            }
        }.start()
    }

    /** 添加设备单：扫码配对 + 粘贴配对链接 + 附近发现/重新扫描 + 手动连接 + 安装 Hand。 */
    private fun showAddDeviceSheet(discovered: List<DiscoveredPeer>) {
        val rows = mutableListOf<String>()
        val actions = mutableListOf<() -> Unit>()
        rows += "扫码配对设备（推荐）"
        actions += { launchHandPairingScan() }
        rows += "粘贴设备配对链接…"
        actions += { showHandPairingPasteDialog() }
        discovered.forEach { peer ->
            val caps = if (peer.capabilities.isNotEmpty()) {
                " · ${peer.capabilities.size} 项能力"
            } else {
                ""
            }
            rows += "${peer.displayName}（${peer.host}:${peer.port}）$caps"
            actions += { requestPairing(peer) }
        }
        if (discovered.isEmpty()) {
            rows += "附近暂未发现 Hand 设备（点此重新扫描）"
            actions += { showAddRemoteDeviceDialog() }
        }
        rows += "手动连接（主机/地址）…"
        actions += { showManualRemoteDeviceForm() }
        rows += "在新设备上安装 Hand"
        actions += { startDeviceInstall() }
        AlertDialog.Builder(this)
            .setTitle("添加设备")
            .setItems(rows.toTypedArray()) { _, which ->
                actions[which]()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    /** 调起相机扫码识别设备配对二维码（也兼容平台配对二维码）。 */
    private fun launchHandPairingScan() {
        val intent = Intent(this, PairingScanActivity::class.java).apply {
            putExtra(PairingScanActivity.EXTRA_HINT_TEXT, "将设备终端显示的配对二维码对准取景框")
        }
        pairingScanLauncher.launch(intent)
    }

    /** 只输入 6 位配对码：先发现附近 Hand，唯一设备时自动配对。 */
    private fun pairHandByCodeOnly(code: String) {
        toast("正在发现附近设备…")
        Thread {
            val peers = runCatching { HandDiscovery.discover(timeoutMs = 3000) }.getOrDefault(emptyList())
            runOnUiThread {
                when {
                    peers.size == 1 -> {
                        val peer = peers.single()
                        autoPairHandFromPayload(
                            HandPairingPayload(
                                host = peer.host,
                                port = peer.port,
                                fingerprintSha256 = peer.fingerprintSha256,
                                code = code,
                                displayName = peer.displayName,
                                deviceId = peer.deviceId,
                            ),
                        )
                    }
                    peers.isEmpty() -> toast("没发现附近设备：请确认 Hand 已启动且手机与设备同一网络，或改用扫码/粘贴配对链接。")
                    else -> toast("发现多台设备：请改用扫码或粘贴配对链接指定设备。")
                }
            }
        }.start()
    }

    /** 粘贴设备配对链接（wherevercode://pair-hand?... 或 JSON），零填地址/端口/配对码自动配对。 */
    private fun showHandPairingPasteDialog() {
        val clipboard = getSystemService(android.content.ClipboardManager::class.java)
        val clipText = clipboard?.primaryClip?.takeIf { it.itemCount > 0 }
            ?.getItemAt(0)?.coerceToText(this)?.toString()?.trim().orEmpty()
        val prefill = if (HandPairingPayload.parse(clipText) != null) clipText else ""
        val input = EditText(this).apply {
            hint = "粘贴配对链接（wherevercode://pair-hand?...）"
            setText(prefill)
            setSingleLine(false)
        }
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), dp(8))
            addView(input)
        }
        AlertDialog.Builder(this)
            .setTitle("粘贴设备配对链接")
            .setMessage("粘贴 Hand 启动或运行 wc-hand pair-code 打印的配对链接，也可只输入 6 位配对码（将自动发现附近设备），将自动核对指纹并完成配对，无需手动填 IP 或配对码。")
            .setView(container)
            .setPositiveButton("自动配对") { _, _ ->
                val raw = input.text?.toString().orEmpty().trim()
                val payload = HandPairingPayload.parse(raw)
                when {
                    payload != null -> autoPairHandFromPayload(payload)
                    raw.matches(Regex("\\d{6}")) -> pairHandByCodeOnly(raw)
                    else -> toast("配对链接无效：请粘贴完整配对链接，或只输入 6 位配对码。")
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    /**
     * 零摩擦自动配对 Hand 设备（扫码 / 粘贴链接 / 深链共用）：
     * 1. 连目标机拿 hello；2. 严格校验服务端公钥 SHA-256 与二维码/链接里的 fp 一致（防中间人）；
     * 3. 自动发密封 cross_device_pair_confirm(code)；4. 批准后直接落盘保存设备。
     */
    private fun autoPairHandFromPayload(payload: HandPairingPayload) {
        val label = payload.displayName.ifBlank { "${payload.host}:${payload.port}" }
        toast("正在自动配对 $label…")
        Thread {
            try {
                val identity = deviceIdentityStore.getOrCreate()
                val probeHost = payload.publicHost.ifBlank { payload.host }
                val fallbackHost = if (payload.publicHost.isNotBlank() && payload.publicHost != payload.host) payload.host else null
                val probePeer = DiscoveredPeer(
                    deviceId = payload.deviceId.ifBlank { "probe" },
                    displayName = label,
                    host = probeHost,
                    port = payload.port,
                    fingerprintSha256 = payload.fingerprintSha256,
                    capabilities = listOf("hand"),
                    fallbackHost = fallbackHost,
                )
                val hello = runBlocking {
                    directTransport.fetchHelloUnverified(
                        probePeer,
                        identity.deviceId,
                        identity.publicKey,
                    )
                }
                if (hello.displayName.lowercase() == "agy") {
                    runOnUiThread { toast("agy 是 Agent，不得登记为设备。请在 Agent 页面添加。") }
                    return@Thread
                }
                val actualFp = MessageDigest.getInstance("SHA-256").digest(hello.publicKey)
                    .joinToString("") { "%02x".format(it) }
                if (!actualFp.equals(payload.fingerprintSha256, ignoreCase = true)) {
                    runOnUiThread {
                        toast("安全校验失败：远端设备公钥指纹与配对二维码不符，已拒绝连接。")
                    }
                    return@Thread
                }
                if (payload.deviceId.isNotBlank() && hello.deviceId != payload.deviceId) {
                    runOnUiThread {
                        toast("安全校验失败：远端设备 ID（${hello.deviceId}）与配对链接（${payload.deviceId}）不一致。")
                    }
                    return@Thread
                }
                val targetName = payload.displayName.ifBlank { hello.displayName }
                val confirmPeer = DiscoveredPeer(
                    deviceId = hello.deviceId,
                    displayName = targetName,
                    host = probeHost,
                    port = payload.port,
                    fingerprintSha256 = actualFp,
                    capabilities = listOf("hand"),
                    fallbackHost = fallbackHost,
                )
                val result = runBlocking {
                    PairingClient.sendPairConfirm(
                        confirmPeer,
                        identity.deviceId,
                        identity.privateKey,
                        hello.publicKey,
                        payload.code,
                    )
                }
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    when (result) {
                        PairConfirmResult.Approved -> {
                            confirmRemoteDevice(
                                targetName,
                                payload.host,
                                payload.port,
                                hello,
                                actualFp,
                                payload.publicHost,
                            )
                        }
                        is PairConfirmResult.Rejected -> toast("配对被拒绝：${result.reason}")
                        is PairConfirmResult.Failed -> toast("自动配对失败：${result.reason}")
                    }
                }
            } catch (e: Exception) {
                runOnUiThread { toast("自动配对失败：${e.message}") }
            }
        }.start()
    }

    /** 路 2 / 路 3：去新设备上装 Hand（通用脚本在前、WhereverCode 一键安装在后）。 */
    private fun startDeviceInstall() {
        val assetReader = AssetReader { path ->
            try {
                assets.open(path).use { it.readBytes() }
            } catch (_: Exception) {
                null
            }
        }
        DeviceInstallController(
            activity = this,
            assetReader = assetReader,
            sessionFactory = JschSshSessionFactory(),
            onPairInstalled = { displayName, host, port, workPath ->
                probeAndAddRemoteDevice(displayName, host, port, workPath = workPath)
            },
            onPairExisting = { workPath -> showManualRemoteDeviceForm(workPath) },
        ).start()
    }

    /**
     * 手动配对表单（A16 返修，与 iOS 手动连接对齐）：名称 / 主机 +
     * 高级设置（端口 / 公网直连 / 工作路径），工作路径即默认授权目录
     * （默认 ~/Projects，Hand 安装页过来的预填值优先）。
     * 配对成功后工作路径存入 RemoteDevice.defaultFolder。
     */
    private fun showManualRemoteDeviceForm(prefillWorkPath: String = InstallGuide.DEFAULT_WORK_PATH) {
        val nameInput = EditText(this).apply {
            hint = "显示名，如：远程设备"
            setSingleLine(true)
        }
        val hostInput = EditText(this).apply {
            hint = "内网地址，如：192.0.2.10"
            setSingleLine(true)
            inputType = InputType.TYPE_CLASS_TEXT
        }
        // WhereverCode 公网直连（2026-11-11）：可选；填了连接优先走它，
        // 连不上自动回落内网地址。留空 = 只走内网地址。
        val publicHostInput = EditText(this).apply {
            hint = "公网直连地址（可选），如：公网 IP；留空只走内网"
            setSingleLine(true)
            inputType = InputType.TYPE_CLASS_TEXT
        }
        val portInput = EditText(this).apply {
            setText(DirectTransport.HAND_PORT.toString())
            setSingleLine(true)
            inputType = InputType.TYPE_CLASS_NUMBER
        }
        // 工作路径 / 默认授权目录（A16，与 iOS 一致）：高级设置内，
        // 默认 ~/Projects，可改任意默认目录，配对后落盘。
        val workPathInput = EditText(this).apply {
            hint = "默认授权目录（如 ~/Projects）"
            setText(prefillWorkPath.ifBlank { InstallGuide.DEFAULT_WORK_PATH })
            setSingleLine(true)
            inputType = InputType.TYPE_CLASS_TEXT
        }
        val relayAddressInput = EditText(this).apply {
            hint = "TCP 中继地址（可选）host:port，如 relay.example.com:18744"
            setSingleLine(true)
            inputType = InputType.TYPE_CLASS_TEXT
        }
        val relayTokenInput = EditText(this).apply {
            hint = "TCP 中继令牌（可选）"
            setSingleLine(true)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        val advanced = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            addView(TextView(this@MainActivity).apply { text = "端口（默认 18743）" })
            addView(portInput)
            addView(publicHostInput)
            addView(TextView(this@MainActivity).apply { text = "工作路径" })
            addView(workPathInput)
            addView(relayAddressInput)
            addView(relayTokenInput)
        }
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), dp(8))
            addView(nameInput)
            addView(hostInput)
            addView(Button(this@MainActivity).apply {
                text = "高级设置（端口 / 公网直连 / 工作路径）"
                setOnClickListener {
                    advanced.visibility =
                        if (advanced.visibility == View.VISIBLE) View.GONE else View.VISIBLE
                }
            })
            addView(advanced)
        }
        AlertDialog.Builder(this)
            .setTitle("添加远程设备")
            .setMessage("填 VPS 的 Tailscale IP 与 Hand 端口（默认 18743）。有公网直连地址可在高级设置里再填一行：连接优先走公网，连不上自动回落内网。工作路径（默认授权目录）也在高级设置里。连接后会请你核对服务端指纹，确认后才配对。")
            .setView(container)
            .setPositiveButton("连接") { _, _ ->
                val displayName = nameInput.text.toString().trim()
                val host = hostInput.text.toString().trim()
                val publicHost = publicHostInput.text.toString().trim()
                val workPath = workPathInput.text.toString().trim()
                val port = portInput.text.toString().trim().toIntOrNull()
                    ?: DirectTransport.HAND_PORT
                if (displayName.isEmpty() || host.isEmpty()) {
                    toast("请填写显示名与主机。")
                    return@setPositiveButton
                }
                probeAndAddRemoteDevice(displayName, host, port, publicHost, workPath,
                    relayAddressInput.text.toString().trim(),
                    relayTokenInput.text.toString().trim())
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun probeAndAddRemoteDevice(displayName: String, host: String, port: Int, publicHost: String = "", workPath: String = "", tcpRelayAddress: String = "", tcpRelayToken: String = "") {
        // agy 拦截（控制对齐批一，2026-11-27，与 iOS 同口径）：agy 是
        // Agent，不得登记为设备——名字填 agy 或对方 hello 自报 agy
        // 都当场拦下，指引去 Agent 页添加。
        if (displayName.trim().lowercase() == "agy") {
            toast("agy 是 Agent，不得登记为设备。请在 Agent 页面添加。")
            return
        }
        toast("正在连接 $host:$port…")
        Thread {
            try {
                val identity = deviceIdentityStore.getOrCreate()
                // WhereverCode 公网直连：探测也走首选→回落——填了公网地址先探
                // 公网，探不上再探内网；两路都探不上才报失败。
                val probePeer = DiscoveredPeer(
                    deviceId = "probe",
                    displayName = displayName,
                    host = publicHost.ifBlank { host },
                    port = port,
                    fingerprintSha256 = "",
                    capabilities = listOf("hand"),
                    fallbackHost = if (publicHost.isNotBlank() && publicHost != host) host else null,
                )
                val hello = runBlocking {
                    directTransport.fetchHelloUnverified(
                        probePeer,
                        identity.deviceId,
                        identity.publicKey,
                    )
                }
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    if (hello.displayName.lowercase() == "agy") {
                        toast("agy 是 Agent，不得登记为设备。请在 Agent 页面添加。")
                        return@runOnUiThread
                    }
                    showPairingDialog(displayName, host, port, hello, publicHost, workPath, tcpRelayAddress, tcpRelayToken)
                }
            } catch (e: Exception) {
                runOnUiThread { toast("连接失败：${e.message}") }
            }
        }.start()
    }

    /**
     * 配对对话框（WhereverCode 配对集成，2026-11-11）：双向确认，一次完成两边。
     *
     * 第一道（手机验对方）：显示服务端指纹全文（前 16 位大字 + 全文），
     * 用户核对与目标设备上显示的指纹一致（安装时已显示，或跑
     * hand_server.py fingerprint 查看）。第二道（对方验手机）：
     * 用户填入 6 位配对码（安装时已显示，或在目标设备上跑
     * hand_server.py pair-code 查看）；App 发密封配对确认帧，
     * 对方验码通过才 APPROVED——手机侧与 Hand 侧同时完成，不再
     * 出现“手机以为配好了、Hand 那边还是待批准”的半截状态。
     * 码错/锁定/超时都如实报错，不静默。
     */
    private fun showPairingDialog(
        displayName: String,
        host: String,
        port: Int,
        hello: RemoteHello,
        publicHost: String = "",
        workPath: String = "",
        tcpRelayAddress: String = "",
        tcpRelayToken: String = "",
    ) {
        val fingerprint = MessageDigest.getInstance("SHA-256").digest(hello.publicKey)
            .joinToString("") { "%02x".format(it) }
        val agentsText = if (hello.agents.isEmpty()) {
            "该设备上没有可用的 Agent。"
        } else {
            "发现 ${hello.agents.size} 个 Agent：" +
                hello.agents.joinToString("、") { it.displayName }
        }
        val codeInput = EditText(this).apply {
            hint = "6 位配对码"
            setSingleLine(true)
            inputType = InputType.TYPE_CLASS_NUMBER
            filters = arrayOf(InputFilter.LengthFilter(PairingClient.PAIR_CODE_LENGTH))
        }
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), dp(8))
            addView(
                TextView(this@MainActivity).apply {
                    text = "设备：${hello.displayName}（${hello.deviceId}）\n" +
                        "指纹：${fingerprint.take(16)}…\n$fingerprint\n$agentsText\n\n" +
                        "请核对指纹与目标设备上显示的一致（安装时已显示，或跑 hand_server.py fingerprint 查看）。"
                    setTextIsSelectable(true)
                },
            )
            addView(
                TextView(this@MainActivity).apply {
                    text = "配对码（6 位数字）："
                    setPadding(0, dp(12), 0, dp(4))
                },
            )
            addView(codeInput)
            addView(
                TextView(this@MainActivity).apply {
                    text = "配对码在目标设备安装时已显示，或在目标设备上跑 hand_server.py pair-code 查看。"
                    setPadding(0, dp(6), 0, 0)
                },
            )
            // 远程刷新配对码（控制对齐批一，2026-11-27，与 iOS 同口径）：
            // 本机已持有该设备的配对公钥（此前已获授权）时，可免去到
            // 目标机跑命令——经密封管理通道请 Hand 轮换配对码并自动
            // 填入上方输入框。持有与否以 pairingManager 的公钥记录为
            // 准（与 wsHandClient 的可建连条件一致）；Hand 侧仍会核
            // 本机的 client_status，未批准照样如实回失败。
            // 线程纪律（2026-11-27 实测修复）：peerPublicKey 会读
            // Room 配对信任库，主线程直查抛 IllegalStateException，
            // f50619e8 曾因此配对框一打开即崩。视图先以 GONE 建好，
            // 后台查到本机持有该设备公钥再回主线程显示，语义不变。
            val refreshNotice = TextView(this@MainActivity).apply {
                setPadding(0, dp(6), 0, 0)
                visibility = View.GONE
            }
            val refreshButton = Button(this@MainActivity).apply {
                text = "免命令行远程刷新配对码"
                visibility = View.GONE
            }
            run {
                refreshButton.setOnClickListener {
                    refreshButton.isEnabled = false
                    refreshButton.text = "正在请求远端刷新…"
                    Thread {
                        val peer = DiscoveredPeer(
                            deviceId = hello.deviceId,
                            displayName = hello.displayName,
                            host = publicHost.ifBlank { host },
                            port = port,
                            fingerprintSha256 = fingerprint,
                            capabilities = listOf("hand"),
                            fallbackHost = if (publicHost.isNotBlank() && publicHost != host) host else null,
                        )
                        val result = try {
                            val client = wsHandClient(peer)
                            if (client == null) {
                                HandAdminResult.Failed("本地未持有该设备的配对公钥，无法发起授权刷新，请在目标机上直接运行 pair-code 命令。")
                            } else {
                                runBlocking { client.requestHandAdmin(peer, "rotate_pair_code", emptyMap()) }
                            }
                        } catch (e: Exception) {
                            HandAdminResult.Failed("远程刷新失败：${e.message ?: e.javaClass.simpleName}")
                        }
                        runOnUiThread {
                            if (isFinishing || isDestroyed) return@runOnUiThread
                            refreshButton.isEnabled = true
                            refreshButton.text = "免命令行远程刷新配对码"
                            when (result) {
                                is HandAdminResult.Ok -> {
                                    val newCode = result.args["pair_code"]
                                    if (newCode.isNullOrBlank()) {
                                        refreshNotice.text = "远程刷新失败：回包里没有配对码。"
                                    } else {
                                        codeInput.setText(newCode)
                                        refreshNotice.text = "已由已认证设备授权刷新新配对码：$newCode（${result.args["expires_in"] ?: "300"} 秒有效）"
                                    }
                                }
                                is HandAdminResult.Failed -> {
                                    refreshNotice.text = "远程刷新失败：${result.reason}"
                                }
                            }
                        }
                    }.start()
                }
                addView(refreshButton)
                addView(refreshNotice)
            }
            Thread {
                val hasPeerKey = try {
                    pairingManager.peerPublicKey(hello.deviceId) != null
                } catch (e: Exception) {
                    false
                }
                if (hasPeerKey) {
                    runOnUiThread {
                        if (isFinishing || isDestroyed) return@runOnUiThread
                        refreshButton.visibility = View.VISIBLE
                        refreshNotice.visibility = View.VISIBLE
                    }
                }
            }.start()
        }
        AlertDialog.Builder(this)
            .setTitle("配对：核对指纹 + 配对码")
            .setView(container)
            .setPositiveButton("确认配对") { _, _ ->
                val code = codeInput.text.toString().trim()
                if (!PairingClient.isValidPairCode(code)) {
                    toast("配对码必须是 6 位数字。")
                    return@setPositiveButton
                }
                confirmPairingWithCode(displayName, host, port, hello, fingerprint, code, publicHost, workPath, tcpRelayAddress, tcpRelayToken)
            }
            .setNegativeButton("取消", null)
            .show()
    }

    /** 配对码发给对方验：密封配对确认帧，对方批准后才落盘、才算配对完成。 */
    private fun confirmPairingWithCode(
        displayName: String,
        host: String,
        port: Int,
        hello: RemoteHello,
        fingerprint: String,
        code: String,
        publicHost: String = "",
        workPath: String = "",
        tcpRelayAddress: String = "",
        tcpRelayToken: String = "",
    ) {
        toast("正在向 ${hello.displayName} 发送配对确认…")
        Thread {
            try {
                val identity = deviceIdentityStore.getOrCreate()
                val peer = DiscoveredPeer(
                    deviceId = hello.deviceId,
                    displayName = displayName,
                    host = host,
                    port = port,
                    fingerprintSha256 = fingerprint,
                    capabilities = listOf("hand"),
                )
                val result = runBlocking {
                    PairingClient.sendPairConfirm(
                        peer,
                        identity.deviceId,
                        identity.privateKey,
                        hello.publicKey,
                        code,
                    )
                }
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    when (result) {
                        PairConfirmResult.Approved -> {
                            confirmRemoteDevice(displayName, host, port, hello, fingerprint, publicHost, workPath, tcpRelayAddress, tcpRelayToken)
                        }
                        is PairConfirmResult.Rejected -> {
                            // 码错/锁定：服务端原话就是原因，留在配对对话框里重填。
                            toast(result.reason)
                            showPairingDialog(displayName, host, port, hello, publicHost, workPath, tcpRelayAddress, tcpRelayToken)
                        }
                        is PairConfirmResult.Failed -> {
                            toast(result.reason)
                        }
                    }
                }
            } catch (e: Exception) {
                runOnUiThread { toast("配对失败：${e.message}") }
            }
        }.start()
    }

    private fun confirmRemoteDevice(
        displayName: String,
        host: String,
        port: Int,
        hello: RemoteHello,
        fingerprint: String,
        publicHost: String = "",
        workPath: String = "",
        tcpRelayAddress: String = "",
        tcpRelayToken: String = "",
    ) {
        Thread {
            try {
                val nowSeconds = System.currentTimeMillis() / 1000
                // 断点续配时保留最初添加时间，不拿重配时间冒充。
                val existing = try {
                    remoteDeviceStore.getDevice(hello.deviceId)
                } catch (_: Exception) {
                    null
                }
                val addedAt = existing?.addedAtEpochSeconds?.takeIf { it > 0 } ?: nowSeconds
                val device = RemoteDevice(
                    deviceId = hello.deviceId,
                    displayName = displayName,
                    host = host,
                    port = port,
                    publicHost = publicHost,
                    addedAtEpochSeconds = addedAt,
                    // 刚配对成功：hello 通过，本次即最后在线；对方刚批准，
                    // 服务端状态就是 APPROVED（不是 hello 里旧的 PENDING）。
                    lastSeenEpochSeconds = nowSeconds,
                    lastServerStatus = "APPROVED",
                    // Hand 自更新（2026-11-12）：配对成功时 hello 里报的
                    // Hand 版本原样存下来，设备卡据此显示“可更新/最新”。
                    handVersion = hello.handVersion,
                    // 经 Hand hello 加进来的设备就是一台 Hand 服务端：
                    // 能托管项目文件夹、执行 Agent、读写工作区（能力以服务端
                    // 代码为准；控制面/建项目/collab/git 基线一律关着）。
                    capabilities = handServerCapabilities(),
                    protocolCapabilities = handServerProtocolCapabilities(),
                    // A16：手动连接/安装页填的工作路径（默认授权目录）
                    // 落盘；本次没填（扫码/发现等入口）则保留旧记录的，
                    // 不拿空值覆盖。
                    defaultFolder = workPath.trim().ifBlank { existing?.defaultFolder ?: "" },
                    tcpRelayAddress = tcpRelayAddress.trim().ifBlank { existing?.tcpRelayAddress ?: "" },
                    tcpRelayToken = tcpRelayToken.trim().ifBlank { existing?.tcpRelayToken ?: "" },
                )
                val deviceErrors = RemoteDeviceValidation.validate(device)
                if (deviceErrors.isNotEmpty()) {
                    throw IllegalArgumentException(
                        "设备 id（${hello.deviceId}）不符合要求：${deviceErrors.joinToString("；")}。" +
                            "服务端报的 id 原样采用；如仍不符合，请在服务端用 hand_server.py serve " +
                            "--device-id <字母/数字/-/_/.> 重启服务。",
                    )
                }
                remoteDeviceStore.saveDevice(device)
                val peer = device.toDiscoveredPeer(fingerprint)
                // 中继自动配置：配对后经密封 admin 拿中继地址+令牌自动保存，
                // 用户不用手填（失败不挡配对，下次连接直连仍可用）。
                if (device.tcpRelayAddress.isBlank()) {
                    try {
                        val client = wsHandClient(peer)
                        if (client != null) {
                            val r = runBlocking {
                                client.requestHandAdmin(peer, "device_status", emptyMap())
                            }
                            if (r is HandAdminResult.Ok) {
                                val addr = r.args["tcp_relay_address"].orEmpty()
                                val tok = r.args["tcp_relay_token"].orEmpty()
                                if (addr.isNotBlank() && tok.isNotBlank()) {
                                    remoteDeviceStore.saveDevice(
                                        device.copy(tcpRelayAddress = addr, tcpRelayToken = tok))
                                }
                            }
                        }
                    } catch (_: Exception) { }
                }
                pairingManager.requestPairing(peer)
                pairingManager.confirm(hello.deviceId, hello.publicKey)
                // WhereverCode 修复（2026-11-11）：配对刚确认，顺手刷一遍快照，
                // 让对话路由立刻认这台设备，不用等下次刷新。
                refreshPairingSnapshot()
                // P1 能力卡：hello 成功，存仓库快照。
                noteHelloForCapabilityCards(hello)
                // 添加设备独立（2026-11-19）：配对只完成配对，
                // 不再顺带建 Agent 记录——发现 Agent 由 Agent 页的
                // 批量自动发现开关与手动入口独立触发，互不关联。
                // hello 报的 Agent 文件夹仍作下面添加项目的候选
                // （那是项目添加流程自己的事，不建 Agent 记录）。
                val available = hello.agents.filter { it.available && it.folder.isNotBlank() }
                runOnUiThread {
                    toast("已配对 $displayName。")
                    refreshAgents()
                    // WhereverCode 项目添加：配对成功后问一句要不要顺手加项目
                    //（列出刚发现的 Agent 文件夹作候选；不强制，可暂不添加）。
                    offerAddProjectAfterPairing(device, available)
                }
            } catch (e: Exception) {
                runOnUiThread { toast("保存远程设备失败：${e.message}") }
            }
        }.start()
    }

    /**
     * 自动发现（集成在「添加 Agent」里，全 App 唯一的 Agent 发现
     * 入口）：勾选要扫描的已配对设备（勾几个扫几个）→ 批量拉
     * hello → 发现的 Agent 汇成一张勾选单 → 添加。设备页不再另设
     * 发现入口，避免同一功能多个门。发现只是添加的快捷方式：建
     * 出的记录与手工添加没有区别，删设备不删 Agent、删 Agent 不
     * 删设备。去重与 [DeviceAgentDiscovery.discover] 一致。
     */
    private fun discoverAgentsFromDevices() {
        Thread {
            val (devices, pairings) = try {
                remoteDeviceStore.listDevices() to pairingStore.all()
            } catch (_: Exception) {
                runOnUiThread {
                    if (!isFinishing && !isDestroyed) {
                        toast("读取设备或配对记录失败，已取消重新发现。")
                    }
                }
                return@Thread
            }
            val confirmedIds = pairings.filter { it.state == PairingState.CONFIRMED }
                .map { it.deviceId }.toSet()
            val paired = devices.filter { it.deviceId in confirmedIds }
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                when {
                    devices.isEmpty() -> toast("还没加设备：先去设备页添加设备并完成配对。")
                    paired.isEmpty() -> toast("设备还没配对完成：先在设备页完成配对。")
                    else -> showScanDevicePicker(paired)
                }
            }
        }.start()
    }

    /** 自动发现第一步：勾选要扫描的设备（默认不勾，勾几个扫几个）。 */
    private fun showScanDevicePicker(devices: List<RemoteDevice>) {
        val labels = devices.map { it.displayName }.toTypedArray()
        val checked = BooleanArray(devices.size) { false }
        AlertDialog.Builder(this)
            .setTitle("选择要扫描的设备")
            .setMultiChoiceItems(labels, checked) { _, which, isChecked ->
                checked[which] = isChecked
            }
            .setPositiveButton("扫描") { _, _ ->
                val selected = devices.filterIndexed { index, _ -> checked[index] }
                if (selected.isEmpty()) {
                    toast("先勾选要扫描的设备。")
                } else {
                    scanDevicesForAgents(selected)
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    /** 自动发现第二步：批量扫描勾中的设备，汇总还没添加的 Agent。 */
    private fun scanDevicesForAgents(devices: List<RemoteDevice>) {
        toast("正在扫描 ${devices.size} 台设备…")
        Thread {
            val existingById = try {
                agentStore.listAgents().associateBy { it.agentId }
            } catch (_: Exception) {
                runOnUiThread {
                    if (!isFinishing && !isDestroyed) {
                        toast("读取 Agent 记录失败，已停止扫描，未执行改绑。")
                    }
                }
                return@Thread
            }
            val knownDeviceIds = try {
                DeviceAgentDiscovery.knownDeviceIds(
                    remoteDeviceStore.listDevices().map { it.deviceId },
                    pairingStore.all().map { it.deviceId },
                )
            } catch (_: Exception) {
                runOnUiThread {
                    if (!isFinishing && !isDestroyed) {
                        toast("读取设备或配对记录失败，已停止扫描，未执行改绑。")
                    }
                }
                return@Thread
            }
            val found = mutableListOf<Pair<RemoteDevice, RemoteAgentInfo>>()
            // 已属另一台现存设备 / 已手工添加的 Agent 不进勾选单，但计数明示，
            // 不静默吞（Bug① 守卫：手工记录绝不当作改绑候选）。
            val conflictIds = mutableSetOf<String>()
            val manualIds = mutableSetOf<String>()
            var scanned = 0
            for (device in devices) {
                try {
                    val pairing = loadPairingRecord(
                        device.deviceId,
                        brainComponents?.pairingTrustStore,
                        pairingStore,
                    )
                    if (pairing == null || pairing.state != PairingState.CONFIRMED) continue
                    val identity = deviceIdentityStore.getOrCreate()
                    val peer = device.toDiscoveredPeer(pairing.fingerprintSha256)
                    val hello = runBlocking {
                        directTransport.fetchHello(peer, identity.deviceId, identity.publicKey)
                    }
                    try {
                        remoteDeviceStore.saveDevice(
                            device.copy(
                                lastSeenEpochSeconds = System.currentTimeMillis() / 1000,
                                lastServerStatus = hello.clientStatus,
                                handVersion = hello.handVersion,
                            ),
                        )
                    } catch (_: Exception) {
                    }
                    noteHelloForCapabilityCards(hello)
                    hello.agents
                        .filter { it.available && it.folder.isNotBlank() }
                        .forEach { info ->
                            val boundDeviceId = existingById[info.agentId]?.deviceId
                            when {
                                // 还没有记录 → 新发现，进勾选单。
                                info.agentId !in existingById -> found += device to info
                                // 已绑在本台设备上 → 已在，不重复列。
                                boundDeviceId == device.deviceId -> Unit
                                // 没绑设备、或绑的设备已删 → 只有带自动发现标记的
                                // 记录才是改绑候选，进勾选单（确认时由
                                // DeviceAgentDiscovery 改绑）；手工添加的绝不
                                // 改绑（Bug① 守卫），不进勾选单、只计数明示。
                                boundDeviceId == null || boundDeviceId !in knownDeviceIds -> {
                                    if (existingById[info.agentId]?.addHint == DeviceAgentDiscovery.AUTO_DISCOVERED_HINT) {
                                        found += device to info
                                    } else {
                                        manualIds += info.agentId
                                    }
                                }
                                // 绑在另一台现存设备上 → 冲突，不列，明示。
                                else -> conflictIds += info.agentId
                            }
                        }
                    scanned++
                } catch (_: Exception) {
                    // 单台连不上就跳过，不把整批卡死。
                }
            }
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                // 未列出的两类都明示，不静默吞：已属别台设备 / 已手工添加。
                val notListed = buildList {
                    if (conflictIds.isNotEmpty()) add("${conflictIds.size} 个 Agent 已属于其他设备")
                    if (manualIds.isNotEmpty()) add("${manualIds.size} 个 Agent 已手工添加")
                }
                when {
                    scanned == 0 -> toast("没有连上任何一台设备。")
                    found.isEmpty() && notListed.isNotEmpty() ->
                        toast("扫描完成：没有可添加的 Agent；另有 ${notListed.joinToString("；")}，未列出。")
                    found.isEmpty() -> toast("扫描完成：没有可添加的 Agent。")
                    else -> {
                        if (notListed.isNotEmpty()) {
                            toast("另有 ${notListed.joinToString("；")}，未列出。")
                        }
                        showDiscoveredAgentsPicker(found)
                    }
                }
            }
        }.start()
    }

    /** 自动发现第三步：一张勾选单选要添加的 Agent（跨设备汇总）。 */
    private fun showDiscoveredAgentsPicker(found: List<Pair<RemoteDevice, RemoteAgentInfo>>) {
        val labels = found.map { (device, info) ->
            "${info.displayName}（${info.folder}）· ${device.displayName}"
        }.toTypedArray()
        val checked = BooleanArray(found.size) { true }
        AlertDialog.Builder(this)
            .setTitle("发现的 Agent（${found.size}）")
            .setMultiChoiceItems(labels, checked) { _, which, isChecked ->
                checked[which] = isChecked
            }
            .setPositiveButton("添加所选") { _, _ ->
                val selected = found.filterIndexed { index, _ -> checked[index] }
                if (selected.isEmpty()) {
                    toast("没有勾选任何 Agent。")
                    return@setPositiveButton
                }
                Thread {
                    val knownDeviceIds = try {
                        DeviceAgentDiscovery.knownDeviceIds(
                            remoteDeviceStore.listDevices().map { it.deviceId },
                            pairingStore.all().map { it.deviceId },
                        )
                    } catch (_: Exception) {
                        runOnUiThread {
                            if (!isFinishing && !isDestroyed) {
                                toast("读取设备或配对记录失败，已取消添加和改绑。")
                            }
                        }
                        return@Thread
                    } + selected.map { it.first.deviceId }
                    val summaries = mutableListOf<String>()
                    selected.groupBy({ it.first }, { it.second })
                        .forEach { (device, infos) ->
                            val (toSave, result) = DeviceAgentDiscovery.discover(
                                device.deviceId,
                                infos,
                                agentStore.listAgents(),
                                knownDeviceIds,
                            )
                            toSave.forEach { agentStore.saveAgent(it) }
                            summaries += DeviceAgentDiscovery.summarize(result)
                        }
                    runOnUiThread {
                        // 结果明示：新建/改绑/已在/重名跳过都报实话，
                        // 不只报一个总数（冲突不许静默吞）。
                        toast(summaries.joinToString("；"))
                        refreshAgents()
                    }
                }.start()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    /**
     * 删除设备（三件套之二，2026-11-18）：只删这条设备记录本身。
     * 概念分离硬规则：删设备只删设备——该设备上的 Agent 记录、项目
     * 与会话都不删（Agent 在设备重新添加前会如实显示连不上）；配对
     * 记录也不动（撤销配对是设备卡上另一条既有动作）。
     */
    /**
     * 设备详情（控制对齐批一，2026-11-27）：安卓补齐 iOS 设备详情页
     * 成套——标识与连接、测试连接并更新状态、承载 Agent 只读列表、
     * 工作区目录授权、远程文件管理、管理操作。数据全部现读现算，
     * 不缓存假状态；连不上、没 Agent 都如实写明，不假装成功。
     */
    private fun showDeviceDetail(device: RemoteDevice) {
        var detailDialog: AlertDialog? = null
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), dp(8))
        }
        fun header(text: String) {
            container.addView(UiKit.text(this, text, 13f, R.color.text_primary, bold = true).apply {
                setPadding(0, dp(14), 0, dp(4))
            })
        }
        fun line(text: String) {
            container.addView(UiKit.text(this, text, 12f, R.color.text_secondary).apply {
                setPadding(0, dp(2), 0, 0)
            })
        }
        fun action(label: String, onClick: () -> Unit) {
            container.addView(Button(this).apply {
                text = label
                setOnClickListener { onClick() }
            })
        }
        val pairing = try {
            loadPairingRecord(device.deviceId, brainComponents?.pairingTrustStore, pairingStore)
        } catch (_: Exception) {
            null
        }
        header("设备标识与连接")
        line("名称：${device.displayName}")
        line("设备 ID：${device.deviceId}")
        line("内网地址：${device.host}:${device.port}")
        line("公网直连：${device.publicHost.ifBlank { "未填" }}")
        line(
            "配对状态：" + when (pairing?.state) {
                PairingState.CONFIRMED -> "已完成"
                PairingState.PENDING -> "等待对方批准"
                else -> device.lastServerStatus.ifBlank { "未完成" }
            },
        )
        line("Hand 版本：${device.handVersion.ifBlank { "未知（旧版）" }}")
        line(
            "最近连接成功：" + if (device.lastSeenEpochSeconds > 0) {
                java.text.SimpleDateFormat("yyyy-MM-dd HH:mm", java.util.Locale.getDefault())
                    .format(java.util.Date(device.lastSeenEpochSeconds * 1000))
            } else {
                "从未在线"
            },
        )
        val statusView = UiKit.text(this, "", 12f, R.color.text_secondary)
        container.addView(statusView)
        action("测试连接并更新状态") {
            statusView.text = "正在连接探测…"
            Thread {
                try {
                    val identity = deviceIdentityStore.getOrCreate()
                    val probePeer = DiscoveredPeer(
                        deviceId = "probe",
                        displayName = device.displayName,
                        host = device.publicHost.ifBlank { device.host },
                        port = device.port,
                        fingerprintSha256 = "",
                        capabilities = listOf("hand"),
                        fallbackHost = if (device.publicHost.isNotBlank() && device.publicHost != device.host) device.host else null,
                    )
                    val hello = runBlocking {
                        directTransport.fetchHelloUnverified(probePeer, identity.deviceId, identity.publicKey)
                    }
                    try {
                        remoteDeviceStore.saveDevice(
                            device.copy(
                                lastSeenEpochSeconds = System.currentTimeMillis() / 1000,
                                lastServerStatus = hello.clientStatus,
                                handVersion = hello.handVersion,
                            ),
                        )
                    } catch (_: Exception) {
                    }
                    runOnUiThread {
                        if (!isFinishing && !isDestroyed) {
                            statusView.text = if (hello.handVersion.isBlank()) {
                                "连接成功：设备报告 ${hello.agents.size} 个 Agent（Hand 未报告版本号）"
                            } else {
                                "连接成功：Hand 版本 ${hello.handVersion} · 设备报告 ${hello.agents.size} 个 Agent"
                            }
                        }
                    }
                } catch (e: Exception) {
                    runOnUiThread {
                        if (!isFinishing && !isDestroyed) {
                            statusView.text = "连接失败：${e.message ?: e.javaClass.simpleName}"
                        }
                    }
                }
            }.start()
        }
        header("承载 Agent（只读关联信息）")
        val deviceAgents = try {
            agentStore.listAgents().filter { it.deviceId == device.deviceId }
        } catch (_: Exception) {
            emptyList()
        }
        if (deviceAgents.isEmpty()) {
            line("暂无承载 Agent。")
        } else {
            deviceAgents.forEach { agent ->
                line("${agent.displayName} · 目录：${agent.deviceFolder ?: "未设"} · ${if (agent.enabled) "启用" else "停用"}")
            }
        }
        fun targetForDevice(): RemoteTarget? =
            deviceAgents.firstNotNullOfOrNull { resolveRemoteTarget(it) }
        header("工作区目录授权")
        val folderInput = EditText(this).apply {
            hint = "工作目录路径"
            setSingleLine(true)
            setText(deviceAgents.firstOrNull()?.deviceFolder ?: "")
        }
        container.addView(folderInput)
        val authResultView = UiKit.text(this, "", 12f, R.color.text_secondary)
        container.addView(authResultView)
        action("向目标机授权此目录") {
            val folder = folderInput.text.toString().trim()
            if (folder.isBlank()) {
                authResultView.text = "先填工作目录路径。"
                return@action
            }
            val target = targetForDevice()
            if (target == null) {
                authResultView.text = "该设备上还没有可用的 Agent 记录，请先在设备上安装 Hand 并完成 Agent 发现后再授权。"
                return@action
            }
            authResultView.text = "正在授权…"
            Thread {
                val result = runBlocking { authorizeProjectFolderOnce(target, folder) }
                runOnUiThread {
                    if (!isFinishing && !isDestroyed) {
                        authResultView.text = if (result.isSuccess) {
                            "已授权：$folder"
                        } else {
                            "授权失败：${result.exceptionOrNull()?.let { err -> err.message ?: err.javaClass.simpleName } ?: "未知错误"}"
                        }
                    }
                }
            }.start()
        }
        header("远程文件管理 (Hand 协议)")
        val fileListView = UiKit.text(this, "", 12f, R.color.text_secondary)
        container.addView(fileListView)
        action("列出授权工作区文件") {
            val target = targetForDevice()
            if (target == null) {
                fileListView.text = "该设备上还没有可用的 Agent 记录，无法列文件。"
                return@action
            }
            fileListView.text = "正在列出…"
            listRemoteFolderEntries(target, "") { outcome ->
                fileListView.text = outcome.fold(
                    onSuccess = { entries ->
                        if (entries.isEmpty()) {
                            "目录为空。"
                        } else {
                            "目录文件列表（${entries.size} 项）\n" +
                                entries.take(10).joinToString("\n") { entry ->
                                    (if (entry.isDir) "[目录] " else "[文件] ") + entry.name
                                }
                        }
                    },
                    onFailure = { error -> "列出失败：${error.message ?: error.javaClass.simpleName}" },
                )
            }
        }
        // 设备控制（截图 / 点击 / 状态）：走已有密封管理通道
        // HandClient.requestHandAdmin 的 device_admin 动作
        // （screen_capture / screen_click / device_status，
        // confirmed 由 requestHandAdmin 固定置 true）。未配对完成
        // 时按钮禁用并说明；失败原样显示服务端错误，不假成功。
        header("设备控制")
        val controlResultView = UiKit.text(this, "", 12f, R.color.text_secondary).apply {
            setPadding(0, dp(2), 0, 0)
        }
        val screenshotView = ImageView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            )
            adjustViewBounds = true
            scaleType = ImageView.ScaleType.FIT_CENTER
            maxHeight = dp(360)
            visibility = View.GONE
            contentDescription = "设备截图"
        }
        var screenshotSize: Pair<Int, Int>? = null
        var clickArmed = false
        var controlBusy = false
        val pairedForControl = pairing?.state == PairingState.CONFIRMED
        if (!pairedForControl) {
            line("尚未完成配对，设备控制不可用：请先完成配对后再截图、点击或查看状态。")
        }
        fun controlAdmin(
            actionName: String,
            args: Map<String, String>,
            onOk: (Map<String, String>) -> Unit,
        ) {
            if (controlBusy) {
                controlResultView.text = "上一个设备控制请求还没回来，请稍等。"
                return
            }
            controlBusy = true
            Thread {
                val result = try {
                    val peer = device.toDiscoveredPeer(pairing!!.fingerprintSha256)
                    val client = wsHandClient(peer)
                    if (client == null) {
                        HandAdminResult.Failed("本地未持有该设备的配对公钥，无法发起设备控制，请重新配对。")
                    } else {
                        runBlocking { client.requestHandAdmin(peer, actionName, args) }
                    }
                } catch (e: Exception) {
                    HandAdminResult.Failed(e.message ?: e.javaClass.simpleName)
                }
                runOnUiThread {
                    controlBusy = false
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    when (result) {
                        is HandAdminResult.Ok -> onOk(result.args)
                        is HandAdminResult.Failed ->
                            controlResultView.text = "失败：${result.reason}"
                    }
                }
            }.start()
        }
        lateinit var clickButton: Button
        fun refreshClickButton() {
            clickButton.isEnabled = pairedForControl && screenshotSize != null
            clickButton.text = when {
                screenshotSize == null -> "点击（先截图）"
                clickArmed -> "取消点击"
                else -> "点击"
            }
        }
        container.addView(Button(this).apply {
            text = "截图"
            isEnabled = pairedForControl
            setOnClickListener {
                controlResultView.text = "正在截图…"
                controlAdmin("screen_capture", emptyMap()) { args ->
                    val b64 = DeviceControlLogic.screenshotBase64(args)
                    val bitmap = b64?.let {
                        try {
                            val bytes = Base64.decode(it, Base64.DEFAULT)
                            BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                        } catch (_: Exception) {
                            null
                        }
                    }
                    if (bitmap == null) {
                        screenshotSize = null
                        screenshotView.visibility = View.GONE
                        controlResultView.text =
                            "截图失败：回包里没有可显示的 PNG 图片（format=${args["format"] ?: "未返回"}）。"
                    } else {
                        screenshotSize = bitmap.width to bitmap.height
                        screenshotView.setImageBitmap(bitmap)
                        screenshotView.visibility = View.VISIBLE
                        controlResultView.text =
                            "截图 ${bitmap.width}×${bitmap.height}。点「点击」后，再点图上要点击的位置。"
                    }
                    clickArmed = false
                    refreshClickButton()
                }
            }
        })
        clickButton = Button(this).apply {
            setOnClickListener {
                if (screenshotSize == null) {
                    controlResultView.text = "先点「截图」拿到设备画面，再点图上位置发送点击。"
                    return@setOnClickListener
                }
                clickArmed = !clickArmed
                controlResultView.text = if (clickArmed) {
                    "已进入点击模式：点截图上要点击的位置。"
                } else {
                    "已取消点击模式。"
                }
                refreshClickButton()
            }
        }
        container.addView(clickButton)
        container.addView(Button(this).apply {
            text = "状态"
            isEnabled = pairedForControl
            setOnClickListener {
                controlResultView.text = "正在读取设备状态…"
                controlAdmin("device_status", emptyMap()) { args ->
                    controlResultView.text = DeviceControlLogic.deviceStatusSummary(args)
                }
            }
        })
        container.addView(screenshotView)
        container.addView(controlResultView)
        screenshotView.setOnTouchListener { view, event ->
            if (!clickArmed) {
                false
            } else if (event.action != MotionEvent.ACTION_UP) {
                // 点击模式下 DOWN 也要消费，否则收不到 UP（且防滚动抢手势）。
                true
            } else {
                val size = screenshotSize
                val coords = size?.let {
                    DeviceControlLogic.mapTapToImageCoords(
                        tapX = event.x.toDouble(),
                        tapY = event.y.toDouble(),
                        viewWidth = view.width.toDouble(),
                        viewHeight = view.height.toDouble(),
                        imageWidth = it.first,
                        imageHeight = it.second,
                    )
                }
                if (coords == null) {
                    controlResultView.text = "点的位置不在截图画面内，未发送点击。"
                } else {
                    clickArmed = false
                    refreshClickButton()
                    controlResultView.text = "正在点击 (${coords.first}, ${coords.second})…"
                    controlAdmin(
                        "screen_click",
                        mapOf("x" to coords.first.toString(), "y" to coords.second.toString()),
                    ) {
                        controlResultView.text =
                            "已点击 (${coords.first}, ${coords.second})。画面可能已变化，建议重新截图确认。"
                    }
                }
                true
            }
        }
        refreshClickButton()
        header("管理操作")
        action("编辑地址") {
            detailDialog?.dismiss()
            showEditRemoteDeviceDialog(device)
        }
        action("更新 Hand") {
            detailDialog?.dismiss()
            handUpdateController?.updateDevice(device)
        }
        action("查看关联任务") {
            detailDialog?.dismiss()
            showEntry(DrawerController.ID_TASKS)
        }
        if (pairing != null) {
            action("撤销配对") {
                detailDialog?.dismiss()
                revokePairing(pairing)
            }
        }
        action("删除设备") {
            detailDialog?.dismiss()
            deleteRemoteDevice(device)
        }
        val scroll = ScrollView(this).apply { addView(container) }
        detailDialog = AlertDialog.Builder(this)
            .setTitle("设备详情")
            .setView(scroll)
            .setPositiveButton("完成", null)
            .show()
    }

    private fun deleteRemoteDevice(device: RemoteDevice) {
        AlertDialog.Builder(this)
            .setTitle("删除设备")
            // 删除语义（2026-11-19 合并卡后写清）：删的是这台设备自己
            // 的登记——设备条目 + 同 deviceId 的配对信任记录（只删条目
            // 会让配对卡刷新后单独冒回来）；这台设备上的 Agent 记录、
            // 项目和会话都不删（删设备只删设备、删 Agent 只删 Agent），
            // 之后可以重新添加这台设备，原有 Agent 仍按 deviceId 归它。
            .setMessage("确定删除设备 ${device.displayName} 吗？只删这台设备的记录（设备条目和配对记录）：这台设备上的 Agent 记录、项目和会话都不删，之后可以重新添加这台设备。")
            .setPositiveButton("删除") { _, _ ->
                Thread {
                    try {
                        deleteDeviceRecords(device.deviceId, remoteDeviceStore, pairingStore)
                        refreshPairingSnapshot()
                        runOnUiThread {
                            toast("已删除设备 ${device.displayName}。")
                            refreshAgents()
                        }
                    } catch (e: Exception) {
                        runOnUiThread { toast("删除设备失败：${e.message}") }
                    }
                }.start()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    /**
     * 远程设备地址详情/编辑（WhereverCode 公网直连，2026-11-11）：设备页卡片上
     * 的“编辑地址”。两个地址都能看能改：内网地址（Tailnet/LAN）与
     * 公网直连地址（可选，留空 = 清空，只走内网）。连接优先走公网，
     * 公网连不上自动回落内网，不用手动切换。改地址不改配对：设备 id、
     * 能力、配对记录原样保留，保存后仍是同一台已配对设备。
     */
    private fun showEditRemoteDeviceDialog(device: RemoteDevice) {
        val nameInput = EditText(this).apply {
            setText(device.displayName)
            setSingleLine(true)
        }
        val hostInput = EditText(this).apply {
            setText(device.host)
            hint = "内网地址，如：192.0.2.10"
            setSingleLine(true)
            inputType = InputType.TYPE_CLASS_TEXT
        }
        val publicHostInput = EditText(this).apply {
            setText(device.publicHost)
            hint = "公网直连地址（可选）；留空 = 清空，只走内网"
            setSingleLine(true)
            inputType = InputType.TYPE_CLASS_TEXT
        }
        val portInput = EditText(this).apply {
            setText(device.port.toString())
            setSingleLine(true)
            inputType = InputType.TYPE_CLASS_NUMBER
        }
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), dp(8))
            addView(nameInput)
            addView(hostInput)
            addView(publicHostInput)
            addView(portInput)
        }
        AlertDialog.Builder(this)
            .setTitle("设备地址：${device.displayName}")
            .setMessage(
                "内网地址是 Tailnet/LAN 地址；公网直连地址填了就优先走公网，" +
                    "公网连不上自动回落内网。改地址不改配对（设备 id 与指纹不变）。",
            )
            .setView(container)
            .setPositiveButton("保存") { _, _ ->
                val updated = device.copy(
                    displayName = nameInput.text.toString().trim(),
                    host = hostInput.text.toString().trim(),
                    publicHost = publicHostInput.text.toString().trim(),
                    port = portInput.text.toString().trim().toIntOrNull()
                        ?: device.port,
                )
                val errors = RemoteDeviceValidation.validate(updated)
                if (errors.isNotEmpty()) {
                    toast("保存失败：${errors.joinToString("；")}")
                    return@setPositiveButton
                }
                try {
                    remoteDeviceStore.saveDevice(updated)
                    toast("已保存 ${updated.displayName} 的地址（${updated.routeLabel()}）。")
                    refreshAgents()
                } catch (e: Exception) {
                    toast("保存失败：${e.message}")
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    // ------------------------------------------------------------------
    // Projects (WhereverCode 项目添加，2026-11-11)
    // ------------------------------------------------------------------

    /** 设备 id → 显示名（项目列表/详情用；找不到时回落 id 本身，不伪造）。 */
    private fun deviceDisplayName(deviceId: String): String {
        return try {
            remoteDeviceStore.getDevice(deviceId)?.displayName ?: deviceId
        } catch (_: Exception) {
            deviceId
        }
    }

    /** 某设备上已存的 Agent 文件夹（hello 发现时存下的 deviceFolder）。 */
    private fun agentFoldersOnDevice(deviceId: String): List<AgentRecord> {
        return try {
            agentStore.listAgents().filter {
                it.deviceId == deviceId && !it.deviceFolder.isNullOrBlank()
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    /**
     * 项目页“设备上的项目来源”（WhereverCode，2026-11-11；maintainer 设计纠正）：
     * 已配对设备的 Agent 文件夹（只取可路由的，不凭空造）。来源驱动
     * 项目页的一节，点开即浏览——不用先注册项目。
     *
     * 可用性（2026-11-11 项目页清理）：不可用的来源也列出来灰显，
     * 不再像以前那样直接丢掉（只灰显、永不自动删除，与设备列表
     * 同一规矩）。判定只用配对快照（[deviceSourceAvailability]）——
     * 配对状态只说信任，不说在线；CONFIRMED 但失联的设备（如 Mac）
     * 这里仍算可用。在线态接线点：配对分支的最后在线
     * （RemoteDevice.lastSeenEpochSeconds，fix/wherevercode-device-pairing-
     * mainstream-20261111）落地后，在这里的解析器里拼上——
     * 如 lastSeen 长时间未更新就标不可用、原因写“最后在线：X前”；
     * 不要另起一套在线判定，也不要在这里发 hello 探测。
     */
    /** 项目名 → 未占用的项目 id（碰撞时自动加后缀，名不变）。 */
    private fun uniqueProjectSlug(name: String): String {
        var slug = slugProjectId(name)
        var suffix = 2
        while (projectStore.getProject(slug) != null) {
            slug = "${slugProjectId(name)}-$suffix"
            suffix++
        }
        return slug
    }

    /**
     * 列出远端文件夹（供 RemoteFolderPicker 用；回调在主线程）。
     * 走 Hand list：凭证 folder = 该 Agent 的授权文件夹，path = 相对子路径；
     * Result 的 output 解析成条目，Blocked/无回包都如实转成失败。
     */
    private fun listRemoteFolderEntries(
        target: RemoteTarget,
        relativePath: String,
        callback: (Result<List<RemoteFolderEntry>>) -> Unit,
    ) {
        Thread {
            try {
                val events = runBlocking {
                    remoteChatPort.listFolder(
                        target,
                        taskId = UUID.randomUUID().toString(),
                        relativePath = relativePath,
                    ).toList()
                }
                val result = events.firstOrNull { it is HandEvent.Result } as? HandEvent.Result
                val blocked = events.firstOrNull { it is HandEvent.Blocked } as? HandEvent.Blocked
                val outcome: Result<List<RemoteFolderEntry>> = when {
                    result != null -> runCatching { parseFolderListJson(result.output) }
                    blocked != null -> Result.failure(IllegalStateException(blocked.reason))
                    else -> Result.failure(IllegalStateException("远端没有返回文件夹列表"))
                }
                runOnUiThread { callback(outcome) }
            } catch (e: Exception) {
                runOnUiThread { callback(Result.failure(e)) }
            }
        }.start()
    }

    /**
     * 配对成功后问一句要不要顺手加项目：列出刚发现的 Agent 文件夹作候选；
     * 点一个就直接拿该文件夹当作家，再填名存项目（不浏览文件系统：
     * 就从已开放文件夹里选，maintainer 2026-11-11）。
     * 不强制：点“暂不添加”就只加设备不加项目。
     * 老项目规矩：只有 project_host 能力的设备才能托管项目；
     * 经 Hand 加进来的设备都有该能力，没有的设备不问（摆设）。
     */
    private fun offerAddProjectAfterPairing(device: RemoteDevice, availableAgents: List<RemoteAgentInfo>) {
        if (!device.capabilities.projectHost) return
        if (availableAgents.isEmpty()) return
        val items = availableAgents.map { "${it.displayName} · ${it.folder}" } + "暂不添加"
        // setMessage + setItems 会让列表不显示（见 ListDialog）：走 ListDialog。
        ListDialog.show(
            this,
            "为 ${device.displayName} 添加项目？",
            "项目住在设备上：选一个 Agent 的文件夹作为项目之家。",
            items,
            negativeLabel = "暂不添加",
        ) { which ->
            if (which >= availableAgents.size) return@show
            val info = availableAgents[which]
            if (info.folder.isBlank()) {
                toast("该 Agent 没有已开放文件夹，无法添加项目。")
                return@show
            }
            showAddProjectNameDialog(device.deviceId, info.folder)
        }
    }

    /**
     * 能托管项目的已配对设备（与 [showAddProjectFlow] 同一判定）：
     * 只看“有 Agent 文件夹能路由到它”（已配对 + Hand 在跑 + 有文件夹），
     * 不拿静态能力位 projectHost 当否决项——K70 三台已配对设备的旧存储
     * 记录都没有 capabilities 键，静态位缺省 false 会把真能托管的设备
     * 挡在门外（2026-11-11 真机根因）。判定本身见纯函数
     * [projectHostUsableDevices]。
     */
    private fun usableProjectHostDevices(): List<RemoteDevice> {
        val devices = try {
            remoteDeviceStore.listDevices()
        } catch (_: Exception) {
            emptyList()
        }
        val routableDeviceIds = devices.mapNotNull { device ->
            val routable = try {
                agentFoldersOnDevice(device.deviceId).any { resolveRemoteTarget(it) != null }
            } catch (_: Exception) {
                false
            }
            if (routable) device.deviceId else null
        }.toSet()
        return projectHostUsableDevices(devices, routableDeviceIds)
    }

    /**
     * 远程设备文件夹流程（“打开文件夹”唯一入口里的“远程设备上的文件夹”；
     * 主流做法：先连设备——走已有的添加/配对流程，连上后打开那台设备上的文件夹）。
     * 选设备（有 Agent 文件夹能路由到的已配对远程设备；只有一台时直接
     * 进下一步）→ 选文件夹（已有 DEVICE 家的项目，当前家置顶默认选中）
     * → 浏览选家文件夹 → 填名/仓库地址 →
     * 注册项目 + 指定家。家文件夹须经 Hand list 真实列出才可选；文件夹
     * 占用冲突由 ProjectStore 拒绝，不存假项目。forProjectId 非空 = 给已
     * 注册的项目指定家（只存位置）。
     *
     * 先选设备——列表每台带状态（已配对 / 待确认（不可用）等，配对快照
     * 里的真实状态，绝不显示假在线态）；再选该设备上已开放的文件夹；
     * 填名；创建时家就定下来。不要先让用户去翻文件夹再回头定设备。
     */
    private fun showAddProjectFlow(forProjectId: String? = null) {
        val usable = usableProjectHostDevices()
        if (usable.isEmpty()) {
            // A10：远程项目可跳设备页——没设备时不只 toast，给直达入口
            // （与 iOS 远程来源跳设备页同去向）。
            AlertDialog.Builder(this)
                .setTitle("远程设备上的文件夹")
                .setMessage("还没有能托管项目的已配对设备：先去设备页添加并配对一台 Hand 设备，再回来选它上面的文件夹。")
                .setPositiveButton("去设备页") { _, _ ->
                    showEntry(DrawerController.ID_DEVICES)
                }
                .setNegativeButton("取消", null)
                .show()
            return
        }
        if (usable.size == 1) {
            showAddProjectPickOpenFolder(usable[0].deviceId, forProjectId)
            return
        }
        val pairings = usable.mapNotNull { device -> pairingSnapshot.load(device.deviceId) }
        val rows = buildRemoteDeviceRows(usable, pairings)
        // setMessage + setItems 会让设备列表不显示（见 ListDialog）：走 ListDialog。
        ListDialog.show(
            this,
            "选一台设备",
            "选一台设备，下一步选一个文件夹作为项目之家。",
            rows.map {
                "${it.device.displayName} · ${it.device.host}:${it.device.port} · ${it.stateLabel}"
            } + "去设备页添加 / 配对设备",
        ) { which ->
            // A10：选设备时也可跳设备页（添加/配对新设备）。
            if (which >= rows.size) {
                showEntry(DrawerController.ID_DEVICES)
            } else {
                showAddProjectPickOpenFolder(rows[which].device.deviceId, forProjectId)
            }
        }
    }

    /**
     * 选文件夹作为项目之家（老项目“新建项目”对话框的下一步，
     * 2026-11-11 maintainer 参照：选了设备后下面出现“已开放文件夹”下拉，
     * 列出该设备已开放的文件夹，选一个）：候选集见
     * [remoteFolderPickerListing]——不只列 Agent 文件夹，该项目在本
     * 设备上已有的 DEVICE 家（当前家置顶、默认选中、标“当前家”）也
     * 在内；Agent 文件夹只是候选之一，不再被当成项目创建目标
     * （2026-11-12，maintainer 05:32 实证：仓库文件夹明明已是当前家，
     * 弹框里却只剩三个 Agent 文件夹）。直接选一个文件夹当作家，
     * 不浏览文件系统（maintainer：就从已开放文件夹里选）。
     * 文案不再写“将在已开放文件夹中创建”——那句话把 Agent 文件夹
     * 说成了创建目标，是本次实证里 maintainer 骂的根源之一。
     */
    private fun showAddProjectPickOpenFolder(deviceId: String, forProjectId: String? = null) {
        val agentsById = agentFoldersOnDevice(deviceId)
            .filter { resolveRemoteTarget(it) != null }
            .associateBy { it.agentId }
        // 该项目在本设备上已有的 DEVICE 家（ProjectStore 是 App 侧唯一
        // 真实来源；Hand 的已授权列表不下发，见 remoteFolderPickerListing
        // 的注释）。新建项目时 forProjectId 为 null，无家。
        val currentHomeFolder: String?
        val otherHomeFolders: List<String>
        if (forProjectId != null) {
            val homes = projectStore.locationsForProject(forProjectId)
                .filter { it.homeKind == ProjectHomeKind.DEVICE && it.hostId == deviceId }
            val active = projectStore.getActiveHome(forProjectId)
                ?.takeIf { it.homeKind == ProjectHomeKind.DEVICE && it.hostId == deviceId }
            currentHomeFolder = active?.workspacePath
            otherHomeFolders = homes.map { it.workspacePath }
                .filter { it != currentHomeFolder }
                .sorted()
        } else {
            currentHomeFolder = null
            otherHomeFolders = emptyList()
        }
        val listing = remoteFolderPickerListing(
            deviceId,
            agentsById.values.toList(),
            currentHomeFolder,
            otherHomeFolders,
        )
        if (listing.entries.isEmpty()) {
            toast("该设备上没有可用的文件夹：请确认设备已配对且 Hand 服务在运行。")
            return
        }
        val onFolderPicked: (String) -> Unit = { fullPath ->
            if (forProjectId != null) {
                assignProjectHome(forProjectId, deviceId, fullPath)
            } else {
                showAddProjectNameDialog(deviceId, fullPath)
            }
        }
        if (listing.entries.size == 1) {
            onFolderPicked(listing.entries[0].folder)
            return
        }
        // setMessage + setItems 会让文件夹列表不显示（见 ListDialog）：走 ListDialog。
        // 当前家置顶并默认选中（ListDialog 画 ✓ + 加粗）；没有当前家时无默认选中。
        val selectedIndex = listing.entries.indexOfFirst { it.isCurrentHome }.takeIf { it >= 0 }
        ListDialog.show(
            this,
            "已开放文件夹",
            "选一个文件夹作为项目之家。",
            listing.entries.map {
                when {
                    it.isCurrentHome -> "当前家 · ${it.folder}"
                    it.isProjectHome -> "本项目的家 · ${it.folder}"
                    else -> "${it.displayName} · ${it.folder}"
                }
            },
            selectedIndex = selectedIndex,
        ) { which ->
            onFolderPicked(listing.entries[which].folder)
        }
    }

    /**
     * A10 统一新建项目表单：本机 / 远程 / git 三种来源、首页与
     * 项目页双入口共用同一形态——与 iOS 同四字段同序同提示
     * （名称、Git 仓库地址（可选）、默认分支、工作区路径，
     * 见 [NewProjectForm.fieldHints]）。只负责呈现与收集，
     * 规整校验走 [NewProjectForm]，存项目走各来源既有路径。
     */
    private fun showNewProjectForm(
        title: String,
        message: String,
        initial: NewProjectForm.Input,
        positiveLabel: String,
        onSubmit: (NewProjectForm.Input) -> Unit,
    ) {
        val values = listOf(initial.name, initial.repoUrl, initial.branch, initial.workspacePath)
        val inputs = NewProjectForm.fieldHints.mapIndexed { index, hintText ->
            EditText(this).apply {
                hint = hintText
                setText(values[index])
                setSingleLine(true)
                inputType = InputType.TYPE_CLASS_TEXT
            }
        }
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), dp(8))
            inputs.forEach { addView(it) }
        }
        AlertDialog.Builder(this)
            .setTitle(title)
            .setMessage(message)
            .setView(container)
            .setPositiveButton(positiveLabel) { _, _ ->
                onSubmit(
                    NewProjectForm.Input(
                        name = inputs[0].text.toString(),
                        repoUrl = inputs[1].text.toString(),
                        branch = inputs[2].text.toString(),
                        workspacePath = inputs[3].text.toString(),
                    ),
                )
            }
            .setNegativeButton("取消", null)
            .show()
    }

    /** 远程新建：统一四字段表单，确认后注册项目 + 指定设备家。 */
    private fun showAddProjectNameDialog(deviceId: String, folder: String) {
        // .git 落在网盘同步目录里会被同步损坏：只警告，不拦截（见
        // SyncFolderWarning）。文件夹照样可以当作家。
        val syncWarning = syncFolderWarning(folder)
        val message = buildString {
            append("家：${deviceDisplayName(deviceId)} · $folder\n项目只住在这台设备上，不会复制到别处。")
            if (syncWarning != null) append("\n$syncWarning")
        }
        showNewProjectForm(
            title = "新建项目",
            message = message,
            initial = NewProjectForm.Input(
                name = folderBasename(folder),
                repoUrl = "",
                branch = NewProjectForm.DEFAULT_BRANCH,
                workspacePath = folder,
            ),
            positiveLabel = "添加项目",
        ) { input ->
            val normalized = NewProjectForm.normalizeFolderProject(input, local = false)
            if (normalized.error != null) {
                toast(normalized.error ?: "表单不合法，请检查后重试。")
                return@showNewProjectForm
            }
            saveProject(
                normalized.name, deviceId, normalized.workspacePath,
                normalized.repoUrl, normalized.branch,
            )
        }
    }

    /**
     * 存项目：先注册逻辑项目，再指定家（位置）。名不能为空；
     * 家指定失败时，本次新建的逻辑项目一起撤掉（加项目带家是一次
     * 完整动作；想只注册项目请走“注册项目”）。文件夹占用冲突由 store
     * 拒绝并如实报错。
     */
    private fun saveProject(
        name: String,
        deviceId: String,
        folder: String,
        repoUrl: String?,
        branch: String = NewProjectForm.DEFAULT_BRANCH,
    ) {
        if (name.isBlank()) {
            toast("请填写项目名。")
            return
        }
        val slug = uniqueProjectSlug(name)
        // 注册重名时显示名自动加数字后缀（2026-11-11：两个项目都叫
        // wherevercode-agent 时行名完全一样，只能靠副标题区分，极易点错）。
        val displayName = uniqueProjectDisplayName(name, existingProjectNames())
        try {
            projectStore.saveProject(
                Project(
                    projectId = slug, name = displayName,
                    repoUrl = repoUrl, defaultBranch = branch,
                ),
            )
        } catch (e: Exception) {
            toast("添加项目失败：${e.message}")
            return
        }
        try {
            projectStore.saveLocation(ProjectLocation.create(slug, deviceId, folder))
        } catch (e: Exception) {
            projectStore.deleteProject(slug)
            toast("添加项目失败：${e.message}")
            return
        }
        toast("项目已添加：$displayName（${deviceDisplayName(deviceId)} · $folder）")
        projectController.refresh()
        if (bindChatToNextCreatedProject) {
            bindChatToNextCreatedProject = false
            setChatProject(slug)
        }
        syncProjectFolderAuthorization(deviceId, folder, displayName)
    }

    /** 已注册项目的显示名列表（注册重名判断用；读失败按空处理，不挡注册）。 */
    private fun existingProjectNames(): List<String> = try {
        projectStore.listProjects().map { it.name }
    } catch (_: Exception) {
        emptyList()
    }

    /**
     * 给已注册的项目指定家（项目详情里的“指定家…”/“换家…”）。
     * 只存位置，不动逻辑项目。主流模型是家的列表：加家不移旧家，
     * 新家存完直接设为当前家（浏览时用它）；旧家仍在列表里，
     * 可在详情里“切换家…”切回去。文件夹占用冲突由 store 拒绝。
     * （旧实现先移旧家再存新家、失败恢复旧家，是 one-home 的遗留，
     * 多家模型下不再需要。）
     */
    private fun assignProjectHome(projectId: String, deviceId: String, folder: String) {
        // .git 落在网盘同步目录里会被同步损坏：只警告，不拦截，照样指定家。
        syncFolderWarning(folder)?.let { toast(it) }
        val location = ProjectLocation.create(projectId, deviceId, folder)
        try {
            projectStore.saveLocation(location)
            projectStore.setActiveHome(projectId, location.locationId)
        } catch (e: Exception) {
            toast("指定家失败：${e.message}")
            return
        }
        val name = projectStore.getProject(projectId)?.name ?: projectId
        toast("项目“$name”的家已指定：${deviceDisplayName(deviceId)} · $folder")
        projectController.refresh()
        syncProjectFolderAuthorization(deviceId, folder, name)
    }

    /**
     * WhereverCode 跨设备开发（2026-11-12，D2 新口径）：指定家/链检出成功后，
     * 把项目文件夹同步授权给该设备上的设备 Agent。
     *
     * 机制：对该设备上每个有文件夹的 Agent，走现有 Hand 密封通道发
     * `authorize_project_folder` 动作（见
     * [wherevercode.agent.core.mcp.RemoteAgentChatPort.authorizeProjectFolder]；
     * 参数 agent_id + folder；信封 folder 用该 Agent 已授权的文件夹，
     * 凭证才能通过 Hand 校验）。Hand 侧把该文件夹逐项记入该 Agent 的
     * `auth.json` 新 key `authorized_project_folders`（精确相等，
     * D3），与现有三路授权合并。
     *
     * 失败如实报告：Hand 不在线 / 未配对 / 超时 / Hand 侧尚未实现该
     * 动作时，逐项记失败并 toast 汇总（成功几个、失败原因），绝不静
     * 默假装已授权；家本身已指定成功，不因同步失败回滚。本机家
     * （hostId "local"）不走 Hand，直接返回。
     * 注意：Hand 侧实现由另一工人按新口径重做，App 侧本次只定义调用
     * 与失败处理，集成验证待 Hand 侧落地（见 APP_NOTES）。
     */
    private fun syncProjectFolderAuthorization(deviceId: String, folder: String, projectName: String) {
        if (deviceId == ProjectLocation.LOCAL_HOME_HOST_ID) return
        Thread {
            val agents = agentFoldersOnDevice(deviceId)
            if (agents.isEmpty()) {
                runOnUiThread {
                    toast("家已指定，但设备 ${deviceDisplayName(deviceId)} 上没有设备 Agent 可同步授权：请先在设备上添加 Agent。")
                }
                return@Thread
            }
            var okCount = 0
            val failures = mutableListOf<String>()
            runBlocking {
                for (agent in agents) {
                    val target = try {
                        resolveRemoteTarget(agent)
                    } catch (_: Exception) {
                        null
                    }
                    if (target == null) {
                        failures += "${agent.displayName} 未配对/不可达"
                        continue
                    }
                    val result = authorizeProjectFolderOnce(target, folder)
                    if (result.isSuccess) {
                        okCount++
                    } else {
                        failures += "${agent.displayName}：${result.exceptionOrNull()?.message ?: "未知错误"}"
                    }
                }
            }
            runOnUiThread {
                if (failures.isEmpty()) {
                    toast("已同步授权到设备：$okCount 个 Agent 可进 $folder")
                } else {
                    toast(
                        "家已指定，但同步授权到设备失败（$okCount/${agents.size} 成功）：${
                            failures.joinToString("；").take(200)
                        }；Hand 上线或实现该动作后请重试。",
                    )
                }
            }
        }.start()
    }

    /** 一次授权调用：等终态 Result/Blocked，30 秒无回包判失败（中文原因）。 */
    private suspend fun authorizeProjectFolderOnce(
        target: RemoteTarget,
        folder: String,
    ): Result<Unit> {
        val terminal = try {
            withTimeoutOrNull(30_000) {
                remoteChatPort.authorizeProjectFolder(target, folder)
                    .firstOrNull { it is HandEvent.Result || it is HandEvent.Blocked }
            }
        } catch (e: Exception) {
            return Result.failure(e)
        } ?: return Result.failure(IllegalStateException("30 秒内无回包，Hand 可能不在线"))
        return when (terminal) {
            is HandEvent.Result -> try {
                verifyAndRecordProjectFolderAuthorization(
                    rawAck = terminal.output,
                    peerFingerprintSha256 = target.peer.fingerprintSha256,
                    agentId = target.agentId,
                    requestedFolder = folder,
                    receipts = handAuthorizationReceipts,
                    receivedAtEpochSeconds = System.currentTimeMillis() / 1000,
                )
                Result.success(Unit)
            } catch (e: Exception) {
                Result.failure(IllegalStateException("Hand 回执验证或本机加密留存失败：${e.message ?: "未知原因"}"))
            }
            is HandEvent.Blocked -> Result.failure(IllegalStateException(terminal.reason))
            else -> Result.failure(IllegalStateException("未知回包"))
        }
    }

    /**
     * 给已注册项目指定家（项目行“···”管理单里的“指定家…”/“换家…”）：
     * 三个位置各是一颗按钮，不再有“选来源”的菜单；管理单里的改名/
     * 删除两项不动。项目页加新项目走唯一的“打开文件夹”入口（点开是
     * 三项位置单子的对话框），也不经过这里。
     */
    private fun showAssignHomeSheet(project: Project) {
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), dp(8))
        }
        val dialog = AlertDialog.Builder(this)
            .setTitle("给“${project.name}”指定家")
            .setView(container)
            .setNegativeButton("取消", null)
            .create()
        fun addEntry(label: String, onTap: () -> Unit) {
            container.addView(Button(this).apply {
                text = label
                setOnClickListener {
                    dialog.dismiss()
                    onTap()
                }
            })
        }
        addEntry("打开文件夹") { showAddProjectLocalFlow(forProjectId = project.projectId) }
        addEntry("远程设备上的文件夹") { showAddProjectFlow(forProjectId = project.projectId) }
        addEntry("粘 git 仓库地址") { showAddProjectGitHostFlow(forProjectId = project.projectId) }
        dialog.show()
    }

    /**
     * git 仓库地址入口：粘地址即登记一个位置（GitHub / GitLab / Gitee
     * 三站按地址分流，家就是该仓库，Agent 经该站 API 读，不拉代码）。
     * 登记完再找设备上已有的检出链过去（见 [linkExistingCheckout]）；
     * 没有检出就如实报“代码不在设备上”，只留 git 家。
     * - 已有项目（指定家/换家）：已有有效仓库地址直接设家；没有就请用户填，
     *   先把地址存回项目上再设家。
     * - 新建项目：按仓库名建项目（名 = 仓库名），家就是该仓库；同名项目已
     *   注册过（很可能就是没家的 wherevercode-agent）就不再新建，直接给它
     *   补上仓库地址并指定 git 家。
     */
    private fun showAddProjectGitHostFlow(forProjectId: String? = null) {
        if (forProjectId != null) {
            val project = try {
                projectStore.getProject(forProjectId)
            } catch (_: Exception) {
                null
            }
            if (project == null) {
                toast("项目找不到了，请刷新项目页再试。")
                return
            }
            val existing = project.repoUrl?.let { parseGitHostRepoUrl(it) }
            if (existing != null) {
                assignGitHostHome(project)
                return
            }
            promptGitRepoUrl { url ->
                try {
                    projectStore.saveProject(project.copy(repoUrl = url))
                } catch (e: Exception) {
                    toast("保存仓库地址失败：${e.message}")
                    return@promptGitRepoUrl
                }
                assignGitHostHome(project.copy(repoUrl = url))
            }
            return
        }
        showNewGitProjectForm()
    }

    /**
     * git 来源新建：与本机/远程同一四字段表单（A10，与 iOS git
     * 登记表单同字段）。Git 地址在此来源必填（家就是仓库）；
     * 名称空取仓库名；工作区路径可选，填了登记为本机工作区
     * 位置（与 iOS 表单路径落本机位置同口径），空只登记 git 家。
     */
    private fun showNewGitProjectForm() {
        showNewProjectForm(
            title = "新建项目",
            message = "填 GitHub / GitLab / Gitee 仓库地址登记为项目位置（Agent 经该站 API 读，不拉代码）。私有仓库用设置里该站的授权进。某台设备上已有这个仓库的检出，会问你要不要链过去；没有就只登记地址。",
            initial = NewProjectForm.Input(
                name = "",
                repoUrl = "",
                branch = NewProjectForm.DEFAULT_BRANCH,
                workspacePath = "",
            ),
            positiveLabel = "添加项目",
        ) { input ->
            val url = input.repoUrl.trim()
            val parsed = parseGitHostRepoUrl(url)
            if (parsed == null) {
                toast(invalidGitRepoUrlMessage(url))
                return@showNewProjectForm
            }
            val normalized = NewProjectForm.normalizeGitProject(
                input, fallbackName = parsed.repoName, repoValid = true,
            )
            if (normalized.error != null) {
                toast(normalized.error ?: "表单不合法，请检查后重试。")
                return@showNewProjectForm
            }
            createOrAttachGitHostProject(
                url, normalized.name, normalized.branch, normalized.workspacePath,
            )
        }
    }

    /**
     * 给项目登记本机工作区位置（A10 表单工作区路径的落点）：
     * 路径已由表单校验为工作区内相对路径；建夹后存位置。
     * 失败如实 toast 并返回 false，不伪装已登记。
     */
    private fun addLocalWorkspaceHome(projectId: String, relativePath: String): Boolean {
        if (relativePath.isBlank()) return true
        val dir = java.io.File(java.io.File(filesDir, "workspace"), relativePath)
        if (!dir.exists() && !dir.mkdirs()) {
            toast("工作区路径建夹失败：$relativePath")
            return false
        }
        return try {
            projectStore.saveLocation(ProjectLocation.createLocal(projectId, relativePath))
            true
        } catch (e: Exception) {
            toast("工作区路径登记失败：${e.message}")
            false
        }
    }

    /**
     * 填的不是 GitHub / GitLab / Gitee 地址时，按实说清它是什么（Space /
     * 模型仓库 / 其它 git 地址），不笼统报"不是有效链接"。
     */
    private fun invalidGitRepoUrlMessage(url: String): String {
        val parsed = parseGitRepoUrl(url)
        return when (parsed?.kind) {
            GitRepoKind.HF_SPACE -> "这是 Hugging Face Space 代码仓库，git 家只支持 GitHub / GitLab / Gitee；Space 要当作家，先在某台设备上检出，再用“打开文件夹”把它加进来。"
            GitRepoKind.HF_MODEL -> "这是 Hugging Face 模型仓库（权重），不能当作项目；要当作家请用 Space 代码仓库。"
            GitRepoKind.HF_DATASET -> "这是 Hugging Face 数据集仓库，不能当作项目；要当作家请用 Space 代码仓库。"
            else -> "仓库地址不是有效的 GitHub / GitLab / Gitee 链接。"
        }
    }

    /** 请用户填一个 git 托管仓库地址（GitHub / GitLab / Gitee）。 */
    private fun promptGitRepoUrl(onUrl: (String) -> Unit) {
        val repoInput = EditText(this).apply {
            hint = "仓库地址，如 https://github.com/owner/repo 或 https://gitlab.com/group/project"
            setSingleLine(true)
            inputType = InputType.TYPE_CLASS_TEXT
        }
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), dp(8))
            addView(repoInput)
        }
        AlertDialog.Builder(this)
            .setTitle("Git 仓库地址")
            .setMessage("填一个 GitHub / GitLab / Gitee 仓库地址，登记为项目位置（Agent 经该站 API 读，不拉代码）。私有仓库用设置里该站的授权进。某台设备上已有这个仓库的检出，会问你要不要链过去；没有就只登记地址。")
            .setView(container)
            .setPositiveButton("继续") { _, _ ->
                val url = repoInput.text.toString().trim()
                if (parseGitHostRepoUrl(url) == null) {
                    toast(invalidGitRepoUrlMessage(url))
                    return@setPositiveButton
                }
                onUrl(url)
            }
            .setNegativeButton("取消", null)
            .show()
    }

    /**
     * 按 git 仓库地址新建项目（家就是该仓库）：同名项目已注册过就
     * 不再新建，直接给它补上仓库地址并指定 git 家；新建时家指定失败，
     * 本次新建的逻辑项目一起撤掉（加项目带家是一次完整动作）。
     */
    private fun createOrAttachGitHostProject(
        url: String,
        name: String,
        branch: String = NewProjectForm.DEFAULT_BRANCH,
        workspacePath: String = "",
    ) {
        val parsed = parseGitHostRepoUrl(url) ?: run {
            toast(invalidGitRepoUrlMessage(url))
            return
        }
        val existing = try {
            projectStore.getProject(slugProjectId(parsed.repoName))
        } catch (_: Exception) {
            null
        }
        if (existing != null) {
            try {
                projectStore.saveProject(
                    existing.copy(repoUrl = url, defaultBranch = branch),
                )
            } catch (e: Exception) {
                toast("保存仓库地址失败：${e.message}")
                return
            }
            assignGitHostHome(existing.copy(repoUrl = url, defaultBranch = branch))
            if (addLocalWorkspaceHome(existing.projectId, workspacePath)) {
                // 本机工作区只是附加位置，当前家仍是 git 家。
                try {
                    projectStore.locationsForProject(existing.projectId)
                        .firstOrNull { it.gitHost() != null }
                        ?.let { projectStore.setActiveHome(existing.projectId, it.locationId) }
                } catch (_: Exception) {
                    // 当前家恢复失败不回滚已登记位置，用户可在详情切换家。
                }
            }
            if (bindChatToNextCreatedProject) {
                bindChatToNextCreatedProject = false
                setChatProject(existing.projectId)
            }
            return
        }
        val slug = uniqueProjectSlug(name)
        val displayName = uniqueProjectDisplayName(name, existingProjectNames())
        try {
            projectStore.saveProject(
                Project(
                    projectId = slug, name = displayName,
                    repoUrl = url, defaultBranch = branch,
                ),
            )
        } catch (e: Exception) {
            toast("添加项目失败：${e.message}")
            return
        }
        val gitHome = ProjectLocation.createGitHost(slug, parsed.host, parsed.namespacePath)
        try {
            projectStore.saveLocation(gitHome)
        } catch (e: Exception) {
            projectStore.deleteProject(slug)
            toast("添加项目失败：${e.message}")
            return
        }
        if (addLocalWorkspaceHome(slug, workspacePath) && workspacePath.isNotBlank()) {
            // 本机工作区只是附加位置，当前家仍是 git 家。
            try {
                projectStore.setActiveHome(slug, gitHome.locationId)
            } catch (_: Exception) {
                // 当前家恢复失败不回滚已登记位置，用户可在详情切换家。
            }
        }
        toast("项目已添加：$displayName（${parsed.host.displayName} · ${parsed.namespacePath}）")
        linkExistingCheckout(
            Project(
                projectId = slug, name = displayName,
                repoUrl = url, defaultBranch = branch,
            ),
            parsed.repoName,
        )
        projectController.refresh()
        if (bindChatToNextCreatedProject) {
            bindChatToNextCreatedProject = false
            setChatProject(slug)
        }
    }

    /**
     * git 仓库登记后，找一台设备上已有的检出链过去（2026-11-11 主流做法：
     * git 地址只登记位置，不拉代码；代码已经在某台设备上，就链过去当作家）。
     * - 本机：工作区里与仓库同名、且里面有 .git 的文件夹，直接链为本机家。
     * - 远程设备：已开放文件夹里与仓库同名的，列出来请用户认——是该仓库
     *   的检出才点它链过去，不是就点“都不是”。
     * - 都没有：如实报“代码不在设备上”，只留 git 家（经 API 读）。
     * 链过去的家直接设为当前家（多家模型：新家存完即当前家），git 家仍在
     * 家的列表里，可在详情里“切换家…”切回去。
     */
    private fun linkExistingCheckout(project: Project, repoName: String) {
        val localDir = java.io.File(java.io.File(filesDir, "workspace"), repoName)
        if (localDir.isDirectory && java.io.File(localDir, ".git").exists()) {
            val location = ProjectLocation.createLocal(project.projectId, repoName)
            try {
                projectStore.saveLocation(location)
                projectStore.setActiveHome(project.projectId, location.locationId)
            } catch (e: Exception) {
                toast("链本机检出失败：${e.message}")
                return
            }
            toast("已链到本机已有的检出：本机 · $repoName")
            projectController.refresh()
            return
        }
        val candidates = remoteCheckoutCandidates(repoName)
        if (candidates.isEmpty()) {
            toast("代码不在设备上：${project.name} 只登记了仓库地址（经 API 读）；要让 Agent 干活，先把代码放到一台设备上，再指定家。")
            return
        }
        ListDialog.show(
            this,
            "链到设备上的检出？",
            "以下设备上有与仓库同名的文件夹。确认是该仓库的检出再点它链过去；不是就点“都不是”。",
            candidates.map { "${deviceDisplayName(it.first)} · ${it.second}" },
            negativeLabel = "都不是",
        ) { which ->
            val (deviceId, folder) = candidates[which]
            val location = ProjectLocation.create(project.projectId, deviceId, folder)
            try {
                projectStore.saveLocation(location)
                projectStore.setActiveHome(project.projectId, location.locationId)
            } catch (e: Exception) {
                toast("链检出失败：${e.message}")
                return@show
            }
            toast("已链到设备上的检出：${deviceDisplayName(deviceId)} · $folder")
            projectController.refresh()
            syncProjectFolderAuthorization(deviceId, folder, project.name)
        }
    }

    /** 各可用设备上、与仓库同名的已开放文件夹（设备 id + 文件夹）。 */
    private fun remoteCheckoutCandidates(repoName: String): List<Pair<String, String>> {
        val out = mutableListOf<Pair<String, String>>()
        for (device in usableProjectHostDevices()) {
            val agents = agentFoldersOnDevice(device.deviceId)
                .filter { resolveRemoteTarget(it) != null }
            val listing = try {
                hostProjectListing(device.deviceId, agents)
            } catch (_: Exception) {
                continue
            }
            for (folder in checkoutCandidates(repoName, listing.entries.map { it.folder })) {
                out += device.deviceId to folder
            }
        }
        return out
    }

    /**
     * “打开文件夹”唯一入口（2026-11-12，maintainer：项目来源收成一个）：
     * 一个入口、一个对话框、一张单子，按位置种类列三项，每项有名 + 一行说明。
     * 老项目 example.invalid 的“打开 / 导入项目”对话框有 8 个选项，它清晰的
     * 原因是一个入口、一个对话框、一张单子；WhereverCode 乱的原因是三个入口散在项目页
     * 底部、不是一个对话框。8 个老选项按种类收进这三类（本机/局域网/远程
     * 设备/网盘都是文件夹；GitHub/HF/GitLab-Gitee/Git URL 都是 git 地址登记
     * 位置），不照搬 8 个并列。新建项目不用单列：本机流程里有“新建文件夹…”。
     * forProjectId 非空 = 给已注册的项目指定家（只存位置）；指定家/换家
     * 仍走 showAssignHomeSheet 的已有流程。
     */
    private fun showOpenFolderEntry(forProjectId: String? = null) {
        val options = openFolderEntryOptions()
        ListDialog.showCardWithDescriptions(
            this,
            "打开文件夹",
            "选一个位置打开它作为项目之家。",
            options.map { it.name to it.description },
        ) { which ->
            when (options[which].kind) {
                OpenFolderLocationKind.LOCAL -> showAddProjectLocalFlow(forProjectId)
                OpenFolderLocationKind.REMOTE -> showAddProjectFlow(forProjectId)
                OpenFolderLocationKind.GIT -> showAddProjectGitHostFlow(forProjectId)
            }
        }
    }

    /**
     * 本机文件夹流程（“打开文件夹”唯一入口里的“本机文件夹”；主流做法：
     * VS Code 只有一个“打开文件夹”，本机/挂载/同步文件夹都是文件夹，
     * 不分项）：选本机工作区里已有的文件夹，或新建一个当作家。只从已开放
     * 的文件夹里选，不浏览文件系统（与远程设备的“已开放文件夹”下拉同一口径）。
     * 新建文件夹直接在本机工作区下建。
     */
    private fun showAddProjectLocalFlow(forProjectId: String? = null) {
        val workspaceDir = java.io.File(filesDir, "workspace").apply { mkdirs() }
        val existing = try {
            workspaceDir.listFiles()?.filter { it.isDirectory }?.map { it.name }?.sorted()
                ?: emptyList()
        } catch (_: Exception) {
            emptyList()
        }
        val items = existing.map { "文件夹 · $it" } + "新建文件夹…"
        // setMessage + setItems 会让文件夹列表不显示（见 ListDialog）：走 ListDialog。
        ListDialog.show(
            this,
            "打开文件夹",
            "选本机工作区里已有的文件夹，或新建一个作为项目之家。挂载/同步下来的文件夹也是文件夹，直接选。",
            items,
        ) { which ->
            if (which < existing.size) {
                onLocalFolderPicked(existing[which], forProjectId)
            } else {
                promptNewLocalFolder { name ->
                    onLocalFolderPicked(name, forProjectId)
                }
            }
        }
    }

    /** 新建本机文件夹：只填一个文件夹名（单段，不含 /），直接建在本机工作区下。 */
    private fun promptNewLocalFolder(onCreated: (String) -> Unit) {
        val nameInput = EditText(this).apply {
            hint = "文件夹名，如 my-project"
            setSingleLine(true)
        }
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), dp(8))
            addView(nameInput)
        }
        AlertDialog.Builder(this)
            .setTitle("新建文件夹")
            .setMessage("在本机工作区下新建一个文件夹作为项目之家。")
            .setView(container)
            .setPositiveButton("新建") { _, _ ->
                val name = nameInput.text.toString().trim()
                if ("/" in name || !isValidLocalWorkspacePath(name)) {
                    toast("文件夹名不合法：填一个单段文件夹名，不要含 / 或 ..。")
                    return@setPositiveButton
                }
                val dir = java.io.File(java.io.File(filesDir, "workspace"), name)
                if (dir.exists() && !dir.isDirectory) {
                    toast("已有同名文件，不是文件夹。")
                    return@setPositiveButton
                }
                if (!dir.exists() && !dir.mkdirs()) {
                    toast("新建文件夹失败。")
                    return@setPositiveButton
                }
                onCreated(name)
            }
            .setNegativeButton("取消", null)
            .show()
    }

    /** 选好本机文件夹：已有项目就指定/换家，新项目就填名创建。 */
    private fun onLocalFolderPicked(relativePath: String, forProjectId: String?) {
        if (forProjectId != null) {
            assignLocalProjectHome(forProjectId, relativePath)
        } else {
            showAddProjectLocalNameDialog(relativePath)
        }
    }

    /** 本机新建：统一四字段表单（A10），确认后注册项目 + 指定本机家。 */
    private fun showAddProjectLocalNameDialog(relativePath: String) {
        showNewProjectForm(
            title = "新建项目",
            message = "家：本机 · $relativePath\n项目只住在本机工作区里，不会复制到别处。",
            initial = NewProjectForm.Input(
                name = folderBasename(relativePath),
                repoUrl = "",
                branch = NewProjectForm.DEFAULT_BRANCH,
                workspacePath = relativePath,
            ),
            positiveLabel = "添加项目",
        ) { input ->
            val normalized = NewProjectForm.normalizeFolderProject(input, local = true)
            if (normalized.error != null) {
                toast(normalized.error ?: "表单不合法，请检查后重试。")
                return@showNewProjectForm
            }
            saveLocalProject(
                normalized.name, normalized.workspacePath,
                normalized.repoUrl, normalized.branch,
            )
        }
    }

    /**
     * 存项目（本机家）：先注册逻辑项目，再指定家。名不能为空；
     * 家指定失败时，本次新建的逻辑项目一起撤掉（加项目带家是一次
     * 完整动作；想只注册项目请走“注册项目”）。one-home 冲突由 store
     * 拒绝并如实报错。
     */
    private fun saveLocalProject(
        name: String,
        relativePath: String,
        repoUrl: String?,
        branch: String = NewProjectForm.DEFAULT_BRANCH,
    ) {
        if (name.isBlank()) {
            toast("请填写项目名称。")
            return
        }
        if (!isValidLocalWorkspacePath(relativePath)) {
            toast("工作区路径不合法：填本机工作区内的相对路径，不要含 .. 或以 / 开头。")
            return
        }
        // 表单里改过工作区路径时，目标文件夹可能还不存在：先建夹，
        // 家不指向不存在的位置。
        val dir = java.io.File(java.io.File(filesDir, "workspace"), relativePath)
        if (!dir.exists() && !dir.mkdirs()) {
            toast("工作区路径建夹失败：$relativePath")
            return
        }
        val slug = uniqueProjectSlug(name)
        val displayName = uniqueProjectDisplayName(name, existingProjectNames())
        try {
            projectStore.saveProject(
                Project(
                    projectId = slug, name = displayName,
                    repoUrl = repoUrl, defaultBranch = branch,
                ),
            )
        } catch (e: Exception) {
            toast("添加项目失败：${e.message}")
            return
        }
        try {
            projectStore.saveLocation(ProjectLocation.createLocal(slug, relativePath))
        } catch (e: Exception) {
            projectStore.deleteProject(slug)
            toast("添加项目失败：${e.message}")
            return
        }
        toast("项目已添加：$displayName（本机 · $relativePath）")
        projectController.refresh()
        if (bindChatToNextCreatedProject) {
            bindChatToNextCreatedProject = false
            setChatProject(slug)
        }
    }

    /**
     * 给已注册的项目指定本机家（长按管理的“指定家…”/“换家…”）。
     * 只存位置，不动逻辑项目。已有家时是换家：先移走旧位置再存新家；
     * 新家存失败时把旧家恢复，项目不丢家。one-home 冲突由 store 拒绝。
     */
    private fun assignLocalProjectHome(projectId: String, relativePath: String) {
        if (!isValidLocalWorkspacePath(relativePath)) {
            toast("本机文件夹不合法。")
            return
        }
        val oldHome = try {
            projectStore.locationsForProject(projectId).firstOrNull()
        } catch (_: Exception) {
            null
        }
        if (oldHome != null) {
            try {
                projectStore.removeLocation(oldHome.locationId)
            } catch (_: Exception) {
                // 旧家移不走也继续：保存时 store 会报 one-home 冲突。
            }
        }
        try {
            projectStore.saveLocation(ProjectLocation.createLocal(projectId, relativePath))
        } catch (e: Exception) {
            if (oldHome != null) {
                try {
                    projectStore.saveLocation(oldHome)
                } catch (_: Exception) {
                    // 旧家恢复失败：项目暂为未指定家，用户可长按项目重新指定。
                }
            }
            toast("指定家失败：${e.message}")
            return
        }
        val name = projectStore.getProject(projectId)?.name ?: projectId
        toast("项目“$name”的家已指定：本机 · $relativePath")
        projectController.refresh()
    }

    /** 把项目的家设为它的 git 仓库（git 家）。
     * 主流模型是家的列表：加 git 家不移旧家，存完直接设为当前家。 */
    private fun assignGitHostHome(project: Project) {
        val parsed = project.repoUrl?.let { parseGitHostRepoUrl(it) }
        if (parsed == null) {
            toast("该项目的仓库地址不是有效的 GitHub / GitLab / Gitee 链接，无法把家设为 git 仓库。")
            return
        }
        val location = ProjectLocation.createGitHost(
            project.projectId,
            parsed.host,
            parsed.namespacePath,
        )
        try {
            projectStore.saveLocation(location)
            projectStore.setActiveHome(project.projectId, location.locationId)
        } catch (e: Exception) {
            toast("指定家失败：${e.message}")
            return
        }
        toast("项目“${project.name}”的家已指定：${parsed.host.displayName} · ${parsed.namespacePath}")
        linkExistingCheckout(project, parsed.repoName)
        projectController.refresh()
    }

    /**
     * 点已注册项目 = 干净地打开它（2026-11-11，maintainer：点项目不能 dumped 出
     * 一堆管理动作）：有家就浏览家内容（GitHub 家列仓库根目录，设备家经
     * Hand 浏览文件夹，本机家打开本机文件树），无家就留在列表页——下面
     * 只有一个“打开文件夹”入口，点开它选一个位置给它指定家。增删改添
     * 不在主点击上，长按项目行才出管理。
     */
    private fun openProject(project: Project) {
        val home = try {
            projectStore.locationsForProject(project.projectId).firstOrNull()
        } catch (_: Exception) {
            null
        }
        if (home == null) {
            toast("该项目还没有家：点下面的“打开文件夹”，选一个位置给它指定家。")
            projectController.refresh()
            return
        }
        browseProjectFolder(project)
    }

    /**
     * 项目详情里的“浏览文件夹”：经 Hand list 列家文件夹。
     * 先取项目的当前家（active home；未设过时为第一个家），再找一家
     * 文件夹覆盖该位置的 Agent（凭证 folder 须是该 Agent 在设备上的
     * 授权文件夹，项目文件夹是它本身或它下面的子路径）；找不到就如实
     * 说该文件夹未授权，不伪造浏览结果。项目未指定家时如实提示，不打开浏览。
     *
     * git 家不走 Hand：经该站 API 列仓库根目录（见 [browseGitHostRepo]）。
     */
    /**
     * GitHub 闭环（2026-11-11）：聊天项目管理，见 [ChatProjectBinding]。
     * 只存项目 id（SharedPreferences `wherevercode_chat`）；新对话保留
     * 上次的项目，不清空。读/写失败一律返回 null，不抛错、不伪造项目。
     */
    private fun loadChatProjectId() {
        // 触发 ChatProjectBinding 懒加载（首次访问时从 prefs 读出上次的绑定）。
        chatProjectBinding.projectId
    }

    /** 聊天选项目里点「新建项目」后置起：下一个新建成功的项目自动绑到聊天（建好自动切过去）。 */
    private var bindChatToNextCreatedProject = false

    /** 切换聊天项目（点项目行 / 聊天选项目入口都走这里）：立即生效，横幅即时更新。 */
    private fun setChatProject(projectId: String?) {
        bindChatToNextCreatedProject = false
        chatProjectBinding.setProject(projectId)
        updateChatRouteBanner()
    }

    /**
     * 项目行点选开关（2026-11-11，maintainer：点一下选、再点一下取消，
     * 直接在列表上做，不弹窗、不分步）。选定 = 绑定为当前聊天项目
     * （与聊天里选项目同一路）；取消选定 = 清除绑定。改完重画列表，
     * 选中态（对勾 + 高亮 + “进入”）即时更新。
     */
    private fun toggleChatProject(project: Project) {
        if (chatProjectBinding.projectId == project.projectId) {
            setChatProject(null)
            note("已取消选择项目：${project.name}。")
        } else {
            setChatProject(project.projectId)
            note("已选项目：${project.name}。聊天将用它（横幅已更新）。")
        }
        projectController.refresh()
    }

    /** 当前聊天项目的 git 家（当前家是 git 家才返回；其余返回 null）。
     * 派活按当前家路由（2026-11-12）：项目有 GitHub 家、但当前家是
     * DEVICE 家（Mac）时不走大脑 git API 路——直走远端通道派给该
     * 设备上的 Agent。旧口径取家的列表第一项，有 GitHub 家就触发，
     * 与当前家无关（2026-11-12 09:46 实证已证实是断的）。 */
    private fun resolveChatGitHostProject(): Pair<Project, ProjectLocation>? {
        val projectId = chatProjectBinding.projectId ?: return null
        val withHomes = try {
            projectStore.projectWithHomes(projectId)
        } catch (_: Exception) {
            null
        } ?: return null
        return activeGitHome(withHomes)
    }

    /** 当前聊天项目的 git 家坐标（供 ChatViewModel 任务改道用）。 */
    private fun resolveChatGitHostRef(): GitRepoRef? {
        val (project, location) = resolveChatGitHostProject() ?: return null
        return gitHostProjectPort.resolveRepoRef(project, location)
    }

    /**
     * 聊天选项目（2026-11-22 双端统一，对齐 GPT/Claude 项目模式）：
     * 聊天层只选项目——卡片名单 = 沙盒（无项目）+ 已建项目（当前
     * 打勾）+「新建项目」；点即切换聊天绑定（[setChatProject]，横幅
     * 立即更新）。来源（本机 / 设备 / git）只在新建项目时选：
     * 「新建项目」当场打开统一的「打开文件夹」来源对话框，建好
     * 自动切过去（[bindChatToNextCreatedProject]）。无项目时不编
     * 假条目，名单里只有沙盒与新建项目两行。
     */
    private fun showChatProjectPicker() {
        val projects = try {
            projectStore.listProjects()
        } catch (_: Exception) {
            emptyList()
        }
        val currentId = chatProjectBinding.projectId
        val rows = mutableListOf<Pair<String, String>>()
        rows += "App 沙盒（无项目）" to "本机 · 只读对话"
        projects.forEach { project -> rows += project.name to projectHomeLabel(project) }
        rows += "＋ 新建项目" to "从本机、已配对设备或 git 仓库添加"
        val selectedIndex = if (currentId == null) {
            0
        } else {
            projects.indexOfFirst { it.projectId == currentId } + 1
        }
        ListDialog.showCardWithDescriptions(
            this,
            "选择项目",
            if (projects.isEmpty()) {
                "还没有建好的项目。先聊也行，建好后自动切过去。"
            } else {
                "选一个项目作为当前对话的项目。"
            },
            rows,
            selectedIndex = selectedIndex,
        ) { which ->
            when {
                which == 0 -> {
                    setChatProject(null)
                    toast("聊天已切换到：App 沙盒（无项目）")
                }
                which == rows.lastIndex -> {
                    bindChatToNextCreatedProject = true
                    showOpenFolderEntry()
                }
                else -> {
                    val project = projects[which - 1]
                    setChatProject(project.projectId)
                    toast("聊天已切换到项目：${project.name}")
                }
            }
        }
    }

    /** 选项目列表 / 横幅里的家标签：当前家的标签（不是家的列表第一项）。 */
    private fun projectHomeLabel(project: Project): String {
        val home = try {
            projectStore.getActiveHome(project.projectId)
        } catch (_: Exception) {
            null
        }
        return when {
            home == null -> "未指定家"
            home.gitHost() != null -> "${home.gitHost()?.displayName} · ${home.workspacePath}"
            home.homeKind == ProjectHomeKind.LOCAL -> "本机 · ${home.workspacePath}"
            else -> "设备 · ${deviceDisplayName(home.hostId)}"
        }
    }

    private fun browseProjectFolder(project: Project) {
        // GitHub 闭环（2026-11-11）：打开哪个项目，对话就关联哪个项目
        // （横幅会显示；GitHub 家的任务由大脑经 GitHub API 执行）。
        setChatProject(project.projectId)
        val location = try {
            projectStore.getActiveHome(project.projectId)
        } catch (_: Exception) {
            null
        }
        if (location == null) {
            toast("该项目未指定家：请先指定家。")
            return
        }
        if (location.homeKind == ProjectHomeKind.LOCAL) {
            projectController.openLocalFolder(location.workspacePath)
            return
        }
        // 主流补齐（2026-11-11）：打开项目时把当前会话绑到这个项目上
        // （会话 → 项目；换项目不丢会话，任务与对话按 id 存，与家无关）。
        // 本基底里“打开项目”就是浏览家文件夹（项目详情里的“浏览文件夹”）；
        // 合包分支的 openProject 若另有入口，也应在这里同款绑定。
        chatViewModel.bindCurrentSessionToProject(project.projectId)
        if (location.gitHost() != null) {
            browseGitHostRepo(project, location)
            return
        }
        val agent = agentFoldersOnDevice(location.hostId).firstOrNull { record ->
            val folder = record.deviceFolder ?: return@firstOrNull false
            resolveProjectRelativePath(folder, location.workspacePath) != null
        }
        if (agent == null) {
            toast("该项目文件夹未授权给设备上的任何 Agent，无法浏览：请先在设备上授权该文件夹。")
            return
        }
        val target = resolveRemoteTarget(agent)
        if (target == null) {
            toast("设备未配对，无法浏览项目文件夹。")
            return
        }
        val relative = resolveProjectRelativePath(agent.deviceFolder!!, location.workspacePath) ?: ""
        remoteFolderPicker.browseFolder(
            target,
            initialRelativePath = relative,
            title = "浏览 ${project.name}",
        )
    }

    /**
     * git 家的“浏览仓库”：经该站 API 列仓库根目录（只读）。
     * 没配授权时先请用户填自己的该站授权（存在本机 Keystore）。
     * 网络调用走后台线程（仿 testGenericModels 的 Thread + runBlocking），
     * 不堵 UI；失败如实报错，不编假目录。
     */
    private fun browseGitHostRepo(project: Project, location: ProjectLocation) {
        val host = location.gitHost() ?: run {
            toast("该项目不是 git 家。")
            return
        }
        ensureGitHostToken(host) {
            toast("正在读取 ${host.displayName} 仓库 ${location.workspacePath}…")
            Thread {
                val result = runBlocking { gitHostProjectPort.listRoot(project, location) }
                runOnUiThread {
                    result.onSuccess { entries ->
                        if (entries.isEmpty()) {
                            toast("该仓库是空的（没有文件）。")
                            return@onSuccess
                        }
                        val lines = entries.sortedWith(
                            compareBy({ it.type != "dir" }, { it.name.lowercase() }),
                        ).joinToString("\n") { entry ->
                            if (entry.type == "dir") "[目录] ${entry.name}/" else "[文件] ${entry.name}"
                        }
                        AlertDialog.Builder(this)
                            .setTitle("浏览 ${project.name}（${host.displayName} · ${location.workspacePath}）")
                            .setMessage(lines)
                            .setPositiveButton("关闭", null)
                            .show()
                    }.onFailure { e ->
                        toast("读取 ${host.displayName} 仓库失败：${e.message}")
                    }
                }
            }.start()
        }
    }

    /**
     * git 家授权守门：已有就直接跑 [onReady]；没有就弹框请用户填自己
     * 的该站授权（token），保存到本机 Keystore 后再跑。授权只存本机，
     * 绝不经过聊天、不发给 Muse、不写进日志。
     */
    private fun ensureGitHostToken(host: GitHost, onReady: () -> Unit) {
        // Keystore 读失败时按“未配”处理，走填 token 的弹框；
        // 保存那步自带 try/catch 会如实报失败，不静默吞掉。
        val hasToken = try {
            gitHostCredentialStore.hasToken(host)
        } catch (e: Exception) {
            false
        }
        if (hasToken) {
            onReady()
            return
        }
        val tokenInput = EditText(this).apply {
            hint = "${host.displayName} 授权（token）"
            setSingleLine(true)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), dp(8))
            addView(tokenInput)
        }
        AlertDialog.Builder(this)
            .setTitle("填写 ${host.displayName} 授权")
            .setMessage("要读这个 ${host.displayName} 仓库，需要你自己的 ${host.displayName} 授权。授权只存在本机，不会发给任何人。\n${host.tokenHelp}")
            .setView(container)
            .setPositiveButton("保存授权") { _, _ ->
                val token = tokenInput.text.toString().trim()
                if (token.isBlank()) {
                    toast("授权不能为空。")
                    return@setPositiveButton
                }
                try {
                    gitHostCredentialStore.saveToken(host, token)
                } catch (e: Exception) {
                    toast("保存授权失败：${e.message}")
                    return@setPositiveButton
                }
                toast("${host.displayName} 授权已保存到本机。")
                onReady()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun updateScrollBottomButton() {
        if (!::buttonScrollBottom.isInitialized) return
        buttonScrollBottom.visibility = if (isNearBottom()) View.GONE else View.VISIBLE
        if (::buttonScrollTop.isInitialized) {
            buttonScrollTop.visibility = if (isNearTop()) View.GONE else View.VISIBLE
        }
    }

    // ------------------------------------------------------------------
    // Approval visibility (stage 3, U4)
    // ------------------------------------------------------------------

    /**
     * 审批倒计时 ticker：每秒读一次待审批（内存字段，无 IO），刷新
     * 聊天页/任务页的等待条。仅在运行中或有等待审批时续跑，
     * 空闲即停，不空转耗电。底部导航徽标已随四 Tab 删除（批 2 第 4 步）：
     * 运行中指示由聊天页内控制行、审批等待由两处等待条承接，不新增徽标。
     */
    private fun pokeApprovalTicker() {
        if (approvalTickerActive) return
        approvalTickerActive = true
        approvalHandler.post(approvalTick)
    }

    private fun tickApproval() {
        val pending = try {
            toolApprovalGate.pendingApproval()
        } catch (_: Exception) {
            null
        }
        val running = try {
            chatViewModel.stateNow().running
        } catch (_: Exception) {
            false
        }
        if (pending != null) {
            val remaining = ((pending.deadlineEpochMillis - System.currentTimeMillis()) / 1000)
                .coerceAtLeast(0)
            val text = "等待审批：${pending.tool}" +
                (pending.target?.takeIf { it.isNotBlank() }?.let { " $it" } ?: "") +
                "，剩余 $remaining 秒，超时自动拒绝"
            approvalBanner.text = text
            approvalBanner.visibility = View.VISIBLE
            taskApprovalBanner.text = text
            taskApprovalBanner.visibility = View.VISIBLE
        } else {
            approvalBanner.visibility = View.GONE
            taskApprovalBanner.visibility = View.GONE
        }
        if (currentEntry == DrawerController.ID_TASKS) refreshApprovalHistory()
        if (pending != null || running) {
            approvalHandler.postDelayed(approvalTick, 1000)
        } else {
            approvalTickerActive = false
        }
    }

    /** 任务页审批历史（最新 20 条倒序；签名去重，内容不变不重建）。 */
    private fun refreshApprovalHistory() {
        if (!::approvalHistoryList.isInitialized) return
        val history = try {
            toolApprovalGate.approvalHistory()
        } catch (_: Exception) {
            return
        }
        val sig = history.joinToString("|") { "${it.actionId}:${it.outcome}:${it.atEpochSeconds}" }
        if (sig == lastApprovalHistorySig) return
        lastApprovalHistorySig = sig
        approvalHistoryList.removeAllViews()
        if (history.isEmpty()) {
            approvalHistoryList.addView(hint("暂无审批记录。"))
            return
        }
        history.takeLast(20).reversed().forEach { record ->
            val line = buildString {
                append("${UiKit.shortTime(record.atEpochSeconds)} · ${record.tool}")
                record.target?.takeIf { it.isNotBlank() }?.let { append(" · $it") }
                append(" · ${approvalOutcomeLabel(record.outcome, record.cached)}")
            }
            approvalHistoryList.addView(
                UiKit.text(this, line, 11f, R.color.text_secondary).apply {
                    setBackgroundResource(R.drawable.bg_system_note)
                    setPadding(dp(10), dp(8), dp(10), dp(8))
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                    ).apply { bottomMargin = dp(5) }
                },
            )
        }
    }

    private fun sendPrompt() {
        val prompt = inputPrompt.text.toString().trim()
        // WhereverCode 按主流改：空文本 + 有附件也可以发（只发一张图/一个文件也行）。
        val attachments = pendingAttachments.toList()
        if (prompt.isEmpty() && attachments.isEmpty()) return
        // WhereverCode C2（批 2）：HomeScreenController 门控——空输入或发送中
        // 在这里就拒绝，不进 ChatViewModel；停止二次确认（C1）不受
        // 影响，它包在停止按钮的监听器里，不走这条路。
        homeScreenController.setInput(prompt)
        if (!homeScreenController.beginSend(allowEmptyText = attachments.isNotEmpty())) return
        // Agent 开关（2026-11-12）：会话里对方 Agent 刚被停用时，本条
        // 不发——现读记录（开关翻完立即生效，不用重启、不用重开会话）；
        // 大脑对话（selectedAgent 为 null）不受影响。
        val currentAgentId = if (::chatViewModel.isInitialized) chatViewModel.selectedAgent?.agentId else null
        if (currentAgentId != null) {
            val liveEnabled = try {
                agentStore.getAgent(currentAgentId)?.enabled ?: true
            } catch (_: Exception) {
                true
            }
            if (!liveEnabled) {
                homeScreenController.cancelSend()
                updateSendButton()
                toast("该 Agent 已停用：在 Agent 页重新启用后可继续对话。")
                return
            }
        }
        updateSendButton()
        // 大脑/Agent 边界（maintainer 2026-11-12）：显式标任务——输入框
        // “任务”开关置起时，这条消息一定按任务处理（建派活任务行）。
        // 接受后清开关（只影响一条消息）、刷新胶囊；被拒时保留，
        // 下次重发仍带。
        val forceTask = chatViewModel.isForceTaskNext()
        val result = chatViewModel.send(prompt, attachments, webSearchEnabled, forceTask = forceTask)
        if (result.accepted) {
            if (forceTask) {
                chatViewModel.clearForceTaskNext()
                updateTaskMarkChip()
            }
            // 输入框立即清空（原有体验）；模型保持“发送中”，直到轮次
            // 到终态，observer 再调 finishSend()（见 onCreate）。
            // 附件随本轮发出，清空待发条带。
            inputPrompt.text.clear()
            pendingAttachments.clear()
            refreshPendingStrip()
            updateSendButton()
            hideKeyboard()
            inConversation = true
            showEntry(DrawerController.ID_NEW_CONVERSATION)
        } else {
            homeScreenController.cancelSend()
            updateSendButton()
            if (result.message != null) {
                showEntry(DrawerController.ID_NEW_CONVERSATION)
            }
            // WhereverCode 修复（2026-11-11）：远端 Agent 发送被路由拒了（“未接入”），
            // 用测试同款探针后台重验一次——测试能通过的设备，对话也必须能发出去。
            val agent = chatViewModel.selectedAgent
            if (agent?.deviceId != null) reverifyRemoteAgent(agent)
        }
    }

    /**
     * WhereverCode 按主流改（maintainer 2026-11-11）：“+”菜单附件选择器。
     * - 相机：TakePicture + FileProvider（照片先落 cacheDir/camera/）；
     * - 相册/文件：GetContent（SAF 选图 / 选文件）。
     * 选到的内容在 IO 线程拷进 App 私有附件目录再进待发条带；
     * 失败（太大/读不出/图片处理失败）如实 toast，不静默丢附件。
     */
    private fun registerAttachmentLaunchers() {
        takePhotoLauncher = registerForActivityResult(ActivityResultContracts.TakePicture()) { ok ->
            if (ok) onPhotoTaken() else pendingPhotoFile?.delete()
            pendingPhotoFile = null
            pendingPhotoUri = null
        }
        pickImageLauncher = registerForActivityResult(ActivityResultContracts.GetContent()) { uri ->
            if (uri != null) onPickedContentUri(uri, ChatAttachmentKind.IMAGE, "图片")
        }
        pickFileLauncher = registerForActivityResult(ActivityResultContracts.GetContent()) { uri ->
            if (uri != null) onPickedContentUri(uri, ChatAttachmentKind.FILE, "文件")
        }
        requestCameraPermissionLauncher =
            registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
                if (granted) launchCamera() else toast("需要相机权限才能拍照")
            }
    }

    private fun launchCamera() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            requestCameraPermissionLauncher.launch(Manifest.permission.CAMERA)
            return
        }
        val photoFile = File(cacheDir, "camera/${UUID.randomUUID()}.jpg").apply {
            parentFile?.mkdirs()
        }
        val uri = try {
            FileProvider.getUriForFile(this, "$packageName.fileprovider", photoFile)
        } catch (_: Exception) {
            toast("相机启动失败：无法创建照片文件")
            return
        }
        pendingPhotoFile = photoFile
        pendingPhotoUri = uri
        takePhotoLauncher.launch(uri)
    }

    private fun onPhotoTaken() {
        val photoFile = pendingPhotoFile ?: return
        val stamp = java.text.SimpleDateFormat("yyyyMMdd_HHmmss", java.util.Locale.US)
            .format(java.util.Date())
        val displayName = "IMG_$stamp.jpg"
        lifecycleScope.launch(Dispatchers.IO) {
            val moved = ChatAttachments.moveIntoAttachmentsDir(this@MainActivity, photoFile, displayName)
            if (moved == null) {
                withContext(Dispatchers.Main) { toast("照片保存失败，没法发这张图") }
                return@launch
            }
            val dataUrl = ChatAttachments.buildImageDataUrl(moved)
            if (dataUrl == null) {
                withContext(Dispatchers.Main) { toast("照片处理失败，没法发这张图") }
                return@launch
            }
            val contentUri = try {
                FileProvider.getUriForFile(this@MainActivity, "$packageName.fileprovider", moved).toString()
            } catch (_: Exception) {
                null
            }
            val attachment = ChatAttachment(
                id = UUID.randomUUID().toString(),
                kind = ChatAttachmentKind.IMAGE,
                displayName = displayName,
                mimeType = "image/jpeg",
                sizeBytes = moved.length(),
                localFile = moved,
                imageDataUrl = dataUrl,
                contentUri = contentUri,
            )
            withContext(Dispatchers.Main) {
                pendingAttachments += attachment
                refreshPendingStrip()
                updateSendButton()
            }
        }
    }

    private fun onPickedContentUri(uri: Uri, kind: ChatAttachmentKind, fallbackName: String) {
        lifecycleScope.launch(Dispatchers.IO) {
            val displayName = ChatAttachments.displayNameOf(this@MainActivity, uri, fallbackName)
            val mimeType = try {
                contentResolver.getType(uri)
            } catch (_: Exception) {
                null
            }
            val file = ChatAttachments.copyIntoAttachmentsDir(this@MainActivity, uri, displayName)
            if (file == null) {
                withContext(Dispatchers.Main) { toast("附件太大或读不出来（单件上限 20 MB）") }
                return@launch
            }
            val isImage = ChatAttachments.isImage(displayName, mimeType)
            val effectiveKind = if (isImage) ChatAttachmentKind.IMAGE else kind
            val textContent =
                if (!isImage && ChatAttachments.isText(displayName, mimeType)) {
                    ChatAttachments.readTextContent(file)
                } else {
                    null
                }
            val dataUrl = if (isImage) ChatAttachments.buildImageDataUrl(file) else null
            if (isImage && dataUrl == null) {
                withContext(Dispatchers.Main) { toast("图片处理失败，没法发这张图") }
                return@launch
            }
            val contentUri = try {
                FileProvider.getUriForFile(this@MainActivity, "$packageName.fileprovider", file).toString()
            } catch (_: Exception) {
                null
            }
            val attachment = ChatAttachment(
                id = UUID.randomUUID().toString(),
                kind = effectiveKind,
                displayName = displayName,
                mimeType = mimeType,
                sizeBytes = file.length(),
                localFile = file,
                textContent = textContent,
                imageDataUrl = dataUrl,
                contentUri = contentUri,
            )
            withContext(Dispatchers.Main) {
                pendingAttachments += attachment
                refreshPendingStrip()
                updateSendButton()
            }
        }
    }

    /**
     * 待发附件条带：输入框上方一横排小芯片（图片：名 / 文件：名 + ✕）。
     * 点 ✕ 移除；发出去后清空。条带建在 inputBox 最上方（EditText 之前）。
     */
    private fun refreshPendingStrip() {
        val inputBox = screenChat.findViewById<LinearLayout>(R.id.inputBox) ?: return
        if (pendingStrip == null) {
            pendingStrip = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                visibility = View.GONE
            }
            inputBox.addView(pendingStrip, 0)
        }
        val strip = pendingStrip ?: return
        strip.removeAllViews()
        if (pendingAttachments.isEmpty()) {
            strip.visibility = View.GONE
            return
        }
        strip.visibility = View.VISIBLE
        pendingAttachments.forEach { attachment ->
            val label = if (attachment.kind == ChatAttachmentKind.IMAGE) {
                "图片：${attachment.displayName}"
            } else {
                "文件：${attachment.displayName}（${ChatAttachments.formatSize(attachment.sizeBytes)}）"
            }
            val chip = UiKit.text(this, "$label ✕", 12f, R.color.text_primary).apply {
                setBackgroundResource(R.drawable.bg_chip_home)
                setPadding(UiKit.dp(this@MainActivity, 10), UiKit.dp(this@MainActivity, 6), UiKit.dp(this@MainActivity, 10), UiKit.dp(this@MainActivity, 6))
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply {
                    marginEnd = UiKit.dp(this@MainActivity, 8)
                    topMargin = UiKit.dp(this@MainActivity, 4)
                    bottomMargin = UiKit.dp(this@MainActivity, 4)
                }
                contentDescription = "移除附件：${attachment.displayName}"
                setOnClickListener {
                    pendingAttachments.remove(attachment)
                    refreshPendingStrip()
                    updateSendButton()
                }
            }
            strip.addView(chip)
        }
    }

    private fun hideKeyboard() {
        // 发送后明确失焦（双端同口径）：只藏键盘不清焦点，回复
        // 重绘/席位兜底都可能把键盘重新带起来。
        val token = inputPrompt.windowToken
        inputPrompt.clearFocus()
        val manager = getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager
        manager.hideSoftInputFromWindow(token, 0)
    }

    private fun renderChat(state: ChatUiState) {
        updateChatRouteBanner()
        val stickToBottom = isNearBottom()
        val wanted = state.turns.map { it.id }.toSet()
        val stale = turnViews.keys.filter { it !in wanted }
        stale.forEach { id ->
            turnViews.remove(id)?.let { messageList.removeView(it) }
            turnRevisions.remove(id)
        }
        state.turns.forEach { turn ->
            val view = turnViews.getOrPut(turn.id) {
                ChatTurnView(
                    this,
                    onCopy = { text -> copyToClipboard(text) },
                    onRegenerate = { prompt ->
                        // WhereverCode C2（批 2）：重新生成同样走首页发送门控。
                        homeScreenController.setInput(prompt)
                        if (homeScreenController.beginSend()) {
                            val result = chatViewModel.send(prompt)
                            if (!result.accepted) {
                                homeScreenController.cancelSend()
                                toast(result.message ?: "无法重新生成")
                                // WhereverCode 修复（2026-11-11）：与 sendPrompt 同款重验，
                                // 远端 Agent 被拒时用测试探针后台再核对一次。
                                val agent = chatViewModel.selectedAgent
                                if (agent?.deviceId != null) reverifyRemoteAgent(agent)
                            }
                            updateSendButton()
                        } else {
                            toast("上一轮还在执行，请稍后再试")
                        }
                    },
                ).also { messageList.addView(it) }
            }
            if (turnRevisions[turn.id] != turn.revision) {
                view.bind(turn)
                turnRevisions[turn.id] = turn.revision
            }
        }
        messageList.gravity = if (state.turns.isEmpty()) {
            android.view.Gravity.CENTER_VERTICAL
        } else {
            android.view.Gravity.TOP
        }
        if (state.turns.isEmpty()) {
            // WhereverCode C2（批 2）：问候只在“未手动关闭、且尚未开始聊天”时出现。
            if (homeScreenController.greetingVisible()) {
                if (welcomeView == null) {
                    welcomeView = buildWelcomeView().also { messageList.addView(it) }
                }
                welcomeView?.visibility = View.VISIBLE
            } else {
                welcomeView?.visibility = View.GONE
            }
        } else {
            // 有轮次即已开始聊天：首页转为消息流，问候不再出现。
            if (!homeScreenController.state().conversationStarted) {
                homeScreenController.onConversationStarted()
            }
            welcomeView?.visibility = View.GONE
        }
        if (stickToBottom || state.turns.size > lastTurnCount) {
            chatListHost.scrollToBottom()
        }
        lastTurnCount = state.turns.size
        updateSendButton()
    }

    /** 贴底判定与单聊/频道共用的列表宿主同口径（阈值 140dp）。 */
    private fun isNearBottom(): Boolean = chatListHost.isNearBottom()

    /** 贴顶判定与贴底反向同口径（阈值 140dp）。 */
    private fun isNearTop(): Boolean = chatListHost.isNearTop()

    /**
     * WhereverCode C2-3-R1c：问候区照 v4.3-01 简洁首页——居中品牌 + 问候 + 引导文案 +
     * 4 个建议 pill（点按填输入框）。问候与建议均可关闭（行为保留）；
     * WhereverCode 原型图的 4 个导航入口由抽屉承接（R2）；4 个建议 pill 只填输入框，
     * 不代发、不伪装已发送。
     * 配色走 home_* token（浅色默认 Claude 极简，深色档原型霓虹）。
     */
    private fun buildWelcomeView(): View {
        val card = UiKit.vertical(this).apply {
            // 原型图问候直接落在首页底色上，不另套大卡片。
            setPadding(dp(8), dp(4), dp(8), dp(4))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(8); bottomMargin = dp(12) }
        }
        // WhereverCode C2-3-R4 (v4.3-01)：中央品牌——紫色 ∞ 标志（与抽屉品牌头
        // 同一做法：UiKit.text 的 "∞" + home_gradient_start，见
        // DrawerView.addBrandHeader）+ WhereverCode + 副标题（已是
        // 问候保持轻量；产品名已在顶栏显示。
        // 问候语（2026-11-16 照 iOS 统一定版）：固定“今天想做什么？”
        // （HomeScreenController.greeting），不读已存身份、不显示真人
        // 名字。首页只此一行问候，与 iOS 首页同形（∞ + 问候 + chips），
        // 不再另加“你好”行（旧 R4c“问候固定你好”口径已被 11-16 定版取代）。
        // 照片走查批 B：问候去粗体、27sp 衬线常规体，对 iOS 27pt serif regular。
        val greetingView =
            UiKit.text(this, HomeScreenController.greeting(), 27f, R.color.home_text, serif = true).apply {
                gravity = android.view.Gravity.CENTER
            }
        card.addView(UiKit.text(this, "∞", 34f, R.color.home_gradient_start).apply {
            gravity = android.view.Gravity.CENTER
            setPadding(0, dp(20), 0, dp(12))
        })
        card.addView(greetingView)
        // 照片走查批 B：「项目 · 选择或切换 ›」行删掉（iOS 首页没有）——
        // 切换功能不丢：状态行的「· 项目：…」段与作曲区项目 chip 同开 showChatProjectPicker()。
        // WhereverCode C2-3-R1d（v4.3-01）：4 个建议 pill 取自入口注册表
        // （唯一事实来源）；点按把意图填进输入框，等用户补齐细节再
        // 发送（建议只填，不代发）。原型图的 4 个导航入口（建议项目/
        // 连接设备/Agent 团队/任务中心）由抽屉承接（R2）。
        if (homeScreenController.suggestionsVisible()) {
            EntryRegistry.homeSuggestions().chunked(2).forEach { rowSuggestions ->
                val row = UiKit.horizontal(this).apply {
                    // 照片走查批 B：建议 pill 改为内容宽、居中排布，对 iOS
                    // 内容尺寸 chips；不再是两列等宽大卡。
                    gravity = android.view.Gravity.CENTER
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                    ).apply { bottomMargin = dp(8) }
                }
                rowSuggestions.forEachIndexed { index, entry ->
                    row.addView(
                        homeSuggestionPill(entry.iconDrawable, entry.title) { applySuggestion(entry.target) },
                        LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.WRAP_CONTENT,
                            dp(48),
                        ).apply {
                            marginEnd = if (index == 0) dp(8) else 0
                        },
                    )
                }
                card.addView(row)
            }
            // 照片走查批 B：「收起建议」行删掉（iOS 首页没有收起入口，
            // greetingDismissed 在 iOS 全仓无赋值处）；建议常驻显示。
        }
        return card
    }

    /** WhereverCode C2-3-R1c：问候区建议 pill（v4.3-01）：白底细边框圆 pill + 线性图标 + 建议名。 */
    private fun homeSuggestionPill(iconName: String?, label: String, onClick: () -> Unit): View {
        val row = UiKit.horizontal(this).apply {
            background = UiKit.rounded(this@MainActivity, R.color.home_card, 999, R.color.home_card_border, 1)
            gravity = android.view.Gravity.CENTER
            setPadding(dp(10), dp(8), dp(10), dp(8))
            isClickable = true
            isFocusable = true
            setOnClickListener { onClick() }
        }
        row.addView(
            if (iconName != null) {
                UiKit.namedIcon(this, iconName, 18, R.color.home_link).apply {
                    contentDescription = label
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                    ).apply { marginEnd = dp(6) }
                }
            } else {
                UiKit.text(this, "", 13f, R.color.home_link, bold = true).apply {
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                    ).apply { marginEnd = dp(6) }
                }
            },
        )
        row.addView(UiKit.text(this, label, 13f, R.color.home_text))
        return row
    }

    /**
     * WhereverCode C2-3-R1c：建议 pill 点按 → 把意图填进输入框并聚焦，等用户补齐
     * 细节再发送（建议只填，不代发、不伪造已发送）。
     */
    private fun applySuggestion(text: String) {
        if (!::inputPrompt.isInitialized) return
        inputPrompt.setText(text)
        inputPrompt.setSelection(text.length)
        inputPrompt.requestFocus()
    }

    /**
     * WhereverCode C2-3-R1d：按入口注册表打开入口（首页与抽屉的唯一事实来源）。
     * 已实现 → 按目标打开；待开发 → 只给提示，绝不伪装已实现。
     * SCREEN 类入口由父入口带参数打开（任务详情带任务 id），不走这里。
     * ACTION 类入口是应用内动作（如 nav_theme → cycleTheme()）。
     */
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        window.decorView.post { handleFlagshipEntryIntent(intent) }
        window.decorView.post { handleSupervisionTaskDetailIntent(intent) }
        window.decorView.post { handleSupervisionPendingApprovalsIntent(intent) }
        window.decorView.post { handleChannelDeepLink(intent) }
        window.decorView.post { handlePairingDeepLink(intent) }
    }

    private fun handleFlagshipEntryIntent(intent: Intent?) {
        val entryId = intent?.getStringExtra(
            wherevercode.agent.ui.flagship.EXTRA_FLAGSHIP_ENTRY,
        ) ?: return
        intent.removeExtra(wherevercode.agent.ui.flagship.EXTRA_FLAGSHIP_ENTRY)
        openRegistryEntry(entryId)
    }

    private fun handleSupervisionTaskDetailIntent(intent: Intent?) {
        val taskId = intent?.getStringExtra(
            wherevercode.agent.ui.supervisor.EXTRA_SUPERVISION_TASK_ID,
        )?.trim()?.takeIf { it.isNotEmpty() } ?: return
        intent.removeExtra(wherevercode.agent.ui.supervisor.EXTRA_SUPERVISION_TASK_ID)
        showEntry(DrawerController.ID_TASKS)
        PlatformTasksDialog(this, supervisionPlatformTasksTransport()).showTask(taskId)
    }

    private fun handleSupervisionPendingApprovalsIntent(intent: Intent?) {
        val shouldOpen = intent?.getBooleanExtra(
            wherevercode.agent.ui.supervisor.EXTRA_SUPERVISION_PENDING_APPROVALS,
            false,
        ) ?: false
        if (!shouldOpen) return
        intent?.removeExtra(wherevercode.agent.ui.supervisor.EXTRA_SUPERVISION_PENDING_APPROVALS)
        showEntry(DrawerController.ID_TASKS)
        PlatformTasksDialog(this, supervisionPlatformTasksTransport()).showPendingApprovals()
    }

    private fun openRegistryEntry(id: String) {
        val entry = EntryRegistry.find(id) ?: return
        if (entry.status == EntryRegistry.Status.TODO) {
            toast(entry.todoMessage ?: "${entry.title}待开发")
            return
        }
        // 控制台深链：抽屉“待审批”/“运行日志”入口打开控制台并定位到对应模块。
        consoleSection = when (id) {
            "nav_pending_approval" -> ConsoleSnapshot.ConsoleSection.APPROVALS
            "feature_run_logs", "feature_events_notifications" -> ConsoleSnapshot.ConsoleSection.LOGS
            else -> null
        }
        when (entry.targetKind) {
            EntryRegistry.TargetKind.DRAWER -> showEntry(entry.target)
            EntryRegistry.TargetKind.SUGGESTION -> applySuggestion(entry.target)
            EntryRegistry.TargetKind.ACTION -> when (EntryRegistry.resolveAction(entry.target)) {
                EntryRegistry.RegistryAction.CYCLE_THEME -> cycleTheme()
                EntryRegistry.RegistryAction.CHANNEL_MANAGE -> showChannelManagementList()
                EntryRegistry.RegistryAction.QUICK_ACTIONS -> {
                    showEntry(DrawerController.ID_NEW_CONVERSATION)
                    showPlusMenu()
                }
                EntryRegistry.RegistryAction.VOICE_DICTATION -> {
                    showEntry(DrawerController.ID_NEW_CONVERSATION)
                    inputPrompt.requestFocus()
                    launchVoiceDictation()
                }
                EntryRegistry.RegistryAction.CREATE_TASK -> showEntry(DrawerController.ID_TASKS)
                EntryRegistry.RegistryAction.FEATURE_CENTER -> showFeatureCenterDialog()
                EntryRegistry.RegistryAction.USAGE -> showUsageScreen()
                null -> toast("${entry.title}待开发")
            }
            else -> toast("${entry.title}待开发")
        }
    }

    /** 语音听写入口：输入框麦克风按钮与注册表 feature_voice_multimodal 共用同一系统语音识别链路。 */
    private fun launchVoiceDictation() {
        val speech = Intent(android.speech.RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
            .putExtra(
                android.speech.RecognizerIntent.EXTRA_LANGUAGE_MODEL,
                android.speech.RecognizerIntent.LANGUAGE_MODEL_FREE_FORM,
            )
        try {
            dictateDraft.launch(speech)
        } catch (_: android.content.ActivityNotFoundException) {
            toast("本机未安装语音识别服务")
        }
    }

    // ------------------------------------------------------------------
    // Projects
    // ------------------------------------------------------------------

    private fun bindProjects() {
        projectController = ProjectScreenController(
            context = this,
            rootLabel = screenProjects.findViewById(R.id.projectRoot),
            treePane = screenProjects.findViewById(R.id.projectTreePane),
            breadcrumb = screenProjects.findViewById(R.id.projectBreadcrumb),
            treeList = screenProjects.findViewById(R.id.projectTreeList),
            treeScroll = screenProjects.findViewById(R.id.projectTreeScroll),
            emptyView = screenProjects.findViewById(R.id.projectEmpty),
            searchInput = screenProjects.findViewById(R.id.projectSearch),
            treeMoreButton = screenProjects.findViewById(R.id.buttonTreeMore),
            codePane = screenProjects.findViewById(R.id.codeViewerPane),
            codePath = screenProjects.findViewById(R.id.codePath),
            codeMeta = screenProjects.findViewById(R.id.codeMeta),
            codeContent = screenProjects.findViewById(R.id.codeContent),
            codeEditor = screenProjects.findViewById(R.id.codeEditor),
            buttonCodeEdit = screenProjects.findViewById(R.id.buttonCodeEdit),
            buttonCodeSave = screenProjects.findViewById(R.id.buttonCodeSave),
            buttonCodeUndo = screenProjects.findViewById(R.id.buttonCodeUndo),
            buttonCodeKeep = screenProjects.findViewById(R.id.buttonCodeKeep),
            buttonCodeMore = screenProjects.findViewById(R.id.buttonCodeMore),
            buttonCodeCopy = screenProjects.findViewById(R.id.buttonCodeCopy),
            onAskAgent = { relativePath ->
                inputPrompt.setText(
                    "请查看并修改工作区文件 $relativePath。先读取它说明现状，再按我的要求修改；写之前等我确认。",
                )
                inConversation = true
                showEntry(DrawerController.ID_NEW_CONVERSATION)
                inputPrompt.requestFocus()
                chatListHost.scrollToBottom()
            },
            onCopyText = { text -> copyToClipboard(text) },
            onToast = { message -> toast(message) },
            // 项目列表（WhereverCode 项目添加）：列表在先，本机工作区是列表里的一行。
            projectListPane = screenProjects.findViewById(R.id.projectListPane),
            projectList = screenProjects.findViewById(R.id.projectList),
            projectListEmpty = screenProjects.findViewById(R.id.projectListEmpty),
            filterRow = screenProjects.findViewById(R.id.projectFilterRow),
            projectStore = projectStore,
            deviceDisplayName = { deviceId -> deviceDisplayName(deviceId) },
            // “打开文件夹”是唯一入口（2026-11-12，maintainer：项目来源收成一个）：
            // 点开是一个对话框，里面按位置种类列三项（本机文件夹 / 远程设备上
            // 的文件夹 / git 仓库地址），每项有名 + 一行说明；onAddProject 只作
            // 旧调用方的回退，默认走“打开文件夹”。
            onAddProject = { showOpenFolderEntry() },
            onOpenFolder = { showOpenFolderEntry() },
            onAssignHome = { project -> showAssignHomeSheet(project) },
            onOpenProject = { project -> openProject(project) },
            // 点选（2026-11-11，maintainer：点一下选、再点一下取消）：选中态按
            // 当前聊天项目画，点行切换绑定（选定即生效、取消即清除）。
            chatProjectId = { chatProjectBinding.projectId },
            onToggleSelectProject = { project -> toggleChatProject(project) },
            // 删项目（2026-11-11）：删的是当前选中项目时，选中态与
            // 聊天绑定一起清，不留指着已删项目的野绑定。
            onDeleteProject = { project ->
                if (chatProjectBinding.projectId == project.projectId) {
                    setChatProject(null)
                    note("已删除当前选中项目“${project.name}”，聊天绑定已清除。")
                }
            },
        )
        // 创建入口只留一个（Funk 2026-11-22 定）：页眉「新建项目」，
        // 点开走「打开文件夹」，与 iOS 一致；空态不再另放按钮。
        screenProjects.findViewById<View>(R.id.buttonNewProject)?.setOnClickListener {
            showOpenFolderEntry()
        }
        // 项目页页内 ☰（统一设计）：与顶栏 ☰ 同一个抽屉。
        screenProjects.findViewById<View>(R.id.buttonProjectsMenu)?.setOnClickListener {
            openDrawer()
        }
        // 照片走查批 C：右上角刷新钮已删（iOS 项目页没有），刷新走列表重画。
        screenProjects.findViewById<View>(R.id.buttonCodeBack).setOnClickListener {
            projectController.closeCode()
        }
        screenProjects.findViewById<View>(R.id.buttonAskAgent).setOnClickListener {
            projectController.askAgentAboutCurrentFile()
        }
    }

    // ------------------------------------------------------------------
    // Tasks (real turn state + existing controls)
    // ------------------------------------------------------------------

    private fun bindTasks() {
        taskScopeLocal = screenTasks.findViewById(R.id.taskScopeLocal)
        taskScopePlatform = screenTasks.findViewById(R.id.taskScopePlatform)
        taskFilterAll = screenTasks.findViewById(R.id.taskFilterAll)
        taskFilterQueue = screenTasks.findViewById(R.id.taskFilterQueue)
        taskFilterPending = screenTasks.findViewById(R.id.taskFilterPending)
        taskFilterHistory = screenTasks.findViewById(R.id.taskFilterHistory)
        currentStatusDot = screenTasks.findViewById(R.id.currentStatusDot)
        currentStatusText = screenTasks.findViewById(R.id.currentStatusText)
        currentStatusChip = screenTasks.findViewById(R.id.currentStatusChip)
        currentBrain = screenTasks.findViewById(R.id.currentBrain)
        currentStarted = screenTasks.findViewById(R.id.currentStarted)
        currentNote = screenTasks.findViewById(R.id.currentNote)
        buttonPause = screenTasks.findViewById(R.id.buttonPause)
        buttonStop = screenTasks.findViewById(R.id.buttonStop)
        buttonChangeGoal = screenTasks.findViewById(R.id.buttonChangeGoal)
        eventList = screenTasks.findViewById(R.id.eventList)
        taskList = screenTasks.findViewById(R.id.taskList)
        taskApprovalBanner = screenTasks.findViewById(R.id.taskApprovalBanner)
        approvalHistoryList = screenTasks.findViewById(R.id.approvalHistoryList)

        buttonPause.setOnClickListener { toast(chatViewModel.pause()); updateTaskStatus(chatViewModel.stateNow()) }
        buttonStop.setOnClickListener {
            // WhereverCode C1：停止二次确认——确认后才走原有停止逻辑。
            confirmStopDialog("停止执行？", "确定要停止当前正在执行的轮次吗？停止后本轮不会自动续跑。") {
                toast(chatViewModel.stop())
                updateTaskStatus(chatViewModel.stateNow())
            }
        }
        buttonChangeGoal.setOnClickListener {
            toast(chatViewModel.changeGoal())
            inConversation = true
            showEntry(DrawerController.ID_NEW_CONVERSATION)
            inputPrompt.requestFocus()
        }
        screenTasks.findViewById<View>(R.id.buttonEventRefresh).setOnClickListener { refreshEvents() }
        screenTasks.findViewById<View>(R.id.buttonTaskRefresh).setOnClickListener { refreshTasks() }
        screenTasks.findViewById<View>(R.id.buttonCreateTask).setOnClickListener { showCreateTaskDialog() }
        taskScopeLocal.setOnClickListener {
            taskCenterScope = TaskCenterScope.LOCAL
            updateTaskCenterSegments()
            refreshTasks()
        }
        taskScopePlatform.setOnClickListener {
            taskCenterScope = TaskCenterScope.PLATFORM
            updateTaskCenterSegments()
            refreshTasks()
        }
        mapOf(
            taskFilterAll to TaskCenterFilter.ALL,
            taskFilterQueue to TaskCenterFilter.QUEUE,
            taskFilterPending to TaskCenterFilter.PENDING_APPROVAL,
            taskFilterHistory to TaskCenterFilter.HISTORY,
        ).forEach { (view, filter) ->
            view.setOnClickListener {
                taskCenterFilter = filter
                updateTaskCenterSegments()
                refreshTasks()
            }
        }
        updateTaskCenterSegments()
        screenTasks.findViewById<TextView>(R.id.buttonTaskSessionDetails).setOnClickListener { button ->
            val details = screenTasks.findViewById<View>(R.id.taskSessionDetails)
            val expanded = details.visibility != View.VISIBLE
            details.visibility = if (expanded) View.VISIBLE else View.GONE
            (button as TextView).text = if (expanded) "当前会话与运行事件　收起 ⌃" else "当前会话与运行事件　展开 ›"
        }
    }

    /** 任务中心分段只改变展示口径，不改变底层任务状态或数据源。 */
    private fun updateTaskCenterSegments() {
        if (!::taskScopeLocal.isInitialized) return
        val local = taskCenterScope == TaskCenterScope.LOCAL
        taskScopeLocal.setBackgroundResource(if (local) R.drawable.bg_chip_accent else R.drawable.bg_chip)
        taskScopePlatform.setBackgroundResource(if (local) R.drawable.bg_chip else R.drawable.bg_chip_accent)
        taskScopeLocal.setTextColor(UiKit.color(this, if (local) R.color.accent else R.color.text_secondary))
        taskScopePlatform.setTextColor(UiKit.color(this, if (local) R.color.text_secondary else R.color.accent))
        val filters = listOf(taskFilterAll, taskFilterQueue, taskFilterPending, taskFilterHistory)
        val selected = listOf(TaskCenterFilter.ALL, TaskCenterFilter.QUEUE, TaskCenterFilter.PENDING_APPROVAL, TaskCenterFilter.HISTORY)
        filters.forEachIndexed { index, view ->
            view.setTextColor(UiKit.color(this, if (taskCenterFilter == selected[index]) R.color.accent else R.color.text_secondary))
        }
    }

    private fun updateTaskStatus(state: ChatUiState) {
        val last = state.turns.lastOrNull()
        val running = state.running
        val runningStatus = last?.status
        val (label, chip, colorRes) = when {
            running -> Triple("运行中", "本轮执行中", R.color.accent)
            runningStatus == TurnStatus.PAUSED -> Triple("已暂停", "无运行轮次", R.color.warning)
            runningStatus == TurnStatus.STOPPED -> Triple("已停止", "无运行轮次", R.color.danger)
            runningStatus == TurnStatus.GOAL_CHANGED -> Triple("已改目标", "无运行轮次", R.color.warning)
            runningStatus == TurnStatus.ERROR -> Triple("上一轮出错", "无运行轮次", R.color.danger)
            last != null -> Triple("空闲", "无运行轮次", R.color.success)
            else -> Triple("空闲", "无运行轮次", R.color.text_tertiary)
        }
        currentStatusText.text = label
        currentStatusDot.setTextColor(UiKit.color(this, colorRes))
        currentStatusChip.text = chip
        currentStatusChip.setBackgroundResource(if (running) R.drawable.bg_chip_accent else R.drawable.bg_chip)
        currentStatusChip.setTextColor(
            UiKit.color(this, if (running) R.color.accent else R.color.text_secondary),
        )
        // 聊天页总原则（maintainer 2026-11-11）：跟谁对话就显示谁的真实信息。
        // 任务页这行也一样：Agent 会话里 state.brainLabel 是 Agent 名，
        // 再写“大脑：”就是跟对话方对不上的信息，改按 selectedAgent 分辨。
        val currentAgent = if (::chatViewModel.isInitialized) chatViewModel.selectedAgent else null
        currentBrain.text = if (currentAgent != null) {
            "对话方：" + currentAgent.displayName
        } else {
            "大脑：" + state.brainLabel.ifBlank { brainShortLabel() }
        }
        currentStarted.text = if (state.startedAtMillis != null) {
            "开始时间：${UiKit.timeLabel(state.startedAtMillis)}"
        } else {
            "开始时间：—"
        }
        currentNote.text = when {
            running -> "暂停/停止/改目标都在引擎安全检查点生效；不会自动续跑旧轮次。"
            last?.notes?.isNotEmpty() == true -> last.notes.last()
            last?.error != null -> last.error
            else -> "没有正在执行的轮次。发送一条消息后，这里会显示真实状态。"
        }
        buttonPause.isEnabled = running
        buttonStop.isEnabled = running
        buttonChangeGoal.isEnabled = running
        listOf(buttonPause, buttonStop, buttonChangeGoal).forEach {
            it.alpha = if (running) 1f else 0.45f
        }
        updateChatControls(state)
        pokeApprovalTicker()
    }

    /** 阶段 3（U4）：聊天页内控制行——运行中显暂停/停止/改目标/控制台，
     * 已暂停显继续/改目标/控制台，空闲隐藏。 */
    private fun updateChatControls(state: ChatUiState) {
        if (!::chatControls.isInitialized) return
        val running = state.running
        val paused = !running && chatViewModel.hasPausedTurn()
        chatControls.visibility = if (running || paused) View.VISIBLE else View.GONE
        buttonChatPause.visibility = if (running) View.VISIBLE else View.GONE
        buttonChatStop.visibility = if (running) View.VISIBLE else View.GONE
        buttonChatResume.visibility = if (paused) View.VISIBLE else View.GONE
        // WhereverCode C2-3-R1：改目标/控制台在行可见时常显（运行中与已暂停都可点）。
        if (::buttonChatChangeGoal.isInitialized) {
            buttonChatChangeGoal.visibility = if (running || paused) View.VISIBLE else View.GONE
        }
        if (::buttonChatConsole.isInitialized) {
            buttonChatConsole.visibility = if (running || paused) View.VISIBLE else View.GONE
        }
    }

    /**
     * 阶段 1（U3）：任务列表自动刷新。聊天状态每次 publish 都到这里，
     * 但 Room 读 + 卡片重建只在任务可见状态变化时做：运行开关、轮次数、
     * 末轮状态、工具调用数/运行中数。分派任务的状态变化走
     * taskRunner.onTasksChanged -> refreshTasks()。
     */
    private fun maybeRefreshTasks(state: ChatUiState) {
        val last = state.turns.lastOrNull()
        val sig = listOf(
            state.running,
            state.turns.size,
            last?.status,
            last?.toolCalls?.size,
            last?.toolCalls?.count { it.status == ToolCallStatus.RUNNING },
        ).joinToString("|")
        if (sig == lastTaskRefreshSig) return
        lastTaskRefreshSig = sig
        refreshTasks()
    }

    private fun refreshEvents() {
        val components = brainComponents
        if (components == null) {
            eventList.removeAllViews()
            eventList.addView(hint("大脑加载中，事件日志暂不可读。"))
            return
        }
        Thread {
            val entries = components.eventLog.entries(null).takeLast(40).reversed()
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                eventList.removeAllViews()
                if (entries.isEmpty()) {
                    eventList.addView(hint("暂无运行事件。"))
                    return@runOnUiThread
                }
                // 2026-11-11（事件密度）：按会话 + 10 分钟簇分组折叠，
                // 默认只展最新 3 组；无实质内容事件不单独占行，只计数。
                // 展开状态记在字段里，刷新后不丢。
                val groups = EventLogGrouping.groupEvents(entries)
                EventGroupViews.render(
                    context = this,
                    container = eventList,
                    groups = groups,
                    expandedKeys = expandedEventGroupKeys,
                    showAll = showAllEventGroups,
                    onStateChanged = { refreshEvents() },
                    onToggleShowAll = {
                        if (showAllEventGroups) {
                            showAllEventGroups = false
                            expandedEventGroupKeys.clear()
                        } else {
                            showAllEventGroups = true
                        }
                        refreshEvents()
                    },
                )
            }
        }.start()
    }

    private fun parsePlatformTasks(payload: org.json.JSONObject): List<PlatformTaskSummary> {
        val raw = payload.optJSONArray("tasks") ?: return emptyList()
        return (0 until raw.length()).mapNotNull { index ->
            raw.optJSONObject(index)?.let(PlatformTaskSummary::from)
        }
    }

    /** 平台任务与本地任务共用当前页；详情仍从 WhereverCode 读取，不复制到本地 TaskStore。 */
    private fun platformTaskCard(task: PlatformTaskSummary): View {
        val card = UiKit.vertical(this).apply {
            setBackgroundResource(R.drawable.bg_card)
            setPadding(dp(14), dp(12), dp(14), dp(12))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(8) }
            setOnClickListener {
                PlatformTasksDialog(this@MainActivity, supervisionPlatformTasksTransport()).showTask(task.id)
            }
        }
        val top = UiKit.horizontal(this)
        top.addView(
            UiKit.text(this, task.displayTitle, 13f, R.color.text_primary, bold = true),
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f),
        )
        top.addView(stateChip(task.status.ifBlank { "unknown" }))
        card.addView(top)
        // approved 待合始终可见（未超 24h 也标），超 24h 叠陈旧；与 iOS 同口径。
        TaskCenterFilter.staleLabel(task.status, task.updatedAtEpochSeconds, System.currentTimeMillis() / 1000)
            ?.let { label ->
                card.addView(UiKit.text(this, label, 11f, R.color.warning).apply {
                    setPadding(0, dp(4), 0, 0)
                })
            }
        card.addView(UiKit.text(this, task.id, 10f, R.color.text_tertiary, mono = true))
        if (task.goal.isNotBlank()) {
            card.addView(UiKit.text(this, task.goal.take(180), 11f, R.color.text_secondary).apply {
                setPadding(0, dp(6), 0, 0)
            })
        }
        card.addView(UiKit.text(this, "平台任务 · 点击查看详情与 diff", 10f, R.color.accent).apply {
            setPadding(0, dp(8), 0, 0)
        })
        return card
    }

    private fun refreshTasks() {
        val components = brainComponents
        val platformScope = taskCenterScope == TaskCenterScope.PLATFORM
        if (components == null && !platformScope) {
            taskList.removeAllViews()
            taskList.addView(hint("大脑加载中，持久任务库暂不可读。"))
            return
        }
        Thread {
            if (platformScope) {
                val platformResult = runCatching {
                    val mine = parsePlatformTasks(supervisionPlatformTasksTransport().callTool("list_my_tasks", org.json.JSONObject()))
                    val q = collectQueuedPages { off -> parsePlatformTasks(supervisionPlatformTasksTransport().callTool("list_tasks", org.json.JSONObject().put("state", "queued").put("limit", 50).put("offset", off))) }
                    Pair((mine + q.first).distinctBy { it.id }, q.second)
                }
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    taskList.removeAllViews()
                    platformResult.onSuccess { (tasks, queuedComplete) ->
                        if (!queuedComplete) taskList.addView(hint("排队任务加载不完整，以下列表可能缺排队单，点刷新重试。"))
                        val shown = tasks.filter { taskCenterFilter.matchesPlatform(it.status) }
                        // 陈旧单不沉底：队列/待审批最旧优先（无时间戳排后），历史最新优先；与 iOS 同口径。
                        val filtered = if (taskCenterFilter == TaskCenterFilter.HISTORY) {
                            shown.sortedByDescending { it.sortAtEpochSeconds }
                        } else {
                            shown.sortedBy { if (it.sortAtEpochSeconds > 0) it.sortAtEpochSeconds else Long.MAX_VALUE }
                        }
                        if (filtered.isEmpty()) {
                            taskList.addView(hint(if (tasks.isEmpty()) "当前没有分配给你的平台任务。" else "当前筛选下暂无平台任务。"))
                        } else {
                            filtered.forEach { task -> taskList.addView(platformTaskCard(task)) }
                        }
                    }.onFailure { error ->
                        taskList.addView(hint("读取平台任务失败：${error.message ?: "请检查平台连接后重试。"}"))
                    }
                }
                return@Thread
            }
            val localTasks = try {
                components!!.taskStore.listTasks(null, null)
            } catch (e: Exception) {
                null
            }
            val filteredTasks = localTasks?.filter { taskCenterFilter.matchesLocal(it.state) }
            // a-3 交付卡：后台线程一次读齐各任务的交付卡与步骤（与
            // refreshResults 的双循环同一模式，不得放主线程）。
            val deliveries = mutableMapOf<String, Pair<DeliveryCard?, List<TaskStep>>>()
            filteredTasks?.forEach { task ->
                val card = try {
                    components!!.deliveryStore.cardFor(task.taskId)
                } catch (_: Exception) {
                    null
                }
                val steps = try {
                    components!!.taskStepStore.listSteps(task.taskId)
                } catch (_: Exception) {
                    emptyList()
                }
                deliveries[task.taskId] = card to steps
            }
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                taskList.removeAllViews()
                if (localTasks == null) {
                    taskList.addView(hint("读取持久任务库失败；详见运行事件/日志。"))
                    return@runOnUiThread
                }
                if (filteredTasks.isNullOrEmpty()) {
                    taskList.addView(
                        hint(
                            if (localTasks.isEmpty()) "暂时没有任务。对话任务与分派任务会在有记录时显示在这里。"
                            else "当前筛选下暂无任务。",
                        ),
                    )
                    return@runOnUiThread
                }
                // 2026-11-11（两行归并）：派发轮次行与执行任务行是同一
                // 逻辑任务，只占主行一张卡；轮次与重试挂在主行下方作
                // 附属行，点进对应详情。组按主行 updatedAt 倒序，与
                // 原列表排序一致。
                TaskLibraryGrouping.groupLibraryTasks(filteredTasks).forEach { group ->
                    val delivery = deliveries[group.primary.taskId]
                    taskList.addView(
                        taskCard(group.primary, delivery?.first, delivery?.second ?: emptyList()),
                    )
                    group.dispatchTurn?.let { turn ->
                        taskList.addView(
                            taskGroupSubRow(
                                "由聊天轮次派发 · ${turn.title.take(30)} · " +
                                    "${taskStateLabel(turn.state)} · ${UiKit.shortTime(turn.updatedAt)}",
                                turn.taskId,
                            ),
                        )
                    }
                    group.retries.forEach { retry ->
                        taskList.addView(
                            taskGroupSubRow(
                                "重试 · ${taskStateLabel(retry.state)} · ${UiKit.shortTime(retry.updatedAt)}",
                                retry.taskId,
                            ),
                        )
                    }
                }
            }
        }.start()
    }

    /**
     * WhereverCode C2（批 3，第 2 步）：成果聚合。仿 [refreshTasks] 的双循环：
     * 后台线程 `listTasks(null, null)` → 逐任务 `listSteps(taskId)` →
     * [ResultsAggregation.aggregate] 算汇总与分组 → 回主线程渲染。
     * 双循环在后台线程做，不得放主线程（勘查 R3-1）；回主线程后
     * 若用户已切走（`currentEntry` 不再是成果入口）则不往已隐藏的屏写视图。
     */
    private fun refreshResults() {
        val components = brainComponents
        if (components == null) {
            resultsController.renderLoading()
            return
        }
        Thread {
            val tasks = try {
                components.taskStore.listTasks(null, null)
            } catch (e: Exception) {
                null
            }
            val stepsByTask = mutableMapOf<String, List<TaskStep>>()
            tasks?.forEach { task ->
                stepsByTask[task.taskId] = try {
                    components!!.taskStepStore.listSteps(task.taskId)
                } catch (e: Exception) {
                    emptyList()
                }
            }
            val summary = tasks?.let { ResultsAggregation.aggregate(it, stepsByTask) }
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                if (currentEntry != DrawerController.ID_RESULTS) return@runOnUiThread
                if (summary == null) {
                    resultsController.renderError()
                    return@runOnUiThread
                }
                resultsController.render(summary)
            }
        }.start()
    }

    /**
     * WhereverCode 控制台刷新（2026-11-11）：仿 [refreshResults] 的后台组装模式。
     * 后台线程一次读全：任务库、逐任务步骤、全局事件流（最新 40 条）、
     * 待审批 + 审批历史、远程设备 + 配对记录、Agent 库 → [ConsoleSnapshot.build]
     * 拼快照 → 回主线程渲染。回主线程后若用户已切走（`currentEntry`
     * 不再是控制台）则不往已隐藏的屏写视图。内容不变（签名相同）不重建，
     * 避免 5 秒自动刷新打断正在读控制台的用户；待审批倒计时按 5 秒取整
     * 进签名，有待审批时每轮都刷新，倒计时不 stale。
     * 渲染后消费抽屉深链带入的 [consoleSection]（待审批/运行日志定位）。
     */
    private fun refreshConsole() {
        val components = brainComponents
        if (components == null) {
            if (::consoleController.isInitialized) consoleController.renderLoading()
            return
        }
        if (consoleRefreshRunning) return
        consoleRefreshRunning = true
        fetchConsolePlatformSummaryIfStale()
        Thread {
            val tasks = try {
                components.taskStore.listTasks(null, null)
            } catch (e: Exception) {
                null
            }
            val stepsByTask = mutableMapOf<String, List<TaskStep>>()
            tasks?.forEach { task ->
                stepsByTask[task.taskId] = try {
                    components!!.taskStepStore.listSteps(task.taskId)
                } catch (e: Exception) {
                    emptyList()
                }
            }
            val events = try {
                components.eventLog.entries(null).takeLast(40).reversed()
            } catch (e: Exception) {
                emptyList()
            }
            // P0：任务事件审计轨迹（Room，重启仍在；与上面内存里的
            // 大脑轮次 feed 分开读，分开渲染）。
            val taskEvents = try {
                components.taskEventStore.recentEvents(40)
            } catch (e: Exception) {
                emptyList()
            }
            val pending = try {
                toolApprovalGate.pendingApproval()
            } catch (e: Exception) {
                null
            }
            val history = try {
                toolApprovalGate.approvalHistory()
            } catch (e: Exception) {
                emptyList()
            }
            val devices = try {
                remoteDeviceStore.listDevices()
            } catch (e: Exception) {
                emptyList()
            }
            val pairingRecords = try {
                pairingStore.all()
            } catch (e: Exception) {
                emptyList()
            }
            val pairedIds = pairingRecords.map { it.deviceId }.toSet()
            val agents = try {
                agentStore.listAgents()
            } catch (e: Exception) {
                emptyList()
            }
            val snapshot = tasks?.let {
                ConsoleSnapshot.build(
                    tasks = it,
                    stepsByTask = stepsByTask,
                    events = events,
                    pendingApproval = pending,
                    approvalHistory = history,
                    devices = devices,
                    pairedDeviceIds = pairedIds,
                    agents = agents,
                    generatedAtEpochSeconds = System.currentTimeMillis() / 1000,
                    taskEvents = taskEvents,
                    // 控制台设备数与设备页同一份合并清单（同 deviceId
                    // 只算一次，只有配对记录的也算一台）。
                    pairings = pairingRecords,
                    mcpTokenConfigured = platformCredentialStore.loadPlatformToken() != null,
                    // 270：监督角标/总览与监督详情同一平台汇总，未拉到为 null 显示「—」。
                    platformSummary = consolePlatformSummary,
                )
            }
            runOnUiThread {
                consoleRefreshRunning = false
                if (isFinishing || isDestroyed) return@runOnUiThread
                if (currentEntry != DrawerController.ID_CONSOLE) return@runOnUiThread
                if (snapshot == null) {
                    consoleController.renderError()
                    return@runOnUiThread
                }
                val sig = consoleSig(snapshot)
                if (sig == lastConsoleSig) return@runOnUiThread
                lastConsoleSig = sig
                consoleController.render(snapshot)
                consoleSection?.let { section ->
                    consoleSection = null
                    consoleController.scrollToSection(section)
                }
            }
        }.start()
    }

    /**
     * WhereverCode MCP / 插件刷新（2026-11-11）：仿 [refreshConsole] 的后台组装模式。
     * 后台线程读注册表快照（MCP 服务器 + 插件 + 七类计数）→ 回主线程渲染。
     * 大脑未建好时只显示加载态，不伪造空列表。
     */
    /** An inert manifest catalogue: importing metadata cannot enable tools or grant permissions. */
    private fun showExtensionManifests() {
        val prefs = getSharedPreferences("extension-manifests-v1", MODE_PRIVATE)
        val rows = prefs.all.values.mapNotNull { raw ->
            try { wherevercode.agent.core.extension.ExtensionManifest.parse(raw as String) }
            catch (_: Exception) { null }
        }
        AlertDialog.Builder(this)
            .setTitle("扩展清单 v1（${rows.size}）")
            .setMessage(rows.joinToString("\n\n") {
                "${it.name} · ${it.kind} · ${it.version}\n声明权限：${it.permissions.joinToString().ifBlank { "无" }}\n仅元数据，未安装、未授权、未执行"
            }.ifBlank { "暂无清单。支持 Agent / Model / Harness / MCP / Skills / Automation / Network / Device / UI Extension。" })
            .setPositiveButton("导入 JSON") { _, _ -> importExtensionManifest() }
            .setNegativeButton("关闭", null).show()
    }

    private fun importExtensionManifest() {
        val input = EditText(this).apply {
            minLines = 6
            hint = "{\"schemaVersion\":1,\"id\":\"example\",\"kind\":\"agent\",\"name\":\"示例\",\"version\":\"1.0.0\",\"permissions\":[]}"
        }
        val dialog = AlertDialog.Builder(this).setTitle("导入扩展清单")
            .setMessage("仅保存能力与权限声明；凭据与连接配置请使用现有设置。不会安装或启用扩展。")
            .setView(input).setPositiveButton("预览", null).setNegativeButton("取消", null).create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                try {
                    val manifest = wherevercode.agent.core.extension.ExtensionManifest.parse(input.text.toString())
                    AlertDialog.Builder(this).setTitle("保存 ${manifest.name}？")
                        .setMessage("类型：${manifest.kind}\n版本：${manifest.version}\n声明权限：${manifest.permissions.joinToString().ifBlank { "无" }}\n保存不授予这些权限。")
                        .setPositiveButton("保存清单") { _, _ ->
                            val prefs = getSharedPreferences("extension-manifests-v1", MODE_PRIVATE)
                            val key = "${manifest.kind}:${manifest.id}"
                            if (prefs.contains(key)) toast("同类型同 id 的清单已存在，未覆盖。")
                            else {
                                prefs.edit().putString(key, manifest.toJson().toString()).apply()
                                toast("清单已保存，扩展尚未启用。")
                                dialog.dismiss()
                            }
                        }.setNegativeButton("取消", null).show()
                } catch (e: Exception) { input.error = e.message ?: "清单无效" }
            }
        }
        dialog.show()
    }

    private fun refreshMcpPlugins() {
        val components = brainComponents
        if (components == null) {
            if (::mcpPluginController.isInitialized) mcpPluginController.renderLoading()
            return
        }
        if (mcpPluginsRefreshRunning) return
        mcpPluginsRefreshRunning = true
        Thread {
            val state = buildMcpPluginsState(components)
            runOnUiThread {
                mcpPluginsRefreshRunning = false
                if (isFinishing || isDestroyed) return@runOnUiThread
                if (currentEntry != DrawerController.ID_MCP_PLUGINS) return@runOnUiThread
                mcpPluginController.render(state)
            }
        }.start()
    }

    /** 从大脑组件拼 MCP/插件屏的状态（纯读注册表与管理器快照，不连网、不拉进程）。 */
    private fun buildMcpPluginsState(
        components: BrainBootstrap.BrainComponents,
    ): McpPluginScreenController.McpPluginScreenState {
        val registry = components.extensionRegistry
        val servers = components.mcpServerManager.servers().map { view ->
            val entry = view.entry
            val status = view.status
            val transportLabel = when (entry.extra["transport"]) {
                "http" -> "HTTP · ${entry.extra["url"].orEmpty()}"
                "sse" -> "SSE · ${entry.extra["url"].orEmpty()}"
                else -> "stdio · ${entry.extra["command"].orEmpty()}"
            }
            val statusText = when {
                !entry.enabled -> "未启用"
                status.state == McpServerState.CONNECTED -> "已连接 · ${status.toolCount} 个工具"
                status.state == McpServerState.FAILED -> "连接失败：${status.lastError ?: "未知错误"}"
                else -> "未连接"
            }
            McpPluginScreenController.McpServerRow(
                id = entry.id,
                displayName = entry.displayName,
                transportLabel = transportLabel,
                toolCount = if (status.state == McpServerState.CONNECTED) status.toolCount else null,
                statusText = statusText,
                enabled = entry.enabled,
                detail = entry.note.orEmpty(),
            )
        }
        val codePlugins = components.pluginRegistry.all().map { plugin ->
            val row = registry.get(ExtensionKind.PLUGIN, plugin.id)
            McpPluginScreenController.PluginRow(
                id = plugin.id,
                displayName = plugin.displayName,
                version = plugin.version,
                toolNames = plugin.tools.map { it.name },
                enabled = row?.enabled != false,
                detail = row?.note.orEmpty(),
            )
        }
        // 只在注册表里、不在代码插件里的行（如 Hand 的 healthcheck）也列出来：
        // 无本地工具，只读展示，不提供假操作。
        val codePluginIds = codePlugins.map { it.id }.toSet()
        val registryOnlyPlugins = registry.all(ExtensionKind.PLUGIN)
            .filter { it.id !in codePluginIds }
            .map { entry ->
                McpPluginScreenController.PluginRow(
                    id = entry.id,
                    displayName = entry.displayName,
                    version = entry.version,
                    toolNames = emptyList(),
                    enabled = entry.enabled,
                    detail = listOf(entry.implementation, entry.note.orEmpty())
                        .filter { it.isNotEmpty() }.joinToString("；"),
                )
            }
        val platformHost = resolvedPlatformHost()
        val platformBaseUrl = if (PlatformAgent.isLanAddress(platformHost)) {
            "http://$platformHost"
        } else {
            "https://$platformHost"
        }
        return McpPluginScreenController.McpPluginScreenState(
            servers = servers,
            plugins = codePlugins + registryOnlyPlugins,
            platform = McpPluginScreenController.PlatformState(
                baseUrl = platformBaseUrl,
                hasToken = platformCredentialStore.loadPlatformToken() != null,
                connected = platformHost.isNotBlank() &&
                    PlatformAgent.platformHostIssue(platformHost) == null,
                tools = mcpPlatformTools,
                probing = mcpPlatformProbing,
                error = mcpPlatformError,
                callTool = mcpPlatformCallTool,
                callSuccess = mcpPlatformCallSuccess,
                callResult = mcpPlatformCallResult,
                calling = mcpPlatformCalling,
            ),
            kindCounts = registry.countsByKind().mapKeys { it.key.id },
        )
    }

    /** MCP 屏平台节用的传输：App 平台凭证现取现用，端点随当前平台地址。 */
    private fun mcpPlatformTransport() = PlatformChannelMcpTransport(
        tokenProvider = { platformCredentialStore.loadPlatformToken() },
        endpoint = PlatformAgent.mcpEndpoint(resolvedPlatformHost()),
    )

    /** Match the supervisor's remote-or-local platform transport for WhereverCode task deep links. */
    private fun supervisionPlatformTasksTransport(): PlatformChannelMcpTransport {
        val savedToken = platformCredentialStore.loadPlatformToken()?.takeIf { it.isNotBlank() }
        val configuredHost = resolvedPlatformHost()
        val useLocal = savedToken == null || wherevercode.agent.core.platform.LocalPlatform.isLocalHost(configuredHost)
        if (useLocal) wherevercode.agent.core.platform.LocalPlatform.install(applicationContext)
        val host = if (useLocal) wherevercode.agent.core.platform.LocalPlatform.LOCAL_HOST else configuredHost
        val tokenProvider: () -> String? = if (useLocal) {
            { wherevercode.agent.core.platform.LocalPlatform.LOCAL_TOKEN }
        } else {
            { platformCredentialStore.loadPlatformToken() }
        }
        return PlatformChannelMcpTransport(
            tokenProvider = tokenProvider,
            endpoint = PlatformAgent.mcpEndpoint(host),
        )
    }

    /** 保存平台 Token 后立即探测一次工具列表（与 iOS 同行为）。 */
    private fun saveMcpPlatformToken(token: String) {
        Thread {
            try {
                platformCredentialStore.savePlatformToken(token)
                mcpPlatformError = null
            } catch (e: Exception) {
                mcpPlatformError = "保存 Token 失败：${(e.message ?: "未知错误").take(160)}"
            }
            runOnUiThread { refreshMcpPlugins() }
            probeMcpPlatformTools()
        }.start()
    }

    /** 清除平台凭证：探测/调用的会话内结果一并清掉，不留假状态。 */
    private fun clearMcpPlatformToken() {
        Thread {
            platformCredentialStore.clearPlatformToken()
            mcpPlatformTools = null
            mcpPlatformError = null
            mcpPlatformCallTool = null
            mcpPlatformCallSuccess = null
            mcpPlatformCallResult = null
            runOnUiThread { refreshMcpPlugins() }
        }.start()
    }

    /** 远端 MCP 工具实时探测（tools/list 真拉；失败如实写错误行）。 */
    private fun probeMcpPlatformTools() {
        if (mcpPlatformProbing) return
        mcpPlatformProbing = true
        runOnUiThread { refreshMcpPlugins() }
        Thread {
            try {
                mcpPlatformTools = mcpPlatformTransport().listTools()
                mcpPlatformError = null
            } catch (e: Exception) {
                mcpPlatformError = (e.message ?: "探测失败").take(300)
            }
            mcpPlatformProbing = false
            runOnUiThread { refreshMcpPlugins() }
        }.start()
    }

    /** 真实 tools/call 验证：回执原文（截断）展示，成功才点亮「已实际执行」。 */
    private fun callMcpPlatformTool(tool: String) {
        if (mcpPlatformCalling) return
        mcpPlatformCalling = true
        mcpPlatformCallTool = tool
        runOnUiThread { refreshMcpPlugins() }
        Thread {
            try {
                val args = if (tool == "issue_agent_token") {
                    org.json.JSONObject().apply {
                        put("agent_id", "chatgpt")
                        put("name", "App 生成")
                    }
                } else {
                    org.json.JSONObject()
                }
                val result = mcpPlatformTransport().callTool(tool, args)
                mcpPlatformCallSuccess = true
                mcpPlatformCallResult = result.toString(2).take(2000)
            } catch (e: Exception) {
                mcpPlatformCallSuccess = false
                mcpPlatformCallResult = "调用错误：${(e.message ?: "未知错误").take(300)}"
            }
            mcpPlatformCalling = false
            runOnUiThread { refreshMcpPlugins() }
        }.start()
    }

    // ── 公开 MCP「已连接应用」（机主确认面） ─────────────────────────

    /** owner API 客户端：地址与凭证走现有平台连接配置，不让用户再填。 */
    private fun publicMcpOwnerClient() = PublicMcpOwnerClient(
        baseUrlProvider = {
            val host = resolvedPlatformHost()
            if (PlatformAgent.isLanAddress(host)) "http://$host" else "https://$host"
        },
        tokenProvider = { platformCredentialStore.loadPlatformToken() },
    )

    private fun openConnectedApps(fromConsole: Boolean = false) {
        connectedAppsReturnToConsole = fromConsole
        screenMcpPlugins.visibility = View.GONE
        if (fromConsole && ::screenConsole.isInitialized) {
            screenConsole.visibility = View.GONE
        }
        connectedAppsController.root.visibility = View.VISIBLE
        refreshConnectedApps()
    }

    private fun closeConnectedApps() {
        connectedAppsController.root.visibility = View.GONE
        if (connectedAppsReturnToConsole && ::screenConsole.isInitialized) {
            connectedAppsReturnToConsole = false
            screenConsole.visibility = View.VISIBLE
            refreshConsole()
        } else {
            connectedAppsReturnToConsole = false
            screenMcpPlugins.visibility = View.VISIBLE
            refreshMcpPlugins()
        }
    }

    private fun renderConnectedApps() {
        if (::connectedAppsController.isInitialized) {
            connectedAppsController.render(connectedAppsState)
        }
    }

    /** 拉待确认 + 已连接两份列表；失败如实显示服务端错误，保留旧列表。 */
    private fun refreshConnectedApps(notice: String? = null) {
        connectedAppsState = connectedAppsState.copy(loading = true, error = null)
        renderConnectedApps()
        Thread {
            try {
                val client = publicMcpOwnerClient()
                val pending = client.pendingRequests()
                val authorizations = client.authorizations()
                val pairingExpiry = runCatching { client.pairingWindowExpiry() }
                    .getOrDefault(0L)
                connectedAppsState = connectedAppsState.copy(
                    loading = false,
                    error = null,
                    notice = notice,
                    pending = pending,
                    authorizations = authorizations,
                    pairingExpiresAtEpochSec =
                        pairingExpiry.takeIf { it > System.currentTimeMillis() / 1000 },
                    busyAction = null,
                )
            } catch (e: Exception) {
                connectedAppsState = connectedAppsState.copy(
                    loading = false,
                    error = (e.message ?: "加载失败").take(300),
                    busyAction = null,
                )
            }
            runOnUiThread { renderConnectedApps() }
        }.start()
    }

    private fun runConnectedAppsAction(
        action: String,
        notice: String,
        block: (PublicMcpOwnerClient) -> Unit,
    ) {
        if (connectedAppsState.busyAction != null) return
        connectedAppsState = connectedAppsState.copy(
            busyAction = action,
            error = null,
            notice = null,
        )
        renderConnectedApps()
        Thread {
            try {
                block(publicMcpOwnerClient())
                runOnUiThread { refreshConnectedApps(notice = notice) }
            } catch (e: Exception) {
                connectedAppsState = connectedAppsState.copy(
                    busyAction = null,
                    error = (e.message ?: "操作失败").take(300),
                )
                runOnUiThread { renderConnectedApps() }
            }
        }.start()
    }

    private fun openPublicMcpPairingWindow() {
        if (connectedAppsState.busyAction != null) return
        connectedAppsState = connectedAppsState.copy(
            busyAction = ConnectedAppsScreenController.ACTION_PAIRING,
            error = null,
            notice = null,
        )
        renderConnectedApps()
        Thread {
            try {
                val expires = publicMcpOwnerClient().openPairingWindow()
                connectedAppsState = connectedAppsState.copy(
                    busyAction = null,
                    pairingExpiresAtEpochSec = expires,
                    notice = "配对窗口已开启，请在外部应用的授权页核对匹配码后批准。",
                )
            } catch (e: Exception) {
                connectedAppsState = connectedAppsState.copy(
                    busyAction = null,
                    error = (e.message ?: "开启配对窗口失败").take(300),
                )
            }
            runOnUiThread { renderConnectedApps() }
        }.start()
    }

    private fun approveConnectedApp(id: String, code: String, grantMessages: Boolean) {
        if (code.isBlank()) {
            connectedAppsState = connectedAppsState.copy(
                error = "请先输入网页上的一次性匹配码。",
            )
            renderConnectedApps()
            return
        }
        runConnectedAppsAction("approve:$id", "已批准连接。") { client ->
            client.approve(id, code, grantMessages)
        }
    }

    private fun denyConnectedApp(id: String) {
        runConnectedAppsAction("deny:$id", "已拒绝该请求。") { client ->
            client.deny(id)
        }
    }

    private fun revokeConnectedApp(id: String) {
        runConnectedAppsAction("revoke:$id", "已撤销，该应用立即失去访问权限。") { client ->
            client.revoke(id)
        }
    }

    private fun cleanupConnectedApps() {
        runConnectedAppsAction("cleanup", "已清理撤销记录。") { client ->
            client.cleanupAuthorizations()
        }
    }

    /** MCP 服务器启用开关：停用即断开；写注册表，后台做完刷新本屏。 */
    private fun toggleMcpServer(serverId: String, enabled: Boolean) {
        Thread {
            val components = brainComponents ?: return@Thread
            runBlocking { components.mcpServerManager.setEnabled(serverId, enabled) }
            runOnUiThread { refreshMcpPlugins() }
        }.start()
    }

    /** 插件启用开关：写注册表；大脑下一轮即按新开关列工具。 */
    private fun togglePlugin(pluginId: String, enabled: Boolean) {
        Thread {
            val components = brainComponents ?: return@Thread
            components.extensionRegistry.setEnabled(ExtensionKind.PLUGIN, pluginId, enabled)
            runOnUiThread { refreshMcpPlugins() }
        }.start()
    }

    /** 连接一台 MCP 服务器：真实走 initialize → tools/list；结果回主线程刷新并提示。 */
    private fun connectMcpServer(serverId: String) {
        Thread {
            val components = brainComponents ?: return@Thread
            val status = runBlocking { components.mcpServerManager.connect(serverId) }
            runOnUiThread {
                when (status.state) {
                    McpServerState.CONNECTED ->
                        toast("已连接 $serverId：${status.toolCount} 个工具可用")
                    McpServerState.FAILED ->
                        toast("连接失败：${status.lastError ?: "未知错误"}")
                    McpServerState.UNKNOWN -> toast("未连接：$serverId")
                }
                refreshMcpPlugins()
            }
        }.start()
    }

    /** 编辑一台 MCP 服务器：按注册表行拼表单，打开编辑对话框。 */
    private fun editMcpServer(serverId: String) {
        val components = brainComponents ?: return
        val entry = components.extensionRegistry.get(ExtensionKind.MCP, serverId) ?: run {
            toast("注册表里没有这个 MCP 服务器：$serverId")
            return
        }
        val headers = entry.extra["headersJson"]?.let { json ->
            try {
                val obj = org.json.JSONObject(json)
                val map = LinkedHashMap<String, String>()
                val keys = obj.keys()
                while (keys.hasNext()) {
                    val key = keys.next()
                    map[key] = obj.optString(key, "")
                }
                map
            } catch (_: Exception) {
                emptyMap<String, String>()
            }
        } ?: emptyMap()
        mcpPluginController.showServerForm(
            McpPluginScreenController.McpServerFormData(
                name = entry.id,
                transport = entry.extra["transport"] ?: "stdio",
                url = entry.extra["url"].orEmpty(),
                command = entry.extra["command"].orEmpty(),
                headers = headers,
                oauth = entry.extra["oauth"] == "true",
                oauthClientId = entry.extra["oauthClientId"].orEmpty(),
                oauthScopes = entry.extra["oauthScopes"].orEmpty(),
            ),
        )
    }

    /** 保存 MCP 服务器表单：添加（existingId 为空）或编辑（覆盖配置，开关保留）。 */
    private fun saveMcpServer(form: McpPluginScreenController.McpServerFormData, existingId: String?) {
        Thread {
            val components = brainComponents ?: return@Thread
            val registry = components.extensionRegistry
            val extra = mutableMapOf<String, String>()
            when (form.transport) {
                "http", "sse" -> {
                    extra["transport"] = form.transport
                    extra["url"] = form.url
                    if (form.headers.isNotEmpty()) {
                        extra["headersJson"] = org.json.JSONObject(form.headers).toString()
                    }
                    if (form.oauth) {
                        extra["oauth"] = "true"
                        if (form.oauthClientId.isNotBlank()) extra["oauthClientId"] = form.oauthClientId
                        if (form.oauthScopes.isNotBlank()) extra["oauthScopes"] = form.oauthScopes
                    }
                }
                else -> {
                    extra["transport"] = "stdio"
                    extra["command"] = form.command
                }
            }
            // 后台写注册表，主线程只提示 + 刷新（toast 必须在主线程）。
            val (saved, message) = if (existingId == null) {
                if (registry.get(ExtensionKind.MCP, form.name) != null) {
                    false to "已有同名 MCP 服务器：${form.name}"
                } else {
                    registry.register(
                        ExtensionEntry(
                            id = form.name,
                            kind = ExtensionKind.MCP,
                            displayName = form.name,
                            source = "user",
                            enabled = true,
                            extra = extra,
                        ),
                    )
                    true to "已添加 MCP 服务器：${form.name}"
                }
            } else {
                val existing = registry.get(ExtensionKind.MCP, existingId)
                if (existing == null) {
                    false to "注册表里没有这个 MCP 服务器：$existingId"
                } else {
                    registry.update(
                        ExtensionEntry(
                            id = existingId,
                            kind = ExtensionKind.MCP,
                            displayName = existing.displayName,
                            source = "user",
                            enabled = existing.enabled,
                            extra = extra,
                        ),
                    )
                    true to "已保存 MCP 服务器：$existingId"
                }
            }
            runOnUiThread {
                toast(message)
                if (saved) refreshMcpPlugins()
            }
        }.start()
    }

    /**
     * 删除一台 MCP 服务器：先断开（停重连），再删注册表行（内置行删不掉），
     * 删成功后同步删它在密钥库里的凭据（C-2，2026-12-01 补回 R3）。
     *
     * 顺序取舍：先删配置、后删凭据，且只在配置真删掉时才删凭据——
     * 反过来先删凭据的话，配置删除失败（内置行）会留下一台没凭据的
     * 服务器，比残留凭据更糟。凭据删除失败不回滚配置删除（用户删
     * 服务器的意图已达成），但不静默：失败数经 toast 告诉用户，
     * 失败的引用名记在 McpSecretSealer.lastDeleteFailures（只有名字）。
     * 条目必须在删行之前捕获——删行后注册表里就推不出它有哪些凭据了。
     */
    private fun deleteMcpServer(serverId: String) {
        Thread {
            val components = brainComponents ?: return@Thread
            runBlocking { components.mcpServerManager.disconnect(serverId) }
            val entry = components.extensionRegistry.get(ExtensionKind.MCP, serverId)
            val removed = components.extensionRegistry.remove(ExtensionKind.MCP, serverId)
            val deleteFailures = if (removed && entry != null) {
                components.mcpSecretSealer?.deleteSecretsFor(entry) ?: emptyList()
            } else {
                emptyList()
            }
            runOnUiThread {
                if (removed) {
                    toast("已删除 MCP 服务器：$serverId")
                    if (deleteFailures.isNotEmpty()) {
                        toast("服务器已删除，但 ${deleteFailures.size} 项凭据未能从密钥库清除")
                    }
                } else {
                    toast("删不掉：$serverId 是内置服务器，只能停用")
                }
                refreshMcpPlugins()
            }
        }.start()
    }

    /** 导入 mcpServers JSON：同名覆盖配置，开关保留；格式不对报原因。 */
    private fun importMcpServers(json: String) {
        Thread {
            val components = brainComponents ?: return@Thread
            val imported = try {
                McpServersConfig.importToRegistry(json, components.extensionRegistry)
            } catch (e: McpConfigException) {
                runOnUiThread { toast("导入失败：${e.message ?: "配置格式不对"}") }
                return@Thread
            } catch (e: Exception) {
                runOnUiThread { toast("导入失败：${e.message ?: "未知错误"}") }
                return@Thread
            }
            runOnUiThread {
                if (imported.isEmpty()) {
                    toast("配置里没有 MCP 服务器。")
                } else {
                    toast("已导入 ${imported.size} 个 MCP 服务器：${imported.joinToString("、")}")
                }
                refreshMcpPlugins()
            }
        }.start()
    }

    /**
     * 270：拉平台监督汇总，与监督详情页同一 provider/传输
     * （supervisionPlatformTasksTransport + PlatformSupervisorProvider
     * 的 supervision_card summary）。60 秒内不重拉；失败清旧值，
     * 角标/总览显示「—」，不显示旧值。
     */
    private fun fetchConsolePlatformSummaryIfStale() {
        if (consolePlatformFetchRunning) return
        if (System.currentTimeMillis() - consolePlatformSummaryFetchedAtMs <= 60_000L) return
        consolePlatformFetchRunning = true
        Thread {
            val summary = try {
                val provider = wherevercode.agent.ui.supervisor.PlatformSupervisorProvider(
                    transport = supervisionPlatformTasksTransport(),
                )
                val s = runBlocking { provider.loadSnapshot() }.summary
                ConsoleSnapshot.PlatformSummary(
                    totalSeats = s.totalSeats,
                    workingTasks = s.workingTasks,
                    reviewingTasks = s.reviewingTasks,
                    needsDecisionTasks = s.needsDecisionTasks,
                    queuedTasks = s.queuedTasks,
                    stalledSeats = s.stalledSeats,
                )
            } catch (_: Exception) {
                null
            }
            consolePlatformSummary = summary
            consolePlatformSummaryFetchedAtMs = System.currentTimeMillis()
            consolePlatformFetchRunning = false
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                if (currentEntry == DrawerController.ID_CONSOLE) {
                    lastConsoleSig = null
                    refreshConsole()
                }
            }
        }.start()
    }

    /** 控制台快照签名：任务状态/更新时间 + 待审批 + 事件数 + 审批历史数 + 设备/Agent 数。 */
    private fun consoleSig(snapshot: ConsoleSnapshot.Snapshot): String {
        val pendingPart = snapshot.pendingApproval?.let {
            "${it.actionId}:${(it.deadlineEpochMillis - System.currentTimeMillis()) / 5000}"
        } ?: "none"
        return buildString {
            append("tasks:")
            snapshot.tasks.joinTo(this, ",") { "${it.taskId}:${it.state}:${it.updatedAt}" }
            append("|pending:").append(pendingPart)
            append("|events:").append(snapshot.events.size)
            append(":").append(snapshot.events.firstOrNull()?.epochSeconds ?: 0)
            append("|taskEvents:").append(snapshot.taskEvents.size)
            append(":").append(snapshot.taskEvents.firstOrNull()?.eventId ?: "")
            append("|history:").append(snapshot.approvalHistory.size)
            append("|devices:").append(snapshot.devices.size)
            append("|agents:").append(snapshot.agents.size)
            append("|mcpToken:").append(snapshot.mcpTokenConfigured)
            append("|platform:").append(snapshot.platformSummary?.toString() ?: "none")
        }
    }

    /** 控制台自动刷新 ticker：打开时每 5 秒重读一次快照，切走即停。 */
    private fun startConsoleTicker() {
        if (consoleTickerActive) return
        consoleTickerActive = true
        consoleHandler.post(consoleTick)
        // WS 订阅与 ticker 同开同停（见 startConsoleWsFeed 的兜底注释）：
        // ticker 是安全网，WS 只是让事件到了立即刷新的加速器。
        startConsoleWsFeed()
    }

    private fun stopConsoleTicker() {
        consoleTickerActive = false
        consoleHandler.removeCallbacks(consoleTick)
        consoleWsFeed?.stop()
        consoleWsFeed = null
    }

    // ------------------------------------------------------------------
    // WhereverCode 团队频道（P3，2026-11-11）：有界团队聊天。
    // ------------------------------------------------------------------

    /** 频道端点（host，channelId）：使用 App 级地址、Keystore 凭证和当前频道。 */
    private fun teamChannelEndpoint(): Pair<String, String>? {
        val hasCredential = try {
            !platformCredentialStore.loadPlatformToken().isNullOrBlank()
        } catch (_: Exception) {
            false
        }
        if (channelLayerPref() == "local") {
            localChannelEndpoint()?.let { return it }
        }
        if (hasCredential) {
            val host = resolvedPlatformHost()
            if (host.isNotBlank()) {
                val record = firstPlatformAgentRecord()
                val channelId = savedActiveChannelId()
                    ?: record?.platformChannelId?.trim()?.takeIf { it.isNotBlank() }
                    ?: PlatformAgent.PLATFORM_CHANNEL_ID
                if (channelId.isNotBlank()) return host to channelId
            }
        }
        // 本地层兜底（频道三层一期·本地层，方案便签 №11）：远程平台没配
        // 全时不再落未配置死页——频道走 App 内嵌的本地平台，零配置
        // 可用；远程凭证配全后上面的分支自动优先（多平台自由切换
        // 是三层三期）。本地服务没装起来时才保持原来的未配置态。
        return localChannelEndpoint()
    }

    /** 本地层端点（App 内嵌本地平台）：该层记住的频道优先，其次旧共用记忆，最后本地默认频道（种子取消后可为空串）。 */
    private fun localChannelEndpoint(): Pair<String, String>? {
        syncLocalPlatformAgents()
        val local = LocalPlatform.serviceOrNull() ?: return null
        val savedLocal = (savedActiveChannelIdForLayer("local") ?: savedActiveChannelId())
            ?.takeIf { local.channelExists(it) }
        return LocalPlatform.LOCAL_HOST to (savedLocal ?: local.defaultChannelId())
    }

    /** 频道链路的凭证提供者：本地平台用进程内固定凭证，远程用已存的平台凭证。 */
    private fun channelTokenProvider(host: String): () -> String? =
        if (LocalPlatform.isLocalHost(host)) {
            { LocalPlatform.LOCAL_TOKEN }
        } else {
            { platformCredentialStore.loadPlatformToken() }
        }

    /** 把本机 Agent 注册表同步进本地平台（本地频道的加成员/私聊候选以它为准）。 */
    private fun syncLocalPlatformAgents() {
        val service = LocalPlatform.serviceOrNull() ?: return
        service.registerAgent(LocalPlatform.APP_AGENT_ID, LocalPlatform.APP_AGENT_NAME)
        try {
            for (record in agentStore.listAgents()) {
                // 任务角色（W12）：注册表 capabilities 里写了
                // dev/review/pack 的即为任务角色，pack 递代码链路由此点亮。
                service.registerAgent(
                    record.agentId,
                    record.displayName,
                    record.capabilities.filter { it in TASK_ROLE_NAMES },
                )
            }
        } catch (_: Exception) {
        }
    }

    /**
     * 频道成员（maintainer 2026-11-11 22:19：全部 Agent 拉入频道）：本机 App
     * 打头 + 注册表里的全部 Agent（[buildChannelMembers]，注册表顺序，
     * 按 agentId 去重）。平台 Agent 标出来——它是端点直连成员。
     *
     * 再并入平台口径的当前频道成员（[mergePlatformChannelMembers]）：
     * 频道列表缓存在每次刷新时先于快照更新，当前频道的 participants
     * 就是平台为准的全体成员——只在本机加过的 Agent 不等于频道成员，
     * 私聊名单（私聊只给频道成员）与成员行都以这份合并表为准。
     */
    private fun teamChannelMembers(): List<TeamChannelMember> =
        visibleTeamChannelMembers(mergedTeamChannelMembers())

    /** 合并表（未套成员行可见性过滤）：本地成员 + 平台当前频道 participants。 */
    private fun mergedTeamChannelMembers(): List<TeamChannelMember> {
        val agents = try {
            agentStore.listAgents()
        } catch (_: Exception) {
            emptyList()
        }
        val participants = teamChannelChannelsCache
            .firstOrNull { it.id == activeTeamChannelId() }
            ?.participantDetails
            .orEmpty()
        val selfIds = synchronized(teamChannelSelfAgentIds) { teamChannelSelfAgentIds.toSet() } +
            listOfNotNull(firstPlatformAgentRecord()?.agentId?.trim()?.takeIf { it.isNotBlank() })
        return channelRosterMembers(buildChannelMembers(agents), participants, selfIds)
    }

    /** 私聊发起名单（频道全体成员减本机自己；不套 app 隐藏，理由见 dmCandidates）。 */
    private fun teamChannelDmCandidates(): List<TeamChannelMember> {
        // 本机平台身份：已学到的 selfAgentIds + 频道端点用的第一条平台 Agent 记录的
        // agentId（服务端 participants 不带 is_self，只能靠本机口径排自己）。
        val selfIds = synchronized(teamChannelSelfAgentIds) { teamChannelSelfAgentIds.toSet() } +
            listOfNotNull(firstPlatformAgentRecord()?.agentId?.trim()?.takeIf { it.isNotBlank() })
        return dmCandidates(mergedTeamChannelMembers(), selfIds)
    }

    /** 已读标记（本机持久化，键按频道分；服务端标记由 markTeamChannelRead 同步推）。 */
    private fun teamChannelLastReadId(channelId: String): String? =
        getSharedPreferences("team_channel_prefs", MODE_PRIVATE)
            .getString("last_read_$channelId", null)

    private fun saveTeamChannelLastReadId(channelId: String, messageId: String) {
        getSharedPreferences("team_channel_prefs", MODE_PRIVATE)
            .edit().putString("last_read_$channelId", messageId).apply()
    }

    /**
     * 组装频道页快照（后台线程调；每块 try/catch，坏一块不拖垮整页）。
     * 未读数口径：服务端 onlyUnread 探针（已读标记之后的消息条数，
     * 超过 50 条记 capped）；服务端问不到时回落本地口径（上次
     * “标为已读”之后到的消息条数）。第一次打开没有标记时，首屏即
     * 视为已读（未读 0，标记记到最新一条）——用户正看着首屏，没必
     * 要再标一遍未读。
     */
    private fun buildTeamChannelSnapshot(): TeamChannelSnapshot {
        val endpoint = teamChannelEndpoint()
        if (endpoint == null) {
            return TeamChannelSnapshot(
                configured = false,
                setupHint = "频道还没法连：请到设置里的“平台连接与令牌签发”填写平台地址、保存凭证并选择频道。",
                channelId = PlatformAgent.PLATFORM_CHANNEL_ID,
                connectionState = ChannelConnectionState.STOPPED,
                connectionError = null,
                members = teamChannelMembers(),
                messages = emptyList(),
                unreadCount = 0,
                unreadCapped = false,
                roundsUsed = teamChannelRoundsUsed,
                notice = teamChannelNotice,
                listMode = true,
            )
        }
        val (host, channelId) = endpoint
        val activeId = resolveValidActiveChannelId(host, teamChannelActiveId ?: channelId)
        val (messages, feed) = teamChannelFeedSnapshot(activeId)
        val lastReadId = teamChannelLastReadId(activeId)
        // 218 计数口径 B（与 iOS 同一定义）：未读只按本机已读游标在
        // 当前已加载消息内计——无游标计 0 并把游标推到最新、游标
        // 不在列表计全部。不再优先服务端口径，保证两端同数同义；
        // 服务端已读标记仍照常推（pushTeamChannelReadMark），只是
        // 不拿它的计数当本页显示值。
        val (unreadCount, unreadCapped) = if (lastReadId == null) {
            messages.lastOrNull()?.let { saveTeamChannelLastReadId(activeId, it.id) }
            0 to false
        } else {
            val index = messages.indexOfFirst { it.id == lastReadId }
            val count = if (index < 0) messages.size else messages.size - index - 1
            count to false
        }
        val activeSummary = teamChannelChannelsCache.firstOrNull { it.id == activeId }
        val selfIdsForRole = synchronized(teamChannelSelfAgentIds) { teamChannelSelfAgentIds.toSet() }
        // 219 遗留小修（223）：当前频道参与者已知且本机不在册 = 非成员，
        // 空态给无权限提示（此前只进空壳页、还邀请发帖）。
        val activeParticipants = activeSummary?.participantDetails.orEmpty()
        val notChannelMember = activeSummary != null && activeParticipants.isNotEmpty() &&
            !channelSelfIsMember(
                activeParticipants,
                selfIdsForRole + listOfNotNull(
                    firstPlatformAgentRecord()?.agentId?.trim()?.takeIf { it.isNotBlank() },
                ),
            )
        val myHistoryRole = activeSummary?.participantDetails
            ?.firstOrNull { it.isSelf || it.agentId in selfIdsForRole }?.role
        // 派单任务（任务派工打通，W11）：仅本地平台频道——任务账本在
        // App 内嵌服务里，按 channel_id 过滤本频道的任务。
        val dispatchAvailable = LocalPlatform.isLocalHost(host) &&
            LocalPlatform.serviceOrNull() != null
        var dispatchTasks: List<wherevercode.agent.ui.DispatchTaskItem> = emptyList()
        var dispatchError: String? = null
        if (dispatchAvailable) {
            try {
                dispatchTasks = wherevercode.agent.ui.DispatchTaskClient
                    .listChannelTasks(activeId)
            } catch (e: Exception) {
                dispatchError = e.message
            }
        }
        return TeamChannelSnapshot(
            configured = true,
            setupHint = "",
            channelId = channelId,
            connectionState = feed?.connectionState
                ?: ChannelConnectionState.STOPPED,
            connectionError = feed?.lastError,
            members = teamChannelMembers(),
            notChannelMember = notChannelMember,
            dmCandidates = teamChannelDmCandidates(),
            messages = messages,
            unreadCount = unreadCount,
            unreadCapped = unreadCapped,
            roundsUsed = teamChannelRoundsUsed,
            notice = teamChannelNotice,
            taskCards = channelTaskCardsFor(activeId, dispatchTasks),
            trustedAttributionPosterIds = setOf(wherevercode.agent.core.team.TeamVoice.COORDINATOR_ID) +
                synchronized(teamChannelSelfAgentIds) { teamChannelSelfAgentIds.toSet() },
            // 全量对齐批（5.7 根因）：本机频道里 App 的发言身份就是协调者
            // local-app，但自学集合在全新安装时学不到它，本人消息被判为
            // 非本人、长按菜单不出「撤回」。本地层把协调者身份并入本人
            // 集合（与 trustedAttributionPosterIds 的口径一致）；云端频道
            // 的 local-app 是多席共用身份，不并入，避免误判他人消息。
            selfAgentIds = synchronized(teamChannelSelfAgentIds) { teamChannelSelfAgentIds.toSet() } +
                if (LocalPlatform.isLocalHost(host)) {
                    setOf(wherevercode.agent.core.team.TeamVoice.COORDINATOR_ID)
                } else {
                    emptySet()
                },
            channels = teamChannelChannelsCache,
            activeChannelId = activeId,
            dmMode = teamChannelDmMode,
            dmChannels = ChannelExtras.dmChannels(teamChannelChannelsCache)
                .filter { it.id !in teamChannelClosedDmIds },
            ignoredChannelIds = teamChannelIgnoredIds.toSet(),
            // 全量对齐批（4.17）：计数随当前显示集——搜索/筛选生效时按
            // 结果集统计（与 iOS 同口径），否则按全量消息统计。
            messageCenter = ChannelExtras.buildMessageCenter(
                teamChannelSearchResults ?: messages,
                teamChannelMembers()
                    .filter { it.isLocalApp || it.agentId in synchronized(teamChannelSelfAgentIds) { teamChannelSelfAgentIds.toSet() } }
                    .map { it.displayName } + listOf("本机 App"),
                teamChannelLastReadId(activeId),
                privilegedSenderIds = setOf(wherevercode.agent.core.team.TeamVoice.COORDINATOR_ID) +
                    synchronized(teamChannelSelfAgentIds) { teamChannelSelfAgentIds.toSet() },
            ),
            scheduled = loadScheduledPosts().filter { it.channelId == activeId },
            notifyMode = normalizeNotifyMode(
                getSharedPreferences("team_channel_prefs", MODE_PRIVATE)
                    .getString("notify_$activeId", null),
            ),
            channelNotifyModes = teamChannelChannelsCache.associate { c ->
                c.id to normalizeNotifyMode(
                    getSharedPreferences("team_channel_prefs", MODE_PRIVATE)
                        .getString("notify_${c.id}", null),
                )
            },
            searchQuery = teamChannelSearchQuery,
            searchResults = teamChannelSearchResults,
            typingSenderName = teamChannelTypingSender,
            activeTopicThreadRootId = teamChannelActiveTopicRootId,
            browseMessages = teamChannelBrowseMessages,
            browseHighlightId = teamChannelBrowseHighlightId,
            browseHasOlder = teamChannelBrowseHasOlder,
            browseHasNewer = teamChannelBrowseHasNewer,
            historyVisible = activeSummary?.historyVisible ?: true,
            // 机主最高权限：本机 App 操作者即机主，历史可见开关恒可管。
            canManageHistory = true,
            showHistoryToggle = activeSummary != null && activeSummary.kind == "channel",
            sectionTab = teamChannelSectionTab,
            channelFiles = if (teamChannelFilesChannelId == activeId) {
                teamChannelFiles.filter { it.id !in removedChannelFilesFor(activeId) }
            } else {
                emptyList()
            },
            filesLoaded = teamChannelFilesChannelId == activeId && teamChannelFilesLoaded,
            dispatchAvailable = dispatchAvailable,
            dispatchTasks = dispatchTasks,
            dispatchError = dispatchError,
            listMode = teamChannelListMode || activeId.isBlank(),
            activeLayerLabel = if (teamChannelDmMode) {
                ""
            } else if (LocalPlatform.isLocalHost(host)) {
                "本机"
            } else {
                "云端"
            },
            loading = false,
        )
    }

    /**
     * 频道补全一期：一次显式派发真建单后，在频道里留一张任务卡回显。
     * 全量对齐批一：回显卡与关联卡同账、按频道落盘持久化；任务状态
     * 以任务列表为准，频道不冒充进度。
     */
    private fun recordChannelTaskCard(goal: String) {
        val channelId = activeTeamChannelId()
        synchronized(channelTaskCardsByChannel) {
            val list = channelTaskCardsByChannel.getOrPut(channelId) { mutableListOf() }
            list += wherevercode.agent.core.team.ChannelTaskCard(
                goal = goal,
                createdAtSeconds = System.currentTimeMillis() / 1000.0,
            )
        }
        persistChannelTaskCards()
        teamChannelNotice = "已从频道派发任务，进度与结果请在任务列表查看。"
        refreshTeamChannel()
    }

    /** 237：当前是否有可直接落入的频道对话（上次看的/列表任一/本地层任一/端点默认）。 */
    private fun hasResolvableChannelConversation(): Boolean {
        if (teamChannelDmMode) return false
        val remembered = teamChannelActiveId ?: savedActiveChannelId()
        if (remembered != null && teamChannelChannelsCache.any { it.id == remembered }) return true
        if (teamChannelChannelsCache.any { it.kind != "dm" && !it.archived }) return true
        val local = try { LocalPlatform.serviceOrNull() } catch (_: Exception) { null }
        if (local != null && local.localChannelIds().isNotEmpty()) return true
        val endpoint = teamChannelEndpoint()
        return endpoint != null && endpoint.second.isNotBlank()
    }

    /** 对话层「‹」/标题（237）：频道对话开切换面板；私聊对话回私聊列表。 */
    private fun handleChannelBack() {
        if (teamChannelDmMode) {
            teamChannelListMode = true
            refreshTeamChannel()
        } else {
            showChannelSwitcherPanel()
        }
    }

    /** 当前端点所在层："local" / "cloud"。 */
    private fun currentChannelLayer(): String =
        if (LocalPlatform.isLocalHost(teamChannelEndpoint()?.first ?: "")) "local" else "cloud"

    /** 本地层频道名单（进程内本地服务直查，切换面板「本机」组数据源）。 */
    private fun localPanelChannels(): List<ChannelSummary> {
        val service = try { LocalPlatform.serviceOrNull() } catch (_: Exception) { null }
            ?: return emptyList()
        return try {
            val result = service.dispatch(
                "agent_channel_list",
                org.json.JSONObject(),
                LocalPlatform.APP_AGENT_ID,
                LocalPlatform.APP_AGENT_NAME,
            )
            val rows = result.optJSONArray("channels") ?: return emptyList()
            (0 until rows.length()).mapNotNull { i ->
                val row = rows.optJSONObject(i) ?: return@mapNotNull null
                // 全量对齐批（8.3）：本地服务与平台同形状，直接走统一解析，
                // 参与者明细（is_agent）与最后消息时间一并带回（原先只取 id，
                // 切换器行因此缺 Agent 数与时间）。
                parseChannelSummary(row)
            }.filter { it.id.isNotEmpty() }
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun switcherGroupHeader(label: String): android.widget.TextView =
        UiKit.text(this, label, 12f, R.color.text_tertiary, bold = true).apply {
            setPadding(dp(20), dp(14), dp(20), dp(4))
        }

    /** 切换器行长按菜单（全量对齐批四 1.11/2.6：与 iOS 行长按同目）。 */
    private fun showSwitcherRowMenu(
        ch: ChannelSummary,
        onChanged: () -> Unit,
        onArchiveToggle: (() -> Unit)? = null,
        onOpenDmSettings: (() -> Unit)? = null,
        onCloseDm: (() -> Unit)? = null,
    ) {
        val mode = normalizeNotifyMode(
            getSharedPreferences("team_channel_prefs", MODE_PRIVATE)
                .getString("notify_${ch.id}", null),
        )
        val ignored = ch.id in teamChannelIgnoredIds
        val labels = mutableListOf<String>()
        val actions = mutableListOf<() -> Unit>()
        if (onOpenDmSettings != null) {
            labels += "私聊设置"
            actions += onOpenDmSettings
        }
        labels += if (mode == "静音") "取消免打扰" else "设为免打扰"
        actions += {
            setChannelNotifyMode(ch.id, if (mode == "静音") "全部消息" else "静音")
            onChanged()
        }
        labels += if (ignored) "取消忽略" else "忽略消息"
        actions += {
            if (!teamChannelIgnoredIds.add(ch.id)) teamChannelIgnoredIds.remove(ch.id)
            onChanged()
        }
        if (onArchiveToggle != null) {
            labels += if (ch.archived) "取消归档" else "归档频道"
            actions += onArchiveToggle
        }
        if (onCloseDm != null) {
            labels += "删除私聊"
            actions += onCloseDm
        }
        android.app.AlertDialog.Builder(this)
            .setTitle(ch.name)
            .setItems(labels.toTypedArray()) { _, which -> actions[which]() }
            .show()
    }

    private fun switcherChannelRow(
        ch: ChannelSummary,
        current: Boolean,
        onLongPress: (() -> Unit)? = null,
        onClick: () -> Unit,
    ): LinearLayout {
        val outer = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(20), dp(10), dp(20), dp(10))
            setOnClickListener { onClick() }
            if (onLongPress != null) {
                setOnLongClickListener {
                    onLongPress()
                    true
                }
            }
        }
        // 全量对齐批四（1.6/2.2）：左侧视觉与 iOS 行同构——频道为圆角
        // 「#」瓷砖，私聊为圆形头像（对方首字，Agent 暖橙/用户蓝灰）。
        if (ch.kind == "dm") {
            val peer = ch.participantDetails.firstOrNull { !it.isSelf }
            val displayName = peer?.agentName?.takeIf { it.isNotBlank() } ?: ch.name
            val isAgent = peer?.isAgent != false
            outer.addView(
                UiKit.text(
                    this,
                    displayName.trim().firstOrNull()?.toString() ?: "私",
                    16f,
                    R.color.on_accent,
                    bold = true,
                ).apply {
                    gravity = android.view.Gravity.CENTER
                    background = android.graphics.drawable.GradientDrawable().apply {
                        shape = android.graphics.drawable.GradientDrawable.OVAL
                        setColor(if (isAgent) 0xFFD98561.toInt() else 0xFF7394B3.toInt())
                    }
                    layoutParams = LinearLayout.LayoutParams(dp(44), dp(44)).apply {
                        rightMargin = dp(12)
                    }
                },
            )
        } else {
            outer.addView(
                UiKit.text(this, "#", 18f, R.color.text_primary, bold = true).apply {
                    gravity = android.view.Gravity.CENTER
                    background = android.graphics.drawable.GradientDrawable().apply {
                        shape = android.graphics.drawable.GradientDrawable.RECTANGLE
                        cornerRadius = dp(12).toFloat()
                        setColor(0xFFE0E5F0.toInt())
                    }
                    layoutParams = LinearLayout.LayoutParams(dp(44), dp(44)).apply {
                        rightMargin = dp(12)
                    }
                },
            )
        }
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        outer.addView(row)
        // 全量对齐批（8.3）：标题行与 iOS 同式——名称在左、最后消息时间
        // 在右（HH:mm，真实数据；无消息不显）。
        val titleRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        val titleText = if (ch.kind == "dm") {
            ChannelExtras.dmDisplayTitle(ch)
        } else {
            ch.name
        }
        titleRow.addView(
            UiKit.text(
                this,
                titleText +
                    (if (ch.archived) "（已归档）" else "") + (if (current) " ✓" else ""),
                15f,
                R.color.text_primary,
                bold = true,
            ).apply {
                layoutParams = LinearLayout.LayoutParams(
                    0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f,
                )
            },
        )
        // 全量对齐批四（2.2）：私聊行名称旁补身份徽标（与 iOS 同位同文）。
        if (ch.kind == "dm") {
            val peerIsAgent = ch.participantDetails.firstOrNull { !it.isSelf }?.isAgent != false
            titleRow.addView(
                UiKit.text(this, if (peerIsAgent) "Agent" else "用户", 10f, R.color.text_secondary, bold = true).apply {
                    setPadding(dp(6), dp(2), dp(2), dp(2))
                },
            )
        }
        // 全量对齐批四（1.11）：静音（免打扰）标记与 iOS bell.slash 同位。
        val rowNotifyMode = normalizeNotifyMode(
            getSharedPreferences("team_channel_prefs", MODE_PRIVATE)
                .getString("notify_${ch.id}", null),
        )
        if (rowNotifyMode == "静音") {
            titleRow.addView(
                UiKit.namedIcon(this, "ic_bell", 14, R.color.text_tertiary).apply {
                    contentDescription = "静音"
                    setPadding(dp(4), dp(2), 0, dp(2))
                },
            )
        }
        if (ch.lastMessageAtSeconds > 0) {
            titleRow.addView(
                UiKit.text(
                    this,
                    // 列表行时间规范（双端同一条规则）：今天 HH:mm／
                    // 昨天／近 7 天星期几／更早日期。
                    ChannelExtras.listTimeLabel(
                        ch.lastMessageAtSeconds,
                        System.currentTimeMillis() / 1000.0,
                    ),
                    11f,
                    R.color.text_tertiary,
                ),
            )
        }
        row.addView(titleRow)
        // 预览行（与 iOS 同构）：最后消息正文；无消息时频道显「团队
        // 频道」、私聊显「私聊」（iOS 的 topic 兜底同口径）。
        row.addView(
            UiKit.text(
                this,
                ch.lastMessageText.ifBlank { if (ch.kind == "dm") "私聊" else "团队频道" },
                13f,
                R.color.text_secondary,
            ).apply {
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
            },
        )
        // 全量对齐批（8.3）：副行与 iOS 同式——「团队频道」标 +「N 成员 ·
        // M Agent」；成员数缺明细时退回参与者 id 数，Agent 数只在有参与者
        // 明细时给（不编造）。本地名单已由 parseChannelSummary 带回明细
        // （服务侧 is_agent 按注册在册判定），本机行同样有真值。
        val memberCount = ch.participantDetails.size.takeIf { it > 0 } ?: ch.participantIds.size
        val agentCount = if (ch.participantDetails.isNotEmpty()) {
            ch.participantDetails.count { it.isAgent == true }
        } else {
            null
        }
        val sub = StringBuilder(if (ch.kind == "dm") "私聊" else "团队频道")
        // 全量对齐批四（2.2）：私聊副行补对方身份（iOS 身份行同内容）。
        if (ch.kind == "dm") {
            val peerRole = ch.participantDetails.firstOrNull { !it.isSelf }?.role
                ?.takeIf { it.isNotBlank() }
            if (peerRole != null) sub.append(" · $peerRole")
        }
        if (memberCount > 0) {
            sub.append(" · $memberCount 成员")
            if (agentCount != null) sub.append(" · $agentCount Agent")
        }
        row.addView(UiKit.text(this, sub.toString(), 11f, R.color.text_tertiary))
        return outer
    }

    /** 从切换面板/新建落入某层某频道：记层、记该层当前频道、落对话层并重订推送。 */
    private fun switchToChannelFromPanel(layer: String, channelId: String) {
        setChannelLayerPref(layer)
        teamChannelDmMode = false
        teamChannelListMode = false
        teamChannelActiveId = channelId
        saveActiveChannelId(channelId)
        teamChannelSearchResults = null
        teamChannelBrowseMessages = null
        teamChannelBrowseHighlightId = null
        startTeamChannelFeed()
        refreshTeamChannel()
    }

    /**
     * 「切换频道」面板（237，Issue #22）：按本机/云端分组列真实频道（带搜索），
     * 点行即切换并落对话；云端未配置时该组只给「连接云端」入口，不编造频道。
     */
    private fun showChannelSwitcherPanel() {
        val cloudConfigured = hasSavedPlatformToken() && resolvedPlatformHost().isNotBlank()
        val endpointLocal = currentChannelLayer() == "local"
        val activeIdNow = activeTeamChannelId()
        val localList = localPanelChannels()
        val rows = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val search = EditText(this).apply {
            hint = "搜索频道名称、简介或消息…"
            // 全量对齐批四（1.7）：搜索框铬与 iOS 统一——放大镜图标＋框内 ✕。
            setCompoundDrawablesWithIntrinsicBounds(android.R.drawable.ic_menu_search, 0, 0, 0)
            compoundDrawablePadding = dp(6)
            inputType = android.text.InputType.TYPE_CLASS_TEXT
            maxLines = 1
            setPadding(dp(20), dp(12), dp(8), dp(12))
        }
        val searchClear = UiKit.text(this, "✕", 14f, R.color.text_secondary).apply {
            visibility = View.GONE
            setPadding(dp(8), dp(12), dp(16), dp(12))
            setOnClickListener { search.setText("") }
        }
        val searchRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            addView(
                search.apply {
                    layoutParams = LinearLayout.LayoutParams(
                        0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f,
                    )
                },
            )
            addView(searchClear)
        }
        var dialog: android.app.Dialog? = null
        // 全量对齐批（8.2）：面板内加「频道／私聊」分段（与 iOS 切换器同式）。
        var dmTab = false
        fun fill() {
            rows.removeAllViews()
            val q = search.text.toString().trim()
            // 全量对齐批四（1.8/2.5）：过滤域与 iOS 对齐——频道按名称＋
            // 类别词＋最近消息；私聊按名称/对方名＋角色＋最近消息。
            fun matches(ch: ChannelSummary): Boolean {
                if (q.isEmpty()) return true
                if (ch.name.contains(q, ignoreCase = true)) return true
                if (ch.lastMessageText.contains(q, ignoreCase = true)) return true
                if (ch.kind == "dm") {
                    return ch.participantDetails.any {
                        it.agentName.contains(q, ignoreCase = true) ||
                            (it.role?.contains(q, ignoreCase = true) == true)
                    }
                }
                return "团队频道".contains(q, ignoreCase = true)
            }
            if (dmTab) {
                val localDms = localList.filter {
                    it.kind == "dm" && it.id !in teamChannelClosedDmIds && matches(it)
                }
                val cloudDmsAll = if (cloudConfigured) {
                    teamChannelCloudCache.filter {
                        it.kind == "dm" && it.id !in teamChannelClosedDmIds && matches(it)
                    }
                } else {
                    emptyList()
                }
                // 全量对齐批四（2.4）：双组皆空时与 iOS 同形——完整空态
                // （图标＋标题＋引导），不再逐组灰字；云端未配置时空态后
                // 仍保留「连接云端」入口（安卓并集内容）。
                if (localDms.isEmpty() && cloudDmsAll.isEmpty()) {
                    rows.addView(
                        LinearLayout(this@MainActivity).apply {
                            orientation = LinearLayout.VERTICAL
                            gravity = android.view.Gravity.CENTER
                            setPadding(dp(20), dp(48), dp(20), dp(24))
                            addView(
                                UiKit.namedIcon(this@MainActivity, "ic_team", 36, R.color.text_tertiary).apply {
                                    gravity = android.view.Gravity.CENTER
                                },
                            )
                            addView(
                                UiKit.text(this@MainActivity, "暂无私聊", 17f, R.color.text_primary, bold = true).apply {
                                    gravity = android.view.Gravity.CENTER
                                    setPadding(0, dp(10), 0, 0)
                                },
                            )
                            addView(
                                UiKit.text(
                                    this@MainActivity,
                                    "点右上角「＋ 新建 → 发起私聊」，与频道成员开始 1:1 私聊\n（私聊只在频道成员之间，与单 Agent 对话并存）",
                                    12f,
                                    R.color.text_secondary,
                                ).apply {
                                    gravity = android.view.Gravity.CENTER
                                    setPadding(0, dp(6), 0, 0)
                                },
                            )
                        },
                    )
                    if (!cloudConfigured) {
                        rows.addView(
                            UiKit.text(this, "连接云端", 14f, R.color.accent, bold = true).apply {
                                setPadding(dp(20), dp(10), dp(20), dp(12))
                                setOnClickListener {
                                    dialog?.dismiss()
                                    toast("云端未连接：请到底部账号（设置）里的「平台连接与令牌签发」连接云端。")
                                }
                            },
                        )
                    }
                    return
                }
                rows.addView(switcherGroupHeader("本机"))
                if (localDms.isEmpty()) {
                    rows.addView(
                        UiKit.text(this, "暂无本机私聊", 12f, R.color.text_tertiary).apply {
                            setPadding(dp(20), dp(6), dp(20), dp(6))
                        },
                    )
                }
                localDms.forEach { ch ->
                    rows.addView(
                        switcherChannelRow(
                            ch,
                            endpointLocal && ch.id == activeIdNow,
                            onLongPress = {
                                showSwitcherRowMenu(
                                    ch,
                                    onChanged = { fill() },
                                    onOpenDmSettings = {
                                        dialog?.dismiss()
                                        showDmSettings(ch.id)
                                    },
                                    onCloseDm = { confirmDeleteDm(ch.id) { fill() } },
                                )
                            },
                        ) {
                            dialog?.dismiss()
                            setChannelLayerPref("local")
                            teamChannelDmMode = true
                            teamChannelListMode = false
                            teamChannelActiveId = ch.id
                            teamChannelSearchResults = null
                            teamChannelBrowseMessages = null
                            teamChannelBrowseHighlightId = null
                            startTeamChannelFeed()
                            refreshTeamChannel()
                        },
                    )
                }
                rows.addView(switcherGroupHeader("云端"))
                if (!cloudConfigured) {
                    rows.addView(
                        UiKit.text(this, "连接云端", 14f, R.color.accent, bold = true).apply {
                            setPadding(dp(20), dp(10), dp(20), dp(12))
                            setOnClickListener {
                                dialog?.dismiss()
                                toast("云端未连接：请到底部账号（设置）里的「平台连接与令牌签发」连接云端。")
                            }
                        },
                    )
                } else {
                    val cloudDms = cloudDmsAll
                    if (cloudDms.isEmpty()) {
                        rows.addView(
                            UiKit.text(this, "暂无云端私聊", 12f, R.color.text_tertiary).apply {
                                setPadding(dp(20), dp(6), dp(20), dp(6))
                            },
                        )
                    }
                    cloudDms.forEach { ch ->
                        rows.addView(
                            switcherChannelRow(
                                ch,
                                !endpointLocal && ch.id == activeIdNow,
                                onLongPress = {
                                showSwitcherRowMenu(
                                    ch,
                                    onChanged = { fill() },
                                    onOpenDmSettings = {
                                        dialog?.dismiss()
                                        showDmSettings(ch.id)
                                    },
                                    onCloseDm = { confirmDeleteDm(ch.id) { fill() } },
                                )
                            },
                            ) {
                                dialog?.dismiss()
                                setChannelLayerPref("cloud")
                                teamChannelDmMode = true
                                teamChannelListMode = false
                                teamChannelActiveId = ch.id
                                teamChannelSearchResults = null
                                teamChannelBrowseMessages = null
                                teamChannelBrowseHighlightId = null
                                startTeamChannelFeed()
                                refreshTeamChannel()
                            },
                        )
                    }
                }
                return
            }
            val locals = localList.filter { it.kind != "dm" && matches(it) }
            val cloudsAll = if (cloudConfigured) {
                teamChannelCloudCache.filter { it.kind != "dm" && matches(it) }
            } else {
                emptyList()
            }
            // 全量对齐批四（1.9）：搜索无结果时与 iOS 同形——全局空态
            // （# 大字＋「未找到匹配的频道」），不逐组灰字、不留云端组。
            if (q.isNotEmpty() && locals.isEmpty() && cloudsAll.isEmpty()) {
                rows.addView(
                    LinearLayout(this@MainActivity).apply {
                        orientation = LinearLayout.VERTICAL
                        gravity = android.view.Gravity.CENTER
                        setPadding(dp(20), dp(48), dp(20), dp(24))
                        addView(
                            UiKit.text(this@MainActivity, "#", 36f, R.color.text_tertiary, bold = true).apply {
                                gravity = android.view.Gravity.CENTER
                            },
                        )
                        addView(
                            UiKit.text(this@MainActivity, "未找到匹配的频道", 17f, R.color.text_primary, bold = true).apply {
                                gravity = android.view.Gravity.CENTER
                                setPadding(0, dp(10), 0, 0)
                            },
                        )
                    },
                )
                return
            }
            rows.addView(switcherGroupHeader("本机"))
            if (locals.isEmpty()) {
                rows.addView(
                    UiKit.text(this, "暂无本机频道", 12f, R.color.text_tertiary).apply {
                        setPadding(dp(20), dp(6), dp(20), dp(6))
                    },
                )
            }
            locals.forEach { ch ->
                rows.addView(
                    switcherChannelRow(
                        ch,
                        endpointLocal && ch.id == activeIdNow,
                        onLongPress = {
                            showSwitcherRowMenu(
                                ch,
                                onChanged = { fill() },
                                onArchiveToggle = {
                                    performChannelManagement { it.setChannelArchived(ch.id, !ch.archived) }
                                    dialog?.dismiss()
                                },
                            )
                        },
                    ) {
                        dialog?.dismiss()
                        switchToChannelFromPanel("local", ch.id)
                    },
                )
            }
            rows.addView(switcherGroupHeader("云端"))
            if (!cloudConfigured) {
                rows.addView(
                    UiKit.text(this, "连接云端", 14f, R.color.accent, bold = true).apply {
                        setPadding(dp(20), dp(10), dp(20), dp(12))
                        setOnClickListener {
                            dialog?.dismiss()
                            toast("云端未连接：请到底部账号（设置）里的「平台连接与令牌签发」连接云端。")
                        }
                    },
                )
            } else {
                val clouds = cloudsAll
                if (clouds.isEmpty()) {
                    rows.addView(
                        UiKit.text(this, "暂无云端频道", 12f, R.color.text_tertiary).apply {
                            setPadding(dp(20), dp(6), dp(20), dp(6))
                        },
                    )
                }
                clouds.forEach { ch ->
                    rows.addView(
                        switcherChannelRow(
                            ch,
                            !endpointLocal && ch.id == activeIdNow,
                            onLongPress = {
                                showSwitcherRowMenu(
                                    ch,
                                    onChanged = { fill() },
                                    onArchiveToggle = {
                                        performChannelManagement { it.setChannelArchived(ch.id, !ch.archived) }
                                        dialog?.dismiss()
                                    },
                                )
                            },
                        ) {
                            dialog?.dismiss()
                            switchToChannelFromPanel("cloud", ch.id)
                        },
                    )
                }
            }
        }
        search.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun afterTextChanged(s: android.text.Editable?) {
                searchClear.visibility = if (s.isNullOrEmpty()) View.GONE else View.VISIBLE
                fill()
            }
        })
        // 全量对齐批（8.1）：居中对话框改底部 sheet（与 iOS 切换器同式）：
        // 顶栏 ✕＋标题，分段与搜索在名单上方。
        val segTrack = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setBackgroundResource(R.drawable.bg_segment_track)
            setPadding(dp(2), dp(2), dp(2), dp(2))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply {
                leftMargin = dp(20)
                rightMargin = dp(20)
                topMargin = dp(10)
            }
        }
        lateinit var segChannel: TextView
        lateinit var segDm: TextView
        fun refreshSegs() {
            listOf(segChannel to false, segDm to true).forEach { (view, isDm) ->
                val active = dmTab == isDm
                if (active) {
                    view.setBackgroundResource(R.drawable.bg_segment_active)
                } else {
                    view.background = null
                }
                view.setTypeface(
                    null,
                    if (active) android.graphics.Typeface.BOLD else android.graphics.Typeface.NORMAL,
                )
            }
        }
        fun seg(label: String, isDm: Boolean): TextView =
            UiKit.text(this, label, 13f, R.color.text_primary).apply {
                gravity = android.view.Gravity.CENTER
                setPadding(dp(14), dp(6), dp(14), dp(6))
                layoutParams = LinearLayout.LayoutParams(
                    0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f,
                )
                setOnClickListener {
                    dmTab = isDm
                    refreshSegs()
                    fill()
                }
            }
        segChannel = seg("频道", false)
        segDm = seg("私聊", true)
        segTrack.addView(segChannel)
        segTrack.addView(segDm)
        val rootLayout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundResource(R.drawable.bg_channel_sheet)
            val topBar = LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = android.view.Gravity.CENTER_VERTICAL
                setPadding(dp(16), dp(6), dp(16), 0)
            }
            topBar.addView(
                UiKit.text(this@MainActivity, "✕", 16f, R.color.text_primary).apply {
                    setPadding(0, dp(8), 0, dp(8))
                    minimumWidth = dp(44)
                    minimumHeight = dp(44)
                    gravity = android.view.Gravity.CENTER_VERTICAL or android.view.Gravity.START
                    setOnClickListener { dialog?.dismiss() }
                },
            )
            topBar.addView(
                UiKit.text(this@MainActivity, "切换频道", 20f, R.color.text_primary, bold = true).apply {
                    gravity = android.view.Gravity.CENTER
                    layoutParams = LinearLayout.LayoutParams(
                        0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f,
                    )
                },
            )
            topBar.addView(View(this@MainActivity).apply {
                layoutParams = LinearLayout.LayoutParams(dp(44), 1)
            })
            addView(topBar)
            addView(segTrack)
            addView(searchRow)
            addView(android.widget.ScrollView(this@MainActivity).apply { addView(rows) })
        }
        val sheetDialog = android.app.Dialog(this)
        sheetDialog.requestWindowFeature(android.view.Window.FEATURE_NO_TITLE)
        sheetDialog.setContentView(rootLayout)
        dialog = sheetDialog
        sheetDialog.show()
        sheetDialog.window?.let { window ->
            window.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            window.setGravity(android.view.Gravity.BOTTOM)
            window.setLayout(
                android.view.WindowManager.LayoutParams.MATCH_PARENT,
                resources.displayMetrics.heightPixels - dp(30),
            )
        }
        refreshSegs()
        fill()
        if (cloudConfigured && endpointLocal && teamChannelCloudCache.isEmpty()) {
            val host = resolvedPlatformHost()
            Thread {
                val fetched = runCatching { teamChannelTransport(host).listChannels() }.getOrNull()
                if (fetched != null) {
                    runOnUiThread {
                        teamChannelCloudCache = fetched
                        fill()
                    }
                }
            }.start()
        }
    }

    /** 在指定层新建频道并直接落进该频道（237：新建即落地，与「放在」选择一致）。 */
    private fun createChannelOnLayer(layer: String, name: String) {
        Thread {
            var newId = ""
            var failure: String? = null
            try {
                newId = if (layer == "local") {
                    val service = LocalPlatform.serviceOrNull()
                        ?: throw IllegalStateException("本地平台未就绪")
                    service.dispatch(
                        "agent_channel_create",
                        org.json.JSONObject().put("name", name),
                        LocalPlatform.APP_AGENT_ID,
                        LocalPlatform.APP_AGENT_NAME,
                    ).optString("id", "")
                } else {
                    teamChannelTransport(resolvedPlatformHost()).createChannel(name)
                        .optString("id", "")
                }
                if (newId.isBlank()) {
                    val list = if (layer == "local") {
                        localPanelChannels()
                    } else {
                        teamChannelTransport(resolvedPlatformHost()).listChannels()
                    }
                    newId = list.lastOrNull { it.name == name }?.id
                        ?: list.lastOrNull { it.name.startsWith(name) }?.id ?: ""
                }
            } catch (e: Exception) {
                failure = (e.message ?: e.javaClass.simpleName).take(160)
            }
            runOnUiThread {
                if (failure != null || newId.isBlank()) {
                    toast("创建频道失败：${failure ?: "服务端未返回频道"}")
                    return@runOnUiThread
                }
                switchToChannelFromPanel(layer, newId)
                teamChannelNotice = "频道已创建。"
                refreshTeamChannel()
            }
        }.start()
    }

    /**
     * 页头「＋ 新建」菜单（频道区对齐 iOS，Funk 2026-11-25 批）：只留
     * 列表级 4 项，与 iOS 同序——管理频道（进当前频道的设置页）／
     * 新建频道／发起私聊／打开消息中心。频道专属管理（改名、归档、
     * 删除、成员、Webhook、通知）全在频道设置页里，见 [showChannelSettings]。
     */
    private fun showChannelCreateMenu(anchor: View) {
        // 第一项随当前层级变（第二轮对齐 iOS）：列表层是「管理频道」
        // （频道名单 → 点行进该频道设置页）；频道对话层是「频道设置」；
        // 私聊对话层是「私聊设置」。其余三项与 iOS 顶栏菜单同序。
        val activeSummary = teamChannelChannelsCache.firstOrNull { it.id == activeTeamChannelId() }
        val dmSummary = activeSummary?.takeIf { it.kind == "dm" }
        val firstLabel: String
        val firstAction: () -> Unit
        when {
            teamChannelListMode -> {
                firstLabel = "管理频道"
                firstAction = { showChannelManagementList() }
            }
            dmSummary != null -> {
                firstLabel = "私聊设置"
                val dmId = dmSummary.id
                firstAction = { showDmSettings(dmId) }
            }
            else -> {
                // 全量对齐批（1.10 实屏更正）：iOS 对话层＋菜单首项也是
                // 「管理频道」进频道名单页，并非当前频道设置——此前按
                // 「对话层=频道设置」的旧判断分层，与 iOS 实屏不符。
                firstLabel = "管理频道"
                firstAction = { showChannelManagementList() }
            }
        }
        val popupBody = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = UiKit.rounded(this@MainActivity, R.color.surface, 20)
            clipToOutline = true
        }
        val popup = PopupWindow(
            popupBody,
            UiKit.dp(this, 252),
            ViewGroup.LayoutParams.WRAP_CONTENT,
            true,
        ).apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            elevation = UiKit.dp(this@MainActivity, 12).toFloat()
            isOutsideTouchable = true
        }
        val menuItems = listOf(
            Triple(firstLabel, R.drawable.ic_channel_manage, firstAction),
            Triple("新建频道", R.drawable.ic_hash, { showCreateChannelPage() }),
            Triple("发起私聊", R.drawable.ic_team, {
                // 全量对齐批（2.3）：与 iOS 同式——开「发起私聊」sheet
                // （当前频道成员选人＋确定），不再跳私聊分段列表页。
                showStartDmSheet()
            }),
            Triple("打开消息中心", R.drawable.ic_channel_inbox, {
                showEntry(DrawerRouter.ID_MESSAGE_CENTER)
            }),
        )
        menuItems.forEachIndexed { index, (label, iconRes, action) ->
            if (index > 0) {
                popupBody.addView(View(this).apply {
                    setBackgroundColor(UiKit.color(this@MainActivity, R.color.divider))
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        UiKit.dp(this@MainActivity, 1),
                    )
                })
            }
            popupBody.addView(
                UiKit.horizontal(this).apply {
                    setPadding(
                        UiKit.dp(this@MainActivity, 18), 0,
                        UiKit.dp(this@MainActivity, 18), 0,
                    )
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        UiKit.dp(this@MainActivity, 48),
                    )
                    isClickable = true
                    isFocusable = true
                    addView(UiKit.icon(this@MainActivity, iconRes, 22, R.color.text_primary))
                    addView(UiKit.text(this@MainActivity, label, 17f, R.color.text_primary).apply {
                        layoutParams = LinearLayout.LayoutParams(
                            0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f,
                        )
                        setPadding(UiKit.dp(this@MainActivity, 14), 0, 0, 0)
                    })
                    setOnClickListener {
                        popup.dismiss()
                        action()
                    }
                },
            )
        }
        popup.showAsDropDown(
            anchor,
            anchor.width - UiKit.dp(this, 252),
            UiKit.dp(this, 8),
        )
    }

    /**
     * 新建频道整页：对齐 iOS 238 sheet 的底部大页、居中导航标题、文字动作
     * 和白色圆角名称框（预填「本地频道」）。云端可用时带「放在」分段
     * （本机/云端，默认当前层）。创建仍走 [createChannelOnLayer]；改名
     * 仍走原对话框，不动。页头菜单与列表空态钮都直达本页。
     */
    private fun showCreateChannelPage() {
        val cloudAvailable = hasSavedPlatformToken() && resolvedPlatformHost().isNotBlank()
        var chosenLayer = currentChannelLayer()
        if (chosenLayer == "cloud" && !cloudAvailable) chosenLayer = "local"
        val dialog = android.app.Dialog(this)
        dialog.requestWindowFeature(android.view.Window.FEATURE_NO_TITLE)
        val root = UiKit.vertical(this).apply {
            setBackgroundResource(R.drawable.bg_channel_sheet)
        }
        val nameInput = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_TEXT
            minLines = 1
            maxLines = 1
            textSize = 16f
            // 全量对齐批（3.2）：清空后显示占位「频道名称」（与 iOS 同文）。
            hint = "频道名称"
            setText("本地频道")
            setSelection(text.length)
            setBackgroundResource(R.drawable.bg_channel_input)
            setPadding(dp(20), dp(10), dp(20), dp(10))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply {
                leftMargin = dp(20)
                rightMargin = dp(20)
            }
        }
        // 顶栏：取消／标题／创建，与 iOS 新建频道 sheet 的导航栏对齐。
        val topBar = UiKit.horizontal(this).apply {
            gravity = android.view.Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(6), dp(16), 0)
        }
        topBar.addView(
            UiKit.text(this, "取消", 16f, R.color.text_primary).apply {
                setTextColor(ContextCompat.getColor(this@MainActivity, R.color.channel_accent))
                setPadding(0, dp(8), 0, dp(8))
                minimumWidth = dp(44)
                minimumHeight = dp(44)
                gravity = android.view.Gravity.CENTER_VERTICAL or android.view.Gravity.START
                setOnClickListener { dialog.dismiss() }
            },
        )
        topBar.addView(
            UiKit.text(this, "新建频道", 20f, R.color.text_primary, bold = true).apply {
                gravity = android.view.Gravity.CENTER
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            },
        )
        val createBtn = UiKit.text(this, "创建", 16f, R.color.text_primary, bold = true).apply {
            setTextColor(ContextCompat.getColor(this@MainActivity, R.color.channel_accent))
            setPadding(0, dp(8), 0, dp(8))
            minimumWidth = dp(44)
            minimumHeight = dp(44)
            gravity = android.view.Gravity.CENTER_VERTICAL or android.view.Gravity.END
            setOnClickListener {
                val name = nameInput.text.toString().trim()
                if (name.isEmpty()) {
                    toast("频道名称不能为空。")
                } else {
                    createChannelOnLayer(chosenLayer, name)
                    dialog.dismiss()
                }
            }
        }
        topBar.addView(createBtn)
        // 名称为空时「创建」置灰（iOS 同态：空名不可创建的外观先行）。
        nameInput.addTextChangedListener(object : android.text.TextWatcher {
            override fun afterTextChanged(s: android.text.Editable?) {
                val empty = s?.toString()?.trim().isNullOrEmpty()
                createBtn.isEnabled = !empty
                createBtn.setTextColor(
                    ContextCompat.getColor(
                        this@MainActivity,
                        if (empty) R.color.text_tertiary else R.color.channel_accent,
                    ),
                )
            }

            override fun beforeTextChanged(
                s: CharSequence?,
                start: Int,
                count: Int,
                after: Int,
            ) = Unit

            override fun onTextChanged(
                s: CharSequence?,
                start: Int,
                before: Int,
                count: Int,
            ) = Unit
        })
        root.addView(topBar)
        root.addView(
            UiKit.text(this, "频道", 13f, R.color.text_secondary, bold = true).apply {
                setPadding(dp(40), dp(24), dp(16), dp(6))
            },
        )
        root.addView(nameInput)
        if (cloudAvailable) {
            root.addView(
                UiKit.text(this, "放在", 13f, R.color.text_secondary, bold = true).apply {
                    setPadding(dp(40), dp(20), dp(16), dp(6))
                },
            )
            val track = UiKit.horizontal(this).apply {
                setBackgroundResource(R.drawable.bg_segment_track)
                setPadding(dp(2), dp(2), dp(2), dp(2))
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply {
                    leftMargin = dp(20)
                    rightMargin = dp(20)
                }
            }
            lateinit var localSeg: TextView
            lateinit var cloudSeg: TextView
            fun refreshLayerSegs() {
                listOf(localSeg to "local", cloudSeg to "cloud").forEach { (view, layer) ->
                    val active = chosenLayer == layer
                    if (active) {
                        view.setBackgroundResource(R.drawable.bg_segment_active)
                    } else {
                        view.background = null
                    }
                    view.setTypeface(
                        null,
                        if (active) {
                            android.graphics.Typeface.BOLD
                        } else {
                            android.graphics.Typeface.NORMAL
                        },
                    )
                }
            }
            fun layerSegment(label: String, layer: String): TextView =
                UiKit.text(this, label, 13f, R.color.text_primary).apply {
                    gravity = android.view.Gravity.CENTER
                    setPadding(dp(14), dp(6), dp(14), dp(6))
                    layoutParams = LinearLayout.LayoutParams(
                        0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f,
                    )
                    setOnClickListener {
                        chosenLayer = layer
                        refreshLayerSegs()
                    }
                }
            localSeg = layerSegment("本机", "local")
            cloudSeg = layerSegment("云端", "cloud")
            track.addView(localSeg)
            track.addView(cloudSeg)
            root.addView(track)
            refreshLayerSegs()
        }
        dialog.setContentView(root)
        dialog.show()
        dialog.window?.let { window ->
            window.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            window.setGravity(android.view.Gravity.BOTTOM)
            window.setLayout(
                android.view.WindowManager.LayoutParams.MATCH_PARENT,
                resources.displayMetrics.heightPixels - dp(30),
            )
        }
    }

    /** 管理操作的目标端点（当前频道 = 已保存的当前选择）；未连接时如实提示。 */
    private fun requireChannelEndpoint(): Pair<String, String>? {
        val endpoint = teamChannelEndpoint()
        if (endpoint == null) toast("频道未连接；未执行管理操作。")
        return endpoint
    }

    /** 新建频道／改名共用对话框（237：新建预填「本地频道」；云端已配置时带「放在：本机/云端」，新建即落入新频道）。 */
    private fun showChannelNameDialog(create: Boolean, targetChannelId: String? = null) {
        val channelId = if (create) null else (targetChannelId ?: requireChannelEndpoint()?.second ?: return)
        val input = EditText(this).apply {
            hint = if (create) "频道名称" else "新频道名称"
            if (create) {
                setText("本地频道")
                setSelection(text.length)
            }
        }
        if (!create) {
            AlertDialog.Builder(this).setTitle("修改频道名称").setView(input)
                .setNegativeButton("取消", null).setPositiveButton("保存") { _, _ ->
                    val name = input.text.toString().trim()
                    if (name.isBlank()) { toast("频道名称不能为空。"); return@setPositiveButton }
                    performChannelManagement { it.renameChannel(channelId!!, name) }
                }.show()
            return
        }
        val cloudAvailable = hasSavedPlatformToken() && resolvedPlatformHost().isNotBlank()
        if (!cloudAvailable) {
            AlertDialog.Builder(this).setTitle("新建频道").setView(input)
                .setNegativeButton("取消", null).setPositiveButton("创建") { _, _ ->
                    val name = input.text.toString().trim()
                    if (name.isBlank()) { toast("频道名称不能为空。"); return@setPositiveButton }
                    createChannelOnLayer(currentChannelLayer(), name)
                }.show()
            return
        }
        var chosenLayer = currentChannelLayer()
        val chipLocal = UiKit.text(this, "本机", 13f, R.color.text_primary, bold = true)
        val chipCloud = UiKit.text(this, "云端", 13f, R.color.text_primary, bold = true)
        fun styleChips() {
            chipLocal.setBackgroundResource(
                if (chosenLayer == "local") R.drawable.bg_chip_accent else R.drawable.bg_chip,
            )
            chipCloud.setBackgroundResource(
                if (chosenLayer == "cloud") R.drawable.bg_chip_accent else R.drawable.bg_chip,
            )
        }
        chipLocal.apply {
            setPadding(dp(14), dp(7), dp(14), dp(7))
            setOnClickListener { chosenLayer = "local"; styleChips() }
        }
        chipCloud.apply {
            setPadding(dp(14), dp(7), dp(14), dp(7))
            setOnClickListener { chosenLayer = "cloud"; styleChips() }
        }
        styleChips()
        val layerRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(20), dp(6), dp(20), 0)
            addView(chipLocal)
            addView(chipCloud)
        }
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(input)
            addView(
                UiKit.text(this@MainActivity, "放在", 12f, R.color.text_tertiary).apply {
                    setPadding(dp(20), dp(10), dp(20), 0)
                },
            )
            addView(layerRow)
        }
        AlertDialog.Builder(this).setTitle("新建频道").setView(container)
            .setNegativeButton("取消", null).setPositiveButton("创建") { _, _ ->
                val name = input.text.toString().trim()
                if (name.isBlank()) { toast("频道名称不能为空。"); return@setPositiveButton }
                createChannelOnLayer(chosenLayer, name)
            }.show()
    }

    /** 归档／取消归档（批三 7.8 对齐：即时生效、无二次确认；函数名沿用，三个调用点不变）。 */
    private fun confirmArchiveChannel(channelId: String, archived: Boolean) {
        requireChannelEndpoint() ?: return
        performChannelManagement { it.setChannelArchived(channelId, !archived) }
    }

    /** 添加成员（批三 7.5：候选池 = 本机已注册的全部 Agent——设备／平台／云端，不再只限平台型；排除已在频道内的，零配置下也不再是死路）。 */
    private fun addChannelMember(channelId: String) {
        requireChannelEndpoint() ?: return
        val inChannel = teamChannelChannelsCache.firstOrNull { it.id == channelId }
            ?.participantDetails?.map { it.agentId }?.toSet().orEmpty()
        // 候选池与 iOS 同口径：本机已注册 Agent ∪ 各频道已知参与者（本地台账
        // 成员如验收成员只在频道参与者名单里、不在 Agent 注册表里，只取注册表
        // 会让零配置下永远无成员可加）。
        val pool = LinkedHashMap<String, String>()
        try { agentStore.listAgents() } catch (_: Exception) { emptyList() }
            .forEach { pool[it.agentId] = it.displayName }
        teamChannelChannelsCache.forEach { channel ->
            channel.participantDetails.forEach { participant ->
                if (!participant.isSelf && participant.agentId !in pool) {
                    pool[participant.agentId] = participant.agentName
                }
            }
        }
        val candidates = pool.entries
            .filter { it.key !in inChannel }
            .map { (agentId, displayName) -> agentId to displayName }
        if (candidates.isEmpty()) { toast("没有可添加的成员。"); return }
        ListDialog.show(this, "选择要添加的成员", null, candidates.map { it.second }) { index ->
            performChannelManagement { transport ->
                transport.addChannelMember(channelId, candidates[index].first)
            }
        }
    }

    /** 移除成员（名单取目标频道参与者明细；确认文案与 iOS 同字）。 */
    private fun removeChannelMember(channelId: String) {
        requireChannelEndpoint() ?: return
        val members = teamChannelChannelsCache.firstOrNull { it.id == channelId }
            ?.participantDetails?.filterNot { it.isSelf }.orEmpty()
        if (members.isEmpty()) { toast("当前没有可见的频道成员可移除。创建者不可移除。"); return }
        ListDialog.show(this, "选择要移除的成员", "创建者不可移除；当前无法可靠识别创建者，如服务端拒绝会显示真实原因。", members.map { it.agentName }) { index ->
            val member = members[index]
            AlertDialog.Builder(this).setTitle("移除频道成员？")
                .setMessage("确定将 ${member.agentName} 移出此频道？")
                .setNegativeButton("取消", null)
                .setPositiveButton("移除") { _, _ ->
                    performChannelManagement { it.removeChannelMember(channelId, member.agentId) }
                }.show()
        }
    }

    /** 设置成员角色（名单取目标频道参与者明细；仅频道 owner 可改，服务端校验）。 */
    private fun setChannelMemberRole(channelId: String) {
        requireChannelEndpoint() ?: return
        val members = teamChannelChannelsCache.firstOrNull { it.id == channelId }
            ?.participantDetails?.filterNot { it.isSelf }.orEmpty()
        if (members.isEmpty()) { toast("当前频道没有可设置角色的成员。"); return }
        val roleNames = listOf("owner" to "创建者", "coordinator" to "协调员", "member" to "成员")
        ListDialog.show(this, "选择要设置角色的成员", "只有频道 owner 能改角色；最后一个 owner 不能被降级。", members.map { mm ->
            mm.agentName + "（当前：" + (roleNames.firstOrNull { it.first == mm.role }?.second ?: mm.role) + "）"
        }) { index ->
            val member = members[index]
            ListDialog.show(this, "设置 ${member.agentName} 的角色", null, roleNames.map { it.second }) { roleIndex ->
                val newRole = roleNames[roleIndex].first
                if (newRole == member.role) { toast("已经是这个角色了。"); return@show }
                // 批三（7.6）：对齐 iOS——选完即生效，无二次确认。
                performChannelManagement { it.setChannelMemberRole(channelId, member.agentId, newRole) }
            }
        }
    }

    /** 删除频道：机主就是 owner，App 本机机主身份删云端/本地频道均放行。 */
    private fun deleteChannel(channelId: String) {
        requireChannelEndpoint() ?: return
        val local = currentChannelLayer() == "local"
        if (!ChannelDeleteRules.canDelete(isMachineOwner = true, role = null, isLocal = local)) return
        AlertDialog.Builder(this).setTitle("确定删除频道？")
            .setMessage(ChannelDeleteRules.confirmationMessage(isLocal = local))
            .setNegativeButton("取消", null)
            .setPositiveButton("删除频道") { _, _ ->
                performChannelManagement { it.deleteChannel(channelId) }
            }.show()
    }

    /** 删除私聊：二次确认后走服务端/本地账本真删（DM 本身是频道，
     * 与 iOS 删除私聊同口径）；成功才本地隐藏并刷新，失败保留并报错。 */
    private fun confirmDeleteDm(dmId: String, onDeleted: () -> Unit = {}) {
        AlertDialog.Builder(this).setTitle("确定删除私聊？")
            .setMessage("将删除这个私聊，删除无法撤销，重启或重新拉取后不会再出现。想保留消息以后看，请改用归档私聊。")
            .setNegativeButton("取消", null)
            .setPositiveButton("删除私聊") { _, _ ->
                val host = if (localPanelChannels().any { it.id == dmId }) {
                    LocalPlatform.LOCAL_HOST
                } else {
                    teamChannelEndpoint()?.first
                }
                if (host == null) { toast("频道未连接；私聊未删除。"); return@setPositiveButton }
                val transport = PlatformChannelMcpTransport(
                    tokenProvider = channelTokenProvider(host),
                    endpoint = PlatformAgent.mcpEndpoint(host),
                )
                Thread {
                    val result = try {
                        transport.deleteChannel(dmId)
                        teamChannelClosedDmIds += dmId
                        if (teamChannelActiveId == dmId) teamChannelListMode = true
                        "私聊已删除。"
                    } catch (e: Exception) {
                        "删除私聊失败：${(e.message ?: e.javaClass.simpleName).take(180)}"
                    }
                    runOnUiThread {
                        teamChannelNotice = result; toast(result)
                        onDeleted(); refreshTeamChannel()
                    }
                }.start()
            }.show()
    }

    /** 创建入帖 Webhook（原菜单同逻辑：服务端返回地址路径＋一次性密钥＋签名说明）。 */
    private fun createChannelWebhook(channelId: String) {
        val (host, _) = requireChannelEndpoint() ?: return
        Thread {
            try {
                val result = teamChannelTransport(host).createChannelWebhook(channelId)
                // 服务端真实返回：url_path（复数 channel-webhooks）＋
                // secret（只此一次）＋签名说明；没有 token 字段。
                val urlPath = result.optString("url_path", "")
                val secret = result.optString("secret", "")
                val signature = result.optString("signature", "")
                runOnUiThread {
                    AlertDialog.Builder(this)
                        .setTitle("频道 Webhook 已创建")
                        .setMessage(
                            "入帖地址路径：$urlPath\n" +
                                "密钥（只显示这一次，请自行保存）：$secret\n" +
                                signature + "\n" +
                                "外部系统 POST {\"text\": \"…\"} 到平台地址加该路径即可入帖；密钥只显示这一次，请妥善保存。",
                        )
                        .setPositiveButton("好", null)
                        .show()
                }
            } catch (e: Exception) {
                teamChannelNotice =
                    "建 Webhook 失败：${(e.message ?: e.javaClass.simpleName).take(200)}"
                runOnUiThread { refreshTeamChannel() }
            }
        }.start()
    }

    /** 管理 Webhook：列表＋删除（原菜单同逻辑；secret 不回显，丢了删掉重建）。 */
    private fun manageChannelWebhooks(channelId: String) {
        val (host, _) = requireChannelEndpoint() ?: return
        Thread {
            try {
                val result = teamChannelTransport(host).listChannelWebhooks(channelId)
                val hooks = result.optJSONArray("webhooks")
                val items = mutableListOf<Pair<String, String>>()
                if (hooks != null) {
                    for (i in 0 until hooks.length()) {
                        val h = hooks.optJSONObject(i) ?: continue
                        val id = h.optString("webhook_id", "")
                        if (id.isBlank()) continue
                        val name = h.optString("name", "").ifBlank { id }
                        items += id to "$name（建于 ${h.optString("created_at", "")}）"
                    }
                }
                runOnUiThread {
                    if (items.isEmpty()) {
                        toast("本频道还没有 Webhook。")
                        return@runOnUiThread
                    }
                    ListDialog.show(this, "管理 Webhook", "点一个可删除；删除后原地址立即失效。", items.map { it.second }) { index ->
                        val (hookId, label) = items[index]
                        AlertDialog.Builder(this).setTitle("删除这个 Webhook？")
                            .setMessage(label)
                            .setNegativeButton("取消", null)
                            .setPositiveButton("删除") { _, _ ->
                                performChannelManagement { it.deleteChannelWebhook(channelId, hookId) }
                            }.show()
                    }
                }
            } catch (e: Exception) {
                teamChannelNotice =
                    "取 Webhook 列表失败：${(e.message ?: e.javaClass.simpleName).take(200)}"
                runOnUiThread { refreshTeamChannel() }
            }
        }.start()
    }

    /** 启动恢复入站 Webhook 本机监听（端口存 console_prefs，未设不开）。 */
    private fun restoreWebhookListener() {
        val prefs = getSharedPreferences("console_prefs", MODE_PRIVATE)
        if (!prefs.contains(ConsoleScreenController.KEY_WEBHOOK_PORT)) return
        val port = prefs.getInt(
            ConsoleScreenController.KEY_WEBHOOK_PORT,
            WebhookPageRules.DEFAULT_PORT,
        )
        if (!WebhookPageRules.isValidPort(port)) return
        Thread {
            try {
                LocalPlatform.serviceOrNull()?.startWebhookListener(port)
            } catch (e: Exception) {
                runOnUiThread {
                    toast(
                        "Webhook 监听端口 $port 开启失败：" +
                            (e.message ?: e.javaClass.simpleName).take(120),
                    )
                }
            }
        }.start()
    }

    /**
     * 入站 POST 地址：本地层走本机监听（局域网 IP:端口 + url_path）；
     * 远程平台走平台根地址 + url_path。url_path 以服务端返回为准。
     */
    private fun webhookPostAddress(host: String, urlPath: String, port: Int): String {
        val path = if (urlPath.startsWith("/")) urlPath else "/$urlPath"
        return if (LocalPlatform.isLocalHost(host)) {
            "http://${lanIpv4Address() ?: "127.0.0.1"}:$port$path"
        } else {
            normalizedConsolePlatformRoot().ifBlank { host.trimEnd('/') } + path
        }
    }

    /**
     * 控制 → Webhook 页动作接线：入站 create/list/delete 与出站登记
     * 全走既有 [teamChannelTransport]；创建入站时同步开本机监听并
     * 记住端口（重启恢复）。回调一律回 UI 线程，失败原文透出。
     */
    private fun webhookConsoleActions(): WebhookActions = object : WebhookActions {
        override fun channels(): List<WebhookChannelOption> =
            teamChannelChannelsCache
                .filter { it.kind != "dm" && !it.archived }
                .map { WebhookChannelOption(it.id, it.name.ifBlank { it.id }) }

        override fun refreshChannels(done: () -> Unit) {
            val endpoint = teamChannelEndpoint()
            if (endpoint == null) {
                done()
                return
            }
            Thread {
                try {
                    teamChannelChannelsCache =
                        teamChannelTransport(endpoint.first).listChannels()
                } catch (_: Exception) {
                    // 拉不到保留旧缓存；页面如实显示暂无/旧列表。
                }
                runOnUiThread { done() }
            }.start()
        }

        override fun listInbound(
            channelId: String,
            done: (List<WebhookRegistration>, String?) -> Unit,
        ) {
            val endpoint = teamChannelEndpoint()
            if (endpoint == null) {
                done(emptyList(), "频道还没配好")
                return
            }
            val host = endpoint.first
            val port = getSharedPreferences("console_prefs", MODE_PRIVATE).getInt(
                ConsoleScreenController.KEY_WEBHOOK_PORT,
                WebhookPageRules.DEFAULT_PORT,
            )
            Thread {
                try {
                    val result = teamChannelTransport(host).listChannelWebhooks(channelId)
                    val hooks = result.optJSONArray("webhooks")
                    val items = mutableListOf<WebhookRegistration>()
                    if (hooks != null) {
                        for (i in 0 until hooks.length()) {
                            val hook = hooks.optJSONObject(i) ?: continue
                            val id = hook.optString("webhook_id", "")
                            if (id.isBlank()) continue
                            items += WebhookRegistration(
                                id = id,
                                name = hook.optString("name", "").ifBlank { id },
                                postAddress = webhookPostAddress(
                                    host,
                                    hook.optString(
                                        "url_path",
                                        "/api/open/v1/channel-webhooks/$id",
                                    ),
                                    port,
                                ),
                            )
                        }
                    }
                    runOnUiThread { done(items, null) }
                } catch (e: Exception) {
                    val message = (e.message ?: e.javaClass.simpleName).take(200)
                    runOnUiThread { done(emptyList(), message) }
                }
            }.start()
        }

        override fun createInbound(
            channelId: String,
            name: String,
            port: Int,
            done: (WebhookCreated?, String?) -> Unit,
        ) {
            val endpoint = teamChannelEndpoint()
            if (endpoint == null) {
                done(null, "频道还没配好")
                return
            }
            val host = endpoint.first
            Thread {
                try {
                    val result = teamChannelTransport(host)
                        .createChannelWebhook(channelId, name)
                    getSharedPreferences("console_prefs", MODE_PRIVATE).edit()
                        .putInt(ConsoleScreenController.KEY_WEBHOOK_PORT, port)
                        .apply()
                    var listenerNote = ""
                    try {
                        LocalPlatform.serviceOrNull()?.startWebhookListener(port)
                    } catch (e: Exception) {
                        listenerNote = "本机监听端口 $port 开启失败：" +
                            (e.message ?: e.javaClass.simpleName).take(120)
                    }
                    val created = WebhookCreated(
                        postAddress = webhookPostAddress(
                            host,
                            result.optString("url_path", ""),
                            port,
                        ),
                        secretValue = result.optString("secret", ""),
                        signatureNote = listOf(
                            result.optString("signature", ""),
                            listenerNote,
                        ).filter { it.isNotBlank() }.joinToString("\n"),
                    )
                    runOnUiThread { done(created, null) }
                } catch (e: Exception) {
                    val message = (e.message ?: e.javaClass.simpleName).take(200)
                    runOnUiThread { done(null, message) }
                }
            }.start()
        }

        override fun deleteInbound(
            channelId: String,
            webhookId: String,
            done: (String?) -> Unit,
        ) {
            val endpoint = teamChannelEndpoint()
            if (endpoint == null) {
                done("频道还没配好")
                return
            }
            val host = endpoint.first
            Thread {
                try {
                    teamChannelTransport(host).deleteChannelWebhook(channelId, webhookId)
                    runOnUiThread { done(null) }
                } catch (e: Exception) {
                    val message = (e.message ?: e.javaClass.simpleName).take(200)
                    runOnUiThread { done(message) }
                }
            }.start()
        }

        override fun registerOutbound(
            name: String,
            url: String,
            port: Int?,
            eventScopes: List<String>,
            done: (String?, String?) -> Unit,
        ) {
            val endpoint = teamChannelEndpoint()
            if (endpoint == null) {
                done(null, "频道还没配好")
                return
            }
            val host = endpoint.first
            Thread {
                try {
                    val result = teamChannelTransport(host).registerOutboundWebhook(
                        name = name,
                        webhookUrl = url,
                        port = port,
                        eventScopes = eventScopes,
                    )
                    val generated = result.optString("generated_secret", "")
                    val detail = buildString {
                        append("出站登记已提交（席位 ${result.optString("agent_id", "")}）。")
                        if (generated.isNotBlank()) {
                            append("\n签名密钥（只显示这一次，请配到接收方）：")
                            append(generated)
                        }
                    }
                    runOnUiThread { done(detail, null) }
                } catch (e: Exception) {
                    val message = (e.message ?: e.javaClass.simpleName).take(200)
                    runOnUiThread { done(null, message) }
                }
            }.start()
        }
    }

    /** 通知档归一（与 iOS 同词）：全部消息/仅@我/静音；旧值（全部/免打扰）读时迁移。 */
    private fun normalizeNotifyMode(raw: String?): String = when (raw) {
        "仅@我" -> "仅@我"
        "静音", "免打扰" -> "静音"
        else -> "全部消息"
    }

    /** 逐频道通知档（本机偏好）：控制器成员行、频道/私聊设置页、列表长按共用一处写。 */
    private fun setChannelNotifyMode(channelId: String, mode: String) {
        getSharedPreferences("team_channel_prefs", MODE_PRIVATE)
            .edit().putString("notify_$channelId", mode).apply()
        teamChannelNotice =
            if (channelId == activeTeamChannelId()) "本频道通知：$mode" else "通知已设为：$mode"
        refreshTeamChannel()
    }

    /** 通知档说明文案（iOS 通知设置节同文案，随当前档位显示一行）。 */
    private fun notifyModePrompt(mode: String): String = when (mode) {
        "仅@我" -> "仅接收提及我的消息通知与未读提醒"
        "静音" -> "不接收通知，不计入未读提醒"
        else -> "接收所有新消息通知与未读计数"
    }

    /**
     * 频道设置页（对齐 iOS「管理频道 → 频道设置」分节结构）：频道信息
     * （名称内嵌字段／频道性质/成员总数行）／通知设置（三档分段控件＋
     * 随档位说明一行）／入帖 Webhook／频道成员（逐个列出）四节。
     * 所有管理动作按传入的频道 id 执行，不再只认当前频道。
     */
    private fun showChannelSettings(channelId: String) {
        if (teamChannelEndpoint() == null) {
            toast("频道未连接；没有可管理的频道。")
            return
        }
        val summary = teamChannelChannelsCache.firstOrNull { it.id == channelId }
        val channelName = summary?.name?.takeIf { it.isNotBlank() } ?: "频道"
        val archived = summary?.archived == true
        val memberTotal = summary?.participantDetails?.size?.takeIf { it > 0 }
            ?: summary?.participantIds?.size ?: 0
        val notifyMode = normalizeNotifyMode(
            getSharedPreferences("team_channel_prefs", MODE_PRIVATE)
                .getString("notify_$channelId", null),
        )

        // 全量对齐批（§7）：居中对话框改底部 sheet，与 iOS 频道设置同构——
        // 名称内嵌字段＋「保存名称」、通知三段控件、成员逐个内嵌列出
        // （各自改角色/移除）；去掉频道 ID 行与「管理 Webhook」行。
        lateinit var dialog: android.app.Dialog
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(
                UiKit.dp(this@MainActivity, 20), UiKit.dp(this@MainActivity, 8),
                UiKit.dp(this@MainActivity, 20), UiKit.dp(this@MainActivity, 16),
            )
        }
        fun sectionHeader(label: String) {
            container.addView(
                UiKit.text(this, label, 13f, R.color.text_secondary, bold = true).apply {
                    setPadding(0, UiKit.dp(this@MainActivity, 16), 0, UiKit.dp(this@MainActivity, 4))
                },
            )
        }
        fun infoLine(text: String) {
            container.addView(
                UiKit.text(this, text, 12f, R.color.text_tertiary).apply {
                    setPadding(0, UiKit.dp(this@MainActivity, 2), 0, UiKit.dp(this@MainActivity, 2))
                },
            )
        }
        fun actionRow(label: String, colorRes: Int = R.color.text_primary, onClick: () -> Unit) {
            container.addView(
                UiKit.text(this, label, 15f, colorRes).apply {
                    setPadding(0, UiKit.dp(this@MainActivity, 11), 0, UiKit.dp(this@MainActivity, 11))
                    setOnClickListener {
                        dialog.dismiss()
                        onClick()
                    }
                },
            )
        }

        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
        }
        topBar.addView(
            UiKit.text(this, "频道设置", 20f, R.color.text_primary, bold = true).apply {
                layoutParams = LinearLayout.LayoutParams(
                    0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f,
                )
            },
        )
        topBar.addView(
            UiKit.text(this, "完成", 16f, R.color.text_primary, bold = true).apply {
                setTextColor(ContextCompat.getColor(this@MainActivity, R.color.channel_accent))
                setPadding(0, dp(8), 0, dp(8))
                minimumWidth = dp(44)
                minimumHeight = dp(44)
                gravity = android.view.Gravity.CENTER_VERTICAL or android.view.Gravity.END
                setOnClickListener { dialog.dismiss() }
            },
        )
        container.addView(topBar)

        sectionHeader("频道信息")
        val nameInput = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_TEXT
            minLines = 1
            maxLines = 1
            textSize = 16f
            setText(channelName)
            setSelection(text.length)
            setBackgroundResource(R.drawable.bg_channel_input)
            setPadding(dp(20), dp(10), dp(20), dp(10))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            )
        }
        container.addView(nameInput)
        val saveNameBtn = UiKit.text(this, "保存名称", 15f, R.color.text_primary, bold = true).apply {
            setPadding(0, UiKit.dp(this@MainActivity, 11), 0, UiKit.dp(this@MainActivity, 4))
        }
        fun refreshSaveName() {
            val ready = nameInput.text.toString().trim()
                .let { it.isNotEmpty() && it != channelName }
            saveNameBtn.isEnabled = ready
            saveNameBtn.setTextColor(
                ContextCompat.getColor(
                    this@MainActivity,
                    if (ready) R.color.channel_accent else R.color.text_tertiary,
                ),
            )
        }
        saveNameBtn.setOnClickListener {
            val name = nameInput.text.toString().trim()
            if (name.isEmpty()) {
                toast("频道名称不能为空。")
                return@setOnClickListener
            }
            dialog.dismiss()
            performChannelManagement { it.renameChannel(channelId, name) }
        }
        nameInput.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun afterTextChanged(s: android.text.Editable?) { refreshSaveName() }
        })
        container.addView(saveNameBtn)
        refreshSaveName()
        infoLine("频道性质：公开频道")
        infoLine("成员总数：$memberTotal 人")
        actionRow(if (archived) "取消归档" else "归档频道") { confirmArchiveChannel(channelId, archived) }
        actionRow("删除频道", R.color.danger) { deleteChannel(channelId) }
        infoLine(ChannelDeleteRules.infoLine(isLocal = currentChannelLayer() == "local"))
        sectionHeader("通知设置")
        var currentNotifyMode = notifyMode
        val notifyPrompt = UiKit.text(this, notifyModePrompt(currentNotifyMode), 12f, R.color.text_tertiary).apply {
            setPadding(0, UiKit.dp(this@MainActivity, 6), 0, 0)
        }
        val notifyTrack = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setBackgroundResource(R.drawable.bg_segment_track)
            setPadding(dp(2), dp(2), dp(2), dp(2))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            )
        }
        val notifySegs = mutableListOf<TextView>()
        fun refreshNotifySegs() {
            notifySegs.forEach { view ->
                val active = view.text.toString() == currentNotifyMode
                if (active) {
                    view.setBackgroundResource(R.drawable.bg_segment_active)
                } else {
                    view.background = null
                }
                view.setTypeface(
                    null,
                    if (active) android.graphics.Typeface.BOLD else android.graphics.Typeface.NORMAL,
                )
            }
            notifyPrompt.text = notifyModePrompt(currentNotifyMode)
        }
        listOf("全部消息", "仅@我", "静音").forEach { mode ->
            val seg = UiKit.text(this, mode, 13f, R.color.text_primary).apply {
                gravity = android.view.Gravity.CENTER
                setPadding(dp(14), dp(6), dp(14), dp(6))
                layoutParams = LinearLayout.LayoutParams(
                    0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f,
                )
                setOnClickListener {
                    if (currentNotifyMode != mode) {
                        currentNotifyMode = mode
                        refreshNotifySegs()
                        setChannelNotifyMode(channelId, mode)
                    }
                }
            }
            notifySegs += seg
            notifyTrack.addView(seg)
        }
        container.addView(notifyTrack)
        container.addView(notifyPrompt)
        refreshNotifySegs()
        sectionHeader("入帖 Webhook")
        actionRow("创建入帖 Webhook") { createChannelWebhook(channelId) }
        sectionHeader("频道成员")
        actionRow("添加成员") { addChannelMember(channelId) }
        val participants = summary?.participantDetails.orEmpty()
        if (participants.isEmpty()) {
            infoLine("暂无成员明细。")
        }
        participants.forEach { member ->
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = android.view.Gravity.CENTER_VERTICAL
                setPadding(0, UiKit.dp(this@MainActivity, 8), 0, UiKit.dp(this@MainActivity, 8))
            }
            val nameCol = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(
                    0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f,
                )
            }
            nameCol.addView(
                UiKit.text(
                    this,
                    member.agentName.ifBlank { member.agentId } +
                        if (member.isSelf) "（本机）" else "",
                    15f, R.color.text_primary,
                ),
            )
            nameCol.addView(
                UiKit.text(
                    this,
                    channelRoleLabelText(member.role) + when (member.presenceState) {
                        "online" -> " · 在线"
                        "background" -> " · 后台休眠"
                        "offline" -> " · 离线"
                        else -> ""
                    },
                    11f, R.color.text_tertiary,
                ),
            )
            row.addView(nameCol)
            row.addView(
                UiKit.text(this, "改角色", 13f, R.color.accent).apply {
                    setPadding(dp(10), dp(6), dp(10), dp(6))
                    setOnClickListener {
                        dialog.dismiss()
                        setChannelMemberRoleFor(channelId, member.agentId, member.agentName, member.role)
                    }
                },
            )
            // 机主最高权限：只保护机主自己，频道 owner 成员可移除。
            if (member.isSelf) {
                row.addView(
                    UiKit.text(this, "不可移除", 13f, R.color.text_tertiary).apply {
                        setPadding(dp(10), dp(6), 0, dp(6))
                    },
                )
            } else {
                row.addView(
                    UiKit.text(this, "移除", 13f, R.color.danger).apply {
                        setPadding(dp(10), dp(6), 0, dp(6))
                        setOnClickListener {
                            dialog.dismiss()
                            AlertDialog.Builder(this@MainActivity).setTitle("移除频道成员？")
                                .setMessage("确定将 ${member.agentName} 移出此频道？")
                                .setNegativeButton("取消", null)
                                .setPositiveButton("移除") { _, _ ->
                                    performChannelManagement {
                                        it.removeChannelMember(channelId, member.agentId)
                                    }
                                }.show()
                        }
                    },
                )
            }
            container.addView(row)
        }

        val scroll = ScrollView(this).apply { addView(container) }
        val sheetRoot = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundResource(R.drawable.bg_channel_sheet)
            addView(scroll)
        }
        dialog = android.app.Dialog(this)
        dialog.requestWindowFeature(android.view.Window.FEATURE_NO_TITLE)
        dialog.setContentView(sheetRoot)
        dialog.show()
        dialog.window?.let { window ->
            window.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            window.setGravity(android.view.Gravity.BOTTOM)
            window.setLayout(
                android.view.WindowManager.LayoutParams.MATCH_PARENT,
                resources.displayMetrics.heightPixels - dp(30),
            )
        }
    }

    /** 设置指定成员的角色（频道设置页成员行直达；仅频道 owner 可改，服务端校验）。 */
    private fun setChannelMemberRoleFor(
        channelId: String,
        memberId: String,
        memberName: String,
        currentRole: String?,
    ) {
        requireChannelEndpoint() ?: return
        val roleNames = listOf("owner" to "创建者", "coordinator" to "协调员", "member" to "成员")
        ListDialog.show(this, "设置 $memberName 的角色", null, roleNames.map { it.second }) { roleIndex ->
            val newRole = roleNames[roleIndex].first
            if (newRole == currentRole) {
                toast("已经是这个角色了。")
                return@show
            }
            // 批三（7.6）：对齐 iOS——选完即生效，无二次确认。
            performChannelManagement { it.setChannelMemberRole(channelId, memberId, newRole) }
        }
    }

    /** 管理频道（iOS 同构：先出频道名单，行尾标状态，点行进该频道的设置页）。 */
    private fun showChannelManagementList() {
        val channels = teamChannelChannelsCache.filter { it.kind != "dm" }
        if (channels.isEmpty()) {
            toast("暂无频道。")
            return
        }
        val labels = channels.map { ch ->
            "# ${ch.name}" + if (ch.archived) " · 已归档" else " · 活动中"
        }
        ListDialog.show(this, "管理频道", null, labels) { index ->
            showChannelSettings(channels[index].id)
        }
    }

    /**
     * 发起私聊 sheet（全量对齐批 2.3，与 iOS 同式）：顶栏 取消／发起私聊／
     * 确定，分节「当前频道成员」，成员选择行（点开名单选人），说明文案
     * 与 iOS 同文。名单 = 当前频道成员减本机（teamChannelDmCandidates）。
     */
    private fun showStartDmSheet() {
        val candidates = teamChannelDmCandidates()
        if (candidates.isEmpty()) {
            toast("当前频道没有可私聊的成员。")
            return
        }
        var chosen = candidates.first()
        val dialog = android.app.Dialog(this)
        dialog.requestWindowFeature(android.view.Window.FEATURE_NO_TITLE)
        val root = UiKit.vertical(this).apply {
            setBackgroundResource(R.drawable.bg_channel_sheet)
            setPadding(dp(20), dp(8), dp(20), dp(20))
        }
        val topBar = UiKit.horizontal(this).apply {
            gravity = android.view.Gravity.CENTER_VERTICAL
        }
        topBar.addView(
            UiKit.text(this, "取消", 16f, R.color.text_primary).apply {
                setTextColor(ContextCompat.getColor(this@MainActivity, R.color.channel_accent))
                setPadding(0, dp(8), 0, dp(8))
                minimumWidth = dp(44)
                minimumHeight = dp(44)
                gravity = android.view.Gravity.CENTER_VERTICAL or android.view.Gravity.START
                setOnClickListener { dialog.dismiss() }
            },
        )
        topBar.addView(
            UiKit.text(this, "发起私聊", 20f, R.color.text_primary, bold = true).apply {
                gravity = android.view.Gravity.CENTER
                layoutParams = LinearLayout.LayoutParams(
                    0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f,
                )
            },
        )
        topBar.addView(
            UiKit.text(this, "确定", 16f, R.color.text_primary, bold = true).apply {
                setTextColor(ContextCompat.getColor(this@MainActivity, R.color.channel_accent))
                setPadding(0, dp(8), 0, dp(8))
                minimumWidth = dp(44)
                minimumHeight = dp(44)
                gravity = android.view.Gravity.CENTER_VERTICAL or android.view.Gravity.END
                setOnClickListener {
                    dialog.dismiss()
                    teamChannelListMode = false
                    startTeamChannelDm(chosen.agentId)
                }
            },
        )
        root.addView(topBar)
        root.addView(
            UiKit.text(this, "当前频道成员", 13f, R.color.text_secondary, bold = true).apply {
                setPadding(dp(20), dp(20), 0, dp(6))
            },
        )
        val picker = UiKit.horizontal(this).apply {
            gravity = android.view.Gravity.CENTER_VERTICAL
            setPadding(dp(20), dp(10), dp(20), dp(10))
        }
        val pickerLabel = UiKit.text(this, "选择成员", 13f, R.color.text_secondary).apply {
            layoutParams = LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f,
            )
        }
        val pickerValue = UiKit.text(
            this, chosen.displayName + " ⌄", 15f, R.color.text_primary,
        )
        picker.addView(pickerLabel)
        picker.addView(pickerValue)
        picker.setOnClickListener {
            ListDialog.show(
                this, "选择成员", null,
                candidates.map { it.displayName },
                selectedIndex = candidates.indexOf(chosen).coerceAtLeast(0),
            ) { index ->
                chosen = candidates[index]
                pickerValue.text = chosen.displayName + " ⌄"
            }
        }
        root.addView(picker)
        root.addView(
            UiKit.text(this, "名单来自当前频道，已排除本机成员。", 12f, R.color.text_tertiary).apply {
                setPadding(dp(20), dp(6), 0, 0)
            },
        )
        dialog.setContentView(root)
        dialog.show()
        dialog.window?.let { window ->
            window.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            window.setGravity(android.view.Gravity.BOTTOM)
            window.setLayout(
                android.view.WindowManager.LayoutParams.MATCH_PARENT,
                android.view.WindowManager.LayoutParams.WRAP_CONTENT,
            )
        }
    }

    /**
     * 关联现有任务单（全量对齐批，与 iOS「关联任务」sheet 同位）：候选 =
     * 本频道派单任务（内嵌任务服务）；选中即在本频道留一张关联卡
     * （本会话回显，与从频道派发的卡同账）。无候选时如实提示。
     */
    private fun showLinkTasksDialog(sourceMessageId: String = "") {
        val channelId = activeTeamChannelId()
        val tasks = try {
            wherevercode.agent.ui.DispatchTaskClient.listChannelTasks(channelId)
        } catch (_: Exception) {
            emptyList()
        }
        if (tasks.isEmpty()) {
            toast("暂无可关联的任务。")
            return
        }
        ListDialog.show(this, "关联现有任务", null, tasks.map { it.title }) { index ->
            val task = tasks[index]
            // 全量对齐批一：关联卡带任务字段落盘（状态/负责人/轮次/ID），
            // 同频道同任务重复关联只留一张（再关联时刷新快照字段与来源）。
            val card = wherevercode.agent.core.team.ChannelTaskCard(
                goal = task.title,
                createdAtSeconds = System.currentTimeMillis() / 1000.0,
                taskId = task.taskId,
                state = task.state,
                stateLabel = task.stateLabel,
                assigneeName = task.assigneeName,
                round = task.round,
                sourceMessageId = sourceMessageId,
            )
            synchronized(channelTaskCardsByChannel) {
                val list = channelTaskCardsByChannel.getOrPut(channelId) { mutableListOf() }
                val existing = list.indexOfFirst {
                    it.taskId == task.taskId && task.taskId.isNotEmpty()
                }
                if (existing >= 0) {
                    list[existing] = card.copy(
                        createdAtSeconds = list[existing].createdAtSeconds,
                    )
                } else {
                    list += card
                }
            }
            persistChannelTaskCards()
            teamChannelNotice = "已关联任务：${task.title}"
            refreshTeamChannel()
        }
    }

    /** 频道角色中文名（与 iOS channelRoleLabel 同词）。 */
    private fun channelRoleLabelText(role: String?): String = when (role) {
        "owner" -> "创建者"
        "coordinator" -> "协调员"
        "member" -> "成员"
        null -> "私聊"
        else -> role
    }

    /** 私聊设置（iOS 私聊设置同节：私聊信息＋通知设置；通知档与频道共用本机偏好）。 */
    private fun showDmSettings(dmId: String) {
        val summary = teamChannelChannelsCache.firstOrNull { it.id == dmId }
        val peer = summary?.participantDetails?.firstOrNull { !it.isSelf }
        val peerName = peer?.agentName?.takeIf { it.isNotBlank() }
            ?: summary?.name?.takeIf { it.isNotBlank() } ?: "私聊"
        val identity = if (peer?.isAgent == false) "团队成员" else "平台 Agent"
        val notifyMode = normalizeNotifyMode(
            getSharedPreferences("team_channel_prefs", MODE_PRIVATE)
                .getString("notify_$dmId", null),
        )

        lateinit var dialog: AlertDialog
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(
                UiKit.dp(this@MainActivity, 20), UiKit.dp(this@MainActivity, 8),
                UiKit.dp(this@MainActivity, 20), UiKit.dp(this@MainActivity, 8),
            )
        }
        fun sectionHeader(label: String) {
            container.addView(
                UiKit.text(this, label, 13f, R.color.text_secondary, bold = true).apply {
                    setPadding(0, UiKit.dp(this@MainActivity, 16), 0, UiKit.dp(this@MainActivity, 4))
                },
            )
        }
        fun infoLine(text: String) {
            container.addView(
                UiKit.text(this, text, 12f, R.color.text_tertiary).apply {
                    setPadding(0, UiKit.dp(this@MainActivity, 2), 0, UiKit.dp(this@MainActivity, 2))
                },
            )
        }
        fun actionRow(label: String, onClick: () -> Unit) {
            container.addView(
                UiKit.text(this, label, 15f, R.color.text_primary).apply {
                    setPadding(0, UiKit.dp(this@MainActivity, 11), 0, UiKit.dp(this@MainActivity, 11))
                    setOnClickListener {
                        dialog.dismiss()
                        onClick()
                    }
                },
            )
        }

        sectionHeader("私聊信息")
        infoLine("对象姓名：$peerName")
        infoLine("身份类型：$identity")
        infoLine("归属角色：${channelRoleLabelText(peer?.role)}")
        sectionHeader("通知设置")
        listOf("全部消息", "仅@我", "静音").forEach { mode ->
            actionRow(mode + if (mode == notifyMode) " ✓" else "") { setChannelNotifyMode(dmId, mode) }
        }
        infoLine(notifyModePrompt(notifyMode))

        val scroll = ScrollView(this).apply { addView(container) }
        dialog = AlertDialog.Builder(this)
            .setTitle("私聊设置")
            .setView(scroll)
            .setPositiveButton("完成", null)
            .create()
        dialog.show()
    }

    /** 管理调用不改变 feed 生命周期，保持 WS 推送优先与现有轮询兜底。 */
    private fun performChannelManagement(call: (PlatformChannelMcpTransport) -> org.json.JSONObject) {
        val host = teamChannelEndpoint()?.first
        if (host == null) { toast("频道未连接；未执行管理操作。"); return }
        val transport = PlatformChannelMcpTransport(
            tokenProvider = channelTokenProvider(host),
            endpoint = PlatformAgent.mcpEndpoint(host),
        )
        Thread {
            val result = try { call(transport); "频道管理操作已提交。" }
                catch (e: Exception) { "频道管理失败：${(e.message ?: e.javaClass.simpleName).take(180)}" }
            runOnUiThread { teamChannelNotice = result; toast(result); refreshTeamChannel() }
        }.start()
    }
    /** 218 文件分段：kind=file/image/link 三次过滤拉取合并去重（后台线程）。 */
    private fun ensureChannelFilesLoaded() {
        val (host, _) = teamChannelEndpoint() ?: return
        val channelId = activeTeamChannelId()
        if (teamChannelFilesChannelId == channelId && teamChannelFilesLoaded) return
        teamChannelFilesChannelId = channelId
        teamChannelFilesLoaded = false
        Thread {
            try {
                val transport = teamChannelTransport(host)
                val merged = listOf("file", "image", "link")
                    .flatMap { kind -> transport.fetchMessages(channelId, limit = 50, kind = kind) }
                    .distinctBy { it.id }
                    .sortedBy { it.createdAtSeconds }
                if (teamChannelFilesChannelId == channelId) {
                    teamChannelFiles = merged
                    teamChannelFilesLoaded = true
                    refreshTeamChannel()
                }
            } catch (e: Exception) {
                if (teamChannelFilesChannelId == channelId) {
                    teamChannelFilesLoaded = true
                    teamChannelNotice = "频道文件加载失败：${(e.message ?: e.javaClass.simpleName).take(160)}"
                    refreshTeamChannel()
                }
            }
        }.start()
    }

    // ---- 218 深链（路由带 channelId，与 iOS 同语义）----
    // 入口：wherevercode://channel/<id> 的 VIEW intent（冷启动走
    // onCreate、后台走 onNewIntent）与 App 内调用 requestOpenChannel。
    // pending 存 SharedPreferences，登录/连接恢复后由刷新链消费。

    private fun requestOpenChannel(channelId: String) {
        val id = channelId.trim()
        if (id.isEmpty()) return
        getSharedPreferences("team_channel_prefs", MODE_PRIVATE)
            .edit().putString("pending_channel_id", id).apply()
        // 消费在 refreshTeamChannel 的后台线程里做（列表刷新之后）：
        // 未命中时要发探针请求，不能在主线程跑。
        refreshTeamChannel()
    }

    private fun handleChannelDeepLink(intent: Intent?) {
        val data = intent?.data ?: return
        if (data.scheme == "wherevercode" && data.host == "channel") {
            val id = data.pathSegments.firstOrNull().orEmpty()
            if (id.isNotEmpty()) requestOpenChannel(id)
        }
    }

    /**
     * 消费 pending 频道跳转（在 refreshTeamChannel 的后台线程、频道
     * 列表缓存刷新之后调用）：列表里有就直达（频道/私聊按 kind）；
     * 没有按三类异常定性并以提示行告知——格式不对 = 链接无效；
     * 探针被成员/权限类错误拒绝 = 无权限；不存在类错误 = 已删除。
     */
    private fun consumePendingChannelLink() {
        val prefs = getSharedPreferences("team_channel_prefs", MODE_PRIVATE)
        val target = prefs.getString("pending_channel_id", null)?.trim().orEmpty()
        if (target.isEmpty()) return
        val (host, _) = teamChannelEndpoint() ?: return // 未配端点：留待配好后消费
        val summary = teamChannelChannelsCache.firstOrNull { it.id == target }
        if (summary != null) {
            prefs.edit().remove("pending_channel_id").apply()
            teamChannelDmMode = summary.kind == "dm"
            teamChannelActiveId = target
            teamChannelListMode = false
            teamChannelKeepConversation = true
            if (!teamChannelDmMode) saveActiveChannelId(target)
            teamChannelSearchResults = null
            teamChannelBrowseMessages = null
            teamChannelNotice = "已打开频道：${summary.name}"
            startTeamChannelFeed()
            // 深链的落点必须是频道页本身（与消息中心条目打开频道的
            // openMessageCenterEntry 同一条导航路）。
            runOnUiThread { showEntry(DrawerController.ID_TEAM_CHANNEL) }
            return
        }
        if (teamChannelChannelsCache.isEmpty()) return // 列表还没拉到，不定性
        prefs.edit().remove("pending_channel_id").apply()
        val hexOk = target.length == 32 && target.all { it in '0'..'9' || it in 'a'..'f' }
        if (!hexOk) {
            teamChannelNotice = "链接无效：频道 ID 格式不正确。"
            runOnUiThread { showEntry(DrawerController.ID_TEAM_CHANNEL) }
            return
        }
        try {
            teamChannelTransport(host).fetchMessages(target, limit = 1)
            teamChannelNotice = "无法打开该频道：它不在你的频道列表里。"
        } catch (e: Exception) {
            val raw = e.message.orEmpty()
            teamChannelNotice = when {
                raw.contains("member") || raw.contains("成员") ||
                    raw.contains("permission") || raw.contains("权限") ->
                    "无权限：你不是该频道成员。"
                raw.contains("not found") || raw.contains("不存在") ||
                    raw.contains("deleted") || raw.contains("删除") ->
                    "频道不存在或已删除。"
                raw.isBlank() -> "无法打开该频道。"
                else -> raw.take(200)
            }
            runOnUiThread { showEntry(DrawerController.ID_TEAM_CHANNEL) }
        }
    }

    private fun refreshTeamChannel() {
        if (!::teamChannelController.isInitialized) return
        if (teamChannelRefreshRunning) {
            teamChannelRefreshPending = true
            return
        }
        teamChannelRefreshRunning = true
        teamChannelController.render(loadingTeamChannelSnapshot())
        Thread {
            // 频道补全二/三期前置：补发到期定时消息 + 预拉频道列表
            // （失败静默，快照用上一份缓存，不造假列表）。
            try {
                flushDueScheduledPosts()
            } catch (_: Exception) {
            }
            try {
                val endpoint = teamChannelEndpoint()
                if (endpoint != null) {
                    teamChannelChannelsCache = teamChannelTransport(endpoint.first).listChannels()
                    teamChannelListLoaded = true
                    if (!LocalPlatform.isLocalHost(endpoint.first)) {
                        teamChannelCloudCache = teamChannelChannelsCache
                    }
                }
            } catch (_: Exception) {
            }
            // 218 深链：列表就绪后消费待打开频道（切换在快照组装前生效）。
            try {
                consumePendingChannelLink()
            } catch (_: Exception) {
            }
            var snapshot = try {
                buildTeamChannelSnapshot().copy(loading = false)
            } catch (e: Exception) {
                teamChannelNotice =
                    "频道刷新失败：${(e.message ?: e.javaClass.simpleName).take(200)}"
                null
            }
            // 全量对齐批五（4.3）：未连接（STOPPED）且消息缓冲未绑定本
            // 频道时，列表会呈空——iOS 同态下已加载内容照常呈现。此处在
            // 本后台线程一次性直读最新一页回填缓冲（与 feed 同款去重/
            // 排序/上限合并）并重组快照一次；频道本无消息时直读亦为空，
            // 无副作用。
            val snap0 = snapshot
            if (snap0 != null && snap0.configured && !snap0.listMode &&
                snap0.messages.isEmpty() &&
                snap0.connectionState == ChannelConnectionState.STOPPED
            ) {
                try {
                    val ep = teamChannelEndpoint()
                    if (ep != null) {
                        val fetched = teamChannelTransport(ep.first)
                            .fetchMessages(snap0.activeChannelId, limit = 50)
                        if (fetched.isNotEmpty()) {
                            synchronized(teamChannelMessages) {
                                if (teamChannelBufferId != snap0.activeChannelId) {
                                    teamChannelMessages.clear()
                                    teamChannelBufferId = snap0.activeChannelId
                                }
                                fetched.forEach { message ->
                                    val index = teamChannelMessages.indexOfFirst { it.id == message.id }
                                    if (index < 0) teamChannelMessages.add(message)
                                    else teamChannelMessages[index] = message
                                }
                                teamChannelMessages.sortBy { it.createdAtSeconds }
                                if (teamChannelMessages.size > 100) {
                                    teamChannelMessages.subList(
                                        0,
                                        teamChannelMessages.size - 100,
                                    ).clear()
                                }
                            }
                            snapshot = try {
                                buildTeamChannelSnapshot()
                            } catch (_: Exception) {
                                snap0
                            }
                        }
                    }
                } catch (_: Exception) {
                    // 直读失败保持原快照（未连接空态如实呈现）。
                }
            }
            runOnUiThread {
                teamChannelRefreshRunning = false
                if (!::teamChannelController.isInitialized) return@runOnUiThread
                val refreshPending = teamChannelRefreshPending
                teamChannelRefreshPending = false
                if (snapshot != null && snapshot.activeChannelId != activeTeamChannelId() && snapshot.configured) {
                    refreshTeamChannel()
                    return@runOnUiThread
                }
                if (snapshot != null) {
                    teamChannelController.render(snapshot)
                    // 刷新后：用户正看着频道页，刚渲染的消息即视为已读，
                    // 把服务端标记推到最新一条，别处（另一台设备 /
                    // MCP onlyUnread）不再重复通知。后台线程、失败静默，
                    // 手动“标为已读”仍会报失败原因。
                    if (screenTeamChannel.visibility == View.VISIBLE) {
                        pushTeamChannelReadMark()
                    }
                } else {
                    // 快照组装失败也至少把失败原因刷出来，不静默。
                    refreshTeamChannelFallback()
                }
                if (refreshPending) refreshTeamChannel()
            }
        }.start()
    }

    /**
     * P3-MSG：拉取并渲染消息中心（只读聚合）。
     *
     * 已读语义（与桩传输测试一起读）：数据经 [MessageCenterLoader] 只用
     * 既有读接口 pollMessages 拉回——@我/任务回执取普通最新一页
     * (onlyUnread=false)，未读取 only_unread=true 一页；全程
     * markRead=false，绝不推进服务端已读标记，频道页的未读状态（探针
     * 与 mark_read 推送都只属于频道页自己）不会被消息中心误消费。
     * 拉取失败如实提示，不假装成功。
     */
    private fun refreshMessageCenter() {
        if (!::messageCenterController.isInitialized) return
        if (messageCenterRefreshRunning) return
        messageCenterRefreshRunning = true
        messageCenterController.render(null, loading = true)
        Thread {
            val snapshot = try {
                val endpoint = teamChannelEndpoint()
                if (endpoint == null) {
                    MessageCenterSnapshot()
                } else {
                    val (host, _) = endpoint
                    val transport = PlatformChannelMcpTransport(
                        tokenProvider = channelTokenProvider(host),
                        endpoint = PlatformAgent.mcpEndpoint(host),
                    )
                    // 本机身份别名（@我 的判定集合）：本机 App / 协调者，
                    // 加注册表里启用的本机 Agent（@ 到自己的 Agent 也算 @我，
                    // 与 ChannelAgentRelay.findMentions 的 @寻址口径同族）。
                    val agentNames = try {
                        agentStore.listAgents().enabledAgents()
                            .flatMap { listOf(it.agentId, it.displayName) }
                    } catch (_: Exception) {
                        emptyList()
                    }
                    val sources = transport.listChannels()
                        .filter { !it.archived && it.kind != "dm" }
                        .map { MessageCenterChannelSource(it.id, it.name) }
                    runBlocking {
                        MessageCenterLoader(transport).fetch(
                            sources,
                            listOf("我", "本机 App", "协调者") + agentNames,
                        )
                    }
                }
            } catch (e: Exception) {
                runOnUiThread {
                    messageCenterRefreshRunning = false
                    if (!::messageCenterController.isInitialized) return@runOnUiThread
                    messageCenterController.render(
                        null,
                        notice = "消息中心刷新失败：${(e.message ?: e.javaClass.simpleName).take(200)}",
                    )
                }
                return@Thread
            }
            runOnUiThread {
                messageCenterRefreshRunning = false
                if (!::messageCenterController.isInitialized) return@runOnUiThread
                messageCenterController.render(
                    snapshot.copy(pendingTasks = loadPendingLandingTasks()),
                )
            }
        }.start()
    }

    /** 待落地任务（9.19）：本地任务账本里未绑定频道、未终结的任务。 */
    private fun loadPendingLandingTasks(): List<wherevercode.agent.core.message.PendingTaskEntry> {
        val service = try { LocalPlatform.serviceOrNull() } catch (_: Exception) { null }
            ?: return emptyList()
        return try {
            val result = service.dispatch(
                "list_tasks",
                org.json.JSONObject().put("limit", 200),
                LocalPlatform.APP_AGENT_ID,
                LocalPlatform.APP_AGENT_NAME,
            )
            val rows = result.optJSONArray("tasks") ?: return emptyList()
            (0 until rows.length()).mapNotNull { i ->
                val row = rows.optJSONObject(i) ?: return@mapNotNull null
                if (!row.isNull("channel_id")) return@mapNotNull null
                val state = row.optString("state", "")
                if (wherevercode.agent.core.message.MessageCenterRules.isTerminalTaskState(state)) return@mapNotNull null
                wherevercode.agent.core.message.PendingTaskEntry(
                    taskId = row.optString("task_id", ""),
                    title = row.optString("title", ""),
                    goal = row.optString("goal", ""),
                    assigneeName = row.optString("assignee_name", ""),
                    stateLabel = row.optString("state_label", state),
                    createdAtSeconds = row.optDouble("created_at", 0.0),
                )
            }.filter { it.taskId.isNotEmpty() }
        } catch (_: Exception) {
            emptyList()
        }
    }

    /** 待落地任务落地（9.19）：选一个本地频道 → 绑定 → 刷新消息中心。 */
    private fun showLandingChannelPicker(
        task: wherevercode.agent.core.message.PendingTaskEntry,
    ) {
        val channels = localPanelChannels().filter { it.kind != "dm" && !it.archived }
        if (channels.isEmpty()) {
            toast("还没有可落地的频道，先新建一个频道。")
            return
        }
        ListDialog.show(
            this,
            "落地到频道",
            "把「${task.title}」落地到哪个频道？",
            channels.map { it.name },
        ) { which ->
            val target = channels.getOrNull(which) ?: return@show
            val service = try { LocalPlatform.serviceOrNull() } catch (_: Exception) { null }
            if (service == null) {
                toast("本地服务未就绪，无法落地。")
                return@show
            }
            Thread {
                val error = try {
                    service.uiLandTask(task.taskId, target.id)
                    null
                } catch (e: Exception) {
                    e.message ?: "落地失败"
                }
                runOnUiThread {
                    if (error == null) {
                        toast("已落地到「${target.name}」")
                        refreshMessageCenter()
                    } else {
                        toast("落地失败：$error")
                    }
                }
            }.start()
        }
    }

    private fun openMessageCenterEntry(entry: MessageCenterEntry) {
        teamChannelDmMode = false
        teamChannelActiveId = entry.channelId
        teamChannelListMode = false
        teamChannelKeepConversation = true
        teamChannelSearchResults = null
        teamChannelActiveTopicRootId = null
        showEntry(DrawerController.ID_TEAM_CHANNEL)
    }

    /** 后台刷新期间先渲染频道加载态，避免旧缓存或空名单被误认为最终结果。 */
    private fun loadingTeamChannelSnapshot(): TeamChannelSnapshot {
        val endpoint = teamChannelEndpoint()
        return TeamChannelSnapshot(
            configured = endpoint != null,
            setupHint = "频道还没法连：请到设置里的“平台连接与令牌签发”填写平台地址、保存凭证并选择频道。",
            channelId = endpoint?.second.orEmpty(),
            connectionState = ChannelConnectionState.STOPPED,
            connectionError = null,
            members = emptyList(),
            messages = emptyList(),
            unreadCount = 0,
            unreadCapped = false,
            roundsUsed = teamChannelRoundsUsed,
            notice = teamChannelNotice,
            // loading 帧必须带目标频道身份与当前层级：控制器据此区分
            // 同频道刷新（忽略保草稿）与切频道（放行显目标加载态）；
            // 此前 activeChannelId 为空、listMode 强制 true，身份对不上。
            activeChannelId = activeTeamChannelId(),
            dmMode = teamChannelDmMode,
            listMode = teamChannelListMode,
            loading = true,
        )
    }

    /** 快照组装失败时的兜底渲染（只报失败原因，不丢已有消息）。 */
    private fun refreshTeamChannelFallback() {
        val endpoint = teamChannelEndpoint()
        val activeId = activeTeamChannelId()
        val (messages, feed) = teamChannelFeedSnapshot(activeId)
        teamChannelController.render(
            TeamChannelSnapshot(
                configured = endpoint != null,
                setupHint = "频道还没法连：请到设置里的“平台连接与令牌签发”填写平台地址、保存凭证并选择频道。",
                channelId = endpoint?.second.orEmpty(),
                activeChannelId = activeId,
                connectionState = feed?.connectionState
                    ?: ChannelConnectionState.STOPPED,
                connectionError = feed?.lastError,
                members = teamChannelMembers(),
                dmCandidates = teamChannelDmCandidates(),
                messages = messages,
                unreadCount = 0,
                unreadCapped = false,
                roundsUsed = teamChannelRoundsUsed,
                notice = teamChannelNotice,
            ),
        )
    }

    /**
     * 起频道消息流（WS 推送为主，断线轮询兜底；离开页面即停）。
     *
     * 经 McpChannelEventFeed 接线（2026-11-13）：复用 ChannelFeed
     * 同一套行为（WS 推送为主、15 秒轮询兜底、45 秒后重连 WS、按 id
     * 去重），只多一层转交——每条新消息还会以 MCP 通知
     * `notifications/channel/message` 交给已连的 MCP 客户端。
     * 推送主模式整改（2026-11-20，Funk 10:17/10:19 硬口径：推送为
     * 主、轮询只兜底）：订阅绑「当前打开的频道/私聊」
     * （[activeTeamChannelId]），不再只订端点默认频道。已在跑且订的
     * 正是当前频道时直接返回；订的是别的频道（用户刚切换）时先停
     * 旧订阅、清掉旧频道的消息缓冲，再按新频道重绑——新 feed 的首轮
     * 轮询会把新频道最近一页捡回来，之后新消息一律走 WS 推送，
     * 断线才轮询、重连自动回推送（ChannelFeed 既有行为，不变）。
     * 推送未建立前连接态只能是 POLLING/STOPPED：新 feed 起步即
     * STOPPED/CONNECTING，控制器如实显示“轮询兜底/未连接”，绝不
     * 把未建立的推送说成直播。
     */
    private fun startTeamChannelFeed() {
        val (host, _) = teamChannelEndpoint() ?: return
        val channelId = activeTeamChannelId()
        if (teamChannelFeed != null &&
            !channelFeedRebindNeeded(teamChannelFeedChannelId, channelId)
        ) {
            return // 已订的正是当前频道，订阅不动。
        }
        stopTeamChannelFeed()
        synchronized(teamChannelMessages) {
            if (teamChannelBufferId != channelId) {
                teamChannelMessages.clear()
                teamChannelBufferId = channelId
            }
        }
        val feed = if (LocalPlatform.isLocalHost(host)) {
            // 本地层：传输走进程内本地平台，推送走本地消息总线（与远程
            // WS 同形状的事件，ChannelFeed 的推送/兜底/去重逻辑无差别）。
            McpChannelEventFeed(
                channelId = channelId,
                transport = teamChannelTransport(host),
                wsFactory = { _, _ -> LocalChannelWsConnection(channelId) },
                mcpClient = null,
            )
        } else {
            McpChannelEventFeed.forPlatformChannel(
                host = host,
                channelId = channelId,
                tokenProvider = { platformCredentialStore.loadPlatformToken() },
                mcpClient = null,
            )
        }
        feed.onChannelMessage = onChannelMessage@{ message ->
            synchronized(teamChannelMessages) {
                if (teamChannelFeed !== feed) return@onChannelMessage
                val index = teamChannelMessages.indexOfFirst { it.id == message.id }
                if (index < 0) teamChannelMessages.add(message)
                else teamChannelMessages[index] = message
                teamChannelMessages.sortBy { it.createdAtSeconds }
                if (teamChannelMessages.size > 100) {
                    teamChannelMessages.subList(
                        0,
                        teamChannelMessages.size - 100,
                    ).clear()
                }
            }
            teamChannelSelfAgentIds += ChannelSenderPolicy.learnSelfAgentIds(
                listOf(message),
                synchronized(teamChannelOwnPostIds) { teamChannelOwnPostIds.toSet() },
            )
            runOnUiThread { refreshTeamChannel() }
        }
        feed.onConnectionChange = { state, _ ->
            // STOPPED 只表示 feed 被停订（离开频道页/切换频道），不是连接
            // 本身的真实状态；不许它覆盖最后已知状态，否则设置摘要永远
            // 显示「未连接」，与频道页口径不一致。
            if (state != ChannelConnectionState.STOPPED) {
                teamChannelLastConnectionState = state
                teamChannelLastConnectionChannelId = channelId
            }
            runOnUiThread {
                if (teamChannelFeed === feed) refreshTeamChannel()
            }
        }
        synchronized(teamChannelMessages) {
            teamChannelFeed = feed
            teamChannelFeedChannelId = channelId
        }
        feed.onTyping = { typing ->
            runOnUiThread {
                if (teamChannelFeed === feed) {
                    teamChannelTypingSender = if (typing.isTyping) typing.senderName else null
                    refreshTeamChannel()
                }
            }
        }
        feed.start()
    }

    private fun stopTeamChannelFeed() {
        teamChannelTypingSender = null
        val oldFeed = synchronized(teamChannelMessages) {
            val feed = teamChannelFeed
            teamChannelFeed = null
            teamChannelFeedChannelId = null
            feed
        }
        oldFeed?.stop()
    }

    private fun teamChannelFeedSnapshot(channelId: String) = synchronized(teamChannelMessages) {
        val messages = if (teamChannelBufferId == channelId) teamChannelMessages.toList() else emptyList()
        messages to teamChannelFeed.takeIf { teamChannelFeedChannelId == channelId }
    }

    /** 当前查看的频道 id（切换频道优先，其次本机保存选择，再回落到 Agent/构建默认）。 */
    private fun activeTeamChannelId(): String =
        teamChannelActiveId ?: savedActiveChannelId() ?: teamChannelEndpoint()?.second ?: PlatformAgent.PLATFORM_CHANNEL_ID

    private fun savedActiveChannelId(): String? =
        getSharedPreferences("team_channel_prefs", MODE_PRIVATE)
            .getString(KEY_ACTIVE_CHANNEL_ID, null)
            ?.trim()
            ?.takeIf { it.isNotEmpty() }

    private fun saveActiveChannelId(channelId: String) {
        val value = channelId.trim()
        if (value.isEmpty()) return
        // 237：除共用记忆外，按频道所属层各记一份（本机层以本地服务在册为准）。
        val isLocal = try {
            LocalPlatform.serviceOrNull()?.channelExists(value) == true
        } catch (_: Exception) {
            false
        }
        getSharedPreferences("team_channel_prefs", MODE_PRIVATE)
            .edit()
            .putString(KEY_ACTIVE_CHANNEL_ID, value)
            .putString(if (isLocal) KEY_ACTIVE_CHANNEL_ID_LOCAL else KEY_ACTIVE_CHANNEL_ID_CLOUD, value)
            .apply()
    }

    /** 237：用户在切换面板/新建时选定的频道层（local / cloud；未选过为 null，走端点旧优先序）。 */
    private fun channelLayerPref(): String? =
        getSharedPreferences("team_channel_prefs", MODE_PRIVATE)
            .getString(KEY_CHANNEL_LAYER, null)?.takeIf { it == "local" || it == "cloud" }

    private fun setChannelLayerPref(layer: String) {
        getSharedPreferences("team_channel_prefs", MODE_PRIVATE)
            .edit().putString(KEY_CHANNEL_LAYER, layer).apply()
    }

    private fun savedActiveChannelIdForLayer(layer: String): String? =
        getSharedPreferences("team_channel_prefs", MODE_PRIVATE)
            .getString(if (layer == "local") KEY_ACTIVE_CHANNEL_ID_LOCAL else KEY_ACTIVE_CHANNEL_ID_CLOUD, null)
            ?.trim()?.takeIf { it.isNotEmpty() }

    /**
     * 238（Issue #22 升级路径修复）：记住的活动频道可能已不存在——旧版种子
     * 频道被一次性清理、或当前频道被删除后，持久化的活动 id 仍指向它。
     * 危害不止是快照落到死频道：[activeTeamChannelId] 优先返回持久化记忆，
     * 它与快照的 activeChannelId 对不上时，刷新会判定「不一致」而只重刷
     * 不渲染，页面永久冻结在空白骨架（237 升级路径实证）。组装快照前先
     * 校验两处记忆：持久化 id 与端点候选都按存在性过一遍，确认不存在就
     * 清掉；候选为空时也不能跳过持久化 id 的校验。存在性判定：本地层问
     * 本地服务（权威，含私聊），云端层看已成功加载的频道列表缓存；暂不
     * 可判（离线首启、列表未加载）时不动任何状态，保持原行为。
     */
    private fun resolveValidActiveChannelId(host: String, candidate: String): String {
        val saved = savedActiveChannelId()
        if (saved != null && saved != candidate &&
            channelExistsForGuard(host, saved) == false
        ) {
            clearSavedActiveChannelId(saved)
        }
        if (candidate.isBlank()) return candidate
        if (channelExistsForGuard(host, candidate) == false) {
            teamChannelActiveId = null
            clearSavedActiveChannelId(candidate)
            return ""
        }
        return candidate
    }

    /** 活动频道存在性判定：true/false 为确凿结论，null 为暂不可判。 */
    private fun channelExistsForGuard(host: String, channelId: String): Boolean? = when {
        LocalPlatform.isLocalHost(host) -> try {
            LocalPlatform.serviceOrNull()?.channelExists(channelId)
        } catch (_: Exception) {
            null
        }
        teamChannelListLoaded -> teamChannelChannelsCache.any { it.id == channelId }
        else -> null
    }

    /** 只清与失效值一致的持久化活动频道记忆，不动其他层的有效记忆。 */
    private fun clearSavedActiveChannelId(staleId: String) {
        val prefs = getSharedPreferences("team_channel_prefs", MODE_PRIVATE)
        val editor = prefs.edit()
        if (prefs.getString(KEY_ACTIVE_CHANNEL_ID, null) == staleId) {
            editor.remove(KEY_ACTIVE_CHANNEL_ID)
        }
        if (prefs.getString(KEY_ACTIVE_CHANNEL_ID_LOCAL, null) == staleId) {
            editor.remove(KEY_ACTIVE_CHANNEL_ID_LOCAL)
        }
        if (prefs.getString(KEY_ACTIVE_CHANNEL_ID_CLOUD, null) == staleId) {
            editor.remove(KEY_ACTIVE_CHANNEL_ID_CLOUD)
        }
        editor.apply()
    }

    private fun persistActiveTeamChannel(channelId: String) {
        saveActiveChannelId(channelId)
        teamChannelActiveId = channelId
        teamChannelDmMode = false
    }

    private fun firstPlatformAgentRecord(): AgentRecord? = try {
        agentStore.listAgents().firstOrNull { PlatformAgent.isPlatformAgentRecord(it) }
    } catch (_: Exception) {
        null
    }

    private fun resolvedPlatformHost(): String = try {
        platformConnectionStore.platformHost(
            firstPlatformAgentHost = firstPlatformAgentRecord()?.platformHost,
            buildDefaultHost = PlatformAgent.DEFAULT_PLATFORM_HOST,
        )
    } catch (_: Exception) {
        firstPlatformAgentRecord()?.platformHost?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: PlatformAgent.DEFAULT_PLATFORM_HOST
    }

    private fun teamChannelTransport(host: String) = PlatformChannelMcpTransport(
        tokenProvider = channelTokenProvider(host),
        endpoint = PlatformAgent.mcpEndpoint(host),
    )

    /**
     * 频道动作通用跑法（撤回/删除/置顶/反应等）：后台线程调平台工具，
     * 成功只刷新，失败把平台的真实错误写进提示行，绝不假成功。
     */
    private fun runTeamChannelAction(
        label: String,
        evictMessageId: String? = null,
        block: (PlatformChannelMcpTransport, String) -> Unit,
    ) {
        val (host, _) = teamChannelEndpoint() ?: run {
            teamChannelNotice = "频道还没配好，$label 失败。"
            refreshTeamChannel()
            return
        }
        val channelId = activeTeamChannelId()
        Thread {
            var succeeded = false
            try {
                block(teamChannelTransport(host), channelId)
                teamChannelNotice = null
                succeeded = true
            } catch (e: Exception) {
                teamChannelNotice =
                    "$label 失败：${(e.message ?: e.javaClass.simpleName).take(200)}"
            }
            if (succeeded) {
                // 删除：条目从本机缓冲直接移除（重拉整页也不会再带它回来，
                // 但 upsert 不删旧条目，必须先摘掉）。
                if (evictMessageId != null) {
                    synchronized(teamChannelMessages) {
                        teamChannelMessages.removeAll { it.id == evictMessageId }
                    }
                }
                // 置顶/反应/撤回等状态变化：增量 feed 永远不会把旧消息的
                // 新状态带回来，动作成功后整页重同步一次（223 修复：
                // 此前动作完要退出重进频道页才看得到效果）。
                teamChannelFeed?.resync()
            }
            runOnUiThread { refreshTeamChannel() }
        }.start()
    }

    private fun postTeamChannelMessage(
        text: String,
        replyToId: String? = null,
        attachmentRef: String? = null,
    ) {
        val (host, _) = teamChannelEndpoint() ?: run {
            teamChannelNotice = "频道还没配好，发不出去。"
            refreshTeamChannel()
            return
        }
        val channelId = activeTeamChannelId()
        val participants = teamChannelChannelsCache
            .firstOrNull { it.id == channelId }
            ?.participantDetails
            .orEmpty()
        val mentions = ChannelExtras.resolveStructuredMentions(text, participants)
        Thread {
            try {
                val transport = teamChannelTransport(host)
                // 幂等（阻塞⑤修法）：一次发送意图只铸一次 effect_key，
                // 失败重试把同一键再交给 postMessageEx，平台按 key 去重，
                // 不会双发。重试逻辑见 ChannelExtras.sendWithSameEffectKey。
                val effectKey = ChannelExtras.buildEffectKey(UUID.randomUUID().toString())
                val postedId = ChannelExtras.sendWithSameEffectKey(effectKey) { key ->
                    transport.postMessageEx(
                        channelId,
                        text,
                        replyTo = replyToId,
                        effectKey = key,
                        attachmentRef = attachmentRef,
                        mentions = mentions,
                    )
                }
                if (postedId.isNotBlank()) teamChannelOwnPostIds += postedId
                teamChannelRoundsUsed++
                teamChannelNotice = null
            } catch (e: Exception) {
                teamChannelNotice =
                    "发帖失败：${(e.message ?: e.javaClass.simpleName).take(200)}"
            }
            runOnUiThread { refreshTeamChannel() }
        }.start()
    }

    // ---- 定时发送（频道补全二期）：本机队列，偏好存储持久化，到期在刷新时发出 ----

    private fun loadScheduledPosts(): List<ScheduledChannelPost> {
        val raw = getSharedPreferences("team_channel_prefs", MODE_PRIVATE)
            .getString("scheduled_posts", null) ?: return emptyList()
        return try {
            val arr = org.json.JSONArray(raw)
            val out = mutableListOf<ScheduledChannelPost>()
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                out += ScheduledChannelPost(
                    id = o.optString("id"),
                    channelId = o.optString("channel_id"),
                    text = o.optString("text"),
                    dueAtSeconds = o.optDouble("due_at", 0.0),
                    effectKey = o.optString("effect_key"),
                    attachmentRef = o.optString("attachment_ref", "").takeIf { it.isNotBlank() },
                )
            }
            out.filter { it.id.isNotBlank() && it.text.isNotBlank() }
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun saveScheduledPosts(items: List<ScheduledChannelPost>) {
        val arr = org.json.JSONArray()
        items.forEach { item ->
            arr.put(
                org.json.JSONObject().apply {
                    put("id", item.id)
                    put("channel_id", item.channelId)
                    put("text", item.text)
                    put("due_at", item.dueAtSeconds)
                    put("effect_key", item.effectKey)
                    item.attachmentRef?.let { put("attachment_ref", it) }
                },
            )
        }
        getSharedPreferences("team_channel_prefs", MODE_PRIVATE)
            .edit().putString("scheduled_posts", arr.toString()).apply()
    }

    private fun scheduleTeamChannelPost(text: String, delaySeconds: Long) {
        val item = ScheduledChannelPost(
            id = UUID.randomUUID().toString(),
            channelId = activeTeamChannelId(),
            text = text,
            dueAtSeconds = System.currentTimeMillis() / 1000.0 + delaySeconds,
            effectKey = ChannelExtras.buildEffectKey(UUID.randomUUID().toString()),
        )
        saveScheduledPosts(loadScheduledPosts() + item)
        teamChannelNotice = "已设定时发送（${ChannelExtras.scheduledDelayText(delaySeconds)}），发送前可在频道页取消。"
        refreshTeamChannel()
    }

    private fun cancelTeamChannelScheduled(id: String) {
        saveScheduledPosts(loadScheduledPosts().filter { it.id != id })
        teamChannelNotice = "已取消一条定时消息。"
        refreshTeamChannel()
    }

    /** 到期定时消息补发（在频道刷新线程里调；带原 effect_key，重复补发不重复落帖）。 */
    private fun flushDueScheduledPosts() {
        val (host, _) = teamChannelEndpoint() ?: return
        val now = System.currentTimeMillis() / 1000.0
        val all = loadScheduledPosts()
        val due = ChannelExtras.dueScheduled(all, now)
        if (due.isEmpty()) return
        val transport = teamChannelTransport(host)
        val remaining = all.toMutableList()
        for (item in due) {
            try {
                val participants = teamChannelChannelsCache
                    .firstOrNull { it.id == item.channelId }
                    ?.participantDetails
                    .orEmpty()
                val mentions = ChannelExtras.resolveStructuredMentions(item.text, participants)
                transport.postMessageEx(
                    item.channelId,
                    item.text,
                    effectKey = item.effectKey,
                    attachmentRef = item.attachmentRef,
                    mentions = mentions,
                )
                remaining.removeAll { it.id == item.id }
            } catch (_: Exception) {
                // 发失败保留在队列，下次刷新再试（effect_key 保证不重复落帖）。
            }
        }
        if (remaining.size != all.size) saveScheduledPosts(remaining)
    }

    /** 发起私聊：向平台 open_dm，成功后切到私聊分段并打开该私聊频道。 */
    private fun startTeamChannelDm(agentId: String) {
        val (host, _) = teamChannelEndpoint() ?: run {
            teamChannelNotice = "频道还没配好，私聊发不出去。"
            refreshTeamChannel()
            return
        }
        Thread {
            try {
                val result = teamChannelTransport(host).openDm(agentId)
                val dmId = result.optString("id", "")
                if (dmId.isBlank()) throw IllegalStateException("平台没有返回私聊频道。")
                teamChannelDmMode = true
                teamChannelActiveId = dmId
                teamChannelNotice = null
            } catch (e: Exception) {
                teamChannelNotice =
                    "发起私聊失败：${(e.message ?: e.javaClass.simpleName).take(200)}"
            }
            runOnUiThread {
                startTeamChannelFeed()
                refreshTeamChannel()
            }
        }.start()
    }

    /** 转发：选目标频道/私聊后，把原消息正文以转发标注发过去（平台 forward_of）。 */
    private fun showForwardChannelPicker(message: wherevercode.agent.core.team.TeamThreadMessage) {
        val targets = teamChannelChannelsCache.filter { it.id != activeTeamChannelId() }
        if (targets.isEmpty()) {
            toast("暂无可转发的其他频道（频道列表还没拉到，先刷新频道页）。")
            return
        }
        ListDialog.show(this, "转发到", null, targets.map { it.name }) { which ->
            val target = targets.getOrNull(which)
            val host = teamChannelEndpoint()?.first
            if (target == null || host == null) return@show
            val label = ChannelExtras.forwardOfLabel(
                teamChannelChannelsCache.firstOrNull { it.id == activeTeamChannelId() }?.name ?: "频道",
                message.senderName,
            )
            Thread {
                try {
                    teamChannelTransport(host).postMessageEx(
                        target.id,
                        message.text,
                        effectKey = ChannelExtras.buildEffectKey(UUID.randomUUID().toString()),
                        forwardOf = label,
                    )
                    teamChannelNotice = "已转发到「${target.name}」。"
                } catch (e: Exception) {
                    teamChannelNotice =
                        "转发失败：${(e.message ?: e.javaClass.simpleName).take(200)}"
                }
                runOnUiThread { refreshTeamChannel() }
            }.start()
        }
    }

    /** 已读回执：拉成员已读名单，用对话框如实呈现。 */
    private fun showChannelReaders(messageId: String) {
        val (host, _) = teamChannelEndpoint() ?: return
        val channelId = activeTeamChannelId()
        Thread {
            val text = try {
                ChannelExtras.readersText(teamChannelTransport(host).channelReaders(channelId, messageId))
            } catch (e: Exception) {
                "已读名单拉取失败：${(e.message ?: e.javaClass.simpleName).take(200)}"
            }
            runOnUiThread {
                AlertDialog.Builder(this)
                    .setTitle("已读情况")
                    .setMessage(text)
                    .setPositiveButton("好", null)
                    .show()
            }
        }.start()
    }

    /** 频道内搜索（平台 q）：结果回填快照，列表切到搜索结果。 */
    private fun searchTeamChannel(query: String) =
        searchTeamChannel(query, null, null, null, null)

    /**
     * №12 带过滤的频道搜索：关键词 + 发言人 + 时间窗 + 分类，参数
     * 原样透传服务端。关键词为空但带了任一过滤时照样搜（分类索引
     * 就是 kind 单独成搜）；全空则退出搜索。
     */
    private fun searchTeamChannel(
        query: String,
        sender: String?,
        fromTs: Long?,
        toTs: Long?,
        kind: String?,
    ) {
        if (query.isBlank() && sender == null && fromTs == null && toTs == null && kind == null) {
            teamChannelSearchResults = null
            refreshTeamChannel()
            return
        }
        val (host, _) = teamChannelEndpoint() ?: return
        val channelId = activeTeamChannelId()
        Thread {
            try {
                teamChannelSearchResults = teamChannelTransport(host).searchMessages(
                    channelId, query, sender = sender, fromTs = fromTs, toTs = toTs, kind = kind,
                )
                teamChannelSearchQuery = query
                teamChannelNotice = null
            } catch (e: Exception) {
                teamChannelNotice =
                    "搜索失败：${(e.message ?: e.javaClass.simpleName).take(200)}"
            }
            runOnUiThread { refreshTeamChannel() }
        }.start()
    }

    /** №12 跳到原文：以目标消息为中心取前后各 25 条，进历史浏览窗口。 */
    private fun jumpToTeamChannelMessage(target: wherevercode.agent.core.agent.PlatformChannelMessage) {
        val (host, _) = teamChannelEndpoint() ?: return
        val channelId = activeTeamChannelId()
        Thread {
            try {
                val transport = teamChannelTransport(host)
                val before = transport.fetchMessages(channelId, limit = 25, beforeId = target.id)
                val after = transport.fetchMessages(channelId, limit = 25, afterId = target.id)
                teamChannelBrowseMessages = before + target + after
                teamChannelBrowseHighlightId = target.id
                teamChannelBrowseHasOlder = before.size >= 25
                teamChannelBrowseHasNewer = after.size >= 25
                teamChannelSearchResults = null
                teamChannelNotice = null
            } catch (e: Exception) {
                teamChannelNotice =
                    "跳到原文失败：${(e.message ?: e.javaClass.simpleName).take(200)}"
            }
            runOnUiThread { refreshTeamChannel() }
        }.start()
    }

    /** №12 跳到日期：从该日 00:00 起的第一页消息进浏览窗口。 */
    private fun jumpToTeamChannelDate(fromTs: Long) {
        val (host, _) = teamChannelEndpoint() ?: return
        val channelId = activeTeamChannelId()
        Thread {
            try {
                val page = teamChannelTransport(host)
                    .fetchMessages(channelId, limit = 100, fromTs = fromTs)
                if (page.isEmpty()) {
                    teamChannelNotice = "该日期之后暂无消息。"
                } else {
                    teamChannelBrowseMessages = page
                    teamChannelBrowseHighlightId = page.first().id
                    teamChannelBrowseHasOlder = true
                    teamChannelBrowseHasNewer = page.size >= 100
                    teamChannelSearchResults = null
                    teamChannelNotice = null
                }
            } catch (e: Exception) {
                teamChannelNotice =
                    "跳到日期失败：${(e.message ?: e.javaClass.simpleName).take(200)}"
            }
            runOnUiThread { refreshTeamChannel() }
        }.start()
    }

    /** №12 浏览窗口往前翻一页（更早）。 */
    private fun browseTeamChannelOlder() {
        val current = teamChannelBrowseMessages ?: return
        val first = current.firstOrNull() ?: return
        val (host, _) = teamChannelEndpoint() ?: return
        val channelId = activeTeamChannelId()
        Thread {
            try {
                val older = teamChannelTransport(host)
                    .fetchMessages(channelId, limit = 50, beforeId = first.id)
                teamChannelBrowseMessages = older + current
                teamChannelBrowseHasOlder = older.size >= 50
            } catch (e: Exception) {
                teamChannelNotice =
                    "加载更早失败：${(e.message ?: e.javaClass.simpleName).take(200)}"
            }
            runOnUiThread { refreshTeamChannel() }
        }.start()
    }

    /** №12 浏览窗口往后翻一页（更新）。 */
    private fun browseTeamChannelNewer() {
        val current = teamChannelBrowseMessages ?: return
        val last = current.lastOrNull() ?: return
        val (host, _) = teamChannelEndpoint() ?: return
        val channelId = activeTeamChannelId()
        Thread {
            try {
                val newer = teamChannelTransport(host)
                    .fetchMessages(channelId, limit = 50, afterId = last.id)
                teamChannelBrowseMessages = current + newer
                teamChannelBrowseHasNewer = newer.size >= 50
            } catch (e: Exception) {
                teamChannelNotice =
                    "加载更新失败：${(e.message ?: e.javaClass.simpleName).take(200)}"
            }
            runOnUiThread { refreshTeamChannel() }
        }.start()
    }

    /** №12 新成员历史可见开关：服务端校验角色，失败如实提示。 */
    private fun setTeamChannelHistoryVisible(visible: Boolean) {
        val (host, _) = teamChannelEndpoint() ?: return
        val channelId = activeTeamChannelId()
        Thread {
            try {
                teamChannelTransport(host).setHistoryVisible(channelId, visible)
                teamChannelChannelsCache = teamChannelChannelsCache.map {
                    if (it.id == channelId) it.copy(historyVisible = visible) else it
                }
                teamChannelNotice = if (visible) {
                    "已开启：新成员可看全部历史。"
                } else {
                    "已关闭：新成员只能看入群之后的消息。"
                }
            } catch (e: Exception) {
                teamChannelNotice =
                    "改历史开关失败：${(e.message ?: e.javaClass.simpleName).take(200)}"
            }
            runOnUiThread { refreshTeamChannel() }
        }.start()
    }

    /** 附件引用：像链接的用系统打开，其余（网盘路径/投递编号）原样展示给用户核对。 */
    private fun openAttachmentRef(ref: String) {
        if (ref.startsWith("http://") || ref.startsWith("https://")) {
            try {
                startActivity(android.content.Intent(android.content.Intent.ACTION_VIEW, android.net.Uri.parse(ref)))
                return
            } catch (_: Exception) {
                // 落到下面原样展示。
            }
        }
        AlertDialog.Builder(this)
            .setTitle("附件引用")
            .setMessage(ref)
            .setPositiveButton("好", null)
            .show()
    }

    /** 附件引用输入（引用制：只填网盘/投递/链接引用，不上传二进制）。 */
    /** 频道「上传附件」真上传（与 iOS 同口径）：读本体→分片上传→
     * 服务端确认后才挂 pendingAttachmentRef；失败明示、不冒充已上传。 */
    private fun uploadChannelAttachment(uri: android.net.Uri) {
        val (host, _) = teamChannelEndpoint() ?: run {
            android.widget.Toast.makeText(this, "频道尚未连接，附件未上传", android.widget.Toast.LENGTH_LONG).show()
            return
        }
        val channelId = activeTeamChannelId()
        Thread {
            try {
                val name = contentResolver.query(uri, null, null, null, null)?.use { c ->
                    val idx = c.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
                    if (idx >= 0 && c.moveToFirst()) c.getString(idx) else null
                } ?: uri.lastPathSegment ?: "附件"
                // 读入内存前预检大小，流式限长拒绝 >8MB，避免大文件先占内存。
                val declared = contentResolver.query(uri, null, null, null, null)?.use { c ->
                    val idx = c.getColumnIndex(android.provider.OpenableColumns.SIZE)
                    if (idx >= 0 && c.moveToFirst() && !c.isNull(idx)) c.getLong(idx) else -1L
                } ?: -1L
                require(declared < 0 || declared <= 8 * 1024 * 1024) { "附件超过 8MB 上限" }
                val data = contentResolver.openInputStream(uri)?.use { input ->
                    val out = java.io.ByteArrayOutputStream()
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        val n = input.read(buf); if (n < 0) break
                        require(out.size() + n <= 8 * 1024 * 1024) { "附件超过 8MB 上限" }
                        out.write(buf, 0, n)
                    }
                    out.toByteArray()
                } ?: throw IllegalStateException("附件读取失败")
                val transport = PlatformChannelMcpTransport(
                    tokenProvider = channelTokenProvider(host),
                    endpoint = PlatformAgent.mcpEndpoint(host),
                )
                val ref = transport.uploadAttachment(channelId, name, data)
                runOnUiThread {
                    // 上传期间切了频道：引用属于原频道，不得挂到当前频道。
                    if (activeTeamChannelId() != channelId) {
                        android.widget.Toast.makeText(this, "频道已切换，附件未挂到当前频道", android.widget.Toast.LENGTH_LONG).show()
                        return@runOnUiThread
                    }
                    if (::teamChannelController.isInitialized) {
                        teamChannelController.setPendingAttachmentRef(ref)
                    }
                    android.widget.Toast.makeText(this, "附件已上传：$name", android.widget.Toast.LENGTH_SHORT).show()
                }
            } catch (e: Exception) {
                runOnUiThread {
                    android.widget.Toast.makeText(
                        this, "附件上传失败：${e.message ?: "网络错误"}，未随消息发出",
                        android.widget.Toast.LENGTH_LONG).show()
                }
            }
        }.start()
    }

    private fun showAttachmentRefInput() {
        val input = android.widget.EditText(this).apply {
            hint = "粘贴网盘链接、投递编号或文件引用"
        }
        AlertDialog.Builder(this)
            .setTitle("加附件引用")
            .setView(input)
            .setPositiveButton("添加") { _, _ ->
                if (::teamChannelController.isInitialized) {
                    teamChannelController.setPendingAttachmentRef(input.text.toString().trim())
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    /**
     * 服务端未读数（onlyUnread 原样透传；失败返回 null，调用方回落本地口径）。
     * 探针拉 51 条：超过 50 条即记 capped（界面文案是“50+ 条未读”）。
     * 在频道刷新线程调（已是后台线程），直接 runBlocking。
     */
    /**
     * 频道刷新后把服务端已读标记推到最新一条（后台线程；失败静默，
     * 下次刷新或手动“标为已读”再推）。只调 pollMessages 的 markRead
     * 参数，不改消息内容、不建任务。标记按当前看的频道（activeId），
     * 不是端点默认频道（阻塞①修法）。
     */
    private fun pushTeamChannelReadMark() {
        val (host, _) = teamChannelEndpoint() ?: return
        val channelId = activeTeamChannelId()
        Thread {
            try {
                val transport = PlatformChannelMcpTransport(
                    tokenProvider = channelTokenProvider(host),
                    endpoint = PlatformAgent.mcpEndpoint(host),
                )
                runBlocking {
                    transport.pollMessages(channelId, null, 1, markRead = true)
                }
                val latestId = synchronized(teamChannelMessages) {
                    teamChannelMessages.lastOrNull()?.id.takeIf { teamChannelBufferId == channelId }
                }
                if (latestId != null) saveTeamChannelLastReadId(channelId, latestId)
            } catch (_: Exception) {
                // 静默：自动标记失败不打扰用户，手动“标为已读”会报错。
            }
        }.start()
    }

    /** 标为已读：服务端标记推到最新一条 + 本机标记同步（后台线程）。 */
    private fun markTeamChannelRead() {
        val (host, _) = teamChannelEndpoint() ?: return
        val channelId = activeTeamChannelId()
        Thread {
            try {
                val transport = PlatformChannelMcpTransport(
                    tokenProvider = channelTokenProvider(host),
                    endpoint = PlatformAgent.mcpEndpoint(host),
                )
                runBlocking {
                    transport.pollMessages(channelId, null, 1, markRead = true)
                }
                val latestId = synchronized(teamChannelMessages) {
                    teamChannelMessages.lastOrNull()?.id.takeIf { teamChannelBufferId == channelId }
                }
                if (latestId != null) saveTeamChannelLastReadId(channelId, latestId)
                teamChannelNotice = null
            } catch (e: Exception) {
                teamChannelNotice =
                    "标为已读失败：${(e.message ?: e.javaClass.simpleName).take(200)}"
            }
            runOnUiThread { refreshTeamChannel() }
        }.start()
    }

    /**
     * 启动控制台 WS 订阅（WhereverCode 控制台实时推送，2026-11-11）。
     *
     * 只连已配对设备：RemoteDeviceStore 的设备 + 配对快照 CONFIRMED 且
     * 有对方公钥（requestWsToken 建会话必需）；未配对/待确认/无公钥的
     * 设备不连、不重试——token 本来就领不到，重试只是空转。
     * 大脑未建好（brainComponents 为 null，eventLog 还不存在）时不启动；
     * 下次打开控制台会再调 startConsoleTicker，再试一次。
     *
     * 事件回调（WS 工作线程）：写 eventLog（kind "remote_agent_event"，
     * conversationId 空字符串，走全局事件流）→ 立即调 refreshConsole()
     *（不等 5 秒轮询；refreshConsole 自己有去重签名，同一快照不重渲染）。
     * 回调里 resolve brainComponents 而不用启动时捕获的 components：
     * 大脑重建后事件仍进当前 eventLog。
     */
    private fun startConsoleWsFeed() {
        if (brainComponents == null) return
        val devices = pairedWsDevices()
        if (devices.isEmpty()) {
            Log.d("ConsoleWs", "无已配对设备，不启动 WS 订阅（轮询仍在跑）")
            return
        }
        val feed = ConsoleWsFeed(
            tokenProvider = { peer ->
                when (val result = wsHandClient(peer)?.requestWsToken(peer)) {
                    is WsTokenResult.Ok -> result.token
                    is WsTokenResult.Failed -> {
                        Log.d("ConsoleWs", "领 WS token 失败 ${peer.displayName}：${result.reason}")
                        null
                    }
                    null -> {
                        Log.d("ConsoleWs", "领 WS token 失败 ${peer.displayName}：无法建 HandClient（无对方公钥）")
                        null
                    }
                }
            },
            onEvent = { event ->
                val eventLog = brainComponents?.eventLog ?: return@ConsoleWsFeed
                // 2026-11-11：远端事件是唯一不走 BrainEngine.log() 的
                // 写路径——这里直接补脱敏（进度文案来自远端 Agent 原文，
                // 与其他事件进日志前先过 SecretRedactor 的规矩对齐）。
                eventLog.record(
                    EngineEvent(
                        seq = 0, // InMemoryEventLog.record 时自动给 seq，传 0 即可。
                        conversationId = "",
                        kind = "remote_agent_event",
                        detail = SecretRedactor.redact(event.detail, 2000),
                        epochSeconds = event.epochSeconds,
                    ),
                )
                refreshConsole()
            },
            onLog = { Log.d("ConsoleWs", SecretRedactor.redact(it)) },
        )
        consoleWsFeed = feed
        feed.start(devices)
    }

    /**
     * 给 WS 订阅用的 HandClient（与 RemoteAgentSession.clientFor 同款：
     * 签名密钥由会话密钥派生，requestWsToken 本身不用签名密钥——
     * 它不带任务凭证——但 HandClient 构造要求传，这里照传）。
     * 对方公钥缺失或会话密钥协商失败时返回 null（调用方记日志，不连）。
     */
    /**
     * App 内置安装包的 Hand 版本（SHA-256 前 12 位），读不到为 ""。
     * 只读一次（App 内置包运行期不变）；设备卡据此算“可更新/最新”。
     */
    private fun bundledHandVersion(): String {
        cachedBundledHandVersion?.let { return it }
        val version = try {
            HandInstallBundleLoader.load(AssetReader { path ->
                try {
                    assets.open(path).use { it.readBytes() }
                } catch (_: Exception) {
                    null
                }
            })?.version ?: ""
        } catch (_: Exception) {
            ""
        }
        cachedBundledHandVersion = version
        return version
    }

    private fun wsHandClient(peer: DiscoveredPeer): HandClient? {
        val identity = deviceIdentityStore.getOrCreate()
        val peerKey = pairingManager.peerPublicKey(peer.deviceId) ?: return null
        val sessionKey = try {
            DeviceKeys.deriveSessionKey(identity.privateKey, peerKey)
        } catch (_: Exception) {
            return null
        }
        return HandClient(
            transport = directTransport,
            ownDeviceId = identity.deviceId,
            ownKeyPair = DeviceKeys.KeyPair(identity.publicKey, identity.privateKey),
            signingKey = RemoteCredentialKeys.signingKey(sessionKey),
            trustChecker = pairingManager,
        )
    }

    /** 已配对且能建 WS 会话的设备（配对快照 CONFIRMED + 有对方公钥）。 */
    private fun pairedWsDevices(): List<DiscoveredPeer> {
        val devices = try {
            remoteDeviceStore.listDevices()
        } catch (_: Exception) {
            return emptyList()
        }
        return devices.mapNotNull { device ->
            val record = pairingSnapshot.load(device.deviceId) ?: return@mapNotNull null
            if (record.state != PairingState.CONFIRMED) return@mapNotNull null
            if (record.peerPublicKey == null) return@mapNotNull null
            device.toDiscoveredPeer(record.fingerprintSha256)
        }
    }

    private fun tickConsole() {
        if (currentEntry != DrawerController.ID_CONSOLE) {
            consoleTickerActive = false
            return
        }
        refreshConsole()
        consoleHandler.postDelayed(consoleTick, 5000)
    }

    private fun taskCard(task: TaskRecord, deliveryCard: DeliveryCard? = null, steps: List<TaskStep> = emptyList()): View {
        val card = UiKit.vertical(this).apply {
            setBackgroundResource(R.drawable.bg_card)
            setPadding(dp(14), dp(12), dp(14), dp(12))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(8) }
        }
        val top = UiKit.horizontal(this)
        top.addView(
            UiKit.text(
                this,
                task.title.ifBlank { "未命名任务" },
                13f,
                R.color.text_primary,
                bold = true,
            ),
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f),
        )
        top.addView(stateChip(task.state))
        card.addView(top)
        card.addView(
            UiKit.text(
                this,
                "${taskStateLabel(task.state)} · 更新：${UiKit.shortTime(task.updatedAt)}",
                10f,
                R.color.text_tertiary,
            ).apply { setPadding(0, dp(6), 0, 0) },
        )
        task.description?.takeIf { it.isNotBlank() && it != task.title }?.let { description ->
            card.addView(
                UiKit.text(this, description, 11f, R.color.text_secondary).apply {
                    setPadding(0, dp(6), 0, 0)
                    maxLines = 4
                    ellipsize = android.text.TextUtils.TruncateAt.END
                },
            )
        }
        // 阶段 1（U3）：渲染终态产物/错误。result 是大脑最终文字或
        // 停止说明，error 是真实失败原因；两者此前存在但从不渲染。
        task.result?.takeIf { it.isNotBlank() }?.let { result ->
            card.addView(
                UiKit.text(this, "结果：$result", 11f, R.color.text_secondary).apply {
                    setPadding(0, dp(6), 0, 0)
                    maxLines = 6
                    ellipsize = android.text.TextUtils.TruncateAt.END
                },
            )
        }
        task.error?.takeIf { it.isNotBlank() }?.let { error ->
            card.addView(
                UiKit.text(this, "错误：$error", 11f, R.color.danger).apply {
                    setPadding(0, dp(6), 0, 0)
                    maxLines = 6
                    ellipsize = android.text.TextUtils.TruncateAt.END
                },
            )
        }
        // a-3 交付卡：只在有产物时渲染；没有产物的任务不画一张空卡。
        if (deliveryCard != null) {
            card.addView(deliveryCardView(task, deliveryCard, steps))
        }
        // Tool arguments, internal ids and runtime events stay in the
        // task detail screen under the opt-in diagnostics controls.
        card.addView(taskControls(task))
        // 阶段 3（U3/批 3a）：点任务卡进详情页（控制按钮自己消费点击，不触发）。
        card.setOnClickListener { openTaskDetail(task.taskId) }
        return card
    }

    /** 任务库归并组的附属行：派发轮次 / 重试，点进对应任务详情。 */
    private fun taskGroupSubRow(label: String, taskId: String): View {
        return UiKit.text(this, "↳ $label", 10f, R.color.text_secondary).apply {
            setPadding(dp(14), dp(2), dp(14), dp(8))
            setOnClickListener { openTaskDetail(taskId) }
        }
    }

    // ------------------------------------------------------------------
    // a-3 任务交付卡 / 产物展示
    // ------------------------------------------------------------------

    /**
     * 任务页交付卡（字段清单复用老项目 taskDeliveryCard +
     * renderExecutionTaskFiles；锚点按报告 §7：轮次 id + ChangeSet +
     * artifact sha256）。文件行点开进项目页查看（复用详情页产物链接
     * openDetailFile）；保留/撤销只在任务终态且本轮未定论时可点。
     */
    private fun deliveryCardView(task: TaskRecord, deliveryCard: DeliveryCard, steps: List<TaskStep>): View {
        val terminal = TaskStates.isTerminal(task.state)
        val stepsDone = steps.count { it.status == TaskStepStatus.SUCCESS }.takeIf { steps.isNotEmpty() }
        val stepsTotal = steps.size.takeIf { it > 0 }
        val view = DeliveryCardView.build(deliveryCard, stepsDone, stepsTotal, terminal)
        val section = UiKit.vertical(this).apply {
            setBackgroundResource(R.drawable.bg_system_note)
            setPadding(dp(10), dp(10), dp(10), dp(10))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(10) }
        }
        section.addView(UiKit.text(this, "交付", 13f, R.color.text_primary, bold = true))
        section.addView(
            UiKit.text(this, view.summaryLine, 11f, R.color.text_secondary).apply {
                setPadding(0, dp(4), 0, 0)
            },
        )
        view.progressLine?.let { progress ->
            section.addView(
                UiKit.text(this, progress, 11f, R.color.text_secondary).apply {
                    setPadding(0, dp(3), 0, 0)
                },
            )
        }
        section.addView(
            UiKit.text(
                this,
                view.verdictLine,
                11f,
                if (deliveryCard.verdict == DeliveryTestVerdict.FAILED) {
                    R.color.danger
                } else {
                    R.color.text_secondary
                },
            ).apply { setPadding(0, dp(3), 0, 0) },
        )
        view.files.forEach { file ->
            section.addView(
                UiKit.text(this, "▸ ${file.kindLabel} ${file.path}", 12f, R.color.accent, mono = true).apply {
                    setBackgroundResource(R.drawable.bg_card)
                    setPadding(dp(10), dp(9), dp(10), dp(9))
                    setOnClickListener { openDetailFile(file.path) }
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                    ).apply { topMargin = dp(5) }
                },
            )
        }
        view.rounds.forEach { round ->
            val row = UiKit.horizontal(this).apply {
                setPadding(0, dp(6), 0, 0)
            }
            row.addView(
                UiKit.text(
                    this,
                    "轮次 ${round.shortRoundId}：${round.fileCount} 个文件" +
                        (round.resultLabel?.let { " · $it" } ?: ""),
                    11f,
                    R.color.text_secondary,
                ),
                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f),
            )
            if (round.canKeep) {
                row.addView(taskButton("保留") { keepDeliveryRound(task, round.roundId) })
            }
            if (round.canUndo) {
                row.addView(taskButton("撤销") { undoDeliveryRound(task, round.roundId) })
            }
            section.addView(row)
        }
        if (view.rounds.any { it.resultLabel == null } && !terminal) {
            section.addView(
                UiKit.text(this, "任务进行中，结束后再保留/撤销。", 10f, R.color.text_tertiary).apply {
                    setPadding(0, dp(4), 0, 0)
                },
            )
        }
        section.addView(
            UiKit.text(this, view.anchorLine, 10f, R.color.text_tertiary, mono = true).apply {
                setPadding(0, dp(6), 0, 0)
            },
        )
        section.addView(
            UiKit.text(this, view.noteLine, 10f, R.color.text_tertiary).apply {
                setPadding(0, dp(3), 0, 0)
            },
        )
        return section
    }

    /**
     * a-3：保留/撤销二次确认。复用现有 AlertDialog 弹窗模式
     *（见 confirmStopDialog）：点确认走操作，点“取消”、按返回键
     * 或点框外什么都不发生。
     */
    private fun confirmActionDialog(
        title: String,
        message: String,
        positiveLabel: String,
        onConfirmed: () -> Unit,
    ) {
        AlertDialog.Builder(this)
            .setTitle(title)
            .setMessage(message)
            .setPositiveButton(positiveLabel) { _, _ -> onConfirmed() }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun keepDeliveryRound(task: TaskRecord, roundId: String) {
        confirmActionDialog(
            "保留本轮改动？",
            "保留这些文件，删除撤销备份；保留后无法再撤销。",
            "保留",
        ) {
            applyDeliveryRound(task, roundId, DeliveryRoundResult.KEPT)
        }
    }

    private fun undoDeliveryRound(task: TaskRecord, roundId: String) {
        // 撤销二次确认文案复用老项目（映射 D4）：“将恢复任务开始前的文件；
        // 如果你后来改过这些文件，撤销会停止”。
        confirmActionDialog(
            "撤销本轮改动？",
            "将恢复任务开始前的文件；如果你后来改过这些文件，撤销会停止。",
            "撤销",
        ) {
            applyDeliveryRound(task, roundId, DeliveryRoundResult.UNDONE)
        }
    }

    /**
     * 保留/撤销执行：文件操作在后台线程做（FileWorkspaceAdapter 有
     * 文件 IO），结果记进交付卡存储（轮次 id 绑定，对不上不记），
     * 再回主线程提示并刷新任务页。
     */
    private fun applyDeliveryRound(task: TaskRecord, roundId: String, result: DeliveryRoundResult) {
        val components = brainComponents ?: return
        Thread {
            try {
                val message = when (result) {
                    DeliveryRoundResult.KEPT -> {
                        components.workspaceAdapter.keep(roundId, confirm = true)
                        "已保留本轮改动。"
                    }
                    DeliveryRoundResult.UNDONE -> {
                        val undo = components.workspaceAdapter.undo(roundId, confirm = true)
                        if (undo.alreadyUndone) {
                            "已撤销过。"
                        } else {
                            buildString {
                                append("已撤销：恢复 ${undo.restored.size} 个文件，删除 ${undo.deleted.size} 个新增文件。")
                                if (undo.notRestored.isNotEmpty()) {
                                    append(" ${undo.notRestored.size} 个文件无法恢复（轮次结束后又被改动过）。")
                                }
                            }
                        }
                    }
                }
                components!!.deliveryStore.markRound(task.taskId, roundId, result)
                runOnUiThread {
                    toast(message)
                    refreshTasks()
                }
            } catch (e: Exception) {
                runOnUiThread {
                    toast("操作失败：${e.message ?: "未知错误"}")
                    refreshTasks()
                }
            }
        }.start()
    }

    // ------------------------------------------------------------------
    // Task detail (stage 3, U3 / batch 3a)
    // ------------------------------------------------------------------

    /**
     * 打开任务详情浮层（复用设置浮层的宿主模式：盖在当前屏之上，
     * 返回键/顶部返回先关详情，再走正常返回栈）。
     * 审批匹配是尽力而为：审批按工具调用记录，不按任务归属，只取
     * target 命中产物路径或任务标题的记录，并给出全量条数。
     */
    private fun openTaskDetail(taskId: String) {
        val components = brainComponents ?: run {
            toast("大脑还在加载，请稍候再打开详情。")
            return
        }
        taskDetailTaskId = taskId
        taskDetailVisible = true
        screenSettings.visibility = View.GONE
        taskDetailController.root.visibility = View.VISIBLE
        taskDetailController.root.post { taskDetailController.root.fullScroll(View.FOCUS_UP) }
        Thread {
            val task = try {
                components.taskStore.getTask(taskId)
            } catch (_: Exception) {
                null
            }
            val steps = try {
                components!!.taskStepStore.listSteps(taskId)
            } catch (_: Exception) {
                emptyList()
            }
            val events = try {
                val sessionId = task?.sessionId
                if (sessionId == null) emptyList() else components.eventLog.entries(sessionId)
            } catch (_: Exception) {
                emptyList()
            }
            // P0：本任务的状态轨迹（审计，Room；旧任务在事件日志落地
            // 前创建时为空，详情页明标）。
            val taskEvents = try {
                components.taskEventStore.listEvents(taskId, 200)
            } catch (_: Exception) {
                emptyList()
            }
            val history = try {
                toolApprovalGate.approvalHistory()
            } catch (_: Exception) {
                emptyList()
            }
            val controlStatus = if (task?.sessionId == null) try {
                when (components.controlPlane?.getControlStatus(taskId)) {
                    wherevercode.agent.core.control.ControlStatus.PAUSING -> "暂停请求待执行器确认"
                    wherevercode.agent.core.control.ControlStatus.PAUSED -> "已确认暂停"
                    wherevercode.agent.core.control.ControlStatus.STOPPING ->
                        if (task != null && TaskStates.isTerminal(task.state)) "任务已结束" else "停止请求待执行器确认"
                    wherevercode.agent.core.control.ControlStatus.RUNNING -> "允许调度（执行进度以任务状态为准）"
                    null -> "控制平面未就绪"
                }
            } catch (_: Exception) { "控制状态读取失败，请刷新" } else null
            val artifactPaths = TaskDetailArtifacts.extractPaths(steps)
            val approvals = history.filter { record ->
                val target = record.target ?: return@filter false
                artifactPaths.any { path -> target.contains(path) } ||
                    (task?.title?.isNotBlank() == true && target.contains(task.title))
            }
            // P2：流水线视图（阶段/plan/verdict 历史；未启用时 null，
            // 详情页只显示单 Agent 说明）。Room 读已在后台线程。
            val pipelineView = try {
                components.pipelineOrchestrator?.viewState(taskId, lastMechanicalByTask[taskId])
            } catch (_: Exception) {
                null
            }
            // 自主度（2026-11-11）：大脑总管的自动决定（记在控制审计里），
            // 任务详情页“自动决定”一节展示；门未接线时为空。
            val autoDecisions = try {
                components.autonomyGate?.autoDecisionsFor(taskId) ?: emptyList()
            } catch (_: Exception) {
                emptyList()
            }
            runOnUiThread {
                if (!taskDetailVisible || taskDetailTaskId != taskId || isFinishing || isDestroyed) {
                    return@runOnUiThread
                }
                if (task == null) {
                    toast("任务不存在或已被删除。")
                    hideTaskDetail()
                    return@runOnUiThread
                }
                taskDetailController.render(
                    task, steps, events, approvals, history.size, artifactPaths, taskEvents,
                    pipeline = pipelineView,
                    onPipelineAction = { action -> handlePipelineAction(taskId, action, artifactPaths) },
                    autoDecisions = autoDecisions,
                    controlStatus = controlStatus,
                )
            }
        }.start()
    }

    private fun hideTaskDetail() {
        taskDetailVisible = false
        taskDetailTaskId = null
        if (::taskDetailController.isInitialized) {
            taskDetailController.root.visibility = View.GONE
        }
    }

    // ── 设置信息三屏（批五）：覆盖层开关 ─────────────────────────────

    private fun showInfoScreen(root: View) {
        // 270：整屏切换走导航协调器——收掉全部入口屏、覆盖层提到
        // 最前、搜索/新建收起，控制→用量不再叠层。
        infoScreenRoot = navigationCoordinator().showInfoOverlay(infoScreenRoot, root)
        root.post { (root as? android.widget.ScrollView)?.fullScroll(View.FOCUS_UP) }
    }

    private fun hideInfoScreens() {
        // 270：关闭覆盖层并恢复当前入口屏（搜索/新建只在对话页恢复）。
        navigationCoordinator().hideInfoOverlay(
            infoScreenRoot,
            DrawerRouter.screenFor(currentEntry),
        )
        infoScreenRoot = null
        // 从个人资料等覆盖层返回时刷新设置首页用户卡（昵称保存后立即生效，不等重进设置）
        if (::settingsHomeController.isInitialized) settingsHomeController.render()
    }

    private fun showProfileScreen() {
        profileScreenController.refresh()
        showInfoScreen(profileScreenController.root)
    }

    private fun showPrivacyScreen() {
        showInfoScreen(privacyScreenController.root)
    }

    private fun showUsageScreen() {
        showInfoScreen(usageScreenController.root)
        usageScreenController.renderLoading()
        Thread {
            val data = buildUsageData()
            runOnUiThread {
                if (infoScreenRoot == usageScreenController.root) {
                    usageScreenController.render(data)
                }
            }
        }.start()
    }

    /** 用量数据现取：引擎事件日志（内存）＋任务库，只数真实记录。 */
    private fun buildUsageData(): UsageScreenController.UsageData {
        val components = brainComponents
            ?: return UsageScreenController.UsageData(
                available = false,
                modelCallCount = 0,
                modelCallDetails = emptyList(),
                totalEvents = 0,
                kindCounts = emptyList(),
                taskCountsLine = "",
            )
        val events = try {
            components.eventLog.entries(null)
        } catch (_: Exception) {
            emptyList()
        }
        val modelCalls = events.filter { it.kind == "turn_done" }
        val tasks = try {
            components.taskStore.listTasks(null, null)
        } catch (_: Exception) {
            emptyList()
        }
        val taskLine = "进行中 ${tasks.count { it.state in ConsoleSnapshot.Snapshot.ACTIVE_STATES }} · " +
            "等待 ${tasks.count { TaskStates.isClaimable(it.state) }} · " +
            "已完成 ${tasks.count { it.state == "completed" }} · " +
            "失败 ${tasks.count { it.state == "failed" }} · " +
            "已停止 ${tasks.count { it.state == "cancelled" }}"
        val kindCounts = events.groupingBy { it.kind }.eachCount().entries
            .sortedByDescending { it.value }
            .take(8)
            .map { it.key to it.value }
        return UsageScreenController.UsageData(
            available = true,
            modelCallCount = modelCalls.size,
            modelCallDetails = modelCalls.takeLast(20).reversed().map { it.detail },
            totalEvents = events.size,
            kindCounts = kindCounts,
            taskCountsLine = taskLine,
        )
    }

    /** 详情页产物链接：切到项目页并打开该文件（不存在时查看器如实报错）。 */
    private fun openDetailFile(relativePath: String) {
        hideTaskDetail()
        showEntry(DrawerController.ID_PROJECTS)
        projectController.openFileAt(relativePath)
    }

    /**
     * 分派任务通过 ControlPlane 控制；聊天镜像沿用原会话安全检查点。
     * 改目标仅限未认领任务；执行中的任务必须先停止确认。
     */
    private fun taskControls(task: TaskRecord): View {
        val row = UiKit.horizontal(this).apply {
            setPadding(0, dp(10), 0, 0)
        }
        val terminal = TaskStates.isTerminal(task.state)
        if (!terminal) {
            if (task.sessionId == null) {
                row.addView(taskButton("暂停") { requestTaskControl(task.taskId, ControlAction.PAUSE) })
                row.addView(taskButton("继续") { requestTaskControl(task.taskId, ControlAction.RESUME) })
            } else if (task.taskId == chatViewModel.currentTurnTaskId() && chatViewModel.isRunning()) {
                row.addView(taskButton("暂停") { toast(chatViewModel.pause()); refreshTasks() })
            }
            row.addView(taskButton("停止") {
                // WhereverCode C1：停止二次确认——确认后才走原有 stopTask 逻辑。
                confirmStopDialog("停止任务？", "确定要停止该任务吗？已停止的任务不会自动续跑。") { stopTask(task) }
            })
        }
        if (terminal) {
            row.addView(taskButton("重试") { retryTask(task) })
        }
        if (task.state == "review") {
            // P2：审查页打回/返工入口（P0 只留了 requestRework API，未接
            // 按钮）。流水线任务走协调器（计返工轮次、守 2 轮上限）；
            // 未启用流水线的任务走 P0 requestRework 原样。
            row.addView(taskButton("打回返工") { showReworkDialog(task) })
        }
        if (task.sessionId == null && TaskStates.isClaimable(task.state)) {
            row.addView(taskButton("改目标") { editTaskGoal(task) })
        }
        // “···”管理单：删除任务（可见入口，不藏长按里；项目/大脑
        // 管理入口的同款做法）。卡片与详情页共用 taskControls，
        // 两个入口一次接上；“···”常在，底下的“无可用操作”分支
        // 不再成立，随之删掉。
        row.addView(taskButton("···") { showTaskManageMenu(task) })
        return row
    }

    private fun taskButton(label: String, onClick: () -> Unit): View {
        return UiKit.text(this, label, 11f, R.color.text_primary, bold = true).apply {
            setBackgroundResource(R.drawable.bg_chip)
            setPadding(dp(12), dp(7), dp(12), dp(7))
            setOnClickListener { onClick() }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { marginEnd = dp(8) }
        }
    }

    /**
     * WhereverCode C1：停止二次确认。复用现有 AlertDialog 弹窗模式（见 editTaskGoal）：
     * 点"停止"走原有停止逻辑，点"取消"、按返回键或点框外什么都不发生。
     */
    private fun confirmStopDialog(title: String, message: String, onConfirmed: () -> Unit) {
        AlertDialog.Builder(this)
            .setTitle(title)
            .setMessage(message)
            .setPositiveButton("停止") { _, _ -> onConfirmed() }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun stopTask(task: TaskRecord) {
        // 当前轮次任务：走聊天控制（安全检查点停轮）。
        if (task.sessionId != null && task.taskId == chatViewModel.currentTurnTaskId()) {
            toast(chatViewModel.stop())
            refreshTasks()
            return
        }
        requestTaskControl(task.taskId, ControlAction.STOP)
    }

    /** All dispatched-task controls use the same persisted control plane as MCP. */
    private fun requestTaskControl(taskId: String, action: ControlAction, goal: String? = null) {
        val components = brainComponents ?: return
        val plane = components.controlPlane ?: run {
            toast("控制平面尚未就绪，请稍后重试。")
            return
        }
        Thread {
            val message = try {
                val result = TaskControlActions(components.taskStore, plane).request(taskId, action, goal)
                TaskControlActions.message(result)
            } catch (e: Exception) {
                "操作失败：${e.message}"
            }
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                toast(message)
                refreshTasks()
                if (taskDetailVisible && taskDetailTaskId == taskId) openTaskDetail(taskId)
            }
        }.start()
    }

    private fun retryTask(task: TaskRecord) {
        val components = brainComponents ?: return
        // 终态任务无出边（TaskStates）：重试 = 新建一条 queued 副本
        // （sessionId 置空，交 runner 认领执行），原任务行保留不动。
        // 副本构造见 TaskRetry：保留 projectId / assignedAgentId /
        // memberId / brainId，parentTaskId 指回原任务——丢了指派的
        // 副本会被本地执行器认领，在手机上本地跑本该去远端的任务。
        Thread {
            try {
                val now = System.currentTimeMillis() / 1000
                val copy = TaskRetry.buildRetryCopy(task, now)
                components.taskStore.createTask(copy)
                runOnUiThread {
                    toast("已重新入队：${copy.title.ifBlank { copy.taskId }}")
                    refreshTasks()
                }
            } catch (e: Exception) {
                runOnUiThread { toast("重试失败：${e.message}") }
            }
        }.start()
    }

    /**
     * 任务“···”管理单（项目/大脑管理入口的同款做法：可见按钮 +
     * ListDialog，不藏长按里）。目前只有删除一项：删除是破坏性
     * 操作，单独成项、进二次确认，不与查看详情混在一个单子里
     * （点卡片本身就是查看详情）。
     */
    private fun showTaskManageMenu(task: TaskRecord) {
        ListDialog.show(
            this,
            task.title.ifBlank { task.taskId },
            "只删除任务库里的这条记录（任务行、步骤、事件与审查记录）。仓库、分支与聊天消息不受影响。",
            listOf("删除任务"),
        ) { confirmDeleteTask(task) }
    }

    /**
     * 删除二次确认（复用停止/删除会话的 AlertDialog 模式）：
     * 点“删除”才走删除，点“取消”、按返回键或点框外什么都不发生。
     * 文案写明删除范围：只删任务记录本身，不动仓库、分支与聊天消息。
     */
    private fun confirmDeleteTask(task: TaskRecord) {
        val running = !TaskStates.isTerminal(task.state)
        val message = buildString {
            append("删除任务“${task.title.ifBlank { task.taskId }}”？")
            append("只删除任务库里的这条记录，仓库、分支与聊天消息不受影响，无法恢复。")
            if (running) append("将先请求停止；只有执行器确认后才能删除。")
        }
        AlertDialog.Builder(this)
            .setTitle("删除任务")
            .setMessage(message)
            .setPositiveButton("删除") { _, _ -> deleteTaskRecord(task) }
            .setNegativeButton("取消", null)
            .show()
    }

    /**
     * 删除任务记录：正在跑的先停再删；删完回任务列表、不留空页，
     * 任务库与成果汇总立刻刷新，不留幽灵行。
     *
     * 通过控制平面请求停止。未确认时保留任务和审计；聊天镜像需从
     * 原会话先停止，终态后才能删除。
     */
    private fun deleteTaskRecord(task: TaskRecord) {
        val components = brainComponents ?: return
        Thread {
            try {
                val plane = components.controlPlane ?: throw IllegalStateException("控制平面尚未就绪")
                val removed = TaskControlActions(components.taskStore, plane)
                    .deleteAfterConfirmedStop(task.taskId)
                if (!removed) {
                    runOnUiThread { toast("停止尚未确认，任务记录已保留。请等待执行器回执后重试删除。") }
                    return@Thread
                }
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    if (taskDetailVisible && taskDetailTaskId == task.taskId) hideTaskDetail()
                    refreshTasks()
                    refreshResults()
                    toast(if (removed) "已删除任务。" else "任务已不存在。")
                }
            } catch (e: Exception) {
                runOnUiThread { toast("删除失败：${e.message}") }
            }
        }.start()
    }

    private fun editTaskGoal(task: TaskRecord) {
        val input = EditText(this).apply {
            setText(task.description ?: task.title)
            setSingleLine(false)
            minLines = 3
        }
        AlertDialog.Builder(this)
            .setTitle("改目标")
            .setMessage("仅修改尚未认领的目标并更新目标版本；执行中的任务请先停止确认。")
            .setView(input)
            .setPositiveButton("保存") { _, _ ->
                val goal = input.text.toString().trim()
                if (goal.isBlank()) {
                    toast("目标不能为空。")
                    return@setPositiveButton
                }
                requestTaskControl(task.taskId, ControlAction.CHANGE_GOAL, SecretRedactor.redact(goal, 4000))
            }
            .setNegativeButton("取消", null)
            .show()
    }

    /**
     * P2：详情页流水线按钮的接线（后台线程跑协调器，跑完刷新详情）。
     * [artifactPaths] 是打开详情时已算好的改动文件清单（write_file
     * 步骤抽出），机械检查用它当 changedFiles。
     */
    private fun handlePipelineAction(
        taskId: String,
        action: PipelineAction,
        artifactPaths: List<String>,
    ) {
        val components = brainComponents ?: run {
            toast("大脑还在加载，请稍候再试。")
            return
        }
        val orchestrator = components.pipelineOrchestrator ?: run {
            toast("流水线未就绪（大脑组件里没有协调器）。")
            return
        }
        when (action) {
            PipelineAction.ENABLE -> runPipelineOp(taskId) {
                orchestrator.enablePipeline(taskId)
            }
            PipelineAction.SUBMIT_PLAN -> showPlanDraftDialog(taskId)
            PipelineAction.APPROVE_PLAN -> runPipelineOp(taskId) {
                orchestrator.approvePlan(taskId)
            }
            PipelineAction.RUN_MECHANICAL_CHECKS -> {
                Thread {
                    val task = try {
                        components.taskStore.getTask(taskId)
                    } catch (_: Exception) {
                        null
                    }
                    if (task == null) {
                        runOnUiThread { toast("任务不存在。") }
                        return@Thread
                    }
                    // 本机路径今天没有任何测试 verdict 记录（成员回传的
                    // testVerdict 在主代码里尚无生产调用方）：如实传
                    // NOT_RUN，plan 列了测试命令时机械检查会判 FAILED。
                    val mechanical = orchestrator.runMechanicalChecks(
                        taskId, artifactPaths, PipelineTestVerdict.NOT_RUN,
                    )
                    runOnUiThread {
                        if (mechanical == null) {
                            toast("没有已批准的 plan，无法运行机械检查。")
                        } else {
                            lastMechanicalByTask[taskId] = mechanical
                            toast(mechanical.summaryText().lines().firstOrNull() ?: "机械检查完成。")
                            openTaskDetail(taskId)
                        }
                    }
                }.start()
            }
            PipelineAction.APPROVE_REVIEW -> {
                val mechanical = lastMechanicalByTask[taskId]
                if (mechanical == null) {
                    toast("先点“运行机械检查”，机械检查通过后才能通过审查。")
                    return
                }
                runPipelineOp(taskId) {
                    orchestrator.recordReview(
                        taskId, ReviewVerdict.APPROVE, "user",
                        mechanical = mechanical,
                    )
                }
            }
            PipelineAction.REQUEST_REWORK -> {
                val task = try {
                    components.taskStore.getTask(taskId)
                } catch (_: Exception) {
                    null
                }
                if (task == null) {
                    toast("任务不存在。")
                } else {
                    showReworkDialog(task)
                }
            }
        }
    }

    /** P2：协调器调用的通用包装（后台线程 + toast + 刷新详情）。 */
    private fun runPipelineOp(
        taskId: String,
        op: () -> PipelineOrchestrator.PipelineResult,
    ) {
        Thread {
            val result = try {
                op()
            } catch (e: Exception) {
                runOnUiThread { toast("流水线操作失败：${e.message}") }
                return@Thread
            }
            runOnUiThread {
                when (result) {
                    is PipelineOrchestrator.PipelineResult.Ok -> {
                        result.note?.let { toast(it) }
                        refreshTasks()
                        openTaskDetail(taskId)
                    }
                    is PipelineOrchestrator.PipelineResult.Rejected -> toast(result.reason)
                }
            }
        }.start()
    }

    /**
     * P2：plan 草稿对话框（目标 / 步骤 / 验收标准 / 测试命令 /
     * 文件范围，每组一行一条）。plan 由用户或规划者提供内容、用户
     * 在此提交草稿；批准是另一道门（详情页“批准 plan”按钮）。
     */
    private fun showPlanDraftDialog(taskId: String) {
        val components = brainComponents ?: return
        val orchestrator = components.pipelineOrchestrator ?: run {
            toast("流水线未就绪（大脑组件里没有协调器）。")
            return
        }
        val task = try {
            components.taskStore.getTask(taskId)
        } catch (_: Exception) {
            null
        }
        val objectiveInput = EditText(this).apply {
            setText(task?.description ?: task?.title ?: "")
            setSingleLine(false)
            minLines = 2
            hint = "目标（一段话）"
        }
        val stepsInput = EditText(this).apply {
            setSingleLine(false)
            minLines = 3
            hint = "实施步骤（一行一条，至少 1 条）"
        }
        val criteriaInput = EditText(this).apply {
            setSingleLine(false)
            minLines = 2
            hint = "验收标准（一行一条，至少 1 条）"
        }
        val testsInput = EditText(this).apply {
            setSingleLine(false)
            minLines = 2
            hint = "测试命令（一行一条，可空）"
        }
        val filesInput = EditText(this).apply {
            setSingleLine(false)
            minLines = 2
            hint = "文件清单（一行一个相对路径，可空 = 整个项目家）"
        }
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(8), dp(16), dp(8))
            addView(objectiveInput)
            addView(stepsInput)
            addView(criteriaInput)
            addView(testsInput)
            addView(filesInput)
        }
        AlertDialog.Builder(this)
            .setTitle("提交 plan 草稿")
            .setMessage("plan 批准前不写代码；目标、步骤、验收标准缺一不可。")
            .setView(layout)
            .setPositiveButton("提交草稿") { _, _ ->
                val plan = PlanArtifact.fromLines(
                    objective = objectiveInput.text.toString(),
                    steps = stepsInput.text.toString().lines(),
                    acceptanceCriteria = criteriaInput.text.toString().lines(),
                    testCommands = testsInput.text.toString().lines(),
                    filesInScope = filesInput.text.toString().lines(),
                    plannerId = "user",
                )
                runPipelineOp(taskId) { orchestrator.submitPlan(taskId, plan, "user") }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    /**
     * P2：打回返工对话框（原因 = 返工清单，一行一条；空着不许打回）。
     * 流水线任务走协调器（计轮次、守 2 轮上限），其余任务走 P0
     * requestRework 原样。
     */
    private fun showReworkDialog(task: TaskRecord) {
        val components = brainComponents ?: return
        val input = EditText(this).apply {
            setSingleLine(false)
            minLines = 3
            hint = "打回原因（返工清单，一行一条）"
        }
        AlertDialog.Builder(this)
            .setTitle("打回返工")
            .setMessage("打回后任务回返工态重新认领；流水线任务返工上限 2 轮。")
            .setView(input)
            .setPositiveButton("打回") { _, _ ->
                val reason = input.text.toString().trim()
                if (reason.isBlank()) {
                    toast("打回须写原因，不能空着打回。")
                    return@setPositiveButton
                }
                val orchestrator = components.pipelineOrchestrator
                Thread {
                    val result = try {
                        if (orchestrator != null) {
                            orchestrator.userRequestRework(task.taskId, reason)
                        } else {
                            val reworked = components.taskScheduler.requestRework(task.taskId, reason.take(4000))
                            if (reworked != null) {
                                PipelineOrchestrator.PipelineResult.Ok(
                                    PipelineState(task.taskId, enabled = false),
                                    "已打回返工",
                                )
                            } else {
                                PipelineOrchestrator.PipelineResult.Rejected("打回返工失败：任务不在 review 态")
                            }
                        }
                    } catch (e: Exception) {
                        runOnUiThread { toast("打回返工失败：${e.message}") }
                        return@Thread
                    }
                    runOnUiThread {
                        when (result) {
                            is PipelineOrchestrator.PipelineResult.Ok -> {
                                result.note?.let { toast(it) }
                                refreshTasks()
                                openTaskDetail(task.taskId)
                            }
                            is PipelineOrchestrator.PipelineResult.Rejected -> toast(result.reason)
                        }
                    }
                }.start()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun stateChip(state: String): TextView {
        val terminal = TaskStates.isTerminal(state)
        val success = state == "completed"
        val danger = state == "failed" || state == "cancelled"
        val color = when {
            success -> R.color.success
            danger -> R.color.danger
            terminal -> R.color.text_tertiary
            else -> R.color.warning
        }
        val background = when {
            success -> R.drawable.bg_chip_success
            danger -> R.drawable.bg_chip_danger
            else -> R.drawable.bg_chip_warning
        }
        return UiKit.text(this, state, 10f, color).apply {
            setBackgroundResource(background)
            setPadding(dp(9), dp(4), dp(9), dp(4))
        }
    }

    // ------------------------------------------------------------------
    // Agents / device / diagnostics
    // ------------------------------------------------------------------

    private fun bindAgents() {
        agentList = screenAgents.findViewById(R.id.agentList)
        deviceInfo = screenAgents.findViewById(R.id.deviceInfo)
        agentStore = SharedPreferencesAgentStore(applicationContext)
        agentTester = AgentConnectionTester(
            versionRunner = { binary -> AgentDiscovery(applicationContext).probeBinary(binary) },
            deviceProbe = { record -> probeRemoteDeviceAgent(record) },
            platformProbe = { record -> probePlatformAgent(record) },
        )
        agentController = AgentScreenController(this, agentList, deviceInfo)
        agentController.actions = object : AgentScreenController.AgentCardActions {
            override fun onChat(agent: AgentRecord) = openAgentSession(agent)
            override fun onAssign(agent: AgentRecord) = assignTaskToAgent(agent)
            override fun onTest(agent: AgentRecord) = testAgentConnection(agent)
            override fun onEdit(agent: AgentRecord) = showAgentForm(agent)
            override fun onRemove(agent: AgentRecord) = removeAgent(agent)
            override fun onTools(agent: AgentRecord) = openConsoleSubpage(DrawerController.ID_MCP_PLUGINS)
            // Agent 开关（2026-11-12）：关掉只是停用，不是删除；保存后
            // 立即重画列表（热插拔，不用重启 App）。存失败时如实提示，
            // 不假装开关已翻（开关的视觉态由重画后的记录决定）。
            override fun onToggle(agent: AgentRecord, enabled: Boolean) {
                Thread {
                    val ok = try {
                        agentStore.setAgentEnabled(agent.agentId, enabled)
                    } catch (_: Exception) {
                        false
                    }
                    runOnUiThread {
                        if (ok) {
                            toast(
                                if (enabled) "已启用 ${agent.displayName}：可选、可进频道、可接派活。"
                                else "已停用 ${agent.displayName}：不在选 Agent 里出现，不进频道，不接派活。",
                            )
                            refreshAgents()
                        } else {
                            toast("开关没翻过去：${agent.displayName} 的记录找不到了，请刷新 Agent 页再试。")
                            refreshAgents()
                        }
                    }
                }.start()
            }
        }
        // Hand 自更新（2026-11-12）：设备卡“更新 Hand”与设置页入口。
        // 管理调用走密封通道（HandClient.requestHandAdmin），hello 探针
        // 走 DirectTransport.fetchHello（与自动发现同款）。
        handUpdateController = HandUpdateController(
            activity = this,
            scope = lifecycleScope,
            settingsStore = SharedPrefsHandSyncSettingsStore(this),
            loadBundle = {
                HandInstallBundleLoader.load(AssetReader { path ->
                    try {
                        assets.open(path).use { it.readBytes() }
                    } catch (_: Exception) {
                        null
                    }
                })
            },
            peerFor = { device ->
                val record = try {
                    pairingSnapshot.load(device.deviceId)
                } catch (_: Exception) {
                    null
                }
                if (record?.state == PairingState.CONFIRMED) {
                    device.toDiscoveredPeer(record.fingerprintSha256)
                } else {
                    null
                }
            },
            handClientFor = { peer -> wsHandClient(peer) },
            probeHello = { device ->
                val peer = try {
                    val record = pairingSnapshot.load(device.deviceId)
                    if (record?.state == PairingState.CONFIRMED) {
                        device.toDiscoveredPeer(record.fingerprintSha256)
                    } else {
                        null
                    }
                } catch (_: Exception) {
                    null
                }
                if (peer == null) {
                    null
                } else {
                    try {
                        val identity = deviceIdentityStore.getOrCreate()
                        directTransport.fetchHello(peer, identity.deviceId, identity.publicKey)
                    } catch (_: Exception) {
                        null
                    }
                }
            },
            persistHandVersion = { device, version ->
                try {
                    remoteDeviceStore.saveDevice(device.copy(handVersion = version))
                } catch (_: Exception) {
                }
            },
            onRequestFirstInstall = { startDeviceInstall() },
        )
        screenAgents.findViewById<View>(R.id.buttonAgentRefresh).setOnClickListener { refreshAgents() }
        screenAgents.findViewById<View>(R.id.buttonDeviceRefresh).setOnClickListener { refreshAgents() }
        screenAgents.findViewById<View>(R.id.buttonAddAgent).setOnClickListener { showAgentForm(null) }
    }

    private fun refreshAgents() {
        val devicesOnly = currentEntry == DrawerController.ID_DEVICES
        // WhereverCode 设备点按刷新修复（2026-11-11）：此前设备页先调
        // showDevicesLoading() 清空整个列表，再等 5 秒 mDNS 发现才重
        // 画——点完设备列表先空白 5 秒，看着像卡住；清空又把
        // ScrollView 的滚动位置压回顶部，刚加/刚确认的设备在“远程设
        // 备”区段、首屏之外，要用户自己下滑才看得到结果。现改为两段
        // 画：本地数据（配对 + 远程设备，Room/SharedPreferences，毫
        // 秒级）先读先画，点完立刻出结果；5 秒 mDNS 发现回来后再补
        // 一次已发现设备。两次重画都保存/恢复滚动位置。Room 禁止主
        // 线程访问，本地读仍在后台线程做，不上 UI 线程。
        if (!devicesOnly) agentController.showLoading()
        Thread {
            // 设备页也要读 Agent 库：设备卡上的承载数按 AgentRecord
            // .deviceId 现数（2026-11-19 清单 2.4），不是只给 Agent 页用。
            val added = try {
                agentStore.listAgents()
            } catch (e: Exception) {
                emptyList<AgentRecord>()
            }
            val agentCounts = agentCountsByDevice(added.map { it.deviceId })
            // 设备页第一段：本地数据先画（不等 mDNS）。
            if (devicesOnly) {
                val pairingsNow = try {
                    pairingStore.all()
                } catch (e: Exception) {
                    emptyList()
                }
                // WhereverCode 加设备修复（2026-11-11）：设备页此前只传 LAN 发现 + 配对
                // 记录，手动添加的远程设备永远不出现——加完也看不见，用户眼
                // 里就是“添加设备不能用”。现把远程设备连同配对状态一起传
                // 过去，设备页单列“远程设备”区段并给添加入口。
                val remoteRowsNow = try {
                    buildRemoteDeviceRows(remoteDeviceStore.listDevices(), pairingsNow, bundledHandVersion(), agentCounts)
                } catch (e: Exception) {
                    emptyList()
                }
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    if (currentEntry != DrawerController.ID_DEVICES) return@runOnUiThread
                    renderDeviceListNow(emptyList(), pairingsNow, remoteRowsNow, agentCounts)
                }
            }
            // 阶段 3（U5/批 3c）：真实 LAN 发现（5 秒 mDNS）+ 配对记录。
            val discovered = if (devicesOnly) try {
                runBlocking { lanTransport.discover(5000) }
            } catch (e: Exception) {
                emptyList()
            } else emptyList()
            val pairings = if (devicesOnly) try {
                pairingStore.all()
            } catch (e: Exception) {
                emptyList()
            } else emptyList()
            val remoteRows = if (devicesOnly) try {
                buildRemoteDeviceRows(remoteDeviceStore.listDevices(), pairings, bundledHandVersion(), agentCounts)
            } catch (e: Exception) {
                emptyList()
            } else emptyList()
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                if (devicesOnly) {
                    // 用户 5 秒内已切走别的页：本轮不画，目标页进页时自己会
                    // 刷（showEntry 调 refreshAgents），不把设备区段画到别页。
                    if (currentEntry != DrawerController.ID_DEVICES) return@runOnUiThread
                    renderDeviceListNow(discovered, pairings, remoteRows, agentCounts)
                } else {
                    // Agent 页只列已添加的 Agent（2026-11-11：沙箱扫描区已删）。
                    agentController.clearAgents()
                    // 网页版席位同列「已添加」（Funk 2026-11-28 纠正：Agent 页
                    // 只留添加＋已添加两块，席位不单独分节；状态读引擎现值，
                    // 不碰 Keystore）。
                    val seatRows = try {
                        webSeatStore.listSeats().map { seat ->
                            AgentScreenController.WebSeatRowUi(
                                seatId = seat.seatId,
                                displayName = seat.displayName,
                                statusLabel = if (!seat.enabled) {
                                    WebSeatStatus.OFF.label
                                } else {
                                    webSeatEngine.statuses[seat.seatId]?.label ?: WebSeatStatus.RESTING.label
                                },
                            )
                        }
                    } catch (e: Exception) {
                        emptyList()
                    }
                    agentController.renderAddedAgents(
                        added.filter { !wherevercode.agent.core.agent.WebSeatAgent.isWebSeatRecord(it) },
                        seatRows,
                    ) { webSeatManager.show() }
                }
            }
        }.start()
    }

    /**
     * 设备页重画（点设备后立刻出结果用）：清列表 + 按给定数据重画，
     * 并恢复重画前的滚动位置——不清滚动位置时，列表一清空内容高度
     * 塌掉，ScrollView 会把 scrollY 压回 0，刚操作的设备在首屏外，
     * 用户得自己下滑才看得到（即“点设备卡住、扫一下才出结果”）。
     * 只在设备页用；Agent 页不动。
     */
    private fun renderDeviceListNow(
        discovered: List<DiscoveredPeer>,
        pairings: List<PairingRecord>,
        remoteRows: List<RemoteDeviceRow>,
        agentCounts: Map<String, Int> = emptyMap(),
    ) {
        val scrollView = screenAgents as ScrollView
        val savedY = scrollView.scrollY
        agentController.clearAgents()
        agentController.renderDevices(
            discovered,
            pairings,
            onPair = { peer -> requestPairing(peer) },
            onConfirm = { record -> confirmPairing(record) },
            onReject = { record -> rejectPairing(record) },
            onRevoke = { record -> revokePairing(record) },
            remoteDevices = remoteRows,
            agentCounts = agentCounts,
            // 未配对远程设备断点续配：有地址，直接 hello → 指纹 + 配对码。
            onResumePairing = { device ->
                probeAndAddRemoteDevice(device.displayName, device.host, device.port)
            },
            onAddRemote = { showAddRemoteDeviceDialog() },
            onInstallHand = { startDeviceInstall() },
            onEditRemote = { device -> showEditRemoteDeviceDialog(device) },
            onUpdateHand = { device -> handUpdateController?.updateDevice(device) },
            onDeleteRemote = { device -> deleteRemoteDevice(device) },
            onOpenDetail = { device -> showDeviceDetail(device) },
        )
        scrollView.post { scrollView.scrollTo(0, savedY) }
    }

    // ------------------------------------------------------------------
    // Devices: pairing (stage 3, U5 / batch 3c)
    // ------------------------------------------------------------------

    /**
     * 发起配对（WhereverCode 配对集成，2026-11-11）：局域网发现的设备，点一台
     * 就 hello 探测 → 配对对话框（指纹核对 + 6 位配对码）。不再是
     * “先记一条待确认、再回本页点确认”的两截流程。
     */
    private fun requestPairing(peer: DiscoveredPeer) {
        toast("正在连接 ${peer.displayName}…")
        Thread {
            try {
                val identity = deviceIdentityStore.getOrCreate()
                val hello = runBlocking {
                    directTransport.fetchHello(peer, identity.deviceId, identity.publicKey)
                }
                // P1 能力卡：hello 成功，存仓库快照（配对前也存，快照按
                // deviceId+agentId 记，配对后建卡时能用上）。
                noteHelloForCapabilityCards(hello)
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    showPairingDialog(peer.displayName, peer.host, peer.port, hello)
                }
            } catch (e: Exception) {
                runOnUiThread { toast("连接失败：${e.message}") }
            }
        }.start()
    }

    /**
     * 待确认的配对记录断点续配（WhereverCode 配对集成，2026-11-11）：先在局域网
     * 内重新找到该设备，再进配对对话框（指纹 + 配对码）。找不到就
     * 如实说，不编造；不在局域网的设备请走“添加设备 → 手输 IP”。
     */
    private fun confirmPairing(record: PairingRecord) {
        toast("正在局域网内找 ${record.displayName}…")
        Thread {
            val discovered = try {
                runBlocking { lanTransport.discover(5000) }
            } catch (_: Exception) {
                emptyList()
            }
            val peer = discovered.firstOrNull { it.deviceId == record.deviceId }
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                if (peer == null) {
                    toast("局域网内没找到 ${record.displayName}：请确认它在同一 Wi-Fi 且 Hand 在运行；不在局域网的设备请用“添加设备 → 手输 IP”配对。")
                } else {
                    requestPairing(peer)
                }
            }
        }.start()
    }

    private fun rejectPairing(record: PairingRecord) {
        Thread {
            try {
                pairingManager.reject(record.deviceId, "用户在本机拒绝了配对请求")
                refreshPairingSnapshot()
                runOnUiThread {
                    toast("已拒绝配对。")
                    refreshAgents()
                }
            } catch (e: Exception) {
                runOnUiThread { toast("拒绝失败：${e.message}") }
            }
        }.start()
    }

    private fun revokePairing(record: PairingRecord) {
        Thread {
            try {
                pairingManager.revoke(record.deviceId, "用户撤销配对")
                refreshPairingSnapshot()
                runOnUiThread {
                    toast("已撤销配对。")
                    refreshAgents()
                }
            } catch (e: Exception) {
                runOnUiThread { toast("撤销失败：${e.message}") }
            }
        }.start()
    }

    // ------------------------------------------------------------------
    // Agents: add / manage (stage 3, A1 P1)
    // ------------------------------------------------------------------

    /**
     * 三类合一的添加/编辑表单（P1）：云端模型 API / 订阅授权 Agent /
     * 本机 CLI Agent。密钥值只进 Keystore，记录里只存 authRef；
     * 保存前跑 AgentRecord.validate()，非法不落盘。
     */
    private fun showAgentForm(existing: AgentRecord?) {
        var agentFormDialog: AlertDialog? = null
        val form = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), dp(8))
        }
        fun label(text: String): TextView = UiKit.text(this, text, 12f, R.color.text_primary, bold = true).apply {
            setPadding(0, dp(10), 0, dp(4))
        }
        fun field(hint: String, initial: String? = null, password: Boolean = false): EditText =
            EditText(this).apply {
                setHint(hint)
                setText(initial ?: "")
                if (password) inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
                setTextSize(13f)
                setPadding(dp(12), dp(10), dp(12), dp(10))
                setBackgroundResource(R.drawable.bg_input)
            }
        val nameField = field("名字，如 DeepSeek 闪电", existing?.displayName)
        val typeGroup = RadioGroup(this).apply { orientation = RadioGroup.VERTICAL }
        val typeApi = RadioButton(this).apply { text = "云端模型 API（填服务地址 + 模型 + 密钥）" }
        val typeSub = RadioButton(this).apply { text = "订阅授权 Agent（已登录的 CLI 会员额度，无密钥框）" }
        val typeCli = RadioButton(this).apply { text = "本机 CLI Agent（填二进制名，如 codebuddy）" }
        // 设备上的 Agent（WhereverCode，2026-11-11）：远程设备（Mac / VPS / 小米 12）
        // 上的 CLI，不是手机沙箱里的；选了之后出现设备选择器 + 工作文件夹。
        val typeDevice = RadioButton(this).apply { text = "设备上的 Agent（远程设备上的 CLI，如 Mac / VPS 上的 codex）" }
        // 平台 Agent（WhereverCode，2026-11-11，maintainer 点名要的纠正性功能）：
        // 平台（example.invalid）上的 Agent，如 Example Agent——有自己的 App +
        // 云电脑，没有公开聊天 API，但平台能触到它：平台给它配了实时
        // 唤醒（有单派给它时平台往它的 webhook 地址发通知，它醒来后
        // 自己用连接器领单）。App 经平台频道给它发消息、轮询收回复；
        // 只发任务消息，不传代码、不推代码。
        val typePlatform = RadioButton(this).apply { text = "平台 Agent（平台上的 Agent，如 Example Agent：走平台通道 + webhook 唤醒）" }
        // 云端 Agent（WhereverCode，2026-11-11，老项目“添加云端 Agent”）：
        // 对方把 App 加为自定义 MCP 连接器、自己来领单——方向与平台
        // Agent 相反，是 Agent 来连 App，不是 App 去调 Agent。
        val typeCloud = RadioButton(this).apply { text = "云端 Agent（MCP 连接器：对方 App 自己来领单）" }
        typeGroup.addView(typeApi)
        typeGroup.addView(typeSub)
        typeGroup.addView(typeCli)
        typeGroup.addView(typeDevice)
        typeGroup.addView(typePlatform)
        typeGroup.addView(typeCloud)
        // Manus（云端任务型）：任务型 API，不走 /models 探针；勾选后
        // 适配器默认 manus、服务地址默认 https://api.manus.ai、模型栏
        // 改填档位（standard / lite / max）。只在 MODEL_API 下显示。
        val manusBox = CheckBox(this).apply {
            text = "Manus（云端任务型 API：任务型接口，不走 /models 探针）"
            isChecked = existing?.let { ManusTaskAdapter.isManusRecord(it) } ?: false
        }
        when (existing?.brainKind) {
            BrainKind.SUBSCRIPTION -> typeSub.isChecked = true
            BrainKind.AGENT_RUNTIME -> typeCli.isChecked = true
            BrainKind.PLATFORM_AGENT -> typePlatform.isChecked = true
            BrainKind.CLOUD_AGENT -> typeCloud.isChecked = true
            else -> typeApi.isChecked = true
        }
        // 编辑已有远端 Agent 时预选“设备上的 Agent”（它与本机 CLI
        // 共用 AGENT_RUNTIME，但 deviceId 非空才是远端）。
        if (existing?.deviceId != null && existing.brainKind == BrainKind.AGENT_RUNTIME) {
            typeDevice.isChecked = true
        }
        val baseUrlField = field("服务地址，如 https://api.deepseek.com；本地模型可用 http://127.0.0.1:8080", existing?.baseUrl)
        val modelField = field("模型，如 deepseek-flash", existing?.model)
        val adapterField = field("适配器 id（默认 deepseek；订阅填 subscription；CLI 填二进制名）", existing?.adapterId)
        val binaryField = field("CLI 二进制名，如 codebuddy", existing?.binary)
        // 设备上的 Agent：设备下拉框取 RemoteDeviceStore 的真数据
        // （Mac / remote-host / 小米 12 等用户手动加过的远程设备）；
        // 没加过设备时下拉框为空，保存时明说“先加设备”，不静默失败。
        val remoteDevices: List<RemoteDevice> = try {
            remoteDeviceStore.listDevices()
        } catch (_: Exception) {
            emptyList()
        }
        val deviceSpinner = Spinner(this)
        deviceSpinner.adapter = ArrayAdapter(
            this,
            android.R.layout.simple_spinner_item,
            remoteDevices.map { "${it.displayName}（${it.host}:${it.port}）" },
        ).apply { setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item) }
        existing?.deviceId?.let { id ->
            val index = remoteDevices.indexOfFirst { it.deviceId == id }
            if (index >= 0) deviceSpinner.setSelection(index)
        }
        val deviceFolderField = field("设备上的工作文件夹，如 /Users/example-user（聊天与任务路由要用）", existing?.deviceFolder)
        val deviceEmptyHint = UiKit.text(
            this,
            "还没加设备：请先去设备页添加远程设备，再回来加 Agent。",
            11f,
            R.color.text_tertiary,
        ).apply { visibility = if (remoteDevices.isEmpty()) View.VISIBLE else View.GONE }
        val authRefField = field("密钥引用名，如 key:deepseek-1；不填则无密钥", existing?.authRef)
        val secretField = field("密钥值（只存本机 Keystore，不进记录；留空表示不改）", null, password = true)
        val capsField = field("能力，逗号分隔，如 dev,review；可空", existing?.capabilities?.joinToString(","))
        val dispatchableBox = CheckBox(this).apply {
            text = "可派单（不可派单的 Agent 只对话、不接任务）"
            isChecked = existing?.dispatchable ?: true
        }
        val limitsField = field("已知限制，可空", existing?.knownLimits)
        form.addView(label("名字"))
        form.addView(nameField)
        form.addView(label("类型"))
        form.addView(typeGroup)
        form.addView(manusBox)
        // 设备上的 Agent 专区：只在选了“设备上的 Agent”时显示
        // （refreshVisibility 里按类型开关整个区）。
        val deviceSection = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        deviceSection.addView(label("设备（已加的远程设备）"))
        deviceSection.addView(deviceSpinner)
        deviceSection.addView(deviceEmptyHint)
        deviceSection.addView(label("设备上的工作文件夹"))
        deviceSection.addView(deviceFolderField)
        form.addView(deviceSection)
        // 平台 Agent 专区（WhereverCode，2026-11-11）：只在选了“平台 Agent”时显示。
        // 平台凭证是 App 级的（App 在平台上注册的 Agent 的 Bearer 令牌），
        // 所有平台 Agent 共用这一份；webhook 签名密钥是每 Agent 一个。
        // 两类值都只进本机 Keystore，表单里只留引用名、不留值。
        val platformSection = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val platformAgentIdField = field("平台 Agent ID，如 example-agent", existing?.platformAgentId)
        val platformHostField = field("平台地址主机名（必填）", existing?.platformHost)
        val platformEndpointNote = UiKit.text(
            this,
            PlatformAgent.ENDPOINT_NOTE,
            11f,
            R.color.text_tertiary,
        )
        // 专用频道（WhereverCode，2026-11-11）：只预填已配的专用频道；旧记录里
        // 存的“第一批”群 id 不预填——空着就是仍走共享群，别让它看着
        // 像已经配了专用频道。
        val platformChannelIdField = field(
            "专用频道 ID（可选）",
            existing?.platformChannelId?.takeIf { it != PlatformAgent.DEFAULT_CHANNEL_ID },
        )
        val platformChannelNote = UiKit.text(
            this,
            PlatformAgent.CHANNEL_NOTE,
            11f,
            R.color.text_tertiary,
        )
        val webhookUrlField = field("webhook 地址（可选；唤醒配置已在平台上，这里只供测试通知用）", existing?.webhookUrl)
        val webhookSecretField = field("webhook 签名密钥值（可选；只存本机 Keystore，留空表示不改）", null, password = true)
        val wakeApiBox = CheckBox(this).apply {
            text = "唤醒方式用 API（不勾 = webhook；派单时 API 叫醒，席位用连接器领单进监督面板）"
            isChecked = existing?.wakeMethod == SeatWakeMethod.API
        }
        val wakeApiUrlField = field("API 唤醒地址（https；API 方式必填）", existing?.wakeApiUrl)
        val wakeApiKeyField = field("API key（只存本机 Keystore 加密保存，留空表示不改）", null, password = true)
        val platformTokenField = field("App 的平台凭证值（在平台服务器终端签发后填入（v5_ 开头）；只存本机 Keystore，留空表示不改）", null, password = true)
        val directGithubBox = CheckBox(this).apply {
            text = "直接读 GitHub（该 Agent 能直接读 GitHub 审查完整代码）"
            isChecked = existing?.directGithubRead ?: false
        }
        val webhookTestStatus = UiKit.text(
            this,
            "还没发过测试通知。",
            11f,
            R.color.text_tertiary,
        )
        val testWebhookButton = Button(this).apply {
            text = "发一条测试通知"
            setOnClickListener {
                val hook = webhookUrlField.text.toString().trim()
                if (hook.isBlank()) {
                    webhookTestStatus.text = "请先填 webhook 地址。"
                    toast("请先填 webhook 地址。")
                    return@setOnClickListener
                }
                val targetId = platformAgentIdField.text.toString().trim()
                    .ifBlank { existing?.platformAgentId ?: "" }
                if (targetId.isBlank()) {
                    webhookTestStatus.text = "请先填平台 Agent ID。"
                    toast("请先填平台 Agent ID。")
                    return@setOnClickListener
                }
                val typedSecret = webhookSecretField.text.toString()
                val storedSecret = existing?.let {
                    platformCredentialStore.loadWebhookSecret(it.agentId)
                }
                val signingKey = typedSecret.ifBlank { storedSecret }
                webhookTestStatus.text = "正在发测试通知…"
                Thread {
                    val result = PlatformWebhookTester.testNotification(
                        webhookUrl = hook,
                        platformAgentId = targetId,
                        signingKey = signingKey,
                    )
                    val summary = when (result) {
                        is WebhookTestResult.Ok ->
                            "测试通知已通：webhook 回 HTTP ${result.httpStatus}（只证明端点可达，不证明平台会用它唤醒对方）。"
                        is WebhookTestResult.HttpError ->
                            "测试通知不通：webhook 回 HTTP ${result.httpStatus}（${result.bodyPreview.ifBlank { "无回包说明" }}）。"
                        is WebhookTestResult.NetworkError ->
                            "测试通知发不出去：${result.message}"
                    }
                    runOnUiThread {
                        webhookTestStatus.text = summary
                        toast(summary)
                    }
                }.start()
            }
        }
        platformSection.addView(label("平台 Agent ID"))
        platformSection.addView(platformAgentIdField)
        platformSection.addView(label("平台地址"))
        platformSection.addView(platformHostField)
        platformSection.addView(platformEndpointNote)
        platformSection.addView(label("专用频道 ID"))
        platformSection.addView(platformChannelIdField)
        platformSection.addView(platformChannelNote)
        platformSection.addView(label("webhook 地址"))
        platformSection.addView(webhookUrlField)
        platformSection.addView(label("webhook 签名密钥值"))
        platformSection.addView(webhookSecretField)
        platformSection.addView(wakeApiBox)
        platformSection.addView(label("API 唤醒地址"))
        platformSection.addView(wakeApiUrlField)
        platformSection.addView(label("API key"))
        platformSection.addView(wakeApiKeyField)
        platformSection.addView(label("App 的平台凭证值"))
        platformSection.addView(platformTokenField)
        platformSection.addView(directGithubBox)
        platformSection.addView(testWebhookButton)
        platformSection.addView(webhookTestStatus)
        form.addView(platformSection)
        // 云端 Agent 专区（WhereverCode，2026-11-11）：只在选了“云端 Agent”时显示。
        // 在哪干活只做分组、不改变权限；角色开发+审查默认勾；钥匙保存时
        // 现生成、只存本机 Keystore，设置说明里展示出来让用户去对方
        // App 里填（保存后自动弹出一次设置说明）。
        val cloudSection = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val cloudHomeGroup = RadioGroup(this).apply { orientation = RadioGroup.VERTICAL }
        val cloudHomeCloud = RadioButton(this).apply { text = "云端" }
        val cloudHomeDevice = RadioButton(this).apply { text = "归到某设备下（只做分组，不改变权限）" }
        cloudHomeGroup.addView(cloudHomeCloud)
        cloudHomeGroup.addView(cloudHomeDevice)
        if (existing?.cloudHomeDeviceId != null) cloudHomeDevice.isChecked = true
        else cloudHomeCloud.isChecked = true
        val cloudHomeSpinner = Spinner(this)
        cloudHomeSpinner.adapter = ArrayAdapter(
            this,
            android.R.layout.simple_spinner_item,
            remoteDevices.map { "${it.displayName}（${it.host}:${it.port}）" },
        ).apply { setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item) }
        existing?.cloudHomeDeviceId?.let { id ->
            val index = remoteDevices.indexOfFirst { it.deviceId == id }
            if (index >= 0) cloudHomeSpinner.setSelection(index)
        }
        val roleDevBox = CheckBox(this).apply {
            text = "开发（领活写代码）"
            isChecked = existing?.cloudRoles?.contains(CloudAgent.ROLE_DEVELOP) ?: true
        }
        val roleReviewBox = CheckBox(this).apply {
            text = "审查（审查别人的交付）"
            isChecked = existing?.cloudRoles?.contains(CloudAgent.ROLE_REVIEW) ?: true
        }
        val roleDeliverBox = CheckBox(this).apply {
            text = "递代码（把交付的改动递给读不到 GitHub 的审查方）"
            isChecked = existing?.cloudRoles?.contains(CloudAgent.ROLE_DELIVER) ?: false
        }
        val canDispatchBox = CheckBox(this).apply {
            text = "允许它派活（开着能给其他 Agent 派活，关掉只能领活、读、交结果）"
            isChecked = existing?.canDispatch ?: true
        }
        val setupSheetButton = Button(this).apply {
            text = "查看设置说明（连接地址 + 钥匙 + 各 App 设置）"
            visibility = if (existing != null && CloudAgent.isCloudAgentRecord(existing)) View.VISIBLE else View.GONE
            setOnClickListener {
                val record = existing ?: return@setOnClickListener
                val key = cloudCredentialStore.loadKey(record.agentId)
                val sheet = if (key == null) {
                    "钥匙在 Keystore 里找不到：请重新保存一次该 Agent（保存时会生成一把新钥匙）。"
                } else {
                    CloudAgentSetupSheet.build(record, key, CloudAgentMcpEndpoint.publicUrl())
                }
                AlertDialog.Builder(this@MainActivity)
                    .setTitle("设置说明：${record.displayName}")
                    .setMessage(sheet)
                    .setPositiveButton("知道了", null)
                    .show()
            }
        }
        cloudSection.addView(label("在哪干活"))
        cloudSection.addView(cloudHomeGroup)
        cloudSection.addView(cloudHomeSpinner)
        cloudSection.addView(label("角色（可多选）"))
        cloudSection.addView(roleDevBox)
        cloudSection.addView(roleReviewBox)
        cloudSection.addView(roleDeliverBox)
        cloudSection.addView(canDispatchBox)
        cloudSection.addView(setupSheetButton)
        form.addView(cloudSection)
        val baseUrlLabel = label("服务地址")
        val modelLabel = label("模型")
        val adapterLabel = label("适配器 id")
        val binaryLabel = label("CLI 二进制名")
        val authRefLabel = label("密钥引用名")
        val secretLabel = label("密钥值")
        val capabilitiesLabel = label("能力")
        val limitsLabel = label("已知限制")
        val dispatchableLabel = label("任务权限")
        form.addView(label("当前类型配置"))
        form.addView(baseUrlLabel)
        form.addView(baseUrlField)
        form.addView(modelLabel)
        form.addView(modelField)
        form.addView(adapterLabel)
        form.addView(adapterField)
        form.addView(binaryLabel)
        form.addView(binaryField)
        form.addView(authRefLabel)
        form.addView(authRefField)
        form.addView(secretLabel)
        form.addView(secretField)
        form.addView(label("通用能力与限制"))
        form.addView(capabilitiesLabel)
        form.addView(capsField)
        form.addView(dispatchableLabel)
        form.addView(dispatchableBox)
        form.addView(limitsLabel)
        form.addView(limitsField)

        fun currentKind(): BrainKind = when {
            typeSub.isChecked -> BrainKind.SUBSCRIPTION
            typeCli.isChecked || typeDevice.isChecked -> BrainKind.AGENT_RUNTIME
            typePlatform.isChecked -> BrainKind.PLATFORM_AGENT
            typeCloud.isChecked -> BrainKind.CLOUD_AGENT
            else -> BrainKind.MODEL_API
        }
        // “设备上的 Agent”与“本机 CLI”共用 AGENT_RUNTIME，区别只在
        // deviceId：前者指向一台远程设备，后者 deviceId 为空。
        fun isDeviceAgent(): Boolean = typeDevice.isChecked
        fun isPlatformAgent(): Boolean = typePlatform.isChecked
        fun isCloudAgent(): Boolean = typeCloud.isChecked
        fun refreshVisibility() {
            val kind = currentKind()
            val isManus = kind == BrainKind.MODEL_API && manusBox.isChecked
            manusBox.visibility = if (kind == BrainKind.MODEL_API) View.VISIBLE else View.GONE
            baseUrlLabel.visibility = if (kind == BrainKind.MODEL_API) View.VISIBLE else View.GONE
            baseUrlField.visibility = if (kind == BrainKind.MODEL_API) View.VISIBLE else View.GONE
            modelLabel.visibility = if (kind == BrainKind.MODEL_API) View.VISIBLE else View.GONE
            modelField.visibility = if (kind == BrainKind.MODEL_API) View.VISIBLE else View.GONE
            modelField.hint = if (isManus) {
                "档位：standard / lite / max（默认 standard；“Manus 2.0 Lite”填 lite）"
            } else {
                "模型，如 deepseek-flash"
            }
            binaryLabel.visibility = if (kind == BrainKind.AGENT_RUNTIME) View.VISIBLE else View.GONE
            binaryField.visibility = if (kind == BrainKind.AGENT_RUNTIME) View.VISIBLE else View.GONE
            binaryField.hint = if (isDeviceAgent()) "设备上的 CLI 二进制名，如 codex" else "CLI 二进制名，如 codebuddy"
            val adapterVisible = kind in setOf(BrainKind.MODEL_API, BrainKind.SUBSCRIPTION, BrainKind.AGENT_RUNTIME)
            adapterLabel.visibility = if (adapterVisible) View.VISIBLE else View.GONE
            adapterField.visibility = adapterLabel.visibility
            deviceSection.visibility = if (isDeviceAgent()) View.VISIBLE else View.GONE
            platformSection.visibility = if (isPlatformAgent()) View.VISIBLE else View.GONE
            cloudSection.visibility = if (isCloudAgent()) View.VISIBLE else View.GONE
            cloudHomeSpinner.visibility = if (isCloudAgent() && cloudHomeDevice.isChecked) View.VISIBLE else View.GONE
            authRefLabel.visibility = if (kind == BrainKind.MODEL_API) View.VISIBLE else View.GONE
            authRefField.visibility = if (kind == BrainKind.MODEL_API) View.VISIBLE else View.GONE
            secretLabel.visibility = if (kind == BrainKind.MODEL_API) View.VISIBLE else View.GONE
            secretField.visibility = if (kind == BrainKind.MODEL_API) View.VISIBLE else View.GONE
            val commonVisibility = if (kind == BrainKind.CLOUD_AGENT) View.GONE else View.VISIBLE
            capabilitiesLabel.visibility = commonVisibility
            capsField.visibility = commonVisibility
            limitsLabel.visibility = commonVisibility
            limitsField.visibility = commonVisibility
            dispatchableLabel.visibility = commonVisibility
            dispatchableBox.visibility = commonVisibility
        }
        typeGroup.setOnCheckedChangeListener { _, _ -> refreshVisibility() }
        cloudHomeGroup.setOnCheckedChangeListener { _, _ -> refreshVisibility() }
        manusBox.setOnCheckedChangeListener { _, _ -> refreshVisibility() }
        refreshVisibility()

        if (existing == null) {
            // 网页版 Agent 入口并进本对话框（Funk 2026-11-28 纠正：全 App
            // 只此一个添加入口，Agent 页不再单独分节）：点行关本框、开席位管理。
            val seatPoolEntry = UiKit.text(this, "号池", 15f, R.color.accent, bold = true).apply {
                setBackgroundResource(R.drawable.bg_card)
                setPadding(dp(14), dp(12), dp(14), dp(12))
                setOnClickListener {
                    agentFormDialog?.dismiss()
                    seatPoolManager.show()
                }
            }
            val webSeatEntry = UiKit.text(this, "网页版 Agent", 15f, R.color.accent, bold = true).apply {
                setBackgroundResource(R.drawable.bg_card)
                setPadding(dp(14), dp(12), dp(14), dp(12))
                setOnClickListener {
                    agentFormDialog?.dismiss()
                    webSeatManager.show()
                }
            }
            form.addView(seatPoolEntry, 0)
            form.addView(webSeatEntry, 1)
            form.addView(
                UiKit.text(
                    this,
                    "席位住在 App 内嵌浏览器里，你登录自己的账号，打开 App 时在频道里应声。",
                    12f, R.color.text_secondary,
                ).apply { setPadding(0, dp(6), 0, dp(10)) },
                1,
            )
        }
        val scroll = ScrollView(this).apply { addView(form) }
        val formBuilder = AlertDialog.Builder(this)
            .setTitle(if (existing == null) "添加 Agent" else "编辑 Agent")
            .setView(scroll)
            .setPositiveButton("保存", null)
            .setNegativeButton("取消", null)
        if (existing == null) {
            formBuilder.setNeutralButton("自动发现") { _, _ -> discoverAgentsFromDevices() }
        }
        val dialog = formBuilder.create()
        agentFormDialog = dialog
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val kind = currentKind()
                val name = nameField.text.toString().trim()
                // 设备上的 Agent（WhereverCode，2026-11-11）：记录由 DeviceAgentForm
                // 纯逻辑拼（deviceId/deviceFolder 由表单值定），不建本机
                // CLI 大脑 stub——远端二进制不是手机沙箱里的 CLI；
                // 不走通用大脑，聊天走 Hand 直连（见 AgentChatRouter）。
                if (isDeviceAgent()) {
                    val selectedDevice = remoteDevices.getOrNull(deviceSpinner.selectedItemPosition)
                    val built = DeviceAgentForm.buildRecord(
                        name = name,
                        agentId = existing?.agentId ?: slugAgentId(name),
                        devicesEmpty = remoteDevices.isEmpty(),
                        deviceId = selectedDevice?.deviceId,
                        binary = binaryField.text.toString(),
                        deviceFolder = deviceFolderField.text.toString(),
                        adapterId = adapterField.text.toString(),
                        capabilities = capsField.text.toString().split(",").map { it.trim() }.filter { it.isNotEmpty() },
                        dispatchable = dispatchableBox.isChecked,
                        knownLimits = limitsField.text.toString().trim().ifBlank { null },
                        existing = existing,
                    )
                    when (built) {
                        is DeviceAgentForm.Result.Rejected -> {
                            toast(built.message)
                            return@setOnClickListener
                        }
                        is DeviceAgentForm.Result.Ok -> {
                            val record = built.record
                            // 与下方三类共用同一套“id 唯一 + 落盘 + 关框 +
                            // 提示”；这里单独写一份，不动三类的保存路径。
                            var finalId = record.agentId
                            if (existing == null && agentStore.getAgent(finalId) != null) {
                                var suffix = 2
                                while (agentStore.getAgent("$finalId-$suffix") != null) suffix += 1
                                finalId = "$finalId-$suffix"
                                toast("id 已存在，已改为 $finalId。")
                            }
                            try {
                                agentStore.saveAgent(record.copy(agentId = finalId))
                            } catch (e: Exception) {
                                toast("保存失败：${e.message}")
                                return@setOnClickListener
                            }
                            dialog.dismiss()
                            val paired = try {
                                pairingStore.load(selectedDevice?.deviceId ?: "")?.state == PairingState.CONFIRMED
                            } catch (_: Exception) {
                                false
                            }
                            toast(
                                "已保存 Agent：$name（设备上的 Agent，走远程 Hand 路由" +
                                    if (paired) "）" else "；设备尚未配对，配对后才能对话）",
                            )
                            refreshAgents()
                            return@setOnClickListener
                        }
                    }
                }
                // 平台 Agent（WhereverCode，2026-11-11）：记录由 PlatformAgentForm
                // 纯逻辑拼，不建大脑 stub、不走通用大脑，聊天走平台频道
                // （见 AgentChatRouter.UsePlatformAgent）。平台凭证与
                // webhook 签名密钥只进本机 Keystore，记录里只存引用名。
                if (isPlatformAgent()) {
                    // id 唯一性先定（后缀影响 webhook 密钥引用名，须在拼
                    // 记录之前定下来；改名提示只在真正保存成功时再 toast）。
                    var finalId = existing?.agentId ?: slugAgentId(name)
                    var renamed = false
                    if (existing == null && agentStore.getAgent(finalId) != null) {
                        var suffix = 2
                        while (agentStore.getAgent("$finalId-$suffix") != null) suffix += 1
                        finalId = "$finalId-$suffix"
                        renamed = true
                    }
                    val built = PlatformAgentForm.buildRecord(
                        name = name,
                        agentId = finalId,
                        platformAgentId = platformAgentIdField.text.toString(),
                        platformHost = platformHostField.text.toString(),
                        platformChannelId = platformChannelIdField.text.toString(),
                        webhookUrl = webhookUrlField.text.toString(),
                        webhookSecretRef = if (webhookSecretField.text.toString().isNotBlank() ||
                            existing?.webhookSecretRef != null
                        ) {
                            PlatformAgentCredentialStore.webhookSecretRefFor(finalId)
                        } else {
                            null
                        },
                        wakeMethod = if (wakeApiBox.isChecked) SeatWakeMethod.API else SeatWakeMethod.WEBHOOK,
                        wakeApiUrl = wakeApiUrlField.text.toString(),
                        wakeApiKeyRef = if (wakeApiKeyField.text.toString().isNotBlank() ||
                            existing?.wakeApiKeyRef != null
                        ) {
                            PlatformAgentCredentialStore.wakeApiKeyRefFor(finalId)
                        } else {
                            null
                        },
                        directGithubRead = directGithubBox.isChecked,
                        capabilities = capsField.text.toString().split(",").map { it.trim() }.filter { it.isNotEmpty() },
                        dispatchable = dispatchableBox.isChecked,
                        knownLimits = limitsField.text.toString().trim().ifBlank { null },
                        existing = existing,
                    )
                    when (built) {
                        is PlatformAgentForm.Result.Rejected -> {
                            toast(built.message)
                            return@setOnClickListener
                        }
                        is PlatformAgentForm.Result.Ok -> {
                            val record = built.record
                            try {
                                val typedToken = platformTokenField.text.toString()
                                if (typedToken.isNotBlank()) {
                                    platformCredentialStore.savePlatformToken(typedToken)
                                    LocalPlatform.armSeatUplink(applicationContext)
                                }
                                val typedSecret = webhookSecretField.text.toString()
                                if (typedSecret.isNotBlank()) {
                                    platformCredentialStore.saveWebhookSecret(finalId, typedSecret)
                                }
                                val typedWakeKey = wakeApiKeyField.text.toString()
                                if (typedWakeKey.isNotBlank()) {
                                    platformCredentialStore.saveWakeApiKey(finalId, typedWakeKey)
                                }
                                agentStore.saveAgent(record)
                            } catch (e: Exception) {
                                toast("保存失败：${e.message}")
                                return@setOnClickListener
                            }
                            dialog.dismiss()
                            if (renamed) toast("id 已存在，已改为 $finalId。")
                            val tokenNote = if (platformTokenField.text.toString().isNotBlank() ||
                                platformCredentialStore.loadPlatformToken() != null
                            ) {
                                "走平台通道对话"
                            } else {
                                "平台凭证未填：先保存了记录，对话前请在表单里填入 App 的平台凭证"
                            }
                            toast("已保存 Agent：$name（平台 Agent，$tokenNote）")
                            refreshAgents()
                            return@setOnClickListener
                        }
                    }
                }
                // 云端 Agent（WhereverCode，2026-11-11）：记录由 CloudAgentForm
                // 纯逻辑拼，不建大脑 stub、不走通用大脑——对方把 App 加
                // 为自定义 MCP 连接器、自己来领单。钥匙保存时现生成、
                // 只存本机 Keystore；保存后弹出设置说明（连接地址 +
                // 钥匙 + 各 App 设置）。
                if (isCloudAgent()) {
                    var finalId = existing?.agentId ?: slugAgentId(name)
                    if (existing == null && agentStore.getAgent(finalId) != null) {
                        var suffix = 2
                        while (agentStore.getAgent("$finalId-$suffix") != null) suffix += 1
                        finalId = "$finalId-$suffix"
                        toast("id 已存在，已改为 $finalId。")
                    }
                    val roles = mutableListOf<String>()
                    if (roleDevBox.isChecked) roles += CloudAgent.ROLE_DEVELOP
                    if (roleReviewBox.isChecked) roles += CloudAgent.ROLE_REVIEW
                    if (roleDeliverBox.isChecked) roles += CloudAgent.ROLE_DELIVER
                    val homeDevice = if (cloudHomeDevice.isChecked) {
                        remoteDevices.getOrNull(cloudHomeSpinner.selectedItemPosition)?.deviceId
                    } else {
                        null
                    }
                    val built = CloudAgentForm.buildRecord(
                        name = name,
                        agentId = finalId,
                        cloudHomeDeviceId = homeDevice,
                        roles = roles,
                        canDispatch = canDispatchBox.isChecked,
                        keyRef = CloudAgentCredentialStore.keyRefFor(finalId),
                        capabilities = capsField.text.toString().split(",").map { it.trim() }.filter { it.isNotEmpty() },
                        dispatchable = dispatchableBox.isChecked,
                        knownLimits = limitsField.text.toString().trim().ifBlank { null },
                        existing = existing,
                    )
                    when (built) {
                        is CloudAgentForm.Result.Rejected -> {
                            toast(built.message)
                            return@setOnClickListener
                        }
                        is CloudAgentForm.Result.Ok -> {
                            val record = built.record
                            try {
                                var key = cloudCredentialStore.loadKey(finalId)
                                if (key == null) {
                                    key = CloudAgentCredentialStore.generateKey()
                                    cloudCredentialStore.saveKey(finalId, key)
                                }
                                agentStore.saveAgent(record)
                                dialog.dismiss()
                                toast("已保存 Agent：$name（云端 Agent，钥匙已生成并只存本机 Keystore）")
                                refreshAgents()
                                AlertDialog.Builder(this@MainActivity)
                                    .setTitle("设置说明：$name")
                                    .setMessage(
                                        CloudAgentSetupSheet.build(
                                            record,
                                            key,
                                            CloudAgentMcpEndpoint.publicUrl(),
                                        ),
                                    )
                                    .setPositiveButton("知道了", null)
                                    .show()
                            } catch (e: Exception) {
                                toast("保存失败：${e.message}")
                                return@setOnClickListener
                            }
                            return@setOnClickListener
                        }
                    }
                }
                val baseUrl = baseUrlField.text.toString().trim().ifBlank { null }
                val rawModel = modelField.text.toString().trim().ifBlank { null }
                // Manus（云端任务型）：服务地址留空默认 https://api.manus.ai；
                // 模型栏填的是任务档位（standard / lite / max），不是模型 ID——
                // "Manus 2.0 Lite" 映射为 lite；未知值拒绝保存，不原样传入。
                if (kind == BrainKind.MODEL_API && manusBox.isChecked && rawModel != null &&
                    !ManusTaskAdapter.isKnownManusProfileInput(rawModel)
                ) {
                    toast("Manus 档位只能填 standard / lite / max（“Manus 2.0 Lite”填 lite）。")
                    return@setOnClickListener
                }
                val resolvedBaseUrl = if (kind == BrainKind.MODEL_API && manusBox.isChecked && baseUrl == null) {
                    ManusTaskAdapter.DEFAULT_BASE_URL
                } else {
                    baseUrl
                }
                val model = if (kind == BrainKind.MODEL_API && manusBox.isChecked) {
                    ManusTaskAdapter.agentProfileFor(rawModel) ?: "standard"
                } else {
                    rawModel
                }
                val adapterId = adapterField.text.toString().trim().ifBlank {
                    when (kind) {
                        BrainKind.MODEL_API -> if (manusBox.isChecked) "manus" else "deepseek"
                        BrainKind.SUBSCRIPTION -> "subscription"
                        BrainKind.AGENT_RUNTIME -> binaryField.text.toString().trim().ifBlank { "cli" }
                        // 平台/云端 Agent 在上面已提前保存、到不了这里；
                        // 分支只为让 when 穷尽（BrainKind 新增的两项）。
                        BrainKind.PLATFORM_AGENT -> PlatformAgent.ADAPTER_ID
                        BrainKind.CLOUD_AGENT -> CloudAgent.ADAPTER_ID
                    }
                }
                val binary = binaryField.text.toString().trim().ifBlank { null }
                val authRef = authRefField.text.toString().trim().ifBlank { null }
                val secret = secretField.text.toString()
                if (secret.isNotBlank() && authRef == null) {
                    toast("填了密钥值时必须填密钥引用名。")
                    return@setOnClickListener
                }
                val agentKind = when (kind) {
                    BrainKind.MODEL_API -> if (baseUrl != null && AgentRecord.isLocalModelUrl(baseUrl)) AgentKind.LOCAL_MODEL else AgentKind.CLOUD
                    BrainKind.SUBSCRIPTION -> AgentKind.CLOUD
                    BrainKind.AGENT_RUNTIME -> AgentKind.DEVICE
                    BrainKind.PLATFORM_AGENT -> AgentKind.CLOUD
                    BrainKind.CLOUD_AGENT -> AgentKind.CLOUD
                }
                val access = when (kind) {
                    BrainKind.MODEL_API -> AgentAccess.API
                    BrainKind.SUBSCRIPTION -> AgentAccess.APP
                    BrainKind.AGENT_RUNTIME -> AgentAccess.CLI
                    BrainKind.PLATFORM_AGENT -> AgentAccess.WEBHOOK
                    BrainKind.CLOUD_AGENT -> AgentAccess.CONNECTOR
                }
                val agentId = existing?.agentId ?: slugAgentId(name)
                val record = AgentRecord(
                    agentId = agentId,
                    displayName = name,
                    kind = agentKind,
                    access = access,
                    brainKind = kind,
                    adapterId = adapterId,
                    binary = binary,
                    baseUrl = resolvedBaseUrl,
                    model = model,
                    authRef = authRef,
                    capabilities = capsField.text.toString().split(",").map { it.trim() }.filter { it.isNotEmpty() },
                    quotaRule = existing?.quotaRule ?: AgentRecord.defaultQuotaRule(agentKind),
                    dispatchable = dispatchableBox.isChecked,
                    // 开关（2026-11-12）：编辑不重置开关——停用的改完仍是停用。
                    enabled = existing?.enabled ?: true,
                    knownLimits = limitsField.text.toString().trim().ifBlank { null },
                    addHint = existing?.addHint,
                    loginState = existing?.loginState ?: wherevercode.agent.core.agent.AgentLoginState.UNKNOWN,
                    lastTestedAtEpochSeconds = existing?.lastTestedAtEpochSeconds,
                    lastTestSummary = existing?.lastTestSummary,
                    createdAtEpochSeconds = existing?.createdAtEpochSeconds ?: 0,
                    updatedAtEpochSeconds = existing?.updatedAtEpochSeconds ?: 0,
                )
                val errors = record.validate()
                if (errors.isNotEmpty()) {
                    toast("保存失败：${errors.joinToString("；")}")
                    return@setOnClickListener
                }
                // 添加 Agent → 大脑接线（WhereverCode 紧急开发，2026-11-11）：表单以前
                // 只存 AgentRecord，不建 BrainConfig，聊天路由找不到配置，
                // Agent 永远“未接入”。当时在此顺带落盘一条通用大脑配置；
                // 差异 18 方案 A（B2）起不再落盘：这里只算出通用配置的
                // id 与密钥引用给记录和 Keystore 用，配置本体由发送路径
                // 按记录现场合成（内存，见 AgentBrainWiring.sessionConfigFor）；
                // 编辑时已能走落盘配置的既有 Agent 不动（下面的 resolve
                // 命中 UseBrain 就不重算），只修不通的。
                val components = brainComponents
                val configs = components?.runtimeConfigStore?.listConfigs().orEmpty()
                val isNewAgent = existing == null
                var dedicatedKeyNote: String? = null
                val genericBrain: BrainConfig? = when {
                    kind != BrainKind.MODEL_API -> null
                    AgentBrainWiring.isManus(record) -> null
                    !isNewAgent && components != null &&
                        AgentChatRouter.resolve(
                            record, configs, components::isBrainConfigured,
                            isRemoteAgent = ::isRemoteAgent,
                            isManusConfigured = ::isManusConfigured,
                            isPlatformAgentConfigured = ::isPlatformAgentConfigured,
                        ) is AgentChatRoute.UseBrain -> {
                        if (AgentSecretEdit.shouldWriteSecret(secret)) {
                            dedicatedKeyNote = "对话走设置里已接好的大脑，表单里新填的 Key 未生效（要换 Key 请去设置里改对应大脑）"
                        }
                        null
                    }
                    components == null -> {
                        toast("大脑还在加载，请稍候再保存。")
                        return@setOnClickListener
                    }
                    else -> AgentBrainWiring.brainConfigFor(record, configs)
                }
                val wired = genericBrain?.let { AgentBrainWiring.wiredRecord(record, it) } ?: record
                // 密钥：新填的写到通用大脑的引用名下；没新填时，编辑旧记录
                // 且旧引用名下已有 Key 的，把旧 Key 迁到通用引用名下；
                // 两者都没 Key 且不是本机模型时拒绝保存（无 Key 的通用大脑
                // 发不出消息，存了也是坏的）。
                var keyToStore: String? = null
                if (genericBrain != null) {
                    if (AgentSecretEdit.shouldWriteSecret(secret)) {
                        keyToStore = secret
                    } else if (existing?.authRef != null) {
                        keyToStore = try {
                            brainKeyStore.getSecret(existing.authRef)?.takeIf { it.isNotBlank() }
                        } catch (_: Exception) {
                            null
                        }
                    }
                    if (keyToStore == null && AgentBrainWiring.requiresKey(record)) {
                        toast("保存失败：模型 API 需要填写密钥值（只存本机 Keystore）。本机模型可不填。")
                        return@setOnClickListener
                    }
                }
                // CLI Agent：全局 CLI 大脑（cli-membership）只有一个，
                // 保存时若还没有就按这次填的二进制建一个 stub（登录态仍是
                // 未验证，对话前须在设置里点“验证一次”）；已接了另一个
                // 二进制时不动它，只如实提示。
                var cliNote: String? = null
                // OpenCode 本机走 ACP 直连，不建 CLI 会员大脑 stub。
                if (kind == BrainKind.AGENT_RUNTIME &&
                    !binary.equals("opencode", ignoreCase = true)) {
                    if (components == null) {
                        toast("大脑还在加载，请稍候再保存。")
                        return@setOnClickListener
                    }
                    val cliConfig = components.configStore.getConfig(BrainBootstrap.CLI_BRAIN_ID)
                    when {
                        cliConfig == null -> {
                            val stub = BrainConfig(
                                brainId = BrainBootstrap.CLI_BRAIN_ID,
                                kind = BrainKind.SUBSCRIPTION,
                                adapterId = BrainBootstrap.CLI_BRAIN_ID,
                                label = "CLI 会员额度",
                                baseUrl = null,
                                model = "",
                                authRef = null,
                                cliBinary = binary,
                            )
                            components.configStore.saveConfig(stub)
                            BrainAdapterRegistry.registerConfig(stub)
                            cliNote = "CLI 需先在设置里点“验证一次”才能对话"
                        }
                        cliConfig.cliBinary != binary ->
                            cliNote = "CLI 大脑当前接的是 ${cliConfig.cliBinary}，不是 $binary，请先在设置里切换 CLI 再对话"
                        cliConfig.loginState != AgentLoginState.LOGGED_IN ->
                            cliNote = "CLI 需先在设置里点“验证一次”才能对话"
                    }
                }
                // 订阅 Agent：走 SIWC ChatGPT；没登录时如实提示，不造假。
                var subNote: String? = null
                if (kind == BrainKind.SUBSCRIPTION && components != null &&
                    !components.isBrainConfigured(BrainBootstrap.SIWC_BRAIN_ID)
                ) {
                    subNote = "订阅 Agent 需先在设置里完成 ChatGPT 登录才能对话"
                }
                // 差异 18 方案 A（B2）：先存 Key，再存记录——大脑配置
                // 不再落盘，记录自带地址/模型/密钥引用，发送时现场
                // 合成内存配置；删 Agent 后模型页与设置页大脑列表都
                // 不留残留条目。Key 存失败时记录也不存，不留半截状态。
                try {
                    if (genericBrain != null) {
                        val key = keyToStore
                        if (key != null) {
                            genericBrain.authRef?.let { brainKeyStore.putSecret(it, key) }
                        }
                    } else if (AgentSecretEdit.shouldWriteSecret(secret) && authRef != null) {
                        brainKeyStore.putSecret(authRef, secret)
                    }
                } catch (e: Exception) {
                    toast("保存失败：${e.message}")
                    return@setOnClickListener
                }
                if (agentStore.getAgent(agentId) == null && existing == null) {
                    // 新建时 id 必须唯一（slug 冲突时加后缀）。
                    var candidate = agentId
                    var suffix = 2
                    while (agentStore.getAgent(candidate) != null) {
                        candidate = "$agentId-$suffix"
                        suffix += 1
                    }
                    if (candidate != agentId) {
                        toast("id 已存在，已改为 $candidate。")
                    }
                    try {
                        agentStore.saveAgent(wired.copy(agentId = candidate))
                    } catch (e: Exception) {
                        toast("保存失败：${e.message}")
                        return@setOnClickListener
                    }
                } else {
                    try {
                        agentStore.saveAgent(wired)
                    } catch (e: Exception) {
                        toast("保存失败：${e.message}")
                        return@setOnClickListener
                    }
                }
                dialog.dismiss()
                val note = when {
                    genericBrain != null -> "（可直接对话）"
                    dedicatedKeyNote != null -> "（$dedicatedKeyNote）"
                    cliNote != null -> "（$cliNote）"
                    subNote != null -> "（$subNote）"
                    else -> ""
                }
                toast("已保存 Agent：$name$note")
                refreshAgents()
            }
        }
        dialog.show()
    }

    private fun slugAgentId(name: String): String {
        // 只留 ASCII 小写字母/数字：AgentRecord.validate 的 id 规则
        // （^[a-z0-9][a-z0-9_-]*$）不接受中文——isLetterOrDigit()
        // 对汉字也返回 true，旧写法给中文名算出的 id 存不进去，
        // 表单会报“Agent id 只能用小写字母、数字、-、_”。
        val slug = name.lowercase()
            .map { if (it in 'a'..'z' || it in '0'..'9') it else '-' }
            .joinToString("")
            .trim('-')
            .ifBlank { "agent" }
        return slug.take(40)
    }

    private fun rememberDefaultConversationPartner(agentId: String?) {
        val prefs = getSharedPreferences("chat_partner_prefs", MODE_PRIVATE)
        prefs.edit().apply {
            if (agentId.isNullOrBlank()) remove("default_agent_id")
            else putString("default_agent_id", agentId)
        }.apply()
    }

    /** Returns the saved default only while that Agent still exists and is enabled. */
    private fun loadDefaultConversationPartner(): AgentRecord? {
        val prefs = getSharedPreferences("chat_partner_prefs", MODE_PRIVATE)
        val agentId = prefs.getString("default_agent_id", null)?.takeIf { it.isNotBlank() }
            ?: return null
        val agent = try {
            agentStore.getAgent(agentId)
        } catch (_: Exception) {
            null
        }
        if (agent == null || !agent.enabled) {
            prefs.edit().remove("default_agent_id").apply()
            return null
        }
        return agent
    }

    /**
     * 打开与某 Agent 的独立会话（会话账本 PRIVATE 会话；消息按 Agent
     * 路由，见 [AgentChatRouter]——不再是“消息走大脑”）。
     */
    private fun openAgentSession(agent: AgentRecord, forceNewSession: Boolean = false) {
        // Agent 开关（2026-11-12）：停用的 Agent 不开新对话——现读
        // 记录（不用传进来的旧对象，开关翻完立即生效）；已打开的会话
        // 由 sendPrompt 的发送守门拦下，不在这里处理。
        val liveEnabled = try {
            agentStore.getAgent(agent.agentId)?.enabled ?: true
        } catch (_: Exception) {
            true
        }
        if (!liveEnabled) {
            toast("该 Agent 已停用：在 Agent 页重新启用后可对话。")
            return
        }
        val components = brainComponents ?: run {
            toast("大脑还在加载，请稍候再打开对话。")
            return
        }
        Thread {
            try {
                val existing = if (forceNewSession) null else {
                    components.sessionLedger.listSessions("user").firstOrNull { session ->
                        session.kind == SessionKind.PRIVATE && agent.agentId in session.members
                    }
                }
                val session = existing ?: components.sessionLedger.createSession(
                    name = agent.displayName,
                    kind = SessionKind.PRIVATE,
                    ownerId = "user",
                    members = listOf(agent.agentId),
                )
                val isNew = existing == null
                runOnUiThread {
                    // WhereverCode 修复（2026-11-11，新对话也带尾巴）：刚点过新对话
                    // 的干净状态（无会话 id、无轮次）下打开 Agent 会话时
                    // 传 fresh=true——不把该 Agent 缓存的旧轮次（连同
                    // 它的尾巴）带回来，新对话才真正干净。其他情况
                    // （切换会话、打开历史）不传，历史照常恢复。
                    val fresh = chatViewModel.currentSessionId() == null &&
                        chatViewModel.stateNow().turns.isEmpty()
                    if (chatViewModel.switchSession(session.sessionId, agent.displayName, agent, fresh)) {
                        inConversation = true
                        showEntry(DrawerController.ID_NEW_CONVERSATION)
                        if (isNew) {
                            // 阶段 A：提示必须与实际路由一致。未接入的目标如实
                            // 写“未接入”，不写“消息走大脑”。
                            val route = resolveAgentRouteForDisplay(agent, components)
                            // 阶段 B：远端 Agent 的任务由远端泵发到设备上执行，
                            // 不再是“等它认领（跨设备执行待 P2）”。
                            // 阶段 C：Manus 的任务型指令直接在聊天里创建
                            // Manus 任务执行，任务页指派暂不支持 Manus 认领。
                            val taskNote = if (route is AgentChatRoute.UseRemoteAgent) {
                                "单聊直连不建任务；任务中心指派才进入任务页 queued，由远端泵发到设备上执行。"
                            } else if (route is AgentChatRoute.UseLocalAcp) {
                                "单聊直连不建任务；派活请走任务中心。"
                            } else if (route is AgentChatRoute.UseWebSeat) {
                                "在对话里发消息走单聊直连内嵌页回复，失败显式报错；任务页指派暂不支持网页席位。"
                            } else if (route is AgentChatRoute.UseManus) {
                                "聊天里的任务型指令会直接创建 Manus 任务执行；任务页指派暂不支持 Manus 认领。"
                            } else if (route is AgentChatRoute.UsePlatformAgent) {
                                "聊天里的任务型指令会直接发给它执行；任务页指派暂不支持平台 Agent 认领。"
                            } else if (CloudAgent.isCloudAgentRecord(agent)) {
                                "任务页指派暂不支持云端 Agent：它要把 App 加为自定义 MCP 连接器、自己来领单，且 App 的 MCP 端点尚未开通。"
                            } else {
                                "单聊消息按上方路由发送；派活请走任务中心。"
                            }
                            chatViewModel.note(
                                AgentChatRouter.describeRoute(agent, route) + taskNote,
                            )
                        }
                    }
                }
            } catch (e: Exception) {
                runOnUiThread { toast("打开对话失败：${e.message}") }
            }
        }.start()
    }

    /** C13: all explicit task entry points share the existing TaskStore/runner pipeline. */
    private var taskComposerLoading = false

    private fun showCreateTaskDialog(
        initialGoal: String = "",
        initialAgentId: String? = null,
        onCreated: () -> Unit = {},
    ) {
        val components = brainComponents ?: run {
            toast("任务组件正在加载，请稍后重试。")
            return
        }
        if (taskComposerLoading) return
        taskComposerLoading = true
        val initialProjectId = currentChatProjectId()
        Thread {
            try {
                val projects = projectStore.listProjects()
                val agents = agentStore.listAgents()
                runOnUiThread {
                    taskComposerLoading = false
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    CreateTaskDialog(this, projects, agents, initialGoal, initialProjectId, initialAgentId) {
                        goal, agentId, projectId, complete ->
                        Thread {
                            try {
                                val task = TaskComposer.submit(components.taskStore, agentStore, projectStore,
                                    goal, agentId, projectId, components.runtimeConfigStore.currentBrainId())
                                runOnUiThread {
                                    if (isFinishing || isDestroyed) return@runOnUiThread
                                    complete(null)
                                    onCreated()
                                    toast("任务 ${task.taskId.take(8)} 已创建，等待执行器认领。")
                                    showEntry(DrawerController.ID_TASKS)
                                    refreshTasks()
                                    openTaskDetail(task.taskId)
                                }
                            } catch (e: Exception) {
                                runOnUiThread { complete(e.message ?: "创建失败，请重试") }
                            }
                        }.start()
                    }.show()
                }
            } catch (e: Exception) {
                runOnUiThread {
                    taskComposerLoading = false
                    toast("读取项目或成员失败，请重试。")
                }
            }
        }.start()
    }

    private fun assignTaskToAgent(agent: AgentRecord) {
        showCreateTaskDialog(initialAgentId = agent.agentId)
    }

    /** 测试某 Agent 的连接（结果写回记录：登录态 + 摘要 + 时间）。 */
    private fun testAgentConnection(agent: AgentRecord) {
        toast("正在测试 ${agent.displayName} 的连接…")
        Thread {
            try {
                val updated = agentTester.testAndUpdate(agent) { ref ->
                    ref?.let { brainKeyStore.getSecret(it) }
                }
                agentStore.saveAgent(updated)
                runOnUiThread {
                    toast(updated.lastTestSummary ?: "测试完成。")
                    refreshAgents()
                }
            } catch (e: Exception) {
                runOnUiThread { toast("测试失败：${e.message}") }
            }
        }.start()
    }

    /**
     * WhereverCode 修复（2026-11-11，能用的 Agent 显示“未验证”）：一次真实
     * 往返成功后把该 Agent 标成已验证。Agent 真回了消息是比 hello
     * 探测更强的可用证据，状态标签必须反映对方的真实情况；已是
     * LOGGED_IN 时不动（不重写摘要、不刷时间）。后台读最新记录再
     * 存、UI 刷新，与 testAgentConnection 同款模式；标验证失败不
     * 打断聊天（状态标签下次打开 Agent 页时仍按旧值显示，不伪造、
     * 不报错打扰对话）。
     */
    private fun markAgentVerifiedByRealRound(agent: AgentRecord) {
        if (agent.loginState == AgentLoginState.LOGGED_IN) return
        Thread {
            try {
                val current = agentStore.getAgent(agent.agentId) ?: agent
                if (current.loginState == AgentLoginState.LOGGED_IN) return@Thread
                agentStore.saveAgent(
                    current.copy(
                        loginState = AgentLoginState.LOGGED_IN,
                        lastTestSummary = "认证通过：${current.displayName} 已在对话中真实回过消息（真实往返成功，非 hello 探测）。",
                    ),
                )
                runOnUiThread { refreshAgents() }
            } catch (_: Exception) {
                // 标验证失败不打断聊天，见上。
            }
        }.start()
    }

    /**
     * 远端设备 Agent 探针（WhereverCode 修复，2026-11-11）：问设备上的 Hand，
     * 不问本机沙箱。hello 握手只交换公钥与 Agent 清单，不含秘密、
     * 不执行命令；复用加设备时的同一条握手（probeAndAddRemoteDevice
     * 用 fetchHelloUnverified 首探，本处设备已在册，用 fetchHello
     * 再核对 device_id 一致，防串话）。在 testAgentConnection 的
     * 后台线程里跑，runBlocking 在此线程内是安全的（与
     * probeAndAddRemoteDevice 同模式）。设备未添加/未配对时如实
     * 报未添加/未配对，绝不回落本机沙箱测试。
     */
    private fun probeRemoteDeviceAgent(record: AgentRecord): DeviceProbeResult {
        val deviceId = record.deviceId
            ?: return DeviceProbeResult.Unreachable("该 Agent 没有归属设备 id，无法做远端探测。")
        val device = try {
            remoteDeviceStore.getDevice(deviceId)
        } catch (_: Exception) {
            null
        } ?: return DeviceProbeResult.Unreachable("设备 $deviceId 未添加：请先在设备页添加该设备。")
        // WhereverCode 修复（2026-11-11）：配对读取与对话通道同一顺序（持久库
        // 优先，再读迁移库），见 loadPairingRecord。
        val pairing = loadPairingRecord(
            deviceId,
            brainComponents?.pairingTrustStore,
            pairingStore,
        )
        if (pairing == null || pairing.state != PairingState.CONFIRMED) {
            return DeviceProbeResult.Unreachable("设备 ${device.displayName} 未配对：请先在设备页完成配对，配对后才能测试。")
        }
        val peer = device.toDiscoveredPeer(pairing.fingerprintSha256)
        val identity = try {
            deviceIdentityStore.getOrCreate()
        } catch (e: Exception) {
            return DeviceProbeResult.Unreachable("本机设备身份不可用：${e.message ?: "未知错误"}。")
        }
        val hello = try {
            runBlocking { directTransport.fetchHello(peer, identity.deviceId, identity.publicKey) }
        } catch (e: Exception) {
            return DeviceProbeResult.Unreachable("与 ${device.displayName} 的 hello 握手失败：${e.message ?: "未知错误"}。")
        }
        // P1 能力卡：hello 成功，存仓库快照。
        noteHelloForCapabilityCards(hello)
        // WhereverCode 修复（2026-11-11，hello 通、run 就 reset）：本机在远端
        // 的配对状态是 PENDING 时，hello 通、但 run 调用会被服务端
        // 拒绝。不能因为 hello 通就报 Available，必须单独报待批准，
        // 否则用户看到“远端可用”，一发消息就 reset。"" 是旧版服务端
        // 没给状态，不知道——按老样子走（不挡路，由调用时的明确
        // 错误再报）。
        if (hello.clientStatus == "PENDING") {
            return DeviceProbeResult.PendingApproval(device.displayName)
        }
        val info = hello.agents.firstOrNull { it.agentId == record.agentId }
            ?: return DeviceProbeResult.AgentMissing(device.displayName)
        if (!info.available) {
            return DeviceProbeResult.AgentUnavailable(device.displayName, info.folder)
        }
        return DeviceProbeResult.Available(device.displayName, info.displayName, info.folder)
    }

    /**
     * 差异 18 方案 A（B2）：显示用路由判定（打开会话的路由说明、
     * 顶部横幅的「未接入」标注）——必须与发送路径同口径：临时把
     * Agent 的内存合成配置挂进引擎注册表再判定，判完即卸，不落盘、
     * 不残留。落盘配置能服务的 Agent（sessionConfigFor 返回 null）
     * 走原判定，不受影响。
     */
    private fun resolveAgentRouteForDisplay(
        agent: AgentRecord,
        components: BrainBootstrap.BrainComponents,
    ): AgentChatRoute {
        // 合并口径（B3 先行、B2 合成叠加）：底表取运行时合并视图，
        // 模型存储里的条目也算「已有落盘配置」，不重复合成。
        val configs = components.runtimeConfigStore.listConfigs()
        val synth = AgentBrainWiring.sessionConfigFor(agent, configs)
        if (synth != null) BrainAdapterRegistry.registerConfig(synth)
        try {
            return AgentChatRouter.resolve(
                agent,
                if (synth != null) configs + synth else configs,
                components::isBrainConfigured,
                isRemoteAgent = ::isRemoteAgent,
                isManusConfigured = ::isManusConfigured,
                isPlatformAgentConfigured = ::isPlatformAgentConfigured,
                isWebSeatConfigured = ::isWebSeatConfigured,
            )
        } finally {
            if (synth != null) BrainAdapterRegistry.unregisterConfig(synth.brainId)
        }
    }

    private fun removeAgent(agent: AgentRecord) {
        AlertDialog.Builder(this)
            .setTitle("移除 Agent")
            .setMessage("确定移除 ${agent.displayName} 吗？它的独立会话与已指派任务不受影响。")
            .setPositiveButton("移除") { _, _ ->
                Thread {
                    val ref = agent.authRef
                    agentStore.deleteAgent(agent.agentId)
                    // 差异 18 方案 A（B2）：内存合成配置的注册残留兜底
                    // 清理（正常在轮次结束时已注销，这里防删除与轮次
                    // 交错）。落盘配置能服务的 Agent（sessionConfigFor
                    // 返回 null）一概不碰——删 Agent 只删 Agent 记录
                    // 与无主密钥，不动任何大脑/模型条目。合成判定读
                    // 运行时合并视图（B3 口径：模型条目也在视图内）。
                    AgentBrainWiring.sessionConfigFor(
                        agent,
                        brainComponents?.runtimeConfigStore?.listConfigs().orEmpty(),
                    )?.let { BrainAdapterRegistry.unregisterConfig(it.brainId) }
                    // 密钥清理：只有确认没有其他 Agent 记录、模型条目与大脑
                    // 配置引用该密钥时才删。组件未就绪或查询失败都按“仍被引用”
                    // 处理，避免把未知误当成无人使用而删除共用密钥。
                    if (ref != null) {
                        val stillUsed = try {
                            val runtimeConfigStore = brainComponents?.runtimeConfigStore
                            runtimeConfigStore == null ||
                                AgentSecretReferencePolicy.isReferenced(
                                    authRef = ref,
                                    agentAuthRefs = agentStore.listAgents().map { it.authRef },
                                    brainConfigAuthRefs = runtimeConfigStore.listConfigs().map { it.authRef },
                                    teamMemberAuthRefs = RoomTeamMemberStore(
                                        TaskDatabaseProvider.get(applicationContext),
                                    ).listMembers().map { it.authRef },
                                )
                        } catch (_: Exception) {
                            true
                        }
                        if (!stillUsed) {
                            try {
                                brainKeyStore.deleteSecret(ref)
                            } catch (_: Exception) {
                            }
                        }
                    }
                    runOnUiThread {
                        toast("已移除 ${agent.displayName}。")
                        refreshAgents()
                    }
                }.start()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    /** App 级地址优先；旧平台 Agent 记录与构建默认值作为迁移回落。 */
    private fun normalizedConsolePlatformRoot(): String {
        return ConsoleScreenController.normalizedPlatformRoot(resolvedPlatformHost())
    }

    /** 本机 Keystore 里是否已有平台 Token。读失败按未配置，按钮显示「配置 Token」。 */
    private fun hasSavedPlatformToken(): Boolean = try {
        !platformCredentialStore.loadPlatformToken().isNullOrBlank()
    } catch (_: Exception) {
        false
    }

    /**
     * 本机信息原在设备页（型号 / 系统 / ABI / 包 / 电池优化 / 前台服务）。
     * 设备页只留添加与已添加两块；这段原样挪到设置页「开发者诊断」。
     */
    /**
     * Relay auto-config: take address+token from a paired Hand via
     * sealed admin, persist, restart host. Called on toggle-on AND
     * whenever diagnostics bind with host enabled but token missing
     * (312: upgrade auto-start had address with empty secret and
     * never re-fetched, relay stayed not_registered Empty key).
     */
    private fun autoFetchRelayConfig() {
        if (relayAutoFetchStarted) return
        relayAutoFetchStarted = true
        val hostPrefs = getSharedPreferences(HandHostService.PREFS, MODE_PRIVATE)
        Thread {
            try {
                val relay = remoteDeviceStore.listDevices()
                    .firstOrNull { it.tcpRelayAddress.isNotBlank() && it.tcpRelayToken.isNotBlank() }
                if (relay != null) {
                    hostPrefs.edit()
                        .putString("relay_addr", relay.tcpRelayAddress)
                        .putString("relay_token", relay.tcpRelayToken)
                        .apply()
                } else {
                    for (peer in pairedWsDevices()) {
                        try {
                            val client = wsHandClient(peer) ?: continue
                            val r = runBlocking {
                                client.requestHandAdmin(peer, "device_status", emptyMap())
                            }
                            if (r is HandAdminResult.Ok) {
                                val addr = r.args["tcp_relay_address"].orEmpty()
                                val tok = r.args["tcp_relay_token"].orEmpty()
                                if (addr.isNotBlank() && tok.isNotBlank()) {
                                    hostPrefs.edit()
                                        .putString("relay_addr", addr)
                                        .putString("relay_token", tok)
                                        .apply()
                                    break
                                }
                            }
                        } catch (_: Exception) { }
                    }
                }
                if (hostPrefs.getString("relay_token", "").orEmpty().isNotBlank() &&
                    hostPrefs.getBoolean(HandHostService.KEY_ENABLED, false)) {
                    stopService(Intent(this@MainActivity, HandHostService::class.java))
                    startService(Intent(this@MainActivity, HandHostService::class.java))
                }
            } finally {
                relayAutoFetchStarted = false
            }
        }.start()
    }

    private fun bindLocalDeviceDiagnostics() {
        val box = screenSettings.findViewById<LinearLayout>(R.id.settingsLocalDeviceInfo) ?: return
        box.removeAllViews()
        deviceLines().forEachIndexed { index, line ->
            box.addView(
                UiKit.text(this, line, 11f, R.color.text_secondary).apply {
                    setLineSpacing(dp(2).toFloat(), 1f)
                    if (index > 0) setPadding(0, dp(5), 0, 0)
                },
            )
        }
        // 网关阶段 A 探针入口（开发者诊断）：默认关，页面内开关
        // 打开才启动 loopback 代理，失败拒绝直连（fail-closed）。
        box.addView(
            Button(this).apply {
                text = "网关阶段 A 探针（默认关）"
                setOnClickListener {
                    startActivity(
                        Intent(this@MainActivity, wherevercode.agent.ui.GatewayProbeActivity::class.java),
                    )
                }
            },
        )
        // 网关阶段 B2 设置（主进程）：开关默认关、手填节点、诊断。
        box.addView(
            Button(this).apply {
                text = "网关阶段 B2 设置（默认关）"
                setOnClickListener {
                    startActivity(
                        Intent(this@MainActivity, wherevercode.agent.ui.GatewayB2Activity::class.java),
                    )
                }
            },
        )
        // 本机当主机开关（P0）：默认关；开则前台服务托管 Hand，
        // 中继配置自动取已配对设备记录里已有的，不让用户手填。
        val hostPrefs = getSharedPreferences(HandHostService.PREFS, MODE_PRIVATE)
        val hostToggle = CheckBox(this).apply {
            text = "本机当主机（Hand 内嵌，熄屏待命）"
            // 开关显示与启动决策同口径：用户停止落盘时即使 enabled
            // 残留为 true 也显示关闭，避免“显示开着、实际没跑”。
            isChecked = HandRuntime.shouldAutoStart(
                enabledPersisted = hostPrefs.getBoolean(HandHostService.KEY_ENABLED, false),
                userStoppedPersisted = hostPrefs.getBoolean(HandHostService.KEY_USER_STOPPED, false),
            )
            setOnCheckedChangeListener { _, checked ->
                // 用户开关即落盘：关=用户停止（重启不自动拉起），开=清停止标记。
                val editor = hostPrefs.edit()
                    .putBoolean(HandHostService.KEY_ENABLED, checked)
                    .putBoolean(HandHostService.KEY_USER_STOPPED, !checked)
                if (checked) HandRuntime.clearUserStopped() else HandRuntime.markUserStopped()
                if (checked) {
                    val relay = remoteDeviceStore.listDevices()
                        .firstOrNull { it.tcpRelayAddress.isNotBlank() && it.tcpRelayToken.isNotBlank() }
                    if (relay != null) {
                        editor.putString("relay_addr", relay.tcpRelayAddress)
                        editor.putString("relay_token", relay.tcpRelayToken)
                    } else {
                        // 记录里还没有中继配置：后台向已配对 Hand 经密封
                        // admin 自动取，取到存好并重启主机服务，用户不手填。
                        Thread {
                            for (peer in pairedWsDevices()) {
                                try {
                                    val client = wsHandClient(peer) ?: continue
                                    val r = runBlocking {
                                        client.requestHandAdmin(peer, "device_status", emptyMap())
                                    }
                                    if (r is HandAdminResult.Ok) {
                                        val addr = r.args["tcp_relay_address"].orEmpty()
                                        val tok = r.args["tcp_relay_token"].orEmpty()
                                        if (addr.isNotBlank() && tok.isNotBlank()) {
                                            hostPrefs.edit()
                                                .putString("relay_addr", addr)
                                                .putString("relay_token", tok)
                                                .apply()
                                            stopService(Intent(this@MainActivity, HandHostService::class.java))
                                            startService(Intent(this@MainActivity, HandHostService::class.java))
                                            break
                                        }
                                    }
                                } catch (_: Exception) { }
                            }
                        }.start()
                    }
                }
                editor.apply()
                if (checked) {
                    startService(Intent(this@MainActivity, HandHostService::class.java))
                    toast("本机主机已开启")
                } else {
                    stopService(Intent(this@MainActivity, HandHostService::class.java))
                    toast("本机主机已关闭")
                }
            }
        }
        box.addView(hostToggle)
        val relayAddr = hostPrefs.getString("relay_addr", "").orEmpty()
        if (hostPrefs.getBoolean(HandHostService.KEY_ENABLED, false) &&
            hostPrefs.getString("relay_token", "").orEmpty().isBlank()) {
            autoFetchRelayConfig()
        }
        // 主机错误有界显示：优先 HandDiagnostics 内存错误，进程重启后
        // 内存为空时回落错误文件；文件只读所需字节（不全读），显示
        // 最多 300 字，截断时带省略标记（HostErrorText）。
        val hostError = HostErrorText.display(
            HandDiagnostics.lastError,
            java.io.File(filesDir, "hand-host-error.txt"),
        )
        val hostStatusFileText = try {
            java.io.File(filesDir, "hand-host-status.txt").readText()
        } catch (_: Exception) { "" }
        val hostStatusView = UiKit.text(
            this,
            "主机状态：" + HandDiagnostics.statusLine() +
                " health=" + HandRuntime.health().name.lowercase() +
                "\n主机中继：" + (if (relayAddr.isBlank()) "未配置（开启时自动取）" else relayAddr) +
                (if (hostStatusFileText.isBlank()) "" else "\n" + hostStatusFileText) +
                if (hostError.isBlank()) "" else "\n主机错误：" + hostError,
            11f, R.color.text_secondary,
        )
        box.addView(hostStatusView)
        // 状态行自动刷新：每 3 秒重读状态/错误文件，页面开着也能看熄屏是否冻结。
        hostStatusView.postDelayed(object : Runnable {
            override fun run() {
                if (!hostStatusView.isAttachedToWindow) return
                val st = try {
                    java.io.File(filesDir, "hand-host-status.txt").readText()
                } catch (_: Exception) { "" }
                // 刷新同样走有界读取：每 3 秒只读所需字节，不全读文件。
                val err = HostErrorText.display(
                    HandDiagnostics.lastError,
                    java.io.File(filesDir, "hand-host-error.txt"),
                )
                hostStatusView.text =
                    "主机状态：" + HandDiagnostics.statusLine() +
                        " health=" + HandRuntime.health().name.lowercase() +
                        "\n主机中继：" + (if (relayAddr.isBlank()) "未配置（开启时自动取）" else relayAddr) +
                        (if (st.isBlank()) "" else "\n" + st) +
                        if (err.isBlank()) "" else "\n主机错误：" + err
                hostStatusView.postDelayed(this, 3000)
            }
        }, 3000)

        // P3: opencode 本机 Agent。状态/进度/错误全显（p3-status.json），
        // 导入走文件选择器，下载由主机启动时自动进行。
        val p3StatusFile = File(filesDir, "hand-host/p3-status.json")
        fun p3StatusText(): String = try {
            val j = JSONObject(p3StatusFile.readText())
            val state = j.optString("state", "absent")
            val done = j.optLong("bytes_done", 0)
            val total = j.optLong("bytes_total", 0)
            val pct = if (total > 0) " ${done * 100 / total}%" else ""
            val agents = j.optJSONArray("agents")
            val agentLine = if (agents != null && agents.length() > 0) {
                val a = agents.getJSONObject(0)
                "\nAgent：${a.optString("display_name")} " +
                    a.optString("version") +
                    when {
                        a.optBoolean("available") -> "（可用，可派单）"
                        a.optString("acp_error").isNotBlank() ->
                            "（已安装，ACP 握手失败：" + a.optString("acp_error") + "）"
                        a.optBoolean("installed") -> "（已安装，未通过 ACP 探活）"
                        else -> "（不可用）"
                    }
            } else ""
            val err = j.optString("error", "")
            "opencode（本机 Agent）：$state$pct" +
                (if (done > 0) " $done/$total 字节" else "") +
                agentLine +
                if (err.isBlank()) "" else "\nopencode 错误：" + err
        } catch (_: Exception) {
            "opencode（本机 Agent）：未安装（开启主机自动下载，或导入安装包）"
        }
        val p3View = UiKit.text(this, p3StatusText(), 11f, R.color.text_secondary)
        box.addView(p3View)
        // Auto-refresh like host status: a stale ACP error from the
        // previous build must not sit on screen as current truth.
        p3View.postDelayed(object : Runnable {
            override fun run() {
                if (!p3View.isAttachedToWindow) return
                p3View.text = p3StatusText()
                p3View.postDelayed(this, 3000)
            }
        }, 3000)
        box.addView(Button(this).apply {
            text = "导入 opencode 安装包"
            setOnClickListener {
                p3ImportLauncher.launch(arrayOf("application/gzip", "application/x-gzip", "*/*"))
            }
        })
        box.addView(Button(this).apply {
            text = "下载 / 重试 opencode"
            setOnClickListener {
                val prefs = getSharedPreferences(HandHostService.PREFS, MODE_PRIVATE)
                if (!prefs.getBoolean("enabled", false)) {
                    toast("先开启本机当主机")
                } else {
                    toast("opencode 下载/校验中")
                    HandHostService.prepareP3(this@MainActivity) { r ->
                        runOnUiThread {
                            toast("opencode $r")
                            bindLocalDeviceDiagnostics()
                        }
                    }
                    bindLocalDeviceDiagnostics()
                }
            }
        })
        box.addView(Button(this).apply {
            text = "刷新 opencode 状态"
            setOnClickListener {
                // Not a fake button: if an import is pending or no
                // status exists yet, refresh triggers extraction;
                // always rebinds and reports.
                val importPending = File(filesDir, "p3-import.tar.gz")
                    .let { it.exists() && it.length() > 0 }
                val statusMissing = !p3StatusFile.exists()
                if (importPending || statusMissing) {
                    toast("opencode 解压校验中")
                    HandHostService.prepareP3(this@MainActivity) { r ->
                        runOnUiThread {
                            toast("opencode $r")
                            bindLocalDeviceDiagnostics()
                        }
                    }
                } else {
                    toast("opencode 状态已刷新")
                }
                bindLocalDeviceDiagnostics()
            }
        })
        box.addView(Button(this).apply {
            text = "全 App 体检 Doctor"
            setOnClickListener { showDoctorDialog() }
        })
        // 屏幕腿：无障碍眼睛/手。状态全显，权限引导，待确认批准/拒绝，急停。
        val screenView = UiKit.text(this, "", 11f, R.color.text_secondary)
        fun screenStatusText(): String {
            val svc = wherevercode.agent.core.screenleg.ScreenLegAccessibilityService.instance
            val pending = svc?.pendingConfirmation()
            return "屏幕腿：" + (svc?.statusLine()
                ?: "未连接（点下方按钮去系统设置无障碍开启）") +
                if (pending != null) "\n待确认：#${pending.elementNumber}「${pending.label}」" +
                    "（${pending.targetPackage}）点下方批准/拒绝" else ""
        }
        screenView.text = screenStatusText()
        box.addView(screenView)
        screenView.postDelayed(object : Runnable {
            override fun run() {
                if (!screenView.isAttachedToWindow) return
                screenView.text = screenStatusText()
                screenView.postDelayed(this, 3000)
            }
        }, 3000)
        box.addView(Button(this).apply {
            text = "开启屏幕腿（系统无障碍设置）"
            setOnClickListener {
                try {
                    startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                } catch (e: Exception) {
                    toast("打开无障碍设置失败：${e.message}")
                }
            }
        })
        box.addView(Button(this).apply {
            text = "批准屏幕腿待确认动作"
            setOnClickListener {
                val svc = wherevercode.agent.core.screenleg.ScreenLegAccessibilityService.instance
                val pending = svc?.pendingConfirmation()
                if (svc == null || pending == null) {
                    toast("没有待确认动作")
                } else {
                    Thread {
                        val outcome = svc.approvePending(pending.id)
                        runOnUiThread { toast("屏幕腿确认执行：$outcome") }
                    }.start()
                }
            }
        })
        box.addView(Button(this).apply {
            text = "拒绝屏幕腿待确认动作"
            setOnClickListener {
                val svc = wherevercode.agent.core.screenleg.ScreenLegAccessibilityService.instance
                val pending = svc?.pendingConfirmation()
                toast(if (svc != null && pending != null && svc.rejectPending(pending.id))
                    "已拒绝" else "没有待确认动作")
            }
        })
        // Raw-coordinate always-on is a visible two-state switch:
        // ON arms (human only), OFF directly disarms + audits via
        // the service; state is read back from the service and
        // re-synced every 3s so emergency stop / reconnect show
        // as OFF without reopening the page.
        var rawArmSyncing = false
        val rawArmSwitch = Switch(this).apply {
            text = "原始坐标控制常开授权（ON/OFF）"
            isChecked = wherevercode.agent.core.screenleg
                .ScreenLegAccessibilityService.instance
                ?.rawControlAlwaysOn() == true
            setOnCheckedChangeListener { _, checked ->
                if (rawArmSyncing) return@setOnCheckedChangeListener
                val svc = wherevercode.agent.core.screenleg
                    .ScreenLegAccessibilityService.instance
                if (svc == null) {
                    rawArmSyncing = true
                    isChecked = false
                    rawArmSyncing = false
                    toast("屏幕腿未连接")
                } else if (checked) {
                    svc.armRawControlAlwaysOnByHuman()
                    toast("原始坐标控制常开授权：ON（关开关或急停解除）")
                } else {
                    svc.disarmRawControlAlwaysOnByHumanSwitch()
                    toast("原始坐标控制常开授权：OFF（已解除并审计）")
                }
            }
        }
        box.addView(rawArmSwitch)
        rawArmSwitch.postDelayed(object : Runnable {
            override fun run() {
                if (!rawArmSwitch.isAttachedToWindow) return
                val armed = wherevercode.agent.core.screenleg
                    .ScreenLegAccessibilityService.instance
                    ?.rawControlAlwaysOn() == true
                if (rawArmSwitch.isChecked != armed) {
                    rawArmSyncing = true
                    rawArmSwitch.isChecked = armed
                    rawArmSyncing = false
                }
                rawArmSwitch.postDelayed(this, 3000)
            }
        }, 3000)
        box.addView(Button(this).apply {
            text = "屏幕腿急停"
            setOnClickListener {
                val svc = wherevercode.agent.core.screenleg.ScreenLegAccessibilityService.instance
                toast(if (svc == null) "屏幕腿未连接"
                    else "已急停，取消 ${svc.emergencyStopNow()} 个排队动作")
            }
        })
        box.addView(Button(this).apply {
            text = "屏幕腿恢复（人工）"
            setOnClickListener {
                val svc = wherevercode.agent.core.screenleg.ScreenLegAccessibilityService.instance
                toast(if (svc != null && svc.resetByHumanNow()) "已恢复" else "恢复被拒绝（注入中或未连接）")
            }
        })
        box.addView(Button(this).apply {
            text = "终端 Shell（P3 沙盒）"
            setOnClickListener { showP3ShellDialog() }
        })
        // 自动取失败时的高级后路：手动填中继地址+令牌，保存即重启主机。
        val relayAddrInput = EditText(this).apply {
            hint = "中继地址 host:port（高级）"
            setText(relayAddr)
        }
        val relayTokenInput = EditText(this).apply {
            hint = "中继令牌（高级，留空不改）"
        }
        box.addView(relayAddrInput)
        box.addView(relayTokenInput)
        box.addView(Button(this).apply {
            text = "保存中继配置"
            setOnClickListener {
                val newToken = relayTokenInput.text.toString().trim()
                val editor = hostPrefs.edit()
                    .putString("relay_addr", relayAddrInput.text.toString().trim())
                if (newToken.isNotBlank()) {
                    editor.putString("relay_token", newToken)
                }
                editor.apply()
                stopService(Intent(this@MainActivity, HandHostService::class.java))
                if (hostPrefs.getBoolean("enabled", false)) {
                    startService(Intent(this@MainActivity, HandHostService::class.java))
                }
                toast("中继配置已保存")
                bindLocalDeviceDiagnostics()
            }
        })
    }

    /** P3 sandbox terminal: sh as App UID, pinned HOME/TMPDIR/XDG/PATH. */
    private fun showP3ShellDialog() {
        val stateDir = File(filesDir, "hand-host")
        writeDoctorCommand()
        val output = TextView(this).apply {
            text = "沙盒终端（无 root，HOME=${stateDir.absolutePath}）\n" +
                "试试：doctor; pwd; ls; opencode --version\n"
            typeface = android.graphics.Typeface.MONOSPACE
            textSize = 11f
            setTextIsSelectable(true)
        }
        val scroll = ScrollView(this).apply {
            addView(output)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(320))
        }
        val input = EditText(this).apply {
            hint = "输入命令，如 doctor"
            setText("doctor")
            typeface = android.graphics.Typeface.MONOSPACE
            setSingleLine(true)
        }
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(8), dp(16), 0)
            addView(scroll); addView(input)
        }
        var phase = P3Shell.Phase.OPEN
        val dialog = AlertDialog.Builder(this)
            .setTitle("终端 Shell（P3 沙盒）")
            .setView(layout)
            .setNegativeButton("关闭", null)
            .setPositiveButton("运行", null)
            .create()
        dialog.setOnDismissListener {
            phase = P3Shell.nextPhase(phase, "close") }
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val cmd = input.text.toString().trim()
                if (cmd.isEmpty()) return@setOnClickListener
                if (phase != P3Shell.Phase.OPEN) {
                    // Never silently swallow the tap (doctor running).
                    P3Shell.busyMessage(phase)?.let { output.append(it) }
                    return@setOnClickListener
                }
                phase = P3Shell.nextPhase(phase, "run")
                input.text.clear()
                output.append("\n$ " + cmd + "\n")
                Thread {
                    val r = try {
                        P3Shell.run(stateDir, cmd)
                    } catch (e: Throwable) {
                        P3Shell.Result(-1, "shell 启动失败：" + e + "\n" +
                            e.stackTraceToString() + "\n")
                    }
                    runOnUiThread {
                        if (!P3Shell.canDeliver(phase) ||
                            !P3Shell.shouldDeliver(isFinishing, isDestroyed,
                                dialog.isShowing)) return@runOnUiThread
                        phase = P3Shell.nextPhase(phase, "done")
                        output.append(r.output)
                        scroll.post { scroll.fullScroll(ScrollView.FOCUS_DOWN) }
                    }
                }.start()
            }
        }
        dialog.show()
        phase = P3Shell.nextPhase(phase, "run")
        // Auto-run doctor directly (not performClick: positive-button
        // click can dismiss the dialog = terminal flash/crash on K70).
        Thread {
            val r = try { P3Shell.run(stateDir, "doctor") }
            catch (e: Throwable) {
                P3Shell.Result(-1, "doctor 启动失败：" + e + "\n" +
                    e.stackTraceToString() + "\n")
            }
            runOnUiThread {
                if (!P3Shell.canDeliver(phase) ||
                    !P3Shell.shouldDeliver(isFinishing, isDestroyed,
                        dialog.isShowing))
                    return@runOnUiThread
                phase = P3Shell.nextPhase(phase, "done")
                output.append("\n$ doctor\n" + r.output)
                scroll.post { scroll.fullScroll(ScrollView.FOCUS_DOWN) }
            }
        }.start()
    }

    /** Whole-App doctor page: permissions/host/relay/opencode/update/storage/battery. */
    private fun doctorChecks(): List<AppDoctor.Check> {
        fun granted(perm: String) =
            ContextCompat.checkSelfPermission(this, perm) ==
                android.content.pm.PackageManager.PERMISSION_GRANTED
        val hostPrefs = getSharedPreferences(HandHostService.PREFS, MODE_PRIVATE)
        val p3 = try {
            JSONObject(File(filesDir, "hand-host/p3-status.json").readText())
        } catch (_: Exception) { JSONObject() }
        val agents = p3.optJSONArray("agents")
        val agent = if (agents != null && agents.length() > 0)
            agents.getJSONObject(0) else JSONObject()
        val pm = getSystemService(POWER_SERVICE) as PowerManager
        return AppDoctor.checks(AppDoctor.Inputs(
            notificationsGranted = Build.VERSION.SDK_INT < 33 ||
                granted(Manifest.permission.POST_NOTIFICATIONS),
            cameraGranted = granted(Manifest.permission.CAMERA),
            installGranted = packageManager.canRequestPackageInstalls(),
            batteryIgnored = pm.isIgnoringBatteryOptimizations(packageName),
            hostEnabled = hostPrefs.getBoolean("enabled", false),
            relayAddr = hostPrefs.getString("relay_addr", "").orEmpty(),
            hostError = HostErrorText.readBounded(
                File(filesDir, "hand-host-error.txt"),
            ),
            p3State = p3.optString("state", "absent"),
            p3Available = agent.optBoolean("available"),
            p3Error = p3.optString("error", agent.optString("acp_error", "")),
            updateSource = if (wherevercode.agent.update.DRIVE_APK_FILE_ID.isNotBlank())
                "Google Drive（本构建配置）" else "GitHub Releases（公开）",
            freeBytes = filesDir.usableSpace,
            versionName = try {
                packageManager.getPackageInfo(packageName, 0).versionName ?: "?"
            } catch (_: Exception) { "?" },
            extra = doctorProbes(),
        ))
    }


    /** TCP reachability probe (doctor runs off the UI thread). */
    private fun tcpProbe(hostPort: String, defaultPort: Int): Pair<Boolean, String> {
        val hp = AppDoctor.parseHostPort(hostPort, defaultPort)
            ?: return false to "地址未配置/无法解析：$hostPort"
        val (host, port) = hp
        return try {
            java.net.Socket().use { it.connect(java.net.InetSocketAddress(host, port), 3000) }
            true to "$host:$port TCP 可达"
        } catch (e: Exception) { false to "$host:$port 不可达：" + e.message }
    }

    /** Strict MCP probe: initialize envelope + tools/list business tools. */
    private fun apiProbe(requiredTools: List<String>): Pair<Boolean, String> {
        val token = platformCredentialStore.loadPlatformToken()
            ?: return false to AppDoctor.layered(false, null, null)
        val endpoint = wherevercode.agent.core.agent.PlatformAgent
            .mcpEndpoint(resolvedPlatformHost())
        if (endpoint.isBlank()) return false to AppDoctor.layered(false, null, null)
        val tcp = tcpProbe(endpoint, 443)
        var sessionId: String? = null
        var protocolVersion: String? = null
        fun rpc(id: Int, method: String, params: String): Pair<Int, String> {
            val conn = java.net.URL(endpoint).openConnection()
                as java.net.HttpURLConnection
            conn.connectTimeout = 3000; conn.readTimeout = 5000
            conn.requestMethod = "POST"; conn.doOutput = true
            conn.setRequestProperty("Content-Type", "application/json")
            conn.setRequestProperty("Accept", "application/json, text/event-stream")
            sessionId?.let { conn.setRequestProperty("Mcp-Session-Id", it) }
            protocolVersion?.let { conn.setRequestProperty("MCP-Protocol-Version", it) }
            conn.setRequestProperty("Authorization", "Bearer $token")
            conn.outputStream.use { it.write(
                ("{\"jsonrpc\":\"2.0\",\"id\":" + id +
                 ",\"method\":\"" + method + "\",\"params\":" + params + "}")
                .toByteArray()) }
            val code = conn.responseCode
            conn.getHeaderField("Mcp-Session-Id")?.let { sessionId = it }
            val body = try { (if (code in 200..299) conn.inputStream
                else conn.errorStream)?.bufferedReader()?.readText().orEmpty()
            } catch (_: Exception) { "" }
            return code to body
        }
        return try {
            val (code, body) = rpc(1, "initialize",
                "{\"protocolVersion\":\"2024-11-05\",\"capabilities\":{},\"clientInfo\":{\"name\":\"doctor\",\"version\":\"1\"}}")
            if (code !in 200..299)
                return false to AppDoctor.layered(true, tcp.first, false) + " HTTP $code"
            val init = AppDoctor.validateMcpInitialize(body, 1)
            if (!init.first)
                return false to AppDoctor.layered(true, tcp.first, false) + " " + init.second
            protocolVersion = org.json.JSONObject(body).optJSONObject("result")
                ?.optString("protocolVersion")?.takeIf { it.isNotBlank() }
            // Streamable HTTP lifecycle: initialized notification (no id)
            runCatching {
                val conn = java.net.URL(endpoint).openConnection()
                    as java.net.HttpURLConnection
                conn.connectTimeout = 3000; conn.readTimeout = 5000
                conn.requestMethod = "POST"; conn.doOutput = true
                conn.setRequestProperty("Content-Type", "application/json")
                conn.setRequestProperty("Accept", "application/json, text/event-stream")
                conn.setRequestProperty("Authorization", "Bearer $token")
                sessionId?.let { conn.setRequestProperty("Mcp-Session-Id", it) }
                protocolVersion?.let {
                    conn.setRequestProperty("MCP-Protocol-Version", it) }
                conn.outputStream.use { it.write(
                    "{\"jsonrpc\":\"2.0\",\"method\":\"notifications/initialized\"}"
                    .toByteArray()) }
                conn.responseCode
            }
            val (code2, body2) = rpc(2, "tools/list", "{}")
            if (code2 !in 200..299)
                return false to AppDoctor.layered(true, tcp.first, false) +
                    " " + init.second + " tools/list HTTP $code2"
            val tools = AppDoctor.validateMcpTools(body2, 2, requiredTools)
            tools.first to AppDoctor.layered(true, tcp.first, tools.first) +
                " " + init.second + " " + tools.second
        } catch (e: Exception) {
            false to AppDoctor.layered(true, tcp.first, false) + " " + e.message
        }
    }

    /**
     * Real probes for every App function: live TCP for platform/relay/
     * local Hand, real shell execution, store contents with enabled/
     * paired/current consistency. Every failure carries the fix entry
     * for that subsystem (no null fix, no generic button).
     */
    private fun doctorProbes(): List<AppDoctor.Check> {
        fun probe(name: String, fix: String, fixLabel: String,
                  block: () -> Pair<Boolean, String>) =
            try {
                val (ok, detail) = block()
                AppDoctor.Check(name, ok, detail, if (ok) null else fix,
                    if (ok) null else fixLabel)
            } catch (e: Throwable) {
                AppDoctor.Check(name, false, "探针失败：" + e, fix, fixLabel)
            }
        val platformHost = resolvedPlatformHost()
        val hasToken = platformCredentialStore.loadPlatformToken() != null
        val hostPrefs = getSharedPreferences(HandHostService.PREFS, MODE_PRIVATE)
        val relayAddr = hostPrefs.getString("relay_addr", "").orEmpty()
        val agents = agentStore.listAgents()
        return listOf(
            probe("席位/Agent", "agents", "去添加 Agent") {
                val dispatchable = agents.count { it.dispatchable }
                (agents.isNotEmpty()) to
                    "配置态：已添加 ${agents.size} 个，可派单 $dispatchable 个（未实测启动）"
            },
            probe("频道", "channel", "去频道页") { apiProbe(listOf("agent_channel_messages", "agent_channel_post")) },
            probe("任务中心", "tasks", "去任务中心") { apiProbe(listOf("start_task", "get_task")) },
            probe("单聊引擎", "chat", "去添加 Agent") {
                (agents.isNotEmpty()) to
                    "配置态：可单聊 Agent ${agents.size} 个（未实测回复）"
            },
            probe("设备", "devices", "去设备页") {
                val devices = remoteDeviceStore.listDevices()
                val seen = devices.count { it.lastSeenEpochSeconds > 0 }
                (devices.isNotEmpty()) to
                    "配置态：已登记 ${devices.size} 台，曾在线 $seen 台（未实测当前连通）"
            },
            probe("项目", "projects", "去项目页") {
                val n = projectStore.listProjects().size
                (n > 0) to "项目 $n 个"
            },
            probe("模型", "models", "去模型页") {
                val entries = modelConfigStore.listEntries()
                val current = modelConfigStore.currentModelId()
                val ok = entries.isNotEmpty() && current != null
                ok to "配置态：模型 ${entries.size} 条，当前 " +
                    (current ?: "未选（单聊/大脑无模型可用）")
            },
            probe("本机 Hand 端口", "host", "开启/重启主机") {
                if (!hostPrefs.getBoolean("enabled", false))
                    false to "本机主机未开启"
                else tcpProbe("127.0.0.1:18743", 18743)
            },
            probe("中继连通", "relay", "去设置检查中继") {
                if (relayAddr.isBlank()) false to "中继地址未配置"
                else tcpProbe(relayAddr, 18744)
            },
            probe("终端 Shell", "shell", "打开终端") {
                val stateDir = File(filesDir, "hand-host")
                val r = P3Shell.run(stateDir, "echo doctor-shell-ok; pwd")
                (r.exitCode == 0 && r.output.contains("doctor-shell-ok")) to
                    "sh 实跑 exit=${r.exitCode} " +
                    r.output.lineSequence().firstOrNull().orEmpty()
            },
            probe("存储写入", "storage", "清理缓存") {
                val f = File(filesDir, "doctor-write-test")
                f.writeText("ok"); val ok = f.readText() == "ok"; f.delete()
                ok to "filesDir 读写" + if (ok) "正常" else "失败"
            },
        )
    }

    /** Install live `doctor` script into p3/bin (probes at run time). */
    private fun writeDoctorCommand() {
        try {
            val stateDir = File(filesDir, "hand-host")
            val bin = File(stateDir, "p3/bin").apply { mkdirs() }
            val script = File(bin, "doctor")
            script.writeText(AppDoctor.doctorScript(
                filesDir.absolutePath, stateDir.absolutePath))
            script.setExecutable(true)
        } catch (_: Exception) { }
    }

    private fun showDoctorDialog() {
        writeDoctorCommand()
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(8), dp(16), dp(8))
            addView(UiKit.text(this@MainActivity,
                "体检中（实时探针：平台/中继/Hand/终端）…", 12f,
                R.color.text_secondary))
        }
        val dialog = AlertDialog.Builder(this)
            .setTitle("全 App 体检 Doctor")
            .setView(ScrollView(this).apply { addView(layout) })
            .setNegativeButton("关闭", null)
            .setPositiveButton("重新体检") { _, _ -> showDoctorDialog() }
            .show()
        Thread {
            val checks = try { doctorChecks() } catch (e: Throwable) {
                listOf(AppDoctor.Check("体检", false,
                    "探针失败：" + e + "\n" + e.stackTraceToString(),
                    "shell", "打开终端"))
            }
            runOnUiThread {
                if (!P3Shell.shouldDeliver(isFinishing, isDestroyed,
                        dialog.isShowing)) return@runOnUiThread
                layout.removeAllViews()
                checks.forEach { c ->
                    layout.addView(UiKit.text(this,
                        (if (c.ok) "✅ " else "❌ ") + c.name + "：" + c.detail,
                        12f, R.color.text_secondary))
                    if (c.fix != null) layout.addView(Button(this).apply {
                        text = c.fixLabel ?: "修复"
                        setOnClickListener { doctorFix(c.fix) }
                    })
                }
            }
        }.start()
    }

    private fun doctorFix(fix: String) {
        try {
            when (fix) {
                "permissions" -> startActivity(Intent(
                    Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.parse("package:" + packageName)))
                "install" -> startActivity(Intent(
                    Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                    Uri.parse("package:" + packageName)))
                "battery" -> startActivity(Intent(
                    Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                    Uri.parse("package:" + packageName)))
                "host" -> {
                    getSharedPreferences(HandHostService.PREFS, MODE_PRIVATE)
                        .edit().putBoolean("enabled", true).apply()
                    stopService(Intent(this, HandHostService::class.java))
                    startService(Intent(this, HandHostService::class.java))
                    toast("本机主机已开启/重启")
                    bindLocalDeviceDiagnostics()
                }
                "opencode" -> {
                    toast("opencode 下载/修复中")
                    HandHostService.prepareP3(this) { r ->
                        runOnUiThread {
                            toast("opencode $r"); bindLocalDeviceDiagnostics()
                        }
                    }
                }
                "agents", "chat" -> showEntry(DrawerController.ID_AGENTS_TEAM)
                "channel" -> showEntry(DrawerController.ID_TEAM_CHANNEL)
                "tasks" -> showEntry(DrawerController.ID_TASKS)
                "devices" -> showEntry(DrawerController.ID_DEVICES)
                "projects" -> showEntry(DrawerController.ID_PROJECTS)
                "models" -> showEntry(DrawerController.ID_MODELS)
                "shell" -> showP3ShellDialog()
                "relay" -> { showEntry(DrawerController.ID_SETTINGS)
                    toast("检查中继地址/令牌后重新体检（未自动重启主机）")
                    bindLocalDeviceDiagnostics() }
                "update" -> showEntry(DrawerController.ID_SETTINGS)
                "storage" -> {
                    cacheDir.deleteRecursively(); toast("缓存已清理")
                }
            }
        } catch (e: Exception) {
            toast("打开修复入口失败：" + e.message)
        }
    }

    private fun deviceLines(): List<String> {
        val pm = getSystemService(POWER_SERVICE) as PowerManager
        val ignored = pm.isIgnoringBatteryOptimizations(packageName)
        val version = try {
            packageManager.getPackageInfo(packageName, 0).versionName
        } catch (_: Exception) {
            "?"
        }
        return listOf(
            "型号：${Build.MANUFACTURER} ${Build.MODEL}",
            "Android：${Build.VERSION.RELEASE}（API ${Build.VERSION.SDK_INT}）",
            "ABI：${Build.SUPPORTED_ABIS.firstOrNull() ?: "unknown"}",
            "应用：$packageName · $version",
            "电池优化：${if (ignored) "已忽略（好）" else "未忽略；K70 还需自启动 + 省电策略“无限制”"}",
            "前台服务：已请求启动；Android 不承诺进程永久存活",
        )
    }

    // ------------------------------------------------------------------
    // Settings / brains (reused production configuration paths)
    // ------------------------------------------------------------------

    private fun bindSettings() {
        brainStatus = screenSettings.findViewById(R.id.brainStatus)
        brainDisplayNameView = screenSettings.findViewById(R.id.brainDisplayName)
        brainDisplayNameView.text = brainDisplayName()
        screenSettings.findViewById<View>(R.id.brainNameRow).setOnClickListener { showBrainNameDialog() }
        buttonSignInChatGpt = screenSettings.findViewById(R.id.buttonSignInChatGpt)
        buttonSignOut = screenSettings.findViewById(R.id.buttonSignOut)
        cloudflareStatus = screenSettings.findViewById(R.id.cloudflareStatus)
        cfAccountId = screenSettings.findViewById(R.id.cfAccountId)
        cfApiToken = screenSettings.findViewById(R.id.cfApiToken)
        cfModel = screenSettings.findViewById(R.id.cfModel)
        deepseekStatus = screenSettings.findViewById(R.id.deepseekStatus)
        dsBaseUrl = screenSettings.findViewById(R.id.dsBaseUrl)
        dsModel = screenSettings.findViewById(R.id.dsModel)
        dsApiKey = screenSettings.findViewById(R.id.dsApiKey)
        deepseekModels = screenSettings.findViewById(R.id.deepseekModels)
        // Grok / Muse 席位 / Claude 大脑设置节。
        grokStatus = screenSettings.findViewById(R.id.grokStatus)
        grokBaseUrl = screenSettings.findViewById(R.id.grokBaseUrl)
        grokModel = screenSettings.findViewById(R.id.grokModel)
        grokApiKey = screenSettings.findViewById(R.id.grokApiKey)
        grokModels = screenSettings.findViewById(R.id.grokModels)
        museStatus = screenSettings.findViewById(R.id.museStatus)
        museModel = screenSettings.findViewById(R.id.museModel)
        museModels = screenSettings.findViewById(R.id.museModels)
        claudeStatus = screenSettings.findViewById(R.id.claudeStatus)
        claudeBaseUrl = screenSettings.findViewById(R.id.claudeBaseUrl)
        claudeModel = screenSettings.findViewById(R.id.claudeModel)
        claudeApiKey = screenSettings.findViewById(R.id.claudeApiKey)
        claudeModels = screenSettings.findViewById(R.id.claudeModels)
        // WhereverCode C3-C：大脑多模式登陆的新行（文案集中在 BrainLoginRows）。
        brainListContainer = screenSettings.findViewById(R.id.brainListContainer)
        siwcModelStatus = screenSettings.findViewById(R.id.siwcModelStatus)
        buttonRefreshSiwcModels = screenSettings.findViewById(R.id.buttonRefreshSiwcModels)
        buttonPickSiwcModel = screenSettings.findViewById(R.id.buttonPickSiwcModel)
        buttonSwitchChatGptAccount =
            screenSettings.findViewById(R.id.buttonSwitchChatGptAccount)
        buttonCancelSignIn = screenSettings.findViewById(R.id.buttonCancelSignIn)
        genericBrainLabel = screenSettings.findViewById(R.id.genericBrainLabel)
        genericBaseUrl = screenSettings.findViewById(R.id.genericBaseUrl)
        genericModel = screenSettings.findViewById(R.id.genericModel)
        genericApiKey = screenSettings.findViewById(R.id.genericApiKey)
        genericModels = screenSettings.findViewById(R.id.genericModels)
        cliBrainSection = screenSettings.findViewById(R.id.cliBrainSection)
        cliBrainStatus = screenSettings.findViewById(R.id.cliBrainStatus)
        cliBrainBinary = screenSettings.findViewById(R.id.cliBrainBinary)
        cliBrainNote = screenSettings.findViewById(R.id.cliBrainNote)
        buttonVerifyCli = screenSettings.findViewById(R.id.buttonVerifyCli)
        buttonVerifyCli.text = BrainLoginRows.CLI_VERIFY_BUTTON_TEXT
        cliBrainNote.text = BrainLoginRows.CLI_VERIFY_NOTE
        workspacePath = screenSettings.findViewById(R.id.workspacePath)
        workspaceAdvancedDetails = screenSettings.findViewById(R.id.workspaceAdvancedDetails)
        buttonAdvancedInfo = screenSettings.findViewById(R.id.buttonAdvancedInfo)
        aboutVersion = screenSettings.findViewById(R.id.aboutVersion)
        buttonAdvancedInfo.setOnClickListener {
            val expanded = workspaceAdvancedDetails.visibility != View.VISIBLE
            workspaceAdvancedDetails.visibility = if (expanded) View.VISIBLE else View.GONE
            buttonAdvancedInfo.text = if (expanded) "收起高级信息" else "高级信息"
        }

        screenSettings.findViewById<View>(R.id.buttonSettingsBack).setOnClickListener { onSettingsBack() }
        buttonSignInChatGpt.isEnabled = false
        buttonSignInChatGpt.setOnClickListener { signInWithChatGpt() }
        buttonSignOut.setOnClickListener { signOut() }
        screenSettings.findViewById<View>(R.id.buttonSaveCloudflare).setOnClickListener { saveCloudflare() }
        screenSettings.findViewById<View>(R.id.buttonClearCloudflare).setOnClickListener { clearCloudflare() }
        screenSettings.findViewById<View>(R.id.buttonSaveDeepSeek).setOnClickListener { saveDeepSeek() }
        screenSettings.findViewById<View>(R.id.buttonClearDeepSeek).setOnClickListener { clearDeepSeek() }
        screenSettings.findViewById<View>(R.id.buttonRefreshDeepSeekModels).setOnClickListener {
            refreshDeepSeekModels()
        }
        // Grok / Muse 席位 / Claude 大脑设置节。
        screenSettings.findViewById<View>(R.id.buttonSaveGrok).setOnClickListener { saveGrok() }
        screenSettings.findViewById<View>(R.id.buttonClearGrok).setOnClickListener { clearGrok() }
        screenSettings.findViewById<View>(R.id.buttonRefreshGrokModels).setOnClickListener {
            refreshGrokModels()
        }
        screenSettings.findViewById<View>(R.id.buttonSaveMuse).setOnClickListener { saveMuse() }
        screenSettings.findViewById<View>(R.id.buttonClearMuse).setOnClickListener { clearMuse() }
        screenSettings.findViewById<View>(R.id.buttonRefreshMuseModels).setOnClickListener {
            refreshMuseModels()
        }
        screenSettings.findViewById<View>(R.id.buttonSaveClaude).setOnClickListener { saveClaude() }
        screenSettings.findViewById<View>(R.id.buttonClearClaude).setOnClickListener { clearClaude() }
        screenSettings.findViewById<View>(R.id.buttonRefreshClaudeModels).setOnClickListener {
            refreshClaudeModels()
        }
        // WhereverCode C3-C：大脑多模式登陆的新入口（只在用户点按时动作）。
        buttonSwitchChatGptAccount.setOnClickListener { switchChatGptAccount() }
        buttonCancelSignIn.setOnClickListener { cancelChatGptSignIn() }
        buttonRefreshSiwcModels.setOnClickListener { refreshSiwcModels() }
        buttonPickSiwcModel.setOnClickListener { pickSiwcModel() }
        screenSettings.findViewById<View>(R.id.buttonTestGenericModels).setOnClickListener {
            testGenericModels(settingsFormFields())
        }
        screenSettings.findViewById<View>(R.id.buttonSaveGenericBrain).setOnClickListener {
            saveGenericBrain()
        }
        screenSettings.findViewById<View>(R.id.buttonCommonProviders).setOnClickListener {
            showCommonProviderPicker(settingsFormFields())
        }
        screenSettings.findViewById<View>(R.id.buttonFreeProviders).setOnClickListener {
            showFreeProviderPicker()
        }
        // 智能路由开关：设置页与模型页是同一份状态（同一 Store），
        // 两处勾选框经 bindRoutingCheckPair 绑定、改一处另一处同步。
        settingsRoutingCheck = screenSettings.findViewById(R.id.checkModelRouting)
        settingsRoutingPaidCheck = screenSettings.findViewById(R.id.checkRoutingAllowPaid)
        bindRoutingCheckPair(settingsRoutingCheck!!, settingsRoutingPaidCheck!!)
        screenSettings.findViewById<View>(R.id.buttonRoutingPool).setOnClickListener {
            showRoutingPoolPicker()
        }
        screenSettings.findViewById<View>(R.id.buttonDiscoverDeviceModels).setOnClickListener {
            discoverDeviceModels()
        }
        buttonVerifyCli.setOnClickListener { verifyCliBrain() }
        // 设置清理 2（2026-11-11，Claude 极简标准）：Cloudflare /
        // DeepSeek / Grok / Muse 席位 / Claude / 通用表单 / CLI 七节收到“高级配置”折叠里，默认不
        // 展开；设置页首屏只留干净的大脑切换器。
        brainAdvancedContainer = screenSettings.findViewById(R.id.brainAdvancedContainer)
        buttonBrainAdvanced = screenSettings.findViewById(R.id.buttonBrainAdvanced)
        buttonBrainAdvanced.setOnClickListener {
            val expanded = brainAdvancedContainer.visibility != View.VISIBLE
            brainAdvancedContainer.visibility = if (expanded) View.VISIBLE else View.GONE
            buttonBrainAdvanced.text = if (expanded) "收起高级配置" else "高级配置"
        }
        // WhereverCode 应用更新（2026-11-11）：设置页“关于”分节的更新区（检查更新 /
        // 下载并安装 / 连接 Google Drive / 设置客户端 ID）。
        appUpdateSettings = AppUpdateSettings.create(
            activity = this,
            note = ::note,
            openAuthUrl = { url ->
                CustomTabsIntent.Builder().build()
                    .launchUrl(this, Uri.parse(url))
            },
        )
        appUpdateSettings.bind(screenSettings)
        bindMcpDispatchSettings()
        // git 家授权（2026-11-11）：设置页每站一行“授权”——填/换 token、
        // 清除、只显示“已配/未配”，绝不显示 token 值。token 只存本机 Keystore。
        gitHostAuthRows.clear()
        gitHostAuthRows += GitHostAuthRow(
            GitHost.GITHUB,
            screenSettings.findViewById(R.id.githubAuthStatus),
            screenSettings.findViewById(R.id.githubTokenInput),
            screenSettings.findViewById(R.id.buttonSaveGithubToken),
            screenSettings.findViewById(R.id.buttonClearGithubToken),
        )
        gitHostAuthRows += GitHostAuthRow(
            GitHost.GITLAB,
            screenSettings.findViewById(R.id.gitlabAuthStatus),
            screenSettings.findViewById(R.id.gitlabTokenInput),
            screenSettings.findViewById(R.id.buttonSaveGitlabToken),
            screenSettings.findViewById(R.id.buttonClearGitlabToken),
        )
        gitHostAuthRows += GitHostAuthRow(
            GitHost.GITEE,
            screenSettings.findViewById(R.id.giteeAuthStatus),
            screenSettings.findViewById(R.id.giteeTokenInput),
            screenSettings.findViewById(R.id.buttonSaveGiteeToken),
            screenSettings.findViewById(R.id.buttonClearGiteeToken),
        )
        gitHostAuthRows.forEach { row ->
            row.saveButton.setOnClickListener { saveGitHostToken(row) }
            row.clearButton.setOnClickListener { clearGitHostToken(row) }
        }
        refreshGitHostAuthRows()
        // 平台令牌（2026-11-12，maintainer：App 没有 token 生成按钮）：设置页“平台令牌”分节。
        bindPlatformTokenSettings()
        // 内网频道服务（频道三层二期）：设置页“内网频道服务”分节。
        bindLanServiceSettings()
        // 自主度（2026-11-11，maintainer 22:43 两种模式）：设置页“自主度”分节。
        bindAutonomySettings()
        // Hand 同步（2026-11-12，maintainer 定：App 更新后自动同步已连接设备的 Hand）。
        bindHandSyncSettings()
        bindSettingsNavigation()
        bindLocalDeviceDiagnostics()
    }

    private fun bindSettingsNavigation() {
        val scroll = screenSettings as? ScrollView ?: return
        val destinations = mapOf(
            R.id.settingsJumpModels to { screenSettings.findViewById<View>(R.id.brainListContainer) },
            R.id.settingsJumpRepos to { screenSettings.findViewById<View>(R.id.githubAuthStatus) },
            R.id.settingsJumpDevices to { screenSettings.findViewById<View>(R.id.handAutoSyncRow) },
            R.id.settingsJumpMcp to {
                screenSettings.findViewWithTag<View>("settings_mcp_dispatch")
                    ?: screenSettings.findViewById(R.id.buttonBrainAdvanced)
            },
            R.id.settingsJumpAbout to { screenSettings.findViewById<View>(R.id.appUpdateStatus) },
        )
        destinations.forEach { (buttonId, resolveTarget) ->
            screenSettings.findViewById<View>(buttonId).setOnClickListener {
                val target = resolveTarget() ?: return@setOnClickListener
                val rect = android.graphics.Rect()
                target.getDrawingRect(rect)
                scroll.offsetDescendantRectToMyCoords(target, rect)
                scroll.smoothScrollTo(0, rect.top.coerceAtLeast(0))
            }
        }
    }

    /**
     * 平台令牌设置（2026-11-12，maintainer：App 没有 token 生成按钮）。
     *
     * 设置页“平台令牌”分节：状态行 + 签发对象 + 名称 + “生成 Token”
     * 按钮。签发用 App 自己的平台凭证（Keystore，现取、不缓存），
     * 不用用户再输凭证、不用去终端；签发出的令牌只在弹窗里显示一次，
     * 带“复制”按钮，关闭后不再显示、不存任何地方。
     */
    /** 独立 MCP 派工服务设置：默认关闭，访问令牌只生成并展示一次。 */
    private fun bindMcpDispatchSettings() {
        val content = (screenSettings as? ScrollView)?.getChildAt(0) as? LinearLayout ?: return
        val section = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(20), 0, dp(8))
            tag = "settings_mcp_dispatch"
        }
        val title = TextView(this).apply {
            text = "本机 MCP 派工"
            textSize = 18f
            setTextColor(getColor(R.color.text_primary))
        }
        val note = TextView(this).apply {
            text = "开启后使用本机任务库；服务默认只监听 127.0.0.1:18746。云端接入需要另配可信反向隧道，不要直接暴露到公网。"
            textSize = 13f
            setTextColor(getColor(R.color.text_secondary))
        }
        val toggle = CheckBox(this).apply {
            text = "启用 MCP 派工服务"
            isChecked = McpDispatchRuntime.isEnabled(applicationContext)
        }
        val status = TextView(this).apply {
            text = if (toggle.isChecked) "正在恢复服务…" else "服务已关闭"
            textSize = 13f
        }
        val tokenButton = Button(this).apply {
            text = "生成访问令牌（只显示一次）"
            isEnabled = toggle.isChecked
        }
        val endpoint = TextView(this).apply { textSize = 12f }

        fun updateEndpoint(value: String?) {
            endpoint.text = value?.let { "本机 MCP 地址：$it" } ?: ""
        }
        if (toggle.isChecked) {
            Thread {
                val url = runCatching { McpDispatchRuntime.ensureRunning(applicationContext) }.getOrNull()
                runOnUiThread {
                    if (!isFinishing && !isDestroyed) {
                        updateEndpoint(url)
                        status.text = if (url == null) "服务恢复失败，请关闭后重新开启。" else "服务已启用"
                    }
                }
            }.start()
        }

        toggle.setOnCheckedChangeListener { _, enabled ->
            toggleMcpDispatchService(enabled, toggle, tokenButton, status, endpoint)
        }
        fun issueToken(create: () -> wherevercode.agent.core.dispatch.IssuedDispatchToken) {
            tokenButton.isEnabled = false
            Thread {
                val issued = runCatching(create)
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    tokenButton.isEnabled = toggle.isChecked
                    issued.onSuccess { credential ->
                        val dialog = android.app.AlertDialog.Builder(this)
                            .setTitle("访问令牌（仅显示本次）")
                            .setMessage("请立即复制并妥善保存。令牌只在本机显示，App 仅保存其哈希，日志不记录令牌。\n\n${credential.token}")
                            .setPositiveButton("复制") { _, _ ->
                                val clipboard = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
                                clipboard.setPrimaryClip(ClipData.newPlainText("MCP 访问令牌", credential.token))
                                toast("令牌已复制；请妥善保存")
                            }
                            .setNegativeButton("关闭", null)
                            .create()
        dialog.setOnShowListener {
                            dialog.window?.setFlags(
                                android.view.WindowManager.LayoutParams.FLAG_SECURE,
                                android.view.WindowManager.LayoutParams.FLAG_SECURE,
                            )
                        }
                        dialog.show()
                    }.onFailure { error ->
                        status.text = "令牌生成失败：${error.message ?: "未知错误"}"
                    }
                }
            }.start()
        }
        tokenButton.setOnClickListener {
            val capabilities = wherevercode.agent.core.dispatch.DispatchCapability.values()
            val roles = arrayOf("派工", "执行", "本机所有者")
            android.app.AlertDialog.Builder(this)
                .setTitle("令牌权限")
                .setItems(roles) { _, index ->
                    if (index == capabilities.size) {
                        issueToken { McpDispatchRuntime.issueOwnerToken(applicationContext) }
                    } else {
                        val principal = EditText(this).apply { hint = "Agent ID" }
                        val project = EditText(this).apply { hint = "项目 ID（可留空）" }
                        val fields = LinearLayout(this).apply {
                            orientation = LinearLayout.VERTICAL
                            addView(principal)
                            addView(project)
                        }
                        android.app.AlertDialog.Builder(this)
                            .setTitle(roles[index])
                            .setView(fields)
                            .setPositiveButton("生成令牌") { _, _ ->
                                val id = principal.text.toString().trim()
                                val projectId = project.text.toString().trim().ifEmpty { null }
                                issueToken {
                                    McpDispatchRuntime.issueAgentToken(applicationContext, id, capabilities[index], projectId)
                                }
                            }
                            .setNegativeButton("取消", null)
                            .show()
                    }
                }
                .show()
        }
        section.addView(title)
        section.addView(note)
        section.addView(toggle)
        section.addView(status)
        section.addView(endpoint)
        section.addView(tokenButton)
        content.addView(section, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT,
        ))
    }

    private fun toggleMcpDispatchService(
        enabled: Boolean,
        toggle: CheckBox,
        tokenButton: Button,
        status: TextView,
        endpoint: TextView,
    ) {
        tokenButton.isEnabled = false
        status.text = if (enabled) "正在启动…" else "正在关闭…"
        Thread {
            val result = runCatching { McpDispatchRuntime.setEnabled(applicationContext, enabled) }
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                if (result.isSuccess) {
                    endpoint.text = result.getOrNull()?.let { "本机 MCP 地址：$it" } ?: ""
                    status.text = if (enabled) "服务已启用" else "服务已关闭；访问令牌已撤销"
                    tokenButton.isEnabled = enabled
                } else {
                    toggle.setOnCheckedChangeListener(null)
                    toggle.isChecked = !enabled
                    toggle.setOnCheckedChangeListener { _, checked ->
                        toggleMcpDispatchService(checked, toggle, tokenButton, status, endpoint)
                    }
                    status.text = "服务切换失败：${result.exceptionOrNull()?.message ?: "未知错误"}"
                }
            }
        }.start()
    }

    private fun bindPlatformTokenSettings() {
        platformTokenStatus = screenSettings.findViewById(R.id.platformTokenStatus)
        platformTokenAgentId = screenSettings.findViewById(R.id.platformTokenAgentId)
        platformTokenName = screenSettings.findViewById(R.id.platformTokenName)
        if (platformTokenAgentId.text.isNullOrBlank()) {
            platformTokenAgentId.setText(PlatformTokenIssuer.DEFAULT_AGENT_ID)
        }
        if (platformTokenName.text.isNullOrBlank()) {
            platformTokenName.setText(PlatformTokenIssuer.DEFAULT_NAME)
        }
        bindPlatformConnectionSettings()
        refreshPlatformTokenStatus()
        screenSettings.findViewById<View>(R.id.buttonGeneratePlatformToken)
            .setOnClickListener { generatePlatformToken() }
    }

    // ---- 内网频道服务（频道三层二期） -------------------------------------

    private lateinit var lanServiceStatus: TextView
    private lateinit var lanServiceAddress: TextView
    private lateinit var lanServiceToggle: Button
    private lateinit var lanTokenNameField: EditText
    private lateinit var lanTokenListView: TextView

    private fun bindLanServiceSettings() {
        lanServiceStatus = screenSettings.findViewById(R.id.lanServiceStatus)
        lanServiceAddress = screenSettings.findViewById(R.id.lanServiceAddress)
        lanServiceToggle = screenSettings.findViewById(R.id.buttonToggleLanService)
        lanTokenNameField = screenSettings.findViewById(R.id.lanTokenName)
        lanTokenListView = screenSettings.findViewById(R.id.lanTokenList)
        lanServiceToggle.setOnClickListener { toggleLanService() }
        screenSettings.findViewById<View>(R.id.buttonIssueLanToken)
            .setOnClickListener { issueLanToken() }
        screenSettings.findViewById<View>(R.id.buttonOwnerLanToken)
            .setOnClickListener { showOwnerLanToken() }
        screenSettings.findViewById<View>(R.id.buttonRevokeLanToken)
            .setOnClickListener { revokeLanToken() }
        refreshLanServiceUi()
    }

    /** 机主令牌（W12）：全表一枚、复用不换；持它连入即 owner 作用域。 */
    private fun showOwnerLanToken() {
        val registry = LocalPlatform.lanRegistryOrNull()
        if (registry == null) {
            toast("本地平台未就绪，无法签发。")
            return
        }
        val entry = registry.issueOwner()
        refreshLanServiceUi()
        val ip = lanIpv4Address()
        val addressHint = if (ip != null) "$ip:${LanPlatformServer.DEFAULT_PORT}" else "本机地址（见上方）"
        AlertDialog.Builder(this)
            .setTitle("机主令牌")
            .setMessage(
                "机主令牌：\n\n${entry.token}\n\n" +
                    "在你自己的另一台设备上：平台地址填 $addressHint，平台凭证填上面的令牌，" +
                    "即以机主身份连入（可派单、验收、撤回）。不要给别人。",
            )
            .setPositiveButton("复制令牌") { _, _ ->
                val clipboard = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
                clipboard.setPrimaryClip(ClipData.newPlainText("内网机主令牌", entry.token))
                toast("令牌已复制。")
            }
            .setNegativeButton("关闭", null)
            .show()
    }

    private fun toggleLanService() {
        if (LocalPlatform.lanServerRunning()) {
            LocalPlatform.stopLanServer()
            lanPrefs.edit().putBoolean("service_enabled", false).apply()
            toast("内网服务已关闭。")
        } else if (LocalPlatform.startLanServer()) {
            lanPrefs.edit().putBoolean("service_enabled", true).apply()
            toast("内网服务已开启。")
        } else {
            toast("内网服务开启失败：本地平台未就绪或端口被占用。")
        }
        refreshLanServiceUi()
    }

    private fun refreshLanServiceUi() {
        if (!::lanServiceStatus.isInitialized) return
        val running = LocalPlatform.lanServerRunning()
        lanServiceStatus.text = "服务状态　" + if (running) "运行中" else "未开启"
        val ip = if (running) lanIpv4Address() else null
        lanServiceAddress.text = "本机地址　" + when {
            !running -> "—"
            ip != null -> "$ip:${LanPlatformServer.DEFAULT_PORT}"
            else -> "未取得局域网地址（请先连 Wi-Fi 或尾网）"
        }
        lanServiceToggle.text = if (running) "关闭内网服务" else "开启内网服务"
        val entries = LocalPlatform.lanRegistryOrNull()?.list().orEmpty()
        lanTokenListView.text = if (entries.isEmpty()) {
            "暂无成员令牌"
        } else {
            entries.joinToString("\n") { entry ->
                val scopeLabel = if (entry.scope == "owner") " · 机主" else ""
                "${entry.agentName} · ${entry.agentId}$scopeLabel · 令牌尾号 ****${entry.token.takeLast(4)}"
            }
        }
    }

    private fun issueLanToken() {
        val registry = LocalPlatform.lanRegistryOrNull()
        if (registry == null) {
            toast("本地平台未就绪，无法签发。")
            return
        }
        val name = lanTokenNameField.text?.toString()?.trim().orEmpty()
        if (name.isBlank()) {
            toast("请先填成员名称。")
            return
        }
        val entry = registry.issue(name)
        lanTokenNameField.setText("")
        refreshLanServiceUi()
        val ip = lanIpv4Address()
        val addressHint = if (ip != null) "$ip:${LanPlatformServer.DEFAULT_PORT}" else "本机地址（见上方）"
        AlertDialog.Builder(this)
            .setTitle("成员令牌（只显示一次）")
            .setMessage(
                "给「${entry.agentName}」的令牌：\n\n${entry.token}\n\n" +
                    "对方设置：平台地址填 $addressHint，平台凭证填上面的令牌。" +
                    "关闭后只显示尾号，丢了只能撤销后重新签发。",
            )
            .setPositiveButton("复制令牌") { _, _ ->
                val clipboard = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
                clipboard.setPrimaryClip(ClipData.newPlainText("内网成员令牌", entry.token))
                toast("令牌已复制。")
            }
            .setNegativeButton("关闭", null)
            .show()
    }

    private fun revokeLanToken() {
        val registry = LocalPlatform.lanRegistryOrNull() ?: return
        val entries = registry.list()
        if (entries.isEmpty()) {
            toast("暂无成员令牌。")
            return
        }
        val labels = entries.map { "${it.agentName} · ${it.agentId}" }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("撤销哪个成员令牌")
            .setItems(labels) { _, index ->
                registry.revoke(entries[index].token)
                refreshLanServiceUi()
                toast("已撤销「${entries[index].agentName}」的令牌，立即生效。")
            }
            .setNegativeButton("取消", null)
            .show()
    }

    /** 本机首个可用的内网 IPv4（私有段优先，其次尾网 100.64/10）；取不到返回 null。 */
    private fun lanIpv4Address(): String? {
        var tailnet: String? = null
        try {
            val interfaces = java.net.NetworkInterface.getNetworkInterfaces()
            while (interfaces.hasMoreElements()) {
                val iface = interfaces.nextElement()
                if (!iface.isUp || iface.isLoopback) continue
                val addresses = iface.inetAddresses
                while (addresses.hasMoreElements()) {
                    val host = addresses.nextElement().hostAddress ?: continue
                    if (host.contains(':')) continue
                    if (PlatformAgent.isLanAddress(host)) {
                        if (host.startsWith("100.")) {
                            if (tailnet == null) tailnet = host
                        } else {
                            return host
                        }
                    }
                }
            }
        } catch (_: Exception) {
            return tailnet
        }
        return tailnet
    }

    private fun bindPlatformConnectionSettings() {
        platformConnectionAddressField = screenSettings.findViewById(R.id.platformConnectionAddress)
        platformConnectionAddressState = screenSettings.findViewById(R.id.platformConnectionAddressState)
        platformConnectionCredentialInput = screenSettings.findViewById(R.id.platformConnectionCredentialInput)
        platformConnectionCredentialState = screenSettings.findViewById(R.id.platformConnectionCredentialState)
        platformConnectionChannelState = screenSettings.findViewById(R.id.platformConnectionChannelState)
        platformManualChannelId = screenSettings.findViewById(R.id.platformManualChannelId)
        platformConnectionSummaryAddress = screenSettings.findViewById(R.id.platformConnectionSummaryAddress)
        platformConnectionSummaryConnectionState = screenSettings.findViewById(R.id.platformConnectionSummaryConnectionState)
        platformConnectionSummaryCredentialState = screenSettings.findViewById(R.id.platformConnectionSummaryCredentialState)

        buttonDiscoverPlatforms = screenSettings.findViewById(R.id.buttonDiscoverPlatforms)
        discoveredPlatformsContainer = screenSettings.findViewById(R.id.discoveredPlatformsContainer)
        discoveredPlatformsEmpty = screenSettings.findViewById(R.id.discoveredPlatformsEmpty)
        buttonPairingCode = screenSettings.findViewById(R.id.buttonPairingCode)
        buttonDiscoverPlatforms.setOnClickListener { runPlatformDiscovery() }
        buttonPairingCode.setOnClickListener { showPairingCodeDialog(null) }

        screenSettings.findViewById<View>(R.id.buttonPairingScan)
            .setOnClickListener {
                pairingScanLauncher.launch(Intent(this, PairingScanActivity::class.java))
            }
        screenSettings.findViewById<View>(R.id.buttonPairingPaste)
            .setOnClickListener { showPairingPasteDialog() }
        // A15 连接管理子链接（对齐 iOS ConnectionManagementView 的
        // 代码仓授权 / 高级设置 NavigationLink）：下沉到既有 REPOS /
        // TOKEN 分节，内容与接线一字不动，返回先回连接管理。
        screenSettings.findViewById<View>(R.id.buttonConnectionsRepos)
            .setOnClickListener {
                openSettingsSection(
                    SettingsSections.Section.REPOS,
                    SettingsSections.Section.CONNECTIONS,
                )
            }
        screenSettings.findViewById<View>(R.id.buttonConnectionsToken)
            .setOnClickListener {
                openSettingsSection(
                    SettingsSections.Section.TOKEN,
                    SettingsSections.Section.CONNECTIONS,
                )
            }
        screenSettings.findViewById<View>(R.id.buttonSavePlatformAddress)
            .setOnClickListener { savePlatformConnectionAddress() }
        screenSettings.findViewById<View>(R.id.buttonSavePlatformCredential)
            .setOnClickListener { savePlatformConnectionCredential() }
        screenSettings.findViewById<View>(R.id.buttonClearPlatformCredential)
            .setOnClickListener { clearPlatformConnectionCredential() }
        screenSettings.findViewById<View>(R.id.buttonLoadPlatformChannels)
            .setOnClickListener { loadPlatformChannelsForSelection() }
        screenSettings.findViewById<View>(R.id.buttonSavePlatformManualChannelId)
            .setOnClickListener { saveManualPlatformChannelId() }
        refreshPlatformConnectionForm()
        refreshPlatformConnectionSummary()
    }

    private fun refreshPlatformConnectionForm() {
        if (!::platformConnectionAddressField.isInitialized) return
        platformConnectionAddressField.setText(normalizedConsolePlatformRoot())
        if (!::platformManualChannelId.isInitialized) return
        val channelId = savedActiveChannelId()
            ?: firstPlatformAgentRecord()?.platformChannelId?.trim()?.takeIf { it.isNotEmpty() }
            ?: PlatformAgent.PLATFORM_CHANNEL_ID
        platformManualChannelId.setText(channelId)
        refreshPlatformConnectionFormStatus()
    }

    private fun refreshPlatformConnectionFormStatus() {
        if (!::platformConnectionAddressState.isInitialized) return
        val address = normalizedConsolePlatformRoot()
        platformConnectionAddressState.text =
            "地址状态　" + if (address.isBlank()) "未配置" else "已配置"
        platformConnectionCredentialState.text =
            "凭证状态　" + if (hasSavedPlatformToken()) "已保存" else "未保存"
        platformConnectionChannelState.text = currentPlatformChannelLabel()
    }

    private fun savePlatformConnectionAddress() {
        val host = PlatformConnectionStore.hostFromAddress(
            platformConnectionAddressField.text?.toString().orEmpty(),
        )
        if (host == null) {
            platformConnectionAddressState.text = "地址状态　地址无效，请填写平台域名或内网地址（http 仅限内网）。"
            return
        }
        try {
            platformConnectionStore.savePlatformHost(host)
        } catch (e: Exception) {
            platformConnectionAddressState.text = "地址状态　保存失败"
            toast("保存平台地址失败：${(e.message ?: e.javaClass.simpleName).take(120)}")
            return
        }
        platformConnectionAddressField.setText(
            if (PlatformAgent.isLanAddress(host)) "http://$host" else "https://$host",
        )
        refreshPlatformConnectionFormStatus()
        refreshPlatformConnectionSummary()
        refreshPlatformTokenStatus()
        toast("平台地址已保存。")
    }

    private fun savePlatformConnectionCredential() {
        val token = platformConnectionCredentialInput.text?.toString().orEmpty()
        if (token.isBlank()) {
            toast("请先粘贴平台凭证。")
            return
        }
        try {
            platformCredentialStore.savePlatformToken(token)
            LocalPlatform.armSeatUplink(applicationContext)
        } catch (e: Exception) {
            toast("保存平台凭证失败：${(e.message ?: e.javaClass.simpleName).take(120)}")
            return
        }
        platformConnectionCredentialInput.setText("")
        refreshPlatformConnectionFormStatus()
        refreshPlatformConnectionSummary()
        refreshPlatformTokenStatus()
        toast("平台凭证已保存到本机 Keystore。")
    }

    private fun clearPlatformConnectionCredential() {
        try {
            platformCredentialStore.clearPlatformToken()
        } catch (e: Exception) {
            toast("清除平台凭证失败：${(e.message ?: e.javaClass.simpleName).take(120)}")
            return
        }
        platformConnectionCredentialInput.setText("")
        refreshPlatformConnectionFormStatus()
        refreshPlatformConnectionSummary()
        refreshPlatformTokenStatus()
        toast("本机平台凭证已清除。")
    }

    private fun loadPlatformChannelsForSelection() {
        val host = resolvedPlatformHost()
        if (host.isBlank()) {
            toast("请先保存平台地址。")
            return
        }
        if (!hasSavedPlatformToken()) {
            toast("请先保存平台凭证。")
            return
        }
        platformConnectionChannelState.text = "当前频道　正在加载频道列表…"
        Thread {
            val result = runCatching { teamChannelTransport(host).listChannels() }
            runOnUiThread {
                if (result.isFailure) {
                    platformConnectionChannelState.text = "当前频道　频道列表加载失败"
                    toast("加载频道列表失败：${(result.exceptionOrNull()?.message ?: "未知错误").take(160)}")
                    return@runOnUiThread
                }
                val all = result.getOrDefault(emptyList())
                teamChannelChannelsCache = all
                val available = all.filter { it.kind != "dm" && !it.archived }
                if (available.isEmpty()) {
                    platformConnectionChannelState.text = "当前频道　平台没有可选择的团队频道"
                    refreshPlatformConnectionSummary()
                    return@runOnUiThread
                }
                val labels = available.map { "${it.name} · ${it.id}" }.toTypedArray()
                AlertDialog.Builder(this)
                    .setTitle("选择平台频道")
                    .setItems(labels) { _, index ->
                        val channel = available[index]
                        persistActiveTeamChannel(channel.id)
                        platformManualChannelId.setText(channel.id)
                        platformConnectionChannelState.text =
                            "当前频道　${channel.name} · ${channel.id}"
                        refreshPlatformConnectionSummary()
                        toast("已选择频道：${channel.name}")
                    }
                    .setNegativeButton("取消", null)
                    .show()
                refreshPlatformConnectionSummary()
            }
        }.start()
    }

    private fun saveManualPlatformChannelId() {
        val channelId = platformManualChannelId.text?.toString()?.trim().orEmpty()
        if (channelId.isBlank()) {
            toast("频道 ID 不能为空。")
            return
        }
        persistActiveTeamChannel(channelId)
        platformConnectionChannelState.text = currentPlatformChannelLabel()
        refreshPlatformConnectionSummary()
        toast("手动频道 ID 已保存。")
    }

    private fun currentPlatformChannelLabel(): String {
        val id = activeTeamChannelId().trim()
        if (id.isBlank()) return "当前频道　未选择"
        val name = teamChannelChannelsCache.firstOrNull { it.id == id }?.name
        return "当前频道　${name?.takeIf { it.isNotBlank() }?.let { "$it · " }.orEmpty()}$id"
    }

    /** 「连接平台」组连接状态行文案：频道名/ID · feed 状态（与频道页同一口径）。 */
    private fun platformConnectionLabel(): String {
        val activeId = activeTeamChannelId().trim()
        val channelName = teamChannelChannelsCache.firstOrNull { it.id == activeId }?.name
        val channelLabel = when {
            activeId.isBlank() -> "未选择频道"
            channelName.isNullOrBlank() -> activeId
            else -> "$channelName · $activeId"
        }
        val feed = if (activeId.isBlank()) null else teamChannelFeedSnapshot(activeId).second
        // 与频道页同一口径：优先当前 feed 的实时状态；fallback 到最后上报状态，不把离开页面停订显示成未连接。
        val feedState = feed?.connectionState
            ?: teamChannelLastConnectionState?.takeIf { teamChannelLastConnectionChannelId == activeId }
            ?: ChannelConnectionState.STOPPED
        return "$channelLabel · ${channelConnectionStateLabel(feedState)}"
    }

    private fun refreshPlatformConnectionSummary() {
        if (!::platformConnectionSummaryAddress.isInitialized) return
        val lines = PlatformConnectionSummary.lines(
            address = normalizedConsolePlatformRoot(),
            hasCredential = hasSavedPlatformToken(),
            connectionLabel = platformConnectionLabel(),
        )
        platformConnectionSummaryAddress.text = lines[0]
        platformConnectionSummaryConnectionState.text = lines[1]
        platformConnectionSummaryCredentialState.text = lines[2]
    }

    /** 局域网发现：广播探测，点选结果行即进配对码输入。 */
    private fun runPlatformDiscovery() {
        if (discoveryRunning) return
        discoveryRunning = true
        discoveredPlatformsEmpty.visibility = View.VISIBLE
        discoveredPlatformsEmpty.text = "正在搜索同一 Wi-Fi 下的平台…"
        discoveredPlatformsContainer.removeAllViews()
        Thread {
            val found = PlatformDiscovery.discover()
            runOnUiThread {
                discoveryRunning = false
                discoveredPlatforms = found
                renderDiscoveredPlatforms()
            }
        }.start()
    }

    private fun renderDiscoveredPlatforms() {
        discoveredPlatformsContainer.removeAllViews()
        if (discoveredPlatforms.isEmpty()) {
            discoveredPlatformsEmpty.visibility = View.VISIBLE
            discoveredPlatformsEmpty.text = "同一 Wi-Fi 下没有发现平台：请确认平台已启动、手机与平台在同一网络，或用下方「更多方式」/高级设置连接。"
            return
        }
        discoveredPlatformsEmpty.visibility = View.GONE
        for (platform in discoveredPlatforms) {
            val row = TextView(this).apply {
                text = "${platform.name}\n${platform.baseUrl}"
                setTextColor(getColor(R.color.text_primary))
                textSize = 11f
                setPadding(0, 12, 0, 12)
                setOnClickListener { showPairingCodeDialog(platform) }
            }
            discoveredPlatformsContainer.addView(row)
        }
    }

    /** 输入配对码：平台默认取点选/唯一发现结果；多平台时先选平台。 */
    private fun showPairingCodeDialog(preselected: DiscoveredPlatform?) {
        if (discoveredPlatforms.isEmpty() && preselected == null) {
            toast("还没发现平台：请先点「发现附近的平台」，或用粘贴配对链接。")
            return
        }
        val platforms = if (preselected != null) listOf(preselected) else discoveredPlatforms
        var selectedIndex = 0
        val codeInput = EditText(this).apply {
            hint = "配对码（pair_…）"
        }
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 16, 48, 0)
            addView(codeInput)
        }
        val builder = AlertDialog.Builder(this)
            .setTitle("输入配对码连接")
            .setView(container)
            .setPositiveButton("连接") { _, _ ->
                val platform = platforms[selectedIndex]
                redeemPairingCode(platform, codeInput.text?.toString().orEmpty())
            }
            .setNegativeButton("取消", null)
        if (platforms.size > 1) {
            builder.setSingleChoiceItems(
                platforms.map { "${it.name} · ${it.baseUrl}" }.toTypedArray(),
                0,
            ) { _, which -> selectedIndex = which }
        } else {
            builder.setMessage("平台：${platforms[0].name} · ${platforms[0].baseUrl}")
        }
        builder.show()
    }

    /** 输码兑换：与扫码/粘贴同一 redeem 端点，成功收尾共用。 */
    private fun redeemPairingCode(platform: DiscoveredPlatform, code: String) {
        val trimmed = code.trim()
        if (!trimmed.startsWith("pair_")) {
            toast("配对码格式不对：应以 pair_ 开头，请向管理员确认。")
            return
        }
        toast("正在连接平台…")
        Thread {
            val result = PairingRedeemClient.redeem(platform.baseUrl, trimmed)
            runOnUiThread {
                when (result) {
                    is PairingRedeemResult.Success -> onPairingRedeemed(platform.host, result.token)
                    is PairingRedeemResult.Failure -> toast(result.message)
                }
            }
        }.start()
    }

    /** 配对成功收尾（扫码/粘贴/输码共用）：存地址+凭证、刷新三处状态。 */
    private fun onPairingRedeemed(host: String, token: String) {
        try {
            platformConnectionStore.savePlatformHost(host)
            platformCredentialStore.savePlatformToken(token)
            LocalPlatform.armSeatUplink(applicationContext)
        } catch (e: Exception) {
            toast("连接成功但保存失败：${(e.message ?: e.javaClass.simpleName).take(120)}")
            return
        }
        if (::platformConnectionAddressField.isInitialized) {
            platformConnectionAddressField.setText(
                if (PlatformAgent.isLanAddress(host)) "http://$host" else "https://$host",
            )
        }
        refreshPlatformConnectionFormStatus()
        refreshPlatformConnectionSummary()
        refreshPlatformTokenStatus()
        toast("已连接平台")
    }

    /** 粘贴配对链接：解析 -> 后台 redeem -> 成功收尾（与扫码/深链共用）。 */
    private fun showPairingPasteDialog() {
        val input = EditText(this).apply {
            hint = "粘贴配对链接（wherevercode://pair?...）或配对 JSON"
            setSingleLine(false)
        }
        AlertDialog.Builder(this)
            .setTitle("粘贴配对链接连接")
            .setView(input)
            .setPositiveButton("连接") { _, _ -> redeemPairingText(input.text?.toString().orEmpty()) }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun redeemPairingText(raw: String) {
        val parsed = PairingPayload.parse(raw)
        if (parsed == null) {
            toast("配对链接无效：请确认链接完整、配对码未过期。")
            return
        }
        toast("正在连接平台…")
        Thread {
            val result = PairingRedeemClient.redeem(parsed.baseUrl, parsed.code)
            runOnUiThread {
                when (result) {
                    is PairingRedeemResult.Success -> onPairingRedeemed(parsed.host, result.token)
                    is PairingRedeemResult.Failure -> toast(result.message)
                }
            }
        }.start()
    }

    /** 配对深链 wherevercode://pair?...（平台）与 wherevercode://pair-hand?...（Hand 设备）。 */
    private fun handlePairingDeepLink(intent: Intent?) {
        val data = intent?.data ?: return
        if (data.scheme == "wherevercode" && data.host == "pair") {
            redeemPairingText(data.toString())
        } else if (data.scheme == "wherevercode" && data.host == "pair-hand") {
            val payload = HandPairingPayload.parse(data.toString())
            if (payload != null) {
                autoPairHandFromPayload(payload)
            } else {
                toast("设备配对链接无效：请确认链接完整且未过期。")
            }
        }
    }

    /** 平台令牌分节的状态行：有没有平台凭证、签发走哪个端点。 */
    private fun refreshPlatformTokenStatus() {
        val endpoint = platformTokenEndpoint()
        platformTokenStatus.text = if (endpoint == null) {
            "平台：未连接（请先在平台 Agent 设置里填写平台凭证）"
        } else {
            "平台：已连接（$endpoint）"
        }
    }

    /**
     * 令牌签发用的平台端点：须有 App 的平台凭证；地址按 App 设置、
     * 第一条平台 Agent 记录、构建默认值的顺序回落。
     * 没配平台凭证时返回 null——按钮只给提示，不假装能签发。
     */
    private fun platformTokenEndpoint(): String? {
        // 凭证存取失败时（如 Robolectric 里 AndroidKeyStore 不可用）当未连接，
        // 不让设置页初始化崩掉；真机上 Keystore 可用，行为不变。
        val token = try {
            platformCredentialStore.loadPlatformToken()
        } catch (_: Exception) {
            null
        }
        if (token.isNullOrBlank()) return null
        val host = resolvedPlatformHost()
        if (host.isBlank()) return null
        return PlatformAgent.mcpEndpoint(host).takeIf { it.isNotBlank() }
    }

    /** 点“生成 Token”：后台调平台签发，成功弹一次令牌，失败只报原因。 */
    private fun generatePlatformToken() {
        val endpoint = platformTokenEndpoint()
        if (endpoint == null) {
            toast("未连接平台：请先在平台 Agent 设置里填写平台凭证。")
            return
        }
        val agentId = platformTokenAgentId.text?.toString().orEmpty()
        val name = platformTokenName.text?.toString().orEmpty()
        toast("正在签发令牌…")
        Thread {
            val transport = PlatformChannelMcpTransport(
                tokenProvider = { platformCredentialStore.loadPlatformToken() },
                endpoint = endpoint,
            )
            val issuer = PlatformTokenIssuer { toolName, args ->
                transport.callTool(toolName, args)
            }
            // 新建席位（2026-12-11）：带 display_name 签发，目标
            // 不存在时服务端同一步建号（显示名先用 agent_id），
            // 已存在时不改名、不再报 Agent 不存在。
            val result = issuer.issueToken(
                agentId, name, displayName = agentId.trim(),
            )
            runOnUiThread {
                when (result) {
                    is IssueTokenResult.Issued -> showIssuedTokenDialog(result)
                    is IssueTokenResult.Failed -> toast(result.message)
                }
            }
        }.start()
    }

    /**
     * 签发出的令牌只显示一次：弹窗里显示令牌 + “复制”按钮；关闭后
     * 不再显示，也不在任何地方存它（不进 Keystore、不进记录、不进
     * 日志）。令牌值只出现在这一个对话框里。
     */
    private fun showIssuedTokenDialog(issued: IssueTokenResult.Issued) {
        val dialog = AlertDialog.Builder(this)
            .setTitle("令牌已签发（只显示一次）")
            .setMessage(
                "Agent：${issued.agentId}\n名称：${issued.name}\n\n${issued.token}\n\n" +
                    "马上复制收好：关闭后这里不再显示，服务端也查不回原文，" +
                    "丢了只能重新签发；本 App 自身的平台凭证未被修改。",
            )
            .setPositiveButton("复制令牌") { _, _ -> copyToClipboard(issued.token) }
            .setNegativeButton("关闭", null)
            .create()
        dialog.setOnShowListener {
            dialog.window?.setFlags(
                android.view.WindowManager.LayoutParams.FLAG_SECURE,
                android.view.WindowManager.LayoutParams.FLAG_SECURE,
            )
        }
        dialog.show()
    }

    /**
     * 自主度设置行（UI.md §4 三种独立控制）。
     *
     * 四行全是可见入口（不藏长按）：模式、主动性、执行权限、界面自由度，
     * 点按走 ListDialog 选一项。切换只写 SharedPreferences 档位——
     * 门每次决策实时读档位，切换立刻对进行中的任务生效；已批过的决定
     * 不动（这里绝不调 ApprovalBroker.invalidate()）。
     */
    private fun bindAutonomySettings() {
        autonomyModeRow = screenSettings.findViewById(R.id.autonomyModeRow)
        autonomyInitiativeRow = screenSettings.findViewById(R.id.autonomyInitiativeRow)
        autonomyExecutionRow = screenSettings.findViewById(R.id.autonomyExecutionRow)
        autonomyUiFreedomRow = screenSettings.findViewById(R.id.autonomyUiFreedomRow)
        autonomyModeRow.setOnClickListener { showAutonomyModePicker() }
        autonomyInitiativeRow.setOnClickListener { showAutonomyInitiativePicker() }
        autonomyExecutionRow.setOnClickListener { showAutonomyExecutionPicker() }
        autonomyUiFreedomRow.setOnClickListener { showAutonomyUiFreedomPicker() }
        refreshAutonomyRows()
    }

    /**
     * Hand 同步设置行（2026-11-12，maintainer 定：App 更新后自动同步 Hand）。
     *
     * 两行全是可见入口（不藏长按）：自动同步开关（默认关，点按切换；
     * 开着时更新 Hand 跳过确认框，进度与结果照常显示）、检查全部设备
     * 更新（只检查、不自动更新，报汇总；更新走设备卡的“更新 Hand”）。
     */
    private fun bindHandSyncSettings() {
        val store = SharedPrefsHandSyncSettingsStore(this)
        val autoSyncRow = screenSettings.findViewById<TextView>(R.id.handAutoSyncRow)
        val checkAllRow = screenSettings.findViewById<View>(R.id.handCheckAllRow)
        fun refreshAutoSyncRow() {
            autoSyncRow.text =
                if (store.isAutoSyncEnabled()) "自动同步 Hand：开（点按切换）"
                else "自动同步 Hand：关（点按切换）"
        }
        refreshAutoSyncRow()
        autoSyncRow.setOnClickListener {
            store.setAutoSyncEnabled(!store.isAutoSyncEnabled())
            refreshAutoSyncRow()
            toast(
                if (store.isAutoSyncEnabled()) "已打开自动同步 Hand：以后更新 Hand 不再每次确认"
                else "已关闭自动同步 Hand：每次更新前都会先问你",
            )
        }
        checkAllRow.setOnClickListener {
            val devices = try {
                remoteDeviceStore.listDevices()
            } catch (_: Exception) {
                emptyList()
            }
            if (devices.isEmpty()) {
                toast("没有已连接的设备")
            } else {
                handUpdateController?.checkAllDevices(devices)
            }
        }
    }

    private fun refreshAutonomyRows() {
        val settings = autonomyStore.loadAll()
        val mode = AutonomyPolicy.modeOf(settings.initiative, settings.executionLevel)
        autonomyModeRow.text = "模式：${mode.label}（点按切换）"
        autonomyInitiativeRow.text = "主动性：${settings.initiative.label}（点按切换）"
        autonomyExecutionRow.text = "执行权限：${settings.executionLevel.label}（点按切换）"
        autonomyUiFreedomRow.text = "界面自由度：${settings.uiFreedom.label}（点按切换）"
    }

    private fun showAutonomyModePicker() {
        val modes = AutonomyMode.values()
        ListDialog.show(
            this,
            "切换模式",
            "监督模式：plan 批准、派发确认、审查 verdict 每一道都等你点。全权模式：大脑总管自动批、自动派、自动采纳，返工上限 2 轮不变，超限升级给你；自动决定记审计，可查可打回。切换立刻对进行中的任务生效，已批过的决定不动。",
            modes.map { it.label },
        ) { which ->
            autonomyStore.applyMode(modes[which])
            refreshAutonomyRows()
            toast("已切换到${modes[which].label}。")
        }
    }

    private fun showAutonomyInitiativePicker() {
        val values = Initiative.values()
        ListDialog.show(
            this,
            "主动性",
            "大脑总管多主动：被动响应只答不做；提醒、建议由你决定；授权范围内有限自主与高自主可自动批 plan、自动派发、自动采纳审查 verdict。",
            values.map { "${it.level} · ${it.label}" },
        ) { which ->
            autonomyStore.saveInitiative(values[which])
            refreshAutonomyRows()
        }
    }

    private fun showAutonomyExecutionPicker() {
        val values = ExecutionLevel.values()
        ListDialog.show(
            this,
            "执行权限",
            "写操作按等级审批，只读永远自动：L0 全部写操作都审批；L1 放行本机写文件；L2 放行 git 家写文件与建分支；L3 放行开 PR 与写命令；L4 全部放行。",
            values.map { it.label },
        ) { which ->
            autonomyStore.saveExecutionLevel(values[which])
            refreshAutonomyRows()
        }
    }

    private fun showAutonomyUiFreedomPicker() {
        val values = UiFreedom.values()
        ListDialog.show(
            this,
            "界面自由度",
            "只控制显示复杂度与引导，不参与任何执行决策。",
            values.map { it.label },
        ) { which ->
            autonomyStore.saveUiFreedom(values[which])
            refreshAutonomyRows()
        }
    }

    private fun loadBrainComponents() {
        if (!brainLoading.compareAndSet(false, true)) return
        brainStatus.text = "${brainDisplayName()}：加载中…"
        Thread {
            try {
                // 阶段 B：远端控制接线必须在首次构建前传入（ControlPlane
                // 在 build() 内创建，事后无法再接线）；AgentGraph 已建好
                // 时再次调用直接返回旧 components，接线保持第一次的。
                val components = AgentGraph.getOrBuild(
                    applicationContext,
                    toolApprovalGate,
                    remoteTargetResolver = ::resolveRemoteTargetForMember,
                    remoteControlSender = remoteControlSender,
                    // git 家（2026-11-11）：当前聊天项目的 git 家。
                    gitHostProjectContext = ::resolveChatGitHostProject,
                    // WhereverCode 跨设备开发（2026-11-12，A1/D5）：dispatch_task
                    // 建行时取当前聊天绑定作 projectId（绑定为准）。
                    currentProjectId = ::currentChatProjectId,
                    // P2 自动执行（2026-11-11）：审查者候选里的远端成员走
                    // Hand（本机大脑候选由 BrainBootstrap 自己取已配置大脑）。
                    pipelineRemoteCaller = RemotePipelineAgentCaller(
                        remoteChatPort,
                        targetFor = ::resolveRemoteTargetForMember,
                    ),
                    pipelineRemoteReviewerCandidates = ::pipelineRemoteReviewerCandidates,
                    // MCP 通用化（2026-11-12）：MCP OAuth 授权时用
                    // Custom Tabs 开浏览器（回环收码在 McpOAuthWiring）。
                    openOAuthUrl = { url ->
                        runOnUiThread {
                            CustomTabsIntent.Builder().build()
                                .launchUrl(this, Uri.parse(url))
                        }
                    },
                    museSeatChannelIdProvider = { teamChannelEndpoint()?.second },
                    museSeatTransportProvider = {
                        teamChannelEndpoint()?.let { (host, _) -> teamChannelTransport(host) }
                    },
                )
                McpDispatchRuntime.configureRemoteControl(
                    targetResolver = ::resolveRemoteTargetForMember,
                    controlSender = remoteControlSender,
                )
                components.controlPlane?.let { plane ->
                    plane.configureTaskTargetResolver { task -> resolveRemoteTargetForMember(task.assignedAgentId, task) }
                    McpDispatchRuntime.bindControlPlane(plane)
                }
                runOnUiThread {
                    brainComponents = components
                    chatViewModel.attach(components, toolApprovalGate)
                    // 阶段 B：接上远端聊天（Hand 直连）+ 启动远程任务泵。
                    // WhereverCode 跨设备开发（2026-11-12，A3）：远端聊天轮次按当前
                    // 聊天绑定的项目解析派活文件夹（轮次任务行经 A1 同样
                    // 带该绑定，两边口径一致）；无绑定时回落 Agent 文件夹。
                    chatViewModel.attachRemoteChat(
                        port = remoteChatPort,
                        controlSender = remoteControlSender,
                        targetResolver = { agent -> resolveRemoteTarget(agent, currentChatProjectId()) },
                        isRemoteAgent = ::isRemoteAgent,
                    )
                    // 本机 OpenCode 单聊：ACP 直连沙盒（与远端 Hand
                    // 同一 ACP 通道、同一服务商注入），不建任务行。
                    chatViewModel.attachLocalAcpChat(
                        SandboxLocalAcpChatPort(
                            stateDirProvider = { java.io.File(filesDir, "hand-host") },
                            envProvider = { HandHostService.opencodeEnv(applicationContext) },
                        ),
                    )
                    // WhereverCode 修复（2026-11-11，能用的 Agent 显示“未验证”）：
                    // 一次真实往返成功后把该 Agent 标成已验证——Agent
                    // 真回了消息是比 hello 探测更强的可用证据，状态
                    // 标签必须反映对方的真实情况。
                    chatViewModel.onRemoteRoundSucceeded = { agent ->
                        markAgentVerifiedByRealRound(agent)
                    }
                    // WhereverCode 修复（2026-11-11）：大脑建好后刷一遍配对快照，
                    // UI 线程的路由判定（横幅/发送）才读得到最新配对状态。
                    refreshPairingSnapshot()
                    // 阶段 C：接上 Manus 聊天（任务型 API 转聊天消息）。
                    chatViewModel.attachManusChat(
                        port = manusChatPort,
                        isManusConfigured = ::isManusConfigured,
                    )
                    // 平台 Agent：接上平台频道聊天（正文带收件方前缀 →
                    // 平台频道 → 轮询收回复；只发任务消息，不传代码）。
                    chatViewModel.attachPlatformChat(
                        port = platformChatPort,
                        isPlatformAgentConfigured = ::isPlatformAgentConfigured,
                    )
                    // 网页席位：接上席位私聊聊天（消息进席位自己的
                    // 私聊 → 轮询私聊收回复；对话与私聊同一条会话）。
                    chatViewModel.attachWebSeatChat(
                        port = webSeatChatPort,
                        isWebSeatConfigured = ::isWebSeatConfigured,
                    )
                    // WhereverCode C3 chat-bugfix：默认会话历史恢复优先走 Room（完整
                    // 历史，含助手正文）；快照是回退（修前建的对话没有 id）。
                    if (chatViewModel.stateNow().turns.isEmpty()) {
                        val savedId = chatHistoryStore.loadCurrentSessionId()
                        if (savedId != null) {
                            Thread {
                                val turns = try {
                                    ChatSessionRestore.messagesToTurns(
                                        components.conversationStore.listMessages(savedId),
                                    )
                                } catch (_: Exception) {
                                    emptyList()
                                }
                                runOnUiThread {
                                    if (isFinishing || isDestroyed) return@runOnUiThread
                                    if (turns.isNotEmpty()) {
                                        chatViewModel.adoptRestoredSession(savedId, turns)
                                    } else {
                                        val saved = chatHistoryStore.load()
                                        if (saved.isNotEmpty()) {
                                            chatViewModel.restoreDefaultTurns(saved)
                                        }
                                    }
                                }
                            }.start()
                        } else {
                            val saved = chatHistoryStore.load()
                            if (saved.isNotEmpty()) {
                                chatViewModel.restoreDefaultTurns(saved)
                            }
                        }
                    }
                    // 阶段 1（U3）：分派任务状态变化 -> 刷新任务列表；启动本地认领循环。
                    components.taskRunner.onTasksChanged = { refreshTasks() }
                    components.taskRunner.start()
                    // 阶段 B：远程任务泵——排队里指派给远程 Agent 的任务，
                    // 由泵认领并经 Hand 发到远端执行（与本地执行器并行，
                    // 各做各的任务，单任务规则各自守）。
                    val pump = RemoteTaskPump(
                        taskStore = components.taskStore,
                        scheduler = components.taskScheduler,
                        stepStore = components!!.taskStepStore,
                        dispatcher = RemoteTaskDispatcher(
                            taskStore = components.taskStore,
                            scheduler = components.taskScheduler,
                            stepStore = components!!.taskStepStore,
                            port = remoteChatPort,
                            artifactDirectory = java.io.File(filesDir, "task-artifacts"),
                            // P2：远端编码发 plan 批准后的包、完成停 review。
                            pipelineHook = components.pipelineOrchestrator?.let { PipelineRunnerHookImpl(it) },
                        ),
                        // WhereverCode 跨设备开发（2026-11-12，A3/A5）：泵按 (任务,
                        // 成员) 解析目标，派活文件夹取任务项目的检出文件夹；
                        // 回落事件写项目名，注入项目库。
                        targetResolver = { task, agentId -> resolveRemoteTargetForMember(agentId, task) },
                        isRemoteMember = ::isRemoteMember,
                        // 2026-11-12 回复归属修复：指派了不存在 Agent
                        // 的排队任务，泵标 needs_attention + 原因，不静默等。
                        agentExists = { agentId ->
                            try {
                                agentStore.getAgent(agentId) != null
                            } catch (_: Exception) {
                                true
                            }
                        },
                        // P1 eval 日志：远端任务落终态时记一条。
                        evalRecorder = EvalLogRecorder(
                            components.evalLogStore,
                            components.routingDecisionLog,
                        ),
                        // P2：plan 未批准的流水线任务不认领编码。
                        pipelineGate = { id -> components.pipelineOrchestrator?.canStartCoding(id) ?: true },
                        projectStore = projectStore,
                        // WhereverCode 跨设备开发（2026-11-12，D7 新口径）：git 家且
                        // 目标设备上无 DEVICE 检出时不认领、不派活。
                        notDispatchableReason = { task, agentId ->
                            try {
                                agentStore.getAgent(agentId)?.let { dispatchBlockedReason(projectStore, task, it) }
                            } catch (_: Exception) {
                                null
                            }
                        },
                        // Agent 开关（2026-11-12）：关掉的 Agent 不接派活。
                        // 每轮现读记录——开关翻完下一轮（500ms 内）即生效，
                        // 不用重启 App；记录不存在按启用处理（目标解析不到
                        // 时自有 markUnroutable 兜底）。
                        isAgentEnabled = { agentId ->
                            try {
                                agentStore.getAgent(agentId)?.enabled ?: true
                            } catch (_: Exception) {
                                true
                            }
                        },
                    )
                    // Remote/MCP tasks whose executor vanished mid-pause/stop
                    // are reconciled here too, not only between local tasks.
                    components.controlPlane?.let { plane ->
                        pump.onControlSweep = { plane.reconcileExpiredControls() }
                    }
                    remoteTaskPump = pump
                    pump.start()
                    // P2 自动执行（2026-11-11）：规划者自动起草 + 审查者自动
                    // 执行的泵。runner 在 BrainBootstrap.build() 里已建好
                    // （本机大脑 + 远端成员双调用方）；这里只启动它，任务
                    // 列表变化时刷新。批准门不变：草稿仍等用户点批准。
                    components.pipelineRunner?.let { runner ->
                        runner.onTasksChanged = { refreshTasks() }
                        runner.start()
                    }
                    buttonSignInChatGpt.isEnabled = true
                    refreshBrainStatus()
                    refreshCloudflareSection()
                    refreshDeepSeekSection()
                    refreshGrokSection()
                    refreshMuseSection()
                    refreshClaudeSection()
                    refreshEvents()
                    refreshTasks()
                    if (currentEntry == DrawerController.ID_AGENTS_TEAM ||
                        currentEntry == DrawerController.ID_DEVICES
                    ) refreshAgents()
                    // 阶段 3（U3/批 3a）：旋转重建后恢复详情浮层。
                    pendingTaskDetailId?.let { id ->
                        pendingTaskDetailId = null
                        if (!isFinishing && !isDestroyed) openTaskDetail(id)
                    }
                }
            } catch (e: Exception) {
                brainLoading.set(false)
                runOnUiThread {
                    brainStatus.text = "${brainDisplayName()}：加载失败（${e.message}）"
                    chatViewModel.note(
                        "大脑依赖加载失败：${e.message ?: "未知错误"}。聊天会退回到设备 Agent；" +
                            "配置页仍可打开，但保存/登录需要等依赖恢复。",
                    )
                }
            }
        }.start()
    }

    /** 阶段 3（U6）：设置“工作区/关于”分节的只读内容（单一工作区 + 版本）。 */
    private fun refreshWorkspaceSection() {
        if (!::workspacePath.isInitialized) return
        val components = brainComponents
        workspacePath.text = if (components == null) {
            "本机工作区信息暂不可用"
        } else {
            "本机工作区已配置；具体路径见高级信息。"
        }
        workspaceAdvancedDetails.text = buildString {
            append("工作区路径：${components?.workspaceDir?.absolutePath ?: "暂不可用"}\n")
            append("审批：写文件/命令执行由系统审批弹窗控制，拒绝或界面销毁后授权立即作废。\n")
            append("本地执行：Python 为 APK 内嵌 CPython，shell 在 App 沙箱内运行。")
        }
        // WhereverCode C1：保留现有版本行不动，在其后追加短 SHA 与构建时间（VersionInfo）。
        aboutVersion.text = try {
            val info = packageManager.getPackageInfo(packageName, 0)
            VersionInfo.aboutText("WhereverCode 超级 Agent · ${info.versionName}（${info.versionCode}）") +
                "\n包名：$packageName · " + if (packageName.endsWith(".ci")) {
                    "独立 CI 测试包，不覆盖正式数据"
                } else if (BuildConfig.MAINTAINER_SIGNED) {
                    "维护者签名构建；覆盖升级仍需与已安装证书一致"
                } else {
                    "未配置维护者签名，不声明可覆盖升级"
                }
        } catch (_: Exception) {
            VersionInfo.aboutText("WhereverCode 超级 Agent")
        }
    }

    /**
     * 大脑显示名（WhereverCode C2-3-R4c）：设置页可自定义，默认 WhereverCode；
     * 设置页大脑状态行、帮助页与默认会话标签都用它。问候固定“你好”，
     * 与大脑名无关。空白输入恢复默认（删键，见 [BrainDisplayName]）。
     */
    /**
     * 项目 chip 刷新：每次聊天渲染都经过（切换会话/新对话/改名
     * 都会经过 renderChat 或 refreshBrainStatus），绝不让 chip
     * 显示与当前对话的实际绑定脱节。对话方与平台状态的显示去向
     * 见 updateChatRouteBanner 的注释（横幅已撤，2026-11-22）。
     */
    private fun updateContextPill() {
        if (!::contextPill.isInitialized) return
        val binding = chatProjectBinding.projectId
        var iconRes = R.drawable.ic_device
        val label: String
        if (binding == null) {
            label = "本机 · App 沙盒"
        } else {
            val name = try {
                projectStore.getProject(binding)?.name
            } catch (_: Exception) {
                null
            } ?: binding
            val home = try {
                projectStore.getActiveHome(binding)
            } catch (_: Exception) {
                null
            }
            // 文案与 iOS ProjectSourceChip 同构成：「提供方 · 目标」——
            // 目标 = 当前绑定的项目，提供方按家的位置种类取标题
            // （本机 / 设备名 / Git 托管名），不再用「项目名（家）」式。
            label = when {
                home == null -> "$name · 未指定家"
                home.gitHost() != null -> {
                    iconRes = R.drawable.ic_folder
                    "${home.gitHost()?.displayName} · $name"
                }
                home.homeKind == ProjectHomeKind.LOCAL -> "本机 · $name"
                else -> "${deviceDisplayName(home.hostId)} · $name"
            }
        }
        contextPill.text = label
        // 图标与 iOS 同形态：前置来源图标 + 尾部下箭头（不再用文字符号 ⌄）。
        val lead = ContextCompat.getDrawable(this, iconRes)?.mutate()?.apply {
            setTint(ContextCompat.getColor(this@MainActivity, R.color.home_text))
            setBounds(0, 0, dp(16), dp(16))
        }
        val chevron = ContextCompat.getDrawable(this, R.drawable.ic_chevron_down)?.mutate()?.apply {
            setTint(ContextCompat.getColor(this@MainActivity, R.color.home_text_secondary))
            setBounds(0, 0, dp(12), dp(12))
        }
        contextPill.setCompoundDrawables(lead, null, chevron, null)
        contextPill.compoundDrawablePadding = dp(5)
    }

    /**
     * 大脑/Agent 边界（maintainer 2026-11-12）：显式标任务开关的状态——置起
     * 时“任务 ✓”且用正文色（醒目），放下时“任务”且用次要色。只影响
     * 下一条消息，发完自动复位（见 sendPrompt）。
     */
    private fun updateTaskMarkChip() {
        if (!::buttonTaskMark.isInitialized) return
        buttonTaskMark.visibility = View.GONE
    }

    /** 对话状态行使用与设置页相同的 App 级地址来源，不声称实时连通。 */
    /**
     * 对话方选择器短标签：名字 · 所在位置（跨设备信息压缩进选择器，
     * 2026-11-22 定，与 iOS partnerLabel 同口径）——云端 Agent 记
     * 「云端」，本地模型记「本机」，设备 Agent 记设备显示名；名字
     * 里已带该位置时不重复加。未接入的 Agent 缀「（未接入）」。
     */
    private fun partnerSelectorLabel(agent: AgentRecord): String {
        val place = when (agent.kind) {
            AgentKind.CLOUD -> "云端"
            AgentKind.LOCAL_MODEL -> "本机"
            AgentKind.DEVICE -> agent.deviceId?.let { deviceDisplayName(it) }
                ?: if (agent.brainKind == BrainKind.AGENT_RUNTIME) "本机" else null
        }
        var label = agent.displayName
        if (place != null && !label.contains(place)) {
            label += " · $place"
        }
        val route = brainComponents?.let { resolveAgentRouteForDisplay(agent, it) }
        if (route is AgentChatRoute.NotRoutable) {
            label += "（未接入）"
        }
        return label
    }

    /**
     * 对话页顶部信息刷新（2026-11-22 双端统一）：原「当前设备 ·
     * 对话方 · 平台状态」状态横幅整行撤除（Codex/Claude 式极简，
     * 平台连接状态看控制页与设置）——对话方与跨设备位置看输入框
     * 里的选择器标签，项目看上方 chip。直连 Agent 开关（大脑/
     * Agent 边界，maintainer 2026-11-12：只在远程设备 Agent 对话
     * 里出现、状态看得见、点得到、按会话记）迁到项目 chip 下方
     * 的独立 chip，语义不变。
     */
    private fun updateChatRouteBanner() {
        if (!::chatViewModel.isInitialized) return
        val agent = chatViewModel.selectedAgent
        if (::buttonAgentSelect.isInitialized) {
            // N1（2026-12-15）：无 Agent 时与 iOS partnerLabel 同文案
            // 「本机大脑（不使用 Agent）」——当前就是本机大脑在答，
            // 不再写「选择对话方」像还没选；点按仍开选择器（接线不变）。
            buttonAgentSelect.text = if (agent == null) {
                "本机大脑（不使用 Agent） ⌄"
            } else {
                "${partnerSelectorLabel(agent)} ⌄"
            }
        }
        if (::buttonDirectMode.isInitialized) {
            // 统一对话：各类型 Agent 都可选同一/独立对话。
            buttonDirectMode.visibility = View.VISIBLE
            buttonDirectMode.text =
                if (chatViewModel.conversationContinuity() == ConversationContinuity.SAME)
                    "对话：同一" else "对话：独立"
        }
        if (::buttonModelSelect.isInitialized) {
            val choice = chatViewModel.acpModelChoice()
            if (agent == null || choice.models.isEmpty()) {
                buttonModelSelect.visibility = View.GONE
            } else {
                val shownId = choice.selectedModel ?: choice.currentModel
                val shown = choice.models.firstOrNull { it.modelId == shownId }?.name
                    ?: shownId ?: "默认"
                buttonModelSelect.visibility = View.VISIBLE
                buttonModelSelect.text = "模型：$shown ⌄"
            }
        }
        updateContextPill()
        refreshBrainCapsule()
    }

    /** 通用模型选择（ACP session/set_model，所有 ACP Agent 通用）。 */
    private fun showAcpModelPicker() {
        if (!::chatViewModel.isInitialized) return
        val agent = chatViewModel.selectedAgent ?: return
        val choice = chatViewModel.acpModelChoice(agent)
        if (choice.models.isEmpty()) {
            toast("暂无模型清单：先发一条消息，或在设备页重新发现")
            return
        }
        val labels = mutableListOf("默认模型")
        labels += choice.models.map { m ->
            val mark = when (m.modelId) {
                choice.selectedModel -> "（已选）"
                choice.currentModel -> "（当前）"
                else -> ""
            }
            "${m.name}$mark"
        }
        android.app.AlertDialog.Builder(this)
            .setTitle("${agent.displayName} · 选择模型")
            .setItems(labels.toTypedArray()) { _, which ->
                val modelId = if (which == 0) null else choice.models[which - 1].modelId
                if (chatViewModel.setAcpModel(modelId)) {
                    toast(if (modelId == null) "已切回默认模型"
                        else "模型已选：${choice.models[which - 1].name}，下一条消息生效")
                    updateChatRouteBanner()
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun refreshBrainCapsule() {
        if (!::brainCapsule.isInitialized) return
        brainCapsule.visibility = View.GONE
        screenChat.findViewById<TextView>(R.id.modelConnectionBanner)?.visibility = View.GONE
    }

    private fun brainDisplayName(): String = BrainDisplayName.load(brainNamePrefs)

    /** 大脑改名后同步各处：设置行值、默认会话标签、会话列表行名、状态行。 */
    private fun applyBrainDisplayName() {
        val name = brainDisplayName()
        if (::brainDisplayNameView.isInitialized) brainDisplayNameView.text = name
        if (::chatViewModel.isInitialized) {
            chatViewModel.setDefaultSessionLabel(BrainDisplayName.sessionLabel(name))
        }
        if (::sessionListController.isInitialized) {
            sessionListController.defaultSessionLabel = BrainDisplayName.sessionLabel(name)
        }
    }

    /** 设置页“大脑名称”编辑框（复用项目里的 AlertDialog 写法）。 */
    private fun showBrainNameDialog() {
        val input = EditText(this).apply {
            setText(brainDisplayName())
            setSingleLine(true)
            setTextSize(13f)
            setPadding(dp(12), dp(10), dp(12), dp(10))
            setBackgroundResource(R.drawable.bg_input)
            hint = "留空恢复默认（WhereverCode）"
        }
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), dp(8))
            addView(input)
        }
        AlertDialog.Builder(this)
            .setTitle("大脑名称")
            .setView(container)
            .setPositiveButton("保存") { _, _ ->
                BrainDisplayName.save(brainNamePrefs, input.text.toString())
                applyBrainDisplayName()
                refreshBrainStatus()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    /**
     * 大脑状态的次级入口：设置页大脑分节（screen_settings.xml 的
     * brainStatus，页首“大脑”分节）。WhereverCode C2-3-R4 起顶栏不再有大脑
     * pill：当前大脑（厂商/模型/已连接或未配置）只在这里显示，文案
     * 取自真实配置，绝不编造；行首用大脑显示名（默认 WhereverCode）。
     */
    private fun refreshBrainStatus() {
        // 大脑改名/切换后对话方选择器标签同步。
        if (::chatViewModel.isInitialized) updateChatRouteBanner()
        refreshWorkspaceSection()
        // 设置清理 2（2026-11-11，Claude 标准）：聊天输入框里的当前大脑
        // 胶囊与大脑状态同刷；未加载/未连接时显示“未连接”。跟 Agent 对话
        // 时胶囊隐藏（见 refreshBrainCapsule）。
        refreshBrainCapsule()
        val name = brainDisplayName()
        val components = brainComponents ?: run {
            brainStatus.text = "$name：加载中…"
            buttonSignInChatGpt.visibility = View.VISIBLE
            buttonSignOut.visibility = View.GONE
            return
        }
        val signedIn = components.authManager.isSignedIn()
        val currentBrainId = components.configStore.currentBrainId()
        // WhereverCode C3-C：状态行刷新时同步刷新大脑列表、SIWC 模型行与 CLI 行。
        refreshBrainList()
        // 模型页的已添加列表读独立模型存储、大脑列表读大脑存储
        //（差异 9 B3 起两边分家）：任一处增删改后两处一起刷新，
        // 各读各的存储，模型页永不拿大脑列表改标题充数。
        refreshModelList()
        refreshSiwcModelRow()
        refreshCliRow()
        updateSiwcSignInButtons()
        // API Key 大脑（DeepSeek / Grok / Claude）：同口径
        // 分支——已配置写“已连接”，未配置写去高级配置里填什么。
        val apiBrainLabel = when (currentBrainId) {
            BrainBootstrap.DEEPSEEK_BRAIN_ID -> "DeepSeek"
            BrainBootstrap.GROK_BRAIN_ID -> "Grok"
            BrainBootstrap.MUSE_BRAIN_ID -> "Muse 席位"
            BrainBootstrap.CLAUDE_BRAIN_ID -> "Claude"
            else -> null
        }
        if (apiBrainLabel != null && currentBrainId != null) {
            buttonSignInChatGpt.visibility = View.GONE
            buttonSignOut.visibility = View.GONE
            if (components.isBrainConfigured(currentBrainId)) {
                brainStatus.text = "$name：$apiBrainLabel API · 已连接"
            } else {
                brainStatus.text = "$name：$apiBrainLabel（未配置：请在下方高级配置里填写 API Key、Base URL 与模型）"
            }
            return
        }
        if (currentBrainId == BrainBootstrap.CLOUDFLARE_BRAIN_ID) {
            buttonSignInChatGpt.visibility = View.GONE
            buttonSignOut.visibility = View.GONE
            if (components.isBrainConfigured(currentBrainId)) {
                brainStatus.text = "$name：Cloudflare Workers AI · 已连接"
            } else {
                brainStatus.text = "$name：Cloudflare（未配置：请在下方高级配置里填写 Account ID、API Token 与模型）"
            }
            return
        }
        if (currentBrainId == BrainBootstrap.CLI_BRAIN_ID) {
            buttonSignInChatGpt.visibility = View.GONE
            buttonSignOut.visibility = View.GONE
            val cliConfig = components.configStore.getConfig(BrainBootstrap.CLI_BRAIN_ID)
            brainStatus.text = "$name：CLI 会员额度 · " +
                (cliConfig?.let { BrainLoginRows.cliStatusText(it) } ?: "未配置")
            return
        }
        // 设备码会员大脑（Qwen / Kimi / Grok 会员，2026-11-12）：
        // 状态行只说登录与模型两件事，不冒充已验证的推理。
        if (currentBrainId != null &&
            DeviceCodeConfigs.isDeviceCodeBrainId(currentBrainId)
        ) {
            buttonSignInChatGpt.visibility = View.GONE
            buttonSignOut.visibility = View.GONE
            val manager = components.deviceCodeManagers[currentBrainId]
            val config = components.configStore.getConfig(currentBrainId)
            val signedIn = manager?.isSignedIn() == true
            val model = config?.model?.takeIf { it.isNotBlank() }
            brainStatus.text = when {
                signedIn && model != null ->
                    "$name：${config?.label} · 已登录（模型 $model）"
                signedIn ->
                    "$name：${config?.label}（已登录，未填模型：请在列表“···”→“编辑模型…”里填）"
                else ->
                    "$name：${config?.label}（未登录：请在列表“···”→“登录…”里完成设备码登录）"
            }
            return
        }
        // Gemini（仅登录，2026-11-12）：登录也不能当大脑，状态行写明。
        if (currentBrainId == BrainBootstrap.GEMINI_BRAIN_ID) {
            buttonSignInChatGpt.visibility = View.GONE
            buttonSignOut.visibility = View.GONE
            brainStatus.text = "$name：Gemini（${BrainLoginRows.GEMINI_LOGIN_ONLY_NOTE}）"
            return
        }
        // 通用 MODEL_API 大脑已可设为全局大脑（maintainer 2026-11-11 决定
        // 放开切换）：状态行如实写“已连接”（与其它支持工具调用的大脑
        // 同口径，不写“接入中”，也不写“仅 Agent 对话可用”；工具调用
        // 尚未在真机上验证，见切换提示）。
        val currentConfig = currentBrainId?.let { components.configStore.getConfig(it) }
        if (currentConfig?.adapterId == BrainLoginRows.GENERIC_ADAPTER_ID) {
            buttonSignInChatGpt.visibility = View.GONE
            buttonSignOut.visibility = View.GONE
            brainStatus.text = if (currentBrainId != null && components.isBrainConfigured(currentBrainId)) {
                "$name：${currentConfig.label} · 已连接"
            } else {
                "$name：${currentConfig.label}（未配置：请在下方配置并保存）"
            }
            return
        }
        if (signedIn && currentBrainId == BrainBootstrap.SIWC_BRAIN_ID) {
            brainStatus.text = "$name：ChatGPT（Sign in with ChatGPT）· 已连接"
            buttonSignInChatGpt.visibility = View.GONE
            buttonSignOut.visibility = View.VISIBLE
        } else {
            brainStatus.text = "$name：未连接（登录 ChatGPT，或在设置配置 Cloudflare / DeepSeek / Grok / Muse 席位 / Claude）"
            buttonSignInChatGpt.visibility = View.VISIBLE
            buttonSignOut.visibility = View.GONE
        }
    }

    private fun brainShortLabel(): String = when (val id = brainComponents?.runtimeConfigStore?.currentBrainId()) {
        BrainBootstrap.DEEPSEEK_BRAIN_ID -> "DeepSeek"
        BrainBootstrap.GROK_BRAIN_ID -> "Grok"
        BrainBootstrap.MUSE_BRAIN_ID -> "Muse 席位"
        BrainBootstrap.CLAUDE_BRAIN_ID -> "Claude"
        BrainBootstrap.CLOUDFLARE_BRAIN_ID -> "Cloudflare"
        BrainBootstrap.SIWC_BRAIN_ID -> "ChatGPT"
        BrainBootstrap.CLI_BRAIN_ID -> "CLI 会员额度"
        null -> "未连接"
        // 通用大脑显示配置名（label），不贴 brainId（"model-api-zhipu"
        // 这种 id 不是给人看的；放开切换后通用大脑会进聊天胶囊）。
        else -> brainComponents?.runtimeConfigStore?.getConfig(id)?.label ?: id
    }

    private fun refreshCloudflareSection() {
        val components = brainComponents ?: return
        val config = components.configStore.getConfig(BrainBootstrap.CLOUDFLARE_BRAIN_ID)
        cfAccountId.setText(
            config?.extra?.get(CloudflareBrainAdapter.EXTRA_ACCOUNT_ID) ?: "",
        )
        cfModel.setText(
            config?.model?.takeIf { it.isNotBlank() }
                ?: CloudflareBrainAdapter.SUGGESTED_DEFAULT_MODEL,
        )
        cloudflareStatus.text = if (components.isBrainConfigured(BrainBootstrap.CLOUDFLARE_BRAIN_ID)) {
            "Cloudflare：已配置（模型 ${config?.model ?: ""}；Token 已存本机 Keystore）"
        } else {
            "Cloudflare：未配置（请填 Account ID、API Token 与模型，再点保存）"
        }
    }

    private fun saveCloudflare() {
        val components = brainComponents ?: run {
            note("大脑还在加载，请稍候再保存 Cloudflare 配置。")
            return
        }
        val accountId = cfAccountId.text.toString().trim()
        val token = cfApiToken.text.toString().trim()
        val model = cfModel.text.toString().trim()
        if (accountId.isEmpty() || model.isEmpty()) {
            note("Cloudflare 未保存：Account ID 与模型都不能为空。")
            return
        }
        val hasStoredToken = components.cloudflareCredentialStore.loadToken() != null
        if (token.isEmpty() && !hasStoredToken) {
            note("Cloudflare 未保存：请填写 API Token（只显示一次，保存在本机 Keystore）。")
            return
        }
        Thread {
            if (token.isNotEmpty()) components.cloudflareCredentialStore.saveToken(token)
            val current = components.configStore.getConfig(BrainBootstrap.CLOUDFLARE_BRAIN_ID)
                ?: BrainConfig(
                    brainId = BrainBootstrap.CLOUDFLARE_BRAIN_ID,
                    kind = BrainKind.MODEL_API,
                    adapterId = BrainBootstrap.CLOUDFLARE_BRAIN_ID,
                    label = "Cloudflare Workers AI",
                    baseUrl = CloudflareBrainAdapter.ACCOUNTS_BASE_URL,
                    model = model,
                    authRef = BrainBootstrap.CLOUDFLARE_AUTH_REF,
                    fallbackBrainIds = listOf(BrainBootstrap.SIWC_BRAIN_ID),
                )
            components.configStore.saveConfig(
                current.copy(
                    model = model,
                    extra = current.extra + (CloudflareBrainAdapter.EXTRA_ACCOUNT_ID to accountId),
                ),
            )
            components.configStore.setCurrentBrainId(BrainBootstrap.CLOUDFLARE_BRAIN_ID)
            runOnUiThread {
                cfApiToken.text.clear()
                refreshBrainStatus()
                refreshCloudflareSection()
                note("已保存 Cloudflare 配置并选用它（模型 $model）。现在发一句话即可。")
            }
        }.start()
    }

    private fun clearCloudflare() {
        val components = brainComponents ?: return
        Thread {
            runBlocking { components.cloudflareProvider.revoke() }
            if (components.configStore.currentBrainId() == BrainBootstrap.CLOUDFLARE_BRAIN_ID) {
                components.configStore.setCurrentBrainId(null)
            }
            runOnUiThread {
                refreshBrainStatus()
                refreshCloudflareSection()
                note(
                    "已清除本机的 Cloudflare Token，大脑回到未连接状态。" +
                        "如需彻底作废该 Token，请在 Cloudflare Dashboard → API Tokens 删除它。",
                )
            }
        }.start()
    }

    private fun refreshDeepSeekSection() {
        val components = brainComponents ?: return
        val config = components.configStore.getConfig(BrainBootstrap.DEEPSEEK_BRAIN_ID)
        dsBaseUrl.setText(
            config?.baseUrl?.takeIf { it.isNotBlank() } ?: DeepSeekBrainAdapter.DEFAULT_BASE_URL,
        )
        dsModel.setText(
            config?.model?.takeIf { it.isNotBlank() } ?: DeepSeekApiClient.SUGGESTED_MODELS.first(),
        )
        deepseekStatus.text = if (components.isBrainConfigured(BrainBootstrap.DEEPSEEK_BRAIN_ID)) {
            "DeepSeek：已配置（模型 ${config?.model ?: ""}；Key 已存本机 Keystore）"
        } else {
            "DeepSeek：未配置（填 Base URL、模型与 API Key，再点保存）"
        }
    }

    private fun saveDeepSeek() {
        val components = brainComponents ?: run {
            note("大脑还在加载，请稍候再保存 DeepSeek 配置。")
            return
        }
        val baseUrl = dsBaseUrl.text.toString().trim().trimEnd('/')
        val model = dsModel.text.toString().trim()
        val apiKey = dsApiKey.text.toString().trim()
        if (baseUrl.isEmpty() || model.isEmpty()) {
            note("DeepSeek 未保存：Base URL 与模型都不能为空。")
            return
        }
        if (!BrainConfigValidator.isAllowedBaseUrl(baseUrl)) {
            note("DeepSeek 未保存：Base URL 只允许 https（本地模型可用 http://127.0.0.1 或 http://localhost）。")
            return
        }
        val hasStoredKey = components.deepSeekCredentialStore.loadApiKey() != null
        if (apiKey.isEmpty() && !hasStoredKey) {
            note("DeepSeek 未保存：请填写 API Key（只存本机 Keystore）。")
            return
        }
        Thread {
            if (apiKey.isNotEmpty()) components.deepSeekCredentialStore.saveApiKey(apiKey)
            val current = components.configStore.getConfig(BrainBootstrap.DEEPSEEK_BRAIN_ID)
                ?: BrainConfig(
                    brainId = BrainBootstrap.DEEPSEEK_BRAIN_ID,
                    kind = BrainKind.MODEL_API,
                    adapterId = DeepSeekBrainAdapter.ADAPTER_ID,
                    label = "DeepSeek API",
                    baseUrl = baseUrl,
                    model = model,
                    authRef = BrainBootstrap.DEEPSEEK_AUTH_REF,
                    fallbackBrainIds = emptyList(),
                )
            components.configStore.saveConfig(
                current.copy(
                    kind = BrainKind.MODEL_API,
                    adapterId = DeepSeekBrainAdapter.ADAPTER_ID,
                    label = "DeepSeek API",
                    baseUrl = baseUrl,
                    model = model,
                    authRef = BrainBootstrap.DEEPSEEK_AUTH_REF,
                ),
            )
            components.configStore.setCurrentBrainId(BrainBootstrap.DEEPSEEK_BRAIN_ID)
            runOnUiThread {
                dsApiKey.text.clear()
                refreshBrainStatus()
                refreshDeepSeekSection()
                note("已保存 DeepSeek 配置并选用它（模型 $model）。现在发一句话即可。")
            }
        }.start()
    }

    private fun clearDeepSeek() {
        val components = brainComponents ?: return
        Thread {
            components.deepSeekCredentialStore.clearApiKey()
            if (components.configStore.currentBrainId() == BrainBootstrap.DEEPSEEK_BRAIN_ID) {
                components.configStore.setCurrentBrainId(null)
            }
            runOnUiThread {
                deepseekModels.text = "点“刷新模型列表”从账户读取可用模型。"
                refreshBrainStatus()
                refreshDeepSeekSection()
                note(
                    "已清除本机的 DeepSeek API Key，大脑回到未连接状态。" +
                        "如需彻底作废该 Key，请到 DeepSeek 控制台删除它。",
                )
            }
        }.start()
    }

    // ---- Grok API 设置节（2026-11-12，大脑登陆方式补全）：与 DeepSeek 节同形。 ----
    private fun refreshGrokSection() {
        val components = brainComponents ?: return
        val config = components.configStore.getConfig(BrainBootstrap.GROK_BRAIN_ID)
        grokBaseUrl.setText(
            config?.baseUrl?.takeIf { it.isNotBlank() } ?: GrokBrainAdapter.DEFAULT_BASE_URL,
        )
        grokModel.setText(
            config?.model?.takeIf { it.isNotBlank() } ?: GrokBrainAdapter.SUGGESTED_MODEL,
        )
        grokStatus.text = if (components.isBrainConfigured(BrainBootstrap.GROK_BRAIN_ID)) {
            "Grok：已配置（模型 ${config?.model ?: ""}；Key 已存本机 Keystore）"
        } else {
            "Grok：未配置（填 Base URL、模型与 API Key，再点保存）"
        }
    }

    private fun saveGrok() {
        val components = brainComponents ?: run {
            note("大脑还在加载，请稍候再保存 Grok 配置。")
            return
        }
        val baseUrl = grokBaseUrl.text.toString().trim().trimEnd('/')
        val model = grokModel.text.toString().trim()
        val apiKey = grokApiKey.text.toString().trim()
        if (baseUrl.isEmpty() || model.isEmpty()) {
            note("Grok 未保存：Base URL 与模型都不能为空。")
            return
        }
        if (!BrainConfigValidator.isAllowedBaseUrl(baseUrl)) {
            note("Grok 未保存：Base URL 只允许 https（本地模型可用 http://127.0.0.1 或 http://localhost）。")
            return
        }
        val hasStoredKey = components.grokCredentialStore.loadApiKey() != null
        if (apiKey.isEmpty() && !hasStoredKey) {
            note("Grok 未保存：请填写 API Key（只存本机 Keystore）。")
            return
        }
        Thread {
            if (apiKey.isNotEmpty()) components.grokCredentialStore.saveApiKey(apiKey)
            val current = components.configStore.getConfig(BrainBootstrap.GROK_BRAIN_ID)
                ?: BrainConfig(
                    brainId = BrainBootstrap.GROK_BRAIN_ID,
                    kind = BrainKind.MODEL_API,
                    adapterId = GrokBrainAdapter.ADAPTER_ID,
                    label = "Grok",
                    baseUrl = baseUrl,
                    model = model,
                    authRef = BrainBootstrap.GROK_AUTH_REF,
                    fallbackBrainIds = emptyList(),
                )
            components.configStore.saveConfig(
                current.copy(
                    kind = BrainKind.MODEL_API,
                    adapterId = GrokBrainAdapter.ADAPTER_ID,
                    label = "Grok",
                    baseUrl = baseUrl,
                    model = model,
                    authRef = BrainBootstrap.GROK_AUTH_REF,
                ),
            )
            components.configStore.setCurrentBrainId(BrainBootstrap.GROK_BRAIN_ID)
            runOnUiThread {
                grokApiKey.text.clear()
                refreshBrainStatus()
                refreshGrokSection()
                note("已保存 Grok 配置并选用它（模型 $model）。现在发一句话即可。")
            }
        }.start()
    }

    private fun clearGrok() {
        val components = brainComponents ?: return
        Thread {
            components.grokCredentialStore.clearApiKey()
            if (components.configStore.currentBrainId() == BrainBootstrap.GROK_BRAIN_ID) {
                components.configStore.setCurrentBrainId(null)
            }
            runOnUiThread {
                grokModels.text = "点“刷新模型列表”从账户读取可用模型。"
                refreshBrainStatus()
                refreshGrokSection()
                note(
                    "已清除本机的 Grok API Key，大脑回到未连接状态。" +
                        "如需彻底作废该 Key，请到 xAI 控制台删除它。",
                )
            }
        }.start()
    }

    // ---- Muse 席位设置：复用平台连接、凭证与当前频道。 ----
    private fun refreshMuseSection() {
        val components = brainComponents ?: return
        val config = components.configStore.getConfig(BrainBootstrap.MUSE_BRAIN_ID)
        museModel.setText(config?.model.orEmpty())
        museStatus.text = if (components.isBrainConfigured(BrainBootstrap.MUSE_BRAIN_ID)) {
            "Muse 席位：已配置（Agent ID ${config?.model.orEmpty()}；使用当前平台连接与频道）"
        } else {
            "Muse 席位：未配置（填写席位 Agent ID；平台地址、凭证和频道沿用平台连接设置）"
        }
        museModels.text = "推理会以结构化 mentions 派发到选定频道，并等待该席位回复；工具仍由本机 BrainEngine 执行。"
    }

    private fun saveMuse() {
        val components = brainComponents ?: run {
            note("大脑还在加载，请稍候再保存 Muse 席位。")
            return
        }
        val seatId = museModel.text.toString().trim()
        if (seatId.isEmpty()) {
            note("Muse 席位未保存：请填写席位 Agent ID。")
            return
        }
        if (BrainConfigValidator.looksLikeSecretValue(seatId)) {
            note("Muse 席位未保存：该值看起来像密钥；请只填写平台 Agent ID。")
            return
        }
        Thread {
            val current = components.configStore.getConfig(BrainBootstrap.MUSE_BRAIN_ID)
                ?: BrainBootstrap.seedConfigFor(BrainBootstrap.MUSE_BRAIN_ID)!!
            components.configStore.saveConfig(
                current.copy(
                    kind = BrainKind.PLATFORM_AGENT,
                    adapterId = MuseSeatBrainAdapter.ADAPTER_ID,
                    label = "Muse 席位",
                    baseUrl = null,
                    model = seatId,
                    authRef = null,
                ),
            )
            components.configStore.setCurrentBrainId(BrainBootstrap.MUSE_BRAIN_ID)
            runOnUiThread {
                refreshBrainStatus()
                refreshMuseSection()
                note("已保存并选用 Muse 席位（Agent ID $seatId）；请求将发往当前平台频道。")
            }
        }.start()
    }

    private fun clearMuse() {
        val components = brainComponents ?: return
        Thread {
            val config = components.configStore.getConfig(BrainBootstrap.MUSE_BRAIN_ID)
                ?: BrainBootstrap.seedConfigFor(BrainBootstrap.MUSE_BRAIN_ID)!!
            components.configStore.saveConfig(config.copy(model = ""))
            if (components.configStore.currentBrainId() == BrainBootstrap.MUSE_BRAIN_ID) {
                components.configStore.setCurrentBrainId(null)
            }
            runOnUiThread {
                museModel.text.clear()
                refreshBrainStatus()
                refreshMuseSection()
                note("已清除 Muse 席位 Agent ID；平台凭证和频道设置未更改。")
            }
        }.start()
    }

    // ---- Claude API 设置节（2026-11-12，大脑登陆方式补全）：与 DeepSeek 节同形。 ----
    private fun refreshClaudeSection() {
        val components = brainComponents ?: return
        val config = components.configStore.getConfig(BrainBootstrap.CLAUDE_BRAIN_ID)
        claudeBaseUrl.setText(
            config?.baseUrl?.takeIf { it.isNotBlank() } ?: ClaudeBrainAdapter.DEFAULT_BASE_URL,
        )
        claudeModel.setText(
            config?.model?.takeIf { it.isNotBlank() } ?: ClaudeBrainAdapter.SUGGESTED_MODEL,
        )
        claudeStatus.text = if (components.isBrainConfigured(BrainBootstrap.CLAUDE_BRAIN_ID)) {
            "Claude：已配置（模型 ${config?.model ?: ""}；Key 已存本机 Keystore）"
        } else {
            "Claude：未配置（填 Base URL、模型与 API Key，再点保存）"
        }
    }

    private fun saveClaude() {
        val components = brainComponents ?: run {
            note("大脑还在加载，请稍候再保存 Claude 配置。")
            return
        }
        val baseUrl = claudeBaseUrl.text.toString().trim().trimEnd('/')
        val model = claudeModel.text.toString().trim()
        val apiKey = claudeApiKey.text.toString().trim()
        if (baseUrl.isEmpty() || model.isEmpty()) {
            note("Claude 未保存：Base URL 与模型都不能为空。")
            return
        }
        if (!BrainConfigValidator.isAllowedBaseUrl(baseUrl)) {
            note("Claude 未保存：Base URL 只允许 https（本地模型可用 http://127.0.0.1 或 http://localhost）。")
            return
        }
        val hasStoredKey = components.claudeCredentialStore.loadApiKey() != null
        if (apiKey.isEmpty() && !hasStoredKey) {
            note("Claude 未保存：请填写 API Key（只存本机 Keystore）。")
            return
        }
        Thread {
            if (apiKey.isNotEmpty()) components.claudeCredentialStore.saveApiKey(apiKey)
            val current = components.configStore.getConfig(BrainBootstrap.CLAUDE_BRAIN_ID)
                ?: BrainConfig(
                    brainId = BrainBootstrap.CLAUDE_BRAIN_ID,
                    kind = BrainKind.MODEL_API,
                    adapterId = ClaudeBrainAdapter.ADAPTER_ID,
                    label = "Claude API",
                    baseUrl = baseUrl,
                    model = model,
                    authRef = BrainBootstrap.CLAUDE_AUTH_REF,
                    fallbackBrainIds = emptyList(),
                )
            components.configStore.saveConfig(
                current.copy(
                    kind = BrainKind.MODEL_API,
                    adapterId = ClaudeBrainAdapter.ADAPTER_ID,
                    label = "Claude API",
                    baseUrl = baseUrl,
                    model = model,
                    authRef = BrainBootstrap.CLAUDE_AUTH_REF,
                ),
            )
            components.configStore.setCurrentBrainId(BrainBootstrap.CLAUDE_BRAIN_ID)
            runOnUiThread {
                claudeApiKey.text.clear()
                refreshBrainStatus()
                refreshClaudeSection()
                note("已保存 Claude 配置并选用它（模型 $model）。现在发一句话即可。")
            }
        }.start()
    }

    private fun clearClaude() {
        val components = brainComponents ?: return
        Thread {
            components.claudeCredentialStore.clearApiKey()
            if (components.configStore.currentBrainId() == BrainBootstrap.CLAUDE_BRAIN_ID) {
                components.configStore.setCurrentBrainId(null)
            }
            runOnUiThread {
                claudeModels.text = "点“刷新模型列表”从账户读取可用模型。"
                refreshBrainStatus()
                refreshClaudeSection()
                note(
                    "已清除本机的 Claude API Key，大脑回到未连接状态。" +
                        "如需彻底作废该 Key，请到 Anthropic 控制台删除它。",
                )
            }
        }.start()
    }

    /**
     * git 家授权（2026-11-11）：设置页每站一行的授权状态。
     * 状态只显示“已配/未配”，绝不显示 token 值；token 只存本机 Keystore。
     */
    private fun refreshGitHostAuthRows() {
        gitHostAuthRows.forEach { row ->
            row.statusView.text = try {
                if (gitHostCredentialStore.hasToken(row.host)) {
                    "${row.host.displayName} 授权：已配（只存本机 Keystore，不显示 token）"
                } else {
                    "${row.host.displayName} 授权：未配（填 token 后才能读/写 ${row.host.displayName} 家的项目）"
                }
            } catch (e: Exception) {
                // 本机 Keystore 不可用时（例如 Robolectric 单测环境没有
                // AndroidKeyStore，BrainKeyStore 构造即抛 KeyStoreException）
                // 不能让设置页初始化炸掉整个 Activity；状态如实显示
                // 无法读取，不谎报“未配”。
                "${row.host.displayName} 授权：无法读取（本机 Keystore 不可用）"
            }
        }
    }

    private fun saveGitHostToken(row: GitHostAuthRow) {
        val token = row.tokenInput.text.toString().trim()
        if (token.isBlank()) {
            note("${row.host.displayName} 授权未保存：请粘贴你的 ${row.host.displayName} 授权（token）。")
            return
        }
        try {
            gitHostCredentialStore.saveToken(row.host, token)
        } catch (e: Exception) {
            note("保存 ${row.host.displayName} 授权失败：${e.message}")
            return
        }
        row.tokenInput.text.clear()
        refreshGitHostAuthRows()
        note("${row.host.displayName} 授权已保存到本机 Keystore。")
    }

    private fun clearGitHostToken(row: GitHostAuthRow) {
        try {
            gitHostCredentialStore.clearToken(row.host)
        } catch (e: Exception) {
            note("清除 ${row.host.displayName} 授权失败：${e.message}")
            return
        }
        row.tokenInput.text.clear()
        refreshGitHostAuthRows()
        note("已清除本机的 ${row.host.displayName} 授权。如需彻底作废该 token，请到 ${row.host.displayName} 网页删除它。")
    }

    private fun refreshDeepSeekModels() {
        val components = brainComponents ?: run {
            note("大脑还在加载，请稍候再刷新 DeepSeek 模型。")
            return
        }
        val baseUrl = dsBaseUrl.text.toString().trim().trimEnd('/')
        val typedKey = dsApiKey.text.toString().trim()
        if (baseUrl.isEmpty()) {
            note("请先填写 DeepSeek Base URL。")
            return
        }
        if (!BrainConfigValidator.isAllowedBaseUrl(baseUrl)) {
            note("Base URL 只允许 https（本地模型可用 http://127.0.0.1 或 http://localhost）。")
            return
        }
        if (typedKey.isEmpty() && components.deepSeekCredentialStore.loadApiKey() == null) {
            note("请先填写 DeepSeek API Key，再刷新模型列表。")
            return
        }
        deepseekModels.text = "正在读取 DeepSeek 模型列表…"
        Thread {
            if (typedKey.isNotEmpty()) components.deepSeekCredentialStore.saveApiKey(typedKey)
            val current = components.configStore.getConfig(BrainBootstrap.DEEPSEEK_BRAIN_ID)
                ?: BrainConfig(
                    brainId = BrainBootstrap.DEEPSEEK_BRAIN_ID,
                    kind = BrainKind.MODEL_API,
                    adapterId = DeepSeekBrainAdapter.ADAPTER_ID,
                    label = "DeepSeek API",
                    baseUrl = baseUrl,
                    model = DeepSeekApiClient.SUGGESTED_MODELS.first(),
                    authRef = BrainBootstrap.DEEPSEEK_AUTH_REF,
                    fallbackBrainIds = emptyList(),
                )
            components.configStore.saveConfig(current.copy(baseUrl = baseUrl))
            val result = runBlocking { components.deepSeekAdapter.listModels() }
            runOnUiThread {
                if (typedKey.isNotEmpty()) dsApiKey.text.clear()
                result.onSuccess { models ->
                    deepseekModels.text = if (models.isEmpty()) {
                        "账户没有返回任何模型；可手动填写模型 ID。"
                    } else {
                        "可用模型：" + models.joinToString("、") { it.id }
                    }
                    if (models.isNotEmpty() && dsModel.text.isBlank()) {
                        dsModel.setText(models.first().id)
                    }
                    note("已从你的 DeepSeek 账户读取 ${models.size} 个模型。选好后点“保存并选用”。")
                }.onFailure { e ->
                    deepseekModels.text = "读取模型列表失败：${e.message}"
                    note("读取 DeepSeek 模型列表失败：${e.message}")
                }
                refreshDeepSeekSection()
            }
        }.start()
    }

    /** 刷新 Grok 模型列表（2026-11-12）：与 refreshDeepSeekModels 同形。 */
    private fun refreshGrokModels() {
        val components = brainComponents ?: run {
            note("大脑还在加载，请稍候再刷新 Grok 模型。")
            return
        }
        val baseUrl = grokBaseUrl.text.toString().trim().trimEnd('/')
        val typedKey = grokApiKey.text.toString().trim()
        if (baseUrl.isEmpty()) {
            note("请先填写 Grok Base URL。")
            return
        }
        if (!BrainConfigValidator.isAllowedBaseUrl(baseUrl)) {
            note("Base URL 只允许 https（本地模型可用 http://127.0.0.1 或 http://localhost）。")
            return
        }
        if (typedKey.isEmpty() && components.grokCredentialStore.loadApiKey() == null) {
            note("请先填写 Grok API Key，再刷新模型列表。")
            return
        }
        grokModels.text = "正在读取 Grok 模型列表…"
        Thread {
            if (typedKey.isNotEmpty()) components.grokCredentialStore.saveApiKey(typedKey)
            val current = components.configStore.getConfig(BrainBootstrap.GROK_BRAIN_ID)
                ?: BrainConfig(
                    brainId = BrainBootstrap.GROK_BRAIN_ID,
                    kind = BrainKind.MODEL_API,
                    adapterId = GrokBrainAdapter.ADAPTER_ID,
                    label = "Grok",
                    baseUrl = baseUrl,
                    model = GrokBrainAdapter.SUGGESTED_MODEL,
                    authRef = BrainBootstrap.GROK_AUTH_REF,
                    fallbackBrainIds = emptyList(),
                )
            components.configStore.saveConfig(current.copy(baseUrl = baseUrl))
            val result = runBlocking { components.grokAdapter.listModels() }
            runOnUiThread {
                if (typedKey.isNotEmpty()) grokApiKey.text.clear()
                result.onSuccess { models ->
                    grokModels.text = if (models.isEmpty()) {
                        "账户没有返回任何模型；可手动填写模型 ID。"
                    } else {
                        "可用模型：" + models.joinToString("、") { it.id }
                    }
                    if (models.isNotEmpty() && grokModel.text.isBlank()) {
                        grokModel.setText(models.first().id)
                    }
                    note("已从你的 Grok 账户读取 ${models.size} 个模型。选好后点“保存并选用”。")
                }.onFailure { e ->
                    grokModels.text = "读取模型列表失败：${e.message}"
                    note("读取 Grok 模型列表失败：${e.message}")
                }
                refreshGrokSection()
            }
        }.start()
    }

    /** 检查 Muse 席位所复用的平台连接及当前频道是否可访问。 */
    private fun refreshMuseModels() {
        val components = brainComponents ?: run {
            note("大脑还在加载，请稍候再检查平台连接。")
            return
        }
        museModels.text = "正在检查当前平台频道…"
        Thread {
            val result = runBlocking { components.museAdapter.validateCredentials() }
            runOnUiThread {
                result.onSuccess {
                    museModels.text = "平台频道连接正常；保存席位 Agent ID 后即可使用。"
                    note("Muse 席位的平台频道连接检查通过。")
                }.onFailure { e ->
                    museModels.text = "平台频道检查失败：${e.message}"
                    note("Muse 席位连接检查失败：${e.message}")
                }
                refreshMuseSection()
            }
        }.start()
    }

    /** 刷新 Claude 模型列表（2026-11-12）：与 refreshDeepSeekModels 同形。 */
    private fun refreshClaudeModels() {
        val components = brainComponents ?: run {
            note("大脑还在加载，请稍候再刷新 Claude 模型。")
            return
        }
        val baseUrl = claudeBaseUrl.text.toString().trim().trimEnd('/')
        val typedKey = claudeApiKey.text.toString().trim()
        if (baseUrl.isEmpty()) {
            note("请先填写 Claude Base URL。")
            return
        }
        if (!BrainConfigValidator.isAllowedBaseUrl(baseUrl)) {
            note("Base URL 只允许 https（本地模型可用 http://127.0.0.1 或 http://localhost）。")
            return
        }
        if (typedKey.isEmpty() && components.claudeCredentialStore.loadApiKey() == null) {
            note("请先填写 Claude API Key，再刷新模型列表。")
            return
        }
        claudeModels.text = "正在读取 Claude 模型列表…"
        Thread {
            if (typedKey.isNotEmpty()) components.claudeCredentialStore.saveApiKey(typedKey)
            val current = components.configStore.getConfig(BrainBootstrap.CLAUDE_BRAIN_ID)
                ?: BrainConfig(
                    brainId = BrainBootstrap.CLAUDE_BRAIN_ID,
                    kind = BrainKind.MODEL_API,
                    adapterId = ClaudeBrainAdapter.ADAPTER_ID,
                    label = "Claude API",
                    baseUrl = baseUrl,
                    model = ClaudeBrainAdapter.SUGGESTED_MODEL,
                    authRef = BrainBootstrap.CLAUDE_AUTH_REF,
                    fallbackBrainIds = emptyList(),
                )
            components.configStore.saveConfig(current.copy(baseUrl = baseUrl))
            val result = runBlocking { components.claudeAdapter.listModels() }
            runOnUiThread {
                if (typedKey.isNotEmpty()) claudeApiKey.text.clear()
                result.onSuccess { models ->
                    claudeModels.text = if (models.isEmpty()) {
                        "账户没有返回任何模型；可手动填写模型 ID。"
                    } else {
                        "可用模型：" + models.joinToString("、") { it.id }
                    }
                    if (models.isNotEmpty() && claudeModel.text.isBlank()) {
                        claudeModel.setText(models.first().id)
                    }
                    note("已从你的 Claude 账户读取 ${models.size} 个模型。选好后点“保存并选用”。")
                }.onFailure { e ->
                    claudeModels.text = "读取模型列表失败：${e.message}"
                    note("读取 Claude 模型列表失败：${e.message}")
                }
                refreshClaudeSection()
            }
        }.start()
    }

    /**
     * WhereverCode C3-C：ChatGPT 登录（SIWC）。[newProfile] 为 true 时注册新账号
     * （`beginSignIn(newProfile = true)`，不用已存的 client id 与登录
     * 提示）；登录等待中显示“取消登录”，点按调 `cancelSignIn()` 停
     * 回调服务器——关掉 Custom Tab 不用再等满 10 分钟超时。
     * 登录中不要退出设置页（见 [BrainLoginRows.SIWC_SIGNING_IN_NOTE]）。
     */
    private fun signInWithChatGpt(newProfile: Boolean = false) {
        val components = brainComponents ?: run {
            note("大脑还在加载，请稍候再点登录。")
            return
        }
        buttonSignInChatGpt.isEnabled = false
        siwcSigningIn = true
        siwcSignInCancelled = false
        updateSiwcSignInButtons()
        brainStatus.text = "${brainDisplayName()}：正在打开 ChatGPT 登录…"
        Thread {
            try {
                val request = runBlocking { components.authManager.beginSignIn(newProfile) }
                runOnUiThread {
                    CustomTabsIntent.Builder().build()
                        .launchUrl(this, Uri.parse(request.authorizationUrl))
                    note(BrainLoginRows.SIWC_SIGNING_IN_NOTE)
                }
                val result = runBlocking { components.authManager.completeSignIn(request) }
                components.configStore.setCurrentBrainId(BrainBootstrap.SIWC_BRAIN_ID)
                runOnUiThread {
                    siwcSigningIn = false
                    buttonSignInChatGpt.isEnabled = true
                    refreshBrainStatus()
                    val scopes = if (result.sharingEnabled) "套餐用量已授权" else "仅身份登录（未获套餐用量授权）"
                    note("已登录 ChatGPT：$scopes。现在发一句话即可。")
                }
            } catch (e: Exception) {
                runOnUiThread {
                    siwcSigningIn = false
                    buttonSignInChatGpt.isEnabled = true
                    refreshBrainStatus()
                    if (siwcSignInCancelled) {
                        note("已取消 ChatGPT 登录。")
                    } else {
                        note("ChatGPT 登录未完成（${e.message}）。可以重试，或继续用设备 Agent。")
                    }
                }
            }
        }.start()
    }

    /**
     * WhereverCode C3-C：SIWC“切换账号”。换号顺序（审计建议“新注册成功后再忘
     * 旧注册”，但 `forgetSavedRegistration()` 会清掉本地 token——成
     * 功后调它会把新登录一起清掉，所以不能按字面顺序跑）：本流程先
     * 弹确认，用户确认后先忘旧注册、再以 newProfile=true 打开新账号
     * 登录；新登录失败/取消时旧登录已清，需重新登录——确认框里写明。
     * 新登录成功后新 token 覆盖旧 token，旧注册即被取代，无需再忘。
     */
    private fun switchChatGptAccount() {
        val components = brainComponents ?: run {
            note("大脑还在加载，请稍候再切换账号。")
            return
        }
        AlertDialog.Builder(this)
            .setTitle("切换 ChatGPT 账号")
            .setMessage(
                "切换账号会先清除本机已保存的 ChatGPT 登录，再打开新账号登录；" +
                    "如果中途取消，需要重新登录。确定切换吗？",
            )
            .setPositiveButton("确定切换") { _, _ ->
                components.authManager.forgetSavedRegistration()
                if (components.configStore.currentBrainId() == BrainBootstrap.SIWC_BRAIN_ID) {
                    components.configStore.setCurrentBrainId(null)
                }
                refreshBrainStatus()
                signInWithChatGpt(newProfile = true)
            }
            .setNegativeButton("取消", null)
            .show()
    }

    /** WhereverCode C3-C：登录等待中的“取消登录”——停回调服务器，不用等超时。 */
    private fun cancelChatGptSignIn() {
        val components = brainComponents ?: return
        siwcSignInCancelled = true
        components.authManager.cancelSignIn()
        note("正在取消 ChatGPT 登录…")
    }

    /**
     * WhereverCode C3-C：换号/取消两个按钮的显隐。切换账号只在已登录且不在
     * 登录等待中时显示；取消登录只在登录等待中显示。
     */
    private fun updateSiwcSignInButtons() {
        if (!::buttonCancelSignIn.isInitialized) return
        val signedIn = brainComponents?.authManager?.isSignedIn() == true
        buttonCancelSignIn.visibility = if (siwcSigningIn) View.VISIBLE else View.GONE
        buttonSwitchChatGptAccount.visibility =
            if (signedIn && !siwcSigningIn) View.VISIBLE else View.GONE
    }

    private fun signOut() {
        val components = brainComponents ?: return
        buttonSignOut.isEnabled = false
        brainStatus.text = "${brainDisplayName()}：正在退出…"
        Thread {
            try {
                runBlocking { components.authManager.revoke() }
            } catch (_: Exception) {
                runBlocking { components.authManager.signOut() }
            }
            components.configStore.setCurrentBrainId(null)
            runOnUiThread {
                buttonSignOut.isEnabled = true
                refreshBrainStatus()
                note("已退出 ChatGPT，大脑回到未连接状态。")
            }
        }.start()
    }

    // ------------------------------------------------------------------
    // 会员大脑设备码登录（2026-11-12，Qwen / Kimi / Grok 会员）：
    // RFC 8628 设备码流——App 要码、用户在浏览器里输码授权、App
    // 按 interval 轮询换 token。登录中不要退出设置页，可取消。
    // 全程不用真实账号测试：测试用 fake transport（见
    // DeviceCodeEngineTest / DeviceCodeManagerTest），真机验证等
    // maintainer 自己用自己的账号走通一次 Qwen + Kimi 再算交付。
    // ------------------------------------------------------------------

    /** 从大脑行的“···”→“登录…”启动设备码登录。 */
    private fun startDeviceCodeLogin(brainId: String) {
        val components = brainComponents ?: run {
            note("大脑还在加载，请稍候再点登录。")
            return
        }
        val deviceConfig = DeviceCodeConfigs.byId(brainId) ?: run {
            note("该大脑不支持设备码登录。")
            return
        }
        val manager = components.deviceCodeManagers[brainId] ?: run {
            note("大脑还在加载，请稍候再点登录。")
            return
        }
        deviceCodeLoginCancelled = false
        brainStatus.text = "${brainDisplayName()}：正在向${deviceConfig.displayName}要设备码…"
        Thread {
            try {
                val attempt = runBlocking { manager.beginLogin() }
                runOnUiThread {
                    showDeviceCodeDialog(deviceConfig, attempt)
                    note(BrainLoginRows.DEVICE_CODE_SIGNING_IN_NOTE)
                }
                runBlocking {
                    manager.awaitAuthorization(attempt) { deviceCodeLoginCancelled }
                }
                runOnUiThread {
                    refreshBrainStatus()
                    refreshBrainList()
                    val modelHint =
                        if (components.configStore.getConfig(brainId)?.model.isNullOrBlank()) {
                            "再在“···”→“编辑模型…”里填好模型，即可设为当前大脑。"
                        } else {
                            "现在发一句话即可。"
                        }
                    note("已登录${deviceConfig.displayName}。$modelHint")
                }
            } catch (e: Exception) {
                runOnUiThread {
                    refreshBrainStatus()
                    if (deviceCodeLoginCancelled) {
                        note("已取消${deviceConfig.displayName}登录。")
                    } else {
                        note("${deviceConfig.displayName}登录未完成（${e.message}）。可以重试，或继续用设备 Agent。")
                    }
                }
            }
        }.start()
    }

    /** 设备码弹框：验证码 + 验证地址 + 合规/风险行 + 打开浏览器 / 取消。 */
    private fun showDeviceCodeDialog(
        deviceConfig: wherevercode.agent.brain.devicecode.DeviceCodeConfig,
        attempt: wherevercode.agent.brain.devicecode.DeviceCodeLoginAttempt,
    ) {
        AlertDialog.Builder(this)
            .setTitle(BrainLoginRows.DEVICE_CODE_LOGIN_DIALOG_TITLE)
            .setMessage(
                BrainLoginRows.deviceCodeLoginDialogText(
                    displayName = deviceConfig.displayName,
                    verificationUriComplete = attempt.response.verificationUriComplete,
                    userCode = attempt.response.userCode,
                    complianceNote = deviceConfig.complianceNote,
                    experimentalNote = deviceConfig.experimentalNote,
                ),
            )
            .setPositiveButton("打开浏览器") { _, _ ->
                CustomTabsIntent.Builder().build()
                    .launchUrl(this, Uri.parse(attempt.response.verificationUriComplete))
            }
            .setNegativeButton("取消登录") { _, _ ->
                deviceCodeLoginCancelled = true
            }
            .setOnCancelListener { deviceCodeLoginCancelled = true }
            .show()
    }

    /** 设备码大脑“退出登录”：只清本机 token（无厂商吊销端点可调，见 DeviceCodeManager.signOut）。 */
    private fun signOutDeviceCode(config: BrainConfig) {
        val components = brainComponents ?: run {
            note("大脑还在加载，请稍候再退出。")
            return
        }
        val manager = components.deviceCodeManagers[config.brainId] ?: run {
            note("大脑还在加载，请稍候再退出。")
            return
        }
        manager.signOut()
        if (components.configStore.currentBrainId() == config.brainId) {
            components.configStore.setCurrentBrainId(null)
        }
        refreshBrainStatus()
        note("已退出${config.label}：本机 token 已清。厂商侧的授权如需吊销，请去厂商账号页操作。")
    }

    /** 设备码大脑“编辑模型…”：只改模型名（厂商模型目录里的名字，不写死）。 */
    private fun editDeviceCodeModel(config: BrainConfig) {
        val components = brainComponents ?: run {
            note("大脑还在加载，请稍候再改模型。")
            return
        }
        val input = EditText(this).apply {
            setText(config.model)
            hint = BrainLoginRows.DEVICE_CODE_MODEL_EDIT_HINT
        }
        AlertDialog.Builder(this)
            .setTitle("编辑模型（${config.label}）")
            .setMessage(BrainLoginRows.DEVICE_CODE_MODEL_EDIT_HINT)
            .setView(input)
            .setPositiveButton("保存") { _, _ ->
                val model = input.text.toString().trim()
                val updated = config.copy(model = model)
                components.configStore.saveConfig(updated)
                BrainAdapterRegistry.registerConfig(updated)
                refreshBrainStatus()
                note(if (model.isBlank()) "模型已清空：填好模型后才能设为当前大脑。" else "模型已保存为 $model。")
            }
            .setNegativeButton("取消", null)
            .show()
    }

    // ------------------------------------------------------------------
    // WhereverCode C3-C：设置页大脑多模式登陆（统一列表 / SIWC 模型选择 /
    // 通用 MODEL_API 表单 / CLI 行）。切换只在设置页做；聊天页保持
    // 只读大脑标签（ChatViewModel.brainLabel），不加模型切换器。
    // ------------------------------------------------------------------

    /** 统一大脑列表：行由 [BrainLoginRows.buildRows] 生成，状态取真实值。 */
    private fun refreshBrainList() {
        if (!::brainListContainer.isInitialized) return
        val components = brainComponents ?: return
        val rows = BrainLoginRows.buildRows(
            configs = components.configStore.listConfigs(),
            currentBrainId = components.configStore.currentBrainId(),
            isConfigured = { id -> components.isBrainConfigured(id) },
            siwcSignedIn = components.authManager.isSignedIn(),
        )
        brainListContainer.removeAllViews()
        for (row in rows) brainListContainer.addView(buildBrainListRow(row))
        // 可见的添加入口（2026-11-11，maintainer：大脑增删改添要看得见）：
        // 列表末尾“＋ 添加大脑…”，点即进下方通用大脑添加表单（新增模式）。
        brainListContainer.addView(
            UiKit.text(this, "＋ 添加大脑…", 13f, R.color.text_primary, bold = true).apply {
                setPadding(dp(14), dp(12), dp(14), dp(12))
                setBackgroundResource(R.drawable.bg_card)
                setOnClickListener { addGenericBrain() }
            },
        )
        // 已删除的一线大脑（2026-11-12，完全删除的另一半）：墓碑里且
        // 无配置的脑在列表末尾以“＋ 重新添加 <名>”出现，点即清墓碑、
        // 写回种子配置（Key / token 已删干净，须在对应配置节里重填
        // 自己的 Key 或重新登录）。通用大脑删了就是删了（本来就是
        // 用户自己建的），重新添加走上面的“＋ 添加大脑…”表单，不在
        // 这里单列。
        val deletedIds = components.configStore.deletedBrainIds()
            .filter { id ->
                BrainBootstrap.seedConfigFor(id) != null &&
                    components.configStore.getConfig(id) == null
            }.sorted()
        for (id in deletedIds) {
            val seed = BrainBootstrap.seedConfigFor(id) ?: continue
            brainListContainer.addView(
                UiKit.text(this, "＋ 重新添加 ${seed.label}", 13f, R.color.text_primary, bold = true).apply {
                    setPadding(dp(14), dp(12), dp(14), dp(12))
                    setBackgroundResource(R.drawable.bg_card)
                    setOnClickListener { restoreBrain(id) }
                },
            )
        }
        // 端侧小模型路由 v1（可选，默认关闭）：大脑列表末尾一行设置入口，
        // 不进“···”管理——maintainer 2026-11-11：管理动作必须有可见入口。
        brainListContainer.addView(buildTriageSettingsRow(components))
    }

    /**
     * 分流小模型设置行（端侧小模型路由 v1）：大脑列表末尾的可见入口，
     * 与大脑行同一卡片样式。状态只说已开启 / 已关闭 + 用的是哪个大脑
     * （名与模型来自配置，不编造）；关闭时文案引导用免费档小模型
     * （见 [TriageRouter.FREE_TIER_HINTS] 的完整清单）。
     * 点开列已配置的通用大脑 + “关闭分流”；只用 setTitle + setItems，
     * 不加 setMessage（AlertDialog 不能同时用 setMessage + setItems，
     * 2026-11-11 弹框空 bug 的教训）。
     */
    private fun buildTriageSettingsRow(components: BrainBootstrap.BrainComponents): View {
        val settings = SharedPreferencesRouterSettings(this)
        val container = UiKit.horizontal(this).apply {
            setPadding(dp(12), dp(10), dp(12), dp(10))
            setBackgroundResource(R.drawable.bg_card)
            isClickable = true
            isFocusable = true
        }
        val textCol = UiKit.vertical(this).apply {
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        textCol.addView(UiKit.text(this, "分流小模型（可选）", 12f, R.color.text_primary, bold = true))
        val statusText = if (settings.triageEnabled) {
            val label = settings.triageBrainId?.let { components.configStore.getConfig(it) }
                ?.let { config ->
                    val name = config.label.takeIf { it.isNotBlank() } ?: config.brainId
                    val model = config.model.takeIf { it.isNotBlank() }
                    if (model != null) "$name · $model" else name
                } ?: settings.triageBrainId ?: "未知"
            "已开启 · $label（只给模式建议，不改派单）"
        } else {
            "已关闭 · 建议用免费档小模型（如 GLM-4.7-Flash）"
        }
        textCol.addView(UiKit.text(this, statusText, 11f, R.color.text_secondary))
        container.addView(textCol)
        if (settings.triageEnabled) {
            container.addView(UiKit.text(this, "✓", 16f, R.color.accent, bold = true))
        }
        container.setOnClickListener { showTriagePickerDialog(components) }
        return container
    }

    /**
     * 分流小模型选择器：只列已配置的通用大脑（分流走通用适配器），
     * 首项是“关闭分流”。不写死任何默认模型、不自动选模型——
     * 绝不默认用付费模型；用户自己挑，文案只引导免费档。
     * 选中即保存并刷新本行；没配通用大脑时先提示去添加，不开空单。
     */
    private fun showTriagePickerDialog(components: BrainBootstrap.BrainComponents) {
        val settings = SharedPreferencesRouterSettings(this)
        val genericBrains = components.configStore.listConfigs()
            .filter { BrainLoginRows.isGenericBrain(it) }
        if (genericBrains.isEmpty()) {
            note("先在下方添加一个通用大脑（建议用免费档小模型，如 GLM-4.7-Flash），再开分流。")
            return
        }
        val labels = listOf("关闭分流") + genericBrains.map { config ->
            val name = config.label.takeIf { it.isNotBlank() } ?: config.brainId
            val model = config.model.takeIf { it.isNotBlank() }
            if (model != null) "$name · $model" else name
        }
        AlertDialog.Builder(this)
            .setTitle("分流小模型（可选）")
            .setItems(labels.toTypedArray()) { _, which ->
                if (which == 0) {
                    settings.save(false, null)
                    refreshBrainList()
                    note("分流已关闭：派活只走 P1 确定性打分。")
                } else {
                    val picked = genericBrains[which - 1]
                    settings.save(true, picked.brainId)
                    refreshBrainList()
                    val name = picked.label.takeIf { it.isNotBlank() } ?: picked.brainId
                    note("分流已开启：$name 只给模式建议（单 Agent / P2 流水线），不改派单；小模型不可用时自动回落到 P1。")
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    /**
     * 大脑列表一行：渲染见 [BrainListRowView]（名 + 一句话状态 + 右侧
     * 打勾；点行即切换；行尾“···”与长按同进管理）。切换只在设置页做；
     * 聊天页保持只读大脑标签（ChatViewModel.brainLabel），不加模型切换器。
     */
    private fun buildBrainListRow(row: BrainLoginRows.BrainListRow): View {
        val manageConfig = brainComponents?.configStore?.getConfig(row.brainId)
        return BrainListRowView.build(
            context = this,
            row = row,
            config = manageConfig,
            onSwitch = { switchBrain(row) },
            onManage = { config -> showBrainManage(config) },
        )
    }

    /** “＋ 添加大脑…”：退出编辑模式（新增），展开高级配置里的通用表单，
     * 定位并聚焦名称栏。表单本来收在折叠里，不展开用户找不到——
     * 藏着的等于没有。 */
    private fun addGenericBrain() {
        if (!::genericBrainLabel.isInitialized) return
        exitGenericEditMode()
        if (::brainAdvancedContainer.isInitialized &&
            brainAdvancedContainer.visibility != View.VISIBLE
        ) {
            brainAdvancedContainer.visibility = View.VISIBLE
            buttonBrainAdvanced.text = "收起高级配置"
        }
        genericBrainLabel.post {
            genericBrainLabel.requestFocus()
            (screenSettings as? ScrollView)?.requestChildFocus(genericBrainLabel, genericBrainLabel)
            (getSystemService(INPUT_METHOD_SERVICE) as? InputMethodManager)
                ?.showSoftInput(genericBrainLabel, InputMethodManager.SHOW_IMPLICIT)
        }
        note("添加大脑：在下方通用表单里填名称、服务地址、模型、Key，点保存。")
    }

    /**
     * 显式切换大脑：只切已配置的脑（未配置的给原因、不静默）；切脑后
     * 回聊天页发下一句话即用新脑（send() 每轮重读 currentBrainId）。
     * 切到通用大脑时多一句诚实提示：第二阶段起支持工具调用，可执行
     * 任务；写操作会先请用户确认；工具调用尚未在真机上验证（maintainer
     * 2026-11-11 决定放开切换时“第一阶段不支持工具调用”的边界已由
     * 第二阶段取代）。
     */
    private fun switchBrain(row: BrainLoginRows.BrainListRow) {
        val components = brainComponents ?: run {
            note("大脑还在加载，请稍候再切换。")
            return
        }
        if (row.isCurrent) {
            note("已经是当前大脑：${row.title}。")
            return
        }
        when (val decision = BrainLoginRows.switchDecision(row)) {
            BrainLoginRows.SwitchDecision.Allowed -> {
                components.configStore.setCurrentBrainId(row.brainId)
                refreshBrainStatus()
                val toolNote =
                    if (components.configStore.getConfig(row.brainId)?.adapterId ==
                        BrainLoginRows.GENERIC_ADAPTER_ID
                    ) {
                        "该大脑支持工具调用，可执行任务；写操作会先请你确认。（工具调用尚未在真机上验证）"
                    } else {
                        ""
                    }
                note("已切换到${row.title}。回聊天页发下一句话即用它。$toolNote")
            }
            is BrainLoginRows.SwitchDecision.Blocked -> note(decision.reason)
        }
    }

    /**
     * 大脑管理（maintainer 2026-11-11：大脑列表“增删改添都要有”，与项目页
     * 管理同一模式）：全部类型都有动作（见 BrainLoginRows.manageActions）；
     * 点按行仍是切换。设备码会员大脑的“登录…”走设备码流（见
     * startDeviceCodeLogin），“编辑模型…”改模型名；“退出登录”对
     * SIWC 是服务端 signOut，对设备码大脑是清本机 token。
     */
    /**
     * 大脑“···”管理（2026-11-12 起全部类型都有动作，见
     * BrainLoginRows.manageActions；此前只有通用大脑有入口，一线大脑
     * 只看详情）：
     * - “编辑…”：通用大脑进通用表单；一线 API 大脑定位到对应的配置节；
     * - “删除…”：二次确认后彻底删除（配置 + Keystore 凭证 + 注册表注销，
     *   一线大脑另记墓碑防复活）；
     * - “退出登录”（SIWC）：退出 ChatGPT 登录（见 signOut）。
     *
     * 2026-11-19 起模型页已添加列表也共用这张管理单（动作集不变）；
     * 去向随调用页不同——设置页填设置页的大脑表单、定位设置页配置
     * 节；模型页填模型页自己的表单，一线配置节则先切到设置页再定位
     * （配置节只在设置页有）。删除确认与详情文案也随页分家：设置页
     * 走大脑口径（默认参数，一字不动），模型页传自己的
     * [confirmDeleteModel] 与 [ModelListRows.manageDetail]——在模型页
     * 点删除，确认框必须说「删除模型」，不能借大脑的确认框。
     */
    private fun showBrainManage(
        config: BrainConfig,
        onEditGeneric: (BrainConfig) -> Unit = { startEditGenericBrain(it) },
        onEditSection: (BrainConfig) -> Unit = { scrollToBrainSection(it) },
        onDelete: (BrainConfig) -> Unit = { confirmDeleteBrain(it) },
        detailText: String = BrainLoginRows.brainManageDetail(config),
        // 模型页专用：非空时菜单带「设为当前」（见 ModelListRows.manageActions）；
        // 设置页大脑菜单不传，动作集与从前一字不变。
        onSetCurrent: ((BrainConfig) -> Unit)? = null,
        isCurrentModel: Boolean = false,
    ) {
        val actions = if (onSetCurrent != null) {
            ModelListRows.manageActions(config, isCurrentModel)
        } else {
            BrainLoginRows.manageActions(config)
        }
        if (actions.isEmpty()) {
            AlertDialog.Builder(this)
                .setTitle(config.label)
                .setMessage(detailText)
                .setNegativeButton("关闭", null)
                .show()
            return
        }
        // setMessage + setItems 会让管理动作不显示（见 ListDialog）：
        // 大脑“···”点了只剩详情 + 关闭，编辑/删除看不见，走 ListDialog。
        ListDialog.show(
            this,
            config.label,
            detailText,
            actions,
            negativeLabel = "关闭",
        ) { which ->
            when (actions[which]) {
                ModelListRows.SET_CURRENT_ACTION -> onSetCurrent?.invoke(config)
                "编辑…" -> {
                    if (BrainLoginRows.isGenericBrain(config)) {
                        onEditGeneric(config)
                    } else {
                        onEditSection(config)
                    }
                }
                "登录…" -> startDeviceCodeLogin(config.brainId)
                "编辑模型…" -> editDeviceCodeModel(config)
                "删除…" -> onDelete(config)
                "退出登录" -> {
                    if (config.brainId == BrainBootstrap.SIWC_BRAIN_ID) signOut()
                    else signOutDeviceCode(config)
                }
            }
        }
    }

    /**
     * 编辑一线 API 大脑：定位到设置页里对应的配置节（Cloudflare /
     * DeepSeek / Grok / Muse Spark / Claude），展开“高级配置”折叠，
     * 滚动并聚焦该节的第一栏。SIWC、CLI、设备码会员大脑与 Gemini
     * 没有编辑面——SIWC 的管理动作是“退出登录”，CLI 的配置来自
     * Agent 表单，设备码大脑的模型在管理对话框里改，Gemini 只有删除。
     */
    private fun scrollToBrainSection(config: BrainConfig) {
        if (!::screenSettings.isInitialized) return
        val target: EditText? = when (config.brainId) {
            BrainBootstrap.CLOUDFLARE_BRAIN_ID -> if (::cfAccountId.isInitialized) cfAccountId else null
            BrainBootstrap.DEEPSEEK_BRAIN_ID -> if (::dsBaseUrl.isInitialized) dsBaseUrl else null
            BrainBootstrap.GROK_BRAIN_ID -> if (::grokBaseUrl.isInitialized) grokBaseUrl else null
            BrainBootstrap.MUSE_BRAIN_ID -> if (::museModel.isInitialized) museModel else null
            BrainBootstrap.CLAUDE_BRAIN_ID -> if (::claudeBaseUrl.isInitialized) claudeBaseUrl else null
            else -> null
        }
        if (target == null) {
            note("“${config.label}”没有单独的配置节。")
            return
        }
        if (::brainAdvancedContainer.isInitialized &&
            brainAdvancedContainer.visibility != View.VISIBLE
        ) {
            brainAdvancedContainer.visibility = View.VISIBLE
            buttonBrainAdvanced.text = "收起高级配置"
        }
        target.post {
            target.requestFocus()
            (screenSettings as? ScrollView)?.requestChildFocus(target, target)
            (getSystemService(INPUT_METHOD_SERVICE) as? InputMethodManager)
                ?.showSoftInput(target, InputMethodManager.SHOW_IMPLICIT)
        }
        note(if (config.brainId == BrainBootstrap.MUSE_BRAIN_ID) {
            "正在编辑 Muse 席位：填写平台 Agent ID 后点保存。"
        } else {
            "正在编辑 ${config.label}：可改模型、地址；Key 留空表示不换，填了才换。改完点该节的保存。"
        })
    }

    /** 正在编辑的通用大脑 id（null = 新增模式）。名称是 brainId 的
     * 来源，编辑时不让改名：改了名会按新名新建一个脑、旧的还留在
     * 列表里——编辑只改模型、地址、Key。 */
    private var editingGenericBrainId: String? = null

    /**
     * 编辑通用大脑：复用下方通用表单，预填该脑的模型与地址，Key 框
     * 留空表示“不换 Key”（填了才换）；名称栏禁用，不让改名。改完点
     * 表单的保存（saveGenericBrain，编辑模式下按原 brainId upsert）。
     */
    private fun startEditGenericBrain(config: BrainConfig) {
        if (!::genericBrainLabel.isInitialized) return
        editingGenericBrainId = config.brainId
        genericBrainLabel.setText(config.label)
        genericBrainLabel.isEnabled = false
        genericBaseUrl.setText(config.baseUrl ?: "")
        genericModel.setText(config.model)
        genericApiKey.text.clear()
        genericBaseUrl.requestFocus()
        note("正在编辑 ${config.label}：可改模型、地址；Key 留空表示不换，填了才换。名称不可改，改完点下方保存。")
    }

    /** 退出通用大脑编辑模式：恢复新增模式（名称栏可用、表单清空）。 */
    private fun exitGenericEditMode() {
        editingGenericBrainId = null
        if (!::genericBrainLabel.isInitialized) return
        genericBrainLabel.isEnabled = true
        genericBrainLabel.text.clear()
        genericBaseUrl.text.clear()
        genericModel.text.clear()
        genericApiKey.text.clear()
    }

    // ------------------------------------------------------------------
    // 模型页（2026-11-19 解耦）：控制菜单下与设备、Agent 并列的独立
    // 一页（screen_models）。上面“添加模型”一块（常用/免费两预设
    // 分开、自动发现、智能路由、本页自己的手工表单），下面“已添加
    // 模型”一块（ModelListRows 渲染模型自己的列表）。与设置页大脑
    // 分节彻底分家：不借大脑列表、不改大脑标题、不动 brain/ 行为。
    // ------------------------------------------------------------------

    private lateinit var modelListContainer: LinearLayout

    /** D03 已添加模型总数标题（「已添加的模型（N）」，N=可见行数）。 */
    private lateinit var modelListTitle: TextView
    private lateinit var modelFormLabel: EditText
    private lateinit var modelFormBaseUrl: EditText
    private lateinit var modelFormModel: EditText
    private lateinit var modelFormApiKey: EditText
    private lateinit var modelFormModels: TextView
    /** 模型页正在编辑的连接 id（null = 新增模式；同设置页编辑口径）。 */
    private var editingModelId: String? = null
    private var settingsRoutingCheck: CheckBox? = null
    private var settingsRoutingPaidCheck: CheckBox? = null
    private var modelRoutingCheck: CheckBox? = null
    private var modelRoutingPaidCheck: CheckBox? = null
    /** 同步两页路由勾选框时为 true：程序化改勾选不触发保存与提示。 */
    private var routingCheckSyncing = false

    private fun settingsFormFields() = GenericFormFields(
        genericBrainLabel, genericBaseUrl, genericModel, genericApiKey, genericModels,
    )

    private fun modelFormFields() = GenericFormFields(
        modelFormLabel, modelFormBaseUrl, modelFormModel, modelFormApiKey, modelFormModels,
    )

    private fun bindModels() {
        modelListContainer = screenModels.findViewById(R.id.modelListContainer)
        modelListTitle = screenModels.findViewById(R.id.modelListTitle)
        modelFormLabel = screenModels.findViewById(R.id.modelFormLabel)
        modelFormBaseUrl = screenModels.findViewById(R.id.modelFormBaseUrl)
        modelFormModel = screenModels.findViewById(R.id.modelFormModel)
        modelFormApiKey = screenModels.findViewById(R.id.modelFormApiKey)
        modelFormModels = screenModels.findViewById(R.id.modelFormModels)
        screenModels.findViewById<View>(R.id.buttonModelCommonProviders).setOnClickListener {
            showCommonProviderPicker(modelFormFields())
        }
        screenModels.findViewById<View>(R.id.buttonModelFreeProviders).setOnClickListener {
            showFreeProviderPicker()
        }
        screenModels.findViewById<View>(R.id.buttonModelDiscover).setOnClickListener {
            discoverDeviceModels()
        }
        modelRoutingCheck = screenModels.findViewById(R.id.checkModelRoutingPage)
        modelRoutingPaidCheck = screenModels.findViewById(R.id.checkModelRoutingAllowPaid)
        bindRoutingCheckPair(modelRoutingCheck!!, modelRoutingPaidCheck!!)
        screenModels.findViewById<View>(R.id.buttonModelRoutingPool).setOnClickListener {
            showRoutingPoolPicker()
        }
        screenModels.findViewById<View>(R.id.buttonTestModelModels).setOnClickListener {
            testGenericModels(modelFormFields())
        }
        screenModels.findViewById<View>(R.id.buttonSaveModel).setOnClickListener {
            saveModel()
        }
        // 本地模型下载区（席位 A）：推荐目录/自定义 GGUF/进度/暂停/删除/启用。
        wherevercode.agent.localmodel.ui.LocalModelSection.bind(this, screenModels)
    }

    /**
     * 智能路由两只勾选框的绑定：设置页与模型页共用同一份状态
     * （SharedPreferencesModelRoutingStore），初始值取 Store 当前值，
     * 用户改一处、另一处经 [syncRoutingChecks] 同步。
     */
    private fun bindRoutingCheckPair(enabledBox: CheckBox, paidBox: CheckBox) {
        val store = SharedPreferencesModelRoutingStore(applicationContext)
        val now = store.load()
        routingCheckSyncing = true
        enabledBox.isChecked = now.enabled
        paidBox.isChecked = now.allowPaid
        routingCheckSyncing = false
        enabledBox.setOnCheckedChangeListener { _, isChecked ->
            if (routingCheckSyncing) return@setOnCheckedChangeListener
            store.save(store.load().copy(enabled = isChecked))
            note(
                if (isChecked) "智能路由已打开：模型失败时按路由池顺序自动切换（下一轮生效）。"
                else "智能路由已关闭。",
            )
            syncRoutingChecks()
        }
        paidBox.setOnCheckedChangeListener { _, isChecked ->
            if (routingCheckSyncing) return@setOnCheckedChangeListener
            store.save(store.load().copy(allowPaid = isChecked))
            note(
                if (isChecked) "已允许路由切到付费模型。"
                else "路由只在免费模型之间切换。",
            )
            syncRoutingChecks()
        }
    }

    private fun syncRoutingChecks() {
        val now = SharedPreferencesModelRoutingStore(applicationContext).load()
        routingCheckSyncing = true
        listOfNotNull(settingsRoutingCheck, modelRoutingCheck).forEach { it.isChecked = now.enabled }
        listOfNotNull(settingsRoutingPaidCheck, modelRoutingPaidCheck).forEach { it.isChecked = now.allowPaid }
        routingCheckSyncing = false
    }

    /** 进模型页时刷新：路由勾选与 Store 对齐 + 已添加列表重渲染。 */
    private fun refreshModelPage() {
        syncRoutingChecks()
        refreshModelList()
    }

    /**
     * 已添加模型列表：数据是独立模型存储（[modelConfigStore]，
     * 差异 9 B3 起不再读大脑存储），行由 [ModelListRows] 按类型
     * 分组生成，本页渲染；列表末尾不放添加按钮（添加只在上方
     * 添加块里）。由 refreshBrainStatus 与进页时调用，与大脑列表
     * 同刷但各读各的存储、各渲染各的。
     */
    private fun refreshModelList() {
        if (!::modelListContainer.isInitialized) return
        val configs = modelConfigStore.listEntries().map { it.toBrainConfig() }
        // D03 总数标题：N = 可见行数（与 iOS groupedModelCount 同口径，
        // 分组标题行不计）。可见性与 isConfigured / siwcSignedIn 无关
        // （那两个只影响状态文案），故 components 未就绪时也先按同一
        // 口径计数，标题任何时刻都带真实总数。
        if (::modelListTitle.isInitialized) {
            modelListTitle.text = ModelListRows.addedModelsTitle(
                ModelListRows.buildRows(
                    configs = configs,
                    currentBrainId = null,
                    isConfigured = { false },
                    siwcSignedIn = false,
                ).size,
            )
        }
        val components = brainComponents ?: return
        val rows = ModelListRows.buildRows(
            configs = configs,
            currentBrainId = components.runtimeConfigStore.currentBrainId(),
            isConfigured = { brainId -> components.isBrainConfigured(brainId) },
            siwcSignedIn = components.authManager.isSignedIn(),
        )
        if (::modelListTitle.isInitialized) {
            modelListTitle.text = ModelListRows.addedModelsTitle(rows.size)
        }
        // 已删内置模型的恢复行（对齐 iOS 4.18）：模型侧墓碑里记着、大脑
        // 存储里还有种子副本、模型存储里已无条目的，列表末尾给
        // 「＋ 重新添加 …」行——删模型时大脑副本一字未动，写回即原样。
        val restorables = modelConfigStore.deletedBuiltinIds()
            .filter { modelConfigStore.getEntry(it) == null }
            .mapNotNull { components.configStore.getConfig(it) }
        modelListContainer.removeAllViews()
        if (rows.isEmpty() && restorables.isEmpty()) {
            modelListContainer.addView(
                UiKit.text(this, "还没有添加模型。用上面的服务商预设或手工表单添加。", 12f, R.color.text_secondary).apply {
                    setPadding(dp(14), dp(12), dp(14), dp(12))
                    setBackgroundResource(R.drawable.bg_card)
                },
            )
            return
        }
        var lastGroup: String? = null
        for (row in rows) {
            if (row.groupTitle != lastGroup) {
                lastGroup = row.groupTitle
                modelListContainer.addView(
                    UiKit.text(this, row.groupTitle, 12f, R.color.text_secondary, bold = true).apply {
                        setPadding(dp(4), dp(14), dp(4), dp(6))
                    },
                )
            }
            val config = modelConfigStore.getEntry(row.brainId)?.toBrainConfig()
            modelListContainer.addView(buildModelListRow(row, config))
        }
        for (seed in restorables) {
            modelListContainer.addView(
                UiKit.text(this, "＋ 重新添加 ${seed.label}", 12f, R.color.accent).apply {
                    setPadding(dp(14), dp(12), dp(14), dp(12))
                    setBackgroundResource(R.drawable.bg_card)
                    isClickable = true
                    isFocusable = true
                    setOnClickListener { restoreModel(seed.brainId) }
                },
            )
        }
    }

    /** 模型页恢复已删内置模型：种子副本写回独立模型存储 + 清模型侧墓碑 + 注册回引擎注册表。 */
    private fun restoreModel(brainId: String) {
        val components = brainComponents ?: run {
            note("模型还在加载，请稍候再重新添加。")
            return
        }
        val seed = components.configStore.getConfig(brainId) ?: run {
            note("无法重新添加该模型。")
            return
        }
        modelConfigStore.saveEntry(ModelEntry.fromBrainConfig(seed))
        modelConfigStore.clearBuiltinDeleted(brainId)
        BrainAdapterRegistry.registerConfig(seed)
        refreshModelList()
        note("已重新添加 ${seed.label}。")
    }

    /**
     * 已添加模型一行：名称 + 模型 · 状态，当前模型行尾标「✓ 当前」。
     * 点行打开管理单（编辑在本页表单里完成，一线配置节先切到设置页
     * 再定位）；管理单第一项「设为当前」切换当前模型并落盘。
     */
    private fun buildModelListRow(row: ModelListRows.ModelListRow, config: BrainConfig?): View {
        val openManage = {
            if (config != null) {
                showBrainManage(
                    config,
                    onEditGeneric = { startEditModel(it) },
                    onEditSection = { target ->
                        showEntry(DrawerController.ID_SETTINGS)
                        scrollToBrainSection(target)
                    },
                    onDelete = { confirmDeleteModel(it) },
                    detailText = ModelListRows.manageDetail(config),
                    onSetCurrent = { setCurrentModel(it) },
                    isCurrentModel = row.isCurrent,
                )
            }
        }
        val container = UiKit.horizontal(this).apply {
            setPadding(dp(12), dp(10), dp(12), dp(10))
            setBackgroundResource(R.drawable.bg_card)
            isClickable = true
            isFocusable = true
        }
        val textCol = UiKit.vertical(this).apply {
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        textCol.addView(UiKit.text(this, row.title, 12f, R.color.text_primary, bold = true))
        // 自定义服务商落成的条目在副行尾标注「自定义」，与内置名单分开呈现；
        // 免费额度条目尾标「免费」（对齐 iOS 行角标）。
        val detailParts = listOfNotNull(row.detailText, row.statusText) +
            (if (row.isFreeTier) listOf(ModelListRows.FREE_TAG) else emptyList()) +
            (if (row.isCustomProvider) listOf(ModelListRows.CUSTOM_TAG) else emptyList())
        val detail = detailParts.joinToString(" · ")
        textCol.addView(UiKit.text(this, detail, 11f, R.color.text_secondary))
        container.addView(textCol)
        if (row.isCurrent) {
            container.addView(
                UiKit.text(this, "✓ ${ModelListRows.CURRENT_TAG}", 13f, R.color.accent, bold = true),
            )
        }
        if (config != null) {
            container.addView(
                UiKit.text(this, "···", 18f, R.color.text_secondary, bold = true).apply {
                    setPadding(dp(12), dp(8), dp(12), dp(8))
                    setOnClickListener { openManage() }
                },
            )
        }
        container.setOnClickListener { openManage() }
        if (config != null) {
            container.setOnLongClickListener { openManage(); true }
        }
        return container
    }

    /**
     * 模型页「设为当前」：当前选择落独立模型存储
     * （modelConfigStore.setCurrentModelId，键 model.current_model_id，
     * 重启不丢）；运行时合并视图 currentBrainId 优先读它，引擎与
     * 注入选模型立即读到新当前项。不写大脑存储。配置未齐全
     * （缺 Key/登录/模型）时不切、如实提示；本机回环无 Key 条目
     * 在 isBrainConfigured 里算齐全，不被 Key 校验拦截。
     */
    private fun setCurrentModel(config: BrainConfig) {
        val components = brainComponents ?: run {
            note("模型还在加载，请稍候再设为当前。")
            return
        }
        if (!components.isBrainConfigured(config.brainId)) {
            note("「${config.label}」还没配置完成（缺 Key、登录或模型），不能设为当前；先编辑补齐再设。")
            return
        }
        modelConfigStore.setCurrentModelId(config.brainId)
        refreshBrainStatus()
        note("已设为当前模型：${config.label}（已落盘，重启仍在）。")
    }

    /**
     * 模型页保存：与设置页 saveGenericBrain 同一条路径（校验走
     * BrainLoginRows.validateGenericForm、Key 只进 Keystore、保存后
     * 立即注册进引擎注册表），只是读写本页自己的表单、存独立模型
     * 存储（差异 9 B3 起不再写大脑存储）；新保存与编辑保存后都
     * 自动设为当前模型并落盘（界面以「✓ 当前」标记与提示明示），
     * 不再出现存完当前未选。校验文案经 [ModelListRows.formErrors]
     * 在本页侧换口径：名称为空报「请填写模型名称」，不借大脑文案
     * （红线：不改 BrainLoginRows 的原字符串与行为）。
     *
     * 新建条目的来源标记由 [ModelListRows.newFormEntryExtra] 按服务
     * 地址反查内置名单决定（Bug②，B2）：名单外手打条目写
     * model_origin=manual 显示「自定义」，预设预填（地址命中名单）
     * 写 preset 不误标；编辑已有条目走 copy 保留原 extra，不覆盖
     * 其来源标记，无标记的旧条目不回填。
     */
    private fun saveModel() {
        val components = brainComponents ?: run {
            note("模型还在加载，请稍候再保存。")
            return
        }
        val label = modelFormLabel.text.toString().trim()
        val baseUrl = modelFormBaseUrl.text.toString().trim().trimEnd('/')
        val model = modelFormModel.text.toString().trim()
        val apiKey = modelFormApiKey.text.toString().trim()
        val brainId = editingModelId ?: BrainLoginRows.genericBrainId(label)
        val authRef = BrainLoginRows.genericAuthRef(brainId)
        val keyStore = try {
            BrainKeyStore(applicationContext)
        } catch (e: Exception) {
            note("无法打开本机 Keystore，未保存：${e.message}")
            return
        }
        val hasStoredKey = keyStore.getSecret(authRef) != null
        val errors = ModelListRows.formErrors(
            BrainLoginRows.validateGenericForm(label, baseUrl, model, apiKey, hasStoredKey),
        )
        if (errors.isNotEmpty()) {
            note("未保存：" + errors.joinToString("；"))
            return
        }
        Thread {
            if (apiKey.isNotEmpty()) keyStore.putSecret(authRef, apiKey)
            val current = modelConfigStore.getEntry(brainId)?.toBrainConfig()
                ?: BrainConfig(
                    brainId = brainId,
                    kind = BrainKind.MODEL_API,
                    adapterId = BrainLoginRows.GENERIC_ADAPTER_ID,
                    label = label,
                    baseUrl = baseUrl,
                    model = model,
                    authRef = authRef,
                    extra = ModelListRows.newFormEntryExtra(baseUrl),
                    fallbackBrainIds = emptyList(),
                )
            val saved = current.copy(
                kind = BrainKind.MODEL_API,
                adapterId = BrainLoginRows.GENERIC_ADAPTER_ID,
                label = label,
                baseUrl = baseUrl,
                model = model,
                authRef = authRef,
            )
            modelConfigStore.saveEntry(ModelEntry.fromBrainConfig(saved))
            // 保存即当前：与条目一起落盘，重启不丢（见 setCurrentModel）。
            modelConfigStore.setCurrentModelId(brainId)
            runOnUiThread {
                BrainAdapterRegistry.registerConfig(saved)
                if (editingModelId != null) {
                    exitModelEditMode()
                } else {
                    modelFormApiKey.text.clear()
                }
                refreshBrainStatus()
                val keySaved = apiKey.isNotEmpty() || hasStoredKey
                val keyNote = if (keySaved) "（Key 已存本机 Keystore）" else "（本机模型，无需 Key）"
                note("已保存 $label$keyNote，已设为当前模型。")
            }
        }.start()
    }

    /** 编辑通用模型连接：预填本页表单（Key 留空 = 不换）；名称可改——保存按原 brainId 写回 label，不新建条目（对齐 iOS 模型编辑页）。 */
    private fun startEditModel(config: BrainConfig) {
        if (!::modelFormLabel.isInitialized) return
        editingModelId = config.brainId
        modelFormLabel.setText(config.label)
        modelFormBaseUrl.setText(config.baseUrl ?: "")
        modelFormModel.setText(config.model)
        modelFormApiKey.text.clear()
        modelFormBaseUrl.requestFocus()
        note("正在编辑 ${config.label}：可改名称、模型、地址；Key 留空表示不换，填了才换。改完点“保存模型”。")
    }

    /** 退出模型编辑模式：恢复新增模式（名称栏可用、表单清空）。 */
    private fun exitModelEditMode() {
        editingModelId = null
        if (!::modelFormLabel.isInitialized) return
        modelFormLabel.isEnabled = true
        modelFormLabel.text.clear()
        modelFormBaseUrl.text.clear()
        modelFormModel.text.clear()
        modelFormApiKey.text.clear()
    }

    /**
     * 模型页删除：模型页自己的二次确认（标题/正文由
     * [ModelListRows.deleteTitle] / [ModelListRows.deleteWarning]
     * 生成，全程「删除模型」口径，不借大脑的确认框）。确认后执行
     * 仍走 [deleteBrain] 同一条路径（删配置 + Key + 注销注册表，
     * 删的本来就是同一条模型连接记录），分家的只是确认文案与入口；
     * 设置页/大脑路径继续用 [confirmDeleteBrain]，一字不动。
     */
    private fun confirmDeleteModel(config: BrainConfig) {
        val components = brainComponents ?: run {
            note("模型还在加载，请稍候再删除。")
            return
        }
        val isCurrent = components.runtimeConfigStore.currentBrainId() == config.brainId
        val agentNames = agentsUsingBrain(config)
        AlertDialog.Builder(this)
            .setTitle(ModelListRows.deleteTitle(config))
            .setMessage(ModelListRows.deleteWarning(config, isCurrent, agentNames))
            .setPositiveButton("删除") { _, _ -> deleteModel(config) }
            .setNegativeButton("取消", null)
            .show()
    }

    /**
     * 模型页删模型（差异 9 B3，与删大脑的 [deleteBrain] 分家）：
     * 只删独立模型存储里的这一条；内置条目另记模型侧墓碑，启动
     * 补齐不会把它从大脑存储再复制回来。大脑存储里的同 id 副本
     * 一字不动（删模型不删大脑、不删 Agent、不删设备）。
     * Key 按引用计数清理：大脑存储、模型存储、Agent 记录三处都
     * 不再引用该 authRef 时才删 Keystore 里的值（别处还在用就
     * 留着）。注册表与合并视图对齐：合并视图里还有大脑侧副本就
     * 按副本重新注册，没有才注销。删的正是模型侧当前项时，
     * [ModelConfigStore.deleteEntry] 已顺手清空当前项，不自动切
     * 到别的模型。
     */
    private fun deleteModel(config: BrainConfig) {
        val components = brainComponents ?: run {
            note("模型还在加载，请稍候再删除。")
            return
        }
        val wasCurrent = modelConfigStore.currentModelId() == config.brainId
        val hasBrainCopy = components.configStore.getConfig(config.brainId) != null
        Thread {
            modelConfigStore.deleteEntry(config.brainId)
            if (hasBrainCopy) modelConfigStore.markBuiltinDeleted(config.brainId)
            val authRef = config.authRef
            if (!authRef.isNullOrBlank()) {
                val agentAuthRefs = if (::agentStore.isInitialized) {
                    agentStore.listAgents().map { it.authRef }
                } else {
                    emptyList()
                }
                val stillUsed = ConfigDeletionPolicy.isAuthRefStillUsed(
                    authRef,
                    components.configStore.listConfigs(),
                    modelConfigStore.listEntries(),
                    agentAuthRefs,
                )
                if (!stillUsed) {
                    try {
                        BrainKeyStore(applicationContext).deleteSecret(authRef)
                    } catch (_: Exception) {
                        // Key 删不掉不拦删除本身（同 deleteBrain 口径）。
                        android.util.Log.w("MainActivity", "deleteModel: key delete failed for $authRef")
                    }
                }
            }
            val remaining = components.runtimeConfigStore.getConfig(config.brainId)
            if (remaining != null) {
                BrainAdapterRegistry.registerConfig(remaining)
            } else {
                BrainAdapterRegistry.unregisterConfig(config.brainId)
            }
            runOnUiThread {
                if (editingModelId == config.brainId) exitModelEditMode()
                refreshBrainStatus()
                val currentNote = if (wasCurrent) "当前模型已清空，请在列表里另选一个。" else ""
                note("已删除模型 ${config.label}。$currentNote")
            }
        }.start()
    }

    /** 删除大脑：二次确认。文案由 BrainLoginRows.deleteWarning 生成。 */
    private fun confirmDeleteBrain(config: BrainConfig) {
        val components = brainComponents ?: run {
            note("大脑还在加载，请稍候再删除。")
            return
        }
        val isCurrent = components.configStore.currentBrainId() == config.brainId
        val agentNames = agentsUsingBrain(config)
        AlertDialog.Builder(this)
            .setTitle("删除大脑“${config.label}”？")
            .setMessage(BrainLoginRows.deleteWarning(config, isCurrent, agentNames))
            .setPositiveButton("删除") { _, _ -> deleteBrain(config) }
            .setNegativeButton("取消", null)
            .show()
    }

    /**
     * 正用这个大脑的 Agent 名：按 authRef 匹配（接线时 wiredRecord
     * 把 Agent 的 authRef 写成大脑的 Key 引用名），再按名字兜底
     * （接线修复前已存的旧记录可能没写 authRef）。
     * 删脑不删 Agent 记录：Agent 留在列表里，之后发消息时路由会
     * 诚实报未接入（AgentChatRouter.resolveModelApi 的 NotRoutable），
     * 不静默回落到别的脑。
     */
    private fun agentsUsingBrain(config: BrainConfig): List<String> {
        if (!::agentStore.isInitialized) return emptyList()
        return agentStore.listAgents()
            .filter { agent ->
                agent.brainKind == BrainKind.MODEL_API &&
                    (agent.authRef == config.authRef ||
                        (agent.adapterId == BrainLoginRows.GENERIC_ADAPTER_ID &&
                            agent.displayName == config.label))
            }
            .map { it.displayName }
            .distinct()
    }

    /**
     * 执行删除大脑（2026-11-12 起全部类型）：删配置 + 删 Keystore 里
     * 对应的 Key + 从引擎注册表注销 + 一线大脑记墓碑（下次启动不播种
     * 复活，自动更新后也不复活——墓碑存在 SharedPreferences 里，更新
     * 只换 APK 不动它）。SIWC 另尽力 revoke 服务端会话、Cloudflare
     * 另尽力 revoke Token（失败不拦删除：Key 已从本机删掉，未配的脑
     * 本来也调不起来）。设备码大脑的 token 与配置同删（authRef
     * "devicecode:<厂商>" 一并清掉）。删的是当前大脑时 current 按
     * store 行为置空，列表刷新后如实显示未选大脑，不自动偷偷切到别的
     * 脑。删脑不删 Agent 记录（见 agentsUsingBrain 的说明）。已删的
     * 一线大脑在列表末尾“＋ 重新添加”。
     */
    private fun deleteBrain(config: BrainConfig) {
        val components = brainComponents ?: run {
            note("大脑还在加载，请稍候再删除。")
            return
        }
        val wasCurrent = components.configStore.currentBrainId() == config.brainId
        val authRef = config.authRef ?: BrainLoginRows.genericAuthRef(config.brainId)
        val isSeedable = config.brainId in BrainBootstrap.SEEDABLE_BRAIN_IDS
        Thread {
            // 服务端会话尽力吊销（只对有服务端会话的两路；失败不拦删除）。
            // revoke 是 suspend 函数，Thread 里用 runBlocking 包一层
            // （与 signOut 同款写法）。
            if (config.brainId == BrainBootstrap.SIWC_BRAIN_ID) {
                try {
                    runBlocking { components.authManager.revoke() }
                } catch (_: Exception) {
                    try {
                        runBlocking { components.authManager.signOut() }
                    } catch (_: Exception) {
                        // ignore
                    }
                }
            }
            if (config.brainId == BrainBootstrap.CLOUDFLARE_BRAIN_ID) {
                try {
                    runBlocking { components.cloudflareProvider.revoke() }
                } catch (_: Exception) {
                    // ignore
                }
            }
            components.configStore.deleteConfig(config.brainId)
            if (isSeedable) components.configStore.markBrainDeleted(config.brainId)
            val agentAuthRefs = if (::agentStore.isInitialized) {
                agentStore.listAgents().map { it.authRef }
            } else {
                emptyList()
            }
            val stillUsed = ConfigDeletionPolicy.isAuthRefStillUsed(
                authRef,
                components.configStore.listConfigs(),
                modelConfigStore.listEntries(),
                agentAuthRefs,
            )
            if (!stillUsed) {
                try {
                    BrainKeyStore(applicationContext).deleteSecret(authRef)
                } catch (_: Exception) {
                    // Key 删不掉不拦删除本身；只记日志，不弹给用户。
                    android.util.Log.w("MainActivity", "deleteBrain: key delete failed for $authRef")
                }
            }
            val remaining = components.runtimeConfigStore.getConfig(config.brainId)
            if (!ConfigDeletionPolicy.remainsInRuntimeView(
                    config.brainId,
                    components.runtimeConfigStore,
                )
            ) {
                BrainAdapterRegistry.unregisterConfig(config.brainId)
            } else {
                BrainAdapterRegistry.registerConfig(remaining!!)
            }
            runOnUiThread {
                if (editingGenericBrainId == config.brainId) exitGenericEditMode()
                if (editingModelId == config.brainId) exitModelEditMode()
                refreshBrainStatus()
                val currentNote = if (wasCurrent) "当前大脑已清空，请在列表里另选一个大脑。" else ""
                val restoreNote = if (isSeedable) "列表末尾可重新添加。" else ""
                val keyNote = if (config.authRef.isNullOrBlank()) "配置已删" else "配置与 Key 已删"
                note("已删除 ${config.label}（$keyNote）。$restoreNote$currentNote")
            }
        }.start()
    }

    /** “＋ 重新添加 <一线大脑>”：清墓碑、写回种子配置并刷新列表。 */
    private fun restoreBrain(brainId: String) {
        val components = brainComponents ?: run {
            note("大脑还在加载，请稍候再重新添加。")
            return
        }
        if (!BrainBootstrap.restoreSeededBrain(components.configStore, brainId)) {
            note("无法重新添加该大脑。")
            return
        }
        val label = components.configStore.getConfig(brainId)?.label ?: brainId
        refreshBrainStatus()
        if (DeviceCodeConfigs.isDeviceCodeBrainId(brainId)) {
            note("已重新添加 $label：请在“···”里点“登录…”完成设备码登录，再填好模型。")
        } else if (brainId == BrainBootstrap.GEMINI_BRAIN_ID) {
            note("已重新添加 $label：登录入口待开发者注册 WhereverCode 自有的 Desktop OAuth client 后开放。")
        } else {
            note("已重新添加 $label：请在下方对应配置节里填写你的 Key，再点保存。")
        }
    }

    /** SIWC 模型行：当前模型 + 选择按钮可用态（登录且已取到目录才可选）。 */
    private fun refreshSiwcModelRow() {
        if (!::siwcModelStatus.isInitialized) return
        val components = brainComponents ?: return
        val model = components.configStore.getConfig(BrainBootstrap.SIWC_BRAIN_ID)?.model
        siwcModelStatus.text = BrainLoginRows.siwcModelPickerText(model)
        updateSiwcPickEnabled()
    }

    private fun updateSiwcPickEnabled() {
        if (!::buttonPickSiwcModel.isInitialized) return
        val signedIn = brainComponents?.authManager?.isSignedIn() == true
        buttonPickSiwcModel.isEnabled = signedIn && siwcModels.isNotEmpty()
    }

    /**
     * SIWC 模型选择器：调桥接层 [SiwcM2BrainAdapter.listModels]（真实
     * 目录 GET /v1/models），不是只回显已配置模型；失败/空目录原样
     * 显示，不回退写死模型。
     */
    private fun refreshSiwcModels() {
        val components = brainComponents ?: run {
            note("大脑还在加载，请稍候再刷新模型。")
            return
        }
        if (!components.authManager.isSignedIn()) {
            note("请先登录 ChatGPT，再刷新模型列表。")
            return
        }
        val bridge = BrainAdapterRegistry.get(SiwcM2BrainAdapter.ADAPTER_ID)
            as? SiwcM2BrainAdapter ?: run {
                note("SIWC 模型桥未注册：请重启 App 后重试。")
                return
            }
        siwcModelStatus.text = "正在读取 ChatGPT 账号模型目录…"
        Thread {
            val result = runBlocking { bridge.listModels() }
            runOnUiThread {
                result.onSuccess { models ->
                    siwcModels = models.map { it.id }
                    val current =
                        components.configStore.getConfig(BrainBootstrap.SIWC_BRAIN_ID)?.model
                    siwcModelStatus.text =
                        BrainLoginRows.siwcModelsText(siwcModels) + "；" +
                            BrainLoginRows.siwcCurrentModelText(current)
                    note("已从你的 ChatGPT 账号读取 ${models.size} 个模型。点“选择模型”切换。")
                }.onFailure { e ->
                    siwcModelStatus.text = "读取模型目录失败：${e.message}"
                    note("读取 ChatGPT 模型目录失败：${e.message}")
                }
                updateSiwcPickEnabled()
            }
        }.start()
    }

    /** SIWC 模型选择框：单选目录，选后写回 BrainConfig.model。 */
    private fun pickSiwcModel() {
        if (siwcModels.isEmpty()) {
            note("请先点“刷新模型列表”。")
            return
        }
        val components = brainComponents ?: return
        val current = components.configStore.getConfig(BrainBootstrap.SIWC_BRAIN_ID)
            ?.model?.takeIf { it.isNotBlank() }
        val checked = siwcModels.indexOf(current)
        var selected = checked
        AlertDialog.Builder(this)
            .setTitle("选择 ChatGPT 模型")
            .setSingleChoiceItems(siwcModels.toTypedArray(), checked) { _, which ->
                selected = which
            }
            .setPositiveButton("保存") { _, _ ->
                if (selected < 0) {
                    note("请先选一个模型。")
                    return@setPositiveButton
                }
                saveSiwcModel(siwcModels[selected])
            }
            .setNegativeButton("取消", null)
            .show()
    }

    /**
     * SIWC 选模型写回：经 saveConfig 写回 BrainConfig.model，再同步
     * 注册表，本进程无需重启即生效——与 modelStore.saveModel 同路。
     */
    private fun saveSiwcModel(model: String) {
        val components = brainComponents ?: return
        val current = components.configStore.getConfig(BrainBootstrap.SIWC_BRAIN_ID)
            ?: BrainConfig(
                brainId = BrainBootstrap.SIWC_BRAIN_ID,
                kind = BrainKind.SUBSCRIPTION,
                adapterId = BrainBootstrap.SIWC_BRAIN_ID,
                label = "ChatGPT (Sign in with ChatGPT)",
                baseUrl = null,
                model = "",
                authRef = SiwcM2BrainAdapter.AUTH_REF,
            )
        val updated = BrainLoginRows.withSiwcModel(current, model)
        components.configStore.saveConfig(updated)
        BrainAdapterRegistry.registerConfig(updated)
        refreshBrainStatus()
        note("已选模型 $model（已保存，重启仍在）。现在发一句话即用它。")
    }

    /**
     * 通用 MODEL_API“测试连接”：只跑免费 /models 目录探针
     * （DeepSeekApiClient.listModels，GET {baseUrl}/models），不推理、
     * 不计费。探针用的 Key 是输入框里现填的，不先写 Keystore。
     * 文案只写动作（“测试连接”“正在读取可用模型”），不写实现细节。
     */
    /**
     * 一套通用表单的字段组：设置页的大脑表单与模型页的模型表单结构
     * 相同、位置不同。预设填充与测试连接按字段组操作，两页各填各的。
     */
    private class GenericFormFields(
        val label: EditText,
        val baseUrl: EditText,
        val model: EditText,
        val apiKey: EditText,
        val modelsText: TextView,
    )

    private fun testGenericModels(fields: GenericFormFields) {
        val baseUrl = fields.baseUrl.text.toString().trim().trimEnd('/')
        val apiKey = fields.apiKey.text.toString().trim()
        // 本机回环无 Key 可测：空 Key 只挡非回环地址（见
        // ModelListRows.testConnectionError 与探针客户端同口径）。
        val gateError = ModelListRows.testConnectionError(baseUrl, apiKey)
        if (gateError != null) {
            note(gateError)
            return
        }
        if (!BrainConfigValidator.isAllowedBaseUrl(baseUrl)) {
            note("Base URL 只允许 https（本机/局域网模型可用 http）。")
            return
        }
        fields.modelsText.text = "正在读取可用模型…"
        Thread {
            val result = runBlocking { DeepSeekApiClient().listModels(apiKey, baseUrl) }
            runOnUiThread {
                result.onSuccess { models ->
                    fields.modelsText.text = if (models.isEmpty()) {
                        "该服务没有返回任何模型；可手动填写模型 ID。"
                    } else {
                        "可用模型：" + models.joinToString("、") { it.id }
                    }
                    if (models.isNotEmpty() && fields.model.text.isBlank()) {
                        fields.model.setText(models.first().id)
                    }
                    note("测试连接成功：读到 ${models.size} 个模型。")
                }.onFailure { e ->
                    fields.modelsText.text = "测试连接失败：${e.message}"
                    note("测试连接失败：${e.message}")
                }
            }
        }.start()
    }

    /**
     * 通用 MODEL_API 保存：复用 saveCloudflare/saveDeepSeek 的路径——
     * Key 只进 Keystore（authRef 只存引用名）、校验走
     * BrainConfigValidator、保存后清空 Key 输入框。
     * 注意：推理已接线（GenericOpenAiBrainAdapter 已注册），Agent
     * 路由可用；已配置的通用大脑也可点按设为全局大脑（maintainer
     * 2026-11-11 决定放开切换），第二阶段起支持工具调用，切过
     * 去可执行任务。保存后不自动设为当前脑（新增与编辑都不偷切）。
     * 编辑模式（editingGenericBrainId 非空）下按原 brainId upsert，
     * 名称栏已禁用，不会因改名新建一个脑。
     */
    private fun saveGenericBrain() {
        val components = brainComponents ?: run {
            note("大脑还在加载，请稍候再保存。")
            return
        }
        val label = genericBrainLabel.text.toString().trim()
        val baseUrl = genericBaseUrl.text.toString().trim().trimEnd('/')
        val model = genericModel.text.toString().trim()
        val apiKey = genericApiKey.text.toString().trim()
        // 编辑模式按原 brainId 存（名称栏已禁用，label 本来就是原名）；
        // 新增模式按 label slug 化出 brainId。
        val brainId = editingGenericBrainId ?: BrainLoginRows.genericBrainId(label)
        val authRef = BrainLoginRows.genericAuthRef(brainId)
        val keyStore = try {
            BrainKeyStore(applicationContext)
        } catch (e: Exception) {
            note("无法打开本机 Keystore，未保存：${e.message}")
            return
        }
        val hasStoredKey = keyStore.getSecret(authRef) != null
        val errors = BrainLoginRows.validateGenericForm(label, baseUrl, model, apiKey, hasStoredKey)
        if (errors.isNotEmpty()) {
            note("未保存：" + errors.joinToString("；"))
            return
        }
        Thread {
            if (apiKey.isNotEmpty()) keyStore.putSecret(authRef, apiKey)
            val current = components.configStore.getConfig(brainId)
                ?: BrainConfig(
                    brainId = brainId,
                    kind = BrainKind.MODEL_API,
                    adapterId = BrainLoginRows.GENERIC_ADAPTER_ID,
                    label = label,
                    baseUrl = baseUrl,
                    model = model,
                    authRef = authRef,
                    fallbackBrainIds = emptyList(),
                )
            // 保存后立即注册进引擎的注册表：引擎按 brainId 找配置走注册表，
            // 只存不注册要等下次启动才生效（2026-11-11 添加 Agent 修复）。
            val saved = current.copy(
                kind = BrainKind.MODEL_API,
                adapterId = BrainLoginRows.GENERIC_ADAPTER_ID,
                label = label,
                baseUrl = baseUrl,
                model = model,
                authRef = authRef,
            )
            components.configStore.saveConfig(saved)
            runOnUiThread {
                BrainAdapterRegistry.registerConfig(saved)
                // 编辑模式保存后退出编辑（恢复新增模式、表单清空）；
                // 新增模式只清空 Key 框（沿用旧行为）。
                if (editingGenericBrainId != null) {
                    exitGenericEditMode()
                } else {
                    genericApiKey.text.clear()
                }
                refreshBrainStatus()
                // 提示按实写（2026-11-12）：本机模型可无 Key——只在真的
                // 存了 Key（本次填了、或此前已存）时说“Key 已存”，无 Key
                // 的本机模型不说这句。
                val keySaved = apiKey.isNotEmpty() || hasStoredKey
                val keyNote = if (keySaved) "（Key 已存本机 Keystore）" else "（本机模型，无需 Key）"
                note("已保存 $label$keyNote。${BrainLoginRows.GENERIC_SAVED_NOTE}")
            }
        }.start()
    }

    /**
     * 三件套之三·入口 A「常用模型服务商」（2026-11-18）：预设只把
     * 名称与服务地址填进通用表单，Key 与模型仍由用户在表单里完成
     * （测试连接拉 /models）。与入口 B 独立，数据走
     * [GenericOpenAiPresets]，不与免费组混排。
     */
    private fun showCommonProviderPicker(fields: GenericFormFields) {
        val presets = GenericOpenAiPresets.PRESETS
        AlertDialog.Builder(this)
            .setTitle("常用模型服务商")
            .setItems(presets.map { it.displayName }.toTypedArray()) { _, which ->
                val preset = presets[which]
                fields.label.setText(preset.displayName)
                fields.baseUrl.setText(preset.baseUrl)
                if (preset.note.isNotBlank()) fields.modelsText.text = preset.note
                note("已填入 ${preset.displayName} 的服务地址；填你的 API Key 后点“测试连接”拉模型列表，再保存。")
            }
            .setNegativeButton("取消", null)
            .show()
    }

    /**
     * 三件套之三·入口 B「免费 token 模型服务商」（2026-11-18，
     * 定案：以免费为主、项目主打开源免费）：选一家 → 填自己注册好
     * 的免费 Key → LIVE 组拉 /models、FIXED 组用内置官方免费名单
     * → 勾选 → 逐个生成 MODEL_API 配置（extra 标 tier=free 供智能
     * 路由守卫）。与入口 A 独立入口、独立数据
     * （[FreeProviderPresets]），绝不合并。
     */
    private fun showFreeProviderPicker() {
        val customs = try {
            SharedPreferencesCustomFreeProviderStore(applicationContext).list()
        } catch (_: Exception) {
            emptyList()
        }
        val presets = CustomFreeProviders.merged(FreeProviderPresets.PRESETS, customs)
        val labels = presets.map { preset ->
            if (CustomFreeProviders.isCustom(preset)) preset.displayName + "（自定义）" else preset.displayName
        } + "＋ 添加自定义服务商（名单上没有的）"
        AlertDialog.Builder(this)
            .setTitle("免费 token 模型服务商")
            .setItems(labels.toTypedArray()) { _, which ->
                if (which >= presets.size) {
                    promptCustomFreeProvider()
                } else {
                    val preset = presets[which]
                    if (preset.needsAccountId) {
                        promptFreeAccountId(preset)
                    } else {
                        promptFreeApiKey(preset, null)
                    }
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    /** Cloudflare 专用：服务地址里含 Account ID，先收这一项。 */
    private fun promptFreeAccountId(preset: FreeProviderPreset) {
        val input = EditText(this).apply {
            hint = "Account ID（Cloudflare 控制台可查）"
            inputType = android.text.InputType.TYPE_CLASS_TEXT or
                android.text.InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        }
        AlertDialog.Builder(this)
            .setTitle(preset.displayName)
            .setMessage("这家的服务地址里要带你的 Account ID。")
            .setView(input)
            .setPositiveButton("下一步") { _, _ ->
                val accountId = input.text.toString().trim()
                if (accountId.isBlank()) {
                    note("未填 Account ID，无法继续。")
                } else {
                    promptFreeApiKey(preset, accountId)
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun promptFreeApiKey(preset: FreeProviderPreset, accountId: String?) {
        val input = EditText(this).apply {
            hint = "API Key（只存本机 Keystore）"
            inputType = android.text.InputType.TYPE_CLASS_TEXT or
                android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        val message = buildString {
            append(preset.keyHelp)
            if (preset.note.isNotBlank()) append("\n").append(preset.note)
        }
        AlertDialog.Builder(this)
            .setTitle(preset.displayName)
            .setMessage(message)
            .setView(input)
            .setPositiveButton("下一步") { _, _ ->
                val key = input.text.toString().trim()
                if (key.isBlank()) {
                    note("未填 API Key，无法继续。")
                } else {
                    val baseUrl = preset.resolveBaseUrl(accountId)
                    when (preset.listMode) {
                        FreeModelListMode.FIXED ->
                            showFreeModelPicker(preset, baseUrl, key, preset.fixedModels)
                        FreeModelListMode.LIVE ->
                            fetchFreeProviderModels(preset, baseUrl, key)
                    }
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    /** LIVE 组：用刚填的 Key 拉 /models（只读探针，不推理不计费）。 */
    private fun fetchFreeProviderModels(preset: FreeProviderPreset, baseUrl: String, key: String) {
        note("正在从 ${preset.displayName} 读取模型列表…")
        Thread {
            val result = runBlocking { GenericOpenAiApiClient().listModels(key, baseUrl) }
            runOnUiThread {
                result.onSuccess { models ->
                    if (models.isEmpty()) {
                        note("${preset.displayName} 没有返回任何模型；请确认 Key 可用，或改用手工表单填写模型 ID。")
                    } else {
                        showFreeModelPicker(preset, baseUrl, key, models.map { it.id })
                    }
                }.onFailure { e ->
                    note("读取模型列表失败：${e.message}")
                }
            }
        }.start()
    }

    /** 勾选要添加的模型（一个模型一条配置，与既有模型连接同形态）。 */
    private fun showFreeModelPicker(
        preset: FreeProviderPreset,
        baseUrl: String,
        key: String,
        models: List<String>,
    ) {
        val checked = BooleanArray(models.size)
        AlertDialog.Builder(this)
            .setTitle("${preset.displayName}：选择要添加的模型")
            .setMultiChoiceItems(models.toTypedArray(), checked) { _, which, isChecked ->
                checked[which] = isChecked
            }
            .setPositiveButton("添加所选") { _, _ ->
                val selected = models.filterIndexed { index, _ -> checked[index] }
                if (selected.isEmpty()) {
                    note("没有勾选任何模型，未添加。")
                } else {
                    saveFreeModels(preset, baseUrl, key, selected)
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    /**
     * 逐个落配置：Key 只进 Keystore（每条配置自己的 authRef），
     * 配置只存引用名 + tier=free 标记；保存后注册进引擎注册表，
     * 与手工保存同路（只存不注册要等下次启动才生效）。
     */
    private fun saveFreeModels(
        preset: FreeProviderPreset,
        baseUrl: String,
        key: String,
        models: List<String>,
    ) {
        val components = brainComponents ?: run {
            note("大脑还在加载，请稍候再添加。")
            return
        }
        val keyStore = try {
            BrainKeyStore(applicationContext)
        } catch (e: Exception) {
            note("无法打开本机 Keystore，未添加：${e.message}")
            return
        }
        Thread {
            var added = 0
            val savedConfigs = mutableListOf<BrainConfig>()
            for (model in models) {
                val label = preset.displayName + " · " + model
                // 模型名 slug 截断可能撞 id：缀 4 位哈希保唯一，且同一
                // 模型重加时稳定落回同一条配置（upsert）。
                val hash = (model.hashCode() and 0xFFFF).toString(16).padStart(4, '0')
                val brainId = BrainLoginRows.genericBrainId(label) + "-" + hash
                val authRef = BrainLoginRows.genericAuthRef(brainId)
                val config = BrainConfig(
                    brainId = brainId,
                    kind = BrainKind.MODEL_API,
                    adapterId = BrainLoginRows.GENERIC_ADAPTER_ID,
                    label = label,
                    baseUrl = baseUrl,
                    model = model,
                    authRef = authRef,
                    extra = mapOf(
                        FreeProviderPresets.EXTRA_TIER to FreeProviderPresets.TIER_FREE,
                        FreeProviderPresets.EXTRA_PRESET to preset.id,
                        ModelListRows.EXTRA_MODEL_ORIGIN to ModelListRows.ORIGIN_PRESET,
                    ),
                    fallbackBrainIds = emptyList(),
                )
                if (BrainConfigValidator.validate(config).isNotEmpty()) continue
                keyStore.putSecret(authRef, key)
                modelConfigStore.saveEntry(ModelEntry.fromBrainConfig(config))
                savedConfigs += config
                added++
            }
            runOnUiThread {
                savedConfigs.forEach { BrainAdapterRegistry.registerConfig(it) }
                refreshBrainStatus()
                if (added > 0) {
                    note("已添加 $added 个「${preset.displayName}」免费模型（Key 已存本机 Keystore）。${BrainLoginRows.GENERIC_SAVED_NOTE}")
                } else {
                    note("没有添加成功：配置校验未通过，请改用手工表单添加。")
                }
            }
        }.start()
    }

    /**
     * 自定义免费服务商（预留扩展口，2026-11-18 23:43）：名单
     * 上没有的免费服务商，用户填名称 + 地址 + 名单形态即可加，
     * 存本机后与内置预设走同一条流程。内置名单（官方核验）与
     * 自定义（用户自加）分开存储、呈现标注，不合并。
     */
    private fun promptCustomFreeProvider() {
        val nameInput = EditText(this).apply {
            hint = "服务商名称，如 某某云"
            inputType = android.text.InputType.TYPE_CLASS_TEXT or
                android.text.InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        }
        val urlInput = EditText(this).apply {
            hint = "服务地址 Base URL，如 https://api.example.com/v1"
            inputType = android.text.InputType.TYPE_CLASS_TEXT or
                android.text.InputType.TYPE_TEXT_VARIATION_URI
        }
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 8, 48, 0)
            addView(nameInput)
            addView(urlInput)
        }
        AlertDialog.Builder(this)
            .setTitle("添加自定义免费服务商")
            .setMessage("名单上没有的免费服务商可以在这里加；加完与内置预设走同一条添加流程。")
            .setView(container)
            .setPositiveButton("下一步") { _, _ ->
                val name = nameInput.text.toString().trim()
                val url = urlInput.text.toString().trim().trimEnd('/')
                if (name.isBlank() || url.isBlank()) {
                    note("名称与服务地址都要填。")
                } else if (!BrainConfigValidator.isAllowedBaseUrl(url)) {
                    note("服务地址只允许 https（本机/局域网模型可用 http）。")
                } else {
                    promptCustomFreeProviderMode(name, url)
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun promptCustomFreeProviderMode(name: String, url: String) {
        val modes = arrayOf("拉取模型列表（服务商有 /models 接口）", "固定名单（我填模型 ID）")
        AlertDialog.Builder(this)
            .setTitle("模型名单怎么来")
            .setItems(modes) { _, which ->
                if (which == 0) {
                    finishCustomFreeProvider(name, url, FreeModelListMode.LIVE, emptyList())
                } else {
                    promptCustomFreeProviderModels(name, url)
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun promptCustomFreeProviderModels(name: String, url: String) {
        val input = EditText(this).apply {
            hint = "每行一个模型 ID"
            inputType = android.text.InputType.TYPE_CLASS_TEXT or
                android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE or
                android.text.InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            minLines = 4
        }
        AlertDialog.Builder(this)
            .setTitle("固定模型名单")
            .setMessage("把这家免费可用的模型 ID 逐行填进来（以实际调用为准）。")
            .setView(input)
            .setPositiveButton("保存并继续") { _, _ ->
                val models = input.text.toString().lines().map { it.trim() }.filter { it.isNotBlank() }
                if (models.isEmpty()) {
                    note("固定名单至少填一个模型 ID。")
                } else {
                    finishCustomFreeProvider(name, url, FreeModelListMode.FIXED, models)
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun finishCustomFreeProvider(
        name: String,
        url: String,
        mode: FreeModelListMode,
        fixedModels: List<String>,
    ) {
        val store = SharedPreferencesCustomFreeProviderStore(applicationContext)
        val existingIds = (FreeProviderPresets.PRESETS.map { it.id } + store.list().map { it.id }).toSet()
        val preset = FreeProviderPreset(
            id = CustomFreeProviders.customId(name, existingIds),
            displayName = name,
            fixedModels = fixedModels,
            listMode = mode,
            baseUrlTemplate = url,
            keyHelp = "填你在这家注册好的免费 API Key（只存本机 Keystore）。",
            note = "自定义服务商：不在内置核验名单内，可用性以实际调用为准。",
        )
        store.add(preset)
        note("已保存自定义服务商「$name」，接着填 Key 添加模型。")
        promptFreeApiKey(preset, null)
    }

    /**
     * 三件套之三·自动发现（2026-11-18）：探本机（127.0.0.1）与每台
     * 已登记远程设备的常用本地模型端点（Ollama 11434 / LM Studio
     * 1234 / vLLM 8000 的 /v1/models），列出发现的模型勾选添加。
     * 设备只是来源：添加的配置不与设备建归属，删设备不删模型
     * （与 Agent 从设备添加同口径）。局域网端点多无鉴权：Key 存
     * 占位值 local 进 Keystore（服务端忽略），不假装有真 Key。
     */
    private fun discoverDeviceModels() {
        // 来源 = 本机 + 每台已登记远程设备（含其公网/远程地址）。
        val sources = mutableListOf("本机" to "127.0.0.1")
        try {
            remoteDeviceStore.listDevices().forEach { device ->
                sources += device.displayName to device.host
                // 发现不限于局域网：设备登记的公网/远程地址同样探。
                val pub = device.publicHost?.trim().orEmpty()
                if (pub.isNotBlank() && pub != device.host) {
                    sources += device.displayName to pub
                }
            }
        } catch (_: Exception) {
            // 设备清单读不到时只探本机，不把发现整体卡死。
        }
        if (sources.size <= 1) {
            probeModelSources(sources)
            return
        }
        // 先勾选、再扫描（2026-11-19，与 Agent 批量发现同口径）：
        // 默认一个都不勾，用户明确勾了哪个来源才探哪个。
        val checked = BooleanArray(sources.size) { false }
        AlertDialog.Builder(this)
            .setTitle("勾选要扫描的设备")
            .setMultiChoiceItems(
                sources.map { it.first }.toTypedArray(),
                checked,
            ) { _, which, isChecked ->
                checked[which] = isChecked
            }
            .setPositiveButton("开始扫描") { _, _ ->
                val selected = sources.filterIndexed { index, _ -> checked[index] }
                if (selected.isEmpty()) {
                    note("没有勾选任何设备，未扫描。")
                } else {
                    probeModelSources(selected)
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun probeModelSources(targets: List<Pair<String, String>>) {
        note("正在探测 ${targets.size} 个来源的模型端点…")
        Thread {
            // Triple = 来源标签（含服务名）、baseUrl、模型 ID。
            val found = mutableListOf<Triple<String, String, String>>()
            runBlocking {
                for ((sourceLabel, host) in targets) {
                    for (endpoint in DeviceModelDiscovery.probeHost(host)) {
                        for (model in endpoint.models) {
                            found += Triple(
                                "$sourceLabel · ${endpoint.serviceName}",
                                endpoint.baseUrl,
                                model,
                            )
                        }
                    }
                }
            }
            runOnUiThread {
                if (found.isEmpty()) {
                    note("没有发现模型端点：勾选的来源上都没有 Ollama / LM Studio / vLLM 在常用端口返回模型。")
                } else {
                    showDiscoveredModelsPicker(found)
                }
            }
        }.start()
    }

    private fun showDiscoveredModelsPicker(found: List<Triple<String, String, String>>) {
        val labels = found.map { "${it.first}：${it.third}" }.toTypedArray()
        val checked = BooleanArray(found.size) { true }
        AlertDialog.Builder(this)
            .setTitle("发现的模型（${found.size}）")
            .setMultiChoiceItems(labels, checked) { _, which, isChecked ->
                checked[which] = isChecked
            }
            .setPositiveButton("添加所选") { _, _ ->
                val selected = found.filterIndexed { index, _ -> checked[index] }
                if (selected.isEmpty()) {
                    note("没有勾选任何模型，未添加。")
                } else {
                    saveDiscoveredModels(selected)
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun saveDiscoveredModels(selected: List<Triple<String, String, String>>) {
        val components = brainComponents ?: run {
            note("大脑还在加载，请稍候再添加。")
            return
        }
        val keyStore = try {
            BrainKeyStore(applicationContext)
        } catch (e: Exception) {
            note("无法打开本机 Keystore，未添加：${e.message}")
            return
        }
        Thread {
            var added = 0
            val savedConfigs = mutableListOf<BrainConfig>()
            for ((sourceLabel, baseUrl, model) in selected) {
                val label = "$sourceLabel · $model"
                val hash = (model.hashCode() and 0xFFFF).toString(16).padStart(4, '0')
                val brainId = BrainLoginRows.genericBrainId(label) + "-" + hash
                val authRef = BrainLoginRows.genericAuthRef(brainId)
                val config = BrainConfig(
                    brainId = brainId,
                    kind = BrainKind.MODEL_API,
                    adapterId = BrainLoginRows.GENERIC_ADAPTER_ID,
                    label = label,
                    baseUrl = baseUrl,
                    model = model,
                    authRef = authRef,
                    extra = mapOf(
                        FreeProviderPresets.EXTRA_TIER to FreeProviderPresets.TIER_FREE,
                        "discovery" to "device",
                        ModelListRows.EXTRA_MODEL_ORIGIN to ModelListRows.ORIGIN_DEVICE_DISCOVERED,
                    ),
                    fallbackBrainIds = emptyList(),
                )
                if (BrainConfigValidator.validate(config).isNotEmpty()) continue
                keyStore.putSecret(authRef, "local")
                modelConfigStore.saveEntry(ModelEntry.fromBrainConfig(config))
                savedConfigs += config
                added++
            }
            runOnUiThread {
                savedConfigs.forEach { BrainAdapterRegistry.registerConfig(it) }
                refreshBrainStatus()
                note(
                    if (added > 0) {
                        "已添加 $added 个发现的模型。${BrainLoginRows.GENERIC_SAVED_NOTE}"
                    } else {
                        "没有添加成功：配置校验未通过。"
                    },
                )
            }
        }.start()
    }

    /**
     * 三件套之三·智能路由池选择（2026-11-18）：列出全部 MODEL_API
     * 模型连接（标注免费/付费），勾选进池；池顺序按现有顺序保留、
     * 新勾选的按列表顺序追加。切换规则：可重试失败（额度/限流/
     * 5xx）按池顺序切，401/400 不切；默认只在免费之间切，「允许
     * 付费」打开后付费才进池（定案：以免费为主、付费可选）。
     */
    private fun showRoutingPoolPicker() {
        val components = brainComponents ?: run {
            note("大脑还在加载，请稍候再设置路由池。")
            return
        }
        val store = SharedPreferencesModelRoutingStore(applicationContext)
        val settings = store.load()
        val models = modelConfigStore.listEntries().map { it.toBrainConfig() }
            .filter { it.kind == BrainKind.MODEL_API }
        if (models.isEmpty()) {
            note("还没有任何模型连接：先从预设或手工表单添加模型，再来选路由池。")
            return
        }
        val labels = models.map { config ->
            val tier = if (ModelRouting.isFree(config)) "免费" else "付费"
            "${config.label}（$tier）"
        }.toTypedArray()
        val checked = BooleanArray(models.size) { index ->
            models[index].brainId in settings.orderedBrainIds
        }
        AlertDialog.Builder(this)
            .setTitle("智能路由池（按顺序切换）")
            .setMultiChoiceItems(labels, checked) { _, which, isChecked ->
                checked[which] = isChecked
            }
            .setPositiveButton("保存") { _, _ ->
                val chosenIds = models.filterIndexed { index, _ -> checked[index] }.map { it.brainId }
                // 已在池里的保持原相对顺序，新进池的按列表顺序追加。
                val kept = settings.orderedBrainIds.filter { it in chosenIds }
                val added = chosenIds.filter { it !in kept }
                val newOrder = kept + added
                store.save(settings.copy(orderedBrainIds = newOrder))
                note(
                    if (newOrder.isEmpty()) "路由池已清空：没有模型参与自动切换。"
                    else "路由池已保存：${newOrder.size} 个模型参与切换（排在前面的先切）。",
                )
            }
            .setNegativeButton("取消", null)
            .show()
    }

    /** CLI 大脑行：身份是 cliBinary，状态取上次验证的写回值。
     * 设置清理 2（2026-11-11）：未配 CLI 二进制时整节隐藏（见
     * [BrainLoginRows.shouldShowCliSection]），不拿“未发现”占设置
     * 页；提供方只写二进制名，不加“不是模型名”之类的实现说明。 */
    private fun refreshCliRow() {
        if (!::cliBrainStatus.isInitialized) return
        val components = brainComponents ?: return
        val config = components.configStore.getConfig(BrainBootstrap.CLI_BRAIN_ID)
        if (::cliBrainSection.isInitialized) {
            cliBrainSection.visibility =
                if (BrainLoginRows.shouldShowCliSection(config)) View.VISIBLE else View.GONE
        }
        if (config == null) {
            cliBrainStatus.text = "CLI 会员额度：未配置"
            cliBrainBinary.text = "提供方：未选择"
        } else {
            cliBrainStatus.text = BrainLoginRows.cliStatusText(config)
            cliBrainBinary.text = "提供方：" +
                (config.cliBinary?.takeIf { it.isNotBlank() } ?: "未选择")
        }
    }

    /**
     * CLI“验证一次”：只在用户明确点按时调 validateCredentials()，
     * 跑一次最小真实调用，会消耗一次会员调用——按钮文案已写明，
     * 启动时、发现时绝不自动跑。结果由适配器写回
     * loginState/lastTestedAt/lastTestSummary。
     */
    private fun verifyCliBrain() {
        val components = brainComponents ?: run {
            note("大脑还在加载，请稍候再验证。")
            return
        }
        val adapter = BrainAdapterRegistry.get(BrainBootstrap.CLI_BRAIN_ID)
            as? CliMembershipBrainAdapter ?: run {
                note("CLI 大脑未注册：请重启 App 后重试。")
                return
            }
        val binary = components.configStore.getConfig(BrainBootstrap.CLI_BRAIN_ID)
            ?.cliBinary?.takeIf { it.isNotBlank() } ?: run {
                note("未选择 CLI：请先在 Agent 页添加一个 CLI Agent，再回来验证。")
                return
            }
        buttonVerifyCli.isEnabled = false
        cliBrainStatus.text = "正在验证 $binary…"
        Thread {
            val result = runBlocking { adapter.validateCredentials() }
            runOnUiThread {
                buttonVerifyCli.isEnabled = true
                refreshBrainStatus()
                result.onSuccess {
                    note("CLI 大脑验证成功：$binary 登录已确认。")
                }.onFailure { e ->
                    note("CLI 大脑验证未通过：${e.message}")
                }
            }
        }.start()
    }

    // ------------------------------------------------------------------
    // Theme / helpers
    // ------------------------------------------------------------------

    /**
     * WhereverCode C2-3-R1：主题 id 持久化在 themePrefs（KEY_THEME）里；未存过时
     * 默认浅色极简（maintainer 2026-11-10 02:40 定：第一步默认浅色极简，
     * V4.3 图第一屏 Claude 风格）。深色档 = WhereverCode 原型图深色霓虹 token 集。
     * 注意：顶栏主题按钮已删（见 bindShell），cycleTheme() 的入口已接
     * 在抽屉“界面与主题”（R2）；第二步的主题选择器 UI 不在此处。
     */
    private fun applyStoredTheme() {
        val mode = themePrefs.getString(KEY_THEME, THEME_LIGHT)
        AppCompatDelegate.setDefaultNightMode(
            when (mode) {
                THEME_LIGHT -> AppCompatDelegate.MODE_NIGHT_NO
                THEME_DARK -> AppCompatDelegate.MODE_NIGHT_YES
                else -> AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM
            },
        )
    }

    /** 当前主题名（抽屉“界面与主题”行尾显示，与 cycleTheme() 的档位文案一致）。 */
    private fun currentThemeLabel(): String = when (themePrefs.getString(KEY_THEME, THEME_LIGHT)) {
        THEME_LIGHT -> "浅色"
        THEME_DARK -> "深色"
        else -> "跟随系统"
    }

    /**
     * 打开抽屉时刷新角标：运行中任务数读任务库（后台线程），待审批数
     * 读审批门（内存字段）。任一数读不到为 null——抽屉里不显示角标，
     * 绝不伪造数字。
     */
    private fun refreshDrawerBadges() {
        val components = brainComponents
        Thread {
            val running = try {
                components?.taskStore?.listTasks(null, null)?.let { DrawerBadges.runningCount(it) }
            } catch (_: Exception) {
                null
            }
            val pending = try {
                DrawerBadges.pendingCount(toolApprovalGate.pendingApproval() != null)
            } catch (_: Exception) {
                null
            }
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                drawerView?.setBadges(DrawerBadges(runningTasks = running, pendingApprovals = pending))
            }
        }.start()
    }

    private fun cycleTheme() {
        val current = themePrefs.getString(KEY_THEME, THEME_LIGHT)
        val next = when (current) {
            THEME_SYSTEM -> THEME_LIGHT
            THEME_LIGHT -> THEME_DARK
            else -> THEME_SYSTEM
        }
        themePrefs.edit().putString(KEY_THEME, next).apply()
        applyStoredTheme()
        val label = when (next) {
            THEME_LIGHT -> "浅色"
            THEME_DARK -> "深色"
            else -> "跟随系统"
        }
        toast("主题：$label")
    }

    private fun note(message: String) {
        chatViewModel.note(message)
    }

    private fun hint(value: String): TextView = UiKit.text(this, value, 11f, R.color.text_tertiary).apply {
        setBackgroundResource(R.drawable.bg_system_note)
        setPadding(dp(12), dp(10), dp(12), dp(10))
        setLineSpacing(dp(2).toFloat(), 1f)
    }

    private fun toast(message: String) {
        // Toast 只能在主线程发：后台线程调用时转投主线程，避免
        // Looper 缺失直接崩进程（194 批量发现实证）。
        if (Looper.myLooper() != Looper.getMainLooper()) {
            runOnUiThread { toast(message) }
            return
        }
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    }

    /** 阶段 3（U1/U2）：复制文本到剪贴板（逐轮复制、复制代码、复制文件内容共用）。 */
    private fun copyToClipboard(text: String) {
        val clipboard = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText("WhereverCode", text))
        toast("已复制")
    }

    private fun dp(value: Int): Int = UiKit.dp(this, value)

    @Suppress("DEPRECATION")
    override fun onBackPressed() {
        if (onboardingView != null) {
            // 引导中返回键 = 回上一屏；欢迎页已无上一屏时走系统返回
            // （退出 Activity，不记完成，下次启动引导还会出现——这是
            // “关闭”出口；“稍后再看”才是记完成的退出）。
            if (onboardingController.back()) {
                onboardingView?.refresh()
            } else {
                super.onBackPressed()
            }
            return
        }
        if (::connectedAppsController.isInitialized &&
            connectedAppsController.root.visibility == View.VISIBLE
        ) {
            closeConnectedApps()
            return
        }
        if (drawerOpen) {
            closeDrawer()
            return
        }
        if (::consoleController.isInitialized && consoleController.handleBackToControl()) {
            return
        }
        if (infoScreenRoot != null) {
            hideInfoScreens()
            return
        }
        if (isSettingsEntry(currentEntry)) {
            onSettingsBack()
            return
        }
        if (taskDetailVisible) {
            hideTaskDetail()
            return
        }
        if (currentEntry == consoleSubpageBackTarget && consoleSubpageBackTarget != null) {
            consoleSubpageBackTarget = null
            showEntry(DrawerController.ID_CONSOLE)
            return
        }
        if (currentEntry == DrawerController.ID_PROJECTS && projectController.hasCodeOpen()) {
            projectController.closeCode()
            return
        }
        // 后退（2026-11-11，maintainer：从项目里回来有返回）：正在浏览项目
        // 文件夹树时，系统返回键先回项目列表，而不是直接跳去聊天页。
        if (currentEntry == DrawerController.ID_PROJECTS && projectController.hasTreeOpen()) {
            projectController.showProjectList()
            return
        }
        if (currentEntry == DrawerController.ID_NEW_CONVERSATION && inConversation) {
            backToSessionList()
            return
        }
        if (currentEntry != DrawerController.ID_NEW_CONVERSATION) {
            showEntry(DrawerController.ID_NEW_CONVERSATION)
            return
        }
        super.onBackPressed()
    }

    override fun onResume() {
        super.onResume()
        // 阶段 3（U4）：回前台时补一次审批 ticker（审批可能在后台到达）。
        pokeApprovalTicker()
        // №12 WS 修复：回前台时频道 feed 若在轮询兜底，立刻重试 WS，
        // 不等 45 秒重连点；断档消息由轮询游标静默补读。
        teamChannelFeed?.reconnectNow()
        // 网页席位：回前台引擎起转（席位在线），与 iOS 同口径。
        webSeatEngine.start()
        // 渲染内存守卫：回前台清 UI_HIDDEN 闲置回收豁免。
        if (webSeatEngineDelegate.isInitialized()) {
            runCatching { webSeatEngine.onForeground() }
        }
    }

    override fun onPause() {
        // 网页席位：退后台引擎停转，席位如实变「休息中」。
        webSeatEngine.stop()
        super.onPause()
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        // 渲染进程内存守卫：系统压力时回收/冻结闲置网页腿，
        // 正在提问的腿不动（策略在 WebSeatRendererMemoryPolicy）。
        if (webSeatEngineDelegate.isInitialized()) {
            runCatching { webSeatEngine.onMemoryPressure(level) }
        }
    }

    override fun onLowMemory() {
        super.onLowMemory()
        // 内存警告扫掠：回收非提问非可见网页腿。
        if (webSeatEngineDelegate.isInitialized()) {
            runCatching { webSeatEngine.handleMemoryWarning() }
        }
    }

    override fun onDestroy() {
        // The turn lives in ChatViewModel, not the Activity: detaching the
        // gate must not stop an in-flight turn during a theme/config change.
        // A permanently finishing Activity lets ViewModel.onCleared() stop it.
        approvalHandler.removeCallbacks(approvalTick)
        approvalTickerActive = false
        consoleHandler.removeCallbacks(consoleTick)
        consoleTickerActive = false
        // 控制台 WS 订阅与 ticker 同停（onDestroy 不走 stopConsoleTicker，
        // 这里直接停，避免 Activity 销毁后工作线程还连着 Hand）。
        consoleWsFeed?.stop()
        consoleWsFeed = null
        // 阶段 B：停远程任务泵（只停取新任务，不中断已在跑的一次执行）。
        remoteTaskPump?.stop()
        // P2 自动执行：停流水线泵（只停取新任务，不中断已在跑的一次调用）。
        brainComponents?.pipelineRunner?.stop()
        toolApprovalGate.detach(this)
        if (webSeatEngineDelegate.isInitialized()) {
            runCatching { webSeatEngine.shutdownForHostDestroy() }
        }
        super.onDestroy()
    }

    companion object {
        /** 任务角色名（W12）：与任务派工契约的 roles 同名。 */
        private val TASK_ROLE_NAMES = setOf("dev", "review", "pack")
        private const val KEY_ACTIVE_CHANNEL_ID = "active_channel_id"
        private const val KEY_ACTIVE_CHANNEL_ID_LOCAL = "active_channel_id_local"
        private const val KEY_ACTIVE_CHANNEL_ID_CLOUD = "active_channel_id_cloud"
        private const val KEY_CHANNEL_LAYER = "channel_layer"
        private const val KEY_THEME = "theme_mode"
        private const val KEY_ENTRY = "ui_entry"
        private const val KEY_IN_CONVERSATION = "ui_in_conversation"
        private const val KEY_TASK_DETAIL = "ui_task_detail"
        /** WhereverCode C2-3-R3：引导持久化（SharedPreferences 文件名 + 键）。 */
        private const val PREFS_ONBOARDING = "onboarding_v5"
        private const val KEY_ONBOARDING_DONE = "onboarding_completed"
        private const val PREFS_PROFILE = "profile_prefs"
        private const val KEY_PROFILE_NICKNAME = "profile_nickname"
        private const val KEY_PROFILE_EMAIL = "profile_email"
        private const val KEY_ONBOARDING_DIRECTION = "onboarding_direction"
        private const val KEY_ONBOARDING_STEP = "ui_onboarding_step"
        /** WhereverCode 按主流改（maintainer 2026-11-11）：“+”菜单网页搜索开关的持久化。 */
        private const val PREFS_CHAT = "wherevercode_chat_prefs"
        private const val KEY_WEB_SEARCH_ENABLED = "web_search_enabled"
        private const val THEME_SYSTEM = "system"
        private const val THEME_LIGHT = "light"
        private const val THEME_DARK = "dark"
    }
}
