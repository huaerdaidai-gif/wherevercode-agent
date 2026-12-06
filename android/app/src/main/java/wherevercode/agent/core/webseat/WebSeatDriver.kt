// WhereverCode Agent — Android
//
// 网页席位可插拔驱动框架与八站驱动注册表（按 f916285d / WEBCHAT_IMPLEMENTATION_SPEC.md
// 与 a6cf3cc4 / WEBCHAT_FRAMEWORK_DESIGN.md 规格实现）。
//
// 不可变边界：
// 1. 页面登录由用户在内嵌浏览器或系统受信浏览器中自行完成；密码、验证码、Cookie、
//    OAuth token/code 绝不进入 App、日志、持久化存储或任务负载。
// 2. 八个驱动默认以 observe_only（ready=false）起步；未通过发送/抽取/完成三项实测门
//    前不得自动发送。
// 3. Google OAuth 必须外跳系统受信浏览器（Custom Tabs / OS 浏览器），禁止在 WebView
//    内承载，也不回拷 Cookie/token。
// 4. 发送至多一次：提交结果不确定置 SUBMISSION_UNKNOWN 并锁住该话题线，重开开关或
//    kill switch 均不得自动清除此锁，须用户显式核实后解除。

package wherevercode.agent.core.webseat

import java.net.URI

/** 首批八站（海外四站 + 国内四站）。 */
enum class SiteId(val wireId: String) {
    CHATGPT("chatgpt"),
    CLAUDE("claude"),
    GEMINI("gemini"),
    GROK("grok"),
    DOUBAO("doubao"),
    DEEPSEEK("deepseek"),
    QIANWEN("qianwen"),
    KIMI("kimi"),
    AWS_QUICK("aws-quick"),
    ;

    companion object {
        fun fromWireId(raw: String): SiteId? =
            values().firstOrNull { it.wireId.equals(raw, ignoreCase = true) }
    }
}

/** 驱动门状态（f916285d §1.1）。 */
enum class DriverGate(val wireValue: String, val label: String) {
    OBSERVE_ONLY("observe_only", "仅观察"),
    READY("ready", "就绪"),
    DISABLED("disabled", "已停机"),
    ;

    companion object {
        fun fromWire(raw: String?): DriverGate =
            values().firstOrNull { it.wireValue.equals(raw, ignoreCase = true) } ?: OBSERVE_ONLY
    }
}

/** 登录态判定（仅依据授权页内可见证据，不以 landing page 可打开推断已认证）。 */
enum class LoginStateKind(val wireValue: String, val label: String) {
    AUTHENTICATED("authenticated", "已登录"),
    LOGIN_REQUIRED("login_required", "需要登录"),
    CHALLENGE("challenge", "需要人工验证"),
    RESTRICTED("restricted", "受限不可用"),
    UNKNOWN("unknown", "状态未知"),
}

/** 统一错误码（WEBCHAT_FRAMEWORK_DESIGN.md §2）。 */
enum class DriverErrorCode {
    UNSUPPORTED_HOST,
    INVALID_ORIGIN,
    NAVIGATION_FAILED,
    LOGIN_REQUIRED,
    LOGIN_CHALLENGE,
    ACCESS_RESTRICTED,
    SESSION_EXPIRED,
    SESSION_UNKNOWN,
    SELECTOR_NOT_FOUND,
    AMBIGUOUS_TARGET,
    COMPOSER_DISABLED,
    SUBMISSION_REJECTED,
    SUBMISSION_UNKNOWN,
    REPLY_TIMEOUT,
    REPLY_EMPTY,
    REPLY_AMBIGUOUS,
    GENERATION_STATE_UNKNOWN,
    RATE_LIMITED,
    NETWORK_ERROR,
    SITE_ERROR,
    CANCELLED,
    INTERNAL_ERROR,
}

/** 每站独立 Opt-in 授权范围，默认仅观察（f916285d §2.5）。 */
enum class WebSeatConsentScope(val wireValue: String, val label: String) {
    OBSERVE_ONLY("observe_only", "仅观察"),
    ALLOW_SEND("allow_send", "允许发送"),
    ;

