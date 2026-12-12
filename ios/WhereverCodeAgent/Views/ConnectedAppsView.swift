// WhereverCode Agent — iOS
//
// 控制 → 已连接应用：公开 MCP 外部客户端的机主确认页。
// 接服务端 owner API（PublicMcpOwnerClient），用 App 既有平台
// 连接，不让用户填地址或 Token。
//
// 防钓鱼口径：批准前必须先在本页开启限时配对窗口，再输入
// 授权网页上的一次性匹配码；回调域名与未验证标记如实展示。
// 默认只给只读，读取频道消息须机主单独勾选。

import SwiftUI

public struct ConnectedAppsView: View {
    @ObservedObject public var appState: AppState
    @Environment(\.dismiss) private var dismiss

    @State private var pending: [PublicMcpPendingRequest] = []
    @State private var authorizations: [PublicMcpAuthorization] = []
    @State private var isLoading = false
    @State private var loadErrorText: String?
    @State private var feedbackText: String?
    @State private var feedbackIsError = false
    @State private var pairingExpiresAt: Double?
    @State private var nowEpoch = Date().timeIntervalSince1970
    @State private var approveTarget: PublicMcpPendingRequest?
    @State private var revokeTarget: PublicMcpAuthorization?
    @State private var busyID: String?

    public init(appState: AppState) {
        self.appState = appState
    }

    private var pairingRemaining: Int {
        guard let pairingExpiresAt else { return 0 }
        return max(0, Int(pairingExpiresAt - nowEpoch))
    }

    public var body: some View {
        List {
            Section {
                Text("外部 AI 客户端（如 ChatGPT、Claude）连接你的实例时，先在这里批准。批准后它只能只读查看你授权的范围，可随时撤销。")
                    .font(.caption)
                    .foregroundStyle(.secondary)
            } header: {
                Text("已连接应用").textCase(nil)
            }

            if let feedbackText {
                Section {
                    Text(feedbackText)
                        .font(.caption)
                        .foregroundStyle(feedbackIsError ? Color.red : Color.green)
                        .textSelection(.enabled)
                }
            }

            Section {
                if pairingRemaining > 0 {
                    Label(
                        "配对窗口开启中，还剩 \(pairingRemaining) 秒",
                        systemImage: "timer")
                        .font(.subheadline)
                        .foregroundStyle(.green)
                    Text("现在去授权网页核对匹配码，回来批准下面的待确认请求。窗口到期后需重新开启。")
                        .font(.caption)
                        .foregroundStyle(.secondary)
                } else {
                    Text("批准前先开启配对窗口，再输入授权网页上的一次性匹配码。不要批准别人发给你的二维码或链接。")
                        .font(.caption)
                        .foregroundStyle(.secondary)
                }
                Button {
                    Task { await openPairingWindow() }
                } label: {
                    Label(
                        pairingRemaining > 0 ? "重新开启配对窗口（5 分钟）" : "开启配对窗口（5 分钟）",
                        systemImage: "lock.open")
                }
                .disabled(busyID == "pairing")
                .accessibilityIdentifier("connectedApps.openPairing")
            } header: {
                Text("配对窗口").textCase(nil)
            }

            Section {
                if isLoading && pending.isEmpty {
                    HStack { Spacer(); ProgressView(); Spacer() }
                } else if pending.isEmpty {
                    Text("暂无待确认请求。外部客户端发起连接后会出现在这里。")
                        .font(.subheadline)
                        .foregroundStyle(.secondary)
                } else {
                    ForEach(pending) { request in
                        pendingRow(request)
                    }
                }
            } header: {
                Text("待确认").textCase(nil)
            }

            Section {
                if isLoading && authorizations.isEmpty {
                    HStack { Spacer(); ProgressView(); Spacer() }
                } else if let loadErrorText {
                    Text(loadErrorText)
                        .font(.subheadline)
                        .foregroundStyle(.red)
                        .textSelection(.enabled)
                } else if authorizations.isEmpty {
                    Text("暂无已连接应用。")
                        .font(.subheadline)
                        .foregroundStyle(.secondary)
                } else {
                    ForEach(authorizations) { authorization in
                        authorizationRow(authorization)
                    }
                    if authorizations.contains(where: { $0.isRevoked }) {
                        Button(role: .destructive) {
                            Task { await cleanup() }
                        } label: {
                            Label("清理已撤销记录", systemImage: "trash")
                        }
                        .disabled(busyID == "cleanup")
                        .accessibilityIdentifier("connectedApps.cleanup")
                    }
                }
            } header: {
                Text("已连接").textCase(nil)
            }
        }
        .navigationTitle("已连接应用")
        .navigationBarTitleDisplayMode(.inline)
        .toolbar {
            ToolbarItem(placement: .topBarTrailing) {
                Button("完成") { dismiss() }
                    .accessibilityIdentifier("connectedApps.done")
            }
        }
        .refreshable { await load() }
        .task { await load() }
        .task {
            while !Task.isCancelled {
                nowEpoch = Date().timeIntervalSince1970
                try? await Task.sleep(nanoseconds: 1_000_000_000)
            }
        }
        .sheet(item: $approveTarget) { request in
            ConnectedAppApproveFormView(
                request: request,
                pairingRemaining: pairingRemaining,
                onOpenPairingWindow: { await openPairingWindow() }
            ) { matchingCode, grantMessagesRead in
                await approve(
                    request, matchingCode: matchingCode,
                    grantMessagesRead: grantMessagesRead)
            }
        }
        .alert("撤销这个连接？", isPresented: Binding(
            get: { revokeTarget != nil },
            set: { if !$0 { revokeTarget = nil } }
        )) {
            Button("撤销", role: .destructive) {
                if let revokeTarget {
                    Task { await revoke(revokeTarget) }
                }
                revokeTarget = nil
            }
            Button("取消", role: .cancel) { revokeTarget = nil }
        } message: {
            Text("撤销后「\(revokeTarget?.displayName ?? "")」的访问与刷新令牌立即失效，需要重新走一遍批准才能再连。")
        }
    }

