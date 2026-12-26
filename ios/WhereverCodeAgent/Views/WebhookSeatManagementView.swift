// WhereverCode Agent — iOS
//
// 271：控制 → Webhook 一页（入站 / 出站双段）与席位增删改入口。
//
// 接通口径（真接口，不假装）：
// - 入站：频道选择器 + 列表 / 新建 / 删除走既有 ChannelTransport
//   的 agent_channel_create_webhook / list_webhooks /
//   delete_webhook。新建回执的 secret 只显示一次；完整入帖地址
//   本地平台用本机局域网 IPv4:监听端口 + url_path（内网监听
//   POST 该路径、HMAC 验签入帖），远程平台用已配置的平台基址
//   + url_path。
// - 出站：走服务端真工具 register_webhook_seat（owner 专用；
//   agent_id 由登记名称生成 slug，席位须已存在且启用；
//   webhook_url 未写端口时补当前内网监听端口；secret 16–200
//   字符，留空自动生成并只显示一次）。本地平台没有这个工具，
//   登记会如实报本地账本的错误，不落本地假记录。
// - 内网监听端口：LocalPlatform lan_platform.port 持久化
//   （1024–65535），保存即重启监听。
// - 席位新建接既有 issue_agent_token（经 AppState.issuePlatformToken，
//   与设置页「平台令牌」同一接口：填新 Agent ID 会自动新建席位并
//   签发，令牌只显示一次）；席位改名接既有 rename_seat_id（经
//   PlatformSupervisorProvider.renameSeatID，与监督席位详情同一
//   接口）；席位删除接 delete_seat（机主专用，二次确认后软删除
//   并撤销令牌，历史保留）。

import SwiftUI
import UIKit

// MARK: - Webhook 页（控制 → Webhook）

public struct WebhookManagementView: View {
    @ObservedObject public var appState: AppState
    @Environment(\.dismiss) private var dismiss
    @State private var registerDirection: WebhookDirection?
    @State private var channels: [ChannelInfo] = []
    @State private var selectedChannelID = ""
    @State private var hooks: [InboundHookRow] = []
    @State private var isLoading = false
    @State private var errorText: String?
    @State private var feedbackText: String?
    @State private var createdHook: CreatedHookInfo?
    @State private var deleteTarget: InboundHookRow?
    @State private var isDeleting = false
    @State private var portText = ""
    @State private var portFeedbackText: String?
    @State private var portFeedbackIsError = false
    @State private var lanRunning = false

    public static let inboundTitle = "入站 Webhook"
    public static let outboundTitle = "出站 Webhook"
    public static let inboundNotice =
        "外部系统 POST 到入帖地址即可把事件发进所选频道（请求体 JSON：text + effect_key，签名头 X-Webhook-Signature: sha256=HMAC_SHA256(key=sha256_hex(secret), body)）。secret 只在新建时显示一次，库里只存哈希，丢了只能删掉重建。"
    public static let outboundNotice =
        "登记席位的出站唤醒 Webhook（服务端 register_webhook_seat，项目负责人专用）：agent_id 由登记名称生成，席位须已存在且启用；公网地址（如 Manus）不要填端口，内网地址未写端口时自动补当前内网监听端口。"

    public init(appState: AppState) {
        self.appState = appState
    }

    private struct InboundHookRow: Identifiable {
        let id: String
        let name: String
        let urlPath: String
        let createdAt: String
    }

    private struct CreatedHookInfo {
        let address: String
        let secret: String
        let signature: String
    }

