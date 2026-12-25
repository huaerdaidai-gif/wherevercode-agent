// WhereverCode Agent — iOS
//
// 网关阶段 A 探针页（开发者选项入口，默认关）。
// 打开开关才启动 loopback 代理；启动失败明说并拒绝加载，
// 绝不静默直连（fail-closed）。WebView 探针用独立
// nonPersistent 数据仓，proxyConfigurations 在 WKWebView
// 创建前设置，不碰四腿席位的 WebView / 数据仓。

import SwiftUI
import WebKit

@MainActor
final class GatewayProbeModel: ObservableObject {
    @Published var enabled = GatewayProbePolicy.defaultEnabled
    @Published private(set) var log: [String] = []
    @Published private(set) var port: UInt16?
    @Published private(set) var webView: WKWebView?
    let token = GatewayProbeToken.make()

    private var proxy: GatewayLoopbackProxy?
    /// 内容进程终止 delegate（WKWebView 弱引用，须强持有）
    /// 与自动 reload 时间窗（同 WebSeat 策略上限）。
    private var terminationDelegate:
        WebContentProcessTerminationDelegate?
    private var contentProcessReloads: [Date] = []

    func append(_ text: String) {
        guard !text.isEmpty else { return }
        let stamp = DateFormatter.localizedString(
            from: Date(), dateStyle: .none, timeStyle: .medium)
        log.append("[\(stamp)] \(text)")
        if log.count > 200 { log.removeFirst(log.count - 200) }
    }

    func setEnabled(_ on: Bool) {
        enabled = on
        if on {
            Task { await start() }
        } else {
            stop()
        }
    }

    private func start() async {
        append("探针开关打开，随机串 gwprobe=\(token)，启动 loopback 代理…")
        let proxy = GatewayLoopbackProxy()
        proxy.onEvent = { [weak self] text in
            Task { @MainActor in self?.append(text) }
        }
        self.proxy = proxy
        do {
            let startedPort = try await proxy.start()
            port = startedPort
            append("代理就绪 127.0.0.1:\(startedPort)，可跑 URLSession / WebView / WebSocket / 长连接探针")
        } catch {
            // fail-closed：代理没起来就不加载任何页面，不直连。
            append("代理启动失败：\(error)。拒绝直连加载（fail-closed），开关已关。")
            enabled = false
            port = nil
            self.proxy = nil
        }
    }

    func stop() {
        webView?.stopLoading()
        webView = nil
        proxy?.stop()
        proxy = nil
        port = nil
        append("探针已关：代理停止，探针 WebView 已销毁")
    }

    private func requireCredential() -> GatewayCallerCredential? {
        guard let credential = proxy?.credential else {
            append("调用方凭证未就绪，拒绝加载（fail-closed）")
            return nil
        }
        return credential
    }

    private func requirePort() -> UInt16? {
        switch GatewayProbePolicy.decision(enabled: enabled, proxyPort: port) {
        case .viaProxy(let port):
            return port
        case .disabled:
            append("探针未打开，不加载")
            return nil
        case .failClosed(let reason):
            append(reason)
            return nil
        }
    }

    func runURLSessionProbe() {
        guard let port = requirePort(), let credential = requireCredential() else { return }
        let url = GatewayProbeToken.echoURL(token: token)
        append("URLSession 探针 GET \(url.absoluteString)（经 127.0.0.1:\(port)）")
        Task {
            do {
                let session = GatewayProbeConfiguration.urlSession(port: port, credential: credential)
                let (data, response) = try await session.data(from: url)
                let status = (response as? HTTPURLResponse)?.statusCode ?? -1
                let body = String(decoding: data, as: UTF8.self)
                append("URLSession 回话 status=\(status) 随机串回显=\(body.contains(token))")
                appendSnapshot()
            } catch {
                append("URLSession 探针失败（不改直连）：\(error)")
                appendSnapshot()
            }
        }
    }