    @ViewBuilder
    private func pendingRow(_ request: PublicMcpPendingRequest) -> some View {
        VStack(alignment: .leading, spacing: 6) {
            HStack(spacing: 6) {
                Text(request.displayName)
                    .font(.subheadline.weight(.semibold))
                if !request.clientVerified {
                    Text("未验证")
                        .font(.caption2.weight(.semibold))
                        .foregroundStyle(.orange)
                }
            }
            Text("请求 \(String(request.id.prefix(8))) · \(Date(timeIntervalSince1970: request.createdAt).formatted(date: .omitted, time: .standard)) 发起")
                .font(.caption)
                .foregroundStyle(.secondary)
            Text("回调域名：\(request.callbackHost)")
                .font(.caption)
                .foregroundStyle(.secondary)
            Text("申请：\(request.requestedScopes.map(PublicMcpScope.label).joined(separator: "；"))")
                .font(.caption)
                .foregroundStyle(.secondary)
            Button {
                approveTarget = request
            } label: {
                Text("批准")
                    .frame(maxWidth: .infinity)
            }
            .buttonStyle(.borderedProminent)
            .disabled(busyID == request.id)
            .accessibilityIdentifier("connectedApps.approve.\(request.id)")
            Button(role: .destructive) {
                Task { await deny(request) }
            } label: {
                Text("拒绝")
                    .frame(maxWidth: .infinity)
            }
            .buttonStyle(.bordered)
            .disabled(busyID == request.id)
            .accessibilityIdentifier("connectedApps.deny.\(request.id)")
        }
        .padding(.vertical, 2)
    }

    @ViewBuilder
    private func authorizationRow(
        _ authorization: PublicMcpAuthorization
    ) -> some View {
        VStack(alignment: .leading, spacing: 6) {
            HStack(spacing: 6) {
                Text(authorization.displayName)
                    .font(.subheadline.weight(.semibold))
                if !authorization.clientVerified {
                    Text("未验证")
                        .font(.caption2.weight(.semibold))
                        .foregroundStyle(.orange)
                }
                Spacer()
                Text(authorization.statusLabel)
                    .font(.caption)
                    .foregroundStyle(
                        authorization.isRevoked ? Color.secondary : Color.green)
            }
            Text("范围：\(authorization.grantedScopes.map(PublicMcpScope.label).joined(separator: "；"))")
                .font(.caption)
                .foregroundStyle(.secondary)
            Text("频道：\(authorization.channelIDs.count) 个 · 回调域名：\(authorization.callbackHost)")
                .font(.caption)
                .foregroundStyle(.secondary)
            Text("最近使用：\(Self.timeText(authorization.lastUsedAt))")
                .font(.caption)
                .foregroundStyle(.secondary)
            if !authorization.isRevoked {
                Button(role: .destructive) {
                    revokeTarget = authorization
                } label: {
                    Label("撤销连接", systemImage: "xmark.circle")
                        .font(.caption)
                }
                .disabled(busyID == authorization.id)
                .accessibilityIdentifier(
                    "connectedApps.revoke.\(authorization.id)")
            }
        }
        .padding(.vertical, 2)
    }