    companion object {
        fun fromWire(raw: String?): WebSeatConsentScope =
            values().firstOrNull { it.wireValue.equals(raw, ignoreCase = true) } ?: OBSERVE_ONLY
    }
}

/**
 * 脱敏 URL：剥离 userinfo、query 与 fragment，防止 token/code/state 落日志或存储
 * （f916285d §2.2）。
 */
object SafeUrl {
    fun sanitize(rawUrl: String?): String {
        if (rawUrl.isNullOrBlank()) return ""
        val uri = try {
            URI(rawUrl.trim())
        } catch (_: Exception) {
            return "<invalid-url>"
        }
        val scheme = uri.scheme?.lowercase() ?: return "<invalid-url>"
        val host = uri.host?.lowercase() ?: return "<invalid-url>"
        val portPart = if (uri.port > 0) ":${uri.port}" else ""
        val path = uri.rawPath.orEmpty().ifBlank { "/" }
        return "$scheme://$host$portPart$path"
    }

    fun hostOf(rawUrl: String?): String? {
        if (rawUrl.isNullOrBlank()) return null
        return try {
            URI(rawUrl.trim()).host?.lowercase()
        } catch (_: Exception) {
            null
        }
    }

    fun schemeOf(rawUrl: String?): String? {
        if (rawUrl.isNullOrBlank()) return null
        return try {
            URI(rawUrl.trim()).scheme?.lowercase()
        } catch (_: Exception) {
            null
        }
    }
}

/** Origin 白名单与 Google OAuth 外跳边界（f916285d §0.5、§2.4）。 */
object SiteOriginPolicy {
    private val GOOGLE_OAUTH_HOSTS: Set<String> = setOf(
        "accounts.google.com",
        "accounts.youtube.com",
        "consent.google.com",
        "gds.google.com",
        "myaccount.google.com",
    )

    fun isExternalGoogleOAuthUrl(rawUrl: String?): Boolean {
        val host = SafeUrl.hostOf(rawUrl) ?: return false
        return host in GOOGLE_OAUTH_HOSTS || host.endsWith(".accounts.google.com")
    }

    fun isAllowedOrigin(rawUrl: String?, allowedHosts: Set<String>): Boolean {
        if (SafeUrl.schemeOf(rawUrl) != "https") return false
        val host = SafeUrl.hostOf(rawUrl) ?: return false
        return allowedHosts.any { allowed ->
            host == allowed || host.endsWith(".$allowed")
        }
    }
}

/** 首次授权 Opt-in 基线文案（f916285d §2.5）。 */
object WebSeatConsent {
    fun baselineNotice(site: WebSeatSite): String {
        val base =
            "启用后，App 仅在你选择的 ${site.displayName}（${site.officialOrigin}）当前聊天页读取可见对话，" +
                "并在你触发指定任务时代表你输入和发送消息。请自行登录；App 不接触密码、验证码或 Cookie。" +
                "Google 登录会外跳到系统受信浏览器，App 不回拷 Cookie。" +
                "站点可能要求验证或限制账号。若页面变化或发送状态不确定，App 会停止，不会重发。" +
                "你可随时暂停此站点并人工接管。请确认你有权授权处理该对话，并确认此用途符合站点及组织规则。"
        val guidance = site.loginGuidance?.trim()
        return if (guidance.isNullOrEmpty()) base else "$base\n\n$guidance"
    }
}

/** 驱动能力声明（未实测项必须标 false，不得默认全支持）。 */
data class WebSeatDriverCapabilities(
    val siteId: SiteId,
    val driverId: String,
    val allowedHosts: Set<String>,
    val officialOrigin: String,
    val requiresExternalGoogleOAuth: Boolean = false,
    val defaultGate: DriverGate = DriverGate.OBSERVE_ONLY,
    val verifiedSend: Boolean = false,
    val verifiedExtract: Boolean = false,
    val verifiedCompletion: Boolean = false,
) {
    val canPromoteToReady: Boolean
        get() = verifiedSend && verifiedExtract && verifiedCompletion
}

/** 自动发送守卫判定（f916285d §2.6：全部条件同时满足方可自动发送）。 */
sealed class SendGuardDecision {
    object Allowed : SendGuardDecision()
    data class Blocked(val code: DriverErrorCode, val reason: String) : SendGuardDecision()
}

