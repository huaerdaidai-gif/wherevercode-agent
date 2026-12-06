// WhereverCode Agent — Android
//
// 网页席位引擎（与 iOS WebSeatEngine 同构）：App 在前台时按席位
// 轮询它所在的频道（15 秒兜底节奏），命中触发闸的消息交给席位
// 的 WebView 会话提问，回复贴回原话题。App 退到后台引擎停转，
// 席位状态如实变「休息中」——不冒充常驻（方案便签 №21 定版）。
//
// WebView 操作全在主线程；平台 HTTP 是阻塞调用，走 IO 线程。

package wherevercode.agent.core.webseat

import android.annotation.SuppressLint
import android.util.Log
import android.view.KeyEvent
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import org.json.JSONTokener
import wherevercode.agent.core.agent.IssueTokenResult
import wherevercode.agent.core.agent.PlatformChannelMcpTransport
import wherevercode.agent.core.agent.PlatformTokenIssuer
import kotlin.coroutines.resume

enum class WebSeatStatus(val label: String) {
    OFF("已停用"),
    KILL_SWITCHED("已停机"),
    MANUAL_HANDOFF("人工接管"),
    OBSERVE_ONLY("仅观察"),
    NEEDS_TOKEN("未签发令牌"),
    NEEDS_LOGIN("未登录"),
    ONLINE("在线"),
    RESTING("休息中"),
}

open class WebSeatException(message: String) : Exception(message)

/** 发送提交结果不确定：禁止自动重发，须锁定该话题线等待人工核实（f916285d §0.4）。 */
class WebSeatSubmissionUnknownException(message: String) : WebSeatException(message)

/** UI 层提供 WebView 的出处与后台挂载点（引擎不直接碰界面树）。 */
interface WebSeatWebViewHost {
    fun createWebView(): WebView

    /** 把席位 WebView 挂到一个不可见但存活的容器里（前台保活）。 */
    fun attachBackground(webView: WebView)

    /** 把席位 WebView 从当前父容器摘下（打开登录页前调用）。 */
    fun detach(webView: WebView)

    /**
     * Google OAuth 外跳到系统受信浏览器（Custom Tabs / OS 浏览器，f916285d §0.5、§2.4）。
     * 不得在嵌入式 WebView 内承载 Google OAuth，也不回拷 Cookie/token。
     */
    fun openExternalTrustedBrowser(url: String) {}
}

/**
 * 一个席位的浏览器会话：持有它的 WebView，通过可插拔 [WebSeatDriver]
 * 驱动页面探测与交互，严格执行 origin 白名单、Google OAuth 外跳与
 * 至多一次发送守卫（f916285d）。
 */
