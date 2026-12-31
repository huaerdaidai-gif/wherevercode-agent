// WhereverCode Agent — iOS v1.5 Build 6 Flagship Assembly
//
// Root shell: Claude minimal home + 4-parent drawer (对话 / 工作台 / 控制台 / 设置),
// zero bottom TabBar, full PR #13 AppState capabilities preserved.

import SwiftUI
import UIKit

public enum AppTab: String, CaseIterable, Hashable {
    case chat
    case tasks
    case devices
    case settings
    case channels
    case projects
    case agents
    case console
}

@main
struct WhereverCodeAgentApp: App {
    @StateObject private var appState = AppState()
    @Environment(\.scenePhase) private var scenePhase

    var body: some Scene {
        WindowGroup {
            FlagshipShellView(appState: appState, chatModel: appState.chat)
                .overlay(alignment: .top) {
                    // Launch diagnostics: when the Rust core gate
                    // fails closed, the fixed error code is shown
                    // on the startup surface itself, not only
                    // recorded in AppState. The same status is
                    // listed in Settings 连接状态 for diagnosis.
                    if let banner = RustCoreStatusDisplay.bannerText(
                        status: appState.rustCoreStatus)
                    {
                        Text(banner)
                            .font(.subheadline.weight(.semibold))
                            .foregroundStyle(.white)
                            .multilineTextAlignment(.center)
                            .padding(.horizontal, 16)
                            .padding(.vertical, 10)
                            .frame(maxWidth: .infinity)
                            .background(Color.red.opacity(0.92))
                            .accessibilityIdentifier("rustCore.failureBanner")
                    }
                }
                .environmentObject(appState)
                .onOpenURL { url in
                    // 218 深链：wherevercode://channel/<channelId>
                    if url.scheme == "wherevercode", url.host == "channel" {
                        let id = url.path.trimmingCharacters(in: CharacterSet(charactersIn: "/"))
                        if !id.isEmpty { appState.requestOpenChannel(id) }
                    } else if url.scheme == "wherevercode", url.host == "pair" {
                        if let payload = PairingPayload.parse(url.absoluteString) {
                            Task {
                                if let err = await appState.redeemPairing(payload: payload) {
                                    appState.pairingNotice = err
                                } else {
                                    appState.pairingNotice = "已连接平台。"
                                }
                            }
                        } else {
                            appState.pairingNotice = "这不是有效的配对链接，请向管理员确认后重试。"
                        }
                    } else if url.scheme == "wherevercode", url.host == "pair-hand" {
                        if let payload = HandPairingPayload.parse(url.absoluteString) {
                            Task {
                                do {
                                    let outcome = try await HandClient.shared.autoPair(payload: payload)
                                    switch outcome.result {
                                    case .approved:
                                        let cleanName = payload.displayName.isEmpty ? outcome.hello.displayName : payload.displayName
                                        let rec = AgentRecord(
                                            agentId: outcome.hello.deviceId,
                                            displayName: cleanName,
                                            kind: .device,
                                            access: .app,
                                            baseUrl: "\(outcome.host):\(outcome.port)",
                                            authRef: "device:\(outcome.hello.deviceId):public_key",
                                            lastTestSummary: "已连接（扫码配对）",
                                            memberConnectionState: "CONNECTED",
                                            deviceId: outcome.hello.deviceId,
                                            deviceFolder: outcome.hello.agents.first?.folder ?? ""
                                        )
                                        try? LocalData.shared.agents.saveAgent(rec)
                                        appState.pairingNotice = "已成功添加并配对设备「\(cleanName)」。"
                                    case .codeExpired(let r), .codeConsumed(let r), .codeWrong(let r), .clientLocked(let r), .revoked(let r), .failed(let r):
                                        appState.pairingNotice = r
                                    case .rejected(_, let r):
                                        appState.pairingNotice = r
                                    }
                                } catch {
                                    appState.pairingNotice = "自动配对失败：\(error.localizedDescription)"
                                }
                            }
                        } else {
                            appState.pairingNotice = "这不是有效的设备配对链接，请重新生成后重试。"
                        }
                    }
                }
                .alert("配对连接", isPresented: Binding(
                    get: { appState.pairingNotice != nil },
                    set: { if !$0 { appState.pairingNotice = nil } }
                )) {
                    Button("好", role: .cancel) { appState.pairingNotice = nil }
                } message: {
                    Text(appState.pairingNotice ?? "")
                }
                .task {
                    // Rust core launch gate (fail-closed): the
                    // generated WhereverCodeBindings FFI smoke must
                    // pass before seat/channel work is armed. On
                    // failure the fixed code is surfaced and no
                    // uplink/web seats start.
                    switch RustCoreWiring.startupProbe() {
                    case .ok(let health):
                        appState.rustCoreStatus = health
                    case .failed(let code, _):
                        appState.rustCoreStatus = code
                        return
                    }
                    appState.armSeatUplink()
                    appState.startWebSeats()
                    await appState.refreshConnectionStatus()
                }
                .onChange(of: scenePhase) { _, phase in
                    // 网页席位只在前台应声：回前台重启引擎，
                    // 退后台停转、状态如实变「休息中」。
                    if phase == .active {
                        appState.startWebSeats()
                    } else if phase == .background {
                        appState.stopWebSeats()
                    }
                }
        }
    }
}

