import Foundation

// MARK: - Web 席位驱动框架（与安卓 WebSeatDriver.kt 等价）
//
// 席位住在 App 里：每个站点一个可插拔驱动（选择器、允许 origin、登录判定、
// 发送/抽取脚本）。驱动默认 observe_only：只有 probe/health 观察脚本，
// send/insert/extract 一律为 nil——未实测通过的站点绝不自动发送。
// 发送前必须过 WebSeatSendGuard：站点驱动门 READY + 用户 allow_send 授权 +
// 三项 verified 标志（发送/抽取/完成确认）全部成立才放行。

/// 站点稳定 ID，与站点目录、频道门铃别名、平台 agentId 一一对应。
public enum WebSeatSiteId: String, Codable, CaseIterable, Equatable, Sendable {
    case chatgpt
    case claude
    case gemini
    case grok
    case doubao
    case deepseek
    case qianwen
    case kimi

    public static func fromWireId(_ raw: String) -> WebSeatSiteId? {
        WebSeatSiteId(rawValue: raw.trimmingCharacters(in: .whitespaces).lowercased())
    }
}

/// 驱动门：站点驱动的发布状态。observe_only 是默认值，也是未实测站点的唯一合法状态。
public enum DriverGate: String, Codable, Equatable, Sendable {
    case observeOnly = "observe_only"
    case ready = "ready"
    case disabled = "disabled"

    public var wireValue: String { rawValue }

    public var label: String {
        switch self {
        case .observeOnly: return "仅观察"
        case .ready: return "可发送"
        case .disabled: return "已禁用"
        }
    }

    public static func fromWire(_ raw: String?) -> DriverGate {
        guard let raw else { return .observeOnly }
        return DriverGate(rawValue: raw.trimmingCharacters(in: .whitespaces).lowercased()) ?? .observeOnly
    }
}

/// 用户对单个网页席位的授权范围。默认 observe_only：只看登录状态，不自动发送。
public enum WebSeatConsentScope: String, Codable, Equatable, Sendable {
    case observeOnly = "observe_only"
    case allowSend = "allow_send"

    public var wireValue: String { rawValue }

    public var label: String {
        switch self {
        case .observeOnly: return "仅观察"
        case .allowSend: return "允许发送"
        }
    }

    public static func fromWire(_ raw: String?) -> WebSeatConsentScope {
        guard let raw else { return .observeOnly }
        return WebSeatConsentScope(rawValue: raw.trimmingCharacters(in: .whitespaces).lowercased()) ?? .observeOnly
    }
}

/// 驱动层对页面登录态的分类。只给状态，不含页面正文。
public enum LoginStateKind: String, Equatable, Sendable {
    case authenticated
    case loginRequired = "login_required"
    case challenge
    case restricted
    case unknown

    public var wireValue: String { rawValue }

    public var label: String {
        switch self {
        case .authenticated: return "已登录"
        case .loginRequired: return "需要登录"
        case .challenge: return "需要人工验证"
        case .restricted: return "地区或账号受限"
        case .unknown: return "状态未知"
        }
    }
}

/// 驱动错误码：只描述失败类别与下一步，不携带页面正文或凭证。
public enum DriverErrorCode: String, Equatable, Sendable {
    case unsupportedHost = "UNSUPPORTED_HOST"
    case invalidOrigin = "INVALID_ORIGIN"
    case navigationFailed = "NAVIGATION_FAILED"
    case loginRequired = "LOGIN_REQUIRED"
    case loginChallenge = "LOGIN_CHALLENGE"
    case accessRestricted = "ACCESS_RESTRICTED"
    case sessionExpired = "SESSION_EXPIRED"
    case sessionUnknown = "SESSION_UNKNOWN"
    case selectorNotFound = "SELECTOR_NOT_FOUND"
    case ambiguousTarget = "AMBIGUOUS_TARGET"
    case composerDisabled = "COMPOSER_DISABLED"
    case submissionRejected = "SUBMISSION_REJECTED"
    case submissionUnknown = "SUBMISSION_UNKNOWN"
    case replyTimeout = "REPLY_TIMEOUT"
    case replyEmpty = "REPLY_EMPTY"
    case replyAmbiguous = "REPLY_AMBIGUOUS"
    case generationStateUnknown = "GENERATION_STATE_UNKNOWN"
    case rateLimited = "RATE_LIMITED"
    case networkError = "NETWORK_ERROR"
    case siteError = "SITE_ERROR"
    case cancelled = "CANCELLED"
    case internalError = "INTERNAL_ERROR"
}

