// WhereverCode Agent — iOS
// Pairing scan view: camera QR scan + paste-link fallback.
import SwiftUI
import AVFoundation

struct PairingScanView: View {
    @ObservedObject var appState: AppState
    @Environment(\.dismiss) private var dismiss
    @State private var pasteText = ""
    @State private var isWorking = false
    @State private var errorText: String?
    @State private var successText: String?
    @State private var cameraDenied = false
    @State private var showPaste = false

    var body: some View {
        Form {
            Section {
                if cameraDenied {
                    Text("相机不可用或未授权：请在系统设置里允许相机，或使用下方「粘贴配对链接」。")
                        .font(.subheadline).foregroundStyle(.orange)
                } else {
                    QRScannerView { raw in
                        Task { await handle(raw) }
                    } onUnavailable: {
                        cameraDenied = true
                    }
                    .frame(height: 260)
                    Text("对准管理员给的配对二维码即可连接，不用打字。")
                        .font(.caption).foregroundStyle(.secondary)
                }
                if isWorking { HStack { ProgressView(); Text("正在连接平台…").font(.subheadline).foregroundStyle(.secondary) } }
                if let successText { Text(successText).font(.subheadline).foregroundStyle(.green) }
                if let errorText { Text(errorText).font(.subheadline).foregroundStyle(.red) }
            } header: { Text("扫码连接").textCase(nil) }
            Section {
                DisclosureGroup("粘贴配对链接", isExpanded: $showPaste) {
                    TextField("粘贴配对链接", text: $pasteText)
                        .textInputAutocapitalization(.never).autocorrectionDisabled()
                    Button("用这个链接连接") { Task { await handle(pasteText) } }
                        .disabled(pasteText.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty || isWorking)
                }
            } header: { Text("其他方式").textCase(nil) }
        }
        .navigationTitle("更多连接方式")
    }

    private func handle(_ raw: String) async {
        guard !isWorking else { return }
        guard let payload = PairingPayload.parse(raw) else {
            errorText = "这不是有效的配对链接或二维码，请向管理员确认后重试。"
            return
        }
        isWorking = true; errorText = nil
        defer { isWorking = false }
        if let err = await appState.redeemPairing(payload: payload) {
            errorText = err
        } else {
            successText = "已连接平台。"
            dismiss()
        }
    }
}

/// Type-a-pairing-code sheet: the platform is picked from LAN discovery
/// (or preselected by tapping a discovered row); the code itself is the
/// only thing the user types. Redeems through the same endpoint as scan.
struct PairingCodeView: View {
    @ObservedObject var appState: AppState
    @Environment(\.dismiss) private var dismiss
    let platforms: [DiscoveredPlatform]
    @State private var selectedBaseURL: String
    @State private var code = ""
    @State private var isWorking = false
    @State private var errorText: String?
    @State private var successText: String?

    init(appState: AppState, platforms: [DiscoveredPlatform]) {
        self.appState = appState
        self.platforms = platforms
        _selectedBaseURL = State(initialValue: platforms.first?.baseURLString ?? "")
    }

    private var selectedPlatform: DiscoveredPlatform? {
        platforms.first { $0.baseURLString == selectedBaseURL }
    }

    var body: some View {
        Form {
            Section {
                if platforms.count > 1 {
                    Picker("平台", selection: $selectedBaseURL) {
                        ForEach(platforms) { p in
                            Text("\(p.name) · \(p.baseURLString)").tag(p.baseURLString)
                        }
                    }
                } else if let p = platforms.first {
                    LabeledContent("平台", value: "\(p.name) · \(p.baseURLString)")
                } else {
                    Text("还没发现平台：请确认手机与平台在同一 Wi-Fi，或用「更多方式」里的粘贴配对链接、高级设置连接。")
                        .font(.subheadline).foregroundStyle(.secondary)
                }
                TextField("配对码（v5pair_…）", text: $code)
                    .textInputAutocapitalization(.never).autocorrectionDisabled()
                if isWorking { HStack { ProgressView(); Text("正在连接平台…").font(.subheadline).foregroundStyle(.secondary) } }
                if let successText { Text(successText).font(.subheadline).foregroundStyle(.green) }
                if let errorText { Text(errorText).font(.subheadline).foregroundStyle(.red) }
                Button("连接") { Task { await connect() } }
                    .disabled(selectedPlatform == nil || isWorking)
            } header: { Text("输入配对码").textCase(nil) }
            Section {
                Text("配对码由平台管理员签发，10 分钟内有效、用一次就作废。")
                    .font(.subheadline).foregroundStyle(.secondary)
            } header: { Text("说明").textCase(nil) }
        }
        .navigationTitle("输入配对码连接")
    }