class WebSeatSession(
    val seat: WebSeatRecord,
    private val host: WebSeatWebViewHost,
    private val registry: WebSeatDriverRegistry = WebSeatDriverRegistry.DEFAULT,
) {
    val driver: WebSeatDriver?
        get() = registry.driverFor(seat.driverId)

    // WebView 只能在主线程创建：懒创建，首次用到时在主线程建并挂保活容器。
    private var webViewRef: WebView? = null

    /** 必须在主线程调用：取（或建）本席位的 WebView。 */
    @SuppressLint("SetJavaScriptEnabled")
    fun webViewOnMain(): WebView {
        webViewRef?.let { return it }
        // WebView 远程调试保持关闭（系统默认）：开着时 USB 连入可窥见席位登录页，发版不带。
        val created = host.createWebView()
        created.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            allowFileAccess = false
            allowContentAccess = false
        }
        created.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(
                view: WebView?,
                request: WebResourceRequest?,
            ): Boolean {
                val url = request?.url?.toString() ?: return false
                return handleNavigation(url)
            }

            @Deprecated("Deprecated in Java")
            override fun shouldOverrideUrlLoading(view: WebView?, url: String?): Boolean {
                if (url.isNullOrBlank()) return false
                return handleNavigation(url)
            }

            private fun handleNavigation(url: String): Boolean {
                if (SiteOriginPolicy.isExternalGoogleOAuthUrl(url)) {
                    Log.i(TAG, "redirecting Google OAuth to external trusted browser: ${SafeUrl.sanitize(url)}")
                    host.openExternalTrustedBrowser(url)
                    return true
                }
                val scheme = SafeUrl.schemeOf(url)
                if (scheme != "https") {
                    Log.w(TAG, "blocked non-https navigation: ${SafeUrl.sanitize(url)}")
                    return true
                }
                return false
            }
        }
        webViewRef = created
        host.attachBackground(created)
        return created
    }

    /** 已创建的 WebView（不触发创建；删除席位摘除用）。 */
    fun existingWebView(): WebView? = webViewRef

    fun loadHome() {
        val home = driver?.site?.homeUrl ?: seat.site?.homeUrl ?: WebSeatSite.CLAUDE.homeUrl
        webViewOnMain().loadUrl(home)
    }

    /** 打开站点官方登录页（若未单独配置 loginUrl 则回落到 homeUrl），密码只在官网页内输入。 */
    fun loadLogin() {
        val site = driver?.site ?: seat.site
        val target = site?.loginUrl ?: site?.homeUrl ?: WebSeatSite.CLAUDE.homeUrl
        webViewOnMain().loadUrl(target)
    }

    private suspend fun evalString(script: String): String? {
        // 后台 WebView 渲染进程被冻结时 evaluateJavascript 的回调可能
        // 永不触发：加 10 秒超时，让调用方拿到 null 走重试，而不是
        // 把整个席位轮询协程永久挂死（一问一答全堵在这一条上）。
        val raw = withTimeoutOrNull(10_000) {
            withContext(Dispatchers.Main) {
                val view = webViewOnMain()
                suspendCancellableCoroutine<String?> { cont ->
                    view.evaluateJavascript(script) { value ->
                        if (cont.isActive) cont.resume(value)
                    }
                }
            }
        } ?: return null
        if (raw == "null") return null
        return try {
            JSONTokener(raw).nextValue() as? String ?: raw
        } catch (e: Exception) {
            raw
        }
    }

    private suspend fun evalInt(script: String): Int {
        val raw = withTimeoutOrNull(10_000) {
            withContext(Dispatchers.Main) {
                val view = webViewOnMain()
                suspendCancellableCoroutine<String?> { cont ->
                    view.evaluateJavascript(script) { value ->
                        if (cont.isActive) cont.resume(value)
                    }
                }
            }
        }
        return raw?.trim('"')?.toIntOrNull() ?: 0
    }

    /** 读最后一行 assistant 回复的正文（没有回复行时为空串）。 */
    private suspend fun lastAssistantText(): String {
        val script = driver?.extractLastScript() ?: return ""
        val raw = evalString(script) ?: return ""
        val obj = try {
            JSONObject(raw)
        } catch (e: Exception) {
            return ""
        }
        return obj.optString("text", "")
    }

    data class Probe(
        val href: String,
        val composer: Boolean,
        val messageCount: Int,
        val path: String = "",
        val navTok: String = "",
        val visibleComposer: Boolean = false,
        val innerWidth: Int = 0,
        val innerHeight: Int = 0,
    )

    suspend fun probe(): Probe? {
        val script = driver?.probeScript() ?: ObserveOnlyScripts.PROBE
        val raw = evalString(script) ?: return null
        val obj = try {
            JSONObject(raw)
        } catch (e: Exception) {
            return null
        }
        return Probe(
            href = obj.optString("href", ""),
            composer = obj.optBoolean("composer", false),
            messageCount = obj.optInt("msgs", 0),
            path = obj.optString("path", ""),
            navTok = obj.optString("tok", ""),
            visibleComposer = obj.optBoolean("visComposer", false),
            innerWidth = obj.optInt("iw", 0),
            innerHeight = obj.optInt("ih", 0),
        )
    }

    /** 当前浏览器登录态是否已登录目标站点（经驱动判据分类，不以首页可打开推断）。 */
    suspend fun probeLogin(): Boolean {
        val d = driver
        val home = d?.site?.homeUrl ?: seat.site?.homeUrl ?: return false
        withContext(Dispatchers.Main) { webViewOnMain().loadUrl(home) }
        repeat(10) {
            delay(2000)
            val st = probe() ?: return@repeat
            val state = d?.classifyLoginState(st.href, st.composer) ?: LoginStateKind.UNKNOWN
            if (state == LoginStateKind.LOGIN_REQUIRED || state == LoginStateKind.CHALLENGE || state == LoginStateKind.RESTRICTED) {
                return false
            }
            if (state == LoginStateKind.AUTHENTICATED) return true
        }
        return false
    }

    enum class Health { OK, SOFT, HARD_LOGIN, HARD_BLOCKED }

    /**
     * 健康门（接单前自检，不导航、只探当前页）：坏席位不许抢答
     * 吃消息。OK = 站点可达、已登录、视口有真实尺寸；SOFT = 暂时
     * 态（页面未加载完、探针无回），caller 短退避后复查；HARD_* =
     * 硬伤（登录页 / 地区不可用页 / 视口为零），本轮直接让路。
     */
    suspend fun healthGate(): Health {
        val d = driver ?: return Health.HARD_BLOCKED
        var st = probe() ?: return Health.SOFT
        if (d.isUrlAllowed(st.href)
            && d.classifyLoginState(st.href, st.composer) == LoginStateKind.AUTHENTICATED
            && (st.innerWidth <= 0 || st.innerHeight <= 0)
        ) {
            delay(1500)
            st = probe() ?: return Health.SOFT
        }
        val state = d.classifyLoginState(st.href, st.composer)
        return when (state) {
            LoginStateKind.RESTRICTED, LoginStateKind.CHALLENGE -> Health.HARD_BLOCKED
            LoginStateKind.LOGIN_REQUIRED -> Health.HARD_LOGIN
            LoginStateKind.AUTHENTICATED ->
                if (st.innerWidth <= 0 || st.innerHeight <= 0) {
                    Health.HARD_BLOCKED
                } else {
                    Health.OK
                }
            LoginStateKind.UNKNOWN -> Health.SOFT
        }
    }

    /**
     * 页面校验（三重判据，缺一不可）：
     * 1. 导航标记已消失——探到的确实是 loadUrl 之后的新文档，
     *    不是导航完成前还留在屏幕上的旧页面（旧版只看页面特征，
     *    旧 /new 页同样能连过两次探针，随后导航把编辑器抹掉，
     *    打字全落空：这是 245 私聊快失败的头号嫌疑）；
     * 2. 目标页特征：新对话须路径就是 /new 且消息数为 0，
     *    续话须网址对上；
     * 3. 能力探针：输入框能真正拿到焦点（focus 后 activeElement
     *    就是它），拿不到说明页面还没水合完或容器没焦点，
     *    在这一阶段判死，不浪费后面的打字/发送阶段。
     */
    private suspend fun verifyPage(target: String, navStamp: String): Boolean {
        var streak = 0
        var zeroSizePolls = 0
        repeat(15) { attempt ->
            delay(1200)
            val st = probe()
            if (st == null || !st.composer) {
                streak = 0
                return@repeat
            }
            // 视口为 0 = 托管容器没给 WebView 真实尺寸（246 版 1×1 容器
            // 的实测教训）：页面再就绪输入框也拿不到焦点，重试多少轮
            // 都不会好——连着 3 次就快速判死，让失败通知立刻点名，
            // 不要再像 246 那样空转近十分钟才超时。
            if (st.innerWidth == 0 || st.innerHeight == 0) {
                zeroSizePolls += 1
                if (zeroSizePolls >= 3) {
                    Log.e(TAG, "verifyPage: viewport is 0x0 (iw=${st.innerWidth}, ih=${st.innerHeight}) — WebView host has no real size")
                    return false
                }
                streak = 0
                return@repeat
            }
            zeroSizePolls = 0
            if (attempt % 5 == 4) {
                Log.i(TAG, "verifyPage poll $attempt: path=${st.path} msgs=${st.messageCount} visComposer=${st.visibleComposer} iw=${st.innerWidth} ih=${st.innerHeight}")
            }
            if (st.navTok == navStamp) {
                streak = 0
                return@repeat
            }
            val ok = if (target == "new") {
                driver?.isNewConversationReady(st) ?: (st.path == "/new" && st.messageCount == 0)
            } else {
                st.href.startsWith(target)
            }
            if (ok) {
                streak += 1
                if (streak >= 2) {
                    val focusScript = driver?.focusProbeScript()
                    val focusOk = if (focusScript == null) {
                        true
                    } else {
                        val f = evalString(focusScript)
                        try {
                            f != null && JSONObject(f).optBoolean("ok", false)
                        } catch (e: Exception) {
                            false
                        }
                    }
                    if (focusOk) return true
                    streak = 0
                }
            } else {
                streak = 0
            }
        }
        return false
    }

    /**
     * 问一个问题。[target] 为 "new" 开新对话，或已有对话网址续话。
     * 返回回复正文与它所属对话的网址。
     */
    /**
     * 提问全程分六个阶段（NAV/READY/TYPE/SEND/CONFIRM/EXTRACT），
     * 每阶段打日志；任何失败都带「阶段 + 异常原文 + 页面体检」抛出，
     * 进日志也进失败通知——245 版失败时零日志、零原文，根因只能靠
     * 猜；这一版先保证下次失败一眼定位（Claude 方案第 0 步）。
     * 取消异常单独放行，绝不被兜底 catch 吞掉。
     */
    suspend fun ask(
        question: String,
        target: String,
        threadKey: String? = null,
        onSubmitted: (suspend () -> Unit)? = null,
    ): Pair<String, String> {
        val d = driver ?: throw WebSeatException("未找到对应站点驱动：${seat.driverId}")
        when (val decision = WebSeatSendGuard.evaluate(seat, d, threadKey)) {
            is SendGuardDecision.Allowed -> Unit
            is SendGuardDecision.Blocked -> throw WebSeatException("[GUARD:${decision.code}] ${decision.reason}")
        }
        val want = if (target == "new") d.site.homeUrl else target
        if (!d.isUrlAllowed(want)) {
            throw WebSeatException("[NAV:${DriverErrorCode.INVALID_ORIGIN}] 目标地址不在该站点的允许 origin 白名单内：${SafeUrl.sanitize(want)}")
        }
        var phase = "NAV"
        val started = System.currentTimeMillis()
        fun trace(message: String) {
            Log.i(TAG, "ask[$phase] $message (+${System.currentTimeMillis() - started}ms)")
        }
        try {
            // NAV：唤醒后台 WebView（渲染进程可能被系统降频/冻结），
            // 给旧文档打导航标记，再加载目标页。
            withContext(Dispatchers.Main) {
                val view = webViewOnMain()
                view.onResume()
                view.resumeTimers()
            }
            val navStamp = "n" + System.currentTimeMillis()
            evalString(d.navTokenScript(navStamp))
            withContext(Dispatchers.Main) { webViewOnMain().loadUrl(want) }
            trace("loaded ${SafeUrl.sanitize(want)}")

            // READY：新文档 + 目标页特征 + 输入框真能拿到焦点。
            phase = "READY"
            if (!verifyPage(target, navStamp)) {
                withContext(Dispatchers.Main) { webViewOnMain().loadUrl(want) }
                if (!verifyPage(target, navStamp)) {
                    throw WebSeatException("页面未就绪（新文档/目标页/焦点校验未通过）。")
                }
            }
            trace("page verified")

            val beforeUsers = d.userCountScript()?.let { evalInt(it) } ?: 0
            val beforeCount = d.assistantCountScript()?.let { evalInt(it) } ?: 0
            val beforeLast = lastAssistantText()

            // TYPE：可见输入框 + 选区置末尾 + insertText，读回核对。
            phase = "TYPE"
            val insertScript = d.insertScript(question)
                ?: throw WebSeatException("驱动处于仅观察模式，未提供已验证输入脚本。")
            val insRaw = evalString(insertScript)
                ?: throw WebSeatException("打字无回值（页面无响应）。")
            val ins = try {
                JSONObject(insRaw)
            } catch (e: Exception) {
                throw WebSeatException("打字回值异常。")
            }
            if (!ins.optBoolean("ok", false)) {
                throw WebSeatException("打字未生效（err=${ins.optString("err", "unknown")}）。")
            }
            trace("typed ${ins.optInt("typed", 0)} chars")

            // SEND：至多一次提交。轮询等发送按钮出现且可用再点一次。
            phase = "SEND"
            val sendScript = d.sendScript()
                ?: throw WebSeatException("驱动处于仅观察模式，未提供已验证发送脚本。")
            var sent = false
            var tries = 0
            while (!sent && tries < 10) {
                val r = evalString(sendScript)
                if (r != null) {
                    val obj = try {
                        JSONObject(r)
                    } catch (e: Exception) {
                        null
                    }
                    if (obj != null && obj.optBoolean("ok", false)) sent = true
                }
                if (!sent) {
                    tries += 1
                    delay(600)
                }
            }
            if (!sent) {
                withContext(Dispatchers.Main) {
                    val view = webViewOnMain()
                    view.requestFocus()
                    val now = android.os.SystemClock.uptimeMillis()
                    view.dispatchKeyEvent(
                        KeyEvent(now, now, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ENTER, 0),
                    )
                    view.dispatchKeyEvent(
                        KeyEvent(now, now, KeyEvent.ACTION_UP, KeyEvent.KEYCODE_ENTER, 0),
                    )
                }
                trace("send fell back to native enter")
            }

            // CONFIRM：至多一次纪律（f916285d §0.4）——未确认绝不二次重发，
            // 立即抛出 WebSeatSubmissionUnknownException 锁住该话题线。
            phase = "CONFIRM"
            if (!confirmSent(beforeUsers, expectPathChange = target == "new")) {
                throw WebSeatSubmissionUnknownException(
                    "发送结果不确定（${DriverErrorCode.SUBMISSION_UNKNOWN}）：已冻结该话题线自动发送，禁止自动重发，请人工核对。",
                )
            }
            trace("send confirmed")
            onSubmitted?.invoke()

            // EXTRACT：新回复 = 发送后新出现的 assistant 行（行数
            // 变多或最后一行与快照不同），且停止按钮消失、正文
            // 连续两次轮询不变。
            phase = "EXTRACT"
            val extractScript = d.extractLastScript()
                ?: throw WebSeatException("驱动未提供已验证回复抽取脚本。")
            var lastText = ""
            var stable = 0
            var href = want
            repeat(80) {
                delay(3000)
                val raw = evalString(extractScript) ?: return@repeat
                val obj = try {
                    JSONObject(raw)
                } catch (e: Exception) {
                    return@repeat
                }
                val count = obj.optInt("count", 0)
                val rowText = obj.optString("text", "")
                val stop = obj.optBoolean("stop", false)
                val h = obj.optString("href", "")
                if (h.isNotEmpty() && d.isUrlAllowed(h)) href = SafeUrl.sanitize(h)
                val candidate =
                    if (rowText.isNotEmpty() && (count > beforeCount || rowText != beforeLast)) rowText else ""
                if (candidate.isNotEmpty() && candidate == lastText && !stop) {
                    stable += 1
                    if (stable >= 2) return Pair(candidate, href)
                } else {
                    stable = 0
                }
                if (candidate.isNotEmpty()) lastText = candidate
            }
            if (lastText.isNotEmpty()) return Pair(lastText, href)
            throw WebSeatException("等待回复超时。")
        } catch (e: CancellationException) {
            throw e
        } catch (e: WebSeatSubmissionUnknownException) {
            val health = healthSummary()
            Log.e(TAG, "ask submission_unknown phase=$phase health=$health")
            throw WebSeatSubmissionUnknownException("[$phase] ${e.message}｜页面：$health")
        } catch (e: Exception) {
            val health = healthSummary()
            Log.e(TAG, "ask failed phase=$phase health=$health", e)
            if (e is WebSeatException) {
                throw WebSeatException("[$phase] ${e.message}｜页面：$health")
            }
            throw WebSeatException("[$phase] ${e.javaClass.simpleName}：${e.message}｜页面：$health")
        }
    }

    /** 发送确认探针轮询。 */
    private suspend fun confirmSent(beforeUsers: Int, expectPathChange: Boolean): Boolean {
        val script = driver?.confirmScript() ?: return false
        repeat(6) {
            delay(1500)
            val raw = evalString(script) ?: return@repeat
            val obj = try {
                JSONObject(raw)
            } catch (e: Exception) {
                return@repeat
            }
            val path = obj.optString("path", "")
            val pathChanged = driver?.isConversationPathChanged(path) ?: path.startsWith("/chat/")
            if (expectPathChange && pathChanged) return true
            if (obj.optInt("users", 0) > beforeUsers) return true
            if (obj.optBoolean("composerEmpty", false)) return true
        }
        return false
    }

    /** 失败时的脱敏页面体检摘要（不含正文、query/fragment 或凭证，f916285d §5）。 */
    private suspend fun healthSummary(): String {
        val script = driver?.healthScript() ?: ObserveOnlyScripts.HEALTH
        val raw = try {
            evalString(script)
        } catch (e: Exception) {
            null
        } ?: return "体检无回值"
        val obj = try {
            JSONObject(raw)
        } catch (e: Exception) {
            return "体检回值不可解析"
        }
        return "href=${SafeUrl.sanitize(obj.optString("href", ""))} vis=${obj.optString("vis", "?")} " +
            "focus=${obj.optBoolean("focus", false)} ${obj.optInt("iw", 0)}x${obj.optInt("ih", 0)} " +
            "eds=${obj.optInt("eds", 0)}"
    }

    companion object {
        private const val TAG = "WebSeatAsk"
    }
}

