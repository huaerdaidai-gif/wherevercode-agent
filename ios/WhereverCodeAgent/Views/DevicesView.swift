import SwiftUI
import CryptoKit
#if canImport(UIKit)
import UIKit
#endif

/// 设备管理与详情视图（覆盖 devices 与 devicedetail 路由）：
/// - 支持局域网自动发现 WhereverCode Device Host（mDNS 与标准 18743 探测）；
/// - 集成跨平台一键安装脚本与通用终端引导（Mac、Windows、Linux/VPS、Android）；
/// - 密码学双向验证配对（服务端公钥 SHA-256 指纹核对 + 6 位一次性配对码）；
/// - 凭据严格存储于 iOS Keychain (kSecAttrAccessibleWhenUnlockedThisDeviceOnly)；
/// - 真实设备能力闭环：真实在线心跳、项目目录读取、授权文件读写、Agent 能力查询与远程控制。
public struct DevicesView: View {
    public var onNavigateRoute: (String) -> Void
    @State private var devices: [AgentRecord] = []
    @State private var loadError: String?
    @State private var showAddSheet = false
    @State private var showInstallSheet = false
    @State private var selectedDevice: AgentRecord? = nil
    @State private var devicePendingDelete: AgentRecord? = nil
    @State private var showDeleteConfirm = false
    @State private var statusBanner: String? = nil
    @State private var discoveredPeers: [DiscoveredPeer] = []
    @State private var isScanning = false

    public init() {
        self.onNavigateRoute = { _ in }
    }

    public init(appState: AppState, onNavigateRoute: @escaping (String) -> Void = { _ in }) {
        self.onNavigateRoute = onNavigateRoute
    }

    public var body: some View {
        List {
            if let statusBanner {
                Section {
                    Label(statusBanner, systemImage: "info.circle.fill")
                        .font(.caption)
                        .foregroundStyle(.blue)
                }
            }

            discoveryAndInstallSection
            registeredDevicesSection
        }
        .navigationTitle("设备")
        .refreshable {
            reload()
            startLanScan()
        }
        .onAppear {
            reload()
            startLanScan()
        }
        .alert("确认删除设备", isPresented: $showDeleteConfirm) {
            Button("取消", role: .cancel) { devicePendingDelete = nil }
            Button("删除", role: .destructive) {
                if let dev = devicePendingDelete {
                    deleteDeviceRecord(device: dev)
                    devicePendingDelete = nil
                }
            }
        } message: {
            if let dev = devicePendingDelete {
                Text("确定删除设备「\(dev.displayName)」吗？只删这条设备记录：这台设备上的 Agent 记录、项目和会话都不删，之后可以重新添加这台设备。")
            }
        }
        .sheet(isPresented: $showAddSheet) {
            AddDeviceSheet(
                discoveredPeers: $discoveredPeers,
                isScanning: $isScanning,
                onScan: startLanScan,
                onSaved: { added in
                    reload()
                    startLanScan()
                    statusBanner = "已成功添加并配对设备「\(added.displayName)」，可在对话来源中选用。"
                }
            )
        }
        .sheet(isPresented: $showInstallSheet) {
            InstallGuideSheet()
        }
        .sheet(item: $selectedDevice) { dev in
            DeviceDetailSheet(
                device: dev,
                onUpdated: {
                    reload()
                    startLanScan()
                },
                onNavigateRoute: { r in
                    selectedDevice = nil
                    onNavigateRoute(r)
                }
            )
        }
    }

    // MARK: - 一、添加设备区

    @ViewBuilder
    private var discoveryAndInstallSection: some View {
        Section {
            Button {
                showAddSheet = true
            } label: {
                Label("添加设备", systemImage: "plus.circle.fill")
                    .font(.subheadline.weight(.semibold))
            }
            .accessibilityIdentifier("devices.addButton")

            Button {
                showInstallSheet = true
            } label: {
                HStack {
                    Label("在新设备上安装 Hand", systemImage: "arrow.down.circle")
                        .font(.subheadline)
                        .foregroundStyle(.primary)
                    Spacer()
                    Image(systemName: "chevron.right")
                        .font(.caption)
                        .foregroundStyle(.secondary)
                }
            }

        } header: { Text("添加设备").textCase(nil) }
    }

    // MARK: - 二、已添加设备列表

    @ViewBuilder
    private var registeredDevicesSection: some View {
        Section {
            if let loadError {
                Text(loadError).foregroundStyle(.red)
            }
            if devices.isEmpty {
                Text("还没有添加设备。")
                    .font(.subheadline)
                    .foregroundStyle(AgentUI.secondary)
            }
            ForEach(devices, id: \.agentId) { device in
                let devId = device.deviceId ?? device.agentId
                let hostedCount = (try? LocalData.shared.agents.listAgents())?.filter { $0.deviceId == devId && $0.agentId != devId }.count ?? 0
                Button {
                    selectedDevice = device
                } label: {
                    HStack(spacing: 12) {
                        Image(systemName: deviceIcon(for: device))
                            .font(.title2)
                            .foregroundStyle(statusColor(for: device.memberConnectionState))
                            .frame(width: 32)

                        VStack(alignment: .leading, spacing: 4) {
                            HStack {
                                Text(device.displayName)
                                    .font(.subheadline.weight(.semibold))
                                    .foregroundStyle(.primary)
                                statusBadge(for: device.memberConnectionState)
                                Spacer()
                                Text("\(hostedCount) 个 Agent")
                                    .font(.caption2)
                                    .foregroundStyle(.secondary)
                                    .padding(.horizontal, 6)
                                    .padding(.vertical, 2)
                                    .background(Color.secondary.opacity(0.12), in: Capsule())
                            }
                            Text("\(device.baseUrl ?? "未填地址") · \(deviceStatusSummary(device, hostedCount: hostedCount))")
                                .font(.caption)
                                .foregroundStyle(AgentUI.secondary)
                            if let folder = device.deviceFolder, !folder.isEmpty {
                                Text("授权路径：\(folder)")
                                    .font(.caption2)
                                    .foregroundStyle(.secondary)
                            }
                        }
                        Spacer()
                        Image(systemName: "chevron.right")
                            .font(.caption)
                            .foregroundStyle(.tertiary)
                    }
                }
            }
            .onDelete { offsets in
                if let idx = offsets.first, idx < devices.count {
                    devicePendingDelete = devices[idx]
                    showDeleteConfirm = true
                }
            }
        } header: { Text("已添加设备").textCase(nil) }
    }

    private func deviceStatusSummary(_ device: AgentRecord, hostedCount: Int) -> String {
        switch device.memberConnectionState {
        case "CONNECTED":
            return "已连接 · \(hostedCount) 个 Agent"
        case "PENDING":
            return "待配对 · \(hostedCount) 个 Agent"
        case "DENIED":
            return "权限不足 · \(hostedCount) 个 Agent"
        default:
            return "未连接 · \(hostedCount) 个 Agent"
        }
    }

