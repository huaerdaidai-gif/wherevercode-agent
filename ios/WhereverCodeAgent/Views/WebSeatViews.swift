// WhereverCode Agent — iOS
//
// 网页版 Agent 席位的管理界面（Agent 页进入）：添加席位、在内嵌
// 浏览器里登录、选它服务的频道、看它在线还是休息中。席位背后的
// 逻辑在 WebSeat.swift / WebSeatEngine.swift。

import SwiftUI
import WebKit

/// Wraps an existing WKWebView (owned by a WebSeatSession) for
/// SwiftUI. The same web view is hosted hidden by WebSeatHostView
/// and shown here for login; UIKit moves it between the two.
struct WebViewBox: UIViewRepresentable {
    let webView: WebSeatWebView
    /// Only the visible login browser may raise the keyboard;
    /// the hidden background host must never (JS focus in the
    /// page would pop the keyboard over the chat).
    var interactive: Bool = false
    func makeUIView(context: Context) -> WebSeatWebView {
        webView.keyboardAllowed = interactive
        return webView
    }
    func updateUIView(_ uiView: WebSeatWebView, context: Context) {
        uiView.keyboardAllowed = interactive
    }
    static func dismantleUIView(_ uiView: WebSeatWebView, coordinator: ()) {
        // Leaving the visible login browser (or the hidden host)
        // must never leave the seat holding the keyboard.
        uiView.keyboardAllowed = false
        uiView.resignFirstResponder()
    }
}

/// Keeps every seat's web view attached to the hierarchy so page
/// scripts keep running while the App is in the foreground.
///
/// The host MUST be full-size: Android build 246 proved on a real
/// device that a 1x1 host gives the web view a 0x0 page viewport —
/// the composer has no visible geometry and focus() never lands,
/// so the seat can never answer in the background. The host sits
/// behind the app's own UI (first child of the root ZStack),
/// nearly invisible and hit-test free; only its SIZE matters.
public struct WebSeatHostView: View {
    @ObservedObject var appState: AppState

    public init(appState: AppState) {
        self.appState = appState
    }

    public var body: some View {
        ZStack {
            if let engine = appState.webSeatEngine {
                ForEach(engine.seats.filter { $0.enabled }) { seat in
                    WebViewBox(webView: engine.session(for: seat).webView)
                }
            }
        }
        .frame(maxWidth: .infinity, maxHeight: .infinity)
        .opacity(0.01)
        .allowsHitTesting(false)
        .accessibilityHidden(true)
        .id(appState.webSeatHostGeneration)
    }
}

public struct WebSeatManagerView: View {
    @ObservedObject var appState: AppState
    @State private var loginSeat: WebSeatRecord?
    @State private var errorText: String?

    public init(appState: AppState) {
        self.appState = appState
    }

    public var body: some View {
        Group {
            if let engine = appState.webSeatEngine {
                WebSeatManagerContent(
                    appState: appState, engine: engine, loginSeat: $loginSeat)
            } else if appState.settings.mcpEndpoint == nil {
                Text("先在「设置 → 连接管理」里连接平台，网页版 Agent 才能工作。")
                    .font(.subheadline)
                    .foregroundStyle(.secondary)
                    .padding()
            } else {
                ProgressView("正在准备…")
            }
        }
        .navigationTitle("网页版 Agent")
        .task {
            appState.startWebSeats()
            await appState.refreshConnectionStatus()
        }
        .sheet(item: $loginSeat, onDismiss: { appState.bumpWebSeatHost() }) { seat in
            if let engine = appState.webSeatEngine {
                WebSeatBrowserView(engine: engine, seat: seat)
            }
        }
    }
}

private struct WebSeatManagerContent: View {
    @ObservedObject var appState: AppState
    @ObservedObject var engine: WebSeatEngine
    @Binding var loginSeat: WebSeatRecord?
    @State private var errorText: String?
    @State private var pendingDelete: WebSeatRecord?
    @State private var pendingDeleteCustom: WebSeatCustomSite?
    @State private var showCustomForm = false
    @State private var formName = ""
    @State private var formHome = ""
    @State private var platformSites: [ChannelTransport.WebSeatSiteDefinition] = []
    @State private var platformSitesError: String?
    @State private var platformSitesLoaded = false
    @State private var joiningSeatId: String?

