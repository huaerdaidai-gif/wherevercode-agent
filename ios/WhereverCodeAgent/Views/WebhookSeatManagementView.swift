// WhereverCode Agent — iOS
//
// 271：控制 → Webhook 一页（入站 / 出站双段，登记入口可见）与
// 席位增删改入口。
//
// 诚实口径：
// - 平台当前未提供 Webhook 登记 / 列表服务端接口（McpClient 与平台
//   工具清单里都没有 webhook 工具），本页只呈现登记入口与表单，
//   提交时如实标注「服务端接口待接入」，不假装保存成功、不落本地
//   假数据冒充已登记。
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

    public static let inboundTitle = "入站 Webhook"
    public static let outboundTitle = "出站 Webhook"
    /// 服务端接口缺失的诚实标注文案（入站 / 出站共用）。
    public static let serverMissingNotice =
        "服务端接口待接入：当前平台未提供 Webhook 登记与列表接口，这里登记不会保存到服务端，也不会假装成功。接口上线后本页直接接通。"
    public static let registerNotSavedNotice =
        "未保存：服务端 Webhook 接口待接入，本次登记没有提交到任何地方。"

    public init(appState: AppState) {
        self.appState = appState
    }

    public var body: some View {
        List {
            Section {
                Text(Self.serverMissingNotice)
                    .font(.caption)
                    .foregroundStyle(.orange)
            }

            Section(Self.inboundTitle) {
                Text("外部系统通过入站 Webhook 把事件推送进平台（例如 CI 完成、外部审批回调），再由平台派发给席位。")
                    .font(.caption)
                    .foregroundStyle(.secondary)
                Text("暂无已登记的入站 Webhook（服务端接口待接入，无法拉取列表）。")
                    .font(.subheadline)
                    .foregroundStyle(.secondary)
                Button {
                    registerDirection = .inbound
                } label: {
                    Label("登记入站 Webhook", systemImage: "arrow.down.circle")
                }
                .accessibilityIdentifier("webhook.registerInbound")
            }

            Section(Self.outboundTitle) {
                Text("平台事件（任务完成、待审批、席位停摆等）通过出站 Webhook 推送到外部地址。")
                    .font(.caption)
                    .foregroundStyle(.secondary)
                Text("暂无已登记的出站 Webhook（服务端接口待接入，无法拉取列表）。")
                    .font(.subheadline)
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
        .sheet(item: $registerDirection) { direction in
            WebhookRegisterFormView(direction: direction)
        }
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

/// 登记表单：字段齐全、入口可见；提交时如实告知服务端接口待接入、
/// 未保存，不写本地假记录。
private struct WebhookRegisterFormView: View {
    let direction: WebhookDirection
    @Environment(\.dismiss) private var dismiss
    @State private var nameText = ""
    @State private var endpointText = ""
    @State private var eventText = ""
    @State private var showNotSavedNotice = false

    var body: some View {
        NavigationStack {
            Form {
                Section("登记信息") {
                    TextField("名称", text: $nameText)
                        .autocorrectionDisabled()
                    if direction == .outbound {
                        TextField("接收地址（https://…）", text: $endpointText)
                            .textInputAutocapitalization(.never)
                            .autocorrectionDisabled()
                            .keyboardType(.URL)
                    } else {
                        TextField("来源系统（如 GitHub / CI）", text: $endpointText)
                            .autocorrectionDisabled()
                    }
                    TextField("事件（如 task.completed）", text: $eventText)
                        .textInputAutocapitalization(.never)
                        .autocorrectionDisabled()
                }
                Section {
                    Text(WebhookManagementView.serverMissingNotice)
                        .font(.caption)
                        .foregroundStyle(.orange)
                    Button("提交登记") {
                        showNotSavedNotice = true
                    }
                    .accessibilityIdentifier("webhook.submitRegister")
                }
            }
            .navigationTitle(direction.title)
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .topBarLeading) {
                    Button("取消") { dismiss() }
                }
            }
            .alert("服务端接口待接入", isPresented: $showNotSavedNotice) {
                Button("我知道了", role: .cancel) { dismiss() }
            } message: {
                Text(WebhookManagementView.registerNotSavedNotice)
            }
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
        "机主删除席位：软删除并撤销该席位令牌，任务和消息历史保留。最后一个 owner 或仍有未结任务的席位会被服务端拒绝。"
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