    public var body: some View {
        List {
            if let feedbackText {
                Section {
                    Text(feedbackText)
                        .font(.caption)
                        .foregroundStyle(.green)
                        .textSelection(.enabled)
                }
            }
            if let errorText {
                Section {
                    Text(errorText)
                        .font(.caption)
                        .foregroundStyle(.red)
                        .textSelection(.enabled)
                }
            }

            Section(Self.inboundTitle) {
                Text(Self.inboundNotice)
                    .font(.caption)
                    .foregroundStyle(.secondary)
                if channels.isEmpty {
                    Text(isLoading ? "正在拉取频道列表…" : "暂无可用频道（未连平台且本地暂无频道）。")
                        .font(.subheadline)
                        .foregroundStyle(.secondary)
                } else {
                    Picker("频道", selection: $selectedChannelID) {
                        ForEach(channels) { channel in
                            Text(channel.displayName).tag(channel.id)
                        }
                    }
                    .accessibilityIdentifier("webhook.channelPicker")
                    .onChange(of: selectedChannelID) { _, _ in
                        createdHook = nil
                        Task { await loadHooks() }
                    }
                }
                if isLoading && hooks.isEmpty {
                    HStack {
                        Spacer()
                        ProgressView()
                        Spacer()
                    }
                } else if hooks.isEmpty {
                    Text("所选频道暂无已登记的入站 Webhook。")
                        .font(.subheadline)
                        .foregroundStyle(.secondary)
                } else {
                    ForEach(hooks) { hook in
                        VStack(alignment: .leading, spacing: 4) {
                            Text(hook.name.isEmpty ? hook.id : hook.name)
                                .font(.subheadline.weight(.semibold))
                            Text(fullAddress(urlPath: hook.urlPath))
                                .font(.caption)
                                .foregroundStyle(.secondary)
                                .textSelection(.enabled)
                            if !hook.createdAt.isEmpty {
                                Text("建于 \(hook.createdAt)")
                                    .font(.caption2)
                                    .foregroundStyle(.secondary)
                            }
                            HStack(spacing: 16) {
                                Button {
                                    UIPasteboard.general.string = fullAddress(urlPath: hook.urlPath)
                                    feedbackText = "入帖地址已复制。"
                                } label: {
                                    Label("复制地址", systemImage: "doc.on.doc")
                                        .font(.caption)
                                }
                                Button(role: .destructive) {
                                    deleteTarget = hook
                                } label: {
                                    Label("删除", systemImage: "trash")
                                        .font(.caption)
                                }
                                .accessibilityIdentifier("webhook.deleteInbound.\(hook.id)")
                            }
                        }
                        .padding(.vertical, 2)
                    }
                }
                if let createdHook {
                    VStack(alignment: .leading, spacing: 4) {
                        Text("新建成功，secret 只显示这一次，请立即保存：")
                            .font(.caption.weight(.semibold))
                        Text("入帖地址：\(createdHook.address)")
                            .font(.caption)
                            .textSelection(.enabled)
                        Text("secret：\(createdHook.secret)")
                            .font(.caption)
                            .textSelection(.enabled)
                        if !createdHook.signature.isEmpty {
                            Text(createdHook.signature)
                                .font(.caption2)
                                .foregroundStyle(.secondary)
                                .textSelection(.enabled)
                        }
                        HStack(spacing: 16) {
                            Button {
                                UIPasteboard.general.string = createdHook.address
                            } label: {
                                Label("复制地址", systemImage: "doc.on.doc").font(.caption)
                            }
                            Button {
                                UIPasteboard.general.string = createdHook.secret
                            } label: {
                                Label("复制 secret", systemImage: "key").font(.caption)
                            }
                        }
                    }
                    .padding(.vertical, 2)
                }
                Button {
                    registerDirection = .inbound
                } label: {
                    Label("登记入站 Webhook", systemImage: "arrow.down.circle")
                }
                .disabled(selectedChannelID.isEmpty)
                .accessibilityIdentifier("webhook.registerInbound")
            }

            Section("内网监听") {
                LabeledContent("服务状态", value: lanRunning ? "运行中" : "未开启")
                if let ip = LocalPlatform.lanIPv4Address() {
                    LabeledContent("本机局域网地址", value: "\(ip):\(LocalPlatform.lanPort())")
                } else {
                    Text("本机局域网 IPv4 读取失败（未连 Wi-Fi？），入帖地址暂时只能显示路径。")
                        .font(.caption)
                        .foregroundStyle(.orange)
                }
                HStack {
                    TextField("监听端口（1024–65535）", text: $portText)
                        .keyboardType(.numberPad)
                        .autocorrectionDisabled()
                        .accessibilityIdentifier("webhook.lanPort")
                    Button("保存端口") { savePort() }
                        .accessibilityIdentifier("webhook.saveLanPort")
                }
                if let portFeedbackText {
                    Text(portFeedbackText)
                        .font(.caption)
                        .foregroundStyle(portFeedbackIsError ? Color.red : Color.green)
                }
                Button(lanRunning ? "关闭内网服务" : "开启内网服务") {
                    toggleLanService()
                }
                .accessibilityIdentifier("webhook.toggleLanService")
                Text("本地频道的入帖地址用上面的局域网 IPv4 与端口；保存端口后监听立即以新端口重启，旧地址随即失效。iOS 仅前台可用，App 退后台服务即不可达。")
                    .font(.caption)
                    .foregroundStyle(.secondary)
            }

            Section(Self.outboundTitle) {
                Text(Self.outboundNotice)
                    .font(.caption)
                    .foregroundStyle(.secondary)
                Button {
                    registerDirection = .outbound
                } label: {
                    Label("登记出站 Webhook", systemImage: "arrow.up.circle")
                }
                .accessibilityIdentifier("webhook.registerOutbound")
            }
        }
        .navigationTitle("Webhook")
        .navigationBarTitleDisplayMode(.inline)
        .toolbar {
            ToolbarItem(placement: .topBarTrailing) {
                Button("完成") { dismiss() }
                    .accessibilityIdentifier("webhook.done")
            }
        }
        .refreshable { await loadChannelsAndHooks() }
        .task {
            portText = String(LocalPlatform.lanPort())
            lanRunning = LocalPlatform.lanServerRunning()
            await loadChannelsAndHooks()
        }
        .sheet(item: $registerDirection) { direction in
            WebhookRegisterFormView(
                appState: appState,
                direction: direction,
                channelID: selectedChannelID,
                channelName: channels.first { $0.id == selectedChannelID }?.displayName ?? ""
            ) { outcome in
                switch outcome {
                case .inboundCreated(let result):
                    let urlPath = result["url_path"] as? String ?? ""
                    createdHook = CreatedHookInfo(
                        address: fullAddress(urlPath: urlPath),
                        secret: result["secret"] as? String ?? "",
                        signature: result["signature"] as? String ?? "")
                    feedbackText = nil
                    errorText = nil
                    Task { await loadHooks() }
                case .outboundRegistered(let message):
                    feedbackText = message
                    errorText = nil
                }
            }
        }
        .alert("删除入站 Webhook", isPresented: Binding(
            get: { deleteTarget != nil },
            set: { if !$0 && !isDeleting { deleteTarget = nil } }
        )) {
            Button("取消", role: .cancel) { deleteTarget = nil }
                .disabled(isDeleting)
            Button(isDeleting ? "删除中…" : "确认删除", role: .destructive) {
                if let hook = deleteTarget {
                    Task { await deleteHook(hook) }
                }
            }
            .disabled(isDeleting)
            .accessibilityIdentifier("webhook.deleteInboundConfirm")
        } message: {
            Text(deleteTarget.map {
                "确认删除「\($0.name.isEmpty ? $0.id : $0.name)」？删除后该入帖地址与 secret 立即失效。"
            } ?? "")
        }
    }