    var body: some View {
        List {
            if let errorText {
                Section {
                    Text(errorText)
                        .font(.caption)
                        .foregroundStyle(.secondary)
                }
            }

            Section {
                if engine.seats.isEmpty {
                    Text("还没有网页版 Agent。在下面添加一个，然后在打开的网页里登录你的账号。")
                        .font(.subheadline)
                        .foregroundStyle(.secondary)
                }
                ForEach(engine.seats) { seat in
                    VStack(alignment: .leading, spacing: 6) {
                        HStack {
                            Text(seat.effectiveDisplayName)
                                .font(.subheadline.weight(.semibold))
                            Spacer()
                            Text(engine.statuses[seat.seatId]?.label ?? "休息中")
                                .font(.caption)
                                .foregroundStyle(.secondary)
                            // 271 返工：席位行常驻「…」菜单（管理/删除），
                            // 与频道/私聊统一入口，不只靠文字按钮/滑动。
                            CRUDRowMenuButton(actions: [
                                CRUDMenuAction(id: "manage", label: CRUDEntryRules.manageLabel(.seat), systemImage: "slider.horizontal.3") {
                                    loginSeat = seat
                                },
                                CRUDMenuAction(id: "delete", label: CRUDEntryRules.deleteLabel(.seat), systemImage: "trash", isDestructive: true) {
                                    pendingDelete = seat
                                },
                            ], accessibilityIdentifier: "seats.row.\(seat.seatId).crudMenu")
                        }
                        HStack(spacing: 14) {
                            Button("打开 / 登录") { loginSeat = seat }
                                .font(.caption)
                            Button("重新检测") {
                                Task {
                                    await engine.refreshLogin(seat)
                                    await engine.refreshInstances(seat)
                                }
                            }
                            .font(.caption)
                            NavigationLink("服务的频道") {
                                WebSeatChannelPicker(appState: appState, engine: engine, seat: seat)
                            }
                            .font(.caption)
                            Spacer()
                            Button("删除席位", role: .destructive) { pendingDelete = seat }
                                .font(.caption)
                                .accessibilityIdentifier("seats.row.\(seat.seatId).delete")
                        }
                        if engine.statuses[seat.seatId] == .needsToken {
                            Button("重新签发令牌") {
                                Task {
                                    if let error = await engine.provisionAndStart(seat) {
                                        errorText = error
                                    }
                                }
                            }
                            .font(.caption)
                            Text("令牌没签发下来，席位进不了频道。点上面重新签发，不用删掉重加，登录状态保留。")
                                .font(.caption2)
                                .foregroundStyle(.secondary)
                        }
                        Toggle("启用", isOn: Binding(
                            get: { seat.enabled },
                            set: { engine.setEnabled(seat, enabled: $0) }))
                            .font(.caption)
                        if seat.requiresLiveVerification {
                            HStack(spacing: 10) {
                                Text(seat.isGenericDriver ? "自定义站点 · 通用驱动" : "专用驱动 · 待实测")
                                    .font(.caption2)
                                    .foregroundStyle(.secondary)
                                Text("登录 \(seat.verifiedLogin ? "✓" : "…")").font(.caption2)
                                Text("发送 \(seat.verifiedSend ? "✓" : "…")").font(.caption2)
                                Text("抽取 \(seat.verifiedExtract ? "✓" : "…")").font(.caption2)
                                Text("完成 \(seat.verifiedCompletion ? "✓" : "…")").font(.caption2)
                            }
                            if seat.verificationReady {
                                Text("已通过实测，可以自动应答。")
                                    .font(.caption2)
                                    .foregroundStyle(.secondary)
                            } else {
                                Button("实测验证（一轮真实收发）") {
                                    Task {
                                        if let error = await engine.verifyGenericSeat(seat) {
                                            errorText = error
                                        }
                                    }
                                }
                                .font(.caption)
                                Text("先在上面「打开 / 登录」里登录，再点实测。未通过实测前只观察、不自动应答。")
                                    .font(.caption2)
                                    .foregroundStyle(.secondary)
                            }
                        }
                        if !seat.dutyError.isEmpty {
                            Text("当值设置失败：\(seat.dutyError)")
                                .font(.caption2)
                                .foregroundStyle(.red)
                        }
                        Text("身份 \(seat.effectivePlatformAgentId)\(seat.accountLabel.isEmpty ? "" : " · \(seat.accountLabel)") · 职责 \(seat.dutyRole == "dev" ? "开发" : seat.dutyRole == "chat" ? "聊天" : "审查")")
                            .font(.caption2)
                            .foregroundStyle(.secondary)
                        if let list = engine.instances[seat.seatId], !list.isEmpty {
                            VStack(alignment: .leading, spacing: 3) {
                                Text("在岗设备")
                                    .font(.caption.weight(.semibold))
                                    .foregroundStyle(.secondary)
                                ForEach(list, id: \.instanceId) { inst in
                                    HStack(spacing: 6) {
                                        Text(inst.alias.isEmpty ? inst.instanceId : inst.alias)
                                            .font(.caption)
                                        if inst.isActive {
                                            Text("当值").font(.caption2).foregroundStyle(.blue)
                                        }
                                        if inst.instanceId == seat.seatId {
                                            Text("这台设备")
                                                .font(.caption2)
                                                .foregroundStyle(.secondary)
                                        }
                                        Spacer()
                                        if inst.answering {
                                            Text("应答中")
                                                .font(.caption2)
                                                .foregroundStyle(.blue)
                                        }
                                        Text(inst.state == "online" ? "在线" : inst.state == "background" ? "后台休眠" : "离线")
                                            .font(.caption2)
                                            .foregroundStyle(.secondary)
                                        if !inst.isActive {
                                            Button("设为当值") {
                                                Task {
                                                    errorText = await engine.setDuty(
                                                        seat, instanceId: inst.instanceId)
                                                }
                                            }
                                            .font(.caption2)
                                        }
                                    }
                                }
                                HStack {
                                    Text(engine.activeInstances[seat.seatId]?.instanceId == nil
                                         ? "当值：未设置，全部待命，不自动应答"
                                         : "当值离线时不自动切换，请手动选择")
                                        .font(.caption2)
                                        .foregroundStyle(.secondary)
                                    Spacer()
                                    if engine.activeInstances[seat.seatId]?.instanceId != nil {
                                        Button("取消当值（全部待命）") {
                                            Task {
                                                errorText = await engine.setDuty(
                                                    seat, instanceId: nil)
                                            }
                                        }
                                        .font(.caption2)
                                    }
                                }
                            }
                        } else {
                            HStack {
                                Text("当值：未拉到在岗设备")
                                    .font(.caption2).foregroundStyle(.secondary)
                                Spacer()
                                Button("设本机当值") {
                                    Task { errorText = await engine.setDuty(seat, instanceId: seat.seatId) }
                                }.font(.caption2)
                            }
                        }
                    }
                    .task { await engine.refreshInstances(seat) }
                    .swipeActions {
                        Button("删除", role: .destructive) { pendingDelete = seat }
                    }
                }
            } header: {
                Text("已添加的席位").textCase(nil)
            } footer: {
                Text("席位只在 App 打开时在线；关掉 App 就休息中，不会冒充常驻。")
            }

            Section {
                if let platformSitesError {
                    Text(platformSitesError)
                        .font(.caption)
                        .foregroundStyle(.secondary)
                    Button("重新拉取") {
                        Task { await loadPlatformSites() }
                    }
                    .font(.caption)
                } else if !platformSitesLoaded {
                    Text("正在拉取平台已有站点…")
                        .font(.subheadline)
                        .foregroundStyle(.secondary)
                } else if joinablePlatformSites.isEmpty {
                    Text("平台上没有其他设备添加的站点，或都已加入本机。")
                        .font(.subheadline)
                        .foregroundStyle(.secondary)
                }
                ForEach(joinablePlatformSites) { site in
                    HStack {
                        VStack(alignment: .leading, spacing: 3) {
                            Text(platformSiteDisplayName(site))
                                .font(.subheadline.weight(.semibold))
                            Text(platformSiteDetail(site))
                                .font(.caption2)
                                .foregroundStyle(.secondary)
                        }
                        Spacer()
                        Button("加入本机") {
                            Task { await joinPlatformSite(site) }
                        }
                        .font(.caption)
                        .disabled(joiningSeatId != nil)
                    }
                }
            } header: {
                Text("平台已有站点").textCase(nil)
            } footer: {
                Text("其他设备已添加的站点定义，加入后本机成为同一席位的实例，登录态留在本机。")
            }

            Section {
                ForEach(WebSeatPresets.all, id: \.providerId) { preset in
                    HStack {
                        Button("＋ \(preset.name)") {
                            formName = preset.name
                            formHome = preset.entryURL.absoluteString
                            showCustomForm = true
                        }
                        Spacer()
                        Text(preset.verificationLevel == "verified"
                             ? "\(preset.region) · 已实测（本机仍须四门）"
                             : preset.verificationLevel == "first_batch_unverified"
                             ? "\(preset.region) · 首批待实测"
                             : "\(preset.region) · 二批候选未实测")
                            .font(.caption2)
                            .foregroundStyle(.secondary)
                    }
                }
                ForEach(engine.customSites) { custom in
                    if engine.seats.contains(where: { $0.customSiteId == custom.id }) {
                        HStack {
                            Text(custom.displayName)
                            Text("自定义")
                                .font(.caption2)
                                .foregroundStyle(.secondary)
                            Spacer()
                            Text("已添加")
                                .font(.caption)
                                .foregroundStyle(.secondary)
                        }
                        .swipeActions {
                            Button("删除条目", role: .destructive) { pendingDeleteCustom = custom }
                        }
                    } else {
                        HStack {
                            Button("＋ 添加 \(custom.displayName)") {
                                Task {
                                    let (record, error) = await engine.addSeatForCustomSite(
                                        custom,
                                        channelIds: appState.availableChannels.filter { !$0.isDM }.map { $0.id })
                                    if let error {
                                        errorText = error
                                    } else {
                                        loginSeat = record
                                    }
                                }
                            }
                            Text("自定义")
                                .font(.caption2)
                                .foregroundStyle(.secondary)
                            Spacer()
                            Button("删除", role: .destructive) { pendingDeleteCustom = custom }
                                .font(.caption)
                        }
                    }
                }
                Button("＋ 自定义站点（填网址添加）") {
                    formName = ""; formHome = ""; showCustomForm = true
                }
            } header: {
                Text("添加席位").textCase(nil)
            } footer: {
                Text("登录在官网页面里完成，密码只输在网页里，不经过 App。添加后席位会加入你现有的全部频道，可在「服务的频道」里改。自定义站点用通用驱动：先只观察，在 App 里实测一轮真实收发通过后才开始自动应答。")
            }
        }
        .task { await loadPlatformSites() }
        .sheet(isPresented: $showCustomForm) {
            WebSeatCustomSiteForm(
                initialName: formName, initialHome: formHome
            ) { name, home, login, label, duty, dutySelf in
                Task {
                    let (record, error) = await engine.addCustomSite(
                        name: name, homeText: home, loginText: login,
                        channelIds: appState.availableChannels.filter { !$0.isDM }.map { $0.id },
                        accountLabel: label, dutyRole: duty,
                        dutySelf: dutySelf)
                    if let error {
                        errorText = error
                    } else if let record {
                        loginSeat = record
                    }
                }
            }
        }
        .confirmationDialog(
            "删除这个自定义站点？绑定它的席位会一并删除。",
            isPresented: Binding(
                get: { pendingDeleteCustom != nil },
                set: { if !$0 { pendingDeleteCustom = nil } }),
            presenting: pendingDeleteCustom
        ) { custom in
            Button("删除", role: .destructive) {
                engine.deleteCustomSite(custom)
                pendingDeleteCustom = nil
            }
            Button("取消", role: .cancel) { pendingDeleteCustom = nil }
        }
        .confirmationDialog(
            "删除这个席位？它的登录状态会一并清掉。",
            isPresented: Binding(
                get: { pendingDelete != nil },
                set: { if !$0 { pendingDelete = nil } }),
            presenting: pendingDelete
        ) { seat in
            Button("删除", role: .destructive) {
                engine.deleteSeat(seat)
                pendingDelete = nil
            }
            Button("取消", role: .cancel) { pendingDelete = nil }
        }
    }