/// URL 脱敏：体检/日志里出现的地址只保留 scheme/host/port/path，
/// 绝不带 userinfo、query（可能含会话参数）与 fragment。
public enum SafeUrl {
    public static func sanitize(_ rawUrl: String?) -> String {
        guard let rawUrl else { return "<invalid-url>" }
        let trimmed = rawUrl.trimmingCharacters(in: .whitespaces)
        guard !trimmed.isEmpty,
              let comps = URLComponents(string: trimmed),
              let scheme = comps.scheme?.lowercased(), !scheme.isEmpty,
              let host = comps.host?.lowercased(), !host.isEmpty else {
            return "<invalid-url>"
        }
        var out = "\(scheme)://\(host)"
        if let port = comps.port, port > 0 { out += ":\(port)" }
        out += comps.path.isEmpty ? "/" : comps.path
        return out
    }

    public static func hostOf(_ rawUrl: String?) -> String? {
        guard let rawUrl else { return nil }
        let trimmed = rawUrl.trimmingCharacters(in: .whitespaces)
        guard !trimmed.isEmpty, let comps = URLComponents(string: trimmed) else { return nil }
        return comps.host?.lowercased()
    }

    public static func schemeOf(_ rawUrl: String?) -> String? {
        guard let rawUrl else { return nil }
        let trimmed = rawUrl.trimmingCharacters(in: .whitespaces)
        guard !trimmed.isEmpty, let comps = URLComponents(string: trimmed) else { return nil }
        return comps.scheme?.lowercased()
    }
}

/// 站点 origin 规则：只允许 https + 官方 host（或其子域）；Google OAuth 域名
/// 属于外部可信登录浏览器（内嵌 WebView 登录 Google 会被拦，必须跳系统浏览器）。
public enum SiteOriginPolicy {
    public static let googleOAuthHosts: Set<String> = [
        "accounts.google.com",
        "accounts.googleusercontent.com",
        "myaccount.google.com",
        "oauth2.googleapis.com",
    ]

    public static func isExternalGoogleOAuthURL(_ rawUrl: String?) -> Bool {
        guard let host = SafeUrl.hostOf(rawUrl) else { return false }
        return googleOAuthHosts.contains(host) || host.hasSuffix(".accounts.google.com")
    }

    public static func isAllowedOrigin(_ rawUrl: String?, allowedHosts: Set<String>) -> Bool {
        guard SafeUrl.schemeOf(rawUrl) == "https", let host = SafeUrl.hostOf(rawUrl) else { return false }
        return allowedHosts.contains { host == $0 || host.hasSuffix(".\($0)") }
    }
}

/// 添加席位时展示给用户的授权基线说明（opt-in 弹窗正文）。
public enum WebSeatConsent {
    public static func baselineNotice(site: WebSeatSite) -> String {
        "添加「\(site.displayName)」网页席位后，App 只会在该站点的官方页面内工作；" +
        "登录只能由你本人在网页中完成，App 不读取、不保存你的账号密码。" +
        "默认仅观察登录状态；只有你明确授权「允许发送」且该站点驱动通过实测后，席位才可能自动发言。"
    }
}

/// 驱动能力声明。verified* 三项是晋升 READY 的硬门：任一未实测通过，
/// canPromoteToReady 为 false，发送守卫一律拒绝自动发送。
public struct WebSeatDriverCapabilities: Equatable, Sendable {
    public let siteId: WebSeatSiteId
    public let driverId: String
    public let allowedHosts: Set<String>
    public let officialOrigin: String
    public let requiresExternalGoogleOAuth: Bool
    public let defaultGate: DriverGate
    public let verifiedSend: Bool
    public let verifiedExtract: Bool
    public let verifiedCompletion: Bool

    public init(
        siteId: WebSeatSiteId,
        driverId: String,
        allowedHosts: Set<String>,
        officialOrigin: String,
        requiresExternalGoogleOAuth: Bool = false,
        defaultGate: DriverGate = .observeOnly,
        verifiedSend: Bool = false,
        verifiedExtract: Bool = false,
        verifiedCompletion: Bool = false
    ) {
        self.siteId = siteId
        self.driverId = driverId
        self.allowedHosts = allowedHosts
        self.officialOrigin = officialOrigin
        self.requiresExternalGoogleOAuth = requiresExternalGoogleOAuth
        self.defaultGate = defaultGate
        self.verifiedSend = verifiedSend
        self.verifiedExtract = verifiedExtract
        self.verifiedCompletion = verifiedCompletion
    }