    func runWebViewProbe() {
        guard let port = requirePort(), let credential = requireCredential() else { return }
        // E round3：与网页腿统一走 GatewayB2WebViewWiring
        // 应用 proxyConfigurations（allowFailover=false），
        // 再经 GatewayB2LoadGate 加载门；应用失败（旧系统
        // 不支持）fail-closed 拒绝 load，绝不直连。
        // 顺序即证据：先建独立数据仓并设配置，再创建
        // WKWebView，最后过加载门才 load。
        let store = WKWebsiteDataStore.nonPersistent()
        let applied = GatewayB2WebViewWiring.apply(
            port: port, credential: credential, to: store)
        let decision = GatewayB2LoadGate.decision(
            enabled: true, proxyPort: port, proxyApplied: applied,
            route: .direct, kernelAvailable: false,
            selectedNodeName: nil)
        let configuration = WKWebViewConfiguration()
        configuration.websiteDataStore = store
        let view = WKWebView(frame: .zero, configuration: configuration)
        // 内容进程隔离：终止只 reload 探针本腿（同一视图/
        // 独立数据仓），不碰四腿；超限停自动 reload 待手动
        // 重跑，防崩溃循环。
        contentProcessReloads.removeAll()
        let delegate = WebContentProcessTerminationDelegate {
            [weak self] terminated in
            self?.handleContentProcessTerminated(terminated)
        }
        terminationDelegate = delegate
        view.navigationDelegate = delegate
        webView = view
        let url = GatewayProbeToken.echoURL(token: token)
        let loaded = GatewayB2LoadGate.guardLoad(decision) {
            view.load(URLRequest(url: url))
        }
        if loaded {
            append("WebView 探针：proxyConfigurations 已设（127.0.0.1:\(port)，allowFailover=false）→ 创建 WKWebView → 加载门放行 → load \(url.absoluteString)")
        } else {
            append("WebView 探针：代理配置未应用成功，加载门 fail-closed 拒绝 load，不改直连")
        }
    }

    private func handleContentProcessTerminated(
        _ terminated: WKWebView
    ) {
        guard terminated === webView else { return }
        let now = Date()
        guard WebContentProcessTerminationPolicy.shouldAutoReload(
            previousReloads: contentProcessReloads, now: now)
        else {
            append("探针 WebView 内容进程反复终止：已停自动 reload（防崩溃循环），App 与四腿不受影响；点「WebView 探针」可手动重跑")
            return
        }
        contentProcessReloads = contentProcessReloads.filter {
            now.timeIntervalSince($0)
                < WebContentProcessTerminationPolicy.windowSeconds
        } + [now]
        append("探针 WebView 内容进程已终止：只 reload 探针本腿，App 与四腿不受影响")
        terminated.reload()
    }

    func runWebSocketProbe() {
        guard let port = requirePort(), let credential = requireCredential() else { return }
        let url = URL(string: "wss://ws.postman-echo.com/raw")!
        append("WebSocket 探针 \(url.absoluteString)（经 127.0.0.1:\(port)），发送随机串 \(token)")
        Task {
            let session = GatewayProbeConfiguration.urlSession(port: port, credential: credential)
            let task = session.webSocketTask(with: url)
            task.resume()
            do {
                try await task.send(.string(token))
                let message = try await task.receive()
                switch message {
                case .string(let text):
                    append("WebSocket 回话：\(text.prefix(120)) 随机串回显=\(text.contains(token))")
                case .data(let data):
                    append("WebSocket 回话 data \(data.count) 字节")
                @unknown default:
                    append("WebSocket 回话未知类型")
                }
            } catch {
                append("WebSocket 探针失败（看代理日志有无 CONNECT 判覆盖，不改直连）：\(error)")
            }
            task.cancel(with: .normalClosure, reason: nil)
            appendSnapshot()
        }
    }