    /// Platform definitions this device has not joined yet: a
    /// definition whose stable seat id is already a local seat's
    /// platformAgentId is the same seat, not a new one.
    private var joinablePlatformSites: [ChannelTransport.WebSeatSiteDefinition] {
        let localIds = Set(engine.seats.map { $0.platformAgentId })
        return platformSites.filter { !localIds.contains($0.seatId) }
    }

    /// Dedicated providers display canonically (ChatGPT, no
    /// 网页版 suffix) even when the platform definition still
    /// carries the legacy name.
    private func platformSiteDisplayName(
        _ site: ChannelTransport.WebSeatSiteDefinition
    ) -> String {
        let canonical = WebSeatPresets.canonicalName(
            providerId: site.providerId)
            ?? URL(string: site.entryUrl)
                .flatMap { WebSeatPresets.identify($0) }
                .flatMap { WebSeatPresets.canonicalName(providerId: $0.providerId) }
        if let canonical {
            return site.accountLabel.isEmpty
                ? canonical : "\(canonical) · \(site.accountLabel)"
        }
        return site.displayName.isEmpty ? site.name : site.displayName
    }

    private func platformSiteDetail(
        _ site: ChannelTransport.WebSeatSiteDefinition
    ) -> String {
        var parts: [String] = []
        if !site.accountLabel.isEmpty { parts.append(site.accountLabel) }
        parts.append("职责 \(site.dutyRole == "dev" ? "开发" : site.dutyRole == "chat" ? "聊天" : site.dutyRole == "review" ? "审查" : site.dutyRole)")
        return parts.joined(separator: " · ")
    }