    /// 完整入帖地址：本地平台用局域网 IPv4:监听端口，远程平台用
    /// 已配置的平台基址；都拼服务端回的 url_path。
    private func fullAddress(urlPath: String) -> String {
        let path = urlPath.isEmpty ? LocalChannelService.webhookPathPrefix : urlPath
        if appState.channelUsesLocalPlatform {
            guard let ip = LocalPlatform.lanIPv4Address() else {
                return "\(path)（端口 \(LocalPlatform.lanPort())，局域网 IPv4 读取失败）"
            }
            return "http://\(ip):\(LocalPlatform.lanPort())\(path)"
        }
        if let base = appState.settings.validatedBaseURL {
            var text = base.absoluteString
            while text.hasSuffix("/") { text.removeLast() }
            return text + path
        }
        return path
    }

    private func loadChannelsAndHooks() async {
        guard let transport = appState.makeChannelTransport() else {
            errorText = "未配置平台连接，无法拉取频道列表。先在「设置 → 平台连接」里连接平台，或使用本地频道。"
            channels = []
            hooks = []
            return
        }
        isLoading = true
        defer { isLoading = false }
        do {
            let list = try await transport.listChannels()
                .filter { !$0.isArchived && !$0.isDM }
            channels = list
            if !list.contains(where: { $0.id == selectedChannelID }) {
                let preferred = appState.settings.channelID
                selectedChannelID = list.contains(where: { $0.id == preferred })
                    ? preferred : (list.first?.id ?? "")
            }
            errorText = nil
        } catch {
            errorText = "拉取频道失败：\((error as? McpError)?.message ?? error.localizedDescription)"
            return
        }
        await loadHooks()
    }

    private func loadHooks() async {
        guard !selectedChannelID.isEmpty,
              let transport = appState.makeChannelTransport() else {
            hooks = []
            return
        }
        isLoading = true
        defer { isLoading = false }
        do {
            let result = try await transport.listChannelWebhooks(channelID: selectedChannelID)
            let raw = result["webhooks"] as? [[String: Any]] ?? []
            hooks = raw.compactMap { item in
                guard let id = item["webhook_id"] as? String, !id.isEmpty else { return nil }
                var created = ""
                if let ts = (item["created_at"] as? NSNumber)?.doubleValue {
                    created = DateFormatter.localizedString(
                        from: Date(timeIntervalSince1970: ts),
                        dateStyle: .short, timeStyle: .short)
                }
                return InboundHookRow(
                    id: id,
                    name: item["name"] as? String ?? "",
                    urlPath: item["url_path"] as? String
                        ?? (LocalChannelService.webhookPathPrefix + id),
                    createdAt: created)
            }
            errorText = nil
        } catch {
            hooks = []
            errorText = "拉取入站 Webhook 失败：\((error as? McpError)?.message ?? error.localizedDescription)"
        }
    }

    private func deleteHook(_ hook: InboundHookRow) async {
        guard let transport = appState.makeChannelTransport() else {
            errorText = "未配置平台连接，无法删除。"
            deleteTarget = nil
            return
        }
        isDeleting = true
        defer { isDeleting = false }
        do {
            _ = try await transport.deleteChannelWebhook(
                channelID: selectedChannelID, webhookID: hook.id)
            if createdHook?.address.hasSuffix(hook.urlPath) == true {
                createdHook = nil
            }
            feedbackText = "入站 Webhook 已删除：\(hook.name.isEmpty ? hook.id : hook.name)"
            errorText = nil
            deleteTarget = nil
            await loadHooks()
        } catch {
            errorText = "删除失败：\((error as? McpError)?.message ?? error.localizedDescription)"
            deleteTarget = nil
        }
    }

