// WhereverCode Agent — iOS
//
// Settings section pages for the unified settings home
// (unification 212, SPEC §1/§3). Each view mirrors the content of
// the Android settings block of the same name (Android's old long
// form cut into blocks by `SettingsSections`):
//
// - 仓库授权 mirrors Android's REPOS block: GitHub / GitLab /
//   Gitee authorization rows with the same texts, the same
//   已配/未配 status line and 保存授权 / 清除授权 buttons. Tokens
//   are stored only in the Keychain (Android: Keystore), never
//   shown again, exactly like the platform credential.
// - 连接管理 mirrors Android's CONNECTIONS section (REPOS +
//   TOKEN blocks): the repo authorization rows plus a platform
//   connection status summary (SPEC §3).
// - 跨端同步 / 工作区 / 自主度 mirror Android's HAND / WORKSPACE /
//   AUTONOMY blocks' texts. Where iOS has no backing store for a
//   block's controls yet, the page says so plainly instead of
//   rendering fake toggles (honest-state rule).
// - 开发者选项 mirrors Android's DEV block's 本机信息 card with
//   values read live from the device and the bundle.
// - 关于 reuses the former SettingsView 关于 section content
//   verbatim.

import SwiftUI
import UIKit

/// "1.3 (4)" — read from the bundle, never hardcoded, so the row
/// can never drift from the shipped build. (Same helper the old
/// SettingsView 关于 section used.)
enum SettingsVersionInfo {
    static var versionString: String {
        let info = Bundle.main.infoDictionary
        let short = info?["CFBundleShortVersionString"] as? String ?? "?"
        let build = info?["CFBundleVersion"] as? String ?? "?"
        return "\(short) (\(build))"
    }
}

// MARK: - 仓库授权

/// One code-host authorization block, shaped exactly like
/// Android's REPOS rows: description, 「<标题>：已配/未配」 status,
/// a password field and 保存授权 / 清除授权. The token goes to
/// the Keychain under its own account and is never displayed.
private struct RepoAuthorizationSection: View {
    let title: String
    let description: String
    let hint: String
    let store: KeychainStore

    @State private var tokenText = ""
    @State private var isSaved = false
    @State private var errorMessage: String?

    var body: some View {
        Section {
            Text(description)
                .font(.caption)
                .foregroundStyle(.secondary)
            Text("\(title)：\(isSaved ? "已配" : "未配")")
                .font(.subheadline)
                .foregroundStyle(.secondary)
            SecureField(hint, text: $tokenText)
                .textInputAutocapitalization(.never)
                .autocorrectionDisabled()
            HStack {
                Button("保存授权") {
                    save()
                }
                .disabled(tokenText.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty)
                Spacer()
                Button("清除授权", role: .destructive) {
                    clear()
                }
                .disabled(!isSaved)
            }
            if let errorMessage {
                Text(errorMessage)
                    .font(.caption)
                    .foregroundStyle(.red)
            }
        } header: { Text(title).textCase(nil) }
        .onAppear { isSaved = store.hasToken }
    }

    private func save() {
        let token = tokenText.trimmingCharacters(in: .whitespacesAndNewlines)
        do {
            try store.saveToken(token)
            tokenText = ""
            isSaved = true
            errorMessage = nil
        } catch {
            errorMessage = (error as? KeychainError)?.message ?? "保存授权失败。"
        }
    }

    private func clear() {
        do {
            try store.deleteToken()
            isSaved = false
            errorMessage = nil
        } catch {
            errorMessage = (error as? KeychainError)?.message ?? "清除授权失败。"
        }
    }
}

/// The three REPOS blocks, shared by the 仓库授权 page and the
/// 连接管理 page (Android's CONNECTIONS section contains REPOS).
private struct RepoAuthorizationSections: View {
    var body: some View {
        RepoAuthorizationSection(
            title: "GitHub 授权",
            description: "GitHub 家项目的读/写、推分支、开 PR 都用它。授权只存本机 Keychain。GitHub 网页：头像 → Settings → Developer settings → Personal access tokens，新建一个能读该仓库的 token（repo 权限），粘贴进来。",
            hint: "GitHub 授权（token），如 ghp_…",
            store: KeychainStore(service: "wherevercode.agent", account: "github-token")
        )
        RepoAuthorizationSection(
            title: "GitLab 授权",
            description: "GitLab 家项目的读/写、推分支、开合并请求都用它。授权只存本机 Keychain。GitLab 网页：头像 → Preferences → Access Tokens，新建一个 token（读仓库用 read_api，写/开合并请求用 api），粘贴进来。",
            hint: "GitLab 授权（token）",
            store: KeychainStore(service: "wherevercode.agent", account: "gitlab-token")
        )
        RepoAuthorizationSection(
            title: "Gitee 授权",
            description: "Gitee 家项目的读/写、推分支、开 PR 都用它。授权只存本机 Keychain。Gitee 网页：头像 → 个人设置 → 安全设置 → 私人令牌，新建一个能读写仓库的 token（projects 权限），粘贴进来。",
            hint: "Gitee 授权（token）",
            store: KeychainStore(service: "wherevercode.agent", account: "gitee-token")
        )
    }
}