object WebSeatSendGuard {
    fun evaluate(
        seat: WebSeatRecord,
        driver: WebSeatDriver?,
        threadKey: String? = null,
    ): SendGuardDecision {
        if (driver == null) {
            return SendGuardDecision.Blocked(DriverErrorCode.UNSUPPORTED_HOST, "未注册对应站点驱动")
        }
        if (!seat.enabled) {
            return SendGuardDecision.Blocked(DriverErrorCode.CANCELLED, "席位已停用")
        }
        if (seat.killSwitch) {
            return SendGuardDecision.Blocked(DriverErrorCode.ACCESS_RESTRICTED, "站点安全停机开关已开启")
        }
        if (seat.manualHandoff) {
            return SendGuardDecision.Blocked(DriverErrorCode.CANCELLED, "席位处于人工接管状态")
        }
        if (threadKey != null && threadKey in seat.submissionUnknownThreads) {
            return SendGuardDecision.Blocked(
                DriverErrorCode.SUBMISSION_UNKNOWN,
                "该话题线存在未确认发送锁（SUBMISSION_UNKNOWN），禁止自动重发，请先人工核对后解除",
            )
        }
        if (seat.driverGate == DriverGate.DISABLED) {
            return SendGuardDecision.Blocked(DriverErrorCode.ACCESS_RESTRICTED, "驱动门已关闭")
        }
        if (seat.driverGate != DriverGate.READY) {
            return SendGuardDecision.Blocked(
                DriverErrorCode.UNSUPPORTED_HOST,
                "驱动当前处于仅观察模式（observe_only），未通过实测门前不得自动发送",
            )
        }
        if (seat.consentGrantId.isNullOrBlank() || seat.consentScope != WebSeatConsentScope.ALLOW_SEND) {
            return SendGuardDecision.Blocked(
                DriverErrorCode.ACCESS_RESTRICTED,
                "尚未获得该站点的发送授权（当前为仅观察或未授权）",
            )
        }
        val caps = driver.capabilities
        if (!caps.canPromoteToReady) {
            val missing = buildList {
                if (!caps.verifiedSend) add("verifiedSend")
                if (!caps.verifiedExtract) add("verifiedExtract")
                if (!caps.verifiedCompletion) add("verifiedCompletion")
            }.joinToString("/")
            return SendGuardDecision.Blocked(
                DriverErrorCode.UNSUPPORTED_HOST,
                "该站点驱动尚未完成实测验证（未验证项：$missing），禁止自动发送",
            )
        }
        if (driver.insertScript("ping") == null || driver.sendScript() == null) {
            return SendGuardDecision.Blocked(
                DriverErrorCode.UNSUPPORTED_HOST,
                "该站点驱动未实现已验证发送契约",
            )
        }
        return SendGuardDecision.Allowed
    }
}

/**
 * 可插拔站点驱动接口：业务核心与引擎只依赖本接口，每新增一家服务只实现一个驱动并注册
 * 到 [WebSeatDriverRegistry]，不复制认领、心跳或派单逻辑。
 */
interface WebSeatDriver {
    val site: WebSeatSite
    val capabilities: WebSeatDriverCapabilities

    fun probeScript(): String
    fun healthScript(): String
    fun navTokenScript(stamp: String): String

    /** 未验证站点返回 null，从结构上杜绝 observe_only 驱动执行发送。 */
    fun focusProbeScript(): String? = null
    fun userCountScript(): String? = null
    fun assistantCountScript(): String? = null
    fun insertScript(question: String): String? = null
    fun sendScript(): String? = null
    fun confirmScript(): String? = null
    fun extractLastScript(): String? = null

    /** 新会话就绪判据（默认沿用 Claude 的 /new + 0 消息；不同站点可覆写）。 */
    fun isNewConversationReady(probe: WebSeatSession.Probe): Boolean =
        probe.path == "/new" && probe.messageCount == 0

    /** 发送后会话 URL 路径变化判据（默认沿用 Claude 的 /chat/；不同站点可覆写）。 */
    fun isConversationPathChanged(path: String): Boolean =
        path.startsWith("/chat/")

    fun isUrlAllowed(url: String?): Boolean =
        SiteOriginPolicy.isAllowedOrigin(url, capabilities.allowedHosts)