    public var canPromoteToReady: Bool { verifiedSend && verifiedExtract && verifiedCompletion }
}

/// 发送守卫裁定。
public enum SendGuardDecision: Equatable, Sendable {
    case allowed
    case blocked(code: DriverErrorCode, reason: String)
}

/// 发送前统一守卫：任何一条不满足都拒绝自动发送，且给出可行动的原因。
/// 判定顺序与安卓 WebSeatSendGuard 一致；额外强制校验驱动三项 verified 标志
/// （安卓第 1 轮审查打回点：READY 门不得绕过 verifiedSend/verifiedExtract/
/// verifiedCompletion，iOS 侧出生即带此校验）。
public enum WebSeatSendGuard {
    public static func evaluate(
        seat: WebSeatRecord,
        driver: (any WebSeatDriver)?,
        threadKey: String?
    ) -> SendGuardDecision {
        guard let driver else {
            return .blocked(code: .unsupportedHost, reason: "未注册对应站点驱动，拒绝自动发送")
        }
        if !seat.enabled {
            return .blocked(code: .cancelled, reason: "席位已停用")
        }
        if seat.killSwitch {
            return .blocked(code: .accessRestricted, reason: "席位安全停机已开启（Kill Switch）")
        }
        if seat.manualHandoff {
            return .blocked(code: .cancelled, reason: "席位处于人工接管状态，自动发送暂停")
        }
        if let threadKey, !threadKey.isEmpty, seat.submissionUnknownThreads.contains(threadKey) {
            return .blocked(code: .submissionUnknown, reason: "该话题线发送结果待人工核对，已锁定自动发送")
        }
        if seat.driverGate == .disabled {
            return .blocked(code: .accessRestricted, reason: "该站点驱动已被禁用")
        }
        if seat.driverGate != .ready {
            return .blocked(code: .unsupportedHost, reason: "站点驱动处于仅观察模式（observe_only），未开放自动发送")
        }
        if !driver.capabilities.canPromoteToReady {
            return .blocked(
                code: .unsupportedHost,
                reason: "驱动未通过发送/抽取/完成三项实测门（verifiedSend/verifiedExtract/verifiedCompletion），不得自动发送"
            )
        }
        let grant = seat.consentGrantId?.trimmingCharacters(in: .whitespaces) ?? ""
        if grant.isEmpty || seat.consentScope != .allowSend {
            return .blocked(code: .accessRestricted, reason: "用户尚未授权该席位自动发送（需要 allow_send 授权）")
        }
        if driver.insertScript(question: "ping") == nil || driver.sendScript() == nil {
            return .blocked(code: .unsupportedHost, reason: "驱动未提供已验证的输入/发送脚本")
        }
        return .allowed
    }
}

/// 仅观察驱动共用的 probe/health 脚本：只读页面结构信号，不读正文、不读输入框内容。
public enum ObserveOnlyScripts {
    public static let probe: String = """
    (() => {
      const visible = (el) => !!el && (el.offsetParent !== null || el.getClientRects().length > 0);
      const composer = !!document.querySelector('div[contenteditable="true"], textarea, [role="textbox"]');
      return JSON.stringify({href: location.href, composer, iw: window.innerWidth || 0, ih: window.innerHeight || 0});
    })()
    """

    public static let health: String = """
    (() => JSON.stringify({
      href: location.href, vis: document.visibilityState || '',
      focus: document.hasFocus ? !!document.hasFocus() : false,
      iw: window.innerWidth || 0, ih: window.innerHeight || 0,
      eds: document.querySelectorAll('div[contenteditable="true"], textarea, [role="textbox"]').length
    }))()
    """

    public static func navToken(stamp: String) -> String {
        "window.__wcSeatNavToken = '\(stamp)'; 'ok'"
    }
}