    private func savePort() {
        let trimmed = portText.trimmingCharacters(in: .whitespacesAndNewlines)
        guard let port = Int(trimmed), LocalPlatform.lanPortRange.contains(port) else {
            portFeedbackText = "端口无效：请输入 1024–65535 之间的整数，未保存。"
            portFeedbackIsError = true
            return
        }
        guard LocalPlatform.setLanPort(port) else {
            portFeedbackText = "端口保存失败，未生效。"
            portFeedbackIsError = true
            return
        }
        lanRunning = LocalPlatform.lanServerRunning()
        portFeedbackText = lanRunning
            ? "端口已保存为 \(port)，内网监听已以新端口重启。"
            : "端口已保存为 \(port)，开启内网服务后按此端口监听。"
        portFeedbackIsError = false
    }

    private func toggleLanService() {
        if lanRunning {
            LocalPlatform.stopLanServer()
            UserDefaults.standard.set(false, forKey: LocalPlatform.lanServiceEnabledKey)
        } else {
            LocalPlatform.install()
            if LocalPlatform.startLanServer() {
                UserDefaults.standard.set(true, forKey: LocalPlatform.lanServiceEnabledKey)
            } else {
                errorText = "内网服务启动失败（端口 \(LocalPlatform.lanPort()) 可能被占用）。"
            }
        }
        lanRunning = LocalPlatform.lanServerRunning()
    }

    // MARK: - 出站登记的纯函数（slug / 地址补端口 / 事件范围）

    /// 登记名称 → agent_id slug：小写、字母数字保留、其余连续
    /// 字符折成单个连字符、去首尾连字符。无字母数字时返回空串。
    public static func slug(fromName name: String) -> String {
        var out = ""
        var lastWasDash = true
        for scalar in name.lowercased().unicodeScalars {
            if CharacterSet.alphanumerics.contains(scalar), scalar.isASCII {
                out.unicodeScalars.append(scalar)
                lastWasDash = false
            } else if !lastWasDash {
                out.append("-")
                lastWasDash = true
            }
        }
        while out.hasSuffix("-") { out.removeLast() }
        return String(out.prefix(120))
    }

    /// 接收地址规范化：无协议补 http://；只收 http/https 且须有
    /// 主机；未写端口时仅内网/本机地址补 defaultPort（当前内网
    /// 监听端口），公网地址（如 api.manus.im）保持默认端口，
    /// 绝不补内网端口（2026-12-12 实机：补上 18744 唤醒必失败）；
    /// 已写端口须在 1–65535。不合法返回 nil。
    public static func normalizedOutboundURL(_ raw: String, defaultPort: UInt16) -> String? {
        var text = raw.trimmingCharacters(in: .whitespacesAndNewlines)
        if text.isEmpty { return nil }
        if !text.contains("://") { text = "http://" + text }
        guard var components = URLComponents(string: text),
              let scheme = components.scheme?.lowercased(),
              scheme == "http" || scheme == "https",
              let host = components.host, !host.isEmpty,
              components.user == nil, components.password == nil else {
            return nil
        }
        if let port = components.port {
            guard (1...65535).contains(port) else { return nil }
        } else if isPrivateOrLocalHost(host) {
            components.port = Int(defaultPort)
        }
        return components.url?.absoluteString
    }

    /// 内网/本机主机判定：localhost、.local、环回/私有/链路本地
    /// IPv4 与 IPv6 环回/ULA/链路本地。只有这类地址才补内网端口。
    public static func isPrivateOrLocalHost(_ host: String) -> Bool {
        let h = host.lowercased()
        if h == "localhost" || h.hasSuffix(".local") || h == "::1" {
            return true
        }
        if h.hasPrefix("fe80:") || h.hasPrefix("fc") && h.contains(":")
            || h.hasPrefix("fd") && h.contains(":") {
            return true
        }
        let parts = h.split(separator: ".").compactMap { Int($0) }
        guard parts.count == 4, parts.allSatisfy({ (0...255).contains($0) })
        else { return false }
        switch (parts[0], parts[1]) {
        case (10, _), (127, _), (192, 168), (169, 254):
            return true
        case (172, 16...31), (100, 64...127):
            return true
        default:
            return false
        }
    }