struct RepoAuthorizationView: View {
    var body: some View {
        Form {
            RepoAuthorizationSections()
        }
        .navigationTitle("仓库授权")
    }
}

// MARK: - 连接管理

/// Android's CONNECTIONS section = REPOS + TOKEN blocks; here:
/// a platform connection status summary (SPEC §3) followed by
/// the same repo authorization blocks as the 仓库授权 page.
struct ConnectionManagementView: View {
    @ObservedObject private var appState: AppState
    @State private var showMoreWays = false
    @State private var showLocalUse = false
    @State private var showCodeEntry = false
    @State private var codePlatforms: [DiscoveredPlatform] = []
    @State private var selectedPlatform: DiscoveredPlatform?
    @State private var discovered: [DiscoveredPlatform] = []
    @State private var isDiscovering = false
    @State private var discoveryDone = false

    init(appState: AppState) {
        self.appState = appState
    }

    private var isConnectedConfigured: Bool {
        !appState.settings.platformBaseURLString.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty && appState.hasToken
    }

    private var repoSummary: String {
        let gh = KeychainStore(service: "wherevercode.agent", account: "github-token").hasToken
        let gl = KeychainStore(service: "wherevercode.agent", account: "gitlab-token").hasToken
        let gt = KeychainStore(service: "wherevercode.agent", account: "gitee-token").hasToken
        return "GitHub \(gh ? "已配" : "未配") · GitLab \(gl ? "已配" : "未配") · Gitee \(gt ? "已配" : "未配")"
    }

    var body: some View {
        Form {
            Section {
                let summary = appState.connectionSummary
                Text(summary.whereLine)
                Text(summary.reachLine)
                Text(summary.credentialLine)
                if !isConnectedConfigured {
                    Button("发现附近的平台") { Task { await runDiscovery() } }
                        .buttonStyle(.borderedProminent)
                        .disabled(isDiscovering)
                    if isDiscovering {
                        HStack {
                            ProgressView()
                            Text("正在搜索同一 Wi-Fi 下的平台…").font(.subheadline).foregroundStyle(.secondary)
                        }
                    }
                    ForEach(discovered) { platform in
                        Button {
                            selectedPlatform = platform
                        } label: {
                            VStack(alignment: .leading, spacing: 2) {
                                Text(platform.name).font(.subheadline)
                                Text(platform.baseURLString).font(.caption).foregroundStyle(.secondary)
                            }
                        }
                    }
                    if discoveryDone && discovered.isEmpty && !isDiscovering {
                        Text("同一 Wi-Fi 下没有发现平台：请确认平台已启动、手机与平台在同一网络，或用下方「更多方式」/高级设置连接。")
                            .font(.subheadline).foregroundStyle(.secondary)
                    }
                    Button("输入配对码") {
                        codePlatforms = discovered
                        showCodeEntry = true
                    }
                    .buttonStyle(.bordered)
                    Button("在本机使用") { showLocalUse = true }
                        .buttonStyle(.bordered)
                } else {
                    Button("重新检查连接") {
                        Task { await appState.refreshConnectionStatus() }
                    }
                    LabeledContent("当前频道", value: appState.settings.channelID.isEmpty ? "未选择频道" : appState.settings.channelID)
                }
            } header: { Text("连接平台").textCase(nil) }
            Section {
                Text(repoSummary)
                    .font(.subheadline)
                    .foregroundStyle(.secondary)
                NavigationLink {
                    RepoAuthorizationView()
                } label: { Text("仓库授权") }
            } header: { Text("代码仓授权").textCase(nil) }
            Section {
                Button("扫码连接") { showMoreWays = true }
                Button("粘贴配对链接") { showMoreWays = true }
            } header: { Text("更多方式").textCase(nil) }
            Section {
                NavigationLink {
                    SettingsView(appState: appState)
                } label: { Text("手动地址、凭证与令牌签发") }
                if let mcpRoute = FlagshipRoutes.route(for: "mcp") {
                    NavigationLink {
                        FlagshipRouteDestinationView(route: mcpRoute, appState: appState, chatModel: appState.chat, capabilities: AppFlagshipCapabilities(appState: appState), onNavigateRoute: { _ in })
                    } label: { Text("MCP 工具") }
                }
            } header: { Text("高级设置").textCase(nil) }
        }
        .navigationTitle("连接管理")
        .task {
            if !isConnectedConfigured && !discoveryDone && !isDiscovering {
                await runDiscovery()
            }
        }
        .sheet(isPresented: $showMoreWays) {
            NavigationStack { PairingScanView(appState: appState) }
        }
        .sheet(isPresented: $showCodeEntry) {
            NavigationStack { PairingCodeView(appState: appState, platforms: codePlatforms) }
        }
        .sheet(item: $selectedPlatform) { platform in
            NavigationStack { PairingCodeView(appState: appState, platforms: [platform]) }
        }
        .sheet(isPresented: $showLocalUse) {
            NavigationStack { LocalUseInfoView() }
        }
    }