@MainActor
public final class AppState: ObservableObject {
    @Published public var settings: AppSettings {
        didSet {
            if settings.mcpEndpoint != oldValue.mcpEndpoint { resetChannelIdentity() }
            SettingsStore.save(settings)
            if seatUplinkArmed { startSeatUplinkIfConfigured() }
        }
    }

    /// 只有真正的 App 场景武装之后才拨席位连接，避免单测构造 AppState 时出网。
    private var seatUplinkArmed = false

    @Published public var selectedTab: AppTab = .chat
    @Published public private(set) var connectionStatus: PlatformConnectionStatus = .unknown
    @Published public var pairingNotice: String?
    /// Rust core (wc-bindings FFI) launch smoke result: health
    /// string on success, fixed failure code otherwise.
    @Published public var rustCoreStatus: String = "not probed"
    @Published public private(set) var availableChannels: [ChannelInfo] = []
    @Published public private(set) var channelListError: String?
    @Published public private(set) var isLoadingChannels = false

    public var onSelectRoute: ((String) -> Void)?

    public nonisolated let keychain: KeychainStore
    public let data: LocalData
    public lazy var chat = LocalChatModel(appState: self, data: data)
    public let brainConfigStore: BrainConfigStore
    public let brainKeyStore: BrainKeyStore
    @Published public private(set) var brainRegistry: BrainAdapterRegistry
    public let brainSettingsModel: BrainSettingsModel
    public let modelConfigStore: ModelConfigStore
    public let modelSettingsModel: ModelSettingsModel
    public let compositeBrainConfigStore: CompositeBrainConfigStore