    private func loadPlatformSites() async {
        guard let client = appState.makeMcpClient() else {
            platformSitesError = "未连接平台，无法拉取平台已有站点。"
            platformSitesLoaded = true
            return
        }
        do {
            platformSites = try await ChannelTransport(client: client).webSeatSites()
            platformSitesError = nil
        } catch {
            platformSitesError = "拉取平台已有站点失败：\(error)"
        }
        platformSitesLoaded = true
    }

    /// Join a platform definition as this device's instance of
    /// the same stable seat, through the same addCustomSite path
    /// as the form. dutySelf stays false: joining never steals
    /// duty from the device that is answering now.
    private func joinPlatformSite(
        _ site: ChannelTransport.WebSeatSiteDefinition
    ) async {
        guard joiningSeatId == nil else { return }
        joiningSeatId = site.seatId
        defer { joiningSeatId = nil }
        let (record, error) = await engine.addCustomSite(
            name: site.name.isEmpty ? site.displayName : site.name,
            homeText: site.entryUrl, loginText: site.loginUrl,
            channelIds: appState.availableChannels.filter { !$0.isDM }.map { $0.id },
            accountLabel: site.accountLabel, dutyRole: site.dutyRole,
            dutySelf: false)
        await loadPlatformSites()
        if let error {
            errorText = error
        } else if let record {
            loginSeat = record
        }
    }
}