/// 登录态分类的通用实现（驱动可按站点特征覆盖）。
public enum WebSeatLoginClassification {
    public static func classify(
        driver: any WebSeatDriver,
        href: String,
        composerPresent: Bool,
        bodyHint: String
    ) -> LoginStateKind {
        let h = href.lowercased()
        let body = bodyHint.lowercased()
        if SiteOriginPolicy.isExternalGoogleOAuthURL(href) {
            return .challenge
        }
        if h.contains("unavailable") || body.contains("not available in your") ||
            (body.contains("region") && body.contains("unavailable")) {
            return .restricted
        }
        if body.contains("captcha") || body.contains("verify you are human") ||
            body.contains("人机验证") || body.contains("安全验证") {
            return .challenge
        }
        if h.contains("/login") || h.contains("/sign-in") || h.contains("/signin") || h.contains("/auth") {
            return .loginRequired
        }
        if composerPresent && driver.isUrlAllowed(href) {
            return .authenticated
        }
        return .unknown
    }
}

/// 站点驱动协议：一个站点一个实现。发送侧脚本默认 nil（仅观察），
/// 只有实测通过的驱动才覆盖它们并把 verified* 置 true。
public protocol WebSeatDriver: Sendable {
    var site: WebSeatSite { get }
    var capabilities: WebSeatDriverCapabilities { get }
    func probeScript() -> String
    func healthScript() -> String
    func navTokenScript(stamp: String) -> String
    func focusProbeScript() -> String?
    func userCountScript() -> String?
    func assistantCountScript() -> String?
    func insertScript(question: String) -> String?
    func sendScript() -> String?
    /// iOS 无原生按键事件可注入 WKWebView 页面，发送按钮点不动时用
    /// 合成 Enter 事件兜底（安卓走真实 dispatchKeyEvent，无此方法）。
    func enterFallbackScript() -> String?
    func confirmScript() -> String?
    func extractLastScript() -> String?
    func isUrlAllowed(_ url: String?) -> Bool
    func classifyLoginState(href: String, composerPresent: Bool, bodyHint: String) -> LoginStateKind
}

public extension WebSeatDriver {
    func probeScript() -> String { ObserveOnlyScripts.probe }
    func healthScript() -> String { ObserveOnlyScripts.health }
    func navTokenScript(stamp: String) -> String { ObserveOnlyScripts.navToken(stamp: stamp) }
    func focusProbeScript() -> String? { nil }
    func userCountScript() -> String? { nil }
    func assistantCountScript() -> String? { nil }
    func insertScript(question: String) -> String? { nil }
    func sendScript() -> String? { nil }
    func enterFallbackScript() -> String? { nil }
    func confirmScript() -> String? { nil }
    func extractLastScript() -> String? { nil }
    func isUrlAllowed(_ url: String?) -> Bool {
        SiteOriginPolicy.isAllowedOrigin(url, allowedHosts: capabilities.allowedHosts)
    }
    func classifyLoginState(href: String, composerPresent: Bool, bodyHint: String) -> LoginStateKind {
        WebSeatLoginClassification.classify(driver: self, href: href, composerPresent: composerPresent, bodyHint: bodyHint)
    }
}

/// Claude 驱动：复用既有 ClaudeSeatScripts（已在真机/模拟器验证过选择器），
/// 但 verified* 三项保持 false——发送放行还须整体实测晋升，不因脚本存在自动开闸。
public struct ClaudeWebDriver: WebSeatDriver {
    public let site: WebSeatSite
    public let capabilities: WebSeatDriverCapabilities

    public init(site: WebSeatSite) {
        self.site = site
        self.capabilities = WebSeatDriverCapabilities(
            siteId: .claude,
            driverId: site.driverId,
            allowedHosts: ["claude.ai", "claude.com"],
            officialOrigin: site.officialOrigin
        )
    }

    public func probeScript() -> String { ClaudeSeatScripts.probe }
    public func healthScript() -> String { ClaudeSeatScripts.health }
    public func navTokenScript(stamp: String) -> String { ClaudeSeatScripts.navToken(stamp: stamp) }
    public func focusProbeScript() -> String? { ClaudeSeatScripts.focusProbe }
    public func userCountScript() -> String? { ClaudeSeatScripts.userCount }
    public func assistantCountScript() -> String? { ClaudeSeatScripts.assistantCount }
    public func insertScript(question: String) -> String? { ClaudeSeatScripts.insert(question: question) }
    public func sendScript() -> String? { ClaudeSeatScripts.send }
    public func enterFallbackScript() -> String? { ClaudeSeatScripts.sendByEnter }
    public func confirmScript() -> String? { ClaudeSeatScripts.confirm }
    public func extractLastScript() -> String? { ClaudeSeatScripts.extractLast }