    private func deleteDeviceRecord(device: AgentRecord) {
        let devId = device.deviceId ?? device.agentId
        if let raw = device.baseUrl, !raw.isEmpty {
            let (host, port) = parseHostAndPort(raw)
            Task {
                _ = try? await HandClient.shared.unpairDevice(host: host, port: port, targetDeviceId: devId)
            }
        }
        HandIdentityManager.deleteDeviceCredentials(deviceId: devId)
        if device.agentId != devId {
            HandIdentityManager.deleteDeviceCredentials(deviceId: device.agentId)
        }
        // 核心规则：删设备只删设备、删 Agent 只删 Agent，互不级联，不影响任务、项目或会话
        try? LocalData.shared.agents.deleteDeviceCascade(deviceId: devId)
        if device.agentId != devId {
            try? LocalData.shared.agents.deleteAgent(agentId: device.agentId)
        }
        // 删除后只刷新列表，不跑历史迁移，避免改写其它记录。
        reload(runLegacyMigration: false)
    }

    // MARK: - 辅助方法

    private func reload(runLegacyMigration: Bool = true) {
        do {
            // 删除回调不走历史迁移：删设备只动目标设备记录与配对信任。
            if runLegacyMigration {
                try? LocalData.shared.agents.migrateLegacyDeviceRecords()
            }
            devices = try LocalData.shared.agents.listAgents().filter { $0.isDeviceHost }
            loadError = nil
        } catch {
            loadError = error.localizedDescription
        }
    }

    private func startLanScan() {
        guard !isScanning else { return }
        isScanning = true
        Task {
            let registeredHosts = devices.compactMap { $0.baseUrl }.map { raw -> String in
                let clean = raw.replacingOccurrences(of: "http://", with: "").replacingOccurrences(of: "https://", with: "")
                return String(clean.split(separator: ":").first ?? "")
            }.filter { !$0.isEmpty }

            var probeHosts = ["127.0.0.1"]
            for h in registeredHosts {
                if !probeHosts.contains(h) { probeHosts.append(h) }
            }

            let peers = await HandClient.shared.discoverLanDevices(knownHosts: probeHosts)
            await MainActor.run {
                let activePeers = peers.filter { !LocalData.shared.agents.isDeviceDeleted(deviceId: $0.deviceId) }
                self.syncDiscoveredPeersWithRegisteredDevices(activePeers)
                self.isScanning = false
            }
        }
    }

    private func syncDiscoveredPeersWithRegisteredDevices(_ peers: [DiscoveredPeer]) {
        var unlinkedPeers: [DiscoveredPeer] = []
        var didUpdateRegistered = false

        for peer in peers {
            if let idx = devices.firstIndex(where: { HandClient.isSameDevice(record: $0, peer: peer) }) {
                // 已登记设备：精确同步最新 IP 地址与在线配对状态
                var dev = devices[idx]
                let targetBaseUrl = "\(peer.host):\(peer.port)"
                let ipChanged = dev.baseUrl != targetBaseUrl
                dev.baseUrl = targetBaseUrl
                dev.deviceId = peer.deviceId

                if peer.clientStatus == "APPROVED" {
                    dev.memberConnectionState = "CONNECTED"
                    dev.lastTestSummary = "已连接（局域网在线）"
                } else if peer.clientStatus == "PENDING" {
                    dev.memberConnectionState = "PENDING"
                    dev.lastTestSummary = "待配对"
                } else if peer.clientStatus == "REVOKED" || peer.clientStatus == "DENIED" {
                    dev.memberConnectionState = "DENIED"
                    dev.lastTestSummary = "权限不足"
                }

                try? LocalData.shared.agents.saveAgent(dev)
                didUpdateRegistered = true

                // IP 发生变化时，级联同步所属子 Agent 的 baseUrl 与连接状态
                if ipChanged, let all = try? LocalData.shared.agents.listAgents() {
                    for var child in all where child.kind == .device && child.deviceId == dev.deviceId && child.agentId != dev.agentId {
                        child.baseUrl = targetBaseUrl
                        child.memberConnectionState = dev.memberConnectionState
                        try? LocalData.shared.agents.saveAgent(child)
                    }
                }
            } else {
                // 仅未在已登记列表中出现的设备才作为新发现展示
                unlinkedPeers.append(peer)
            }
        }

        // 双卡修复：附近列表再过一遍去重（已登记按 deviceId/指纹
        // 排除，发现内部同 id/同指纹只留一条），与 Android 同口径。
        self.discoveredPeers = HandClient.unregisteredDiscoveredPeers(unlinkedPeers, registered: devices)
        if didUpdateRegistered {
            reload()
        }
    }

    private func parseHostAndPort(_ raw: String) -> (String, Int) {
        let clean = raw.replacingOccurrences(of: "http://", with: "").replacingOccurrences(of: "https://", with: "")
        let parts = clean.split(separator: ":")
        if parts.count >= 2, let p = Int(parts[1]) {
            return (String(parts[0]), p)
        }
        return (clean, 18743)
    }

    private func deviceIcon(for device: AgentRecord) -> String {
        let name = device.displayName.lowercased()
        if name.contains("mac") { return "laptopcomputer" }
        if name.contains("vps") || name.contains("linux") { return "server.rack" }
        if name.contains("android") || name.contains("k70") || name.contains("小米") || name.contains("termux") { return "phone" }
        if name.contains("win") { return "desktopcomputer" }
        return "network"
    }

    private func statusColor(for state: String) -> Color {
        switch state {
        case "CONNECTED": return .green
        case "PENDING": return .orange
        case "DENIED": return .red
        default: return .gray
        }
    }

    @ViewBuilder
    private func statusBadge(for state: String) -> some View {
        let (text, color): (String, Color) = {
            switch state {
            case "CONNECTED": return ("已连接", .green)
            case "PENDING": return ("待配对", .orange)
            case "DENIED": return ("权限不足", .red)
            default: return ("离线", .secondary)
            }
        }()
        Text(text)
            .font(.system(size: 10, weight: .bold))
            .foregroundStyle(color)
            .padding(.horizontal, 6)
            .padding(.vertical, 2)
            .background(color.opacity(0.12), in: Capsule())
    }
}

// MARK: - 添加设备 Sheet

private struct AddDeviceSheet: View {
    @Binding var discoveredPeers: [DiscoveredPeer]
    @Binding var isScanning: Bool
    var onScan: () -> Void
    var onSaved: (AgentRecord) -> Void
    @Environment(\.dismiss) private var dismiss

    @State private var name = ""
    @State private var host = ""
    @State private var portStr = "18743"
    @State private var publicHost = ""
    @State private var folder = "~/Projects"
    @State private var tcpRelayAddress = ""
    @State private var tcpRelayToken = ""
    @State private var pairCode = ""
    @State private var showAdvanced = false
    @State private var selectedPeer: DiscoveredPeer?
    @State private var showInstallGuide = false
    @State private var showQrScanner = false
    @State private var showPasteLink = false
    @State private var showManualConnection = false
    @State private var pairingLinkText = ""
    @State private var isAutoPairing = false

    @State private var isProbing = false
    @State private var probeHello: RemoteHello? = nil
    @State private var errorMessage: String? = nil
    @State private var isPairing = false
    @State private var isRefreshingCode = false
    @State private var refreshNotice: String? = nil