    private func runDiscovery() async {
        guard !isDiscovering else { return }
        isDiscovering = true
        defer { isDiscovering = false; discoveryDone = true }
        discovered = await PlatformDiscovery().discover()
    }
}

// MARK: - 跨端同步

/// Android's HAND block: Hand auto-sync after app updates. iOS
/// has no Hand auto-sync setting store yet, so the page carries
/// Android's explanation text and says plainly that the switch
/// itself is not wired on iOS — no fake toggle.
struct CrossDeviceSyncView: View {
    @AppStorage("settings.handAutoSync") private var handAutoSync = false
    @State private var syncMessage: String?
    var body: some View {
        Form {
            Section {
                Toggle("自动同步 Hand", isOn: $handAutoSync)
                Text("范围声明：本轮只做本机策略持久与手动同步尝试；Hand 自动更新执行仍由设备卡「更新 Hand」承担，未声称双端自动一致。").font(.caption).foregroundStyle(.secondary)
                Button("立即同步策略") {
                    syncMessage = handAutoSync ? "已接入：开关本机持久保存。未接入：自动执行 Hand 更新（仍由设备卡「更新 Hand」手动触发），本次未执行更新、不假报成功。" : "自动同步关：未执行同步。已接入仅开关持久，未接入自动更新执行。"
                }
                if let syncMessage { Text(syncMessage).font(.caption).foregroundStyle(.secondary) }
                Text("App 更新后，已连接设备的 Hand 还是旧版，App 发新东西旧 Hand 会拒收。设备卡上有 Hand 版本与“更新 Hand”按钮；更新前先备份旧版，失败自动回滚。旧版 Hand（版本未知）不支持自更新，首次部署请走一键安装。")
                    .font(.caption)
                    .foregroundStyle(.secondary)
                Text("状态：自动同步开关已接入本机持久；「检查全部设备更新」与自动更新执行未接入（仍由设备卡手动触发），不假报已同步。")
                    .font(.caption)
                    .foregroundStyle(.secondary)
            } header: { Text("Hand 同步").textCase(nil) }
        }
        .navigationTitle("跨端同步")
    }
}

// MARK: - 工作区

/// Android's WORKSPACE block is a single status card for the
/// local workspace; on iOS projects live in the app sandbox and
/// each project's location is recorded on the project itself.
struct WorkspaceSettingsView: View {
    var body: some View {
        Form {
            Section {
                Text("本机工作区已配置")
                Text("iOS 的项目保存在本机沙盒内：新建项目时从本机文件夹选定位置（默认在 Documents 下以项目名建夹），每个项目的位置记录在项目详情的「工作区位置」里。")
                    .font(.caption)
                    .foregroundStyle(.secondary)
            } header: { Text("工作区").textCase(nil) }
        }
        .navigationTitle("工作区")
    }
}

// MARK: - 自主度