    /// 事件范围解析：逗号/空格分隔，只收服务端四值
    /// dispatch/review/rework/mention；空 = nil（服务端默认全部）；
    /// 含无效值返回 nil 且 invalid 非空。
    public static func parseEventScopes(_ raw: String) -> (scopes: [String]?, invalid: String?) {
        let parts = raw
            .components(separatedBy: CharacterSet(charactersIn: ",，、 \t\n"))
            .map { $0.trimmingCharacters(in: .whitespaces).lowercased() }
            .filter { !$0.isEmpty }
        if parts.isEmpty { return (nil, nil) }
        let allowed: Set<String> = ["dispatch", "review", "rework", "mention"]
        if let bad = parts.first(where: { !allowed.contains($0) }) {
            return (nil, bad)
        }
        var seen: [String] = []
        for part in parts where !seen.contains(part) { seen.append(part) }
        return (seen, nil)
    }
}

public enum WebhookDirection: String, Identifiable, Sendable {
    case inbound
    case outbound

    public var id: String { rawValue }

    public var title: String {
        switch self {
        case .inbound: return "登记入站 Webhook"
        case .outbound: return "登记出站 Webhook"
        }
    }
}

/// 登记表单结果（回主页面呈现 secret / 回执并刷新列表）。
private enum WebhookRegisterOutcome {
    case inboundCreated([String: Any])
    case outboundRegistered(String)
}

/// 登记表单：入站只填名称（频道在主页面已选）；出站填名称
/// （生成 agent_id slug）、接收地址（未写端口自动补内网监听
/// 端口）、secret（留空自动生成）、事件范围。提交走真接口，
/// 失败原样显示服务端错误。
private struct WebhookRegisterFormView: View {
    @ObservedObject var appState: AppState
    let direction: WebhookDirection
    let channelID: String
    let channelName: String
    var onFinished: (WebhookRegisterOutcome) -> Void
    @Environment(\.dismiss) private var dismiss
    @State private var nameText = ""
    @State private var endpointText = ""
    @State private var secretText = ""
    @State private var eventText = ""
    @State private var isSubmitting = false
    @State private var errorText: String?

    private var trimmedName: String {
        nameText.trimmingCharacters(in: .whitespacesAndNewlines)
    }

    var body: some View {
        NavigationStack {
            Form {
                Section("登记信息") {
                    TextField("名称", text: $nameText)
                        .autocorrectionDisabled()
                    if direction == .inbound {
                        LabeledContent("频道", value: channelName.isEmpty ? channelID : channelName)
                        Text("新建后主页面会显示完整入帖地址与只出现一次的 secret。")
                            .font(.caption)
                            .foregroundStyle(.secondary)
                    } else {
                        LabeledContent(
                            "agent_id（由名称生成）",
                            value: WebhookManagementView.slug(fromName: trimmedName).isEmpty
                                ? "—" : WebhookManagementView.slug(fromName: trimmedName))
                        TextField("接收地址（如 https://api.manus.im/...，公网地址不填端口）", text: $endpointText)
                            .textInputAutocapitalization(.never)
                            .autocorrectionDisabled()
                            .keyboardType(.URL)
                        SecureField("secret（16–200 字符，留空自动生成）", text: $secretText)
                            .textInputAutocapitalization(.never)
                            .autocorrectionDisabled()
                        TextField("事件范围（dispatch,review,rework,mention，留空全部）", text: $eventText)
                            .textInputAutocapitalization(.never)
                            .autocorrectionDisabled()
                        Text(WebhookManagementView.outboundNotice)
                            .font(.caption)
                            .foregroundStyle(.secondary)
                    }
                }
                Section {
                    if isSubmitting {
                        HStack(spacing: 8) {
                            ProgressView()
                            Text("正在登记…")
                                .font(.subheadline)
                                .foregroundStyle(.secondary)
                        }
                    } else {
                        Button("提交登记") {
                            Task { await submit() }
                        }
                        .disabled(trimmedName.isEmpty)
                        .accessibilityIdentifier("webhook.submitRegister")
                    }
                    if let errorText {
                        Text(errorText)
                            .font(.caption)
                            .foregroundStyle(.red)
                            .textSelection(.enabled)
                    }
                }
            }
            .navigationTitle(direction.title)
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .topBarLeading) {
                    Button("取消") { dismiss() }
                }
            }
        }
    }

    private func submit() async {
        guard let transport = appState.makeChannelTransport() else {
            errorText = "未配置平台连接，无法登记。先在「设置 → 平台连接」里连接平台。"
            return
        }
        isSubmitting = true
        errorText = nil
        defer { isSubmitting = false }
        do {
            switch direction {
            case .inbound:
                let result = try await transport.createChannelWebhook(
                    channelID: channelID, name: trimmedName)
                onFinished(.inboundCreated(result))
                dismiss()
            case .outbound:
                let agentID = WebhookManagementView.slug(fromName: trimmedName)
                guard !agentID.isEmpty else {
                    errorText = "名称须含字母或数字，才能生成 agent_id。"
                    return
                }
                guard let url = WebhookManagementView.normalizedOutboundURL(
                    endpointText, defaultPort: LocalPlatform.lanPort()) else {
                    errorText = "接收地址无效：请填 http/https 地址并带主机名。"
                    return
                }
                let typedSecret = secretText.trimmingCharacters(in: .whitespacesAndNewlines)
                if !typedSecret.isEmpty, !(16...200).contains(typedSecret.count) {
                    errorText = "secret 须为 16–200 字符（或留空自动生成）。"
                    return
                }
                let generated = typedSecret.isEmpty
                let secret = generated
                    ? UUID().uuidString.replacingOccurrences(of: "-", with: "").lowercased()
                        + UUID().uuidString.replacingOccurrences(of: "-", with: "").lowercased()
                    : typedSecret
                let parsed = WebhookManagementView.parseEventScopes(eventText)
                if let invalid = parsed.invalid {
                    errorText = "事件范围无效：\(invalid)（只收 dispatch/review/rework/mention）。"
                    return
                }
                let result = try await transport.registerWebhookSeat(
                    agentID: agentID, webhookURL: url, secret: secret,
                    eventScopes: parsed.scopes)
                var message = "出站 Webhook 已登记：席位 \(agentID)，接收地址 \(url)。"
                if generated {
                    message += "\n自动生成的 secret（只显示这一次，请配置到接收端）：\(secret)"
                }
                let status = result.keys.sorted()
                    .map { "\($0)=\(String(describing: result[$0] ?? ""))" }
                    .joined(separator: "，")
                if !status.isEmpty {
                    message += "\n服务端回执：\(status)"
                }
                onFinished(.outboundRegistered(message))
                dismiss()
            }
        } catch {
            errorText = "登记失败：\((error as? McpError)?.message ?? error.localizedDescription)"
        }
    }
}