    var body: some View {
        NavigationStack {
            Form {
                if let probeHello {
                    pairingVerificationSection(hello: probeHello)
                } else {
                    initialDiscoveryAndInputSection
                }
            }
            .navigationTitle(probeHello == nil ? "添加设备" : "核对指纹与配对")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button("取消") { dismiss() }
                }
                if let hello = probeHello {
                    ToolbarItem(placement: .confirmationAction) {
                        Button(hello.clientStatus == "APPROVED" ? "确认添加" : "确认配对") {
                            executePairConfirm()
                        }
                        .disabled(isPairing || (hello.clientStatus != "APPROVED" && pairCode.trimmingCharacters(in: .whitespacesAndNewlines).count != 6))
                    }
                }
            }
            .onAppear(perform: onScan)
            .sheet(isPresented: $showInstallGuide) {
                InstallGuideSheet()
            }
            .sheet(isPresented: $showQrScanner) {
                HandQRScannerSheet { raw in
                    showQrScanner = false
                    autoPairFromRaw(raw)
                }
            }
        }
    }

    // 步骤一：零摩擦扫码/粘贴链接、附近发现或手动输入地址
    @ViewBuilder
    private var initialDiscoveryAndInputSection: some View {
        Section {
            Button {
                showQrScanner = true
            } label: {
                Label("扫码配对设备（推荐）", systemImage: "qrcode.viewfinder")
                    .font(.subheadline.weight(.semibold))
            }
            .disabled(isAutoPairing || isProbing)
            .accessibilityIdentifier("devices.scanQrButton")

            DisclosureGroup("粘贴设备配对链接", isExpanded: $showPasteLink) {
                TextField("wherevercode://pair-hand?...", text: $pairingLinkText)
                    .textInputAutocapitalization(.never)
                    .autocorrectionDisabled()
                HStack {
                    #if canImport(UIKit)
                    Button("从剪贴板粘贴") {
                        if let clip = UIPasteboard.general.string {
                            pairingLinkText = clip.trimmingCharacters(in: .whitespacesAndNewlines)
                        }
                    }
                    .buttonStyle(.borderless)
                    #endif
                    Spacer()
                    Button("自动配对") {
                        autoPairFromRaw(pairingLinkText)
                    }
                    .fontWeight(.semibold)
                    .disabled(pairingLinkText.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty || isAutoPairing)
                }
            }

            if isAutoPairing {
                HStack(spacing: 8) {
                    ProgressView()
                    Text("正在核对指纹并自动配对…")
                        .font(.subheadline)
                        .foregroundStyle(.secondary)
                }
            }
        } header: { Text("零摩擦配对").textCase(nil) } footer: {
            Text("扫描目标机 Hand 启动或运行 pair-qr 生成的二维码，或粘贴配对链接，自动完成连接与配对，无需手动填写地址或配对码。")
        }

        Section {
            if discoveredPeers.isEmpty && !isScanning {
                Text("暂无发现的设备，可在下方手动输入地址。")
                    .foregroundStyle(.secondary)
            }
            if isScanning {
                ProgressView("正在查找附近的设备…")
            } else {
                Button("重新扫描", action: onScan)
            }
            ForEach(discoveredPeers) { peer in
                Button {
                    selectedPeer = peer
                    self.name = peer.displayName
                    self.host = peer.host
                    self.portStr = String(peer.port)
                    startProbe()
                } label: {
                    HStack {
                        Image(systemName: "desktopcomputer")
                            .foregroundStyle(.blue)
                        VStack(alignment: .leading, spacing: 2) {
                            Text(peer.displayName).font(.subheadline.weight(.semibold)).foregroundStyle(.primary)
                            Text("\(peer.host):\(String(peer.port))").font(.caption2).foregroundStyle(.secondary)
                        }
                        Spacer()
                        Text("连接")
                            .font(.caption.weight(.medium))
                            .padding(.horizontal, 10)
                            .padding(.vertical, 4)
                            .background(Color.blue.opacity(0.12), in: Capsule())
                    }
                }
                .disabled(isProbing)
            }
        } header: { Text("附近的设备").textCase(nil) }

        Section {
            Button {
                showManualConnection = true
            } label: {
                Label("手动连接（主机/地址）…", systemImage: "network")
                    .font(.subheadline.weight(.medium))
            }
            .accessibilityIdentifier("devices.manualConnectButton")

            if showManualConnection {
                TextField("设备名称（如 Mac Studio / K70-Termux）", text: $name)
                TextField("IP 或 Tailscale 主机名（如 100.x.x.x）", text: $host)
                    .textInputAutocapitalization(.never)
                    .autocorrectionDisabled()

                DisclosureGroup("高级设置（端口 / 公网直连 / 工作路径）", isExpanded: $showAdvanced) {
                    TextField("端口（默认 18743）", text: $portStr)
                        .keyboardType(.numberPad)
                    TextField("公网直连地址（可选）", text: $publicHost)
                        .textInputAutocapitalization(.never)
                        .autocorrectionDisabled()
                    TextField("默认授权目录（如 ~/Projects）", text: $folder)
                        .textInputAutocapitalization(.never)
                        .autocorrectionDisabled()
                    TextField("TCP 中继地址（可选）host:port", text: $tcpRelayAddress)
                        .textInputAutocapitalization(.never)
                        .autocorrectionDisabled()
                    SecureField("TCP 中继令牌（可选）", text: $tcpRelayToken)
                }
            }
        } header: { Text("手动连接信息").textCase(nil) }

        Section {
            Button {
                showInstallGuide = true
            } label: {
                Label("在新设备上安装 Hand", systemImage: "sparkles")
                    .font(.subheadline.weight(.medium))
            }
        } header: { Text("尚未安装 Hand？").textCase(nil) } footer: {
            Text("支持输入局域网 IP、Tailscale 专网 IP (100.x.x.x) 或 Tailscale MagicDNS 域名。")
        }

        if let errorMessage {
            Section {
                Text(errorMessage)
                    .font(.caption)
                    .foregroundStyle(.red)
            }
        }

        Section {
            Button {
                startProbe()
            } label: {
                HStack {
                    Spacer()
                    if isProbing {
                        ProgressView().padding(.trailing, 6)
                        Text("正在连接…")
                    } else {
                        Text("下一步：核对指纹与配对")
                            .fontWeight(.semibold)
                    }
                    Spacer()
                }
            }
            .disabled(host.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty || isProbing)
        }
    }

    // 步骤二：核对公钥指纹与输入 6 位配对码
    @ViewBuilder
    private func pairingVerificationSection(hello: RemoteHello) -> some View {
        Section {
            LabeledContent("设备名称", value: hello.displayName)
            LabeledContent("设备 ID", value: hello.deviceId)
            if hello.clientStatus == "APPROVED" {
                HStack(spacing: 6) {
                    Image(systemName: "checkmark.seal.fill")
                        .foregroundStyle(.green)
                    Text("当前设备已在目标机被批准（已授权）")
                        .font(.footnote.weight(.semibold))
                        .foregroundStyle(.green)
                }
            }
        } header: { Text("目标设备信息").textCase(nil) }

        Section {
            VStack(alignment: .leading, spacing: 6) {
                Text(hello.fingerprintSha256)
                    .font(.system(size: 11, design: .monospaced))
                    .foregroundStyle(.primary)
                    .padding(8)
                    .frame(maxWidth: .infinity, alignment: .leading)
                    .background(Color.secondary.opacity(0.08), in: RoundedRectangle(cornerRadius: 6))
                    .textSelection(.enabled)
                Text("请与目标机终端上打印的 SHA-256 指纹比对，确保无中间人监听。")
                    .font(.caption2)
                    .foregroundStyle(.secondary)
            }
        } header: { Text("核对服务端指纹（SHA-256）").textCase(nil) }

        Section {
            if hello.clientStatus == "APPROVED" {
                Text("此 iPhone 已被远端批准，可直接完成添加。")
                    .font(.footnote)
                    .foregroundStyle(.secondary)
            } else {
                VStack(alignment: .leading, spacing: 6) {
                    TextField("6 位配对码（目标机终端输出）", text: $pairCode)
                        .keyboardType(.numberPad)
                        .font(.system(.title3, design: .monospaced).weight(.bold))
                        .multilineTextAlignment(.leading)
                    Text("目标机运行 Hand 时终端输出的 6 位一次性数字配对码。")
                        .font(.caption2)
                        .foregroundStyle(.secondary)
                }

                if isLocallyAuthorizedPeer {
                    Button {
                        executeRemoteRefresh()
                    } label: {
                        HStack {
                            Label(isRefreshingCode ? "正在请求远端刷新…" : "免命令行远程刷新配对码", systemImage: "arrow.triangle.2.circlepath")
                                .font(.footnote)
                            if isRefreshingCode {
                                Spacer()
                                ProgressView().controlSize(.small)
                            }
                        }
                    }
                    .disabled(isRefreshingCode)

                    if let refreshNotice {
                        Text(refreshNotice)
                            .font(.caption2)
                            .foregroundStyle(.green)
                    }
                }
            }
        } header: { Text("输入配对码").textCase(nil) }

        if let errorMessage {
            Section {
                Text(errorMessage)
                    .font(.caption)
                    .foregroundStyle(.red)
            }
        }
    }

    private func autoPairFromRaw(_ raw: String) {
        guard !isAutoPairing else { return }
        guard let payload = HandPairingPayload.parse(raw) else {
            errorMessage = "设备配对链接或二维码无效：请确认以 wherevercode://pair-hand? 开头且包含有效指纹与 6 位配对码。"
            return
        }
        isAutoPairing = true
        errorMessage = nil
        Task {
            do {
                let outcome = try await HandClient.shared.autoPair(payload: payload)
                await MainActor.run {
                    self.isAutoPairing = false
                    switch outcome.result {
                    case .approved:
                        let cleanName = payload.displayName.isEmpty ? outcome.hello.displayName : payload.displayName
                        let fullHost = "\(outcome.host):\(outcome.port)"
                        let selectedFolder = outcome.hello.agents.first?.folder ?? ""
                        let rec = AgentRecord(
                            agentId: outcome.hello.deviceId,
                            displayName: cleanName,
                            kind: .device,
                            access: .app,
                            baseUrl: fullHost,
                            authRef: "device:\(outcome.hello.deviceId):public_key",
                            lastTestSummary: "已连接（扫码配对）",
                            memberConnectionState: "CONNECTED",
                            deviceId: outcome.hello.deviceId,
                            deviceFolder: selectedFolder
                        )
                        try? LocalData.shared.agents.saveAgent(rec)
                        // 中继自动配置：配对后经密封 admin 拿中继地址+令牌
                        // 自动保存，用户不用手填。
                        Task {
                            if let args = try? await HandClient.shared.requestHandAdmin(
                                host: outcome.host, port: outcome.port,
                                targetDeviceId: outcome.hello.deviceId,
                                action: "device_status"),
                               let addr = args["tcp_relay_address"], !addr.isEmpty,
                               let tok = args["tcp_relay_token"], !tok.isEmpty {
                                try? HandClient.shared.configureTcpRelay(
                                    address: addr, sharedSecret: tok)
                            }
                        }
                        onSaved(rec)
                        dismiss()
                    case .codeExpired(let reason):
                        self.errorMessage = "配对码已过期：\(reason)"
                    case .codeConsumed(let reason):
                        self.errorMessage = "配对码已作废：\(reason)"
                    case .codeWrong(let reason):
                        self.errorMessage = "配对码错误：\(reason)"
                    case .clientLocked(let reason):
                        self.errorMessage = "尝试次数超限：\(reason)"
                    case .revoked(let reason):
                        self.errorMessage = "授权已被撤销：\(reason)"
                    case .rejected(let code, let reason):
                        self.errorMessage = "远端拒绝（\(code)）：\(reason)"
                    case .failed(let reason):
                        self.errorMessage = reason
                    }
                }
            } catch {
                await MainActor.run {
                    self.isAutoPairing = false
                    self.errorMessage = "自动配对失败：\(error.localizedDescription)"
                }
            }
        }
    }

    private func startProbe() {
        let relayAddr = tcpRelayAddress.trimmingCharacters(in: .whitespacesAndNewlines)
        let relayTok = tcpRelayToken.trimmingCharacters(in: .whitespacesAndNewlines)
        if !relayAddr.isEmpty && !relayTok.isEmpty {
            try? HandClient.shared.configureTcpRelay(address: relayAddr, sharedSecret: relayTok)
        }
        let cleanName = name.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
        if cleanName == "agy" || (selectedPeer?.displayName.lowercased() == "agy") {
            errorMessage = "agy 是 Agent，不得登记为设备。请在 Agent 页面添加。"
            return
        }

        let cleanHost = host.trimmingCharacters(in: .whitespacesAndNewlines)
        let port = Int(portStr.trimmingCharacters(in: .whitespacesAndNewlines)) ?? 18743
        guard !cleanHost.isEmpty else { return }

        isProbing = true
        errorMessage = nil

        Task {
            do {
                let hello = try await HandClient.shared.probeHello(host: cleanHost, port: port)
                await MainActor.run {
                    self.isProbing = false
                    if hello.displayName.lowercased() == "agy" {
                        self.errorMessage = "agy 是 Agent，不得登记为设备。请在 Agent 页面添加。"
                        return
                    }
                    self.probeHello = hello
                    if self.name.isEmpty {
                        self.name = hello.displayName
                    }
                    if let firstFolder = hello.agents.first?.folder, !firstFolder.isEmpty {
                        self.folder = firstFolder
                    }
                }
            } catch {
                await MainActor.run {
                    self.isProbing = false
                    self.errorMessage = "连接失败：\(error.localizedDescription)"
                }
            }
        }
    }

    private func executePairConfirm() {
        guard let hello = probeHello else { return }
        let cleanHost = host.trimmingCharacters(in: .whitespacesAndNewlines)
        let port = Int(portStr.trimmingCharacters(in: .whitespacesAndNewlines)) ?? 18743
        let cleanCode = pairCode.trimmingCharacters(in: .whitespacesAndNewlines)

        isPairing = true
        errorMessage = nil

        Task {
            do {
                let res = try await HandClient.shared.sendPairConfirm(host: cleanHost, port: port, hello: hello, code: cleanCode)
                await MainActor.run {
                    self.isPairing = false
                    switch res {
                    case .approved:
                        let cleanName = self.name.isEmpty ? hello.displayName : self.name
                        let fullHost = "\(cleanHost):\(port)"
                        let selectedFolder = folder.isEmpty ? (hello.agents.first?.folder ?? "") : folder
                        let rec = AgentRecord(
                            agentId: hello.deviceId,
                            displayName: cleanName,
                            kind: .device,
                            access: .app,
                            baseUrl: fullHost,
                            authRef: "device:\(hello.deviceId):public_key",
                            lastTestSummary: "已连接（在线）",
                            memberConnectionState: "CONNECTED",
                            deviceId: hello.deviceId,
                            deviceFolder: selectedFolder
                        )
                        try? LocalData.shared.agents.saveAgent(rec)
                        // 中继自动配置：配对后经密封 admin 拿中继地址+令牌
                        // 自动保存，用户不用手填。
                        Task {
                            if let args = try? await HandClient.shared.requestHandAdmin(
                                host: cleanHost, port: port,
                                targetDeviceId: hello.deviceId,
                                action: "device_status"),
                               let addr = args["tcp_relay_address"], !addr.isEmpty,
                               let tok = args["tcp_relay_token"], !tok.isEmpty {
                                try? HandClient.shared.configureTcpRelay(
                                    address: addr, sharedSecret: tok)
                            }
                        }

                        // 核心硬规则：配对成功不得自动建 Agent 记录、不得触发任何扫描；发现与配对完全独立！
                        onSaved(rec)
                        dismiss()
                    case .codeExpired(let reason):
                        self.errorMessage = "配对码已过期：\(reason)"
                    case .codeConsumed(let reason):
                        self.errorMessage = "配对码已作废：\(reason)"
                    case .codeWrong(let reason):
                        self.errorMessage = "配对码错误：\(reason)"
                    case .clientLocked(let reason):
                        self.errorMessage = "尝试次数超限：\(reason)"
                    case .revoked(let reason):
                        self.errorMessage = "授权已被撤销：\(reason)"
                    case .rejected(let code, let reason):
                        self.errorMessage = "远端拒绝（\(code)）：\(reason)"
                    case .failed(let reason):
                        self.errorMessage = "连接失败：\(reason)"
                    }
                }
            } catch {
                await MainActor.run {
                    self.isPairing = false
                    self.errorMessage = error.localizedDescription
                }
            }
        }
    }

    private var isLocallyAuthorizedPeer: Bool {
        guard let hello = probeHello else { return false }
        return HandIdentityManager.getPeerPublicKey(deviceId: hello.deviceId) != nil
    }

    private func executeRemoteRefresh() {
        guard let hello = probeHello else { return }
        let cleanHost = host.trimmingCharacters(in: .whitespacesAndNewlines)
        let port = Int(portStr.trimmingCharacters(in: .whitespacesAndNewlines)) ?? 18743

        isRefreshingCode = true
        errorMessage = nil
        refreshNotice = nil

        Task {
            do {
                let (newCode, ttl) = try await HandClient.shared.remoteRotatePairCode(host: cleanHost, port: port, targetDeviceId: hello.deviceId)
                await MainActor.run {
                    self.isRefreshingCode = false
                    self.pairCode = newCode
                    self.refreshNotice = "已由已认证设备授权刷新新配对码：\(newCode)（\(ttl) 秒有效）"
                }
            } catch {
                await MainActor.run {
                    self.isRefreshingCode = false
                    self.errorMessage = "远程刷新失败：\(error.localizedDescription)"
                }
            }
        }
    }
}