    static func timeText(_ epoch: Double?) -> String {
        guard let epoch else { return "尚未使用" }
        let formatter = DateFormatter()
        formatter.dateStyle = .medium
        formatter.timeStyle = .short
        return formatter.string(from: Date(timeIntervalSince1970: epoch))
    }

    // MARK: - 动作

    private func makeClient() -> PublicMcpOwnerClient? {
        guard let base = appState.settings.validatedBaseURL,
              appState.hasToken else {
            return nil
        }
        return PublicMcpOwnerClient(
            baseURL: base, tokenProvider: appState.tokenProvider)
    }

    private var notConfiguredText: String {
        "未连接远程平台，无法管理已连接应用。先在「设置 → 平台连接」里连接你的实例。"
    }

    private func load() async {
        guard let client = makeClient() else {
            loadErrorText = notConfiguredText
            pending = []
            authorizations = []
            return
        }
        isLoading = true
        defer { isLoading = false }
        do {
            pending = try await client.pendingRequests()
            authorizations = try await client.authorizations()
            if let expiry = try? await client.pairingWindowExpiry(),
               expiry > Date().timeIntervalSince1970 {
                pairingExpiresAt = expiry
                nowEpoch = Date().timeIntervalSince1970
            } else {
                pairingExpiresAt = nil
            }
            loadErrorText = nil
        } catch {
            loadErrorText =
                "拉取失败：\((error as? PublicMcpOwnerError)?.message ?? error.localizedDescription)"
        }
    }

    private func openPairingWindow() async {
        guard let client = makeClient() else {
            feedbackText = notConfiguredText
            feedbackIsError = true
            return
        }
        busyID = "pairing"
        defer { busyID = nil }
        do {
            pairingExpiresAt = try await client.openPairingWindow()
            nowEpoch = Date().timeIntervalSince1970
            feedbackText = "配对窗口已开启，5 分钟内有效。现在去授权网页看匹配码。"
            feedbackIsError = false
            await load()
        } catch {
            feedbackText =
                "开启失败：\((error as? PublicMcpOwnerError)?.message ?? error.localizedDescription)"
            feedbackIsError = true
        }
    }

    private func approve(
        _ request: PublicMcpPendingRequest,
        matchingCode: String,
        grantMessagesRead: Bool
    ) async -> String? {
        guard let client = makeClient() else { return notConfiguredText }
        busyID = request.id
        defer { busyID = nil }
        do {
            try await client.approve(
                request: request, matchingCode: matchingCode,
                grantMessagesRead: grantMessagesRead)
            feedbackText = "已批准「\(request.displayName)」"
                + (grantMessagesRead && request.requestsMessagesRead
                    ? "（含读取频道消息）。" : "（只读）。")
            feedbackIsError = false
            await load()
            return nil
        } catch {
            return (error as? PublicMcpOwnerError)?.message
                ?? error.localizedDescription
        }
    }

    private func deny(_ request: PublicMcpPendingRequest) async {
        guard let client = makeClient() else {
            feedbackText = notConfiguredText
            feedbackIsError = true
            return
        }
        busyID = request.id
        defer { busyID = nil }
        do {
            try await client.deny(requestID: request.id)
            feedbackText = "已拒绝「\(request.displayName)」的连接请求。"
            feedbackIsError = false
            await load()
        } catch {
            feedbackText =
                "拒绝失败：\((error as? PublicMcpOwnerError)?.message ?? error.localizedDescription)"
            feedbackIsError = true
        }
    }

    private func revoke(_ authorization: PublicMcpAuthorization) async {
        guard let client = makeClient() else {
            feedbackText = notConfiguredText
            feedbackIsError = true
            return
        }
        busyID = authorization.id
        defer { busyID = nil }
        do {
            try await client.revoke(authorizationID: authorization.id)
            feedbackText = "已撤销「\(authorization.displayName)」，其令牌立即失效。"
            feedbackIsError = false
            await load()
        } catch {
            feedbackText =
                "撤销失败：\((error as? PublicMcpOwnerError)?.message ?? error.localizedDescription)"
            feedbackIsError = true
        }
    }

