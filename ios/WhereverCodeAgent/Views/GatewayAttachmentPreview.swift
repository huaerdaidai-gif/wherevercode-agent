// WhereverCode Agent — iOS
//
// 附件 URL 预览：App 内浏览器（E 返修 GPT 阻断 2）。
// 不再 UIApplication.shared.open 交系统浏览器绕过网关；
// 统一 WKWebView 创建入口：独立 nonPersistent 数据仓先经
// GatewayB2WebViewWiring 应用 proxyConfigurations 并注册
// applier，再经 GatewayB2Runtime.loadDecision 加载门，
// fail-closed 时明说拒绝、不改直连。登记于
// GatewayWebViewCoverage.attachmentPreview（CI 队列取消后重触发）。

import UIKit
import WebKit

@MainActor
public enum GatewayAttachmentPreview {
    public static let storeId = "attachment-preview"

    /// 从当前顶层控制器模态呈现 App 内预览。
    public static func present(url: URL) {
        let controller = GatewayAttachmentPreviewViewController(url: url)
        let navigation = UINavigationController(
            rootViewController: controller)
        navigation.modalPresentationStyle = .pageSheet
        topViewController()?.present(navigation, animated: true)
    }

    private static func topViewController() -> UIViewController? {
        let scenes = UIApplication.shared.connectedScenes
            .compactMap { $0 as? UIWindowScene }
        var top = scenes.flatMap(\.windows)
            .first(where: \.isKeyWindow)?.rootViewController
        while let presented = top?.presentedViewController {
            top = presented
        }
        return top
    }
}

@MainActor
public final class GatewayAttachmentPreviewViewController:
    UIViewController {
    private let url: URL
    private let registrationToken = UUID()
    private var webView: WKWebView?
    private var dataStore: WKWebsiteDataStore?

    public init(url: URL) {
        self.url = url
        super.init(nibName: nil, bundle: nil)
        title = url.host ?? "附件预览"
    }

    @available(*, unavailable)
    required init?(coder: NSCoder) { fatalError("init(coder:)") }

    public override func viewDidLoad() {
        super.viewDidLoad()
        view.backgroundColor = .systemBackground
        navigationItem.rightBarButtonItem = UIBarButtonItem(
            barButtonSystemItem: .done, target: self,
            action: #selector(close))
        loadPreview()
    }

    public override func viewWillDisappear(_ animated: Bool) {
        super.viewWillDisappear(animated)
        if isBeingDismissed || navigationController?.isBeingDismissed == true {
            GatewayB2Runtime.shared.unregisterStoreApplier(
                id: GatewayAttachmentPreview.storeId,
                token: registrationToken)
            webView?.stopLoading()
        }
    }

    @objc private func close() {
        dismiss(animated: true)
    }

    private func loadPreview() {
        let store = WKWebsiteDataStore.nonPersistent()
        dataStore = store
        // 先按运行时状态应用代理配置、注册 applier 供启停
        // 清/设，再创建 WKWebView，最后过加载门才 load。
        GatewayB2WebViewWiring.applyCurrent(to: store)
        let token = registrationToken
        GatewayB2Runtime.shared.registerStoreApplier(
            id: GatewayAttachmentPreview.storeId, token: token
        ) { [weak self] port, credential, generation in
            // applier 可能在任意队列回调；WebKit 应用回主线程
            // 同步执行并确认，确认前加载门不放行。
            let apply: @MainActor () -> Bool = {
                GatewayB2WebViewWiring.apply(
                    port: port, credential: credential, to: store)
            }
            let applied: Bool
            if Thread.isMainThread {
                applied = MainActor.assumeIsolated { apply() }
            } else {
                applied = DispatchQueue.main.sync {
                    MainActor.assumeIsolated { apply() }
                }
            }
            guard applied, let port else { return applied }
            return GatewayB2Runtime.shared.confirmStoreApplied(
                id: GatewayAttachmentPreview.storeId, token: token,
                port: port, generation: generation)
        }
        let configuration = WKWebViewConfiguration()
        configuration.websiteDataStore = store
        let view = WKWebView(frame: view.bounds, configuration: configuration)
        view.autoresizingMask = [.flexibleWidth, .flexibleHeight]
        webView = view
        self.view.addSubview(view)
        let decision = GatewayB2Runtime.shared.loadDecision(
            host: url.host ?? "",
            storeId: GatewayAttachmentPreview.storeId)
        let loaded = GatewayB2LoadGate.guardLoad(decision) {
            view.load(URLRequest(url: url))
        }
        if !loaded, case .failClosed(let reason) = decision {
            let label = UILabel()
            label.text = "网关加载门拒绝预览（fail-closed，不改直连）：\(reason)"
            label.numberOfLines = 0
            label.textAlignment = .center
            label.frame = view.bounds.insetBy(dx: 24, dy: 24)
            label.autoresizingMask = [.flexibleWidth, .flexibleHeight]
            self.view.addSubview(label)
        }
    }
}