private struct WebSeatChannelPicker: View {
    @ObservedObject var appState: AppState
    @ObservedObject var engine: WebSeatEngine
    let seat: WebSeatRecord

    /// Real channels only — DMs are not channels a seat "serves";
    /// single-chat reaches the seat through its DM automatically.
    private var serviceChannels: [ChannelInfo] {
        appState.availableChannels.filter { !$0.isDM }
    }

    var body: some View {
        List {
            if serviceChannels.isEmpty {
                Text("还没有频道列表。先打开一次频道页让列表加载出来。")
                    .font(.subheadline)
                    .foregroundStyle(.secondary)
            }
            ForEach(serviceChannels) { channel in
                Toggle(channel.name.isEmpty ? channel.id : channel.name, isOn: Binding(
                    get: { currentSeat?.channelIds.contains(channel.id) ?? false },
                    set: { on in
                        guard let current = currentSeat else { return }
                        var ids = current.channelIds
                        if on {
                            if !ids.contains(channel.id) { ids.append(channel.id) }
                        } else {
                            ids.removeAll { $0 == channel.id }
                        }
                        engine.setChannels(current, channelIds: ids)
                    }))
            }
        }
        .navigationTitle("服务的频道")
        .onAppear {
            // Clean DM ids wrongly stored as served channels.
            guard let current = currentSeat else { return }
            let dmIds = Set(appState.availableChannels.filter { $0.isDM }.map { $0.id })
            let cleaned = current.channelIds.filter { !dmIds.contains($0) }
            if cleaned != current.channelIds {
                engine.setChannels(current, channelIds: cleaned)
            }
        }
    }

    private var currentSeat: WebSeatRecord? {
        engine.seats.first { $0.seatId == seat.seatId }
    }
}

private struct WebSeatBrowserView: View {
    @ObservedObject var engine: WebSeatEngine
    let seat: WebSeatRecord
    @Environment(\.dismiss) private var dismiss