    fun classifyLoginState(
        href: String,
        composerPresent: Boolean,
        bodyHint: String = "",
    ): LoginStateKind {
        val lowerHref = href.lowercase()
        val lowerBody = bodyHint.lowercase()
        if (SiteOriginPolicy.isExternalGoogleOAuthUrl(href)) {
            return LoginStateKind.CHALLENGE
        }
        if (lowerHref.contains("unavailable") || lowerBody.contains("not available in your") ||
            lowerBody.contains("region") && lowerBody.contains("unavailable")
        ) {
            return LoginStateKind.RESTRICTED
        }
        if (lowerBody.contains("captcha") || lowerBody.contains("verify you are human") ||
            lowerBody.contains("人机验证") || lowerBody.contains("安全验证")
        ) {
            return LoginStateKind.CHALLENGE
        }
        if (lowerHref.contains("/login") || lowerHref.contains("/sign-in") ||
            lowerHref.contains("/signin") || lowerHref.contains("/auth")
        ) {
            return LoginStateKind.LOGIN_REQUIRED
        }
        if (composerPresent && isUrlAllowed(href)) {
            return LoginStateKind.AUTHENTICATED
        }
        return LoginStateKind.UNKNOWN
    }
}

/** 只读观察脚本（供未实测发送契约的站点使用：只探测 URL、可见输入框与非敏感标题/状态）。 */
object ObserveOnlyScripts {
    const val PROBE: String =
        """(() => { const eds = Array.from(document.querySelectorAll('textarea, div[contenteditable="true"], [role="textbox"]')); """ +
            """const vis = eds.some(e => e.offsetWidth > 0 && e.offsetHeight > 0); """ +
            """return JSON.stringify({href: location.href, path: location.pathname, composer: eds.length > 0, visComposer: vis, msgs: 0, tok: window.__wcNavTok || '', iw: window.innerWidth, ih: window.innerHeight}); })()"""

    const val HEALTH: String =
        """(() => { try { return JSON.stringify({href: location.href, title: document.title, """ +
            """vis: document.visibilityState, focus: document.hasFocus(), iw: window.innerWidth, ih: window.innerHeight, """ +
            """eds: document.querySelectorAll('textarea, div[contenteditable="true"], [role="textbox"]').length, """ +
            """body: ''}); } catch (e) { return JSON.stringify({err: '' + e}); } })()"""

    fun navToken(stamp: String): String = "window.__wcNavTok = '$stamp'; 'ok'"
}

/** Claude 网页席驱动（承载既有已移植脚本，默认门控仍按规格可配）。 */
class ClaudeWebDriver : WebSeatDriver {
    override val site: WebSeatSite = WebSeatSite.CLAUDE
    override val capabilities: WebSeatDriverCapabilities = WebSeatDriverCapabilities(
        siteId = SiteId.CLAUDE,
        driverId = site.driverId,
        allowedHosts = setOf("claude.ai", "claude.com"),
        officialOrigin = site.officialOrigin,
        requiresExternalGoogleOAuth = false,
        defaultGate = DriverGate.OBSERVE_ONLY,
        verifiedSend = false,
        verifiedExtract = false,
        verifiedCompletion = false,
    )

    override fun probeScript(): String = ClaudeSeatScripts.PROBE
    override fun healthScript(): String = ClaudeSeatScripts.HEALTH
    override fun navTokenScript(stamp: String): String = ClaudeSeatScripts.navToken(stamp)
    override fun focusProbeScript(): String = ClaudeSeatScripts.FOCUS_PROBE
    override fun userCountScript(): String = ClaudeSeatScripts.USER_COUNT
    override fun assistantCountScript(): String = ClaudeSeatScripts.ASSISTANT_COUNT
    override fun insertScript(question: String): String = ClaudeSeatScripts.insert(question)
    override fun sendScript(): String = ClaudeSeatScripts.SEND
    override fun confirmScript(): String = ClaudeSeatScripts.CONFIRM
    override fun extractLastScript(): String = ClaudeSeatScripts.EXTRACT_LAST

