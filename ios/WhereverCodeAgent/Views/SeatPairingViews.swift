// WhereverCode Agent — iOS
//
// 云端 MCP 席位一键添加 + 扫码/粘贴配对的界面层（fb50bab5 收尾两项）。
// 核心口径在 Services/SeatPairing.swift：预设造记录走 CloudAgentForm，
// 配对内容走 SeatPairingParser（命中敏感字段整包拒绝）。这里只做表单
// 与落库接线。安全边界：
//  - 新云端席位一律以「本地已登记 / NOT_CONNECTED / 未验证」出生，
//    对方 App 拿自己的钥匙来连，App 不替云端席位发送任何东西；
//  - 网页席位的发送门 WebSeatSendGuard 在 WebSeat.swift /
//    WebSeatDriver.swift 里，与本文件无关、未被触碰；
//  - 设备 Hand 配对只解析预填，真配对必须在设备页与真机核对指纹，
//    粘贴/扫码内容不能跳过指纹核对（四分法：设备配对归设备页）。

import AVFoundation
import SwiftUI
import UIKit

extension CloudSeatPreset: Identifiable {
    public var id: String { presetId }
}

// MARK: - 云端 MCP 一键添加（视图模型）

@MainActor
public final class CloudSeatAddViewModel: ObservableObject {
    public let preset: CloudSeatPreset
    @Published public var displayName: String
    @Published public var agentId: String
    @Published public var keyRef: String
    @Published public var errorText: String?

    private let existingIds: () -> [String]
    private let saver: (AgentRecord) -> Bool

    public init(preset: CloudSeatPreset,
                existingIds: @escaping () -> [String],
                saver: @escaping (AgentRecord) -> Bool) {
        self.preset = preset
        self.existingIds = existingIds
        self.saver = saver
        let unique = CloudSeatIds.uniqueAgentId(
            base: preset.agentIdPrefix, existing: existingIds())
        self.displayName = preset.displayName
        self.agentId = unique
        self.keyRef = "key:\(unique)"
    }

    public convenience init(preset: CloudSeatPreset) {
        self.init(
            preset: preset,
            existingIds: {
                let records = (try? LocalData.shared.agents.listAgents()) ?? []
                return records.map { $0.agentId }
            },
            saver: { record in
                (try? LocalData.shared.agents.saveAgent(record)) != nil
            })
    }

    /// 保存成功返回席位显示名；失败把原因写进 errorText 并返回 nil。
    @discardableResult
    public func save() -> String? {
        errorText = nil
        let id = agentId.trimmingCharacters(in: .whitespaces)
        guard !id.isEmpty else {
            errorText = "Agent 标识不能为空"
            return nil
        }
        guard !existingIds().contains(id) else {
            errorText = "标识「\(id)」已被占用，换一个再保存"
            return nil
        }
        let ref = keyRef.trimmingCharacters(in: .whitespaces)
        switch preset.buildRecord(agentId: id, keyRef: ref.isEmpty ? "key:\(id)" : ref) {
        case .rejected(let why):
            errorText = why
            return nil
        case .ok(var record):
            let name = displayName.trimmingCharacters(in: .whitespaces)
            if !name.isEmpty { record.displayName = name }
            guard saver(record) else {
                errorText = "保存失败：本机登记表写入不成功"
                return nil
            }
            return record.displayName
        }
    }
}

// MARK: - 云端 MCP 一键添加（表单）

public struct CloudSeatPresetFormView: View {
    @StateObject private var model: CloudSeatAddViewModel
    var onSaved: (String) -> Void
    @Environment(\.dismiss) private var dismiss

    public init(preset: CloudSeatPreset, onSaved: @escaping (String) -> Void) {
        _model = StateObject(wrappedValue: CloudSeatAddViewModel(preset: preset))
        self.onSaved = onSaved
    }

    public var body: some View {
        NavigationStack {
            Form {
                Section {
                    TextField("显示名称", text: $model.displayName)
                    TextField("Agent 标识", text: $model.agentId)
                        .textInputAutocapitalization(.never)
                        .autocorrectionDisabled()
                    TextField("钥匙引用名", text: $model.keyRef)
                        .textInputAutocapitalization(.never)
                        .autocorrectionDisabled()
                } header: {
                    Text("云端 MCP 席位").textCase(nil)
                } footer: {
                    Text("钥匙只存引用名，真钥匙只存本机钥匙串、不进记录；标识撞名时已自动避让，可改。")
                }

                Section {
                    LabeledContent("角色", value: CloudAgent.rolesLabel(model.preset.defaultRoles))
                    LabeledContent("派活", value: model.preset.defaultCanDispatch ? "允许它派活" : "只领活、不派活")
                    LabeledContent("出生状态", value: "未连接 · 未验证")
                } header: {
                    Text("预设口径").textCase(nil)
                } footer: {
                    Text(model.preset.setupHint)
                }

                if let error = model.errorText {
                    Section {
                        Text(error).font(.caption).foregroundStyle(.red)
                    }
                }

                Section {
                    Button("添加席位") {
                        if let name = model.save() { onSaved(name) }
                    }
                }
            }
            .navigationTitle("一键添加 \(model.preset.displayName)")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button("取消") { dismiss() }
                }
            }
        }
    }
}