    var body: some View {
        NavigationStack {
            WebViewBox(webView: engine.session(for: seat).webView, interactive: true)
                .ignoresSafeArea(edges: .bottom)
                .navigationTitle(seat.effectiveDisplayName)
                .navigationBarTitleDisplayMode(.inline)
                .toolbar {
                    ToolbarItem(placement: .cancellationAction) {
                        Button("完成") { dismiss() }
                    }
                    ToolbarItem(placement: .primaryAction) {
                        Button("检测登录") {
                            Task { await engine.refreshLogin(seat) }
                        }
                    }
                }
                .onAppear {
                    // 串行激活存活上限 1：手动页打开前
                    // 回收其他非提问腿。
                    engine.prepareManualActivation(seat)
                    engine.session(for: seat).browserVisible = true
                    engine.session(for: seat).loadHome()
                }
                .onDisappear {
                    engine.session(for: seat).browserVisible = false
                }
        }
    }
}

/// 「已添加的 Agent」里的网页席位行（Agent 页块二，与普通 Agent 同列）：
/// 名称＋状态＋启用开关，点「管理」进管理页（登录/频道/删除都在那里）。
public struct WebSeatAddedRows: View {
    @ObservedObject var engine: WebSeatEngine
    var onOpen: () -> Void
    @State private var pendingDelete: WebSeatRecord?

    public init(engine: WebSeatEngine, onOpen: @escaping () -> Void) {
        self.engine = engine
        self.onOpen = onOpen
    }

    public var body: some View {
        ForEach(engine.seats) { seat in
            HStack {
                Image(systemName: "globe").foregroundStyle(.secondary)
                VStack(alignment: .leading, spacing: 2) {
                    Text(seat.effectiveDisplayName).font(.subheadline.weight(.semibold))
                    Text(engine.statuses[seat.seatId]?.label ?? (seat.enabled ? "休息中" : "已停用"))
                        .font(.caption).foregroundStyle(.secondary)
                }
                Spacer()
                Toggle("启用", isOn: Binding(
                    get: { seat.enabled },
                    set: { engine.setEnabled(seat, enabled: $0) }
                )).labelsHidden()
                Button("管理") { onOpen() }.font(.caption)
                Button("删除", role: .destructive) { pendingDelete = seat }
                    .font(.caption)
                    .accessibilityIdentifier("seats.added.\(seat.seatId).delete")
                // 271 返工：统一常驻「…」菜单（管理席位/删除席位）。
                CRUDRowMenuButton(actions: [
                    CRUDMenuAction(id: "manage", label: CRUDEntryRules.manageLabel(.seat), systemImage: "slider.horizontal.3") {
                        onOpen()
                    },
                    CRUDMenuAction(id: "delete", label: CRUDEntryRules.deleteLabel(.seat), systemImage: "trash", isDestructive: true) {
                        pendingDelete = seat
                    },
                ], accessibilityIdentifier: "seats.added.\(seat.seatId).crudMenu")
            }
        }
        .confirmationDialog(
            "删除这个席位？它的登录状态会一并清掉。",
            isPresented: Binding(
                get: { pendingDelete != nil },
                set: { if !$0 { pendingDelete = nil } }
            ),
            titleVisibility: .visible
        ) {
            Button("删除席位", role: .destructive) {
                if let seat = pendingDelete { engine.deleteSeat(seat) }
                pendingDelete = nil
            }
            Button("取消", role: .cancel) { pendingDelete = nil }
        }
    }
}

/// Self-service add-a-site form: name + entry URL + login URL.
/// Validation lives in WebSeatCustomSite.validated; the error
/// surfaces in the manager's error row after submit.
private struct WebSeatCustomSiteForm: View {
    var initialName: String = ""
    var initialHome: String = ""
    var onSubmit: (String, String, String, String, String, Bool) -> Void
    @Environment(\.dismiss) private var dismiss
    @State private var name = ""
    @State private var home = ""
    @State private var login = ""
    @State private var accountLabel = ""
    @State private var dutyRole = "review"
    @State private var dutySelf = false