    public init(
        settings: AppSettings = SettingsStore.load(),
        keychain: KeychainStore = KeychainStore(),
        data: LocalData = .shared
    ) {
        self.settings = settings
        self.keychain = keychain
        self.data = data
        let configStore = KeyValueBrainConfigStore(kv: data.kv)
        let keyStore = BrainKeyStore()
        self.brainConfigStore = configStore
        self.brainKeyStore = keyStore
        let modelStore = KeyValueModelConfigStore(kv: data.kv)
        self.modelConfigStore = modelStore
        let mModel = ModelSettingsModel(
            configStore: modelStore,
            keyStore: keyStore,
            routingStore: IndependentModelRoutingStore(),
            customProviderStore: IndependentCustomFreeProviderStore(),
            brainConfigStore: configStore,
            agentRegistryStore: data.agents
        )
        self.modelSettingsModel = mModel

        // 注入 AgentRegistryStore 引用计数依赖（保证删 Agent 时三处对称释放密钥）
        data.agents.keyStore = keyStore
        data.agents.brainConfigStore = configStore
        data.agents.modelConfigStore = modelStore

        // 启动迁移：按 ID 幂等补齐 + 一次性状态迁移
        ModelMigrationManager.runStartupMigration(
            kv: data.kv,
            brainStore: configStore,
            modelStore: modelStore
        )
        // 订阅授权目录补齐：与安卓同为 4 项（ChatGPT + Qwen/Kimi/Grok 会员）
        ModelMigrationManager.seedSubscriptionDirectory(modelStore: modelStore)
        mModel.reload()

        let composite = CompositeBrainConfigStore(modelStore: modelStore, brainStore: configStore)
        self.compositeBrainConfigStore = composite

        let brainModel = BrainSettingsModel(configStore: composite, keyStore: keyStore)
        // 会员设备码登录（Qwen / Kimi / Grok）：设置页登录动作与
        // 注册表的适配器共用同一套 manager 构造；令牌状态只存
        // Keychain，两边读到的永远一致。
        brainModel.deviceCodeManagers = BrainBootstrap.makeDeviceCodeManagers(
            keyStore: keyStore)
        KimiDeviceHeaders.deviceName = UIDevice.current.model
        self.brainSettingsModel = brainModel

        // Initialize the published property before closures capture self;
        // the live registry is assembled below once AppState is complete.
        self.brainRegistry = BrainAdapterRegistry()

        brainModel.registryProvider = { [weak self] in
            self?.brainRegistry ?? BrainAdapterRegistry()
        }
        brainModel.onConfigSaved = { [weak self] config in
            guard let self,
                  self.modelConfigStore.getConfig(modelId: config.brainId) != nil else { return }
            self.modelConfigStore.saveConfig(ModelConfig.fromBrainConfig(config))
        }
        brainModel.onConfigDeleted = { [weak self] config in
            guard let self,
                  self.modelConfigStore.getConfig(modelId: config.brainId) != nil else { return }
            self.modelConfigStore.deleteConfig(modelId: config.brainId)
            if BrainBootstrap.seedConfigFor(brainId: config.brainId) != nil {
                self.modelConfigStore.markModelDeleted(modelId: config.brainId)
            }
        }
        brainModel.onCurrentBrainChanged = { [weak self] brainId in
            guard let self else { return }
            let modelId = brainId.flatMap {
                self.modelConfigStore.getConfig(modelId: $0) == nil ? nil : $0
            }
            self.modelConfigStore.setCurrentModelId(modelId)
        }
        brainModel.museSeatChannelIDProvider = { [weak self] in
            self?.settings.channelID
        }
        brainModel.museSeatPlatformStatusProvider = { [weak self] in
            self?.museSeatPlatformStatusSummary() ?? "平台状态暂不可用。"
        }
        brainModel.onChange = { [weak self] in self?.rebuildBrainStack() }

        mModel.registryProvider = { [weak self] in
            self?.brainRegistry ?? BrainAdapterRegistry()
        }
        mModel.onChange = { [weak self] in self?.rebuildBrainStack() }
        // Initial assembly uses the same live config/channel/transport
        // providers as subsequent config changes.
        self.brainRegistry = makeBrainRegistry()

        repairCurrentBrainReference()

        // 频道三层一期·本地层：装好 App 内嵌的本地平台并把本机
        // Agent 注册表同步进去——远程平台没配全时频道走本地账本，
        // 零配置可用（见 makeChannelMcpClient）。
        LocalPlatform.install()
        syncLocalPlatformAgents()
    }

    // MARK: 网页版 Agent 席位（chat 模式，方案便签 №21）

    /// 席位记录存储（本地 kv）；席位令牌只进钥匙串（见 WebSeatStore）。
    public lazy var webSeatStore = WebSeatStore(kv: data.kv)
    @Published public private(set) var webSeatEngine: WebSeatEngine?
    @Published public private(set) var webSeatHostGeneration = 0

    /// 远程平台没配地址时返回 nil：网页席位是平台功能，没有平台
    /// 就如实不可用，不回落本地账本冒充。
    @discardableResult
    public func makeWebSeatEngine() -> WebSeatEngine? {
        if let webSeatEngine { return webSeatEngine }
        guard let endpoint = settings.mcpEndpoint else { return nil }
        let ownerId = (try? data.agents.platformAgent())??.platformAgentId ?? "app"
        let engine = WebSeatEngine(
            store: webSeatStore,
            endpoint: endpoint,
            ownerAgentId: ownerId,
            appClient: makeMcpClient(),
            agentRegistry: data.agents)
        webSeatEngine = engine
        return engine
    }