    private func cleanup() async {
        guard let client = makeClient() else {
            feedbackText = notConfiguredText
            feedbackIsError = true
            return
        }
        busyID = "cleanup"
        defer { busyID = nil }
        do {
            try await client.cleanupAuthorizations()
            await load()
        } catch {
            loadErrorText = error.localizedDescription
        }
    }

}

/// 批准表单：输入授权网页上的一次性匹配码；读取频道消息默认
/// 不给，机主勾选且客户端确实申请了才给。服务端错误如实显示，
/// 不关闭表单冒充成功。
private struct ConnectedAppApproveFormView: View {
    let request: PublicMcpPendingRequest
    let pairingRemaining: Int
    var onOpenPairingWindow: () async -> Void = {}
    /// 返回 nil 表示批准成功；返回文本表示服务端错误。
    var onApprove: (String, Bool) async -> String?

    @Environment(\.dismiss) private var dismiss
    @State private var matchingCode = ""
    @State private var grantMessagesRead = false
    @State private var isApproving = false
    @State private var errorText: String?

    var body: some View {
        NavigationStack {
            Form {
                Section {
                    LabeledContent("客户端", value: request.displayName)
                    if !request.clientVerified {
                        Text("客户端名称未验证（自报），请核对回调域名再批准。")
                            .font(.caption)
                            .foregroundStyle(.orange)
                    }
                    LabeledContent("回调域名", value: request.callbackHost)
                    LabeledContent(
                        "申请范围",
                        value: request.requestedScopes
                            .map(PublicMcpScope.label)
                            .joined(separator: "；"))
                } header: {
                    Text("连接请求").textCase(nil)
                }

                Section {
                    if pairingRemaining > 0 {
                        Text("配对窗口开启中，还剩 \(pairingRemaining) 秒。")
                            .font(.caption)
                            .foregroundStyle(.green)
                    } else {
                        Text("配对窗口未开启，先开启再输入匹配码批准。")
                            .font(.caption)
                            .foregroundStyle(.orange)
                        Button("开启配对窗口（5 分钟）") {
                            Task { await onOpenPairingWindow() }
                        }
                    }
                    TextField("授权网页上的匹配码", text: $matchingCode)
                        .keyboardType(.numberPad)
                        .autocorrectionDisabled()
                        .accessibilityIdentifier("connectedApps.matchingCode")
                    Text("匹配码只显示在你正在操作的授权网页上。不要输入别人发给你的匹配码。")
                        .font(.caption)
                        .foregroundStyle(.secondary)
                    if request.requestsMessagesRead {
                        Toggle("同时允许读取频道消息", isOn: $grantMessagesRead)
                            .accessibilityIdentifier(
                                "connectedApps.grantMessagesRead")
                        Text("默认只给只读（项目 / Agent / 频道 / 任务状态）。勾选后该客户端还能读已授权频道的消息内容。")
                            .font(.caption)
                            .foregroundStyle(.secondary)
                    }
                } header: {
                    Text("批准").textCase(nil)
                }

                Section {
                    if isApproving {
                        HStack(spacing: 8) {
                            ProgressView()
                            Text("批准中…")
                                .font(.subheadline)
                                .foregroundStyle(.secondary)
                        }
                    } else {
                        Button("确认批准") {
                            Task { await submit() }
                        }
                        .disabled(
                            pairingRemaining <= 0 || matchingCode
                                .trimmingCharacters(
                                    in: .whitespacesAndNewlines).isEmpty)
                        .accessibilityIdentifier("connectedApps.approveSubmit")
                    }
                    if let errorText {
                        Text(errorText)
                            .font(.caption)
                            .foregroundStyle(.red)
                            .textSelection(.enabled)
                    }
                }
            }
            .navigationTitle("批准连接")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .topBarLeading) {
                    Button("取消") { dismiss() }
                }
            }
        }
    }

    private func submit() async {
        isApproving = true
        errorText = nil
        defer { isApproving = false }
        if let error = await onApprove(matchingCode, grantMessagesRead) {
            errorText = error
        } else {
            dismiss()
        }
    }
}