    private func connect() async {
        guard let platform = selectedPlatform, !isWorking else { return }
        if let err = PairingCodeInput.validate(code) {
            errorText = err
            return
        }
        isWorking = true; errorText = nil
        defer { isWorking = false }
        if let err = await appState.redeemPairingCode(baseURLString: platform.baseURLString, code: code) {
            errorText = err
        } else {
            successText = "已连接平台。"
            dismiss()
        }
    }
}

struct LocalUseInfoView: View {
    var body: some View {
        Form {
            Section {
                Text("本机平台（App 内置服务）尚在开发中，目前还不能在这里直接开启。")
                    .font(.subheadline)
                Text("当前可用的是：发现附近的平台点选连接、输入配对码，或在高级设置里手动填写地址与凭证。")
                    .font(.subheadline).foregroundStyle(.secondary)
                Text("本地对话与频道不依赖平台连接：没有连接平台时，你仍可以在本机使用本地对话与频道。")
                    .font(.subheadline).foregroundStyle(.secondary)
            } header: { Text("在本机使用").textCase(nil) }
        }
        .navigationTitle("在本机使用")
    }
}

struct QRScannerView: UIViewRepresentable {
    let onFound: (String) -> Void
    let onUnavailable: () -> Void

    func makeCoordinator() -> Coordinator { Coordinator(onFound: onFound, onUnavailable: onUnavailable) }

    func makeUIView(context: Context) -> UIView {
        let view = UIView()
        let coordinator = context.coordinator
        DispatchQueue.main.async {
            coordinator.setup(in: view)
        }
        return view
    }
    func updateUIView(_ uiView: UIView, context: Context) {}
    static func dismantleUIView(_ uiView: UIView, coordinator: Coordinator) { coordinator.stop() }

    final class Coordinator: NSObject, AVCaptureMetadataOutputObjectsDelegate {
        let onFound: (String) -> Void
        let onUnavailable: () -> Void
        private var session: AVCaptureSession?
        private var preview: AVCaptureVideoPreviewLayer?
        private var didFind = false

        init(onFound: @escaping (String) -> Void, onUnavailable: @escaping () -> Void) {
            self.onFound = onFound; self.onUnavailable = onUnavailable
        }
        func setup(in view: UIView) {
            guard AVCaptureDevice.default(for: .video) != nil else { onUnavailable(); return }
            switch AVCaptureDevice.authorizationStatus(for: .video) {
            case .denied, .restricted: onUnavailable(); return
            case .notDetermined:
                AVCaptureDevice.requestAccess(for: .video) { [weak self] granted in
                    DispatchQueue.main.async { granted ? self?.setup(in: view) : self?.onUnavailable() }
                }
                return
            default: break
            }
            guard let device = AVCaptureDevice.default(for: .video),
                  let input = try? AVCaptureDeviceInput(device: device) else { onUnavailable(); return }
            let session = AVCaptureSession()
            guard session.canAddInput(input) else { onUnavailable(); return }
            session.addInput(input)
            let output = AVCaptureMetadataOutput()
            guard session.canAddOutput(output) else { onUnavailable(); return }
            session.addOutput(output)
            output.setMetadataObjectsDelegate(self, queue: .main)
            output.metadataObjectTypes = [.qr]
            let preview = AVCaptureVideoPreviewLayer(session: session)
            preview.videoGravity = .resizeAspectFill
            preview.frame = view.bounds
            view.layer.addSublayer(preview)
            self.session = session; self.preview = preview
            DispatchQueue.global(qos: .userInitiated).async { session.startRunning() }
        }
        func stop() { session?.stopRunning() }
        func metadataOutput(_ output: AVCaptureMetadataOutput, didOutput metadataObjects: [AVMetadataObject], from connection: AVCaptureConnection) {
            guard !didFind, let obj = metadataObjects.first as? AVMetadataMachineReadableCodeObject, let value = obj.stringValue else { return }
            didFind = true
            stop()
            onFound(value)
        }
    }
}