    var body: some View {
        NavigationStack {
            Form {
                Section {
                    TextField("站点名称（如：我的助手站）", text: $name)
                } header: { Text("名称").textCase(nil) }
                Section {
                    TextField("https://example.com/chat", text: $home)
                        .keyboardType(.URL)
                        .autocorrectionDisabled()
                        .textInputAutocapitalization(.never)
                } header: { Text("入口网址").textCase(nil) } footer: {
                    Text("已知站点只预填并识别驱动；一个平台账号对应一个稳定席位，其他设备加入同一席位成为实例。")
                }
                Section {
                    TextField("可空，空着就用入口网址", text: $login)
                        .keyboardType(.URL)
                        .autocorrectionDisabled()
                        .textInputAutocapitalization(.never)
                } header: { Text("登录网址").textCase(nil) } footer: {
                    Text("登录在网页里完成，密码只输在网页里，不经过 App。")
                }
                Section {
                    TextField("如：主号 / 工作号（勿填密码）", text: $accountLabel)
                } header: { Text("账号备注").textCase(nil) } footer: {
                    Text("同一平台多个账号靠备注区分席位；站点定义跨设备同步，登录态只留本机。")
                }
                Section {
                    Picker("职责", selection: $dutyRole) {
                        Text("审查").tag("review")
                        Text("开发").tag("dev")
                        Text("聊天").tag("chat")
                    }
                    Toggle("本机当值", isOn: $dutySelf)
                } header: { Text("职责与当值").textCase(nil) } footer: {
                    Text("只有当值设备自动发送生成；未设当值则全部待命。当值离线不自动切换。")
                }
                Section {
                    Text("未实测站点先只观察：登录、发送、抽取、完成判定四门全过才自动应答。没有已验证连接器的站点只能聊天/审查回帖，不能真领单提交。")
                        .font(.caption)
                        .foregroundStyle(.secondary)
                }
            }
            .navigationTitle("自定义站点")
            .navigationBarTitleDisplayMode(.inline)
            .onAppear {
                if name.isEmpty { name = initialName }
                if home.isEmpty { home = initialHome }
            }
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button("取消") { dismiss() }
                }
                ToolbarItem(placement: .primaryAction) {
                    Button("添加") {
                        onSubmit(name, home, login, accountLabel,
                                 dutyRole, dutySelf)
                        dismiss()
                    }
                }
            }
        }
    }
}

/// 号池管理界面（与 Android `SeatPoolManager` 同构）：组、成员、额度台账、
/// 自助加入、启停和删除。服务/渠道名只来自用户自填标签。
public struct SeatPoolManagerView: View {
    @ObservedObject var appState: AppState
    @State private var groups: [SeatPoolGroup] = []
    @State private var errorText: String?
    @State private var pendingDelete: SeatPoolMember?
    @State private var pendingPoolLabel = ""
    @State private var poolLabel = ""
    @State private var alias = ""
    @State private var provider = ""
    @State private var quotaText = "100"
    @State private var workEnabled = true
    @State private var reviewEnabled = false

    private var repository: SeatPoolRepository {
        SeatPoolRepository(client: appState.makeMcpClient())
    }

    public init(appState: AppState) {
        self.appState = appState
    }

    public var body: some View {
        List {
            if let errorText {
                Section {
                    Text(errorText).font(.caption).foregroundStyle(.secondary)
                }
            }

            Section {
                if groups.isEmpty {
                    Text("还没有号池组。在下面填写号池标签并加入当前席位；平台会按标签归类成员。")
                        .font(.subheadline)
                        .foregroundStyle(.secondary)
                }
                ForEach(groups) { group in
                    SeatPoolGroupCard(
                        group: group,
                        onToggle: { label, member, enabled in
                            Task { await setEnabled(label, member: member, enabled: enabled) }
                        },
                        onDelete: { label, member in
                            pendingPoolLabel = label
                            pendingDelete = member
                        }
                    )
                }
            } header: {
                Text("号池组与成员").textCase(nil)
            } footer: {
                Text("组与成员来自平台号池台账；服务名只是用户自填标签。")
            }

            Section {
                TextField("号池标签", text: $poolLabel)
                TextField("账号名 / 别名", text: $alias)
                TextField("服务或渠道标签（自填，不填地址）", text: $provider)
                TextField("额度上限（默认 100）", text: $quotaText)
                    .keyboardType(.numberPad)
                Toggle("可承接开发任务（work）", isOn: $workEnabled)
                Toggle("可承接审查任务（review）", isOn: $reviewEnabled)
                Button("加入号池") {
                    Task { await joinPool() }
                }
            } header: {
                Text("加入号池").textCase(nil)
            } footer: {
                Text("不填写令牌、密钥、端点、URL、IP 或主机名；现有席位令牌不受影响。")
            }
        }
        .navigationTitle("号池")
        .task { await load() }
        .confirmationDialog(
            "删除这个号池成员？",
            isPresented: Binding(
                get: { pendingDelete != nil },
                set: { if !$0 { pendingDelete = nil } }
            ),
            presenting: pendingDelete
        ) { member in
            Button("删除", role: .destructive) {
                Task { await remove(pendingPoolLabel, member: member) }
            }
            Button("取消", role: .cancel) { pendingDelete = nil }
        }
    }