    func runLongConnectionProbe() {
        guard let port = requirePort(), let credential = requireCredential() else { return }
        var components = URLComponents()
        components.scheme = "https"
        components.host = "httpbin.org"
        components.path = "/delay/3"
        components.queryItems = [URLQueryItem(name: "gwprobe", value: token)]
        let url = components.url!
        append("长连接探针 GET \(url.absoluteString)（服务端延迟 3 秒，经 127.0.0.1:\(port)）")
        Task {
            let started = Date()
            do {
                let session = GatewayProbeConfiguration.urlSession(port: port, credential: credential)
                let (data, response) = try await session.data(from: url)
                let status = (response as? HTTPURLResponse)?.statusCode ?? -1
                let elapsed = String(format: "%.1f", Date().timeIntervalSince(started))
                let body = String(decoding: data, as: UTF8.self)
                append("长连接回话 status=\(status) 耗时=\(elapsed)s 随机串回显=\(body.contains(token))")
                appendSnapshot()
            } catch {
                append("长连接探针失败（不改直连）：\(error)")
                appendSnapshot()
            }
        }
    }

    private func appendSnapshot() {
        guard let proxy else { return }
        let snapshot = proxy.currentSnapshot()
        append("代理计数 CONNECT=\(snapshot.connectCount) HTTP=\(snapshot.httpCount) "
            + "上行=\(snapshot.bytesFromClient)B 下行=\(snapshot.bytesFromTarget)B "
            + "最近目标=\(snapshot.lastTarget ?? "-")")
    }
}

private struct GatewayProbeWebViewRepresentable: UIViewRepresentable {
    let webView: WKWebView
    func makeUIView(context: Context) -> WKWebView { webView }
    func updateUIView(_ uiView: WKWebView, context: Context) {}
}

struct GatewayProbeView: View {
    @StateObject private var model = GatewayProbeModel()

    var body: some View {
        Form {
            Section {
                Toggle("网关阶段 A 探针（默认关）", isOn: Binding(
                    get: { model.enabled },
                    set: { model.setEnabled($0) }))
                Text("打开才启动 127.0.0.1 loopback 代理（借系统出口）。启动失败拒绝直连加载（fail-closed）。探针 WebView 用独立数据仓，不碰四腿席位。真机覆盖结论以本页日志为准：随机串回显 + 代理 CONNECT 计数增加。")
                    .font(.caption)
                    .foregroundStyle(.secondary)
                LabeledContent("随机串 gwprobe", value: model.token)
                LabeledContent("代理端口", value: model.port.map(String.init) ?? "未启动")
            } header: { Text("探针开关").textCase(nil) }

            Section {
                Button("URLSession 探针（HTTPS echo）") { model.runURLSessionProbe() }
                Button("WebView 探针（WKWebView echo）") { model.runWebViewProbe() }
                Button("WebSocket 探针（WSS echo）") { model.runWebSocketProbe() }
                Button("长连接探针（延迟 3 秒）") { model.runLongConnectionProbe() }
            } header: { Text("一条腿验证").textCase(nil) }
                .disabled(model.port == nil)

            if let webView = model.webView {
                Section {
                    GatewayProbeWebViewRepresentable(webView: webView)
                        .frame(height: 260)
                } header: { Text("探针 WebView").textCase(nil) }
            }

            Section {
                if model.log.isEmpty {
                    Text("尚无日志。打开开关后先跑 URLSession，再跑 WebView，对比 CONNECT 计数。")
                        .font(.caption)
                        .foregroundStyle(.secondary)
                }
                ForEach(Array(model.log.enumerated()), id: \.offset) { _, line in
                    Text(line)
                        .font(.caption.monospaced())
                        .textSelection(.enabled)
                }
            } header: { Text("探针日志（出口证据）").textCase(nil) }
        }
        .navigationTitle("网关阶段 A 探针")
        .onDisappear {
            if model.enabled { model.setEnabled(false) }
        }
    }
}
