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
        .navigationTitle("扫码连接已有平台")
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

struct LocalUseInfoView: View {
    var body: some View {
        Form {
            Section {
                Text("本机平台（App 内置服务）尚在开发中，目前还不能在这里直接开启。")
                    .font(.subheadline)
                Text("当前可用的是：扫码连接已有平台，或在高级设置里手动填写地址与凭证。")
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