    private func load() async {
        do {
            groups = try await repository.listGroups()
            errorText = nil
        } catch {
            errorText = error.localizedDescription
        }
    }

    private func joinPool() async {
        let capabilities = [
            workEnabled ? "work" : nil,
            reviewEnabled ? "review" : nil,
        ].compactMap { $0 }
        let quota = Int(quotaText.trimmingCharacters(in: .whitespacesAndNewlines)) ?? 100
        do {
            try await repository.joinPool(
                poolLabel: poolLabel,
                alias: alias,
                provider: provider,
                capabilities: capabilities,
                quotaLimit: quota
            )
            poolLabel = ""
            alias = ""
            provider = ""
            quotaText = "100"
            await load()
        } catch {
            errorText = error.localizedDescription
        }
    }

    private func setEnabled(_ poolLabel: String, member: SeatPoolMember, enabled: Bool) async {
        do {
            try await repository.setMemberEnabled(poolLabel: poolLabel, memberId: member.memberId, enabled: enabled)
            await load()
        } catch {
            errorText = error.localizedDescription
        }
    }

    private func remove(_ poolLabel: String, member: SeatPoolMember) async {
        do {
            try await repository.removeMember(poolLabel: poolLabel, memberId: member.memberId)
            pendingDelete = nil
            pendingPoolLabel = ""
            await load()
        } catch {
            errorText = error.localizedDescription
        }
    }
}

private struct SeatPoolGroupCard: View {
    let group: SeatPoolGroup
    let onToggle: (String, SeatPoolMember, Bool) -> Void
    let onDelete: (String, SeatPoolMember) -> Void

    var body: some View {
        VStack(alignment: .leading, spacing: 8) {
            HStack {
                Text(group.label.isEmpty ? group.name : group.label)
                    .font(.subheadline.weight(.semibold))
                Spacer()
                Text("\(group.members.count) 位成员")
                    .font(.caption)
                    .foregroundStyle(.secondary)
            }
            if group.members.isEmpty {
                Text("暂无成员。").font(.caption).foregroundStyle(.secondary)
            } else {
                ForEach(group.members) { member in
                    SeatPoolMemberRow(
                        poolLabel: group.label,
                        member: member,
                        onToggle: onToggle,
                        onDelete: onDelete
                    )
                }
            }
        }
    }
}

private struct SeatPoolMemberRow: View {
    let poolLabel: String
    let member: SeatPoolMember
    let onToggle: (String, SeatPoolMember, Bool) -> Void
    let onDelete: (String, SeatPoolMember) -> Void

    private var title: String {
        member.alias.isEmpty ? (member.agentId.isEmpty ? member.memberId : member.agentId) : member.alias
    }

    var body: some View {
        VStack(alignment: .leading, spacing: 4) {
            Text(title).font(.caption.weight(.semibold))
            Text(detail).font(.caption).foregroundStyle(.secondary)
            HStack {
                Toggle("启用", isOn: Binding(
                    get: { !member.isDisabled },
                    set: { onToggle(poolLabel, member, $0) }
                ))
                Spacer()
                Button("删除", role: .destructive) { onDelete(poolLabel, member) }.font(.caption)
            }
        }
    }

    private var detail: String {
        var parts: [String] = []
        if !member.provider.isEmpty { parts.append("服务标签：\(member.provider)") }
        if !member.capabilities.isEmpty { parts.append("能力：\(member.capabilities.joined(separator: "、"))") }
        parts.append("额度：剩余 \(member.remainingQuota) / 上限 \(member.quotaLimit)（已用 \(member.usedQuota)）")
        parts.append("状态：\(statusText)")
        return parts.joined(separator: "\n")
    }

    private var statusText: String {
        switch member.status {
        case "active": return "可用"
        case "disabled": return "已停用"
        case "exhausted": return "额度耗尽"
        case "cooldown": return "冷却中"
        default: return member.status.isEmpty ? "未知" : member.status
        }
    }
}