// MARK: - 席位增删改（控制 → 席位管理）

public struct SeatManagementView: View {
    @ObservedObject public var appState: AppState
    @Environment(\.dismiss) private var dismiss
    @State private var seats: [SupervisorSeat] = []
    @State private var isLoading = false
    @State private var loadErrorText: String?
    @State private var feedbackText: String?
    @State private var feedbackIsError = false
    @State private var showCreateSeat = false
    @State private var renameTarget: SupervisorSeat?
    @State private var deleteTarget: SupervisorSeat?
    @State private var isDeletingSeat = false

    /// 删除席位二次确认文案（机主专用 delete_seat）。
    public static let deleteConfirmNotice =
        "机主删除席位：软删除并撤销该席位令牌，任务和消息历史保留。机主席位不可删除；仍有 claimed 在途单的席位会被服务端拒绝，未领取的排队单将解绑为未指派。"
    /// 机主双身份（app / local-app）合并隐藏：不在席位管理列出，
    /// 也不可改名/删除；频道里合并为一个「机主」成员。
    public static let hiddenOwnerSeatIDs: Set<String> = ["app", "local-app"]
    public static func isHiddenOwnerSeat(_ id: String) -> Bool {
        hiddenOwnerSeatIDs.contains(id)
    }
    public static let ownerHiddenNotice = "机主身份已合并隐藏，不在此列。"
    public static let createSeatNotice =
        "填一个新的 Agent ID 会自动新建席位并签发令牌（平台 issue_agent_token，需要 owner 权限）；令牌只显示一次，请立即复制给该席位。"

    public init(appState: AppState) {
        self.appState = appState
    }