// MARK: - 扫码/粘贴配对（视图模型）

@MainActor
public final class SeatPairingViewModel: ObservableObject {
    @Published public var input: String = ""
    @Published public private(set) var payload: PairingQrPayload?
    @Published public private(set) var errorText: String?
    @Published public private(set) var savedAgentName: String?

    private let existingIds: () -> [String]
    private let saver: (AgentRecord) -> Bool

    public init(existingIds: @escaping () -> [String],
                saver: @escaping (AgentRecord) -> Bool) {
        self.existingIds = existingIds
        self.saver = saver
    }

    public convenience init() {
        self.init(
            existingIds: {
                let records = (try? LocalData.shared.agents.listAgents()) ?? []
                return records.map { $0.agentId }
            },
            saver: { record in
                (try? LocalData.shared.agents.saveAgent(record)) != nil
            })
    }

    public func parseInput() {
        errorText = nil
        payload = nil
        savedAgentName = nil
        switch SeatPairingParser.parse(input) {
        case .ok(let parsed):
            payload = parsed
        case .rejected(let why):
            errorText = why
        }
    }

    /// 扫码与粘贴走同一条解析路：扫到的原文直接灌进来解析。
    public func applyScannedText(_ text: String) {
        input = text
        parseInput()
    }

    /// 云端席位载荷落座时用的标识（按名称生成并自动避让）。
    public func cloudSeatAgentId(name: String) -> String {
        CloudSeatIds.uniqueAgentId(base: name, existing: existingIds())
    }

    /// 确认落座：只对云端 MCP 席位载荷生效（设备配对不在这里落座）。
    @discardableResult
    public func confirmCloudSeat() -> Bool {
        guard let payload,
              case .cloudMcpSeat(let name, let roles, let canDispatch, let endpoint) = payload
        else { return false }
        let agentId = cloudSeatAgentId(name: name)
        switch CloudAgentForm.buildRecord(
            name: name, agentId: agentId, cloudHomeDeviceId: nil,
            roles: roles, canDispatch: canDispatch, keyRef: "key:\(agentId)",
            capabilities: ["mcp", "cloud-seat"], dispatchable: true,
            knownLimits: nil, existing: nil) {
        case .rejected(let why):
            errorText = why
            return false
        case .ok(var record):
            if let endpoint { record.baseUrl = endpoint }
            guard saver(record) else {
                errorText = "保存失败：本机登记表写入不成功"
                return false
            }
            savedAgentName = record.displayName
            return true
        }
    }

    public func summaryLines(for payload: PairingQrPayload) -> [String] {
        switch payload {
        case .handDevicePair(let name, let host, let port, let code, let fp, let publicHost):
            var lines = ["类型：设备 Hand 配对", "名称：\(name)", "地址：\(host):\(port)"]
            lines.append(code != nil ? "配对码：已附带（6 位）" : "配对码：未附带")
            if let fp { lines.append("指纹前缀：\(fp)") }
            if let publicHost { lines.append("公网地址：\(publicHost)") }
            return lines
        case .cloudMcpSeat(let name, let roles, let canDispatch, let endpoint):
            var lines = [
                "类型：云端 MCP 席位",
                "名称：\(name)",
                "角色：\(CloudAgent.rolesLabel(roles))",
                "派活：\(canDispatch ? "允许它派活" : "只领活、不派活")",
            ]
            if let endpoint { lines.append("端点：\(endpoint)") }
            return lines
        }
    }
}

// MARK: - 扫码/粘贴配对（页面）

public struct SeatPairingView: View {
    @StateObject private var model = SeatPairingViewModel()
    var onSaved: (String) -> Void
    @Environment(\.dismiss) private var dismiss
    @State private var showScanner = false
    @State private var scannerNote: String?

    public init(onSaved: @escaping (String) -> Void) {
        self.onSaved = onSaved
    }