    public func classifyLoginState(href: String, composerPresent: Bool, bodyHint: String) -> LoginStateKind {
        if href.contains("app-unavailable-in-region") {
            return .restricted
        }
        if WebSeatProbe.probeLooksLoggedIn(href: href, composerPresent: composerPresent) && isUrlAllowed(href) {
            return .authenticated
        }
        return WebSeatLoginClassification.classify(driver: self, href: href, composerPresent: composerPresent, bodyHint: bodyHint)
    }
}

/// 仅观察驱动：除 Claude 外 7 站的默认实现。probe/health/navToken 可用，
/// 发送侧脚本全 nil，verified* 全 false——结构上不可能自动发送。
public struct ObserveOnlyWebDriver: WebSeatDriver {
    public let site: WebSeatSite
    public let capabilities: WebSeatDriverCapabilities

    public init(site: WebSeatSite, siteId: WebSeatSiteId, allowedHosts: Set<String>, requiresExternalGoogleOAuth: Bool = false) {
        self.site = site
        self.capabilities = WebSeatDriverCapabilities(
            siteId: siteId,
            driverId: site.driverId,
            allowedHosts: allowedHosts,
            officialOrigin: site.officialOrigin,
            requiresExternalGoogleOAuth: requiresExternalGoogleOAuth
        )
    }
}

/// 驱动注册表：按 driverId 查驱动、列全部站点。新增站点 = 注册一个新驱动，
/// 不改引擎与管理界面（可插拔）。
public final class WebSeatDriverRegistry: @unchecked Sendable {
    public static let shared = WebSeatDriverRegistry()

    private var drivers: [String: any WebSeatDriver] = [:]
    private let lock = NSLock()

    public init(drivers: [any WebSeatDriver] = WebSeatDriverRegistry.defaultDrivers()) {
        for driver in drivers { register(driver) }
    }

    public func register(_ driver: any WebSeatDriver) {
        lock.lock()
        drivers[driver.capabilities.driverId] = driver
        lock.unlock()
    }

    public func unregister(driverId: String) {
        lock.lock()
        drivers.removeValue(forKey: driverId)
        lock.unlock()
    }

    public func driverFor(_ driverId: String) -> (any WebSeatDriver)? {
        lock.lock()
        defer { lock.unlock() }
        return drivers[driverId]
    }

    public func allDrivers() -> [any WebSeatDriver] {
        lock.lock()
        defer { lock.unlock() }
        return WebSeatSite.all.compactMap { drivers[$0.driverId] } +
            drivers.values.filter { d in !WebSeatSite.all.contains { $0.driverId == d.capabilities.driverId } }
    }

    public func allSites() -> [WebSeatSite] { allDrivers().map { $0.site } }

    /// driverId（"chatgpt-web" 形式）到站点稳定 ID 的映射，与安卓目录一致。
    public static let siteIdByDriverId: [String: WebSeatSiteId] = [
        "claude-web": .claude,
        "chatgpt-web": .chatgpt,
        "gemini-web": .gemini,
        "grok-web": .grok,
        "doubao-web": .doubao,
        "deepseek-web": .deepseek,
        "qianwen-web": .qianwen,
        "kimi-web": .kimi,
    ]

    public static func defaultDrivers() -> [any WebSeatDriver] {
        var list: [any WebSeatDriver] = []
        for site in WebSeatSite.all {
            guard let siteId = siteIdByDriverId[site.driverId] else { continue }
            if siteId == .claude {
                list.append(ClaudeWebDriver(site: site))
            } else {
                list.append(ObserveOnlyWebDriver(
                    site: site,
                    siteId: siteId,
                    allowedHosts: allowedHosts(for: siteId),
                    requiresExternalGoogleOAuth: siteId == .gemini
                ))
            }
        }
        return list
    }

    public static func allowedHosts(for siteId: WebSeatSiteId) -> Set<String> {
        switch siteId {
        case .claude: return ["claude.ai", "claude.com"]
        case .chatgpt: return ["chatgpt.com", "chat.openai.com"]
        case .gemini: return ["gemini.google.com"]
        case .grok: return ["grok.com"]
        case .doubao: return ["www.doubao.com", "doubao.com"]
        case .deepseek: return ["chat.deepseek.com", "www.deepseek.com"]
        case .qianwen: return ["tongyi.aliyun.com", "www.qianwen.com", "qianwen.com"]
        case .kimi: return ["www.kimi.com", "kimi.com", "kimi.moonshot.cn"]
        }
    }
}