// MARK: - 设备配对扫码 Sheet

private struct HandQRScannerSheet: View {
    let onFound: (String) -> Void
    @Environment(\.dismiss) private var dismiss
    @State private var cameraDenied = false

    var body: some View {
        NavigationStack {
            Form {
                Section {
                    if cameraDenied {
                        Text("相机不可用或未授权：请在系统设置中允许相机权限，或返回上一页使用「粘贴设备配对链接」。")
                            .font(.subheadline)
                            .foregroundStyle(.orange)
                    } else {
                        QRScannerView { raw in
                            onFound(raw)
                        } onUnavailable: {
                            cameraDenied = true
                        }
                        .frame(height: 280)
                        Text("对准目标机终端显示的 Hand 配对二维码，识别后自动完成配对。")
                            .font(.caption)
                            .foregroundStyle(.secondary)
                    }
                } header: { Text("扫描设备配对二维码").textCase(nil) }
            }
            .navigationTitle("扫码配对设备")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button("取消") { dismiss() }
                }
            }
        }
    }
}

// MARK: - 一键安装指引 Sheet

private struct InstallGuideSheet: View {
    @Environment(\.dismiss) private var dismiss
    @State private var selectedOs: DeviceTargetOs = .mac
    @State private var copiedNotice: String?

    var body: some View {
        NavigationStack {
            Form {
                Section {
                    Picker("操作系统", selection: $selectedOs) {
                        ForEach(DeviceTargetOs.allCases) { os in
                            Label(os.rawValue, systemImage: os.iconName).tag(os)
                        }
                    }
                    .pickerStyle(.segmented)

                    HStack(spacing: 8) {
                        Image(systemName: selectedOs.iconName)
                            .font(.title3)
                            .foregroundStyle(.blue)
                        Text(selectedOs.subtitle)
                            .font(.subheadline)
                            .foregroundStyle(.secondary)
                    }
                } header: { Text("选择目标设备系统").textCase(nil) }

                Section {
                    let cmd = DeviceInstallGuide.installCommand(for: selectedOs)
                    VStack(alignment: .leading, spacing: 8) {
                        Text(cmd)
                            .font(.system(size: 12, design: .monospaced))
                            .padding(8)
                            .frame(maxWidth: .infinity, alignment: .leading)
                            .background(Color.secondary.opacity(0.08), in: RoundedRectangle(cornerRadius: 6))
                            .textSelection(.enabled)

                        HStack {
                            Button {
                                UIPasteboard.general.string = cmd
                                copiedNotice = "已复制安装命令"
                            } label: {
                                Label("复制命令", systemImage: "doc.on.doc")
                                    .font(.subheadline)
                            }
                            .buttonStyle(.borderedProminent)

                            Spacer()

                            if let copiedNotice {
                                Text(copiedNotice)
                                    .font(.caption)
                                    .foregroundStyle(.green)
                            }
                        }
                    }
                } header: { Text("一键安装命令").textCase(nil) }

                Section {
                    ForEach(Array(DeviceInstallGuide.stepInstructions(for: selectedOs).enumerated()), id: \.offset) { idx, step in
                        HStack(alignment: .top, spacing: 8) {
                            Text("\(idx + 1).")
                                .font(.subheadline.weight(.bold))
                                .foregroundStyle(.blue)
                            Text(step)
                                .font(.subheadline)
                        }
                    }
                } header: { Text("操作说明").textCase(nil) }

                if selectedOs == .mac || selectedOs == .linux || selectedOs == .vps {
                    Section {
                        Text(DeviceInstallGuide.uninstallCommand(for: selectedOs))
                            .font(.system(size: 11, design: .monospaced))
                            .foregroundStyle(.secondary)
                            .textSelection(.enabled)
                    } header: { Text("卸载命令").textCase(nil) }
                }
            }
            .navigationTitle("在新设备上安装 Hand")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .confirmationAction) {
                    Button("完成") { dismiss() }
                }
            }
        }
    }
}