    public var body: some View {
        NavigationStack {
            Form {
                Section {
                    TextField("粘贴 wherevercode:// 配对链接或配对 JSON",
                              text: $model.input, axis: .vertical)
                        .lineLimit(3...6)
                        .textInputAutocapitalization(.never)
                        .autocorrectionDisabled()
                    HStack {
                        Button("从剪贴板粘贴") {
                            if let text = UIPasteboard.general.string {
                                model.input = text
                                model.parseInput()
                            }
                        }
                        Spacer()
                        Button("解析") { model.parseInput() }
                    }
                    Button {
                        showScanner = true
                    } label: {
                        Label("扫码配对", systemImage: "qrcode.viewfinder")
                    }
                    if let scannerNote {
                        Text(scannerNote).font(.caption).foregroundStyle(.secondary)
                    }
                } header: {
                    Text("扫码 / 粘贴配对").textCase(nil)
                } footer: {
                    Text("配对内容只带连接坐标与一次性配对码；带凭证字段（token/key/secret 等）的内容会被整包拒绝，钥匙永远在本机生成。")
                }

                if let error = model.errorText {
                    Section {
                        Text(error).font(.caption).foregroundStyle(.red)
                    }
                }

                if let payload = model.payload {
                    Section {
                        ForEach(model.summaryLines(for: payload), id: \.self) { line in
                            Text(line).font(.subheadline)
                        }
                        switch payload {
                        case .cloudMcpSeat:
                            Button("确认添加云端席位") {
                                if model.confirmCloudSeat(),
                                   let name = model.savedAgentName {
                                    onSaved(name)
                                }
                            }
                        case .handDevicePair:
                            Text("设备配对要在「设备」页与真机完成：核对服务端指纹并输入配对码后才落座，粘贴/扫码内容不能跳过指纹核对。以上是解析出的预填信息。")
                                .font(.caption)
                                .foregroundStyle(.secondary)
                        }
                    } header: {
                        Text("解析结果").textCase(nil)
                    }
                }
            }
            .navigationTitle("扫码 / 粘贴配对")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button("取消") { dismiss() }
                }
            }
            .sheet(isPresented: $showScanner) {
                QRScannerView(
                    onScan: { text in
                        showScanner = false
                        model.applyScannedText(text)
                    },
                    onUnavailable: { note in
                        showScanner = false
                        scannerNote = note
                    })
                .ignoresSafeArea()
            }
        }
    }
}

// MARK: - 扫码（AVFoundation 二维码读取）

/// iOS 常规扫码入口：AVCaptureSession + QR 元数据读取，单次命中即回调。
/// 无相机（如模拟器）或未授权时走 onUnavailable，页面改走粘贴路径。
struct QRScannerView: UIViewControllerRepresentable {
    var onScan: (String) -> Void
    var onUnavailable: (String) -> Void

    func makeUIViewController(context: Context) -> QRScannerViewController {
        let controller = QRScannerViewController()
        controller.onScan = onScan
        controller.onUnavailable = onUnavailable
        return controller
    }

    func updateUIViewController(_ uiViewController: QRScannerViewController, context: Context) {}
}

final class QRScannerViewController: UIViewController, AVCaptureMetadataOutputObjectsDelegate {
    var onScan: ((String) -> Void)?
    var onUnavailable: ((String) -> Void)?

    private let session = AVCaptureSession()
    private var previewLayer: AVCaptureVideoPreviewLayer?
    private var finished = false

    override func viewDidLoad() {
        super.viewDidLoad()
        view.backgroundColor = .black
        switch AVCaptureDevice.authorizationStatus(for: .video) {
        case .authorized:
            setupCamera()
        case .notDetermined:
            AVCaptureDevice.requestAccess(for: .video) { [weak self] granted in
                DispatchQueue.main.async {
                    if granted {
                        self?.setupCamera()
                    } else {
                        self?.onUnavailable?("相机未授权，无法扫码；请改用粘贴配对内容。")
                    }
                }
            }
        default:
            onUnavailable?("相机不可用或未授权，无法扫码；请改用粘贴配对内容。")
        }
    }

    private func setupCamera() {
        guard let device = AVCaptureDevice.default(for: .video),
              let input = try? AVCaptureDeviceInput(device: device),
              session.canAddInput(input) else {
            onUnavailable?("这台设备没有可用相机（如模拟器），请改用粘贴配对内容。")
            return
        }
        session.addInput(input)
        let output = AVCaptureMetadataOutput()
        guard session.canAddOutput(output) else {
            onUnavailable?("这台设备无法扫码，请改用粘贴配对内容。")
            return
        }
        session.addOutput(output)
        output.setMetadataObjectsDelegate(self, queue: .main)
        output.metadataObjectTypes = [.qr]
        let layer = AVCaptureVideoPreviewLayer(session: session)
        layer.videoGravity = .resizeAspectFill
        layer.frame = view.bounds
        view.layer.addSublayer(layer)
        previewLayer = layer
        startSession()
    }

    private func startSession() {
        let session = self.session
        DispatchQueue.global(qos: .userInitiated).async {
            if !session.isRunning { session.startRunning() }
        }
    }

    override func viewDidLayoutSubviews() {
        super.viewDidLayoutSubviews()
        previewLayer?.frame = view.bounds
    }

    override func viewWillDisappear(_ animated: Bool) {
        super.viewWillDisappear(animated)
        let session = self.session
        DispatchQueue.global(qos: .userInitiated).async {
            if session.isRunning { session.stopRunning() }
        }
    }

    func metadataOutput(_ output: AVCaptureMetadataOutput,
                        didOutput metadataObjects: [AVMetadataObject],
                        from connection: AVCaptureConnection) {
        guard !finished,
              let object = metadataObjects.first as? AVMetadataMachineReadableCodeObject,
              let text = object.stringValue, !text.isEmpty else { return }
        finished = true
        onScan?(text)
    }
}