/// Android's AUTONOMY block: mode （监督 / 全权） plus initiative,
/// execution-permission and UI-freedom pickers backed by Android
/// stores. iOS has no autonomy settings store yet, so the page
/// carries Android's mode explanation verbatim and says plainly
/// that the pickers are not wired on iOS — no fake rows.
/// 自主度策略真源：执行路径读此值决定是否自动批准；默认监督。
enum AutonomyPolicy {
    static var fullEnabled: Bool { UserDefaults.standard.bool(forKey: "settings.autonomyFull") }
    static func shouldAutoApprove() -> Bool { fullEnabled }
    /// 自动批准白名单：明确登记的完整工具 ID 集合，只做精确匹配。
    /// 禁止前缀/通配匹配（read.*/get.*/query.* 之类一律不认）：
    /// 未登记工具——包括相似名、伪装名、大小写/空白变体——默认
    /// 人工审批。新增工具须在此逐个登记完整 ID 并确认只读无副作用。
    static let autoApproveToolIds: Set<String> = [
        // 工作区只读（ToolRegistry 注册表内的只读工具）
        "read_file", "list_files", "search_text",
        // 任务只读（TaskDispatchService 工具表）
        "list_tasks", "get_task", "list_my_tasks", "get_delivery_diff",
        // 频道只读（LocalPlatform 工具表）
        "agent_channel_list", "agent_channel_messages",
        "agent_channel_readers", "agent_channel_list_webhooks",
        "supervision_card", "supervision_snapshot",
    ]
    /// 高风险关键词：命中即不可绕过，全权模式也必须人工确认。
    /// 这是白名单之外的第二道闸：即使某工具被误登记进白名单，
    /// 名字含高风险词仍不自动批准。
    static let highRiskKeywords = ["delete", "remove", "pay", "transfer", "credential", "token", "secret", "deploy", "release", "merge", "push", "exec", "shell", "write", "install", "approve", "dispatch"]
    static func isHighRisk(tool: String) -> Bool {
        let t = tool.lowercased()
        return highRiskKeywords.contains { t.contains($0) }
    }
    static func isAutoApprovable(tool: String) -> Bool {
        // 精确匹配完整 ID：不做大小写折叠、不去空白、不认前缀，
        // 相似名/伪装名（如 read_files、read_file_backup、
        // READ_FILE、" read_file"）全部落人工审批。
        guard autoApproveToolIds.contains(tool) else { return false }
        guard !isHighRisk(tool: tool) else { return false }
        return true
    }
}
struct AutonomySettingsView: View {
    @AppStorage("settings.autonomyFull") private var autonomyFull = false
    var body: some View {
        Form {
            Section {
                Toggle("全权模式", isOn: $autonomyFull)
                LabeledContent("当前策略读取", value: AutonomyPolicy.shouldAutoApprove() ? "全权（自动批准）" : "监督（逐道确认）")
                Text("已接入：全权开关进入本机审批执行决策（InteractiveApprovalStore.requestApproval 读取 AutonomyPolicy）；全权只自动批准明确登记的完整工具 ID 白名单内只读工具（未登记工具默认人工审批），高风险操作（删除/支付/凭证/部署/合并/执行等）不可绕过、仍人工确认。未接入：跨端策略同步与服务端派发/采纳，未声称完成。").font(.caption).foregroundStyle(.secondary)
                Text("监督模式：plan 批准、派发确认、审查 verdict 每一道都等你点；全权模式：大脑总管自动批、自动派、自动采纳，返工上限 2 轮不变，超限升级给你。自动决定记在任务详情页“自动决定”里，可查可打回。")
                    .font(.caption)
                    .foregroundStyle(.secondary)
                Text("状态：模式（监督/全权）已接入本机审批决策；主动性 / 执行权限 / 界面自由度未接入，未声称完成。")
                    .font(.caption)
                    .foregroundStyle(.secondary)
            } header: { Text("自主度（大脑总管）").textCase(nil) }
        }
        .navigationTitle("自主度")
    }
}

// MARK: - 开发者选项

/// Android's DEV block opens with a 本机信息 card; the values
/// here are read live from the device and the bundle.
struct DeveloperOptionsView: View {
    var body: some View {
        Form {
            Section {
                LabeledContent("设备型号", value: UIDevice.current.model)
                LabeledContent("系统版本", value: "\(UIDevice.current.systemName) \(UIDevice.current.systemVersion)")
                LabeledContent("App 版本", value: SettingsVersionInfo.versionString)
                LabeledContent("Bundle ID", value: "wherevercode.agent")
            } header: { Text("本机信息").textCase(nil) }
        }
        .navigationTitle("开发者选项")
    }
}

// MARK: - 关于

/// The former SettingsView 关于 section, verbatim, as its own
/// page (Android's ABOUT block is likewise its own section).
struct AboutSettingsView: View {
    var body: some View {
        Form {
            Section {
                LabeledContent("版本", value: SettingsVersionInfo.versionString)
                LabeledContent("Bundle ID", value: "wherevercode.agent")
                LabeledContent("最低系统", value: "iOS 17.0")
                Text("可用：团队频道（读 / 发 / 实时推送）、我的任务（领取 / 汇报 / 心跳 / 交活 / 放手）、设置与连接状态、大脑管理（内置大脑种子、通用模型 API、Key 存 Keychain、模型列表实时拉取、设当前大脑）、平台令牌生成（issue_agent_token，与安卓同接口；需服务端已部署该工具且本机凭证为 owner，未部署时点生成会如实报错）。阻塞中：审批、暂停 / 恢复 / 停止、改目标与设备管理——服务端无此接口，入口处有明确标注。大脑对话可用（从侧边栏「对话」进入，与当前大脑聊）；单兵对话尚未接入，入口处有明确标注。")
                    .font(.caption)
                    .foregroundStyle(.secondary)
            } header: { Text("关于").textCase(nil) }
        }
        .navigationTitle("关于")
    }
}