    public var body: some View {
        List {
            Section("新建席位") {
                Text(Self.createSeatNotice)
                    .font(.caption)
                    .foregroundStyle(.secondary)
                Button {
                    showCreateSeat = true
                } label: {
                    Label("新建席位", systemImage: "person.badge.plus")
                }
                .accessibilityIdentifier("seatManagement.create")
            }

            if let feedbackText {
                Section {
                    Text(feedbackText)
                        .font(.caption)
                        .foregroundStyle(feedbackIsError ? Color.red : Color.green)
                        .textSelection(.enabled)
                }
            }

            Section("现有席位") {
                Text(Self.ownerHiddenNotice)
                    .font(.caption)
                    .foregroundStyle(.secondary)
                if isLoading && seats.isEmpty {
                    HStack {
                        Spacer()
                        ProgressView()
                        Spacer()
                    }
                } else if let loadErrorText {
                    Text(loadErrorText)
                        .font(.subheadline)
                        .foregroundStyle(.red)
                } else if seats.filter({ !Self.isHiddenOwnerSeat($0.id) }).isEmpty {
                    Text("暂无席位数据（未连平台或平台暂无席位）。")
                        .font(.subheadline)
                        .foregroundStyle(.secondary)
                } else {
                    ForEach(seats.filter { !Self.isHiddenOwnerSeat($0.id) }) { seat in
                        VStack(alignment: .leading, spacing: 6) {
                            Text(seat.name.isEmpty ? seat.id : seat.name)
                                .font(.subheadline.weight(.semibold))
                            Text("ID：\(seat.id)\(seat.presenceState.map { " · \($0)" } ?? "")")
                                .font(.caption)
                                .foregroundStyle(.secondary)
                            HStack(spacing: 16) {
                                Button {
                                    renameTarget = seat
                                } label: {
                                    Label("改名", systemImage: "arrow.left.arrow.right")
                                        .font(.caption)
                                }
                                .accessibilityIdentifier("seatManagement.rename.\(seat.id)")
                                Button(role: .destructive) {
                                    deleteTarget = seat
                                } label: {
                                    Label("删除", systemImage: "trash")
                                        .font(.caption)
                                }
                                .accessibilityIdentifier("seatManagement.delete.\(seat.id)")
                            }
                        }
                        .padding(.vertical, 2)
                    }
                }
            }
        }
        .navigationTitle("席位管理")
        .navigationBarTitleDisplayMode(.inline)
        .toolbar {
            ToolbarItem(placement: .topBarTrailing) {
                Button("完成") { dismiss() }
                    .accessibilityIdentifier("seatManagement.done")
            }
        }
        .refreshable { await loadSeats() }
        .task { await loadSeats() }
        .sheet(isPresented: $showCreateSeat) {
            SeatCreateFormView(appState: appState) { message in
                feedbackText = message
                feedbackIsError = false
                Task { await loadSeats() }
            }
        }
        .sheet(item: $renameTarget) { seat in
            SeatRenameFormView(appState: appState, seat: seat) { message, isError in
                feedbackText = message
                feedbackIsError = isError
                if !isError {
                    Task { await loadSeats() }
                }
            }
        }
        .alert("删除席位", isPresented: Binding(
            get: { deleteTarget != nil },
            set: { if !$0 && !isDeletingSeat { deleteTarget = nil } }
        )) {
            Button("取消", role: .cancel) { deleteTarget = nil }
                .disabled(isDeletingSeat)
            Button(isDeletingSeat ? "删除中…" : "确认删除", role: .destructive) {
                if let seat = deleteTarget {
                    Task { await deleteSeat(seat) }
                }
            }
            .disabled(isDeletingSeat)
            .accessibilityIdentifier("seatManagement.deleteConfirm")
        } message: {
            Text(deleteTarget.map {
                "确认删除席位「\($0.name.isEmpty ? $0.id : $0.name)」（ID：\($0.id)）？\n\(Self.deleteConfirmNotice)"
            } ?? Self.deleteConfirmNotice)
        }
    }

    private func deleteSeat(_ seat: SupervisorSeat) async {
        guard let client = appState.makeChannelMcpClient() else {
            feedbackText = "未配置平台连接，无法删除席位。先在「设置 → 平台连接」里连接平台。"
            feedbackIsError = true
            deleteTarget = nil
            return
        }
        isDeletingSeat = true
        defer { isDeletingSeat = false }
        let provider = PlatformSupervisorProvider(
            client: client, channelID: appState.settings.channelID)
        do {
            try await provider.deleteSeat(agentID: seat.id)
            feedbackText = "席位已删除：\(seat.id)（令牌已撤销，历史保留）"
            feedbackIsError = false
            deleteTarget = nil
            await loadSeats()
        } catch {
            feedbackText = "删除席位失败：\((error as? McpError)?.message ?? error.localizedDescription)"
            feedbackIsError = true
            deleteTarget = nil
        }
    }

    private func loadSeats() async {
        guard let client = appState.makeChannelMcpClient() else {
            loadErrorText = "未配置平台连接，无法拉取席位列表。先在「设置 → 平台连接」里连接平台。"
            seats = []
            return
        }
        isLoading = true
        defer { isLoading = false }
        let provider = PlatformSupervisorProvider(
            client: client, channelID: appState.settings.channelID)
        do {
            let snapshot = try await provider.loadSnapshot()
            seats = snapshot.seats
            loadErrorText = nil
        } catch {
            loadErrorText = "拉取席位失败：\((error as? McpError)?.message ?? error.localizedDescription)"
        }
    }
}

/// 新建席位表单：接既有 issue_agent_token（AppState.issuePlatformToken，
/// 与设置页同一接口），令牌只显示一次并可复制，不覆盖本 App 自身凭证。
private struct SeatCreateFormView: View {
    @ObservedObject var appState: AppState
    var onCreated: (String) -> Void
    @Environment(\.dismiss) private var dismiss
    @State private var agentIDText = ""
    @State private var tokenNameText = ""
    @State private var isCreating = false
    @State private var errorText: String?
    @State private var issuedToken: String?
    @State private var issuedAgentID = ""