    public func startWebSeats() {
        if let engine = webSeatEngine, engine.running { return }
        makeWebSeatEngine()?.start()
    }

    public func stopWebSeats() {
        webSeatEngine?.stop()
    }

    /// 登录页关掉后，把席位 WebView 重新挂回壳里的隐藏宿主。
    public func bumpWebSeatHost() {
        webSeatHostGeneration += 1
    }

    public func rebuildBrainStack() {
        brainRegistry = makeBrainRegistry()
        repairCurrentBrainReference()
    }
    private func makeBrainRegistry() -> BrainAdapterRegistry {
        BrainBootstrap.buildRegistry(
            configStore: compositeBrainConfigStore,
            keyStore: brainKeyStore,
            museSeatAgentIDProvider: { [weak self] in
                self?.compositeBrainConfigStore
                    .getConfig(brainId: BrainBootstrap.museBrainId)?.model
            },
            museSeatChannelIDProvider: { [weak self] in
                self?.settings.channelID
            },
            museSeatChannelProvider: { [weak self] in
                self?.makeChannelTransport()
            })
    }

    private func museSeatPlatformStatusSummary() -> String {
        let channelID = settings.channelID.trimmingCharacters(in: .whitespacesAndNewlines)
        let channelLabel: String
        if channelID.isEmpty {
            channelLabel = "当前频道：未选择（请到平台设置中选择频道）"
        } else if let channel = availableChannels.first(where: { $0.id == channelID }) {
            channelLabel = "当前频道：\(channel.name)（\(channelID)）"
        } else {
            channelLabel = "当前频道：\(channelID)"
        }
        let connection = channelUsesLocalPlatform
            ? "连接状态：本机内置平台（本地频道）"
            : "连接状态：\(connectionSummary.reachLine)；\(connectionSummary.credentialLine)"
        return "\(channelLabel)\n\(connection)"
    }

    /// P0 device fix: a stale current-brain reference (e.g. the
    /// seeded "siwc-chatgpt" membership brain, whose adapter is not
    /// registered on iOS yet, or a deleted brain) made every send
    /// fail with "找不到大脑配置 siwc-chatgpt". Clear the dangling
    /// reference so the UI honestly shows "未配置大脑" and lets the
    /// user pick a brain that can actually run.
    private func repairCurrentBrainReference() {
        guard let current = compositeBrainConfigStore.currentBrainId() else { return }
        let config = brainRegistry.configFor(current) ?? compositeBrainConfigStore.getConfig(brainId: current)
        if config == nil || brainRegistry.get(config!.adapterId) == nil {
            if modelConfigStore.currentModelId() == current {
                modelConfigStore.setCurrentModelId(nil)
                modelSettingsModel.reload()
            }
            if brainConfigStore.currentBrainId() == current {
                brainConfigStore.setCurrentBrainId(nil)
                brainSettingsModel.reload()
            }
        }
    }

    public func makeBrainEngine(
        conversations: ConversationStore,
        tools: ToolRegistry,
        eventLog: EventLog,
        approvalGate: ApprovalGate
    ) -> BrainEngine {
        BrainBootstrap.buildEngine(
            configStore: compositeBrainConfigStore, registry: brainRegistry,
            conversations: conversations, tools: tools,
            eventLog: eventLog, approvalGate: approvalGate,
            memory: LocalData.shared.memoryStore,
            skillStore: LocalData.shared.skillStore)
    }

    public func goToSettings() {
        selectedTab = .settings
        onSelectRoute?("settings-root")
    }

    public nonisolated var tokenProvider: () -> String? {
        { [keychain] in try? keychain.loadToken() }
    }

    public var hasToken: Bool { keychain.hasToken }

    @Published private(set) var channelSenderID: String?
    private var channelPostIDs: Set<String> = []

    private func resetChannelIdentity() {
        channelSenderID = nil
        channelPostIDs.removeAll()
        availableChannels = []
    }