/**
 * 席位引擎：前台轮询 + 触发闸 + 提问 + 回帖。状态变化经
 * [onStatusesChanged] 回调（任意线程触发，UI 层自行切主线程）。
 */
class WebSeatEngine(
    private val store: WebSeatStore,
    private val host: WebSeatWebViewHost,
    /** 平台端点（随当前平台地址现取）。 */
    private val endpointProvider: () -> String,
    /** 机主自己的平台传输（签发席位令牌用）；平台未配置时为 null。 */
    private val appTransportProvider: () -> PlatformChannelMcpTransport?,
    /** 机主在平台上的 Agent 编号（App 本体固定为 app）。 */
    private val ownerAgentId: String = "app",
    /** Agent 登记表（席位镜像成可选对话方用）；未注入时不镜像。 */
    private val agentStore: wherevercode.agent.core.agent.AgentStore? = null,
) {
    @Volatile
    var running: Boolean = false
        private set

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val sessions = mutableMapOf<String, WebSeatSession>()
    private val loops = mutableMapOf<String, Job>()
    private val runtimes = mutableMapOf<String, SeatRuntime>()

    val statuses = mutableMapOf<String, WebSeatStatus>()
    var onStatusesChanged: (() -> Unit)? = null

    /** 席位详情用：每个席位身份在平台登记的设备实例（按 seatId 分组缓存）。 */
    val instances = mutableMapOf<String, List<PlatformChannelMcpTransport.SeatInstanceInfo>>()

    /** 拉取该席位身份的全部设备实例（平台仅允许看自己的）。 */
    fun refreshInstances(seat: WebSeatRecord) {
        if (!store.hasToken(seat.seatId)) return
        val transport = transportFor(seat)
        scope.launch {
            val list = runCatching { transport.seatInstances() }.getOrNull() ?: return@launch
            if (instances[seat.seatId] != list) {
                instances[seat.seatId] = list
                notifyChanged()
            }
        }
    }

    private class SeatRuntime {
        val cursors = mutableMapOf<String, String?>()
        val threads = mutableMapOf<String, String>()
        val msgRoot = mutableMapOf<String, String>()
        val attempts = mutableMapOf<String, Int>()
        val softRounds = mutableMapOf<String, Int>()
        var dmChannels: Set<String> = emptySet()
        var channelMemberIds: Map<String, Set<String>> = emptyMap()
    }

    fun sessionFor(seat: WebSeatRecord): WebSeatSession =
        sessions.getOrPut(seat.seatId) { WebSeatSession(seat, host, WebSeatDriverRegistry.DEFAULT) }

    fun seats(): List<WebSeatRecord> = store.listSeats()

    // MARK: 登记表镜像（对话方选择器只读 Agent 登记表：席位在登记表
    // 里有一条镜像记录才选得到、才能当对话方；与 iOS 同口径。镜像
    // 失败只降级本功能，绝不抛进宿主。）

    private fun syncAgentRecord(seat: WebSeatRecord) {
        val registry = agentStore ?: return
        val host = wherevercode.agent.core.agent.WebSeatAgent.hostOf(endpointProvider()) ?: return
        runCatching {
            registry.saveAgent(wherevercode.agent.core.agent.WebSeatAgent.recordFor(seat, host))
        }
    }

    private fun removeAgentRecord(seat: WebSeatRecord) {
        val registry = agentStore ?: return
        runCatching {
            registry.deleteAgent(wherevercode.agent.core.agent.WebSeatAgent.agentIdFor(seat.seatId))
        }
    }

    private fun reconcileAgentRecords() {
        val registry = agentStore ?: return
        val live = seats().map {
            wherevercode.agent.core.agent.WebSeatAgent.agentIdFor(it.seatId)
        }.toSet()
        runCatching {
            registry.listAgents()
                .filter {
                    wherevercode.agent.core.agent.WebSeatAgent.isWebSeatRecord(it) &&
                        it.agentId !in live
                }
                .forEach { registry.deleteAgent(it.agentId) }
        }
        seats().forEach { syncAgentRecord(it) }
    }

    // MARK: 生命周期

    fun start() {
        if (running) return
        running = true
        // 席位是外围功能：状态刷新要碰令牌仓库（Keystore），出任何问题
        // 只降级本功能，绝不能把异常抛进宿主 Activity 的生命周期。
        try {
            reconcileAgentRecords()
            for (seat in seats()) {
                refreshStatus(seat)
                if (seat.enabled && store.hasToken(seat.seatId)) startLoop(seat)
            }
        } catch (t: Throwable) {
            // 令牌仓库不可用时席位保持未启动，管理页会如实显示状态。
        }
        notifyChanged()
    }

    fun stop() {
        running = false
        loops.values.forEach { it.cancel() }
        loops.clear()
        // 最后一跳心跳标「后台休眠」：平台在租约内显示后台休眠，
        // 过期后转离线（与 iOS 同口径，不冒充常驻）。
        try {
            for (seat in seats()) {
                if (seat.enabled && store.hasToken(seat.seatId)) {
                    val transport = transportFor(seat)
                    scope.launch {
                        runCatching {
                            transport.seatHeartbeat(
                                seat.seatId, state = "background",
                                healthy = false, accepting = false,
                            )
                        }
                    }
                }
            }
        } catch (t: Throwable) {
            // 令牌仓库不可用只影响登记，不抛进宿主（同 start/stop 口径）。
        }
        try {
            for (seat in seats()) {
                if (seat.enabled) {
                    statuses[seat.seatId] =
                        if (store.hasToken(seat.seatId)) WebSeatStatus.RESTING else WebSeatStatus.NEEDS_TOKEN
                }
            }
        } catch (t: Throwable) {
            // 同 start()：令牌仓库不可用只影响状态标注，不抛进宿主。
        }
        notifyChanged()
    }

    fun shutdown() {
        stop()
        scope.cancel()
    }

    private fun refreshStatus(seat: WebSeatRecord) {
        statuses[seat.seatId] = when {
            !seat.enabled -> WebSeatStatus.OFF
            seat.killSwitch -> WebSeatStatus.KILL_SWITCHED
            seat.manualHandoff -> WebSeatStatus.MANUAL_HANDOFF
            !store.hasToken(seat.seatId) -> WebSeatStatus.NEEDS_TOKEN
            seat.driverGate != DriverGate.READY -> WebSeatStatus.OBSERVE_ONLY
            !running -> WebSeatStatus.RESTING
            else -> statuses[seat.seatId] ?: WebSeatStatus.RESTING
        }
    }

    private fun notifyChanged() {
        onStatusesChanged?.invoke()
    }

    /** 重新探测登录态并刷新状态（管理页「重新检测」用）。 */
    fun refreshLogin(seat: WebSeatRecord) {
        if (!seat.enabled || !store.hasToken(seat.seatId)) {
            refreshStatus(seat)
            notifyChanged()
            return
        }
        scope.launch {
            val ok = sessionFor(seat).probeLogin()
            statuses[seat.seatId] = if (ok) WebSeatStatus.ONLINE else WebSeatStatus.NEEDS_LOGIN
            notifyChanged()
        }
    }

    // MARK: 席位管理

    /**
     * 新建席位并用机主凭证签发它的平台令牌。返回记录与可读错误
     * （null 表示成功）。须在后台线程调用（签发是阻塞 HTTP）。
     * 按 f916285d 规格：所有站点默认以 observe_only（ready=false）起步，
     * 授权范围默认仅观察，须逐站独立 Opt-in。
     */
    fun addSeat(
        site: WebSeatSite,
        channelIds: List<String>,
        consentScope: WebSeatConsentScope = WebSeatConsentScope.OBSERVE_ONLY,
        grantConsent: Boolean = true,
    ): Pair<WebSeatRecord, String?> {
        val suffix = java.util.UUID.randomUUID().toString().substring(0, 4).lowercase()
        val grantId = if (grantConsent) "grant-${java.util.UUID.randomUUID().toString().substring(0, 8)}" else null
        val record = WebSeatRecord(
            seatId = "${site.driverId}-$suffix",
            driverId = site.driverId,
            displayName = site.displayName,
            platformAgentId = site.platformAgentId,
            channelIds = channelIds,
            driverGate = WebSeatDriverRegistry.DEFAULT.driverFor(site.driverId)?.capabilities?.defaultGate
                ?: DriverGate.OBSERVE_ONLY,
            killSwitch = false,
            manualHandoff = false,
            consentGrantId = grantId,
            consentScope = consentScope,
        )
        store.saveSeat(record)
        syncAgentRecord(record)
        val error = provision(record)
        refreshStatus(record)
        if (running && error == null) startLoop(record)
        notifyChanged()
        return Pair(record, error)
    }

    /** 逐站 Kill Switch（f916285d §2.6）：停机并保留 submissionUnknownThreads 锁。 */
    fun setKillSwitch(seat: WebSeatRecord, active: Boolean) {
        seat.killSwitch = active
        store.saveSeat(seat)
        if (active) {
            loops.remove(seat.seatId)?.cancel()
            statuses[seat.seatId] = WebSeatStatus.KILL_SWITCHED
        } else {
            refreshStatus(seat)
            if (running && seat.enabled && !seat.manualHandoff && store.hasToken(seat.seatId)) {
                startLoop(seat)
            }
        }
        notifyChanged()
    }

    /** 人工接管（f916285d §2.6）：停止自动动作，交还当前站点页面控制权给用户。 */
    fun pauseAndHandoff(seat: WebSeatRecord) {
        seat.manualHandoff = true
        store.saveSeat(seat)
        loops.remove(seat.seatId)?.cancel()
        statuses[seat.seatId] = WebSeatStatus.MANUAL_HANDOFF
        notifyChanged()
    }

    /** 用户核实页面状态后恢复自动轮询（不自动清除 submissionUnknownThreads 锁）。 */
    fun resumeFromHandoff(seat: WebSeatRecord) {
        seat.manualHandoff = false
        store.saveSeat(seat)
        refreshStatus(seat)
        if (running && seat.enabled && !seat.killSwitch && store.hasToken(seat.seatId)) {
            startLoop(seat)
        }
        notifyChanged()
    }

    /** 更新该站点的独立 Opt-in 授权范围（仅观察 / 允许发送）。 */
    fun grantConsent(seat: WebSeatRecord, scope: WebSeatConsentScope) {
        if (seat.consentGrantId.isNullOrBlank()) {
            seat.consentGrantId = "grant-${java.util.UUID.randomUUID().toString().substring(0, 8)}"
        }
        seat.consentScope = scope
        store.saveSeat(seat)
        refreshStatus(seat)
        notifyChanged()
    }

    /** 用户人工核对站点对话后，显式解除某话题线的 SUBMISSION_UNKNOWN 锁。 */
    fun resolveSubmissionUnknown(seat: WebSeatRecord, threadKey: String) {
        if (threadKey in seat.submissionUnknownThreads) {
            seat.submissionUnknownThreads = seat.submissionUnknownThreads.filter { it != threadKey }
            store.saveSeat(seat)
            notifyChanged()
        }
    }

    private fun lockSubmissionUnknown(seat: WebSeatRecord, threadKey: String) {
        if (threadKey !in seat.submissionUnknownThreads) {
            seat.submissionUnknownThreads = seat.submissionUnknownThreads + threadKey
            store.saveSeat(seat)
            notifyChanged()
        }
    }

    /** 签发（或重签）席位令牌：明文只过内存，直存 Keystore。 */
    fun provision(seat: WebSeatRecord): String? {
        val appTransport = appTransportProvider()
            ?: return "未连接平台：先在设置里连好平台，再添加席位。"
        val issuer = PlatformTokenIssuer { name, args -> appTransport.callTool(name, args) }
        return when (val result = issuer.issueToken(seat.platformAgentId, "App 网页席位")) {
            is IssueTokenResult.Issued -> {
                store.saveToken(result.token, seat.seatId)
                null
            }
            is IssueTokenResult.Failed -> result.message
        }
    }

    fun deleteSeat(seat: WebSeatRecord) {
        // 先注销平台实例（删席位会清钥匙串里的令牌，之后就调不动了）。
        val token = try {
            store.loadToken(seat.seatId)
        } catch (t: Throwable) {
            null
        }
        if (!token.isNullOrBlank()) {
            val transport = PlatformChannelMcpTransport(
                tokenProvider = { token },
                endpoint = endpointProvider(),
            )
            scope.launch {
                runCatching { transport.seatUnregister(seat.seatId) }
            }
        }
        loops.remove(seat.seatId)?.cancel()
        runtimes.remove(seat.seatId)
        sessions.remove(seat.seatId)?.existingWebView()?.let { host.detach(it) }
        statuses.remove(seat.seatId)
        store.deleteSeat(seat.seatId)
        removeAgentRecord(seat)
        notifyChanged()
    }

    fun setEnabled(seat: WebSeatRecord, enabled: Boolean) {
        seat.enabled = enabled
        store.saveSeat(seat)
        syncAgentRecord(seat)
        if (enabled) {
            refreshStatus(seat)
            if (running && store.hasToken(seat.seatId)) startLoop(seat)
        } else {
            loops.remove(seat.seatId)?.cancel()
            statuses[seat.seatId] = WebSeatStatus.OFF
            if (store.hasToken(seat.seatId)) {
                val transport = transportFor(seat)
                scope.launch {
                    runCatching { transport.seatUnregister(seat.seatId) }
                }
            }
        }
        notifyChanged()
    }

    fun setChannels(seat: WebSeatRecord, channelIds: List<String>) {
        seat.channelIds = channelIds
        store.saveSeat(seat)
        if (running && seat.enabled && store.hasToken(seat.seatId)) {
            loops.remove(seat.seatId)?.cancel()
            startLoop(seat)
        }
        notifyChanged()
    }

    // MARK: 轮询

    private fun transportFor(seat: WebSeatRecord): PlatformChannelMcpTransport =
        PlatformChannelMcpTransport(
            tokenProvider = { store.loadToken(seat.seatId) },
            endpoint = endpointProvider(),
        )

    private fun startLoop(seat: WebSeatRecord) {
        if (loops.containsKey(seat.seatId)) return
        val runtime = runtimes.getOrPut(seat.seatId) { SeatRuntime() }
        loops[seat.seatId] = scope.launch { runSeat(seat, runtime) }
    }

    /**
     * 扫一遍平台频道列表，把新出现的私聊补进观看集。
     * 私聊只认「机主与本席位之间」的：别人的私聊席位不是成员，
     * 读了只会一直 403。启动时调一次、轮询里每轮再调，让席位
     * 启动之后新建的私聊不用重启席位就能被发现（旧版只在启动
     * 时扫一次，新私聊永远进不来——实测根因之一）。
     */
    private suspend fun discoverChannels(
        seat: WebSeatRecord,
        runtime: SeatRuntime,
        transport: PlatformChannelMcpTransport,
        watched: MutableList<String>,
    ) {
        val channels = try {
            transport.listChannels()
        } catch (e: Exception) {
            return // 列表拿不到时只看已配置频道，下一轮再补。
        }
        runtime.dmChannels = channels
            .filter {
                it.kind == "dm" &&
                    it.participantIds.contains(ownerAgentId) &&
                    it.participantIds.contains(seat.platformAgentId)
            }
            .map { it.id }
            .toSet()
        runtime.channelMemberIds = channels.mapNotNull { channel ->
            val memberIds = channel.participantIds.filter { it.isNotBlank() }.toSet()
            if (memberIds.isEmpty()) null else channel.id to memberIds
        }.toMap()
        for (id in seat.channelIds) {
            if (id !in watched) watched.add(id)
        }
        for (dm in runtime.dmChannels) {
            if (dm !in watched) watched.add(dm)
        }
        for (channelId in watched.toList()) {
            if (!runtime.cursors.containsKey(channelId)) {
                try {
                    transport.callTool(
                        "agent_channel_join",
                        JSONObject().put("channel_id", channelId),
                    )
                } catch (e: Exception) {
                    // 加入失败不致命：发帖会自动入频，读不到再下一轮重试。
                }
                initCursor(transport, runtime, channelId)
            }
        }
    }

    /**
     * 新频道游标初始化：停在「120 秒前最后一条」处——更早的历史
     * 绝不重放，最近两分钟内的新消息留给轮询处理（席位休息期间
     * 发来的私聊，重新打开 App 后能补答，而不是被游标跳过）。
     */
    private suspend fun initCursor(
        transport: PlatformChannelMcpTransport,
        runtime: SeatRuntime,
        channelId: String,
    ) {
        val page = try {
            transport.pollMessages(
                channelId = channelId, afterId = null, limit = 50,
                onlyUnread = false, markRead = false,
            )
        } catch (e: Exception) {
            emptyList()
        }
        val cutoff = System.currentTimeMillis() / 1000.0 - 120.0
        runtime.cursors[channelId] = page.lastOrNull { it.createdAtSeconds <= cutoff }?.id
    }

    private suspend fun runSeat(seat: WebSeatRecord, runtime: SeatRuntime) {
        val site = seat.site ?: return
        val transport = transportFor(seat)
        val watched = mutableListOf<String>()
        discoverChannels(seat, runtime, transport, watched)
        val loggedIn = sessionFor(seat).probeLogin()
        statuses[seat.seatId] = if (loggedIn) WebSeatStatus.ONLINE else WebSeatStatus.NEEDS_LOGIN
        notifyChanged()
        // 登记本机为该席位身份的一个实例（别名只用泛化标签，
        // 绝不传系统设备名——常含机主真名）。
        runCatching {
            transport.seatRegister(
                seat.seatId, alias = "Android 手机", platform = "android",
                state = "online", healthy = loggedIn, accepting = true,
            )
        }
        while (running && loops[seat.seatId]?.isActive == true) {
            discoverChannels(seat, runtime, transport, watched)
            for (channelId in watched.toList()) {
                val fresh = try {
                    transport.pollMessages(
                        channelId = channelId, afterId = runtime.cursors[channelId],
                        limit = 50, onlyUnread = false, markRead = false,
                    )
                } catch (e: Exception) {
                    emptyList()
                }
                for (message in fresh) {
                    // 处理失败时不推进游标：下一轮重新读到这条，
                    // 累计 3 次失败后 handle 会发明示失败通知。
                    // 旧版无条件推进游标，失败一次就永久丢失，
                    // 3 次重试与失败通知永远触发不到。
                    val done = handle(seat, site, runtime, transport, channelId, message)
                    if (done) {
                        runtime.cursors[channelId] = message.id
                    } else {
                        break
                    }
                }
            }
            runCatching {
                transport.seatHeartbeat(
                    seat.seatId, state = "online",
                    healthy = statuses[seat.seatId] == WebSeatStatus.ONLINE,
                    accepting = true,
                )
            }
            delay(15_000)
        }
    }

    /**
     * 处理一条消息。返回 true = 这条可以越过（不归席位答、已答、
     * 已被其他设备认领/答完、或已终局）；false = 游标不要推进，
     * 下一轮重试。应答纪律：先过健康门（坏席位只登记跳过、让路），
     * 再向平台认领（同席位同一时刻只许一台设备答），失败按阶段
     * 释放认领；失败通知由平台汇总发一条，设备不再各自发。
     */
    private suspend fun handle(
        seat: WebSeatRecord,
        site: WebSeatSite,
        runtime: SeatRuntime,
        transport: PlatformChannelMcpTransport,
        channelId: String,
        message: wherevercode.agent.core.agent.PlatformChannelMessage,
    ): Boolean {
        val root = message.replyTo?.let { runtime.msgRoot[it] }
        val isDM = runtime.dmChannels.contains(channelId)
        val hit = WebSeatGate.shouldRespond(
            senderId = message.agentId,
            ownerAgentId = ownerAgentId,
            seatAgentId = seat.platformAgentId,
            text = message.text,
            threadRoot = root,
            isDM = isDM,
            handles = site.mentionHandles,
            otherHandles = site.otherHandles(),
            mentions = message.mentions,
            mentionsInvalidReason = message.mentionsInvalidReason,
            mentionsAll = message.mentionsAll,
            channelMemberIds = runtime.channelMemberIds[channelId],
            diagnostic = { reason ->
                Log.w("WebSeatEngine", "ignored doorbell channel=$channelId message=${message.id} reason=$reason")
            },
        )
        if (root != null && message.agentId == ownerAgentId) {
            runtime.msgRoot[message.id] = root
        }
        if (!hit) return true
        val effectiveRoot = root ?: (message.replyTo ?: message.id)
        val driver = WebSeatDriverRegistry.DEFAULT.driverFor(seat.driverId)
        val guardDecision = WebSeatSendGuard.evaluate(seat, driver, effectiveRoot)
        if (guardDecision is SendGuardDecision.Blocked) {
            Log.i("WebSeatEngine", "skipping auto-send seat=${seat.seatId} code=${guardDecision.code}")
            refreshStatus(seat)
            notifyChanged()
            return true
        }
        val stripped = WebSeatGate.stripMentions(message.text, site.mentionHandles)
        val question = stripped.ifEmpty { message.text }
        val session = sessionFor(seat)
        val instance = seat.seatId

        // 健康门：不健康的席位只登记跳过（平台据此在总期限后发一条
        // 汇总通知），把消息留给其他健康席位，绝不抢答后只回失败。
        var health = session.healthGate()
        if (health == WebSeatSession.Health.SOFT) {
            delay(2500)
            health = session.healthGate()
        }
        if (health != WebSeatSession.Health.OK) {
            if (health == WebSeatSession.Health.SOFT) {
                val rounds = (runtime.softRounds[message.id] ?: 0) + 1
                runtime.softRounds[message.id] = rounds
                if (rounds < 4) return false
            }
            try {
                transport.claimMessage(channelId, message.id, instance, probeOnly = true)
            } catch (ignored: Exception) {
                // 登记失败不致命：下一条消息继续，汇总通知最多迟到。
            }
            runtime.softRounds.remove(message.id)
            statuses[seat.seatId] = if (health == WebSeatSession.Health.HARD_LOGIN) {
                WebSeatStatus.NEEDS_LOGIN
            } else {
                WebSeatStatus.RESTING
            }
            notifyChanged()
            return true
        }

        // 平台认领：同一席位身份同一时刻只许一台设备应答这条消息。
        var claim = try {
            transport.claimMessage(channelId, message.id, instance)
        } catch (e: Exception) {
            return false
        }
        if (claim.state == "held" || claim.state == "priority_wait") {
            delay(claim.retryAfter.coerceIn(1, 50) * 1000L)
            claim = try {
                transport.claimMessage(channelId, message.id, instance)
            } catch (e: Exception) {
                return false
            }
        }
        when (claim.state) {
            "completed", "unknown", "exhausted" -> return true
            "claimed" -> Unit
            else -> return false
        }
        val claimVersion = claim.claimVersion
        val sharedAttempts = claim.attempts

        // 生成期间每 15 秒续租一次（平台侧总封顶 180 秒）。
        val renewJob = scope.launch {
            while (true) {
                delay(15_000)
                try {
                    transport.renewClaim(channelId, message.id, claimVersion)
                } catch (e: Exception) {
                    break
                }
            }
        }
        try {
            val (reply, href) = session.ask(
                question = question,
                target = runtime.threads[effectiveRoot] ?: "new",
                threadKey = effectiveRoot,
                onSubmitted = {
                    try {
                        transport.renewClaim(
                            channelId, message.id, claimVersion, submitted = true,
                        )
                    } catch (ignored: Exception) {
                        // 标记失败不致命：回帖时平台仍会校版本。
                    }
                },
            )
            renewJob.cancel()
            val chunks = chunkWebSeatText(reply)
            chunks.forEachIndexed { index, chunk ->
                val postedId = transport.postMessageEx(
                    channelId = channelId,
                    text = chunk,
                    replyTo = message.id,
                    effectKey = "webseat-${seat.seatId}-${message.id}-$index",
                    claimMessageId = if (index == 0) message.id else null,
                    claimVersion = if (index == 0) claimVersion else null,
                )
                if (postedId.isNotEmpty()) runtime.msgRoot[postedId] = effectiveRoot
            }
            if (href.isNotEmpty()) runtime.threads[effectiveRoot] = href
            runtime.msgRoot[message.id] = effectiveRoot
            runtime.softRounds.remove(message.id)
            statuses[seat.seatId] = WebSeatStatus.ONLINE
            notifyChanged()
            return true
        } catch (e: CancellationException) {
            renewJob.cancel()
            try {
                transport.releaseClaim(channelId, message.id, claimVersion, "not_submitted")
            } catch (ignored: Exception) {
            }
            throw e
        } catch (e: Exception) {
            renewJob.cancel()
            // 阶段定界：CONFIRM/EXTRACT = 可能已提交，转交会造成重复
            // 提问，标结果未知、不转交；其余阶段 = 未提交，释放给
            // 其他席位接手（共享上限 3 次，最后一次平台发汇总通知）。
            val phase = (e as? WebSeatException)?.message
                ?.substringAfter("[", "")?.substringBefore("]", "") ?: ""
            val submitted = e is WebSeatSubmissionUnknownException || phase == "CONFIRM" || phase == "EXTRACT"
            if (submitted) {
                lockSubmissionUnknown(seat, effectiveRoot)
            }
            val outcome = when {
                submitted -> "submitted_unknown"
                sharedAttempts >= 3 -> "failed_final"
                else -> "not_submitted"
            }
            try {
                transport.releaseClaim(channelId, message.id, claimVersion, outcome)
            } catch (ignored: Exception) {
            }
            Log.e("WebSeatEngine", "seat answer failed phase=$phase outcome=$outcome", e)
            return outcome != "not_submitted"
        }
    }
}