    var body: some View {
        NavigationStack {
            Form {
                Section("新席位") {
                    TextField("新席位 ID（Agent ID）", text: $agentIDText)
                        .textInputAutocapitalization(.never)
                        .autocorrectionDisabled()
                    TextField("令牌名称（可选）", text: $tokenNameText)
                        .autocorrectionDisabled()
                    Text(SeatManagementView.createSeatNotice)
                        .font(.caption)
                        .foregroundStyle(.secondary)
                }
                Section {
                    if isCreating {
                        HStack(spacing: 8) {
                            ProgressView()
                            Text("正在新建席位并签发…")
                                .font(.subheadline)
                                .foregroundStyle(.secondary)
                        }
                    } else {
                        Button("新建席位并签发令牌") {
                            Task { await create() }
                        }
                        .disabled(agentIDText.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty)
                        .accessibilityIdentifier("seatManagement.createSubmit")
                    }
                    if let errorText {
                        Text(errorText)
                            .font(.caption)
                            .foregroundStyle(.red)
                            .textSelection(.enabled)
                    }
                }
            }
            .navigationTitle("新建席位")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .topBarLeading) {
                    Button("取消") { dismiss() }
                }
            }
            .alert("席位已新建，令牌只显示一次", isPresented: Binding(
                get: { issuedToken != nil },
                set: { if !$0 { issuedToken = nil } }
            )) {
                Button("复制令牌") {
                    if let issuedToken {
                        UIPasteboard.general.string = issuedToken
                    }
                    issuedToken = nil
                    dismiss()
                }
                Button("我已保存", role: .cancel) {
                    issuedToken = nil
                    dismiss()
                }
            } message: {
                Text("席位 \(issuedAgentID) 的令牌：\n\(issuedToken ?? "")\n\n请立即复制保存，关闭后不再显示。")
            }
        }
    }

    private func create() async {
        isCreating = true
        errorText = nil
        defer { isCreating = false }
        let result = await appState.issuePlatformToken(
            agentId: agentIDText, name: tokenNameText)
        switch result {
        case .issued(let token, _, let agentId, _):
            issuedAgentID = agentId
            issuedToken = token
            onCreated("已新建席位 \(agentId) 并签发令牌（未覆盖本 App 自身身份）。")
        case .failed(let message):
            errorText = message
        }
    }
}

/// 席位改名表单：接既有 rename_seat_id（PlatformSupervisorProvider
/// .renameSeatID，与监督席位详情同一接口），确认后正式迁移 ID。
private struct SeatRenameFormView: View {
    @ObservedObject var appState: AppState
    let seat: SupervisorSeat
    var onFinished: (String, Bool) -> Void
    @Environment(\.dismiss) private var dismiss
    @State private var newIDText = ""
    @State private var isRenaming = false
    @State private var errorText: String?
    @State private var showConfirmation = false

    private var trimmedNewID: String {
        newIDText.trimmingCharacters(in: .whitespacesAndNewlines)
    }

    var body: some View {
        NavigationStack {
            Form {
                Section("席位改名") {
                    LabeledContent("当前 ID", value: seat.id)
                    TextField("输入新 ID", text: $newIDText)
                        .textInputAutocapitalization(.never)
                        .autocorrectionDisabled()
                    Text("确认后将正式迁移席位 ID（平台 rename_seat_id，需要 owner 权限）；旧 ID 别名在有效期内仍可达。正在执行的任务若被服务端拒绝，会显示实际错误。")
                        .font(.caption)
                        .foregroundStyle(.secondary)
                }
                Section {
                    if isRenaming {
                        HStack(spacing: 8) {
                            ProgressView()
                            Text("迁移中…")
                                .font(.subheadline)
                                .foregroundStyle(.secondary)
                        }
                    } else {
                        Button("确认改名") {
                            showConfirmation = true
                        }
                        .disabled(trimmedNewID.isEmpty || trimmedNewID == seat.id)
                        .accessibilityIdentifier("seatManagement.renameSubmit")
                    }
                    if let errorText {
                        Text(errorText)
                            .font(.caption)
                            .foregroundStyle(.red)
                            .textSelection(.enabled)
                    }
                }
            }
            .navigationTitle("席位改名")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .topBarLeading) {
                    Button("取消") { dismiss() }
                }
            }
            .alert("确认正式迁移席位 ID？", isPresented: $showConfirmation) {
                Button("确认迁移", role: .destructive) {
                    Task { await rename() }
                }
                Button("返回", role: .cancel) {}
            } message: {
                Text("旧 ID → 新 ID：\n\(seat.id) → \(trimmedNewID)")
            }
        }
    }

    private func rename() async {
        guard let client = appState.makeChannelMcpClient() else {
            errorText = "未配置平台连接，无法改名。先在「设置 → 平台连接」里连接平台。"
            return
        }
        isRenaming = true
        errorText = nil
        defer { isRenaming = false }
        let provider = PlatformSupervisorProvider(
            client: client, channelID: appState.settings.channelID)
        do {
            let result = try await provider.renameSeatID(
                oldID: seat.id, newID: trimmedNewID)
            onFinished(
                "席位 ID 已正式迁移：\(result.oldID) → \(result.newID)（旧 ID 别名有效至 \(result.aliasExpiresAt)）。",
                false)
            dismiss()
        } catch {
            let message = (error as? McpError)?.message ?? error.localizedDescription
            errorText = message
            onFinished("席位改名失败：\(message)", true)
        }
    }
}