    override fun classifyLoginState(
        href: String,
        composerPresent: Boolean,
        bodyHint: String,
    ): LoginStateKind {
        if (href.contains("app-unavailable-in-region")) return LoginStateKind.RESTRICTED
        if (ClaudeSeatScripts.probeLooksLoggedIn(href, composerPresent) && isUrlAllowed(href)) {
            return LoginStateKind.AUTHENTICATED
        }
        return super.classifyLoginState(href, composerPresent, bodyHint)
    }
}

/** 只读观察态站点驱动（未实测发送/抽取/完成前严格 observe_only）。 */
open class ObserveOnlyWebDriver(
    override val site: WebSeatSite,
    siteId: SiteId,
    allowedHosts: Set<String>,
    requiresExternalGoogleOAuth: Boolean = false,
) : WebSeatDriver {
    override val capabilities: WebSeatDriverCapabilities = WebSeatDriverCapabilities(
        siteId = siteId,
        driverId = site.driverId,
        allowedHosts = allowedHosts,
        officialOrigin = site.officialOrigin,
        requiresExternalGoogleOAuth = requiresExternalGoogleOAuth,
        defaultGate = DriverGate.OBSERVE_ONLY,
        verifiedSend = false,
        verifiedExtract = false,
        verifiedCompletion = false,
    )

    override fun probeScript(): String = ObserveOnlyScripts.PROBE
    override fun healthScript(): String = ObserveOnlyScripts.HEALTH
    override fun navTokenScript(stamp: String): String = ObserveOnlyScripts.navToken(stamp)
}

/** 可插拔驱动注册表：预注册八站，并支持测试/插件动态注册自定义驱动。 */
class WebSeatDriverRegistry(initialDrivers: List<WebSeatDriver> = defaultDrivers()) {
    private val drivers = LinkedHashMap<String, WebSeatDriver>()

    init {
        initialDrivers.forEach { register(it) }
    }

    @Synchronized
    fun register(driver: WebSeatDriver) {
        drivers[driver.site.driverId] = driver
    }

    @Synchronized
    fun unregister(driverId: String) {
        drivers.remove(driverId)
    }

    @Synchronized
    fun driverFor(driverId: String): WebSeatDriver? = drivers[driverId]

    @Synchronized
    fun allDrivers(): List<WebSeatDriver> = drivers.values.toList()

    @Synchronized
    fun allSites(): List<WebSeatSite> = drivers.values.map { it.site }

    companion object {
        val DEFAULT: WebSeatDriverRegistry = WebSeatDriverRegistry()

        fun defaultDrivers(): List<WebSeatDriver> = listOf(
            ClaudeWebDriver(),
            ObserveOnlyWebDriver(
                site = WebSeatSite.CHATGPT,
                siteId = SiteId.CHATGPT,
                allowedHosts = setOf("chatgpt.com", "chat.openai.com"),
            ),
            ObserveOnlyWebDriver(
                site = WebSeatSite.GEMINI,
                siteId = SiteId.GEMINI,
                allowedHosts = setOf("gemini.google.com"),
                requiresExternalGoogleOAuth = true,
            ),
            ObserveOnlyWebDriver(
                site = WebSeatSite.GROK,
                siteId = SiteId.GROK,
                allowedHosts = setOf("grok.com"),
            ),
            ObserveOnlyWebDriver(
                site = WebSeatSite.DOUBAO,
                siteId = SiteId.DOUBAO,
                allowedHosts = setOf("www.doubao.com", "doubao.com"),
            ),
            ObserveOnlyWebDriver(
                site = WebSeatSite.DEEPSEEK,
                siteId = SiteId.DEEPSEEK,
                allowedHosts = setOf("chat.deepseek.com", "www.deepseek.com"),
            ),
            ObserveOnlyWebDriver(
                site = WebSeatSite.QIANWEN,
                siteId = SiteId.QIANWEN,
                allowedHosts = setOf("tongyi.aliyun.com", "www.qianwen.com", "qianwen.com"),
            ),
            ObserveOnlyWebDriver(
                site = WebSeatSite.KIMI,
                siteId = SiteId.KIMI,
                allowedHosts = setOf("www.kimi.com", "kimi.com", "kimi.moonshot.cn"),
            ),
            AwsQuickWebDriver(),
        )
    }
}