// MARK: - 设备详情 Sheet

private struct DeviceDetailSheet: View {
    @State var device: AgentRecord
    var onUpdated: () -> Void
    var onNavigateRoute: (String) -> Void
    @Environment(\.dismiss) private var dismiss

    @State private var isProbing = false
    @State private var probeResult: String?
    @State private var remoteHello: RemoteHello?
    @State private var isAuthorizingFolder = false
    @State private var authResult: String?
    @State private var directoryFiles: [RemoteFileEntry] = []
    @State private var isListingFiles = false
    @State private var showUnpairConfirm = false
    @State private var showDeleteConfirm = false
    @State private var fileOpResult: String?
    @State private var isDeleted = false
    @State private var isRediscovering = false
    @State private var rediscoverResult: String?
    @State private var showHandUpdateHint = false
    @State private var controlBusy = false
    @State private var controlResult: String?
    @State private var screenshotImage: UIImage?
    @State private var screenshotPixelSize: (width: Int, height: Int)?
    @State private var clickArmed = false

    var body: some View {
        NavigationStack {
            Form {
                Section {
                    HStack {
                        Text("设备名称")
                            .font(.subheadline)
                            .foregroundStyle(.secondary)
                            .frame(width: 64, alignment: .leading)
                        // 改名（控制对齐批一，2026-11-27）：与下方地址同
                        // 口径即改即存；清空输入时不把空名落盘，保留上
                        // 一个非空名，字段本身可清空重打。
                        TextField("设备名称", text: Binding(
                            get: { device.displayName },
                            set: { val in
                                device.displayName = val
                                if !val.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty {
                                    try? LocalData.shared.agents.saveAgent(device)
                                    onUpdated()
                                }
                            }
                        ))
                        .autocorrectionDisabled()
                    }
                    LabeledContent("设备 ID", value: device.deviceId ?? device.agentId)
                    LabeledContent("连接状态") {
                        statusBadge(for: device.memberConnectionState)
                    }

                    HStack {
                        Text("地址")
                            .font(.subheadline)
                            .foregroundStyle(.secondary)
                            .frame(width: 44, alignment: .leading)
                        TextField("如 100.x.x.x:18743", text: Binding(
                            get: { device.baseUrl ?? "" },
                            set: { val in
                                device.baseUrl = val.trimmingCharacters(in: .whitespacesAndNewlines)
                                try? LocalData.shared.agents.saveAgent(device)
                                onUpdated()
                            }
                        ))
                        .textInputAutocapitalization(.never)
                        .autocorrectionDisabled()
                        .font(.system(.body, design: .monospaced))
                    }

                    Button(isProbing ? "正在连接探测…" : "测试连接并更新状态") {
                        probeRealConnection()
                    }
                    .disabled(isProbing || (device.baseUrl?.isEmpty ?? true))

                    if let probeResult {
                        Text(probeResult)
                            .font(.caption)
                            .foregroundStyle(probeResult.contains("成功") ? .green : .red)
                    }
                } header: { Text("设备标识与连接").textCase(nil) }

                if let hello = remoteHello {
                    Section {
                        ForEach(hello.agents) { ag in
                            HStack {
                                VStack(alignment: .leading, spacing: 2) {
                                    Text(ag.displayName).font(.subheadline.weight(.medium))
                                    Text("路径：\(ag.folder)").font(.caption2).foregroundStyle(.secondary)
                                }
                                Spacer()
                                Text(ag.available ? "可用" : "未安装")
                                    .font(.caption2)
                                    .foregroundStyle(ag.available ? .green : .secondary)
                            }
                        }
                        Button("进入 Agent 管理配置 / 调度 Agent") {
                            dismiss()
                            onNavigateRoute("agents")
                        }
                        .font(.caption)
                        // 重新发现 Agent（控制对齐批一，2026-11-27，与
                        // 安卓设备卡同名动作同语义）：重探 hello，把新
                        // 出现的可用 Agent 按自动发现同一构造补建记录；
                        // 已存在的（含绑在其他设备上的）不重复建、不改绑。
                        Button(isRediscovering ? "正在重新发现…" : "重新发现 Agent") {
                            rediscoverAgents()
                        }
                        .font(.caption)
                        .disabled(isRediscovering)
                        if let rediscoverResult {
                            Text(rediscoverResult)
                                .font(.caption2)
                                .foregroundStyle(.secondary)
                        }
                    } header: { Text("承载 Agent（只读关联信息 · \(hello.agents.count) 个）").textCase(nil) } footer: {
                        Text("设备仅作为执行宿主，点此卡片只管理设备连接本身；要修改、配置或增删 Agent，请前往 Agent 管理。")
                    }
                }

                Section {
                    TextField("工作目录路径", text: Binding(
                        get: { device.deviceFolder ?? "" },
                        set: { val in
                            device.deviceFolder = val
                            try? LocalData.shared.agents.saveAgent(device)
                            onUpdated()
                        }
                    ))
                    .textInputAutocapitalization(.never)
                    .autocorrectionDisabled()

                    Button("向目标机授权此目录 (authorizeProjectFolder)") {
                        authorizeDirectory()
                    }
                    .disabled(isAuthorizingFolder || (device.deviceFolder?.isEmpty ?? true))

                    if let authResult {
                        Text(authResult)
                            .font(.caption)
                            .foregroundStyle(authResult.contains("成功") ? .green : .red)
                    }
                } header: { Text("工作区目录授权").textCase(nil) }

                Section {
                    Button(isListingFiles ? "正在读取目录…" : "列出授权工作区文件 (listDirectory)") {
                        loadDirectoryFiles()
                    }
                    .disabled(isListingFiles || (device.deviceFolder?.isEmpty ?? true))

                    if !directoryFiles.isEmpty {
                        VStack(alignment: .leading, spacing: 4) {
                            Text("目录文件列表（\(directoryFiles.count) 项）：")
                                .font(.caption.weight(.semibold))
                            ForEach(directoryFiles.prefix(10)) { item in
                                Label(item.name, systemImage: item.isDir ? "folder.fill" : "doc.text")
                                    .font(.caption)
                                    .foregroundStyle(item.isDir ? .blue : .primary)
                            }
                        }
                    }

                    if let fileOpResult {
                        Text(fileOpResult)
                            .font(.caption)
                            .foregroundStyle(.blue)
                    }
                } header: { Text("远程文件管理 (Hand 协议)").textCase(nil) }

                // 设备控制（截图 / 点击 / 状态）：走 HandClient
                // .requestHandAdmin 的 device_admin 动作（screen_capture /
                // screen_click / device_status，confirmed=true）。未配对
                // 时按钮禁用并说明；失败原样显示服务端错误，不假成功。
                Section {
                    if !isLocallyAuthorized {
                        Text("尚未完成配对，设备控制不可用：请先完成配对后再截图、点击或查看状态。")
                            .font(.caption)
                            .foregroundStyle(.secondary)
                    }
                    Button("截图") { captureScreenshot() }
                        .disabled(controlBusy || !isLocallyAuthorized || (device.baseUrl?.isEmpty ?? true))
                    Button(screenshotPixelSize == nil ? "点击（先截图）" : (clickArmed ? "取消点击" : "点击")) {
                        if screenshotPixelSize == nil {
                            controlResult = "先点「截图」拿到设备画面，再点图上位置发送点击。"
                        } else {
                            clickArmed.toggle()
                            controlResult = clickArmed
                                ? "已进入点击模式：点截图上要点击的位置。"
                                : "已取消点击模式。"
                        }
                    }
                    .disabled(controlBusy || !isLocallyAuthorized || screenshotPixelSize == nil)
                    Button("状态") { loadDeviceStatus() }
                        .disabled(controlBusy || !isLocallyAuthorized || (device.baseUrl?.isEmpty ?? true))

                    if let screenshotImage, let pixelSize = screenshotPixelSize {
                        GeometryReader { geo in
                            Image(uiImage: screenshotImage)
                                .resizable()
                                .scaledToFit()
                                .frame(width: geo.size.width, height: geo.size.height)
                                .contentShape(Rectangle())
                                .gesture(
                                    DragGesture(minimumDistance: 0)
                                        .onEnded { value in
                                            handleScreenshotTap(
                                                location: value.location,
                                                viewSize: geo.size,
                                                pixelSize: pixelSize
                                            )
                                        },
                                    // 未进入点击模式时不抢滚动手势。
                                    including: clickArmed ? .all : .none
                                )
                        }
                        .frame(height: 360)
                        .accessibilityLabel("设备截图")
                    }

                    if let controlResult {
                        Text(controlResult)
                            .font(.caption)
                            .foregroundStyle(.secondary)
                            .textSelection(.enabled)
                    }
                } header: { Text("设备控制").textCase(nil) }

                Section {
                    Button("查看关联任务") { onNavigateRoute("tasks") }
                    if isLocallyAuthorized {
                        // 更新 Hand（控制对齐批一，2026-11-27）：入口先
                        // 立起来；iOS 端尚未集成 Hand 自更新通道（安卓
                        // 端已具备），点开给诚实说明，不假装能更新。
                        Button("更新 Hand") {
                            showHandUpdateHint = true
                        }
                    }
                    if isLocallyAuthorized {
                        Button("取消配对并撤销凭据", role: .destructive) {
                            showUnpairConfirm = true
                        }
                    }
                    Button("删除设备", role: .destructive) {
                        showDeleteConfirm = true
                    }
                } header: { Text("管理操作").textCase(nil) }
            }
            .navigationTitle("设备详情")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .confirmationAction) {
                    Button("完成") { dismiss() }
                }
            }
            .alert("确认取消配对", isPresented: $showUnpairConfirm) {
                Button("取消", role: .cancel) { }
                Button("取消配对并撤销凭据", role: .destructive) {
                    unpairAndRevokeDevice()
                }
            } message: {
                Text("确定要取消与「\(device.displayName)」的配对吗？本地与远端配对凭据将被安全撤销。")
            }
            .alert("确认删除设备", isPresented: $showDeleteConfirm) {
                Button("取消", role: .cancel) { }
                Button("删除设备", role: .destructive) {
                    deleteDeviceRecord(device: device)
                    dismiss()
                }
            } message: {
                Text("确定删除设备「\(device.displayName)」吗？只删这条设备记录：这台设备上的 Agent 记录、项目和会话都不删，之后可以重新添加这台设备。")
            }
            .alert("更新 Hand", isPresented: $showHandUpdateHint) {
                Button("知道了", role: .cancel) { }
            } message: {
                Text("iOS 端暂未集成 Hand 自更新通道（安卓端可从设备卡片更新）。请在目标设备上运行 Hand 的更新命令，或用安卓端完成更新。")
            }
            .onAppear {
                probeRealConnection()
            }
        }
    }

    /// 重新发现 Agent（控制对齐批一，2026-11-27）：重探 hello 并补建
    /// 新 Agent 记录。构造与去重与「添加 Agent」自动发现完全同口径
    /// （fullId = 设备 id + Agent id；裸 id 已存在也跳过，防跨设备改绑）。
    private func rediscoverAgents() {
        guard let raw = device.baseUrl, !raw.isEmpty else { return }
        let (host, port) = parseHostAndPort(raw)
        isRediscovering = true
        rediscoverResult = nil
        Task {
            do {
                let hello = try await HandClient.shared.probeHello(host: host, port: port)
                await MainActor.run {
                    self.isRediscovering = false
                    self.remoteHello = hello
                    LocalData.shared.chatPrefs.noteHelloAcpModels(hello)
                    let devId = self.device.deviceId ?? self.device.agentId
                    let existing = (try? LocalData.shared.agents.listAgents()) ?? []
                    let existingIds = Set(existing.map(\.agentId))
                    var added = 0
                    var skipped = 0
                    for ag in hello.agents where ag.available && !ag.folder.isEmpty {
                        let fullId = "\(devId):\(ag.agentId)"
                        if existingIds.contains(fullId) || existingIds.contains(ag.agentId) {
                            skipped += 1
                            continue
                        }
                        let rec = AgentRecord(
                            agentId: fullId,
                            displayName: "\(ag.displayName) (\(self.device.displayName))",
                            kind: .device,
                            access: .cli,
                            baseUrl: self.device.baseUrl,
                            lastTestSummary: "设备 Agent · \(ag.folder)",
                            memberConnectionState: "CONNECTED",
                            deviceId: devId,
                            deviceFolder: ag.folder
                        )
                        try? LocalData.shared.agents.saveAgent(rec)
                        added += 1
                    }
                    self.rediscoverResult = "重新发现完成：新增 \(added) 个 Agent，已有 \(skipped) 个未重复添加。"
                    onUpdated()
                }
            } catch {
                await MainActor.run {
                    self.isRediscovering = false
                    self.rediscoverResult = "重新发现失败：\(error.localizedDescription)"
                }
            }
        }
    }

    private var isLocallyAuthorized: Bool {
        let devId = device.deviceId ?? device.agentId
        return HandIdentityManager.getPeerPublicKey(deviceId: devId) != nil || device.authRef != nil
    }

    private func unpairAndRevokeDevice() {
        let devId = device.deviceId ?? device.agentId
        if let raw = device.baseUrl, !raw.isEmpty {
            let (host, port) = parseHostAndPort(raw)
            Task {
                _ = try? await HandClient.shared.unpairDevice(host: host, port: port, targetDeviceId: devId)
            }
        }
        HandIdentityManager.deleteDeviceCredentials(deviceId: devId)
        device.memberConnectionState = "NOT_CONNECTED"
        device.authRef = nil
        device.lastTestSummary = "已取消配对，本地与远端凭据均已安全撤销"
        try? LocalData.shared.agents.saveAgent(device)
        if let all = try? LocalData.shared.agents.listAgents() {
            for var child in all where child.kind == .device && child.deviceId == devId && child.agentId != devId {
                child.memberConnectionState = "NOT_CONNECTED"
                try? LocalData.shared.agents.saveAgent(child)
            }
        }
        onUpdated()
        probeResult = "已成功取消配对，Keychain 凭据已安全撤销。"
    }

    private func deleteDeviceRecord(device: AgentRecord) {
        isDeleted = true
        let devId = device.deviceId ?? device.agentId
        if let raw = device.baseUrl, !raw.isEmpty {
            let (host, port) = parseHostAndPort(raw)
            Task {
                _ = try? await HandClient.shared.unpairDevice(host: host, port: port, targetDeviceId: devId)
            }
        }
        HandIdentityManager.deleteDeviceCredentials(deviceId: devId)
        if device.agentId != devId {
            HandIdentityManager.deleteDeviceCredentials(deviceId: device.agentId)
        }
        try? LocalData.shared.agents.deleteDeviceCascade(deviceId: devId)
        if device.agentId != devId {
            try? LocalData.shared.agents.deleteAgent(agentId: device.agentId)
        }
        // 核心规则：删设备只删设备、删 Agent 只删 Agent，互不级联，不影响任务、项目或会话
        onUpdated()
    }

    private func probeRealConnection() {
        guard !isDeleted else { return }
        guard let raw = device.baseUrl, !raw.isEmpty else { return }
        let (host, port) = parseHostAndPort(raw)

        isProbing = true
        probeResult = nil

        Task {
            do {
                let hello = try await HandClient.shared.probeHello(host: host, port: port)
                await MainActor.run {
                    guard !self.isDeleted else { return }
                    guard (try? LocalData.shared.agents.getAgent(agentId: self.device.agentId)) != nil else { return }
                    self.isProbing = false
                    self.remoteHello = hello
                    LocalData.shared.chatPrefs.noteHelloAcpModels(hello)
                    self.device.memberConnectionState = hello.clientStatus == "APPROVED" ? "CONNECTED" : "PENDING"
                    self.device.lastTestSummary = "已连接（在线）"
                    try? LocalData.shared.agents.saveAgent(self.device)
                    // 同步属于该设备的所有子 Agent 地址与连接状态
                    if let all = try? LocalData.shared.agents.listAgents() {
                        let devId = self.device.deviceId ?? self.device.agentId
                        for var child in all where child.kind == .device && child.deviceId == devId && child.agentId != devId {
                            child.baseUrl = self.device.baseUrl
                            child.memberConnectionState = self.device.memberConnectionState
                            try? LocalData.shared.agents.saveAgent(child)
                        }
                    }
                    self.probeResult = "连接成功！\(hello.displayName) 在线。"
                    onUpdated()
                }
            } catch {
                await MainActor.run {
                    guard !self.isDeleted else { return }
                    guard (try? LocalData.shared.agents.getAgent(agentId: self.device.agentId)) != nil else { return }
                    self.isProbing = false
                    self.device.memberConnectionState = "NOT_CONNECTED"
                    self.device.lastTestSummary = "连接失败：\(error.localizedDescription)"
                    try? LocalData.shared.agents.saveAgent(self.device)
                    self.probeResult = "连接失败：\(error.localizedDescription)"
                    onUpdated()
                }
            }
        }
    }

    private func authorizeDirectory() {
        guard let raw = device.baseUrl, !raw.isEmpty, let targetFolder = device.deviceFolder, !targetFolder.isEmpty else { return }
        let (host, port) = parseHostAndPort(raw)
        let devId = device.deviceId ?? device.agentId

        isAuthorizingFolder = true
        authResult = nil

        Task {
            do {
                _ = try await HandClient.shared.authorizeProjectFolder(host: host, port: port, targetDeviceId: devId, folder: targetFolder)
                await MainActor.run {
                    self.isAuthorizingFolder = false
                    self.authResult = "授权目录成功！远端工作区已激活：\(targetFolder)"
                    onUpdated()
                }
            } catch {
                await MainActor.run {
                    self.isAuthorizingFolder = false
                    self.authResult = "授权目录失败：\(error.localizedDescription)"
                }
            }
        }
    }

    private func loadDirectoryFiles() {
        guard let raw = device.baseUrl, !raw.isEmpty, let targetFolder = device.deviceFolder, !targetFolder.isEmpty else { return }
        let (host, port) = parseHostAndPort(raw)
        let devId = device.deviceId ?? device.agentId

        isListingFiles = true
        fileOpResult = nil

        Task {
            do {
                let items = try await HandClient.shared.listDirectory(host: host, port: port, targetDeviceId: devId, folder: targetFolder)
                await MainActor.run {
                    self.isListingFiles = false
                    self.directoryFiles = items
                    self.fileOpResult = "成功读取 \(items.count) 个文件/子目录。"
                }
            } catch {
                await MainActor.run {
                    self.isListingFiles = false
                    self.fileOpResult = "读取目录失败：\(error.localizedDescription)"
                }
            }
        }
    }

    // MARK: - 设备控制（截图 / 点击 / 状态）

    private func runDeviceControl(
        action: String,
        args: [String: String] = [:],
        onOk: @escaping ([String: String]) -> Void
    ) {
        guard let raw = device.baseUrl, !raw.isEmpty else {
            controlResult = "失败：设备地址为空，请先填地址并完成配对。"
            return
        }
        guard !controlBusy else {
            controlResult = "上一个设备控制请求还没回来，请稍等。"
            return
        }
        let (host, port) = parseHostAndPort(raw)
        let devId = device.deviceId ?? device.agentId
        controlBusy = true
        Task {
            do {
                let result = try await HandClient.shared.requestHandAdmin(
                    host: host,
                    port: port,
                    targetDeviceId: devId,
                    action: action,
                    args: args
                )
                await MainActor.run {
                    self.controlBusy = false
                    onOk(result)
                }
            } catch {
                await MainActor.run {
                    self.controlBusy = false
                    self.controlResult = "失败：\(error.localizedDescription)"
                }
            }
        }
    }

    private func captureScreenshot() {
        controlResult = "正在截图…"
        runDeviceControl(action: "screen_capture") { args in
            let image = DeviceControlLogic.screenshotBase64(args: args)
                .flatMap { Data(base64Encoded: $0) }
                .flatMap { UIImage(data: $0) }
            guard let image, let cgImage = image.cgImage else {
                self.screenshotImage = nil
                self.screenshotPixelSize = nil
                self.clickArmed = false
                self.controlResult =
                    "截图失败：回包里没有可显示的 PNG 图片（format=\(args["format"] ?? "未返回")）。"
                return
            }
            self.screenshotImage = image
            self.screenshotPixelSize = (cgImage.width, cgImage.height)
            self.clickArmed = false
            self.controlResult =
                "截图 \(cgImage.width)×\(cgImage.height)。点「点击」后，再点图上要点击的位置。"
        }
    }

    private func loadDeviceStatus() {
        controlResult = "正在读取设备状态…"
        runDeviceControl(action: "device_status") { args in
            self.controlResult = DeviceControlLogic.deviceStatusSummary(args: args)
        }
    }

    private func handleScreenshotTap(
        location: CGPoint,
        viewSize: CGSize,
        pixelSize: (width: Int, height: Int)
    ) {
        guard clickArmed else { return }
        guard let coords = DeviceControlLogic.mapTapToImageCoords(
            tapX: Double(location.x),
            tapY: Double(location.y),
            viewWidth: Double(viewSize.width),
            viewHeight: Double(viewSize.height),
            imageWidth: pixelSize.width,
            imageHeight: pixelSize.height
        ) else {
            controlResult = "点的位置不在截图画面内，未发送点击。"
            return
        }
        clickArmed = false
        controlResult = "正在点击 (\(coords.x), \(coords.y))…"
        runDeviceControl(
            action: "screen_click",
            args: ["x": String(coords.x), "y": String(coords.y)]
        ) { _ in
            self.controlResult =
                "已点击 (\(coords.x), \(coords.y))。画面可能已变化，建议重新截图确认。"
        }
    }

    private func parseHostAndPort(_ raw: String) -> (String, Int) {
        let clean = raw.replacingOccurrences(of: "http://", with: "").replacingOccurrences(of: "https://", with: "")
        let parts = clean.split(separator: ":")
        if parts.count >= 2, let p = Int(parts[1]) {
            return (String(parts[0]), p)
        }
        return (clean, 18743)
    }

    private func statusBadge(for state: String) -> some View {
        let (text, color): (String, Color) = {
            switch state {
            case "CONNECTED": return ("已连接", .green)
            case "PENDING": return ("待配对", .orange)
            case "DENIED": return ("权限不足", .red)
            default: return ("未连接", .secondary)
            }
        }()
        return Text(text)
            .font(.caption2.weight(.bold))
            .foregroundStyle(color)
            .padding(.horizontal, 6)
            .padding(.vertical, 2)
            .background(color.opacity(0.12), in: Capsule())
    }
}