    func trackChannelPost(_ id: String) {
        guard !id.isEmpty, channelSenderID == nil else { return }
        channelPostIDs.insert(id)
    }

    func learnChannelSender(messageID: String, senderID: String) {
        guard channelPostIDs.contains(messageID), !senderID.isEmpty else { return }
        channelSenderID = senderID
        channelPostIDs.removeAll()
    }

    public func saveToken(_ token: String) throws {
        try keychain.saveToken(token)
        resetChannelIdentity()
        objectWillChange.send()
        if seatUplinkArmed { startSeatUplinkIfConfigured() }
    }

    public func deleteToken() throws {
        try keychain.deleteToken()
        resetChannelIdentity()
        objectWillChange.send()
        if seatUplinkArmed { startSeatUplinkIfConfigured() }
    }

    /// App 进入前台场景后调用。有令牌才连接：地址取席位覆盖项或平台基址，
    /// 两者都没有时用契约生产地址。无效的手填地址不拿生产地址顶上。
    public func armSeatUplink() {
        seatUplinkArmed = true
        startSeatUplinkIfConfigured()
    }

    private func startSeatUplinkIfConfigured() {
        let token = (tokenProvider() ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
        guard !token.isEmpty else {
            LocalPlatform.stopSeatUplink()
            return
        }
        let version = Bundle.main.object(forInfoDictionaryKey: "CFBundleShortVersionString") as? String ?? "0.5.1"
        let instanceId = SeatUplinkIdentity.appInstanceId()
        if let url = settings.seatWebSocketURL() {
            LocalPlatform.startSeatUplink(
                url: url, bearerToken: token, appVersion: version, appInstanceId: instanceId)
            return
        }
        let typed = settings.platformBaseURLString.trimmingCharacters(in: .whitespacesAndNewlines)
        if typed.isEmpty {
            LocalPlatform.startSeatUplink(
                url: SeatUplinkSpec.productionURL, bearerToken: token,
                appVersion: version, appInstanceId: instanceId)
        } else {
            LocalPlatform.stopSeatUplink()
        }
    }

    public var isConfigured: Bool {
        settings.validation == .ok && hasToken
    }

    public func makeMcpClient() -> McpClient? {
        guard let endpoint = settings.mcpEndpoint else { return nil }
        return McpClient(endpoint: endpoint, tokenProvider: tokenProvider)
    }

    /// 频道链路是否走本地平台（频道三层一期·本地层）：远程平台
    /// 没配全（地址或凭证任一缺失）时为真——与安卓
    /// teamChannelEndpoint 同语义，远程配全后自动优先远程。
    public var channelUsesLocalPlatform: Bool {
        !channelRemoteConfigured
    }

    /// 远程频道是否配全（平台地址有效且持有凭证）。
    public var channelRemoteConfigured: Bool {
        settings.mcpEndpoint != nil && hasToken
    }

    /// 频道是否可用（N6）：远程配全，或本地平台服务真的已装。
    /// 此前 `hasToken || channelUsesLocalPlatform` 是恒真式（无
    /// token 时后项必真），未配置引导页永远不可达；本地回落也
    /// 不得在本地服务没装起来时冒充可用/正在连接。与安卓
    /// teamChannelEndpoint 同口径：本地服务为 null 才落未配置态。
    public var channelAvailable: Bool {
        Self.channelAvailable(
            remoteConfigured: channelRemoteConfigured,
            localInstalled: LocalPlatform.isInstalled)
    }

    public nonisolated static func channelAvailable(remoteConfigured: Bool, localInstalled: Bool) -> Bool {
        remoteConfigured || localInstalled
    }

    /// 频道专用的 MCP 客户端：远程配全走远程，否则回落本地平台
    /// （进程内直达本地账本，不经网络、不填地址、不要令牌）。
    /// 任务/签发等其他链路仍走 makeMcpClient 的远程口径不变。
    public func makeChannelMcpClient() -> McpClient? {
        if !channelUsesLocalPlatform {
            return makeMcpClient()
        }
        LocalPlatform.install()
        syncLocalPlatformAgents()
        return McpClient(
            endpoint: LocalPlatform.localEndpoint,
            tokenProvider: { LocalPlatform.localToken },
            localHandler: LocalPlatform.handleMcpRequest
        )
    }

    /// 把本机 Agent 注册表同步进本地平台（本地频道的加成员/私聊候选以它为准）。
    public func syncLocalPlatformAgents() {
        guard let service = LocalPlatform.serviceOrNull() else { return }
        service.registerAgent(agentId: LocalPlatform.appAgentID, agentName: LocalPlatform.appAgentName)
        if let records = try? data.agents.listAgents() {
            for record in records {
                // 任务角色（W12）：注册表 capabilities 里写了
                // dev/review/pack 的即为任务角色，pack 递代码链路由此点亮。
                service.registerAgent(
                    agentId: record.agentId,
                    agentName: record.displayName,
                    roles: record.capabilities.filter { Self.taskRoleNames.contains($0) })
            }
        }
    }

    /// 任务角色名（W12）：与任务派工契约的 roles 同名。
    private static let taskRoleNames: Set<String> = ["dev", "review", "pack"]

    /// 频道 WS 地址：本地模式给本地伪地址（不会真的建套接字，
    /// 推送走本地消息总线），远程模式用设置里派生的地址。
    public func channelWebSocketURL(channelID: String) -> URL? {
        if channelUsesLocalPlatform {
            return LocalPlatform.localWebSocketURL(channelID: channelID)
        }
        return settings.channelWebSocketURL(channelID: channelID)
    }

    public func loadChannels() async {
        guard let transport = makeChannelTransport() else {
            channelListError = "平台地址无效，读不到频道列表。"
            return
        }
        isLoadingChannels = true
        defer { isLoadingChannels = false }
        do {
            let channels = try await transport.listChannels()
            availableChannels = channels
            channelListError = nil
            let resolved = ChannelSelection.resolvedChannelID(
                channels: channels, current: settings.channelID
            )
            if resolved != settings.channelID {
                settings.channelID = resolved
            }
        } catch {
            channelListError = (error as? McpError)?.message ?? "加载频道失败。"
        }
    }

    public func selectChannel(_ channelID: String) {
        settings.channelID = channelID
    }

    // MARK: - 频道深链（218：路由带 channelId）

    /// 待打开的频道 ID：由深链 URL、App 内跳转或冷启动恢复写入，
    /// 频道页（ChannelsHomeView）在列表就绪后消费。同步持久化，
    /// 使冷启动、后台恢复、登录恢复后仍能续上这次跳转。
    @Published public var pendingChannelID: String?

    public func requestOpenChannel(_ channelID: String) {
        let id = channelID.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !id.isEmpty else { return }
        pendingChannelID = id
        UserDefaults.standard.set(id, forKey: "channel.pendingLinkID")
    }

    public func restorePendingChannelLink() {
        guard pendingChannelID == nil,
              let id = UserDefaults.standard.string(forKey: "channel.pendingLinkID"),
              !id.isEmpty else { return }
        pendingChannelID = id
    }

    public func clearPendingChannelLink() {
        pendingChannelID = nil
        UserDefaults.standard.removeObject(forKey: "channel.pendingLinkID")
    }

    /// 给指定 Agent 签发平台访问令牌，只返回一次性明文结果供界面展示与复制，
    /// 绝不覆盖本 App 自身保存在 Keychain 中的平台凭证。
    public func issuePlatformToken(
        agentId: String,
        name: String,
        issuer overrideIssuer: PlatformTokenIssuer? = nil
    ) async -> IssueTokenResult {
        let issuer: PlatformTokenIssuer
        if let overrideIssuer {
            issuer = overrideIssuer
        } else {
            guard let client = makeMcpClient() else {
                return .failed("平台地址无效：请先在上方填写并保存一个 https 平台地址。")
            }
            issuer = PlatformTokenIssuer(callTool: { toolName, arguments in
                try await client.callTool(name: toolName, arguments: arguments)
            })
        }
        // 新建席位（2026-12-11）：带 display_name 签发，目标不存在时
        // 服务端同一步建号（显示名先用 agent_id），已存在时不改名、
        // 不再报 Agent 不存在。与安卓签发页同口径。
        return await issuer.issueToken(
            agentId: agentId, name: name,
            displayName: agentId.trimmingCharacters(in: .whitespacesAndNewlines))
    }

    /// 兼容旧签名：默认仅签发不覆盖本 App 自身身份；仅当显式传入
    /// `overwriteAppCredential: true` 时才写入本机 Keychain。
    public func generateAndSaveToken(
        agentId: String,
        name: String,
        overwriteAppCredential: Bool = false,
        issuer overrideIssuer: PlatformTokenIssuer? = nil
    ) async -> IssueTokenResult {
        let result = await issuePlatformToken(agentId: agentId, name: name, issuer: overrideIssuer)
        guard overwriteAppCredential, case .issued(let token, _, _, _) = result else {
            return result
        }
        do {
            try saveToken(token)
        } catch {
            return .failed("Token 已签发，但存入 Keychain 失败：请稍后重试。")
        }
        await refreshConnectionStatus()
        return result
    }

    public func makeChannelTransport() -> ChannelTransport? {
        guard let client = makeChannelMcpClient() else { return nil }
        return ChannelTransport(client: client)
    }

    public func makeTaskService() -> TaskService? {
        guard let client = makeMcpClient() else { return nil }
        return TaskService(client: client)
    }

    public var connectionSummary: PlatformConnectionSummary {
        PlatformConnectionSummary(address: settings.platformBaseURLString, hasToken: hasToken, status: connectionStatus)
    }

    public func redeemPairing(payload: PairingPayload) async -> String? {
        let client = PairingRedeemClient()
        let result = await client.redeem(baseURLString: payload.baseURLString, code: payload.code)
        switch result {
        case .failure(let err):
            return err.message
        case .success(let value):
            var newSettings = settings
            newSettings.platformBaseURLString = payload.baseURLString
            settings = newSettings
            do {
                try saveToken(value.token)
            } catch {
                return "平台已发凭证，但存入本机失败，请重试扫码连接。"
            }
            await refreshConnectionStatus()
            return nil
        }
    }

    /// Redeem a typed pairing code against a discovered platform.
    /// Same endpoint and token handling as redeemPairing (scan/link).
    public func redeemPairingCode(baseURLString: String, code: String) async -> String? {
        if let err = PairingCodeInput.validate(code) { return err }
        let client = PairingRedeemClient()
        let result = await client.redeem(baseURLString: baseURLString, code: code.trimmingCharacters(in: .whitespacesAndNewlines))
        switch result {
        case .failure(let err):
            return err.message
        case .success(let value):
            var newSettings = settings
            newSettings.platformBaseURLString = baseURLString
            settings = newSettings
            do {
                try saveToken(value.token)
            } catch {
                return "平台已发凭证，但存入本机失败，请重试。"
            }
            await refreshConnectionStatus()
            return nil
        }
    }

    public func refreshConnectionStatus() async {
        guard settings.validation == .ok else {
            switch settings.validation {
            case .missingBaseURL:
                connectionStatus = .notConfigured("还没有填写平台地址。")
            case .invalidBaseURL(let detail):
                connectionStatus = .notConfigured(detail)
            case .missingChannelID:
                connectionStatus = .notConfigured("还没有选择频道。")
            case .ok:
                break
            }
            return
        }
        guard hasToken else {
            connectionStatus = .notConfigured("还没有平台凭证：在设置的「平台连接」里填入平台凭证，或在「平台令牌」里生成一个。")
            return
        }
        guard let client = makeMcpClient() else {
            connectionStatus = .notConfigured("平台地址无效：请输入 https:// 开头的完整地址。")
            return
        }
        connectionStatus = .checking
        do {
            let tools = try await client.listToolNames()
            var summary = "已连接：平台返回 \(tools.count) 个工具"
            await loadChannels()
            if channelListError == nil {
                summary += "，可见频道 \(availableChannels.count) 个"
            }
            summary += "。"
            connectionStatus = .connected(summary)
        } catch {
            connectionStatus = .failed((error as? McpError)?.message ?? "连接失败。")
        }
    }
}