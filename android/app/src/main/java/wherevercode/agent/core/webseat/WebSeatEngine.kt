// WhereverCode Agent — Android
//
// 网页席位引擎（与 iOS WebSeatEngine 同构）：App 在前台时按席位
// 轮询它所在的频道（2 秒一轮拾取），命中触发闸的消息交给席位
// 的 WebView 会话提问，回复贴回原话题。App 退到后台引擎停转，
// 席位状态如实变「休息中」——不冒充常驻（方案便签 №21 定版）。
//
// WebView 操作全在主线程；平台 HTTP 是阻塞调用，走 IO 线程。

package wherevercode.agent.core.webseat

import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.os.Build
import android.os.SystemClock
import android.util.Log
import android.view.KeyEvent
import android.webkit.HttpAuthHandler
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebView
import android.webkit.WebViewClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import org.json.JSONTokener
import wherevercode.agent.core.agent.IssueTokenResult
import wherevercode.agent.core.agent.PlatformChannelMcpTransport
import wherevercode.agent.core.agent.PlatformHttpException
import wherevercode.agent.core.agent.PlatformTokenIssuer
import wherevercode.agent.core.agent.UrlConnectionPlatformHttpClient
import wherevercode.agent.core.gateway.GatewayB2LoadGate
import wherevercode.agent.core.gateway.GatewayB2Runtime
import wherevercode.agent.core.platform.LocalPlatform
import kotlin.coroutines.resume

enum class WebSeatStatus(val label: String) {
    OFF("已停用"),
    NEEDS_TOKEN("未签发令牌"),
    NEEDS_LOGIN("未登录"),
    NEEDS_VERIFY("待实测"),
    ONLINE("在线"),
    RESTING("休息中"),
}

class WebSeatException(message: String) : Exception(message)

/** UI 层提供 WebView 的出处与后台挂载点（引擎不直接碰界面树）。 */
interface WebSeatWebViewHost {
    fun createWebView(): WebView

    /** 363: provider-aware creation (doubao/gemini screen-off fix). */
    fun createWebView(providerId: String): WebView = createWebView()

    /** 把席位 WebView 挂到一个不可见但存活的容器里（前台保活）。 */
    fun attachBackground(webView: WebView)

    /** 把席位 WebView 从当前父容器摘下（打开登录页前调用）。 */
    fun detach(webView: WebView)

    /** 353: force one measure/layout pass when the page
     *  viewport is zero (install restart / screen-off left
     *  innerWidth/innerHeight at 0 and the health gate
     *  skipped every seat). [force] is set by the health
     *  gate when the probe reports inner <= 0 even if the
     *  native view size is non-zero (B1: view size alone
     *  was the wrong signal). Default no-op for test hosts. */
    fun ensureGeometry(webView: WebView, force: Boolean = false) {}

    /** 353 B1: geometry layer sizes for HEALTH_RESULT
     *  diagnostics (counts only), so a zero viewport names
     *  which layer is zero: webview, container, attached,
     *  display. Default empty for test hosts. */
    fun geometryCounts(webView: WebView): Map<String, Int> =
        emptyMap()

    /** Release host-owned views when the Activity is
     *  destroyed (default no-op for test hosts). */
    fun dispose() {}
}

/**
 * 发送兜底的原生回车：只把按键投给席位 WebView 本身，绝不
 * requestFocus——隐藏托管的席位不得抢宿主输入框的焦点（抢了
 * 软键盘会盖到聊天上，宿主输入框还会被顶掉焦点）。页面输入框
 * 的 DOM 焦点在打字阶段已由脚本 focus() 落好。
 */
/**
 * 渲染进程崩溃隔离（2026-12-24 小米 12 369 包闪退：系统
 * WebView 渲染进程 CrRendererMain SIGTRAP，未处理时 Chromium
 * 杀整个 App）。回调恒返回 true 表示已处理、App 不陪葬；
 * 只销毁崩的那条腿（[crashed] 与本 session 当前 [current]
 * 同一实例才销毁），其他腿的 WebView 原样保留。迟到的旧
 * 实例回调（已重建）不误杀新实例。销毁后下次 webViewOnMain
 * 懒重建，登录态在系统 Cookie 仓、不随实例销毁丢失；完整
 * 浏览器内核与四腿不缩水、不关腿。
 */
internal fun handleRenderProcessGone(
    crashed: WebView?,
    current: WebView?,
    destroyCurrent: () -> Unit,
): Boolean {
    if (crashed != null && crashed === current) {
        destroyCurrent()
    }
    return true
}

internal fun dispatchEnterWithoutFocus(view: WebView) {
    val now = android.os.SystemClock.uptimeMillis()
    view.dispatchKeyEvent(
        KeyEvent(now, now, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ENTER, 0),
    )
    view.dispatchKeyEvent(
        KeyEvent(now, now, KeyEvent.ACTION_UP, KeyEvent.KEYCODE_ENTER, 0),
    )
}

/** 发送确认后明确失焦：页面 activeElement blur + 原生 clearFocus。 */
internal const val WEB_SEAT_BLUR_SCRIPT: String =
    "(() => { const ae = document.activeElement; if (ae && ae.blur) ae.blur(); return document.activeElement === document.body ? 'blurred' : 'still-focused'; })()"

/** Screen-off keep-alive visibility shim: report visible so
 * visibility-driven page throttling (Gemini/Angular) does not
 * freeze the seat renderer while the host screen is off. */
internal const val WEB_SEAT_WAKE_SCRIPT: String =
    "(() => { try { Object.defineProperty(document, 'hidden', {get: () => false, configurable: true}); Object.defineProperty(document, 'visibilityState', {get: () => 'visible', configurable: true}); document.dispatchEvent(new Event('visibilitychange')); } catch (e) {} return 'woke'; })()"

/**
 * 一个席位的浏览器会话：持有它的 WebView，提问流程与 Mac 桥已
 * 验证的 v2.2 纪律一致——打字前先校验页面确实是目标对话（新对
 * 话须消息列表为空、续话须网址对上，连过两次探针），回复只认
 * 发送后新出现的那行 assistant 行。
 */
class WebSeatSession(
    val seat: WebSeatRecord,
    private val host: WebSeatWebViewHost,
    /** 生效站点（内置或自定义条目解析后的形态）。 */
    val resolved: ResolvedWebSeatSite,
    /** 当前生效的驱动脚本集（内置或脚本包覆盖后）。 */
    private val scripts: WebSeatScriptSet,
    private val onFailedAskDraftChanged: (String?) -> Unit = {},
    /** 阶段诊断出口（350）：只记阶段/计数/耗时，不带原文。 */
    private val diag: WebSeatDiagSink = WebSeatDiagSink.NONE,
    /** 352 anti-Doze: power snapshot counts + ask-window
     * wake/wifi locks. Defaults keep tests/hosts lock-free. */
    private val powerDiag: () -> Map<String, Int> = { emptyMap() },
    private val askWindowLock: () -> AskWindowHandle? = { null },
    /** Monotonic clock for TTL/deadline stamps (Claude
     *  UNKNOWN merge, probe-login age): elapsedRealtime by
     *  default, injectable for tests. Wall time must never
     *  feed these — a clock jump would expire/resurrect a
     *  login state or fake probe staleness. */
    private val monotonicMs: () -> Long =
        { SystemClock.elapsedRealtime() },
    /** 串行激活闸门（引擎共享）：同一时刻只一腿重型
     * 加载/探测/提问。null（测试/单席宿主）不串行。 */
    private val activationGate: WebSeatActivationGate? = null,
    /** 取得闸门后回调（引擎回收其他非提问腿，存活上限 1）。 */
    private val onActivate: (suspend () -> Unit)? = null,
) {
    /**
     * 提问失败/取消的阶段终局诊断：只认 TYPE/SEND/CONFIRM/
     * EXTRACT 四阶段（NAV/READY 不在诊断阶段口径内，不冒名
     * 其他阶段）；已发过终局事件的阶段不重复发。错误只记
     * 异常类名，不记消息原文。
     */
    private fun diagAskFailure(
        phase: String,
        terminalEmitted: Boolean,
        phaseStartedMs: Long,
        outcome: String,
        error: Throwable,
        ref: WebSeatDiagRef?,
    ) {
        if (terminalEmitted) return
        val type = when (phase) {
            "TYPE" -> WebSeatDiagEventType.TYPE_RESULT
            "SEND" -> WebSeatDiagEventType.SEND_RESULT
            "CONFIRM" -> WebSeatDiagEventType.CONFIRM_RESULT
            "EXTRACT" -> WebSeatDiagEventType.EXTRACT_RESULT
            else -> return
        }
        diagStage(
            type, outcome,
            durationMs = System.currentTimeMillis() - phaseStartedMs,
            errorCode = WebSeatDiagSanitize.errorCodeOf(error),
            ref = ref,
        )
    }

    /** 一条阶段终局诊断；sink 永不抛错（见 WebSeatDiagReporter）。 */
    private fun diagStage(
        type: WebSeatDiagEventType,
        outcome: String,
        counts: Map<String, Int> = emptyMap(),
        durationMs: Long? = null,
        errorCode: String? = null,
        ref: WebSeatDiagRef? = null,
    ) {
        diag.record(type, outcome, counts, durationMs, errorCode, ref)
    }
    // WebView 只能在主线程创建：懒创建，首次用到时在主线程建并挂保活容器。
    private var webViewRef: WebView? = null
    /** 内存守卫单调戳：WebView 创建/最近真实使用（只有
     * 提问算使用；后台 probe/心跳唤醒不算，否则闲置
     * 回收永不触发）。 */
    @Volatile var webViewCreatedAtMs: Long = 0L
        private set
    @Volatile var lastUseAtMs: Long = 0L
        private set
    @Volatile var askingNow: Boolean = false
        private set
    /** 内存守卫回收次数（诊断/真机验收计数）。 */
    @Volatile var memoryRecycleCount: Int = 0
        private set
    /** UI_HIDDEN 持续状态（只进回收日志）：熄屏不再豁免
     * 闲置回收，非提问腿超限回收、@ 唤醒串行重建。 */
    @Volatile var uiHidden: Boolean = false
    /** 用户正在看的登录/浏览器页：不被串行驱逐/闲置回收。 */
    @Volatile var browserVisible: Boolean = false
    /** 当前串行闸门 holder（健康门→claim 窗口保护）。 */
    @Volatile var activationHolder: Boolean = false
        private set
    /** 已提交未知单调戳（SEND 确认后 EXTRACT 未知）：
     * 宽限内不串行交接回收。0=无。 */
    @Volatile var submittedUnknownAtMs: Long = 0L
        private set
    /** 停用/删除/停值班封死标记：holder 后续 eval 不得
     * 重建孤儿页；重新启用/手动打开时清。 */
    @Volatile var sealedOff: Boolean = false
        private set
    fun clearSealedOff() { sealedOff = false }
    /** 退后台扫掠待回收：holder 结束时即时回收。 */
    @Volatile var pendingBackgroundSweep: Boolean = false

    /** 停用/删除本席：取消本席闸门等待者并销毁
     * WebView 卸页。提问中/可见页不销毁（守卫），
     * 登录态在 Cookie 仓保留。主线程调用。 */
    fun disableAndUnload(reason: String): Boolean {
        sealedOff = true
        activationGate?.cancelWaiters(seat.seatId)
        if (askingNow || browserVisible ||
            existingWebView() == null
        ) return false
        memoryRecycleCount += 1
        Log.w(TAG, "renderer memory recycle " +
            "driverId=${resolved.driverId} reason=$reason " +
            "count=$memoryRecycleCount; unload on disable")
        destroyWebView()
        return true
    }
    /** 内存冻结状态与冻结/解冻计数（恢复证据）。 */
    @Volatile var memoryFrozen: Boolean = false
        private set
    @Volatile var memoryFreezeCount: Int = 0
        private set
    @Volatile var memoryThawCount: Int = 0
        private set
    /** 本腿渲染进程终止次数（隔离证据/诊断计数）。 */
    var renderProcessGoneCount: Int = 0
        private set
    // B2 重建回调稳定实例：注册/注销必须同一实例才幂等，不能每次
    // 建 WebView 新建 lambda（旧写法注册只增不减、session 被回调
    // 捕获泄漏）。destroyWebView 注销，下次 webViewOnMain 重建再注册。
    private val rebuildCallback: () -> Unit = { destroyWebView() }
    // One ask at a time per seat session: concurrent App
    // conversations (different threadKeys) share this WebView,
    // so NAV/TYPE/EXTRACT must never interleave or they would
    // overwrite each other's navigation/composer/reply.
    private val askMutex = Mutex()

    /** 串行激活：重型入口（probeLogin/healthGate/ask/
     * askGeneric/启动清草稿）统一过闸门排队；取得后先
     * 回收其他非提问腿再干活；结束时若有下一腿排队，
     * 先回收本腿释放渲染内存再放行（serial handoff）。
     * 正在提问永不回收（askingNow 守卫在 recycle 内）。 */
    private suspend fun <T> withActivation(
        op: String,
        block: suspend () -> T,
    ): T {
        val gate = activationGate ?: return block()
        if (currentCoroutineContext()[
                WebSeatActivationLease.Key]?.seatId ==
            seat.seatId
        ) {
            return block()
        }
        if (sealedOff) {
            throw CancellationException("seat sealed off")
        }
        return gate.run(seat.seatId) {
            if (sealedOff) {
                throw CancellationException("seat sealed off")
            }
            activationHolder = true
            try {
            onActivate?.invoke()
            Log.w(TAG, "webseat activation acquire " +
                "driverId=${resolved.driverId} op=$op " +
                "host=${hostOf(resolved.homeUrl)} " +
                "waiting=${gate.waitingCount} " +
                "webViewPresent=${existingWebView() != null}")
            try {
                withContext(WebSeatActivationLease(seat.seatId)) {
                    block()
                }
            } finally {
                val handoff = gate.waitingCount > 0
                val sweep = pendingBackgroundSweep &&
                    uiHidden
                if ((handoff || sweep || sealedOff) &&
                    !askingNow && !browserVisible &&
                    existingWebView() != null
                ) {
                    withContext(
                        kotlinx.coroutines.NonCancellable +
                            Dispatchers.Main
                    ) {
                        recycleForMemory(
                            if (sealedOff) {
                                "disabled"
                            } else if (sweep && !handoff) {
                                "background"
                            } else {
                                "serial_handoff"
                            })
                    }
                }
                if (sweep) pendingBackgroundSweep = false
            }
            } finally {
                activationHolder = false
            }
        }
    }

    /** 整轮串行租约（健康门→claim→提问 / 单聊整轮）。 */
    suspend fun <T> withActivationRound(
        block: suspend () -> T,
    ): T = withActivation("round", block)

    /** 心跳唤醒：别人持闸提问时不顶热本腿；无 holder
     * 或本腿提问中才唤醒已有页（永不创建）。 */
    suspend fun heartbeatWake() {
        val gate = activationGate
        if (gate != null && gate.activeCount > 0 &&
            !activationHolder && !askingNow
        ) {
            return
        }
        wakeWebView()
    }

    private fun hostOf(url: String): String = try {
        java.net.URI(url).host ?: ""
    } catch (_: Exception) {
        ""
    }
    // Ask-phase screen-off keep-alive gate (AskKeepAlivePolicy):
    // periodic wake runs only inside an ask, never idle, and
    // stopDuty latches it shut (see withAskKeepAlive).
    private val askKeepAliveGate = AskKeepAliveGate()
    // 328 ownership: exact text of an ask that failed before
    // send-confirm. Only this draft may auto-clear; null =
    // unknown ownership, never clear (user draft protection).
    private var failedAskDraft: String? =
        seat.failedAskDraft.takeIf { it.isNotEmpty() }

    /** 必须在主线程调用：取（或建）本席位的 WebView。 */
    @SuppressLint("SetJavaScriptEnabled")
    fun webViewOnMain(): WebView {
        webViewRef?.let { return it }
        if (sealedOff) {
            throw IllegalStateException(
                "web seat sealed off: ${seat.seatId}")
        }
        // WebView 远程调试保持关闭（系统默认）：开着时 USB 连入可窥见席位登录页，发版不带。
        val created = host.createWebView(resolved.providerId)
        created.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
        }
        // Renderer priority (API 26+; minSdk is 26, guard kept
        // explicit): an occluded/screen-off seat renderer must
        // not be treated as expendable while it owes a reply.
        // waivedWhenNotVisible=false: priority is not waived
        // just because the host container is not visible.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            created.setRendererPriorityPolicy(
                WebView.RENDERER_PRIORITY_IMPORTANT, false)
        }
        // Default WebViewClient behaviour preserved (no URL
        // interception changes); the overrides only re-apply
        // the visibility shim, which is a defineProperty on
        // the current document and is lost on every NAV to a
        // new document (339: ask froze screen-off after NAV).
        // onPageStarted covers the new document early,
        // onPageFinished once it has settled, and
        // doUpdateVisitedHistory covers SPA history pushes
        // (Gemini /app, ChatGPT conversation) that swap the
        // document state without a full page load.
        created.webViewClient = object : WebViewClient() {
            override fun onPageStarted(
                view: WebView, url: String?, favicon: Bitmap?,
            ) {
                super.onPageStarted(view, url, favicon)
                wakeOnMain(view)
            }

            override fun onPageFinished(view: WebView, url: String?) {
                super.onPageFinished(view, url)
                wakeOnMain(view)
            }

            override fun doUpdateVisitedHistory(
                view: WebView, url: String?, isReload: Boolean,
            ) {
                super.doUpdateVisitedHistory(view, url, isReload)
                wakeOnMain(view)
            }

            // 渲染进程隔离：恒返回 true 只销毁本腿，下次取用
            // 懒重建；不处理则 Chromium 杀整个 App（369 闪退）。
            override fun onRenderProcessGone(
                view: WebView?, detail: RenderProcessGoneDetail?,
            ): Boolean = handleRenderProcessGone(view, webViewRef) {
                renderProcessGoneCount += 1
                Log.w(TAG, "render process gone " +
                    "driverId=${resolved.driverId} " +
                    "didCrash=${detail?.didCrash()} " +
                    "count=$renderProcessGoneCount; destroying " +
                    "this seat only, rebuild on next use")
                destroyWebView()
            }

            // B2 最小钩子：只应答本机 loopback 网关代理的 407，
            // 其他 host 的 HTTP auth 一律取消（fail-closed）。
            // 不碰脚本/确认逻辑。
            override fun onReceivedHttpAuthRequest(
                view: WebView?, handler: HttpAuthHandler?,
                host: String?, realm: String?,
            ) {
                val credential = GatewayB2Runtime.credential()
                if (host == "127.0.0.1" && credential != null &&
                    GatewayB2Runtime.isEnabled()
                ) {
                    handler?.proceed(credential.username, credential.password)
                } else {
                    handler?.cancel()
                }
            }
        }
        webViewRef = created
        Log.w(TAG, "webseat webview create " +
            "driverId=${resolved.driverId} " +
            "providerId=${resolved.providerId} " +
            "host=${hostOf(resolved.homeUrl)} " +
            "webViewId=${System.identityHashCode(created)}")
        webViewCreatedAtMs = monotonicMs()
        lastUseAtMs = webViewCreatedAtMs
        host.attachBackground(created)
        // B2 关开关重建：清覆盖后销毁本 WebView，下次取用重建，
        // 不自动降级直连复用旧页面。
        GatewayB2Runtime.registerRebuildCallback(rebuildCallback)
        // 首次加载生命周期入口（GPT 三轮 P1）：席位创建即加载
        // 主页一次，与登录探测分离；幂等靠 webViewRef 单例，
        // 重复初始化不重复导航。
        if (needsInitialLoad(created.url)) {
            // B2 加载门统一收口（round2）：全部入口经 gatedLoad。
            gatedLoad(created, resolved.homeUrl)
        }
        return created
    }

    /** 已创建的 WebView（不触发创建；删除席位摘除用）。 */
    fun existingWebView(): WebView? = webViewRef

    /** 主线程同步回收（手动激活前驱逐）：守 asking/
     * visible/已提交宽限（recycleForMemory 内）。 */
    fun recycleNowOnMain(reason: String): Boolean {
        if (askingNow || browserVisible ||
            existingWebView() == null
        ) return false
        val before = memoryRecycleCount
        recycleForMemory(reason)
        return memoryRecycleCount > before
    }

    /** Tear down this session's WebView (Activity onDestroy). */
    fun destroyWebView() {
        // 生命周期结束先注销重建回调（幂等）：即使 WebView 已销毁
        // 也不残留注册持有本 session；重建时 webViewOnMain 再注册。
        GatewayB2Runtime.unregisterRebuildCallback(rebuildCallback)
        val view = webViewRef ?: return
        webViewRef = null
        webViewCreatedAtMs = 0L
        // 冻结态随实例销毁清掉：重建的新 WebView 不能被
        // 旧冻结标记挡住心跳唤醒（解冻计数只记真实恢复）。
        memoryFrozen = false
        try { host.detach(view) } catch (_: Throwable) {}
        try { view.destroy() } catch (_: Throwable) {}
    }

    /** 显式 loadHome 默认算真实使用；纯 probe 路径
     * countsAsUse=false 不刷新闲置计时。 */
    fun loadHome(countsAsUse: Boolean = true) {
        val before = lastUseAtMs
        gatedLoad(webViewOnMain(), resolved.homeUrl)
        lastUseAtMs = if (countsAsUse) {
            monotonicMs()
        } else {
            before
        }
    }

    /**
     * B2 fail-closed 加载门统一收口（round2）：初始 load、loadHome、
     * navigateForAsk、reloadOrLoad 全部经此。开关开且代理覆盖未确认
     * 成功时拦截加载、暂停并销毁现有 WebView（绝不直连兜底），
     * 同时尝试补设置覆盖，成功后才对同一 WebView 补载。
     */
    private fun gatedLoad(view: WebView, url: String): Boolean {
        val decision = GatewayB2Runtime.loadDecision()
        if (GatewayB2LoadGate.guard(decision) { view.loadUrl(url) }) return true
        Log.w(TAG, "B2 load gate fail-closed, load blocked driverId=${resolved.driverId}")
        runCatching { view.stopLoading() }
        GatewayB2Runtime.ensureApplied { error ->
            if (error == null && webViewRef === view &&
                GatewayB2LoadGate.allows(GatewayB2Runtime.loadDecision())
            ) {
                view.loadUrl(url)
            } else if (webViewRef === view) {
                destroyWebView()
            }
        }
        return false
    }

    private fun gatedReload(view: WebView): Boolean {
        val decision = GatewayB2Runtime.loadDecision()
        if (GatewayB2LoadGate.guard(decision) { view.reload() }) return true
        Log.w(TAG, "B2 load gate fail-closed, reload blocked driverId=${resolved.driverId}")
        runCatching { view.stopLoading() }
        GatewayB2Runtime.ensureApplied { error ->
            if (error != null && webViewRef === view) destroyWebView()
        }
        return false
    }

    /** 首次加载生命周期（GPT 二轮 P1）：新建席位/应用重启后
     *  WebView 可能是 about:blank，此时加载主页一次；已在
     *  本站页面（含 conversation）绝不导航。探测与首次加载分离。 */
    // needsInitialLoad 见下方 companion object。

    /**
     * Wake one WebView on the main thread: resume the view and
     * its JS timers, tell it the network is available (a
     * screen-off renderer may otherwise defer fetches), and
     * re-apply the visibility shim to the current document.
     * Best-effort: a destroyed/frozen renderer must not throw
     * into callers — the eval timeouts stay the failure judge
     * and the full error goes to the log, never truncated.
     * Uses evaluateJavascript directly, so eval pre-wake can
     * never recurse into itself.
     */
    private fun wakeOnMain(view: WebView) {
        // 353 B2: geometry recovery gets its own try/catch.
        // A measure/layout failure (destroyed view, layout
        // traversal in progress) must only log — never skip
        // onResume/resumeTimers/network/wake script below,
        // or the geometry fallback upgrades into a wake
        // failure worse than 352.
        try {
            host.ensureGeometry(view)
        } catch (e: Exception) {
            Log.w(TAG, "tag=geometry_recovery ensureGeometry failed: " +
                "${e.javaClass.simpleName}: ${e.message}")
        }
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                view.setRendererPriorityPolicy(
                    WebView.RENDERER_PRIORITY_IMPORTANT, false)
            }
            view.onResume()
            if (memoryFrozen) {
                memoryFrozen = false
                memoryThawCount += 1
                Log.w(TAG, "renderer memory thaw " +
                    "driverId=${resolved.driverId} " +
                    "freezeCount=$memoryFreezeCount " +
                    "thawCount=$memoryThawCount " +
                    "priority=IMPORTANT")
            }
            view.resumeTimers()
            view.setNetworkAvailable(true)
            view.evaluateJavascript(WEB_SEAT_WAKE_SCRIPT, null)
        } catch (e: Exception) {
            Log.w(TAG, "wakeOnMain failed: " +
                "${e.javaClass.simpleName}: ${e.message}")
        }
    }

    /** Duty stopped: latch the ask keep-alive gate shut so a
     *  mid-ask duty stop ends periodic waking. Never creates
     *  a WebView and never restarts duty/poll/heartbeat. */
    fun onDutyStopped() {
        askKeepAliveGate.stopDuty()
    }

    /**
     * Run one ask with periodic screen-off keep-alive
     * (AskKeepAlivePolicy, 2 s): NAV through EXTRACT the
     * existing WebView is re-woken so page JS keeps executing
     * with the screen off. Both ask paths (Claude ask and
     * site askGeneric/askSiteLocked) funnel through here
     * inside askMutex, so there is exactly one keep-alive
     * loop per ask. Gate/lock/loop orchestration lives in
     * runAskKeepAliveWindow (unit-tested with a fake lock):
     * success, failure and cancellation all end the gate,
     * cancelAndJoin the loop, sample the terminal power
     * counts live, and close the ask-window lock.
     */
    private suspend fun <T> withAskKeepAlive(
        block: suspend () -> T,
    ): T {
        askingNow = true
        uiHidden = false
        lastUseAtMs = monotonicMs()
        try {
            return runAskKeepAliveWindow(
        gate = askKeepAliveGate,
        acquireLock = askWindowLock,
        hasExistingWebView = { existingWebView() != null },
        wake = { wakeWebView() },
        onLockAcquired = { windowLock ->
            // 352: power snapshot diag (counts only) so a
            // screen-off failure names its layer: device
            // idle, battery exemption, standby bucket,
            // FGS/duty/ask locks, WebView geometry.
            try {
                val viewCounts = withContext(Dispatchers.Main) {
                    val view = existingWebView()
                    mapOf(
                        "webview_present" to
                            if (view != null) 1 else 0,
                        "webview_w" to (view?.width ?: -1),
                        "webview_h" to (view?.height ?: -1),
                        "webview_shown" to
                            if (view?.isShown == true) 1 else 0,
                    )
                }
                diagStage(
                    WebSeatDiagEventType.HEALTH_RESULT,
                    "ask_power_snapshot",
                    counts = powerDiag() +
                        (windowLock?.counts() ?: emptyMap()) +
                        viewCounts +
                        ("engine_id" to engineId),
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "ask power snapshot failed: " +
                    "${e.javaClass.simpleName}: ${e.message}")
            }
        },
        onTerminal = { windowLock ->
            // Terminal power re-sample (counts only), read
            // live before the lock closes: an expiry
            // release mid-ask reads 0 here, not the
            // acquire-time snapshot.
            try {
                diagStage(
                    WebSeatDiagEventType.HEALTH_RESULT,
                    "ask_power_terminal",
                    counts = powerDiag() +
                        (windowLock?.counts() ?: emptyMap()) +
                        ("engine_id" to engineId),
                )
            } catch (_: Exception) { }
        },
        onDiagnostic = { Log.w(TAG, it) },
        block = block,
            )
        } finally {
            askingNow = false
            lastUseAtMs = monotonicMs()
            // 提问后超龄主动回收：下一问用新鲜渲染进程，
            // 不让长驻重型页 RSS 一路涨到 SIGTRAP。
            if (WebSeatRendererMemoryPolicy.shouldRecycleAfterAsk(
                    lastUseAtMs, webViewCreatedAtMs)
            ) {
                // WebView 销毁必须主线程；取消路径也须完成回收。
                withContext(
                    kotlinx.coroutines.NonCancellable +
                        Dispatchers.Main
                ) { recycleForMemory("after_ask_age") }
            }
        }
    }

    /**
     * 内存守卫动作（主线程外也可调，内部切主线程销毁/冻结）。
     * RECYCLE 只销毁本腿 WebView，下次提问/探测懒重建，
     * 登录态在系统 Cookie 仓不丢；FREEZE 暂停本页并降
     * 渲染优先级，唤醒时 wakeOnMain 恢复。正在提问永不动。
     */
    suspend fun applyMemoryAction(
        action: WebSeatRendererMemoryPolicy.Action,
        reason: String,
        force: Boolean = false,
    ) {
        if (action == WebSeatRendererMemoryPolicy.Action.NONE ||
            askingNow || existingWebView() == null
        ) return
        // holder 保护：健康门→claim 窗口不被心跳/压力回收
        // （CRITICAL/COMPLETE force 除外）；用户可见页不回收。
        if (browserVisible ||
            (!force && activationHolder)) {
            Log.w(TAG, "renderer memory skip " +
                "driverId=${resolved.driverId} reason=$reason " +
                "holder=$activationHolder " +
                "visible=$browserVisible")
            return
        }
        withContext(Dispatchers.Main) {
            if (askingNow || browserVisible ||
                (!force && activationHolder)
            ) return@withContext
            when (action) {
                WebSeatRendererMemoryPolicy.Action.RECYCLE ->
                    recycleForMemory(reason)
                WebSeatRendererMemoryPolicy.Action.FREEZE -> {
                    val view = existingWebView() ?: return@withContext
                    try {
                        if (Build.VERSION.SDK_INT >=
                            Build.VERSION_CODES.O
                        ) {
                            view.setRendererPriorityPolicy(
                                WebView.RENDERER_PRIORITY_WAIVED, true)
                        }
                        view.onPause()
                        memoryFrozen = true
                        memoryFreezeCount += 1
                        Log.w(TAG, "renderer memory freeze " +
                            "driverId=${resolved.driverId} " +
                            "reason=$reason " +
                            "freezeCount=$memoryFreezeCount " +
                            "priority=WAIVED")
                    } catch (e: Exception) {
                        Log.w(TAG, "memory freeze failed " +
                            "driverId=${resolved.driverId}: " +
                            "${e.javaClass.simpleName}: ${e.message}")
                    }
                }
                WebSeatRendererMemoryPolicy.Action.NONE -> Unit
            }
        }
    }

    /** 主线程回收本腿（调用方保证主线程或经 applyMemoryAction）。 */
    private fun recycleForMemory(reason: String) {
        if (existingWebView() == null || askingNow) return
        // 已提交未知宽限只挡交接/激活/闲置/超龄回收；
        // 退后台、内存警告、停用删除、trim 硬回收不挡。
        val hard = WebSeatRendererMemoryPolicy
            .isHardRecycleReason(reason)
        if (!hard && WebSeatRendererMemoryPolicy
                .inSubmittedUnknownGrace(
                    monotonicMs(), submittedUnknownAtMs)
        ) return
        memoryRecycleCount += 1
        val nowMs = monotonicMs()
        Log.w(TAG, "renderer memory recycle " +
            "driverId=${resolved.driverId} reason=$reason " +
            "host=${hostOf(resolved.homeUrl)} " +
            "webViewId=" +
            "${existingWebView()?.let { System.identityHashCode(it) }} " +
            "count=$memoryRecycleCount " +
            "webViewAgeMs=${nowMs - webViewCreatedAtMs} " +
            "idleMs=${nowMs - lastUseAtMs} " +
            "uiHidden=$uiHidden frozen=$memoryFrozen " +
            "webViewPackage=" + runCatching {
                WebView.getCurrentWebViewPackage()
                    ?.let { it.packageName + "/" + it.versionName }
            }.getOrNull() +
            "; rebuild on next use")
        destroyWebView()
    }

    /** 心跳扫闲置：超限回收并返回 true（本拍不再唤醒，
     * 否则刚回收又被唤醒逻辑误判）。 */
    suspend fun recycleIfIdle(): Boolean {
        if (activationHolder || browserVisible) return false
        // 已提交未知宽限过期：心跳回收并清标记，
        // 不等闲置 5 分钟。
        if (submittedUnknownAtMs > 0L &&
            !WebSeatRendererMemoryPolicy
                .inSubmittedUnknownGrace(
                    monotonicMs(), submittedUnknownAtMs) &&
            !askingNow && existingWebView() != null
        ) {
            submittedUnknownAtMs = 0L
            applyMemoryAction(
                WebSeatRendererMemoryPolicy.Action.RECYCLE,
                "submitted_unknown_expired")
            return existingWebView() == null
        }
        val action = WebSeatRendererMemoryPolicy.decide(
            nowMs = monotonicMs(),
            webViewCreatedAtMs = webViewCreatedAtMs,
            lastUseAtMs = lastUseAtMs,
            asking = askingNow,
            uiHidden = uiHidden,
        )
        if (action != WebSeatRendererMemoryPolicy.Action.RECYCLE) {
            return false
        }
        applyMemoryAction(action, if (uiHidden) "idle_ui_hidden" else "idle")
        return existingWebView() == null
    }

    private suspend fun evalString(script: String): String? {
        // 后台 WebView 渲染进程被冻结时 evaluateJavascript 的回调可能
        // 永不触发：加 10 秒超时，让调用方拿到 null 走重试，而不是
        // 把整个席位轮询协程永久挂死（一问一答全堵在这一条上）。
        val raw = withTimeoutOrNull(10_000) {
            withContext(Dispatchers.Main) {
                val view = webViewOnMain()
                // Pre-wake every eval (insert/send/confirm/
                // extract/health/probe alike): re-apply the
                // visibility shim to the current document and
                // resume timers before the script runs, so a
                // screen-off renderer is never asked to execute
                // while frozen. Wake script is queued first on
                // the same JS queue; wakeOnMain evaluates
                // directly, so this cannot recurse.
                wakeOnMain(view)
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
                // Pre-wake every eval (insert/send/confirm/
                // extract/health/probe alike): re-apply the
                // visibility shim to the current document and
                // resume timers before the script runs, so a
                // screen-off renderer is never asked to execute
                // while frozen. Wake script is queued first on
                // the same JS queue; wakeOnMain evaluates
                // directly, so this cannot recurse.
                wakeOnMain(view)
                suspendCancellableCoroutine<String?> { cont ->
                    view.evaluateJavascript(script) { value ->
                        if (cont.isActive) cont.resume(value)
                    }
                }
            }
        }
        return raw?.trim('"')?.toIntOrNull() ?: 0
    }

    /**
     * 发送确认后明确失焦（双端同口径）：页面输入框 blur + 原生
     * clearFocus，隐藏席位不许把软键盘留/带到宿主界面上。
     * 失焦失败不影响已确认的发送。
     */
    private suspend fun blurAfterSend() {
        evalString(WEB_SEAT_BLUR_SCRIPT)
        withContext(Dispatchers.Main) { webViewOnMain().clearFocus() }
    }

    /** 读最后一行 assistant 回复的正文（没有回复行时为空串）。 */
    private suspend fun lastAssistantText(): String {
        val raw = evalString(scripts.extract) ?: return ""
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
        val messagesKnown: Boolean = false,
        val path: String = "",
        val navTok: String = "",
        val visibleComposer: Boolean = false,
        val anyComposer: Boolean = false,
        // Send control present (any state); null = probe does
        // not report it (generic driver), never judged missing.
        val sendPresent: Boolean? = null,
        val innerWidth: Int = 0,
        val innerHeight: Int = 0,
        // 352 Claude login evidence (other drivers leave
        // defaults; never judged for them).
        val composerEnabled: Boolean = false,
        val loginForm: Boolean = false,
        val challenge: Boolean = false,
        // 355 Claude-only opt-in; other drivers leave
        // the default and are never judged by it.
        val limitPage: Boolean = false,
        val readyState: String = "",
        // 357 Claude rejection counts (other drivers
        // leave -1; never judged, diag only).
        val edsCount: Int = -1,
        val usableCount: Int = -1,
        val rejAriaDisabled: Int = -1,
        val rejInert: Int = -1,
        val rejAriaHidden: Int = -1,
        val rejHidden: Int = -1,
        val rejInlineDisplay: Int = -1,
        val rejInlineVisibility: Int = -1,
        val rejComputedDisplay: Int = -1,
        val rejComputedVisibility: Int = -1,
        // 360 GPT wcCeDom rejection counts (diag only).
        val gptRejDisabled: Int = -1,
        val gptRejReadOnly: Int = -1,
        val gptRejAriaDisabled: Int = -1,
        val gptRejExplicitHidden: Int = -1,
        val gptRejCssHidden: Int = -1,
        val gptCeTotal: Int = -1,
        val gptCeDom: Int = -1,
    ) {
        /** 357 HEALTH counts (shared by both HEALTH
         * emitters so the keys never drift). */
        fun claudeRejCounts(): Map<String, Int> = mapOf(
            "claude_eds" to edsCount,
            "claude_usable" to usableCount,
            "claude_rej_aria_disabled" to rejAriaDisabled,
            "claude_rej_inert" to rejInert,
            "claude_rej_aria_hidden" to rejAriaHidden,
            "claude_rej_hidden" to rejHidden,
            "claude_rej_inline_display" to rejInlineDisplay,
            "claude_rej_inline_visibility" to
                rejInlineVisibility,
            "claude_rej_computed_display" to
                rejComputedDisplay,
            "claude_rej_computed_visibility" to
                rejComputedVisibility,
        )

        /** 360 GPT HEALTH counts. */
        fun gptRejCounts(): Map<String, Int> = mapOf(
            "gpt_ce_total" to gptCeTotal,
            "gpt_ce_dom" to gptCeDom,
            "gpt_rej_disabled" to gptRejDisabled,
            "gpt_rej_readonly" to gptRejReadOnly,
            "gpt_rej_aria_disabled" to gptRejAriaDisabled,
            "gpt_rej_explicit_hidden" to
                gptRejExplicitHidden,
            "gpt_rej_css_hidden" to gptRejCssHidden,
        )
    }

    /**
     * Screen-off keep-alive wake (Funk 2026-12-19: only Gemini
     * lacked it, the other three seats answered screen-off).
     * The ask paths already wake the WebView at NAV
     * (onResume + resumeTimers), but the pre-claim health gate
     * probed a possibly frozen renderer: Gemini's Angular page
     * is throttled/frozen when occluded or screen-off, the
     * probe eval timed out, health read SOFT and no claim was
     * ever made, while GPT/Claude/Doubao probes still answered.
     * Wake before every probe and on every duty heartbeat beat
     * so all seats share the same screen-off liveness. The
     * visibility shim stops visibility-driven throttling in
     * the page itself; it is best-effort and never throws.
     */
    suspend fun wakeWebView() {
        // 内存冻结期间心跳/探测前唤醒不解冻：否则 MODERATE
        // 冻结 15 秒后就被心跳唤醒撤销，冻结形同虚设。
        // 真实使用（提问/健康探测的 evalString）经
        // wakeOnMain 明确恢复 IMPORTANT+onResume+
        // resumeTimers；提问中（askingNow）唤醒照常。
        if (memoryFrozen && !askingNow) return
        withContext(Dispatchers.Main) {
            // Existing WebView only: waking must never create
            // one (that would pull a resting seat back up).
            // 闲置回收后心跳唤醒不重建，懒重建只在下次
            // 提问/探测（evalString 取用时）。
            val view = existingWebView() ?: return@withContext
            wakeOnMain(view)
        }
    }

    /** Last probe snapshot for health diagnostics (351).
     * Cleared at healthGate start and whenever a probe returns
     * null/unparseable, so diagnostics never report a stale
     * snapshot as the current one. */
    /** 360: owning engine id (HEALTH geometry). */
    @Volatile var engineId: Int = -1
    @Volatile var lastProbe: Probe? = null
    /** When the last probeLogin finished (monotonic
     * elapsedRealtime ms, 0 = never) and how many polls it
     * took; heartbeat/health diagnostics report the age so
     * a stale loggedIn snapshot is visible. Monotonic, so
     * wall-clock jumps cannot fake/hide staleness. */
    @Volatile var lastProbeLoginAtMs: Long = 0L
    @Volatile var lastProbeLoginPolls: Int = 0
    /** 352 Claude three-state login verdict + reason code;
     * UNKNOWN merges over (never clears) a known state.
     * lastLoginStateAtMs is a monotonic stamp feeding the
     * 600 s UNKNOWN TTL. */
    @Volatile var lastLoginState: ClaudeLoginPolicy.State? = null
    @Volatile var lastLoginStateAtMs: Long = 0L
    @Volatile var lastLoginReasonCode: Int = -1

    suspend fun probe(): Probe? {
        // 后台 probe/probeLogin 不算真实使用：绝不刷新
        // lastUseAtMs，否则周期探测让闲置回收永不触发
        // （审查 daf896c6 P1）。真实使用只有提问
        // （withAskKeepAlive 起止刷新）。回收后 probe
        // 懒重建 WebView 会把 lastUse 设为创建时间，
        // 恢复为 probe 前旧值，不续命闲置期。
        val beforeUse = lastUseAtMs
        val hadView = existingWebView() != null
        try {
            wakeWebView()
            val parsed = parseProbe(evalString(scripts.probe))
            lastProbe = parsed
            return parsed
        } finally {
            if (!askingNow && !hadView &&
                existingWebView() != null
            ) {
                lastUseAtMs = beforeUse
            }
        }
    }

    /** 328: clear only the app-recorded failed-ask draft
     * before health/login checks. No marker = clear nothing. */
    suspend fun clearResidualDraft() {
        // 清理永不创建 WebView（启动峰值）：无页直接返回，
        // 草稿在提问前页面存活时再清。
        if (existingWebView() == null) return
        val owned = failedAskDraft ?: return
        val raw = evalString(WebSeatDraftScripts.clearIfOwned(owned)) ?: return
        try {
            val obj = JSONObject(raw)
            val cleared = obj.optBoolean("cleared", false)
            if (WebSeatDraftScripts.shouldDestroyMarker(
                    obj.optString("reason", ""), cleared)) {
                setFailedAskDraft(null)
            }
            if (cleared) {
                Log.i(TAG, "clearResidualDraft: cleared owned " +
                    obj.optInt("before", 0) + " chars")
            }
        } catch (_: Exception) { }
    }

    private fun setFailedAskDraft(value: String?) {
        failedAskDraft = value
        onFailedAskDraftChanged(value)
    }

    /** 启动清草稿过串行闸门：eval 会建 WebView 加载
     * 主页，四腿并发清草稿同样是启动峰值。 */
    suspend fun clearAnyResidualDraftGated() =
        withActivation("clearDraft") { clearAnyResidualDraft() }

    /** Clear any residual composer draft (startup / pre-type /
     * ask failure, Funk 2026-12-19) and drop the marker. */
    suspend fun clearAnyResidualDraft() {
        if (existingWebView() == null) {
            if (failedAskDraft != null) setFailedAskDraft(null)
            return
        }
        val raw = evalString(WebSeatDraftScripts.CLEAR_ANY)
        if (raw != null) {
            try {
                val obj = JSONObject(raw)
                if (obj.optInt("before", 0) > 0) {
                    Log.i(TAG, "clearAnyResidualDraft: before=" +
                        obj.optInt("before", 0) + " after=" +
                        obj.optInt("after", 0) + " cleared=" +
                        obj.optBoolean("cleared", false))
                }
            } catch (_: Exception) { }
        }
        if (failedAskDraft != null) setFailedAskDraft(null)
    }

    /** 当前浏览器登录态是否已登录本站（判据与 iOS 同口径）。 */
    suspend fun probeLogin(): Boolean =
        withActivation("probeLogin") { probeLoginLocked() }

    private suspend fun probeLoginLocked(): Boolean {
        clearResidualDraft()
        // Probe the CURRENT page only: never navigate away from
        // the user's conversation to check login state (GPT
        // review P1). Login state is judged from the current
        // href + composer, same criteria as before.
        var polls = 0
        fun finish(ok: Boolean): Boolean {
            lastProbeLoginPolls = polls
            lastProbeLoginAtMs = monotonicMs()
            return ok
        }
        var strongNegatives = 0
        var unknownStreak = 0
        repeat(20) {
            delay(
                if (unknownStreak > 0) {
                    ClaudeLoginPolicy.unknownBackoffMs(unknownStreak)
                } else {
                    500L
                },
            )
            polls += 1
            val st = probe()
            if (!resolved.usesClaudeDriver) {
                if (st != null &&
                    WebSeatHostPolicy.isSameSite(
                        resolved.homeUrl, st.href) &&
                    GenericSeatScripts.probeLooksLoggedIn(
                        st.href, st.composer)) {
                    return finish(true)
                }
                return@repeat
            }
            // 352 three-state: hidden composer is LOGGED_IN,
            // only login URL/form is LOGGED_OUT, probe null /
            // loading / challenge is UNKNOWN and keeps the
            // previous state instead of clearing it.
            val verdict = ClaudeLoginPolicy.classify(
                href = st?.href,
                anyComposer = st?.anyComposer == true,
                visibleComposer = st?.visibleComposer == true,
                loginForm = st?.loginForm == true,
                challenge = st?.challenge == true,
                readyState = st?.readyState ?: "",
                innerWidth = st?.innerWidth ?: 0,
                innerHeight = st?.innerHeight ?: 0,
                limitPage = st?.limitPage == true,
            )
            lastLoginReasonCode = verdict.reason.code
            lastLoginState = ClaudeLoginPolicy.merge(
                lastLoginState, verdict.state,
                previousAgeMs = ClaudeLoginPolicy.previousAgeMs(
                    lastLoginStateAtMs, monotonicMs()))
            if (verdict.state !=
                ClaudeLoginPolicy.State.UNKNOWN) {
                lastLoginStateAtMs = monotonicMs()
            }
            when (verdict.state) {
                ClaudeLoginPolicy.State.LOGGED_IN ->
                    return finish(true)
                ClaudeLoginPolicy.State.LOGGED_OUT -> {
                    unknownStreak = 0
                    strongNegatives += 1
                    if (strongNegatives >=
                        ClaudeLoginPolicy
                            .STRONG_NEGATIVE_EARLY_STOP) {
                        return finish(false)
                    }
                }
                ClaudeLoginPolicy.State.UNKNOWN -> {
                    if (verdict.strongNegative) {
                        strongNegatives += 1
                        if (strongNegatives >=
                            ClaudeLoginPolicy
                                .STRONG_NEGATIVE_EARLY_STOP) {
                            // probe_login_ok=0 must not leave
                            // a stale LOGGED_IN behind.
                            lastLoginState =
                                ClaudeLoginPolicy.State.UNKNOWN
                            return finish(false)
                        }
                    } else {
                        strongNegatives = 0
                    }
                    unknownStreak += 1
                }
            }
        }
        // Polls exhausted: a merged known state stands
        // (UNKNOWN never cleared it); only a definite
        // LOGGED_OUT, or never-known, reads false.
        return finish(
            lastLoginState == ClaudeLoginPolicy.State.LOGGED_IN)
    }

    enum class Health { OK, SOFT, HARD_LOGIN, HARD_BLOCKED }

    /**
     * 健康门（接单前自检，不导航、只探当前页）：坏席位不许抢答
     * 吃消息。OK = 站点可达、已登录、视口有真实尺寸；SOFT = 暂时
     * 态（页面未加载完、探针无回、视口为零待几何恢复），caller
     * 短退避后复查；HARD_* = 硬伤（登录页 / 地区不可用页）。
     */
    /** 353 B1: geometry layer counts for HEALTH_RESULT,
     * read on the main thread from the existing WebView
     * (never creates one). Empty when no WebView exists. */
    suspend fun geometryDiagCounts(): Map<String, Int> =
        try {
            withContext(Dispatchers.Main) {
                val view = existingWebView()
                    ?: return@withContext mapOf(
                        "engine_id" to engineId)
                host.geometryCounts(view) +
                    ("engine_id" to engineId)
            }
        } catch (e: Exception) {
            Log.w(TAG, "tag=geometry_recovery geometryDiagCounts failed: " +
                "${e.javaClass.simpleName}: ${e.message}")
            mapOf("engine_id" to engineId)
        }

    /** 353 B1: actively recover geometry on the main
     * thread (forced: page viewport zero is the trigger,
     * native size may be non-zero). Failure only logs. */
    private suspend fun recoverGeometryNow() {
        try {
            withContext(Dispatchers.Main) {
                val view = existingWebView()
                    ?: return@withContext
                host.ensureGeometry(view, force = true)
            }
        } catch (e: Exception) {
            Log.w(TAG, "tag=geometry_recovery recoverGeometryNow failed: " +
                "${e.javaClass.simpleName}: ${e.message}")
        }
    }

    suspend fun healthGate(): Health =
        withActivation("healthGate") { healthGateLocked() }

    private suspend fun healthGateLocked(): Health {
        // B1: diagnostics after this gate must describe THIS
        // gate's probe, never an older snapshot.
        lastProbe = null
        clearResidualDraft()
        if (!resolved.usesClaudeDriver) return genericHealthGate()
        var st = probe() ?: return Health.SOFT
        // 视口为零可能只是瞬时态（冻结刚恢复、分屏切换、键盘弹起）：
        // 隔 1.5 秒复采一次再定硬伤，防误杀慢设备（Claude 审查意见）。
        if (ClaudeSitePolicy.isClaudeSite(st.href)
            && !st.href.contains("app-unavailable-in-region")
            && !st.href.contains("/login")
            && (st.innerWidth <= 0 || st.innerHeight <= 0)
        ) {
            // 353 B1: self-heal first (forced geometry
            // recovery), then re-probe; passive waiting
            // alone never rebuilt the renderer viewport.
            val first = st
            st = WebSeatGeometryRecovery.recoverAndReprobe(
                first, first.innerWidth, first.innerHeight,
                recover = { recoverGeometryNow() },
                reprobe = {
                    delay(600)
                    probe()
                },
            ) ?: return Health.SOFT
        }
        val href = st.href
        if (href.contains("app-unavailable-in-region")) {
            return Health.HARD_BLOCKED
        }
        // 352: same three-state as probeLogin. Hidden
        // composer on the Claude site is OK to claim (the
        // ask flow re-verifies typing usability); UNKNOWN
        // (loading/challenge/layout-zero) is SOFT retry,
        // never a hard logout.
        val verdict = ClaudeLoginPolicy.classify(
            href = href,
            anyComposer = st.anyComposer,
            visibleComposer = st.visibleComposer,
            loginForm = st.loginForm,
            challenge = st.challenge,
            readyState = st.readyState,
            innerWidth = st.innerWidth,
            innerHeight = st.innerHeight,
            limitPage = st.limitPage,
        )
        lastLoginReasonCode = verdict.reason.code
        lastLoginState = ClaudeLoginPolicy.merge(
            lastLoginState, verdict.state,
            previousAgeMs = ClaudeLoginPolicy.previousAgeMs(
                lastLoginStateAtMs, monotonicMs()))
        if (verdict.state != ClaudeLoginPolicy.State.UNKNOWN) {
            lastLoginStateAtMs = monotonicMs()
        }
        return when (verdict.state) {
            ClaudeLoginPolicy.State.LOGGED_OUT -> Health.HARD_LOGIN
            ClaudeLoginPolicy.State.UNKNOWN -> Health.SOFT
            ClaudeLoginPolicy.State.LOGGED_IN ->
                if (st.innerWidth <= 0 || st.innerHeight <= 0) {
                    Health.SOFT
                } else {
                    Health.OK
                }
        }
    }

    /** 通用驱动健康门：同主机 + 有输入框 + 真实视口 = OK；登录路径 = 硬伤。 */
    private suspend fun genericHealthGate(): Health {
        fun hostOf(href: String): String = try {
            java.net.URI(href).host ?: ""
        } catch (e: Exception) {
            ""
        }
        val homeHost = hostOf(resolved.homeUrl)
        var st = probe() ?: return Health.SOFT
        fun loginish(href: String): Boolean =
            href.contains("/login") || href.contains("/signin") || href.contains("/auth")
        if (!loginish(st.href) && WebSeatHostPolicy.isSameSite(resolved.homeUrl, st.href) && st.composer &&
            (st.innerWidth <= 0 || st.innerHeight <= 0)
        ) {
            // 353 B1: first SOFT round already self-heals:
            // forced geometry recovery, then re-probe.
            val first = st
            st = WebSeatGeometryRecovery.recoverAndReprobe(
                first, first.innerWidth, first.innerHeight,
                recover = { recoverGeometryNow() },
                reprobe = {
                    delay(600)
                    probe()
                },
            ) ?: return Health.SOFT
        }
        // R4: invisible composer / blank / login bounce are
        // never OK; healthy still does not prove send ability.
        return when (WebSeatHealthPolicy.classify(
            href = st.href,
            sameSite = WebSeatHostPolicy.isSameSite(resolved.homeUrl, st.href),
            composer = st.composer,
            visibleComposer = st.visibleComposer,
            sendPresent = st.sendPresent,
            innerWidth = st.innerWidth,
            innerHeight = st.innerHeight,
        )) {
            WebSeatHealthPolicy.Health.OK -> Health.OK
            WebSeatHealthPolicy.Health.HARD_LOGIN -> Health.HARD_LOGIN
            WebSeatHealthPolicy.Health.HARD_BLOCKED -> Health.HARD_BLOCKED
            WebSeatHealthPolicy.Health.SOFT -> Health.SOFT
        }
    }

    private fun sameHost(a: String, b: String): Boolean {
        fun hostOf(href: String): String = try {
            java.net.URI(href).host ?: ""
        } catch (e: Exception) {
            ""
        }
        val ha = hostOf(a)
        return ha.isNotEmpty() && ha == hostOf(b)
    }

    private fun targetOkFor(st: Probe, target: String): Boolean =
        WebSeatVerifyPolicy.targetOk(
            usesClaudeDriver = resolved.usesClaudeDriver,
            target = target,
            path = st.path,
            messageCount = st.messageCount,
            sameSite = WebSeatHostPolicy.isSameSite(
                resolved.homeUrl, st.href),
            composer = st.composer,
            href = st.href,
            driverId = resolved.driverId,
            providerId = resolved.providerId,
            messagesKnown = st.messagesKnown,
        )

    /** Probe before navigating: already on the fresh target page
     * means skip the token + load entirely (see
     * [WebSeatVerifyPolicy.canSkipNavigation]). */
    private suspend fun alreadyOnFreshTarget(target: String): Boolean {
        if (WebSeatVerifyPolicy.effectiveTarget(target) != "new") return false
        val st = probe() ?: return false
        return WebSeatVerifyPolicy.canSkipNavigation(
            target = target,
            targetOk = targetOkFor(st, target),
            messageCount = st.messageCount,
            visibleComposer = st.visibleComposer,
        )
    }

    /** NAV step shared by the Claude and site flows. Returns the
     * stamp verifyPage checks against: planted on the old
     * document when we really navigate, or a never-planted unique
     * stamp when already on the fresh target page (so the token
     * gate passes while target/focus gates still run). */
    private suspend fun navigateForAsk(target: String, want: String): String {
        if (alreadyOnFreshTarget(target)) {
            Log.i(TAG, "ask NAV: already on fresh target, " +
                "skip navigation driverId=${resolved.driverId}")
            return "skip-" + java.util.UUID.randomUUID()
        }
        val stamp = "n" + System.currentTimeMillis() + "-" +
            java.util.UUID.randomUUID()
        evalString(WebSeatNavToken.script(stamp))
        withContext(Dispatchers.Main) { gatedLoad(webViewOnMain(), want) }
        return stamp
    }

    /** READY retry: reload() when already on the wanted URL so
     * the document (and any planted nav token) is really
     * replaced; loadUrl(want) otherwise. */
    private suspend fun reloadOrLoad(want: String) {
        val current = probe()?.href?.takeIf { it.isNotEmpty() }
            ?: withContext(Dispatchers.Main) { webViewOnMain().url }
        if (WebSeatVerifyPolicy.shouldReloadInsteadOfLoad(current, want)) {
            Log.i(TAG, "ask READY retry: reload same URL " +
                "driverId=${resolved.driverId}")
            withContext(Dispatchers.Main) { gatedReload(webViewOnMain()) }
        } else {
            withContext(Dispatchers.Main) { gatedLoad(webViewOnMain(), want) }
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
        repeat(30) { attempt ->
            if (attempt > 0) delay(400)
            val st = probe()
            if (st == null || !st.composer) {
                if (attempt % 5 == 4) {
                    Log.i(TAG, "verifyPage poll $attempt: no probe/composer " +
                        "target=$target driverId=${resolved.driverId}")
                }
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
                Log.i(TAG, "verifyPage poll $attempt: path=${st.path} msgs=${st.messageCount} msgsKnown=${st.messagesKnown} providerId=${resolved.providerId} visComposer=${st.visibleComposer} iw=${st.innerWidth} ih=${st.innerHeight} tokMatch=${st.navTok == navStamp} target=$target driverId=${resolved.driverId}")
            }
            if (st.navTok == navStamp) {
                streak = 0
                return@repeat
            }
            // Only Claude's fresh conversation is an empty /new;
            // dedicated site drivers (ChatGPT /, Gemini /app, …)
            // verify same-site + composer like generic. Demanding
            // /new from them made every channel @ die at READY.
            val ok = targetOkFor(st, target)
            if (ok) {
                streak += 1
                if (streak >= 2) {
                    val f = evalString(scripts.focusProbe)
                    val focusOk = try {
                        f != null && JSONObject(f).optBoolean("ok", false)
                    } catch (e: Exception) {
                        false
                    }
                    Log.i(TAG, "verifyPage focus ok=$focusOk " +
                        "target=$target driverId=${resolved.driverId}")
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
        onSubmitted: (suspend () -> Unit)? = null,
        marks: GenericAskMarks? = null,
        diagRef: WebSeatDiagRef? = null,
    ): Pair<String, String> = withActivation("ask") {
        askMutex.withLock {
            withAskKeepAlive {
                submittedUnknownAtMs = 0L
                val result = try { askLocked(
                    question, target,
                    onSubmitted = {
                        submittedUnknownAtMs = monotonicMs()
                        onSubmitted?.invoke()
                    },
                    marks, diagRef)
                } catch (t: Throwable) {
                    // 失败/取消退出时刷新宽限起算点：
                    // extract 超时常 >60s，从提交算宽限
                    // 早已过期。
                    if (submittedUnknownAtMs > 0L) {
                        submittedUnknownAtMs = monotonicMs()
                    }
                    throw t
                }
                // 成功提取=答完，清已提交未知标记。
                submittedUnknownAtMs = 0L
                result
            }
        }
    }

    private suspend fun askLocked(
        question: String,
        target: String,
        onSubmitted: (suspend () -> Unit)? = null,
        marks: GenericAskMarks? = null,
        diagRef: WebSeatDiagRef? = null,
    ): Pair<String, String> {
        val target = WebSeatVerifyPolicy.effectiveTarget(target)
        // Non-Claude seats (dedicated site drivers + generic) run
        // the candidate flow matching their site Spec formats;
        // only Claude runs the claude.ai row flow below.
        if (resolved.askFlow == WebSeatAskFlow.SITE) {
            val outcome = askSiteLocked(
                question, target, onSubmitted, marks, diagRef)
            return Pair(outcome.text, outcome.href)
        }
        val want = if (target == "new") resolved.homeUrl else target
        var phase = "NAV"
        var phaseStarted = System.currentTimeMillis()
        var diagTerminalEmitted = false
        fun markPhase(name: String) {
            phase = name
            phaseStarted = System.currentTimeMillis()
            diagTerminalEmitted = false
        }
        fun diagTerminal(
            type: WebSeatDiagEventType,
            outcome: String,
            counts: Map<String, Int> = emptyMap(),
            errorCode: String? = null,
        ) {
            diagTerminalEmitted = true
            diagStage(type, outcome, counts,
                System.currentTimeMillis() - phaseStarted, errorCode, diagRef)
        }
        val started = System.currentTimeMillis()
        fun trace(message: String) {
            Log.i(TAG, "ask[$phase] $message (+${System.currentTimeMillis() - started}ms)")
        }
        try {
            // NAV：唤醒后台 WebView（渲染进程可能被系统降频/冻结），
            // 给旧文档打导航标记，再加载目标页。
            withContext(Dispatchers.Main) {
                wakeOnMain(webViewOnMain())
            }
            val navStamp = navigateForAsk(target, want)
            trace("navigation done want=$want")

            // READY：新文档 + 目标页特征 + 输入框真能拿到焦点。
            markPhase("READY")
            if (!verifyPage(target, navStamp)) {
                reloadOrLoad(want)
                if (!verifyPage(target, navStamp)) {
                    throw WebSeatException("页面未就绪（新文档/目标页/焦点校验未通过）。")
                }
            }
            trace("page verified")

            clearAnyResidualDraft()
            val beforeUsers = evalInt(ClaudeSeatScripts.USER_COUNT)
            val beforeCount = evalInt(ClaudeSeatScripts.ASSISTANT_COUNT)
            // 发送前最后一行回复的快照：新回复的判定以「最后一行变了」
            // 为准，而不是「第 N 行」——新对话导航落定前行数会瞬时变化，
            // 按下标取行会读错行甚至永远读不到（私聊不回的实测根因）。
            val beforeLast = lastAssistantText()

            // TYPE：可见输入框 + 选区置末尾 + insertText，读回核对。
            markPhase("TYPE")
            val insRaw = evalString(scripts.insert(question))
                ?: throw WebSeatException("打字无回值（页面无响应）。")
            val ins = try {
                JSONObject(insRaw)
            } catch (e: Exception) {
                throw WebSeatException("打字回值异常（$insRaw）。")
            }
            Log.i(TAG, "typeDiag typed=${ins.optInt("typed", -1)} " +
                "composer_len=${ins.optInt("composer_len", -1)} " +
                "send_disabled=${ins.optBoolean("send_disabled", true)} " +
                "diag=${ins.optJSONObject("diag")}")
            if (!ins.optBoolean("ok", false)) {
                throw WebSeatException("打字未生效（$insRaw）。")
            }
            // Register ownership only after insert readback ok
            // (exact when the driver reports it): a failed insert
            // must leave no marker behind (GPT 328 re-review).
            if (!ins.has("exact") || ins.optBoolean("exact", false)) {
                setFailedAskDraft(question)
            }
            trace("typed ${ins.optInt("typed", 0)} chars")
            diagTerminal(
                WebSeatDiagEventType.TYPE_RESULT, "ok",
                mapOf(
                    "typed_chars" to ins.optInt("typed", 0),
                    "composer_len" to ins.optInt("composer_len", -1),
                    "question_chars" to question.length,
                ),
            )

            // SEND：轮询等发送按钮出现且可用再点（按钮要在编辑器
            // 状态被页面接受后才亮）；实在没有按钮，用原生真实
            // 回车事件兜底——合成 KeyboardEvent 是 untrusted，
            // 站点可以忽略，245 版正是拿它当唯一兜底。
            markPhase("SEND")
            var sent = false
            var tries = 0
            while (!sent && tries < 10) {
                val r = evalString(scripts.send)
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
                // 兜底回车不得重抢宿主焦点：只投键、不 requestFocus。
                withContext(Dispatchers.Main) {
                    dispatchEnterWithoutFocus(webViewOnMain())
                }
                trace("send fell back to native enter")
            }
            diagTerminal(
                WebSeatDiagEventType.SEND_RESULT,
                if (sent) "ok" else "fallback",
                mapOf("tries" to tries),
            )

            // CONFIRM：发送成功的硬证据——新对话网址变 /chat/…、
            // 用户消息多一条、或输入框被清空，三者居一。都没有就
            // 重发一次，再没有就如实报「发送未确认」，与 EXTRACT
            // 的「发出去了但没取回」彻底分开。
            markPhase("CONFIRM")
            if (!confirmSent(beforeUsers, expectPathChange = target == "new")) {
                evalString(scripts.send)
                if (!confirmSent(beforeUsers, expectPathChange = target == "new")) {
                    throw WebSeatException("发送未确认（网址未变、用户消息未增加、输入框未清空）。")
                }
            }
            setFailedAskDraft(null)
            trace("send confirmed")
            diagTerminal(WebSeatDiagEventType.CONFIRM_RESULT, "ok")
            blurAfterSend()
            // 已确认提交：立刻通知平台落「已提交」标记——之后本机
            // 就算被冻结、租约过期，别的设备也不许接手重复提问。
            onSubmitted?.invoke()

            // EXTRACT：新回复 = 发送后新出现的 assistant 行（行数
            // 变多或最后一行与快照不同），且停止按钮消失、正文
            // 连续两次轮询不变。
            markPhase("EXTRACT")
            var lastText = ""
            var stable = 0
            var href = want
            var extractPolls = 0
            repeat(80) {
                extractPolls += 1
                delay(3000)
                val raw = evalString(scripts.extract) ?: return@repeat
                val obj = try {
                    JSONObject(raw)
                } catch (e: Exception) {
                    return@repeat
                }
                val count = obj.optInt("count", 0)
                val rowText = obj.optString("text", "")
                val stop = obj.optBoolean("stop", false)
                val h = obj.optString("href", "")
                Log.i(TAG, "claudeExtract count=$count users=${obj.optInt("users", -1)} level=${obj.optString("level", "")} stop=$stop diag=${obj.optJSONObject("diag")}")
                if (h.isNotEmpty()) href = h
                val candidate =
                    if (rowText.isNotEmpty() && (count > beforeCount || rowText != beforeLast)) rowText else ""
                if (candidate.isNotEmpty() && candidate == lastText && !stop) {
                    stable += 1
                    if (stable >= 2) {
                        diagTerminal(
                            WebSeatDiagEventType.EXTRACT_RESULT, "ok",
                            mapOf(
                                "polls" to extractPolls,
                                "reply_chars" to candidate.length,
                                "rows" to count,
                            ),
                        )
                        return Pair(candidate, href)
                    }
                } else {
                    stable = 0
                }
                if (candidate.isNotEmpty()) lastText = candidate
            }
            if (lastText.isNotEmpty()) {
                diagTerminal(
                    WebSeatDiagEventType.EXTRACT_RESULT, "ok",
                    mapOf(
                        "polls" to extractPolls,
                        "reply_chars" to lastText.length,
                    ),
                )
                return Pair(lastText, href)
            }
            diagTerminal(
                WebSeatDiagEventType.EXTRACT_RESULT, "unknown",
                mapOf("polls" to extractPolls),
                errorCode = "extract_timeout",
            )
            throw WebSeatException("等待回复超时。")
        } catch (e: CancellationException) {
            diagAskFailure(phase, diagTerminalEmitted, phaseStarted,
                "cancelled", e, diagRef)
            throw e
        } catch (e: Exception) {
            diagAskFailure(phase, diagTerminalEmitted, phaseStarted,
                "fail", e, diagRef)
            if (phase != "EXTRACT") {
                clearAnyResidualDraft()
            }
            val health = healthSummary()
            Log.e(TAG, "ask failed phase=$phase health=$health", e)
            if (e is WebSeatException) {
                throw WebSeatException("[$phase] ${e.message}｜页面：$health")
            }
            throw WebSeatException("[$phase] ${e.javaClass.simpleName}：${e.message}｜页面：$health")
        }
    }

    /** 发送确认探针轮询（见 ClaudeSeatScripts.CONFIRM 的判据）。 */
    private suspend fun confirmSent(beforeUsers: Int, expectPathChange: Boolean): Boolean {
        // Fail closed on a templated confirm (Gemini
        // placeholders): the raw script must never be
        // evaluated unsubstituted. Claude's confirm has no
        // placeholders and is unaffected.
        val confirmScript = scripts.rawConfirmOrNull()
        if (confirmScript == null) {
            Log.w(TAG, "confirmSent: confirm script carries " +
                "unsubstituted placeholders, refusing raw eval")
            return false
        }
        repeat(6) {
            delay(1500)
            val raw = evalString(confirmScript) ?: return@repeat
            val obj = try {
                JSONObject(raw)
            } catch (e: Exception) {
                return@repeat
            }
            if (expectPathChange && obj.optString("path", "").startsWith("/chat/")) return true
            if (obj.optInt("users", 0) > beforeUsers) return true
            if (obj.optBoolean("composerEmpty", false)) return true
        }
        return false
    }

    /** 失败时的页面体检摘要（一行；进日志，也进失败通知）。 */
    private suspend fun healthSummary(): String {
        val raw = try {
            evalString(scripts.health)
        } catch (e: Exception) {
            null
        } ?: return "体检无回值"
        val obj = try {
            JSONObject(raw)
        } catch (e: Exception) {
            return raw.take(160)
        }
        return "href=${obj.optString("href", "?")} vis=${obj.optString("vis", "?")} " +
            "focus=${obj.optBoolean("focus", false)} ${obj.optInt("iw", 0)}x${obj.optInt("ih", 0)} " +
            "eds=${obj.optInt("eds", 0)} body=${obj.optString("body", "").take(80)}"
    }

    data class ExtractSnapshot(
        val stop: Boolean,
        val candidates: List<String>,
        val href: String,
        val users: Int = 0,
        val rows: Int = 0,
        val path: String = "",
        val level: String = "",
        val anchors: String = "",
        val diag: String = "",
        val stopStrong: Boolean = false,
        val stopBtn: Boolean = false,
        val generatingSr: Boolean = false,
        val net: String = "",
        val sample: String = "",
        val emptyPolls: Int = WebSeatAskPolicy.STRUCTURE_EMPTY_POLLS,
        val stallPolls: Int = WebSeatAskPolicy.STALL_DISABLED,
        val convBytes: Int = 0,
        val convHeaders: Int = 0,
        val streamGenerate: Int = 0,
        val anchorCounts: Map<String, Int> = emptyMap(),
    )

    /** 354r N3: sorted-key JSON (policy, unit-tested). */
    private fun sortedJson(value: Any?): String =
        WebSeatAskPolicy.sortedJson(value)

    /** 抽取当前页面的候选消息块（通用驱动）。 */
    private suspend fun extractCandidates(): ExtractSnapshot? {
        val raw = evalString(scripts.extract) ?: return null
        val obj = try {
            JSONObject(raw)
        } catch (e: Exception) {
            return null
        }
        val arr = obj.optJSONArray("candidates")
        val list = mutableListOf<String>()
        if (arr != null) {
            for (i in 0 until arr.length()) list.add(arr.optString(i))
        }
        return ExtractSnapshot(
            stop = obj.optBoolean("stop", false),
            candidates = list,
            href = obj.optString("href", ""),
            users = obj.optInt("users", 0),
            rows = obj.optInt("rows", list.size),
            path = obj.optString("path", ""),
            level = obj.optString("level", ""),
            anchors = obj.optJSONObject("anchors")
                ?.let { sortedJson(it) } ?: "",
            diag = obj.optJSONObject("diag")
                ?.let { sortedJson(it) } ?: "",
            stopStrong = obj.optBoolean("stopStrong", false),
            stopBtn = obj.optBoolean("stopBtn", false),
            generatingSr = obj.optBoolean("generatingSr", false),
            net = obj.optJSONObject("net")
                ?.let { sortedJson(it) } ?: "",
            sample = obj.optJSONObject("sample")
                ?.let { sortedJson(it) } ?: "",
            emptyPolls = obj.optInt(
                "emptyPolls", WebSeatAskPolicy.STRUCTURE_EMPTY_POLLS)
                .takeIf { it > 0 }
                ?: WebSeatAskPolicy.STRUCTURE_EMPTY_POLLS,
            stallPolls = obj.optInt(
                "stallPolls", WebSeatAskPolicy.STALL_DISABLED)
                .takeIf { it > 0 }
                ?: WebSeatAskPolicy.STALL_DISABLED,
            convBytes = obj.optJSONObject("net")
                ?.optInt("convBytes", 0) ?: 0,
            convHeaders = obj.optJSONObject("net")
                ?.optInt("convHeaders", 0) ?: 0,
            streamGenerate = obj.optJSONObject("net")
                ?.optInt("streamGenerate", 0) ?: 0,
            anchorCounts = obj.optJSONObject("anchors")?.let { a ->
                listOf("turns","dataTurn","mainMd","srOnly","srAsst","srUser","mainKids","articles","recvRows","modelRows","userRows","bodyKids","probe362","raf_count","raf_age_ms")
                    .associateWith { a.optInt(it, -1) }
            } ?: emptyMap(),
        )
    }

    /**
     * 站点候选流程提问（通用驱动与八家专用驱动共用）：与
     * Claude 流程同为六阶段纪律，但每阶段只用本席位脚本集
     * （站点 Spec）的格式——confirm 读 blocks、extract 读
     * candidates，回复靠候选块 + 挑选器判定（新出现的那块），
     * 完成靠「停止控件消失 + 正文连稳两次」。阶段标记经
     * [marks] 读回给实测门。askGeneric 保留为实测验证入口名。
     */
    suspend fun askGeneric(
        question: String,
        target: String,
        onSubmitted: (suspend () -> Unit)? = null,
        marks: GenericAskMarks? = null,
        diagRef: WebSeatDiagRef? = null,
    ): GenericAskOutcome = withActivation("askGeneric") {
        askMutex.withLock {
            withAskKeepAlive {
                submittedUnknownAtMs = 0L
                val result = try { askSiteLocked(question,
                    WebSeatVerifyPolicy.effectiveTarget(target),
                    onSubmitted = {
                        submittedUnknownAtMs = monotonicMs()
                        onSubmitted?.invoke()
                    },
                    marks, diagRef)
                } catch (t: Throwable) {
                    if (submittedUnknownAtMs > 0L) {
                        submittedUnknownAtMs = monotonicMs()
                    }
                    throw t
                }
                submittedUnknownAtMs = 0L
                result
            }
        }
    }

    private suspend fun askSiteLocked(
        question: String,
        target: String,
        onSubmitted: (suspend () -> Unit)? = null,
        marks: GenericAskMarks? = null,
        diagRef: WebSeatDiagRef? = null,
    ): GenericAskOutcome {
        val want = if (target == "new") resolved.homeUrl else target
        var phase = "NAV"
        var phaseStarted = System.currentTimeMillis()
        var diagTerminalEmitted = false
        fun markPhase(name: String) {
            phase = name
            phaseStarted = System.currentTimeMillis()
            diagTerminalEmitted = false
        }
        fun diagTerminal(
            type: WebSeatDiagEventType,
            outcome: String,
            counts: Map<String, Int> = emptyMap(),
            errorCode: String? = null,
        ) {
            diagTerminalEmitted = true
            diagStage(type, outcome, counts,
                System.currentTimeMillis() - phaseStarted, errorCode, diagRef)
        }
        try {
            withContext(Dispatchers.Main) {
                wakeOnMain(webViewOnMain())
            }
            val navStamp = navigateForAsk(target, want)

            markPhase("READY")
            if (!verifyPage(target, navStamp)) {
                reloadOrLoad(want)
                if (!verifyPage(target, navStamp)) {
                    throw WebSeatException("页面未就绪（新文档/目标页/焦点校验未通过）。")
                }
            }
            clearAnyResidualDraft()
            val beforeSnap = extractCandidates()
            val before = beforeSnap?.candidates ?: emptyList()
            val beforeUsers = beforeSnap?.users ?: 0
            val beforeRows = beforeSnap?.rows ?: before.size
            val beforePath = beforeSnap?.path ?: ""
            // 354r: pre-send StreamGenerate baseline (null
            // when the snapshot failed -> fail-closed).
            val beforeStreamGenerate = beforeSnap?.streamGenerate

            markPhase("TYPE")
            val insRaw = evalString(scripts.insert(question))
                ?: throw WebSeatException("打字无回值（页面无响应）。")
            val ins = try {
                JSONObject(insRaw)
            } catch (e: Exception) {
                throw WebSeatException("打字回值异常（$insRaw）。")
            }
            Log.i(TAG, "typeDiag typed=${ins.optInt("typed", -1)} " +
                "composer_len=${ins.optInt("composer_len", -1)} " +
                "send_disabled=${ins.optBoolean("send_disabled", true)} " +
                "diag=${ins.optJSONObject("diag")}")
            if (!ins.optBoolean("ok", false)) {
                throw WebSeatException("打字未生效（$insRaw）。")
            }
            // Register ownership only after insert readback ok
            // (exact when the driver reports it): a failed insert
            // must leave no marker behind (GPT 328 re-review).
            if (!ins.has("exact") || ins.optBoolean("exact", false)) {
                setFailedAskDraft(question)
            }
            diagTerminal(
                WebSeatDiagEventType.TYPE_RESULT, "ok",
                if (resolved.providerId == "gemini") {
                    // 351: distinguish send missing/disabled/
                    // Quill-unreachable on the next probe;
                    // other seats' counts unchanged.
                    mapOf(
                        "typed_chars" to ins.optInt("typed", 0),
                        "composer_len" to ins.optInt("composer_len", -1),
                        "question_chars" to question.length,
                        "send_ready" to
                            if (ins.optBoolean("sendReady", false)) 1 else 0,
                        "send_count" to
                            (ins.optJSONObject("diag")?.optInt("send", -1) ?: -1),
                        "quill_reachable" to
                            if (ins.optBoolean("quill_reachable", false)) 1 else 0,
                        "quill_len" to ins.optInt("quill_len", -1),
                    ) + WebSeatDiagPolicy
                        .GEMINI_DIAG_COUNT_KEYS
                        .mapNotNull { key ->
                            ins.optJSONObject("geminiDiag")
                                ?.takeIf { it.has(key) }
                                ?.let { key to it.optInt(key, -1) }
                        }.toMap()
                } else {
                    mapOf(
                        "typed_chars" to ins.optInt("typed", 0),
                        "composer_len" to ins.optInt("composer_len", -1),
                        "question_chars" to question.length,
                    )
                },
            )

            markPhase("SEND")
            var clicked = false
            var sendTries = 0
            var lastSendResult: String? = null
            var lastSendCounts: Map<String, Int> = emptyMap()
            while (!clicked && sendTries < 10) {
                val parsed = WebSeatDiagPolicy.parseSendResult(
                    evalString(scripts.send))
                lastSendResult = parsed.first
                if (parsed.second.isNotEmpty()) {
                    lastSendCounts = parsed.second
                }
                if (lastSendResult == "clicked") {
                    clicked = true
                    break
                }
                sendTries += 1
                delay(300)
            }
            if (!clicked) {
                val parsed = WebSeatDiagPolicy.parseSendResult(
                    evalString(scripts.sendEnter))
                lastSendResult = parsed.first
                if (parsed.second.isNotEmpty()) {
                    lastSendCounts = parsed.second
                }
            }
            diagTerminal(
                WebSeatDiagEventType.SEND_RESULT,
                if (clicked) "ok" else "fallback",
                if (resolved.providerId == "gemini") {
                    // 351: resync before/after + setText + the
                    // last send/enter return, so a disabled-send
                    // round says which leg actually failed.
                    mapOf("tries" to sendTries) + lastSendCounts +
                        ("last_send_result" to
                            WebSeatDiagPolicy.sendResultCode(lastSendResult))
                } else {
                    mapOf("tries" to sendTries)
                },
            )

            markPhase("CONFIRM")
            // Last parsed confirm evidence, for diagnostics
            // below. Unparsed polls leave it untouched;
            // never seen = present=false, which never
            // retries.
            var lastComposerPresent = false
            var lastComposerEmpty = false
            var lastUsers = beforeUsers
            var lastUserMatch = false
            var lastGenerating = false
            var lastQlBlank = false
            var lastStreamGenerate = 0
            var lastComposerLen = -1
            var lastHook = -1
            var lastXhr = -1
            var lastXhrNative = -1
            var lastFetchTotal = -1
            var lastXhrOpenTotal = -1
            var lastConfirmFresh = false
            var lastConfirmState =
                GeminiConfirmPolicy.State.SUBMITTING
            var retryAttempts = 0
            val confirmed: Boolean
            if (resolved.providerId == "gemini") {
                // 352 Gemini confirm + re-send loop
                // (runGeminiConfirmLoop, unit-tested with a
                // fake host): strong user-node confirmation
                // only, SENT_UNCERTAIN never re-sends, at
                // most two re-sends (enter, then send), and
                // a fresh snapshot immediately before every
                // re-send click vetoes stale-cache retries.
                val outcome = runGeminiConfirmLoop(
                    beforeUsers = beforeUsers,
                    beforeStreamGenerate = beforeStreamGenerate,
                    evalConfirm = {
                        evalString(scripts.confirmFor(
                            question, beforeUsers))
                    },
                    resend = { attempt ->
                        if (attempt == 1) {
                            evalString(scripts.sendEnter)
                        } else {
                            evalString(scripts.send)
                        }
                    },
                    onPoll = { polls, snap ->
                        // Counts only in the log: confirm raw
                        // may carry page-derived fields,
                        // never text.
                        Log.i(TAG, "confirmPoll polls=$polls " +
                            "users=${snap.users} " +
                            "beforeUsers=$beforeUsers " +
                            "present=${snap.composerPresent} " +
                            "empty=${snap.composerEmpty} " +
                            "userMatch=${snap.userMatch} " +
                            "generating=${snap.generating}")
                    },
                )
                confirmed = outcome.confirmed
                lastConfirmState = outcome.state
                lastComposerPresent =
                    outcome.snapshot.composerPresent
                lastComposerEmpty = outcome.snapshot.composerEmpty
                lastUsers = outcome.snapshot.users
                lastUserMatch = outcome.snapshot.userMatch
                lastGenerating = outcome.snapshot.generating
                lastQlBlank = outcome.snapshot.qlBlank
                lastStreamGenerate =
                    outcome.snapshot.streamGenerate
                lastComposerLen = outcome.snapshot.composerLen
                lastHook = outcome.snapshot.hook
                lastXhr = outcome.snapshot.xhr
                lastXhrNative = outcome.snapshot.xhrNative
                lastFetchTotal = outcome.snapshot.fetchTotal
                lastXhrOpenTotal =
                    outcome.snapshot.xhrOpenTotal
                lastConfirmFresh = outcome.fresh
                retryAttempts = outcome.resends
            } else {
                // Every other seat keeps the single-confirm
                // behaviour: 12 polls, site evidence only.
                var ok = false
                var confirmPolls = 0
                while (!ok && confirmPolls < 12) {
                    delay(500)
                    confirmPolls += 1
                    val raw = evalString(
                        scripts.confirmFor(question, beforeUsers))
                        ?: continue
                    val obj = try {
                        JSONObject(raw)
                    } catch (_: Exception) {
                        continue
                    }
                    lastComposerPresent =
                        obj.optBoolean("composerPresent", false)
                    lastComposerEmpty =
                        obj.optBoolean("composerEmpty", false)
                    lastUsers = obj.optInt("users", 0)
                    lastUserMatch =
                        obj.optBoolean("userMatch", false)
                    lastGenerating =
                        obj.optBoolean("generating", false)
                    lastQlBlank = obj.optBoolean("qlBlank", false)
                    // Counts only in the log: confirm raw may
                    // carry page-derived fields, never text.
                    Log.i(TAG, "confirmPoll polls=$confirmPolls " +
                        "users=$lastUsers beforeUsers=$beforeUsers " +
                        "present=$lastComposerPresent " +
                        "empty=$lastComposerEmpty " +
                        "userMatch=$lastUserMatch " +
                        "generating=$lastGenerating")
                    val confirmPath = obj.optString("path", "")
                    val pathChanged = target == "new" &&
                        confirmPath.isNotEmpty() &&
                        confirmPath != beforePath
                    ok = WebSeatAskPolicy.confirmOk(
                        beforeBlocks = before.size,
                        beforeUsers = beforeUsers,
                        blocks = obj.optInt("blocks", 0),
                        users = lastUsers,
                        composerEmpty = lastComposerEmpty,
                        pathChanged = pathChanged,
                    )
                }
                confirmed = ok
            }
            if (!confirmed) {
                diagTerminal(
                    WebSeatDiagEventType.CONFIRM_RESULT, "fail",
                    mapOf(
                        "composer_present" to if (lastComposerPresent) 1 else 0,
                        "composer_empty" to if (lastComposerEmpty) 1 else 0,
                        "retry_attempts" to retryAttempts,
                        "confirm_state" to if (resolved.providerId == "gemini") lastConfirmState.code else -1,
                        "users" to lastUsers,
                        "before_users" to beforeUsers,
                        "user_match" to if (lastUserMatch) 1 else 0,
                        "generating" to if (lastGenerating) 1 else 0,
                        "ql_blank" to if (lastQlBlank) 1 else 0,
                        "stream_generate" to lastStreamGenerate,
                        "stream_generate_before" to
                            (beforeStreamGenerate ?: -1),
                        "stream_generate_delta" to
                            if (beforeStreamGenerate == null) -1
                            else lastStreamGenerate -
                                beforeStreamGenerate,
                        "users_delta" to (lastUsers - beforeUsers),
                        "composer_len" to lastComposerLen,
                        "snapshot_fresh" to
                            if (lastConfirmFresh) 1 else 0,
                        "send_tries" to sendTries,
                        "hook" to lastHook,
                        "xhr" to lastXhr,
                        "xhr_native" to lastXhrNative,
                        "fetch_total" to lastFetchTotal,
                        "xhr_open_total" to lastXhrOpenTotal,
                    ),
                    errorCode = "confirm_unproven",
                )
                throw WebSeatException("发送未确认（无新用户行、网址未变、无新消息块、输入框未清空）。")
            }
            diagTerminal(
                WebSeatDiagEventType.CONFIRM_RESULT, "ok",
                mapOf(
                    "retry_attempts" to retryAttempts,
                    "confirm_state" to if (resolved.providerId == "gemini") lastConfirmState.code else -1,
                    "users" to lastUsers,
                    "before_users" to beforeUsers,
                    "user_match" to if (lastUserMatch) 1 else 0,
                    "generating" to if (lastGenerating) 1 else 0,
                    "ql_blank" to if (lastQlBlank) 1 else 0,
                    "stream_generate" to lastStreamGenerate,
                    "composer_len" to lastComposerLen,
                    "send_tries" to sendTries,
                    "hook" to lastHook,
                    "xhr" to lastXhr,
                    "xhr_native" to lastXhrNative,
                    "fetch_total" to lastFetchTotal,
                    "xhr_open_total" to lastXhrOpenTotal,
                ),
            )
            setFailedAskDraft(null)
            marks?.sendConfirmed = true
            blurAfterSend()
            onSubmitted?.invoke()

            markPhase("EXTRACT")
            var lastPick = ""
            var stable = 0
            var emptyStreak = 0
            var lastStopVisible = false
            var lastSnapRows = -1
            var noProgressPolls = 0
            var lastProgressSig = ""
            val stallGate =
                WebSeatAskPolicy.StallRefreshGate()
            var href = want
            // Slow generation waits (stop visible); a partial
            // reply is never returned as final (326).
            for (poll in 1..WebSeatAskPolicy.EXTRACT_MAX_POLLS) {
                delay(WebSeatAskPolicy.EXTRACT_POLL_MS)
                val snap = extractCandidates()
                lastStopVisible = snap?.stop ?: false
                lastSnapRows = snap?.rows ?: -1
                if (snap != null && snap.href.isNotEmpty()) href = snap.href
                stallGate.observe(resolved.providerId, href)
                val pick = snap?.let {
                    GenericReplyPicker.pickReply(
                        before, it.candidates, question, beforeRows, it.rows)
                }
                if (pick != null) {
                    marks?.replyExtracted = true
                    emptyStreak = 0
                    if (GenericReplyPicker.isSettled(lastPick, pick, snap.stop)) {
                        stable += 1
                    } else {
                        stable = 0
                    }
                    lastPick = pick
                } else {
                    stable = 0
                    // 354: weak stop evidence no longer
                    // shields the structure verdict.
                    if (snap != null && !snap.stopStrong) {
                        emptyStreak += 1
                    } else if (snap?.stopStrong == true) {
                        emptyStreak = 0
                    }
                }
                // 354 no-progress signature: rows, anchors,
                // candidate lengths and net bytes. Any
                // change resets the watchdog.
                val progressSig = if (snap == null) "" else
                    WebSeatAskPolicy.progressSignature(
                        rows = snap.rows, users = snap.users,
                        anchors = snap.anchors,
                        candidateLengths =
                            snap.candidates.map { it.length },
                        convBytes = snap.convBytes,
                        convHeaders = snap.convHeaders)
                noProgressPolls =
                    WebSeatAskPolicy.noProgressPolls(
                        pickEmpty = pick == null,
                        rows = snap?.rows ?: Int.MAX_VALUE,
                        beforeRows = beforeRows,
                        signature = progressSig,
                        lastSignature = lastProgressSig,
                        current = noProgressPolls)
                if (progressSig.isNotEmpty()) {
                    lastProgressSig = progressSig
                }
                val decision = WebSeatAskPolicy.extractDecision(
                    pickEmpty = pick == null,
                    stopVisible = snap?.stop ?: false,
                    stableCount = stable,
                    emptyStreak = emptyStreak,
                    poll = poll,
                    structureEmptyPolls = snap?.emptyPolls
                        ?: WebSeatAskPolicy.STRUCTURE_EMPTY_POLLS,
                    stopStrong = snap?.stopStrong ?: false,
                    noProgressPolls = noProgressPolls,
                    stallPolls = snap?.stallPolls
                        ?: WebSeatAskPolicy.STALL_DISABLED,
                )
                Log.i(TAG, WebSeatAskPolicy.extractDiag(
                    poll = poll,
                    rows = snap?.rows ?: -1,
                    candidates = snap?.candidates?.size ?: -1,
                    lastCandidateLength =
                        snap?.candidates?.lastOrNull()?.length ?: 0,
                    picked = pick != null,
                    stopVisible = snap?.stop ?: false,
                    stable = stable,
                    href = href,
                    decision = decision,
                    level = snap?.level ?: "",
                    anchors = snap?.anchors ?: "",
                ) + " diag=${snap?.diag ?: ""} stopStrong=${snap?.stopStrong} stopBtn=${snap?.stopBtn} generatingSr=${snap?.generatingSr} noProgress=$noProgressPolls net=${snap?.net ?: ""} sample=${snap?.sample ?: ""}")
                when (decision) {
                    WebSeatAskPolicy.ExtractDecision.SETTLED -> {
                        marks?.completionObserved = true
                        diagTerminal(
                            WebSeatDiagEventType.EXTRACT_RESULT, "ok",
                            mapOf(
                                "polls" to poll,
                                "reply_chars" to lastPick.length,
                                "rows" to (snap?.rows ?: -1),
                                "candidates" to (snap?.candidates?.size ?: -1),
                            ) + (snap?.anchorCounts?.filterKeys { it.startsWith("raf_") }
                                ?: emptyMap()),
                        )
                        return GenericAskOutcome(
                            text = lastPick, href = href,
                            sendConfirmed = true, extractOk = true, completionOk = true,
                        )
                    }
                    WebSeatAskPolicy.ExtractDecision.STALLED_NO_ASSISTANT -> {
                        // 354r2: gate allows one soft
                        // refresh of the same conversation
                        // URL, never a re-send; a failed
                        // refresh navigation is terminal-
                        // unknown (submitted state kept).
                        if (stallGate.onStalled(
                                resolved.providerId, href) ==
                            WebSeatAskPolicy.StallRefreshGate
                                .Action.REFRESH_ONCE) {
                            noProgressPolls = 0
                            lastProgressSig = ""
                            emptyStreak = 0
                            Log.i(TAG, "extract stalled_no_assistant: soft refresh once href=$href")
                            try {
                                reloadOrLoad(href)
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: Exception) {
                                stallGate.markNavigationFailed()
                                diagTerminal(
                                    WebSeatDiagEventType.EXTRACT_RESULT, "unknown",
                                    mapOf(
                                        "polls" to poll,
                                        "rows" to (snap?.rows ?: -1),
                                        "no_progress_polls" to noProgressPolls,
                                        "refresh_nav_failed" to 1,
                                    ),
                                    errorCode = "stalled_no_assistant",
                                )
                                throw WebSeatException(
                                    "回复流未起来：软刷新导航失败（stalled_no_assistant，结果未知）。")
                            }
                        } else {
                            diagTerminal(
                                WebSeatDiagEventType.EXTRACT_RESULT, "unknown",
                                mapOf(
                                    "polls" to poll,
                                    "rows" to (snap?.rows ?: -1),
                                    "no_progress_polls" to noProgressPolls,
                                    "stop_visible" to
                                        if (lastStopVisible) 1 else 0,
                                    "stop_strong" to
                                        if (snap?.stopStrong == true) 1 else 0,
                                ),
                                errorCode = "stalled_no_assistant",
                            )
                            throw WebSeatException(
                                "回复流未起来：无 assistant 行且页面无进展（stalled_no_assistant，结果未知）。")
                        }
                    }
                    WebSeatAskPolicy.ExtractDecision.STRUCTURE_CHANGED -> {
                        diagTerminal(
                            WebSeatDiagEventType.EXTRACT_RESULT, "fail",
                            mapOf(
                                "polls" to poll,
                                "rows" to (snap?.rows ?: -1),
                                "candidates" to (snap?.candidates?.size ?: -1),
                                "empty_streak" to emptyStreak,
                                "stop_visible" to
                                    if (lastStopVisible) 1 else 0,
                            ) + (snap?.anchorCounts ?: emptyMap()),
                            errorCode = "structure_changed",
                        )
                        throw WebSeatException(
                            "页面结构变化：已确认提交，但抽不到回复行（选择器失效）。")
                    }
                    WebSeatAskPolicy.ExtractDecision.TIMEOUT_UNKNOWN -> {
                        diagTerminal(
                            WebSeatDiagEventType.EXTRACT_RESULT, "unknown",
                            mapOf(
                                "polls" to poll,
                                "rows" to lastSnapRows,
                                "empty_streak" to emptyStreak,
                                "stop_visible" to
                                    if (lastStopVisible) 1 else 0,
                            ),
                            errorCode = "extract_timeout",
                        )
                        throw WebSeatException(
                            "等待回复超时（结果未知，不发半成品）。")
                    }
                    WebSeatAskPolicy.ExtractDecision.WAIT -> Unit
                }
            }
            diagTerminal(
                WebSeatDiagEventType.EXTRACT_RESULT, "unknown",
                mapOf(
                    "polls" to WebSeatAskPolicy.EXTRACT_MAX_POLLS,
                    "rows" to lastSnapRows,
                    "empty_streak" to emptyStreak,
                    "stop_visible" to if (lastStopVisible) 1 else 0,
                ),
                errorCode = "extract_timeout",
            )
            throw WebSeatException("等待回复超时（结果未知，不发半成品）。")
        } catch (e: CancellationException) {
            diagAskFailure(phase, diagTerminalEmitted, phaseStarted,
                "cancelled", e, diagRef)
            throw e
        } catch (e: Exception) {
            diagAskFailure(phase, diagTerminalEmitted, phaseStarted,
                "fail", e, diagRef)
            if (phase != "EXTRACT") {
                clearAnyResidualDraft()
            }
            val health = healthSummary()
            Log.e(TAG, "askSite failed phase=$phase health=$health", e)
            if (e is WebSeatException) {
                throw WebSeatException("[$phase] ${e.message}｜页面：$health")
            }
            throw WebSeatException("[$phase] ${e.javaClass.simpleName}：${e.message}｜页面：$health")
        }
    }

    /** 实测验证一轮：一次真实提问，阶段标记即三项实测门。 */
    suspend fun runGenericVerification(
        question: String,
        marks: GenericAskMarks,
    ): GenericAskOutcome = askGeneric(question, "new", null, marks)

    companion object {
        /** 纯判定：空白页才首次加载，conversation 绝不导航。 */
        fun needsInitialLoad(url: String?): Boolean =
            url.isNullOrBlank() || url == "about:blank"

        /** Parse one probe return; null/unparseable stays null
         * (the caller stores it as lastProbe, clearing any
         * stale snapshot instead of reporting it as current). */
        fun parseProbe(raw: String?): Probe? {
            if (raw.isNullOrBlank()) return null
            val obj = try {
                JSONObject(raw)
            } catch (e: Exception) {
                return null
            }
            return Probe(
                href = obj.optString("href", ""),
                composer = obj.optBoolean("composer", false),
                messageCount = obj.optInt("msgs", 0),
                messagesKnown = obj.optBoolean("msgsKnown", false),
                path = obj.optString("path", ""),
                navTok = obj.optString("tok", ""),
                visibleComposer = obj.optBoolean("visComposer", false),
                anyComposer = obj.optBoolean("anyComposer", false),
                sendPresent = if (obj.has("sendPresent")) {
                    obj.optBoolean("sendPresent", false)
                } else {
                    null
                },
                innerWidth = obj.optInt("iw", 0),
                innerHeight = obj.optInt("ih", 0),
                composerEnabled =
                    obj.optBoolean("composerEnabled", false),
                loginForm = obj.optBoolean("loginForm", false),
                challenge = obj.optBoolean("challenge", false),
                limitPage =
                    obj.optBoolean("limitPage", false),
                readyState = obj.optString("readyState", ""),
                edsCount = obj.optInt("edsCount", -1),
                usableCount = obj.optInt("usableCount", -1),
                rejAriaDisabled =
                    obj.optInt("rejAriaDisabled", -1),
                rejInert = obj.optInt("rejInert", -1),
                rejAriaHidden =
                    obj.optInt("rejAriaHidden", -1),
                rejHidden = obj.optInt("rejHidden", -1),
                rejInlineDisplay =
                    obj.optInt("rejInlineDisplay", -1),
                rejInlineVisibility =
                    obj.optInt("rejInlineVisibility", -1),
                rejComputedDisplay =
                    obj.optInt("rejComputedDisplay", -1),
                rejComputedVisibility =
                    obj.optInt("rejComputedVisibility", -1),
                gptRejDisabled =
                    obj.optInt("gptRejDisabled", -1),
                gptRejReadOnly =
                    obj.optInt("gptRejReadOnly", -1),
                gptRejAriaDisabled =
                    obj.optInt("gptRejAriaDisabled", -1),
                gptRejExplicitHidden =
                    obj.optInt("gptRejExplicitHidden", -1),
                gptRejCssHidden =
                    obj.optInt("gptRejCssHidden", -1),
                gptCeTotal = obj.optInt("gptCeTotal", -1),
                gptCeDom = obj.optInt("gptCeDom", -1),
            )
        }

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
    /** 机主在平台上的 Agent 编号（规范化见 OwnerIdentity）。 */
    ownerAgentId: String = "app",
    /** Agent 登记表（席位镜像成可选对话方用）；未注入时不镜像。 */
    private val agentStore: wherevercode.agent.core.agent.AgentStore? = null,
) {
    private val ownerAgentId: String = OwnerIdentity.normalize(ownerAgentId)
    /** Monotonic per-engine instance id for diagnostics. */
    val engineId: Int = newEngineId()

    @Volatile
    var running: Boolean = false
        private set

    /** 360r B1: once superseded (or host destroyed) this
     * instance is retired forever: a delayed lifecycle
     * callback from the old Activity must never supersede
     * the new engine or reclaim duty. */
    @Volatile
    private var retired: Boolean = false

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val sessions = mutableMapOf<String, WebSeatSession>()
    /** 全引擎共享串行激活闸门：四腿重型加载/提问排队，
     * 存活 WebView 上限 1（激活时回收其他非提问腿）。 */
    private val activationGate = WebSeatActivationGate()
    private val loops = mutableMapOf<String, Job>()
    // Independent 15 s heartbeat per seat (SeatHeartbeat.kt):
    // decoupled from the poll/answer loop so a long answering
    // round can never starve freshness past the 45 s line.
    private val heartbeatJobs = mutableMapOf<String, Job>()
    val heartbeatTrackers = mutableMapOf<String, SeatHeartbeatTracker>()
    /** Last explicit heartbeat diagnostic per seat (never silent). */
    val heartbeatDiagnostics = mutableMapOf<String, String>()
    /** Last recorded heartbeat-diag state per seat: the diag
     * event fires only on state change, not every 15 s beat. */
    private val heartbeatDiagStates = mutableMapOf<String, String>()
    private val runtimes = mutableMapOf<String, SeatRuntime>()

    val statuses = mutableMapOf<String, WebSeatStatus>()
    /** Login health apart from duty status (needsVerify != unhealthy). */
    private val loggedInSeats = mutableSetOf<String>()
    var onStatusesChanged: (() -> Unit)? = null

    /**
     * Duty vs host-foreground lifecycle (SeatHeartbeat.kt): the
     * heartbeat is owned by duty + the foreground service, not by
     * the Activity. Backgrounding the host (screen off) keeps
     * poll and heartbeat running; [stopDuty] ends both.
     */
    private val dutyLifecycle = SeatDutyLifecycle()

    /**
     * 阶段诊断上报器（350）：事件先落 [WebSeatStore.diagDir]
     * 持久队列，批量 POST /api/open/v1/webseat-diag（席位令牌
     * 只进请求头），失败保留续传。本地平台端点不上传（进程内
     * 平台没有诊断路由），队列保留等切回远程平台再传。
     * record 永不抛错、永不联网；flush 只在轮询循环里异步触发，
     * 不阻塞认领/回帖。
     */
    private val diagReporter: WebSeatDiagReporter by lazy {
        val http = UrlConnectionPlatformHttpClient()
        WebSeatDiagReporter(
            queue = WebSeatDiagQueue(store.diagDir),
            endpointProvider = {
                endpointProvider()
                    .takeUnless { LocalPlatform.isLocalEndpoint(it) }
                    .orEmpty()
            },
            // 事件 seat_id 是平台席位身份（effectivePlatformAgentId，
            // 服务端按令牌归属校验 reporter==seat）；令牌按本机
            // 实例 seatId 存，这里按身份反查实例再取令牌。
            bearerProvider = { wireSeatId ->
                store.listSeats().firstOrNull {
                    it.effectivePlatformAgentId == wireSeatId ||
                        it.seatId == wireSeatId
                }?.let { store.loadToken(it.seatId) }
            },
            sender = { url, bearer, body -> http.postJson(url, bearer, body) },
            screenStateProvider = { store.screenState() },
            retryAfterMsOf = { (it as? PlatformHttpException)?.retryAfterMs },
        )
    }

    /** 记一条脱敏阶段事件（编号/计数/耗时，无原文无 cookie）。 */
    private fun diag(
        seat: WebSeatRecord,
        type: WebSeatDiagEventType,
        outcome: String = "unknown",
        channelId: String? = null,
        messageId: String? = null,
        claimState: String? = null,
        errorCode: String? = null,
        durationMs: Long? = null,
        counts: Map<String, Int> = emptyMap(),
    ) {
        diagReporter.record(
            type = type,
            // 线上 seat_id 用平台席位身份，不用本机实例 id：
            // 服务端校验 reporter（令牌归属）== seat，实例 id
            // 会被当不存在的席位整条拒绝。
            seatId = seat.effectivePlatformAgentId,
            providerId = seat.effectiveProviderId,
            driverId = seat.effectiveDriverId,
            outcome = outcome,
            channelId = channelId,
            messageId = messageId,
            claimState = claimState,
            errorCode = errorCode,
            durationMs = durationMs,
            counts = counts,
        )
    }

    /** 会话层 TYPE/SEND/CONFIRM/EXTRACT 事件的席位上下文绑定。 */
    private fun diagSinkFor(seat: WebSeatRecord): WebSeatDiagSink =
        WebSeatDiagSink { type, outcome, counts, durationMs, errorCode, ref ->
            diag(
                seat, type, outcome,
                channelId = ref?.channelId,
                messageId = ref?.messageId,
                errorCode = errorCode,
                durationMs = durationMs,
                counts = counts,
            )
        }

    /** HEALTH event at probeLogin end (runSeat start +
     * refreshLogin): result, poll count and the last probe
     * snapshot class, so a stale loggedIn snapshot behind a
     * healthy=false heartbeat is provable from diagnostics. */
    private fun diagProbeLogin(
        seat: WebSeatRecord,
        session: WebSeatSession,
        ok: Boolean,
    ) {
        val st = session.lastProbe
        diag(
            seat, WebSeatDiagEventType.HEALTH_RESULT,
            outcome = if (ok) "probe_login_ok" else "probe_login_fail",
            counts = mapOf(
                "engine_id" to engineId,
                "probe_login_ok" to if (ok) 1 else 0,
                "probe_polls" to session.lastProbeLoginPolls,
                "probe_null" to if (st == null) 1 else 0,
                "href_class" to WebSeatDiagPolicy.hrefClass(st?.href),
                "composer" to if (st?.composer == true) 1 else 0,
                "any_composer" to if (st?.anyComposer == true) 1 else 0,
                // 352 three-state evidence (counts/codes only):
                // login_state 1=in 2=out 3=unknown -1=none,
                // reason per ClaudeLoginPolicy.Reason.code,
                // ready_state 1=loading 2=interactive
                // 3=complete 0=other/none.
                "vis_composer" to
                    if (st?.visibleComposer == true) 1 else 0,
                "composer_enabled" to
                    if (st?.composerEnabled == true) 1 else 0,
                "login_form" to if (st?.loginForm == true) 1 else 0,
                "challenge" to if (st?.challenge == true) 1 else 0,
                "limit_page" to
                    if (st?.limitPage == true) 1 else 0,
                "ready_state" to when (st?.readyState) {
                    "loading" -> 1
                    "interactive" -> 2
                    "complete" -> 3
                    else -> 0
                },
                "login_state" to when (session.lastLoginState) {
                    ClaudeLoginPolicy.State.LOGGED_IN -> 1
                    ClaudeLoginPolicy.State.LOGGED_OUT -> 2
                    ClaudeLoginPolicy.State.UNKNOWN -> 3
                    null -> -1
                },
                "login_reason" to session.lastLoginReasonCode,
                "inner_w" to (st?.innerWidth ?: -1),
                "inner_h" to (st?.innerHeight ?: -1),
            ) + (st?.claudeRejCounts() ?: emptyMap()) +
                (st?.gptRejCounts() ?: emptyMap()),
        )
    }

    /** 异步 flush 诊断队列（节流/退避在 reporter 内）。 */
    private fun flushDiagAsync() {
        scope.launch {
            runCatching { diagReporter.flushIfDue() }
            val rejected = diagReporter.lastRejectedCount
            if (rejected > 0) {
                Log.w("WebSeatEngine",
                    "webseat diag batch rejected=$rejected (dropped)")
            }
        }
    }

    /**
     * 认领并记 CLAIM_SUBMITTED/CLAIM_RESULT（含 Claude 席位）。
     * 异常原样上抛，调用方纪律不变。
     */
    private fun claimWithDiag(
        seat: WebSeatRecord,
        transport: PlatformChannelMcpTransport,
        channelId: String,
        messageId: String,
        instance: String,
        probeOnly: Boolean = false,
    ): PlatformChannelMcpTransport.ClaimResult {
        val probeCount = mapOf("probe_only" to if (probeOnly) 1 else 0)
        diag(
            seat, WebSeatDiagEventType.CLAIM_SUBMITTED,
            outcome = "submitted",
            channelId = channelId, messageId = messageId,
            counts = probeCount,
        )
        return try {
            val result = transport.claimMessage(
                channelId, messageId, instance, probeOnly = probeOnly)
            diag(
                seat, WebSeatDiagEventType.CLAIM_RESULT,
                outcome = "ok",
                channelId = channelId, messageId = messageId,
                claimState = result.state,
                counts = probeCount + ("attempts" to result.attempts),
            )
            result
        } catch (e: Exception) {
            diag(
                seat, WebSeatDiagEventType.CLAIM_RESULT,
                outcome = "fail",
                channelId = channelId, messageId = messageId,
                errorCode = WebSeatDiagSanitize.errorCodeOf(e),
                counts = probeCount,
            )
            throw e
        }
    }

    /**
     * 回帖前查已有回帖防重复：用现有 agent_channel_messages
     * 接口读触发消息之后的消息，已有本席位（含 canonical id）
     * 未撤回回复且分片数齐才跳过重发。查失败 fail-open 到
     * effectKey 幂等，绝不吞回复。
     */
    private fun alreadyRepliedOnServer(
        seat: WebSeatRecord,
        runtime: SeatRuntime,
        transport: PlatformChannelMcpTransport,
        channelId: String,
        messageId: String,
        expectedChunks: Int,
    ): Boolean {
        val refs = try {
            transport.fetchMessages(
                channelId, limit = 100, afterId = messageId,
            ).map { WebSeatReplyRef(it.replyTo, it.agentId, it.recalled, it.source) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w("WebSeatEngine",
                "reply dedup check failed, fall back to effectKey", e)
            return false
        }
        val selfIds = setOfNotNull(
            seat.effectivePlatformAgentId, runtime.canonicalAgentId,
            seat.seatId,
        )
        return WebSeatReplyDedup.alreadyReplied(
            refs, messageId, selfIds, expectedChunks)
    }

    val dutyActive: Boolean get() = dutyLifecycle.dutyActive
    val hostForeground: Boolean get() = dutyLifecycle.hostForeground

    companion object {
        /**
         * The engine currently on duty, so the foreground service
         * (AgentService.onDestroy) can stop duty heartbeat and
         * report resting before releasing its wake lock, without
         * the Activity being alive. Registered in [start],
         * unregistered in [stopDuty].
         */
        @Volatile
        private var dutyEngine: WebSeatEngine? = null
        /** Highest engineId that has ever owned duty. An older
         * instance can never (re)claim duty after a newer one
         * owned it, even once dutyEngine is released to null:
         * a delayed callback from a destroyed Activity must
         * not revive duty after the owner stopped. */
        @Volatile
        private var highestDutyEngineId: Int = 0
        private var nextEngineIdSeq: Int = 0
        private fun newEngineId(): Int = synchronized(this) {
            nextEngineIdSeq += 1
            nextEngineIdSeq
        }

        private const val FINAL_HEARTBEAT_TIMEOUT_MS = 3_000L

        /** 360r B1 test/diagnostic seam: current duty
         * owner instance id, null when nobody owns duty. */
        internal fun currentDutyEngineId(): Int? =
            dutyEngine?.engineId

        fun stopDutyFromService() {
            dutyEngine?.stopDuty()
        }

        /** True only while an enabled, tokened seat is on duty. */
        fun hasDutySeatFromService(): Boolean {
            val engine = dutyEngine ?: return false
            if (!engine.dutyActive) return false
            return try {
                engine.seats().any { it.enabled && engine.store.hasToken(it.seatId) }
            } catch (t: Throwable) {
                false
            }
        }
    }

    /** 席位详情用：每个席位身份在平台登记的设备实例（按 seatId 分组缓存）。 */
    val instances = mutableMapOf<String, List<PlatformChannelMcpTransport.SeatInstanceInfo>>()
    val activeInstances =
        mutableMapOf<String, PlatformChannelMcpTransport.SeatActiveInstanceInfo>()

    /** 拉取该席位身份的全部设备实例（平台仅允许看自己的）。 */
    fun refreshInstances(seat: WebSeatRecord) {
        if (!store.hasToken(seat.seatId)) return
        val transport = transportFor(seat)
        scope.launch {
            val list = runCatching { transport.seatInstances() }.getOrNull() ?: return@launch
            val active = runCatching { transport.seatActiveInstance() }.getOrNull()
            var changed = false
            // A live duty instance proves any persisted duty-set
            // error stale (322: instance_offline stayed on the
            // seat page while this device was online + on duty).
            if (list.any { it.isActive && it.state == "online" }) {
                val fresh = freshSeat(seat)
                if (fresh.dutyError.isNotBlank()) {
                    fresh.dutyError = ""
                    fresh.dutyErrorAtEpochSeconds = 0
                    store.saveSeat(fresh)
                    changed = true
                }
            }
            if (instances[seat.seatId] != list) {
                instances[seat.seatId] = list
                changed = true
            }
            if (active != null && activeInstances[seat.seatId] != active) {
                activeInstances[seat.seatId] = active
                changed = true
            }
            if (changed) notifyChanged()
        }
    }

    /** Persist every duty-set outcome (success clears, failure
     * records message + time) so it survives restart. */
    private fun persistDutyOutcome(seat: WebSeatRecord, error: String?) {
        val fresh = freshSeat(seat)
        fresh.dutyError = error ?: ""
        fresh.dutyErrorAtEpochSeconds =
            if (error == null) 0 else System.currentTimeMillis() / 1000
        store.saveSeat(fresh)
    }

    fun setDuty(
        seat: WebSeatRecord,
        instanceId: String?,
        onDone: ((String?) -> Unit)? = null,
    ) {
        val appTransport = appTransportProvider()
        if (appTransport == null) {
            val error = "未连接平台，无法设置当值设备。"
            persistDutyOutcome(seat, error)
            notifyChanged()
            onDone?.invoke(error)
            return
        }
        scope.launch {
            val error = try {
                appTransport.seatSetActiveInstance(seat.effectivePlatformAgentId, instanceId)
                null
            } catch (e: Exception) {
                e.message ?: "设置当值失败"
            }
            persistDutyOutcome(seat, error)
            refreshInstances(seat)
            notifyChanged()
            onDone?.invoke(error)
        }
    }

    private data class PendingChannelReply(
        val chunks: List<String>,
        val claimVersion: Int,
        val href: String,
        val effectiveRoot: String,
    )

    private class SeatRuntime {
        val cursors = mutableMapOf<String, String?>()
        val threads = mutableMapOf<String, String>()
        val msgRoot = mutableMapOf<String, String>()
        val attempts = mutableMapOf<String, Int>()
        val softRounds = mutableMapOf<String, Int>()
        var dmChannels: Set<String> = emptySet()
        // Direct-DM outcomes generated but not yet fully posted
        // (reply or failure notice): retry only the post with
        // the same effectKeys, never re-ask the page.
        val pendingDirect = DirectDmPending()
        // Channel replies generated but not yet fully posted:
        // retry only the post (same effectKeys + claim fields),
        // never re-ask the page (326).
        val pendingChannel = mutableMapOf<String, PendingChannelReply>()
        var channelMemberIds: Map<String, Set<String>> = emptyMap()
        // Canonical seat id as the server knows this token (322 merge:
        // gpt-web token -> chatgpt seat). Refreshed from
        // seat_get_active_instance; null until first successful read.
        var canonicalAgentId: String? = null
    }

    fun sessionFor(seat: WebSeatRecord): WebSeatSession =
        sessions.getOrPut(seat.seatId) {
            val resolved = store.resolvedSite(seat) ?: ResolvedWebSeatSite(
                driverId = seat.effectiveDriverId,
                displayName = seat.effectiveDisplayName,
                homeUrl = seat.site?.homeUrl ?: seat.effectiveHomeUrl ?: "about:blank",
                loginUrl = seat.site?.homeUrl ?: seat.effectiveHomeUrl ?: "about:blank",
                mentionHandles = listOf(
                    "@${seat.effectiveDisplayName}",
                    "@${seat.effectivePlatformAgentId}", "@所有人",
                ),
                platformAgentId = seat.effectivePlatformAgentId,
                isCustom = seat.customSiteId != null,
            )
            WebSeatSession(
                seat, host, resolved,
                store.scriptSet(resolved.driverId),
                onFailedAskDraftChanged = { draft ->
                    val fresh = freshSeat(seat)
                    fresh.failedAskDraft = draft ?: ""
                    store.saveSeat(fresh)
                },
                diag = diagSinkFor(seat),
                powerDiag = { store.powerDiagCounts() },
                askWindowLock = { store.acquireAskWindowLock() },
                activationGate = activationGate,
                onActivate = { evictOtherSessions(seat.seatId) },
            ).also { it.engineId = engineId }
        }

    fun seats(): List<WebSeatRecord> = store.listSeats()

    /** 存活上限 1：某腿激活时回收其他非提问腿的 WebView
     * （登录态在 Cookie 仓，@ 到时串行重建）。正在提问
     * 的腿永不动（applyMemoryAction 内 asking 守卫）。 */
    private suspend fun evictOtherSessions(exceptSeatId: String) {
        // 激活腿尚未建页、另一腿存活时 live=1 也必须
        // 驱逐，否则激活腿新建后两腿同活破上限1。
        val live = sessions.values.count {
            it.existingWebView() != null
        }
        if (sessions.none {
                it.key != exceptSeatId &&
                    it.value.existingWebView() != null
            }) return
        Log.w("WebSeatEngine", "webseat serial evict " +
            "except=$exceptSeatId liveWebViews=$live " +
            "waiting=${activationGate.waitingCount}")
        sessions.entries
            .filter { it.key != exceptSeatId }
            .forEach { (_, session) ->
                runCatching {
                    session.applyMemoryAction(
                        WebSeatRendererMemoryPolicy.Action.RECYCLE,
                        "serial_activation")
                }
            }
    }

    /** 用户手动打开某腿浏览器前：回收其他非提问腿，
     * 手动页同样不与值班腿同开重型 SPA。 */
    fun prepareManualActivation(seat: WebSeatRecord) {
        // 手动打开即真实需求：清封死标记；同步回收其他
        // 非提问腿后再返回，防手动页与值班腿同活竞态。
        sessions[seat.seatId]?.clearSealedOff()
        sessions.entries
            .filter { it.key != seat.seatId }
            .forEach { (_, session) ->
                runCatching {
                    session.recycleNowOnMain(
                        "serial_activation")
                }
            }
    }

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
        if (running || retired) return
        // An older instance never claims after a newer owner,
        // even if duty was released (dutyEngine == null).
        if (engineId < highestDutyEngineId) return
        val previous = dutyEngine
        // 360r B1: an older instance can never steal duty
        // back from a newer owner (delayed start callback
        // from a destroyed Activity). Only a newer engine
        // supersedes an older one.
        if (previous != null && previous !== this &&
            previous.engineId > engineId) return
        if (previous != null && previous !== this) {
            // Never let two engines duty the same seat (e.g. an
            // old Activity whose onDestroy has not run yet).
            previous.supersede()
        }
        running = true
        // 回前台清 UI_HIDDEN 日志标记（与 onForeground
        // 同口径，覆盖非 MainActivity 宿主的 start 路径）。
        sessions.values.forEach { it.uiHidden = false }
        activationGate.reopen()
        dutyLifecycle.onHostForeground()
        dutyEngine = this
        if (engineId > highestDutyEngineId) {
            highestDutyEngineId = engineId
        }
        refreshDriverPackage()
        // 席位是外围功能：状态刷新要碰令牌仓库（Keystore），出任何问题
        // 只降级本功能，绝不能把异常抛进宿主 Activity 的生命周期。
        try {
            // Startup clears persisted duty errors: they describe
            // a past attempt, not current state, and must not sit
            // on the seat page forever (Funk 2026-12-18). A fresh
            // failure this session re-records via setDuty.
            for (seat in seats()) {
                if (seat.dutyError.isNotBlank()) {
                    seat.dutyError = ""
                    seat.dutyErrorAtEpochSeconds = 0
                    store.saveSeat(seat)
                }
            }
            reconcileAgentRecords()
            for (seat in seats()) {
                refreshStatus(seat)
                if (seat.enabled && store.hasToken(seat.seatId)) {
                    startLoop(seat)
                    // Startup clears residual composer draft
                    // (Funk 2026-12-19): a leftover from a failed
                    // ask must not append to the next question.
                    val startupSession = sessionFor(seat)
                    scope.launch { startupSession.clearAnyResidualDraftGated() }
                } else if (seat.enabled) {
                    // 首次签发失败的席位（平台还不认识它的自定义
                    // 站点身份）每次引擎启动自动重试，不用删掉重加。
                    retryProvision(seat)
                }
            }
        } catch (t: Throwable) {
            // 令牌仓库不可用时席位保持未启动，管理页会如实显示状态。
        }
        notifyChanged()
    }

    /**
     * Host Activity went to background (screen off / onPause).
     * Screen-off duty must really answer (Funk 2026-12-19, 338
     * device evidence): cancelling poll loops here left only the
     * heartbeat, so mentions were never claimed while healthy
     * stayed true. Seat WebViews live in the background
     * keep-alive host and the foreground service + wake lock
     * keep process/CPU alive, so poll/answer and heartbeat both
     * keep running for every duty seat. Ending duty is
     * [stopDuty] / service destroy only.
     */
    fun onHostBackground() {
        // 360r B1: background is not a claim. A non-owner
        // (superseded/retired or never started) delayed
        // callback must not supersede the current owner
        // or register itself as dutyEngine.
        if (retired) return
        // Only the current legitimate owner may background:
        // dutyEngine == null (owner released / never started)
        // never grants duty to a non-owner or never-started
        // instance. Claiming duty is start() only.
        if (dutyEngine !== this) return
        // 退后台/熄屏锁存 UI_HIDDEN 日志标记；闲置回收
        // 不再豁免（373 守卫 0 触发教训），心跳扫闲置
        // 超限回收非提问腿，@ 到时串行重建。
        sessions.values.forEach { it.uiHidden = true }
        // 退后台/熄屏扫掠：即时回收非提问非可见腿
        // （串行存活上限1，@ 到时串行重建，登录态在
        // Cookie 仓）；poll/心跳不停，提问腿永不动。
        sessions.values.forEach { session ->
            session.pendingBackgroundSweep = true
            if (!session.askingNow &&
                !session.browserVisible
            ) {
                scope.launch {
                    runCatching {
                        session.applyMemoryAction(
                            WebSeatRendererMemoryPolicy
                                .Action.RECYCLE,
                            "background")
                    }
                }
            }
        }
        dutyLifecycle.onHostBackground()
        if (dutyLifecycle.pollShouldRun) {
            running = true
            try {
                for (seat in seats()) {
                    if (seat.enabled && store.hasToken(seat.seatId)) {
                        startLoop(seat)
                    }
                }
            } catch (t: Throwable) {
                // Token store unavailable: loops already running
                // keep polling; never throw into the host
                // Activity lifecycle (same rule as start/stop).
            }
        }
        notifyChanged()
    }

    /**
     * Legacy host-lifecycle stop (Activity onPause). This must
     * not end duty: it is exactly [onHostBackground]. Ending
     * duty is [stopDuty] / [shutdown] / service destroy.
     */
    fun stop() {
        onHostBackground()
    }

    /**
     * Stop duty for real: cancel poll and heartbeat loops,
     * report resting (background/healthy=false/accepting=false)
     * and unregister from the service registry. The foreground
     * service releases its wake lock after calling this via
     * [stopDutyFromService]; per-seat stop is setEnabled(false).
     */
    fun stopDuty() {
        haltDuty(reportResting = true)
    }

    /** Stop this instance when another engine takes over; no
     *  blocking network heartbeat (called on the UI thread). */
    private fun supersede() {
        retired = true
        if (dutyEngine === this) dutyEngine = null
        haltDuty(reportResting = false)
    }

    private fun haltDuty(reportResting: Boolean) {
        // 关激活闸取消全部等待者、扫掠卸页非提问非
        // 可见腿；回前台 start 开闸。提问腿不打断。
        activationGate.close()
        sessions.values.forEach { session ->
            session.uiHidden = true
            if (!session.askingNow &&
                !session.browserVisible
            ) {
                runCatching {
                    session.disableAndUnload("background")
                }
            }
        }
        dutyLifecycle.stopDuty()
        // Latch every existing session's ask keep-alive gate
        // shut: a mid-ask duty stop ends periodic waking and
        // the wake loop can never pull duty back up.
        sessions.values.forEach { it.onDutyStopped() }
        if (dutyEngine === this) dutyEngine = null
        running = false
        loops.values.forEach { it.cancel() }
        loops.clear()
        heartbeatJobs.values.forEach { it.cancel() }
        heartbeatJobs.clear()
        if (reportResting) {
        // 最后一跳心跳标「后台休眠」：平台在租约内显示后台休眠，
        // 过期后转离线（与 iOS 同口径，不冒充常驻）。
        try {
            val resting = seats().filter { it.enabled && store.hasToken(it.seatId) }
            if (resting.isNotEmpty()) {
                // Final resting beat is awaited (bounded) so the
                // service does not release its wake lock before the
                // report has had a real chance to leave the device.
                runBlocking {
                    withTimeoutOrNull(FINAL_HEARTBEAT_TIMEOUT_MS) {
                        resting.map { seat ->
                            async(Dispatchers.IO) {
                                runCatching {
                                    transportFor(seat).seatHeartbeat(
                                        seat.seatId, state = "background",
                                        healthy = false, accepting = false,
                                    )
                                }
                            }
                        }.awaitAll()
                    }
                }
            }
        } catch (t: Throwable) {
            // 令牌仓库不可用只影响登记，不抛进宿主（同 start/stop 口径）。
        }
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

    /**
     * 系统内存压力（MainActivity.onTrimMemory 转发）：闲置腿
     * 按策略冻结/回收，正在提问的腿永不动；UI_HIDDEN
     * 非提问腿闲置超限同样回收。异步执行不堵宿主回调。
     */
    fun onMemoryPressure(level: Int) {
        val now = SystemClock.elapsedRealtime()
        sessions.values.forEach { session ->
            if (level ==
                WebSeatRendererMemoryPolicy.TRIM_UI_HIDDEN
            ) {
                // 锁存熄屏/退后台标记（日志用）；decide
                // 按闲置时长判回收，不再豁免。
                session.uiHidden = true
            }
            val action = WebSeatRendererMemoryPolicy.decide(
                nowMs = now,
                webViewCreatedAtMs = session.webViewCreatedAtMs,
                lastUseAtMs = session.lastUseAtMs,
                asking = session.askingNow,
                trimLevel = level,
                uiHidden = session.uiHidden,
            )
            if (action != WebSeatRendererMemoryPolicy.Action.NONE) {
                scope.launch {
                    runCatching {
                        session.applyMemoryAction(
                            action, "trim_$level",
                            force = level ==
                                WebSeatRendererMemoryPolicy
                                    .TRIM_RUNNING_CRITICAL ||
                                level >=
                                WebSeatRendererMemoryPolicy
                                    .TRIM_COMPLETE)
                    }
                }
            }
        }
    }

    /** 回前台：清 UI_HIDDEN 日志标记。 */
    fun onForeground() {
        sessions.values.forEach { it.uiHidden = false }
        // stopDuty 后回前台不重开闸门激活停值班引擎。
        if (running || dutyLifecycle.pollShouldRun) {
            activationGate.reopen()
        }
    }

    /** 内存警告扫掠（onLowMemory）：回收全部非提问
     * 非可见腿，登录态在 Cookie 仓。 */
    fun handleMemoryWarning() {
        sessions.values.forEach { session ->
            if (!session.askingNow &&
                !session.browserVisible
            ) {
                scope.launch {
                    runCatching {
                        session.applyMemoryAction(
                            WebSeatRendererMemoryPolicy
                                .Action.RECYCLE,
                            "memory_warning")
                    }
                }
            }
        }
    }

    fun shutdown() {
        haltDuty(reportResting = true)
        scope.cancel()
    }

    /** Activity onDestroy: stop duty without blocking on a
     *  final heartbeat, destroy every WebView and release the
     *  host container so a new Activity never shares engines. */
    fun shutdownForHostDestroy() {
        retired = true
        haltDuty(reportResting = false)
        onStatusesChanged = null
        try {
            sessions.values.forEach { it.destroyWebView() }
            sessions.clear()
        } catch (_: Throwable) {}
        scope.cancel()
        try { host.dispose() } catch (_: Throwable) {}
    }

    private fun refreshStatus(seat: WebSeatRecord) {
        statuses[seat.seatId] = when {
            !seat.enabled -> WebSeatStatus.OFF
            !store.hasToken(seat.seatId) -> WebSeatStatus.NEEDS_TOKEN
            !seat.verificationReady -> WebSeatStatus.NEEDS_VERIFY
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
            val session = sessionFor(seat)
            val ok = try {
                session.probeLogin()
            } catch (e: CancellationException) {
                // 闸门关闭/停用取消：刷新状态不卡死，
                // 本协程未被取消时不冒充取消。
                refreshStatus(seat)
                notifyChanged()
                return@launch
            }
            diagProbeLogin(seat, session, ok)
            if (ok) loggedInSeats.add(seat.seatId) else loggedInSeats.remove(seat.seatId)
            if (ok && !seat.verifiedLogin) {
                seat.verifiedLogin = true
                store.saveSeat(seat)
            }
            statuses[seat.seatId] = when {
                !ok -> WebSeatStatus.NEEDS_LOGIN
                !seat.verificationReady -> WebSeatStatus.NEEDS_VERIFY
                else -> WebSeatStatus.ONLINE
            }
            notifyChanged()
        }
    }

    // MARK: 席位管理

    /**
     * 新建席位并用机主凭证签发它的平台令牌。返回记录与可读错误
     * （null 表示成功）。须在后台线程调用（签发是阻塞 HTTP）。
     */
    fun addSeat(site: WebSeatSite, channelIds: List<String>): Pair<WebSeatRecord, String?> {
        // Presets only prefill the unified custom-site form.
        val custom = WebSeatCustomSite(
            id = "preset-${site.platformAgentId}",
            name = site.shortName,
            homeUrl = site.homeUrl,
            loginUrl = site.homeUrl,
        )
        store.saveCustomSite(custom)
        return addSeatForCustomSite(custom, channelIds, dutySelf = false)
    }

    fun customSites(): List<WebSeatCustomSite> = store.listCustomSites()

    /** 给已保存的自定义条目建席位：与内置席位同一条签发路径。 */
    fun addSeatForCustomSite(
        site: WebSeatCustomSite,
        channelIds: List<String>,
        dutySelf: Boolean = false,
    ): Pair<WebSeatRecord, String?> {
        val platformAgentId = site.platformAgentId
        seats().firstOrNull { it.platformAgentId == platformAgentId }?.let { existing ->
            existing.channelIds = (existing.channelIds + channelIds).distinct()
            existing.accountLabel = site.accountLabel
            existing.dutyRole = site.dutyRole
            existing.providerId = site.providerId
            // driverId is val on the record; effectiveDriverId derives
            // from providerId, so stale generic records upgrade in place.
            existing.pendingDutySelf = dutySelf
            existing.pendingDutyAtEpochSeconds =
                if (dutySelf) System.currentTimeMillis() / 1000 else 0
            store.saveSeat(existing)
            syncAgentRecord(existing)
            // Re-adding the same account re-syncs the definition and
            // reissues this device instance token; it never creates a
            // second platform identity.
            val error = provision(existing)
            refreshStatus(existing)
            if (running && error == null) startLoop(existing)
            notifyChanged()
            return Pair(existing, error)
        }
        val suffix = java.util.UUID.randomUUID().toString().substring(0, 4).lowercase()
        val preset = site.preset
        val record = WebSeatRecord(
            seatId = "${platformAgentId}-$suffix",
            driverId = WebSeatDriverKind.forProvider(preset?.providerId ?: "custom"),
            displayName = site.displayName,
            platformAgentId = platformAgentId,
            channelIds = channelIds,
            customSiteId = site.id,
            accountLabel = site.accountLabel,
            dutyRole = site.dutyRole,
            providerId = site.providerId,
            pendingDutySelf = dutySelf,
            pendingDutyAtEpochSeconds =
                if (dutySelf) System.currentTimeMillis() / 1000 else 0,
        )
        store.saveSeat(record)
        syncAgentRecord(record)
        val error = provision(record)
        refreshStatus(record)
        if (running && error == null) startLoop(record)
        notifyChanged()
        return Pair(record, error)
    }

    /**
     * 自助加站：校验表单 → 存条目（标「自定义」、与内置分开存）
     * → 建席位。新席位出生只观察，实测三项全过才开始自动应答。
     */
    fun addCustomSite(
        name: String,
        homeText: String,
        loginText: String,
        channelIds: List<String>,
        accountLabel: String = "",
        dutyRole: String = "review",
        dutySelf: Boolean = false,
    ): Pair<WebSeatRecord?, String?> {
        val provisional = WebSeatCustomSite.validate(
            "pending", name, homeText, loginText, accountLabel, dutyRole,
        )
        val validated = provisional.first ?: return Pair(null, provisional.second)
        val site = validated.copy(id = "site-${validated.platformAgentId}")
        store.saveCustomSite(site)
        val (record, seatError) = addSeatForCustomSite(site, channelIds, dutySelf)
        return Pair(record, seatError)
    }

    /** 删自定义条目及其绑定席位；内置席位与其他条目不受影响。 */
    fun deleteCustomSite(site: WebSeatCustomSite) {
        for (seat in seats()) {
            if (seat.customSiteId == site.id) deleteSeat(seat)
        }
        store.deleteCustomSite(site.id)
        notifyChanged()
    }

    /**
     * 实测验证：对本站真实问一轮，达到的阶段逐项记成实测门
     * （后段失败也保留已达成的门——都是真观察到的）。三项全过
     * 即晋升；回调回错误原文（null = 整轮走完）。
     */
    fun verifyGenericSeat(seat: WebSeatRecord, onDone: (String?) -> Unit) {
        scope.launch {
            if (!seat.requiresLiveVerification) {
                onDone("该席位已验证，无需实测验证。")
                return@launch
            }
            val marks = GenericAskMarks()
            var failure: String? = null
            try {
                sessionFor(seat).runGenericVerification(
                    "请用一句话回复：自助加站实测验证。", marks,
                )
            } catch (e: Exception) {
                failure = e.message
            }
            val fresh = seats().firstOrNull { it.seatId == seat.seatId } ?: seat
            if (sessionFor(seat).probeLogin()) fresh.verifiedLogin = true
            if (marks.sendConfirmed) fresh.verifiedSend = true
            if (marks.replyExtracted) fresh.verifiedExtract = true
            if (marks.completionObserved) fresh.verifiedCompletion = true
            store.saveSeat(fresh)
            refreshStatus(fresh)
            notifyChanged()
            onDone(failure)
        }
    }

    /**
     * 从平台拉最新驱动脚本包（端点旁的静态 JSON，与 iOS 同址）。
     * 任何失败——离线、未发布（404）、校验不过、版本不够新——
     * 都静默保持当前脚本（内置回退），绝不打扰宿主。
     */
    fun refreshDriverPackage() {
        scope.launch {
            runCatching {
                val base = java.net.URI(endpointProvider())
                val url = java.net.URI(
                    base.scheme, base.authority,
                    "/api/open/v1/webseat-drivers.json", null,
                ).toURL()
                val connection = url.openConnection() as java.net.HttpURLConnection
                connection.connectTimeout = 10_000
                connection.readTimeout = 10_000
                if (connection.responseCode != 200) return@runCatching
                val text = connection.inputStream.bufferedReader().use { it.readText() }
                val pkg = WebSeatScriptPackage.fromJson(JSONObject(text))
                if (store.installDriverPackage(pkg)) {
                    Log.i("WebSeatEngine", "driver package v${pkg.version} installed")
                }
            }
        }
    }

    /** 签发（或重签）席位令牌：明文只过内存，直存 Keystore。 */
    fun provision(seat: WebSeatRecord): String? {
        val appTransport = appTransportProvider()
            ?: return "未连接平台：先在设置里连好平台，再添加席位。"
        val custom = store.customSite(seat.customSiteId)
        if (custom != null) {
            try {
                appTransport.webSeatSiteUpsert(
                    name = custom.name,
                    entryUrl = custom.homeUrl,
                    loginUrl = custom.loginUrl,
                    accountLabel = custom.accountLabel,
                    dutyRole = custom.dutyRole,
                    channelIds = seat.channelIds,
                )
            } catch (e: Exception) {
                return e.message ?: "统一站点定义同步失败"
            }
        }
        val issuer = PlatformTokenIssuer { name, args -> appTransport.callTool(name, args) }
        return when (val result = issuer.issueToken(
            seat.effectivePlatformAgentId, "App 网页席位",
            displayName = seat.effectiveDisplayName, channelIds = seat.channelIds,
        )) {
            is IssueTokenResult.Issued -> {
                store.saveToken(result.token, seat.seatId)
                null
            }
            is IssueTokenResult.Failed -> result.message
        }
    }

    private val provisioning = mutableSetOf<String>()

    /**
     * 重签没令牌席位的平台令牌（管理页「重新签发令牌」与引擎启动
     * 自动重试共用），成功即起轮询。回调错误原文，null = 成功。
     * 同一席位并发调用只跑一轮。
     */
    fun retryProvision(seat: WebSeatRecord, onDone: ((String?) -> Unit)? = null) {
        synchronized(provisioning) {
            if (!provisioning.add(seat.seatId)) {
                onDone?.invoke(null)
                return
            }
        }
        scope.launch {
            val error = try {
                provision(seat)
            } catch (t: Throwable) {
                t.message ?: "签发失败"
            } finally {
                synchronized(provisioning) { provisioning.remove(seat.seatId) }
            }
            refreshStatus(seat)
            if (error == null && running && seat.enabled) startLoop(seat)
            notifyChanged()
            onDone?.invoke(error)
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
        heartbeatJobs.remove(seat.seatId)?.cancel()
        heartbeatTrackers.remove(seat.seatId)
        heartbeatDiagnostics.remove(seat.seatId)
        heartbeatDiagStates.remove(seat.seatId)
        runtimes.remove(seat.seatId)
        // 删席位是 session 生命周期终点：走 destroyWebView 注销
        // B2 重建回调并销毁 WebView（旧写法只 detach 不销毁，
        // 回调注册残留持有已删 session）。
        // 封死+卸页；asking/visible 页不无条件销毁，
        // holder 退出时 withActivation finally 卸页，
        // sealedOff 挡 eval 重建孤儿页。
        sessions[seat.seatId]?.disableAndUnload("deleted")
        sessions.remove(seat.seatId)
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
            sessions[seat.seatId]?.clearSealedOff()
            refreshStatus(seat)
            if (running && store.hasToken(seat.seatId)) {
                startLoop(seat)
            } else if (dutyLifecycle.heartbeatShouldRun &&
                store.hasToken(seat.seatId)
            ) {
                // Enabled while host is backgrounded (screen
                // off duty): poll and heartbeat start now.
                startLoop(seat)
            }
        } else {
            loops.remove(seat.seatId)?.cancel()
            heartbeatJobs.remove(seat.seatId)?.cancel()
            sessions[seat.seatId]
                ?.disableAndUnload("disabled")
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

    private fun freshSeat(seat: WebSeatRecord): WebSeatRecord =
        seats().firstOrNull { it.seatId == seat.seatId } ?: seat

    private fun rememberThread(
        seat: WebSeatRecord,
        runtime: SeatRuntime,
        root: String,
        href: String,
    ) {
        if (href.isEmpty() ||
            WebSeatVerifyPolicy.isLocalPseudoTarget(href)) return
        runtime.threads[root] = href
        val fresh = freshSeat(seat)
        fresh.providerThreads[root] = href
        while (fresh.providerThreads.size > 200) {
            val stale = fresh.providerThreads.keys.firstOrNull { it != root } ?: break
            fresh.providerThreads.remove(stale)
        }
        store.saveSeat(fresh)
    }

    private suspend fun recordVerificationGates(
        seat: WebSeatRecord,
        marks: GenericAskMarks?,
        session: WebSeatSession,
    ) {
        if (!seat.requiresLiveVerification || marks == null) return
        val fresh = freshSeat(seat)
        // No probeLogin navigation here: it delayed the failure
        // notice past the single-chat window (mirror of iOS).
        if (loggedInSeats.contains(seat.seatId) || marks.sendConfirmed) {
            fresh.verifiedLogin = true
        }
        if (marks.sendConfirmed) fresh.verifiedSend = true
        if (marks.replyExtracted) fresh.verifiedExtract = true
        if (marks.completionObserved) fresh.verifiedCompletion = true
        store.saveSeat(fresh)
        notifyChanged()
    }

    private fun startLoop(seat: WebSeatRecord) {
        startHeartbeatLoop(seat)
        // Poll/answer runs whenever on duty, screen off
        // included (see onHostBackground).
        if (!dutyLifecycle.pollShouldRun) return
        if (loops.containsKey(seat.seatId)) return
        val runtime = runtimes.getOrPut(seat.seatId) { SeatRuntime() }
        if (runtime.threads.isEmpty()) {
            runtime.threads.putAll(freshSeat(seat).providerThreads
                .filterValues { !WebSeatVerifyPolicy.isLocalPseudoTarget(it) })
        }
        loops[seat.seatId] = scope.launch { runSeat(seat, runtime) }
    }

    private fun heartbeatTracker(seat: WebSeatRecord): SeatHeartbeatTracker =
        heartbeatTrackers.getOrPut(seat.seatId) { SeatHeartbeatTracker() }

    private suspend fun beatOnce(seat: WebSeatRecord) {
        // Screen-off keep-alive: every duty beat also wakes the
        // seat WebView renderer (all seats, Gemini included),
        // so a frozen page is revived within one heartbeat
        // instead of failing the next pre-claim health probe.
        // 内存守卫：闲置超限先回收本拍不唤醒（懒重建在
        // 下次提问/探测）；未回收才走原心跳唤醒已通路径。
        val recycled = runCatching {
            sessionFor(seat).recycleIfIdle()
        }.getOrDefault(false)
        if (!recycled) {
            runCatching { sessionFor(seat).heartbeatWake() }
        }
        val fresh = freshSeat(seat)
        val healthy = DirectDmPolicy.heartbeatHealthy(
            loggedInSeats.contains(seat.seatId))
        val accepting = fresh.verificationReady && healthy
        // lastProbeLoginAtMs is a monotonic stamp; the age
        // must be read on the same monotonic clock.
        val msSinceProbeLogin = WebSeatDiagPolicy.msSinceProbeLogin(
            sessions[seat.seatId]?.lastProbeLoginAtMs ?: 0L,
            SystemClock.elapsedRealtime())
        try {
            transportFor(seat).seatHeartbeat(
                seat.seatId, state = "online",
                healthy = healthy,
                accepting = accepting,
            )
        } catch (e: CancellationException) {
            // Cancellation is not a heartbeat failure: no diag,
            // never swallowed.
            throw e
        } catch (e: Exception) {
            if (seat.effectiveProviderId.lowercase() == "claude") {
                val errorCode = WebSeatDiagSanitize.errorCodeOf(e)
                val state = "fail:$healthy:$accepting:$errorCode"
                if (WebSeatDiagPolicy.heartbeatShouldRecord(
                        heartbeatDiagStates[seat.seatId], state)) {
                    heartbeatDiagStates[seat.seatId] = state
                    diag(seat, WebSeatDiagEventType.HEARTBEAT_RESULT,
                        outcome = "fail",
                        errorCode = errorCode,
                        counts = mapOf(
                            "heartbeat_ok" to 0,
                            "healthy" to if (healthy) 1 else 0,
                            "healthy_source_snapshot" to 1,
                            "accepting" to if (accepting) 1 else 0,
                            "ms_since_probe_login" to msSinceProbeLogin,
                        ))
                }
            }
            throw e
        }
        if (healthy) {
            // Recovered: next unhealthy/failing state records again.
            heartbeatDiagStates.remove(seat.seatId)
        } else if (seat.effectiveProviderId.lowercase() == "claude") {
            val state = "ok_unhealthy:$accepting"
            if (WebSeatDiagPolicy.heartbeatShouldRecord(
                    heartbeatDiagStates[seat.seatId], state)) {
                heartbeatDiagStates[seat.seatId] = state
                diag(seat, WebSeatDiagEventType.HEARTBEAT_RESULT,
                    outcome = "ok",
                    counts = mapOf(
                        "heartbeat_ok" to 1,
                        "healthy" to 0,
                        "healthy_source_snapshot" to 1,
                        "accepting" to 0,
                        "ms_since_probe_login" to msSinceProbeLogin,
                    ))
            }
        }
        // Recovered: a stale failure diagnostic must not linger.
        if (heartbeatDiagnostics.remove(seat.seatId) != null) {
            notifyChanged()
        }
    }

    private fun noteHeartbeatDiagnostic(seat: WebSeatRecord, diagnostic: String) {
        heartbeatDiagnostics[seat.seatId] = diagnostic
        Log.w("WebSeatEngine", "seat=${seat.seatId} $diagnostic")
        notifyChanged()
    }

    /** Own 15 s loop; failures diagnose + retry, never silent. */
    private fun startHeartbeatLoop(seat: WebSeatRecord) {
        if (heartbeatJobs.containsKey(seat.seatId)) return
        heartbeatJobs[seat.seatId] = scope.launch {
            runSeatHeartbeatLoop(
                tracker = heartbeatTracker(seat),
                nowMs = { System.currentTimeMillis() },
                sleep = { delay(it) },
                beat = { beatOnce(seat) },
                onDiagnostic = { noteHeartbeatDiagnostic(seat, it) },
            )
        }
    }

    /** One extra beat immediately before posting a reply. */
    private suspend fun beatBeforeReply(seat: WebSeatRecord) {
        heartbeatBeforeReply(
            tracker = heartbeatTracker(seat),
            nowMs = { System.currentTimeMillis() },
            sleep = { delay(it) },
            beat = { beatOnce(seat) },
            onDiagnostic = { noteHeartbeatDiagnostic(seat, it) },
        )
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
    ): Boolean {
        // Refresh the server-canonical identity first: after a seat
        // merge the channel roster and structured mentions carry the
        // canonical id (chatgpt), not the preset id (gpt-web).
        try {
            transport.seatActiveInstance().agentId
                .takeIf { it.isNotBlank() }
                ?.let { runtime.canonicalAgentId = it }
        } catch (e: PlatformHttpException) {
            if (e.isRateLimited) throw e
        } catch (e: Exception) {
            // Non-rate-limit identity refresh failure is non-fatal.
        }
        val selfIds = setOfNotNull(
            seat.effectivePlatformAgentId, runtime.canonicalAgentId)
        val channels = try {
            transport.listChannels()
        } catch (e: PlatformHttpException) {
            if (e.isRateLimited) throw e
            return false
        } catch (e: Exception) {
            return false // 列表拿不到：报失败，下一轮重试，不等 20 轮。
        }
        runtime.dmChannels = channels
            .filter {
                it.kind == "dm" &&
                    it.participantIds.any { id -> id in selfIds } &&
                    it.participantIds.any {
                        OwnerIdentity.isOwner(it, ownerAgentId)
                    }
            }
            .map { it.id }
            .toSet()
        runtime.channelMemberIds = channels.mapNotNull { channel ->
            val memberIds = channel.participantIds.filter { it.isNotBlank() }.toSet()
            if (memberIds.isEmpty()) null else channel.id to memberIds
        }.toMap()
        val dmKindIds = channels.filter { it.kind == "dm" }.map { it.id }.toSet()
        val servedIds = seat.channelIds.filter { it !in dmKindIds }
        if (servedIds != seat.channelIds) {
            val fresh = freshSeat(seat)
            fresh.channelIds = servedIds
            store.saveSeat(fresh)
        }
        for (id in servedIds) {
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
        return true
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
        runtime.cursors[channelId] = WebSeatCursorPolicy.initialCursor(
            page.map { it.id to it.createdAtSeconds },
            System.currentTimeMillis() / 1000.0,
            runtime.dmChannels.contains(channelId),
        )
    }

    private suspend fun runSeat(seat: WebSeatRecord, runtime: SeatRuntime) {
        val site = store.resolvedSite(seat) ?: return
        val transport = transportFor(seat)
        val watched = mutableListOf<String>()
        var pollFailures = 0
        var retryAfterMs: Long? = null
        var discoverPending = false
        try {
            discoverPending = !discoverChannels(seat, runtime, transport, watched)
        } catch (e: PlatformHttpException) {
            // Initial discover rate-limited must not kill the seat
            // loop before it starts; retry next cycle after backoff.
            discoverPending = true
            pollFailures = 1
            retryAfterMs = e.retryAfterMs
            Log.w("WebSeatPoll", "initial discover rate-limited retryAfterMs=$retryAfterMs")
        }
        val loginSession = sessionFor(seat)
        val loggedIn = loginSession.probeLogin()
        diagProbeLogin(seat, loginSession, loggedIn)
        if (loggedIn) loggedInSeats.add(seat.seatId) else loggedInSeats.remove(seat.seatId)
        // 未过实测的席位（通用或未验证专用）登记为不接单：只观察。
        val accepting = seat.verificationReady
        statuses[seat.seatId] = when {
            !loggedIn -> WebSeatStatus.NEEDS_LOGIN
            !accepting -> WebSeatStatus.NEEDS_VERIFY
            else -> WebSeatStatus.ONLINE
        }
        notifyChanged()
        // 登记本机为该席位身份的一个实例（别名只用泛化标签，
        // 绝不传系统设备名——常含机主真名）。
        runCatching {
            transport.seatRegister(
                seat.seatId, alias = "Android 手机", platform = "android",
                state = "online", healthy = loggedIn, accepting = accepting,
            )
            if (seat.pendingDutySelf) {
                // One-shot, fresh-only: stale pending flags (legacy
                // records, failed apply) never steal duty on a later
                // start. Clear + persist BEFORE applying; the result
                // (success or explicit error) is persisted too.
                val pendingAt = seat.pendingDutyAtEpochSeconds
                seat.pendingDutySelf = false
                seat.pendingDutyAtEpochSeconds = 0
                store.saveSeat(seat)
                val age = System.currentTimeMillis() / 1000 - pendingAt
                val error = if (pendingAt <= 0 || age < 0 || age >= 600) {
                    "当值设置已过期，未自动抢当值，请手动选择当值设备。"
                } else {
                    try {
                        val transport = appTransportProvider()
                            ?: throw IllegalStateException("未连接平台，无法设置当值设备。")
                        transport.seatSetActiveInstance(
                            seat.effectivePlatformAgentId, seat.seatId,
                        )
                        null
                    } catch (e: Exception) {
                        e.message ?: "设置当值失败"
                    }
                }
                persistDutyOutcome(seat, error)
                notifyChanged()
            }
        }
        var cycle = 0
        // 上一轮/重启前积压的诊断事件先续传一轮（异步，不挡轮询）。
        flushDiagAsync()
        if (discoverPending) {
            val initialDelay = WebSeatPollPolicy.delayMs(
                pollFailures, retryAfterMs)
            diag(
                seat, WebSeatDiagEventType.POLL_SCHEDULED,
                outcome = "scheduled",
                counts = mapOf(
                    "delay_ms" to initialDelay.toInt(),
                    "failures" to pollFailures,
                ),
            )
            delay(initialDelay)
        }
        while (running && loops[seat.seatId]?.isActive == true) {
            cycle += 1
            val cycleStartedMs = System.currentTimeMillis()
            var messagesThisCycle = 0
            diag(
                seat, WebSeatDiagEventType.POLL_STARTED,
                outcome = "started",
                counts = mapOf(
                    "cycle" to cycle,
                    "watched_channels" to watched.size,
                ),
            )
            var failuresThisCycle = 0
            var lastPollError: String? = null
            var maxRetryAfterMs: Long? = null
            try {
                if (WebSeatPollPolicy.discoverDue(cycle, discoverPending)) {
                    discoverPending = !discoverChannels(seat, runtime, transport, watched)
                    if (discoverPending) failuresThisCycle += 1
                }
            } catch (e: PlatformHttpException) {
                discoverPending = true
                failuresThisCycle += 1
                lastPollError = WebSeatDiagSanitize.errorCodeOf(e)
                maxRetryAfterMs = maxOf(maxRetryAfterMs ?: 0L, e.retryAfterMs ?: 0L)
                    .takeIf { it > 0L }
                Log.w("WebSeatPoll", "discover rate-limited failures=$failuresThisCycle retryAfterMs=${e.retryAfterMs}")
            }
            for (channelId in watched.toList()) {
                val fresh = try {
                    val page = transport.pollMessages(
                        channelId = channelId, afterId = runtime.cursors[channelId],
                        limit = 50, onlyUnread = false, markRead = false,
                    )
                    // Success here must not clear a failure or
                    // Retry-After from earlier this cycle.
                    page
                } catch (e: PlatformHttpException) {
                    failuresThisCycle += 1
                    lastPollError = WebSeatDiagSanitize.errorCodeOf(e)
                    maxRetryAfterMs = maxOf(maxRetryAfterMs ?: 0L, e.retryAfterMs ?: 0L)
                        .takeIf { it > 0L }
                    Log.w("WebSeatPoll", "poll http=${e.statusCode} failures=$failuresThisCycle retryAfterMs=${e.retryAfterMs}")
                    emptyList()
                } catch (e: Exception) {
                    failuresThisCycle += 1
                    lastPollError = WebSeatDiagSanitize.errorCodeOf(e)
                    emptyList()
                }
                messagesThisCycle += fresh.size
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
            // Heartbeat lives on its own 15 s loop (startHeartbeatLoop);
            // it must not ride this poll/answer cycle, whose length
            // varies with channel count and answering time.
            val resolved = WebSeatPollPolicy.resolveCycle(
                pollFailures, failuresThisCycle, maxRetryAfterMs)
            pollFailures = resolved.first
            retryAfterMs = maxRetryAfterMs
            diag(
                seat, WebSeatDiagEventType.POLL_RESPONSE,
                outcome = if (failuresThisCycle == 0) "ok" else "fail",
                errorCode = lastPollError,
                durationMs = System.currentTimeMillis() - cycleStartedMs,
                counts = mapOf(
                    "cycle" to cycle,
                    "watched_channels" to watched.size,
                    "messages" to messagesThisCycle,
                    "failures" to failuresThisCycle,
                    "failures_total" to pollFailures,
                ),
            )
            diag(
                seat, WebSeatDiagEventType.POLL_SCHEDULED,
                outcome = "scheduled",
                counts = mapOf(
                    "delay_ms" to resolved.second.toInt(),
                    "failures" to pollFailures,
                ),
            )
            flushDiagAsync()
            delay(resolved.second)
        }
    }

    /**
     * 处理一条消息。返回 true = 这条可以越过（不归席位答、已答、
     * 已被其他设备认领/答完、或已终局）；false = 游标不要推进，
     * 下一轮重试。应答纪律：先过健康门（坏席位只登记跳过、让路），
     * 再向平台认领（同席位同一时刻只许一台设备答），失败按阶段
     * 释放认领；失败通知由平台汇总发一条，设备不再各自发。
     */
    /** Direct single-chat: feed the embedded page on this device,
     *  no platform claim, no task dispatch, no duty gate. Reply is
     *  posted back into the DM for history; failure posts one honest
     *  notice and consumes the message. */
    private suspend fun handleDirectDM(
        seat: WebSeatRecord,
        runtime: SeatRuntime,
        transport: PlatformChannelMcpTransport,
        channelId: String,
        message: wherevercode.agent.core.agent.PlatformChannelMessage,
    ): Boolean =
        // 整轮租约在预算计时前取得：排队不吃健康预算。
        sessionFor(seat).withActivationRound {
            handleDirectDMLocked(
                seat, runtime, transport, channelId, message)
        }

    private suspend fun handleDirectDMLocked(
        seat: WebSeatRecord,
        runtime: SeatRuntime,
        transport: PlatformChannelMcpTransport,
        channelId: String,
        message: wherevercode.agent.core.agent.PlatformChannelMessage,
    ): Boolean {
        // Owner single-chat is a real send/receive round even for
        // an unverified generic-driver seat: ask the embedded page
        // and record the gates reached. Never silently consume.
        val session = sessionFor(seat)
        val startedMs = System.currentTimeMillis()
        // 回帖防重复（350）：首片发出前查已有回帖，分片齐则
        // 整轮跳过重发；查失败 fail-open 到 effectKey 幂等。
        var dmDedupSkipped = false
        var dmReplyChunksPosted = 0
        var dmFailureChunksPosted = 0
        // Pending-first ordering, notice/reply storage and the
        // post hard budget live in runDirectDmRound so tests can
        // drive the same coordinator with ask/health spies and
        // prove re-entry never re-asks. Here we only inject the
        // real health gate, ask loop and transport posts.
        val outcome = runDirectDmRound(
            pending = runtime.pendingDirect,
            messageId = message.id,
            chunk = { chunkWebSeatText(it) },
            healthNotice = {
                // Cumulative health deadline: first probe + soft-recheck
                // delays/probes share HEALTH_BUDGET_MS in total, so the
                // budget table's health <= 10 s holds in the worst case.
                val healthDeadlineMs = startedMs + DirectDmPolicy.HEALTH_BUDGET_MS
                suspend fun healthWithinBudget(): WebSeatSession.Health {
                    val remaining = DirectDmPolicy.remainingMs(
                        healthDeadlineMs, System.currentTimeMillis())
                    if (remaining <= 0) return WebSeatSession.Health.SOFT
                    return withTimeoutOrNull(remaining) {
                        session.healthGate()
                    } ?: WebSeatSession.Health.SOFT
                }
                var health = healthWithinBudget()
                var rechecks = 0
                while (health == WebSeatSession.Health.SOFT &&
                    rechecks < DirectDmPolicy.SOFT_RECHECKS) {
                    val remaining = DirectDmPolicy.remainingMs(
                        healthDeadlineMs, System.currentTimeMillis())
                    if (remaining <= 0) break
                    delay(minOf(DirectDmPolicy.SOFT_RECHECK_MS, remaining))
                    health = healthWithinBudget()
                    rechecks += 1
                }
                if (health == WebSeatSession.Health.OK) loggedInSeats.add(seat.seatId)
                if (health == WebSeatSession.Health.HARD_LOGIN) loggedInSeats.remove(seat.seatId)
                // SOFT proceeds to ask: after serial-recycle
                // rebuild the page may still be loading past
                // the 10 s health budget; ask NAV/READY waits
                // and SEND/CONFIRM prove capability. Only
                // hard states fail here without asking.
                when (DirectDmPolicy.healthDecision(health)) {
                    DirectDmPolicy.HealthDecision.ASK -> null
                    DirectDmPolicy.HealthDecision.FAIL_LOGIN -> {
                        statuses[seat.seatId] =
                            WebSeatStatus.NEEDS_LOGIN
                        notifyChanged()
                        "发送失败：网页席位未登录，请在席位页登录后重试。"
                    }
                    DirectDmPolicy.HealthDecision.FAIL_UNAVAILABLE -> {
                        statuses[seat.seatId] =
                            WebSeatStatus.RESTING
                        notifyChanged()
                        "发送失败：网页席位暂时不可用，请稍后重试。"
                    }
                }
            },
            ask = {
                val root = message.threadKey ?: "dm:$channelId"
                val marks = if (!seat.verificationReady) GenericAskMarks() else null
                var answer: String? = null
                var lastError: Exception? = null
                var attempt = 0
                while (attempt < DirectDmPolicy.MAX_ASK_ATTEMPTS && answer == null) {
                    try {
                        // Whole-ask hard deadline: NAV..EXTRACT loops
                        // and eval waits are cancelled at the budget
                        // instead of overrunning the 180 s window.
                        val askRemaining = DirectDmPolicy.remainingMs(
                            startedMs + DirectDmPolicy.HEALTH_BUDGET_MS +
                                DirectDmPolicy.ASK_BUDGET_MS,
                            System.currentTimeMillis(),
                        )
                        val (text, href) = withTimeoutOrNull(askRemaining) {
                            session.ask(
                                question = message.text,
                                // Single chat automatic: same box
                                // continues, new box starts fresh.
                                target = WebSeatConversationPolicy.target(
                                    isDM = true,
                                    storedThread = runtime.threads[root]
                                        ?: freshSeat(seat).providerThreads[root]),
                                onSubmitted = {},
                                marks = marks,
                                diagRef = WebSeatDiagRef(
                                    channelId, message.id),
                            )
                        } ?: throw WebSeatException(
                            "[EXTRACT] 直连整轮超时（预算内未收尾）。")
                        answer = text
                        rememberThread(seat, runtime, root, href)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        lastError = e
                        val msg = e.message ?: ""
                        val submitted = (marks?.sendConfirmed == true) ||
                            msg.startsWith("[CONFIRM]") || msg.startsWith("[EXTRACT]")
                        val elapsed = (System.currentTimeMillis() - startedMs) / 1000.0
                        if (!DirectDmPolicy.shouldRetryAsk(elapsed, submitted)) break
                    }
                    attempt += 1
                }
                recordVerificationGates(seat, marks, session)
                val generated = answer
                if (generated == null) {
                    // Chunked explicit notice: never truncated by
                    // the 20000-char post limit, posted in-window.
                    DirectDmAskOutcome.Failure(
                        (lastError?.message ?: "网页席位无回复") +
                            "\n[DM trace] seat=${seat.effectivePlatformAgentId}" +
                            " provider=${seat.effectiveProviderId}" +
                            " driver=${seat.effectiveDriverId}" +
                            " generic=${seat.isGenericDriver}" +
                            " elapsed=${(System.currentTimeMillis() - startedMs) / 1000}s")
                } else {
                    DirectDmAskOutcome.Answer(generated)
                }
            },
            postFailure = { index, chunk ->
                if (index == 0 && !dmDedupSkipped) {
                    val expected = runtime.pendingDirect.failure(message.id)
                        ?.let { chunkWebSeatText(it).size } ?: 1
                    if (alreadyRepliedOnServer(
                            seat, runtime, transport,
                            channelId, message.id, expected)) {
                        dmDedupSkipped = true
                        diag(
                            seat,
                            WebSeatDiagEventType.REPLY_DEDUP_SKIPPED,
                            outcome = "skipped",
                            channelId = channelId, messageId = message.id,
                            counts = mapOf(
                                "chunks" to expected,
                                "failure_notice" to 1,
                            ),
                        )
                    }
                }
                if (!dmDedupSkipped) {
                    if (index == 0) beatBeforeReply(seat)
                    transport.postMessageEx(
                        channelId = channelId, text = chunk,
                        replyTo = message.id,
                        effectKey = "webseat-direct-${seat.seatId}-${message.id}-fail-$index",
                        threadKey = message.threadKey,
                    )
                    dmFailureChunksPosted += 1
                }
            },
            postReply = { index, chunk ->
                if (index == 0 && !dmDedupSkipped) {
                    val expected = runtime.pendingDirect.reply(message.id)
                        ?.let { chunkWebSeatText(it).size } ?: 1
                    if (alreadyRepliedOnServer(
                            seat, runtime, transport,
                            channelId, message.id, expected)) {
                        dmDedupSkipped = true
                        diag(
                            seat,
                            WebSeatDiagEventType.REPLY_DEDUP_SKIPPED,
                            outcome = "skipped",
                            channelId = channelId, messageId = message.id,
                            counts = mapOf("chunks" to expected),
                        )
                    }
                }
                if (!dmDedupSkipped) {
                    if (index == 0) beatBeforeReply(seat)
                    try {
                        transport.postMessageEx(
                            channelId = channelId, text = chunk,
                            replyTo = message.id,
                            effectKey = "webseat-direct-${seat.seatId}-${message.id}-$index",
                            threadKey = message.threadKey,
                            logicalRequestId = "$channelId:${message.id}:" +
                                seat.effectivePlatformAgentId,
                            replyPart = index,
                        )
                        dmReplyChunksPosted += 1
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        // 409 duplicate_reply: the other leg already
                        // completed this logical request; skip the
                        // remaining chunks instead of retrying.
                        if (!WebSeatReplyDedup.isDuplicateReplyError(
                                e.message)) throw e
                        dmDedupSkipped = true
                        diag(
                            seat,
                            WebSeatDiagEventType.REPLY_DEDUP_SKIPPED,
                            outcome = "skipped",
                            channelId = channelId, messageId = message.id,
                            counts = mapOf("chunks" to index),
                        )
                    }
                }
            },
        )
        if (!dmDedupSkipped) {
            when (outcome) {
                DirectDmRoundOutcome.REPLY_POSTED -> diag(
                    seat, WebSeatDiagEventType.REPLY_POSTED,
                    outcome = "ok",
                    channelId = channelId, messageId = message.id,
                    durationMs = System.currentTimeMillis() - startedMs,
                    counts = mapOf("chunks" to dmReplyChunksPosted),
                )
                DirectDmRoundOutcome.FAILURE_NOTICE_POSTED -> diag(
                    seat, WebSeatDiagEventType.REPLY_POSTED,
                    outcome = "failure_notice",
                    channelId = channelId, messageId = message.id,
                    durationMs = System.currentTimeMillis() - startedMs,
                    counts = mapOf("chunks" to dmFailureChunksPosted),
                )
                DirectDmRoundOutcome.RETRY_LATER -> diag(
                    seat, WebSeatDiagEventType.REPLY_FAILED,
                    outcome = "fail",
                    channelId = channelId, messageId = message.id,
                    durationMs = System.currentTimeMillis() - startedMs,
                    counts = mapOf("pending" to 1),
                )
            }
        }
        return when (outcome) {
            DirectDmRoundOutcome.REPLY_POSTED -> {
                val fresh = freshSeat(seat)
                statuses[seat.seatId] =
                    if (!fresh.verificationReady) {
                        WebSeatStatus.NEEDS_VERIFY
                    } else {
                        WebSeatStatus.ONLINE
                    }
                notifyChanged()
                true
            }
            DirectDmRoundOutcome.FAILURE_NOTICE_POSTED -> true
            // Pending outcome retained; cursor must not advance.
            DirectDmRoundOutcome.RETRY_LATER -> false
        }
    }

    private suspend fun handle(
        seat: WebSeatRecord,
        site: ResolvedWebSeatSite,
        runtime: SeatRuntime,
        transport: PlatformChannelMcpTransport,
        channelId: String,
        message: wherevercode.agent.core.agent.PlatformChannelMessage,
    ): Boolean {
        val root = message.replyTo?.let { runtime.msgRoot[it] }
        val isDM = runtime.dmChannels.contains(channelId)
        if (runtime.canonicalAgentId == null) {
            // Never judge a structured mention before the canonical
            // identity is known: a merged seat would silently swallow
            // it and advance the cursor past the message.
            runCatching { transport.seatActiveInstance() }
                .getOrNull()?.agentId?.takeIf { it.isNotBlank() }
                ?.let { runtime.canonicalAgentId = it }
        }
        val hit = WebSeatGate.shouldRespond(
            senderId = message.agentId,
            ownerAgentId = ownerAgentId,
            seatAgentId = seat.effectivePlatformAgentId,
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
            seatAgentAliases = setOfNotNull(runtime.canonicalAgentId),
        )
        if (root != null && OwnerIdentity.isOwner(message.agentId, ownerAgentId)) {
            runtime.msgRoot[message.id] = root
        }
        if (!hit) return true
        // 单聊直连：owner 私聊不走 claim/派单/当值，直接喂本机内嵌页，
        // 回复贴回私聊留历史。频道消息仍走下面的 claim 纪律。
        if (isDM) {
            return handleDirectDM(seat, runtime, transport, channelId, message)
        }
        // Pending-first: a generated channel reply whose post
        // failed retries only the post (same effectKeys, claim
        // fields on chunk 0); the page is never re-asked (326).
        runtime.pendingChannel[message.id]?.let { pending ->
            // 回帖前查已有回帖：上次其实已发齐（响应丢了）就
            // 不重发，清 pending 越过游标。
            if (alreadyRepliedOnServer(
                    seat, runtime, transport, channelId, message.id,
                    pending.chunks.size)) {
                diag(
                    seat, WebSeatDiagEventType.REPLY_DEDUP_SKIPPED,
                    outcome = "skipped",
                    channelId = channelId, messageId = message.id,
                    counts = mapOf(
                        "chunks" to pending.chunks.size,
                        "pending_retry" to 1,
                    ),
                )
                runtime.pendingChannel.remove(message.id)
                runtime.msgRoot[message.id] = pending.effectiveRoot
                statuses[seat.seatId] = WebSeatStatus.ONLINE
                notifyChanged()
                return true
            }
            beatBeforeReply(seat)
            return try {
                pending.chunks.forEachIndexed { index, chunk ->
                    val postedId = transport.postMessageEx(
                        channelId = channelId,
                        text = chunk,
                        replyTo = message.id,
                        effectKey = "webseat-${seat.seatId}-${message.id}-$index",
                        claimMessageId = if (index == 0) message.id else null,
                        claimVersion = if (index == 0) pending.claimVersion else null,
                        instance = if (index == 0) seat.seatId else null,
                        threadKey = message.threadKey,
                        logicalRequestId = "$channelId:${message.id}:" +
                            seat.effectivePlatformAgentId,
                        replyPart = index,
                    )
                    if (postedId.isNotEmpty()) {
                        runtime.msgRoot[postedId] = pending.effectiveRoot
                    }
                }
                runtime.pendingChannel.remove(message.id)
                runtime.msgRoot[message.id] = pending.effectiveRoot
                diag(
                    seat, WebSeatDiagEventType.REPLY_POSTED,
                    outcome = "ok",
                    channelId = channelId, messageId = message.id,
                    counts = mapOf(
                        "chunks" to pending.chunks.size,
                        "reply_chars" to pending.chunks.sumOf { it.length },
                        "pending_retry" to 1,
                    ),
                )
                statuses[seat.seatId] = WebSeatStatus.ONLINE
                notifyChanged()
                true
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // 409 duplicate_reply: the other leg already
                // completed this logical request. Clear pending
                // and advance; retaining it would re-post forever.
                if (WebSeatReplyDedup.isDuplicateReplyError(e.message)) {
                    runtime.pendingChannel.remove(message.id)
                    runtime.msgRoot[message.id] = pending.effectiveRoot
                    diag(
                        seat, WebSeatDiagEventType.REPLY_DEDUP_SKIPPED,
                        outcome = "skipped",
                        channelId = channelId, messageId = message.id,
                        counts = mapOf(
                            "chunks" to pending.chunks.size,
                            "pending_retry" to 1,
                        ),
                    )
                    statuses[seat.seatId] = WebSeatStatus.ONLINE
                    notifyChanged()
                    return true
                }
                diag(
                    seat, WebSeatDiagEventType.REPLY_FAILED,
                    outcome = "fail",
                    channelId = channelId, messageId = message.id,
                    errorCode = WebSeatDiagSanitize.errorCodeOf(e),
                    counts = mapOf(
                        "chunks" to pending.chunks.size,
                        "pending_retry" to 1,
                    ),
                )
                Log.e("WebSeatEngine", "pending channel post retry failed", e)
                false
            }
        }
        // 串行整轮租约：健康门→claim→提问同一租约内，
        // 排队发生在 claim 之前，不吃 claim 180 秒封顶，
        // 健康结论不被中间驱逐过期。内层 healthGate/ask
        // 凭协程租约标记跳过重复取闸。
        return sessionFor(seat).withActivationRound {
            handleDutyHealthClaimAsk(
                seat, site, runtime, transport, channelId, message)
        }
    }

    private suspend fun handleDutyHealthClaimAsk(
        seat: WebSeatRecord,
        site: ResolvedWebSeatSite,
        runtime: SeatRuntime,
        transport: PlatformChannelMcpTransport,
        channelId: String,
        message: wherevercode.agent.core.agent.PlatformChannelMessage,
    ): Boolean {
        // Duty gate first: standby instances must not touch the composer.
        // Server claim repeats the check atomically; query failure is
        // fail-closed and does not advance the cursor.
        val active = try {
            transport.seatActiveInstance()
        } catch (e: Exception) {
            return false
        }
        activeInstances[seat.seatId] = active
        if (active.agentId.isNotBlank()) {
            runtime.canonicalAgentId = active.agentId
        }
        val unified = seat.customSiteId != null
        if ((unified || active.instanceId != null) &&
            active.instanceId != seat.seatId
        ) return true
        // Channel: always an independent session (Funk
        // 2026-12-19); root only tracks this message.
        val effectiveRoot = "$channelId|${message.id}"
        val stripped = WebSeatGate.stripMentions(message.text, site.mentionHandles)
        val question = stripped.ifEmpty { message.text }
        val session = sessionFor(seat)
        val instance = seat.seatId

        // 实测门：未验证席位四门全过前只观察、不自动应答。
        // 与健康门同纪律——只登记跳过、把消息留给其他席位，
        // 状态如实标「待实测」，绝不抢答。
        val fresh = freshSeat(seat)
        if (!fresh.verificationReady) {
            try {
                claimWithDiag(seat, transport, channelId, message.id, instance, probeOnly = true)
            } catch (ignored: Exception) {
                // 登记失败不致命：下一条消息继续，汇总通知最多迟到。
            }
            statuses[seat.seatId] = WebSeatStatus.NEEDS_VERIFY
            notifyChanged()
            return true
        }

        // 健康门：不健康的席位只登记跳过（平台据此在总期限后发一条
        // 汇总通知），把消息留给其他健康席位，绝不抢答后只回失败。
        var health = session.healthGate()
        if (health == WebSeatSession.Health.SOFT) {
            delay(2500)
            health = session.healthGate()
        }
        run {
            // 351/353 diagnosis only (no behaviour change):
            // why healthy/accepting read false screen-off,
            // and which geometry layer is zero (B1 counts:
            // webview/container/attached/display + inner).
            val st = session.lastProbe
            diag(
                seat, WebSeatDiagEventType.HEALTH_RESULT,
                outcome = health.name.lowercase(),
                channelId = channelId, messageId = message.id,
                counts = mapOf(
                    "engine_id" to engineId,
                    "probe_null" to if (st == null) 1 else 0,
                    "href_class" to
                        WebSeatDiagPolicy.hrefClass(st?.href),
                    "composer" to if (st?.composer == true) 1 else 0,
                    "any_composer" to
                        if (st?.anyComposer == true) 1 else 0,
                    "vis_composer" to
                        if (st?.visibleComposer == true) 1 else 0,
                    "limit_page" to
                        if (st?.limitPage == true) 1 else 0,
                    "login_reason" to session.lastLoginReasonCode,
                    "inner_width" to (st?.innerWidth ?: -1),
                    "inner_height" to (st?.innerHeight ?: -1),
                    "healthy_snapshot" to
                        if (loggedInSeats.contains(seat.seatId)) 1 else 0,
                    "healthy_source_snapshot" to 1,
                ) + (st?.claudeRejCounts() ?: emptyMap()) +
                    (st?.gptRejCounts() ?: emptyMap()) +
                    session.geometryDiagCounts(),
            )
        }
        if (health != WebSeatSession.Health.OK) {
            if (health == WebSeatSession.Health.SOFT) {
                val rounds = (runtime.softRounds[message.id] ?: 0) + 1
                runtime.softRounds[message.id] = rounds
                if (WebSeatGeometryRecovery
                        .holdCursorForSoft(rounds)) {
                    Log.w("WebSeatEngine", "tag=health_soft_retry " +
                        "round=" + rounds + "/" +
                        SoftRetryPolicy.MAX_ROUNDS)
                    return false
                }
            }
            try {
                claimWithDiag(seat, transport, channelId, message.id, instance, probeOnly = true)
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
            claimWithDiag(seat, transport, channelId, message.id, instance)
        } catch (e: Exception) {
            return false
        }
        if (claim.state == "held" || claim.state == "priority_wait") {
            delay(claim.retryAfter.coerceIn(1, 50) * 1000L)
            claim = try {
                claimWithDiag(seat, transport, channelId, message.id, instance)
            } catch (e: Exception) {
                return false
            }
        }
        when (claim.state) {
            "completed", "unknown", "exhausted", "standby" -> return true
            // We passed our instance yet the server cannot match
            // it (registration/heartbeat lag): hold the cursor
            // and retry instead of silently swallowing the @.
            "duty_offline", "instance_required",
            "instance_not_registered" -> {
                Log.w("WebSeatEngine",
                    "claim ${claim.state} instance=$instance message=${message.id}")
                return false
            }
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
        var submittedFlag = false
        try {
            val (reply, href) = session.ask(
                question = question,
                target = WebSeatConversationPolicy.target(
                    isDM = false,
                    storedThread = runtime.threads[effectiveRoot]),
                onSubmitted = {
                    submittedFlag = true
                    try {
                        transport.renewClaim(
                            channelId, message.id, claimVersion, submitted = true,
                        )
                    } catch (ignored: Exception) {
                        // 标记失败不致命：回帖时平台仍会校版本。
                    }
                },
                diagRef = WebSeatDiagRef(channelId, message.id),
            )
            renewJob.cancel()
            val chunks = chunkWebSeatText(reply)
            // Store before posting: a post failure retries only
            // the post next cycle, claim stays uncompleted
            // until chunk 0 lands (326).
            runtime.pendingChannel[message.id] = PendingChannelReply(
                chunks = chunks, claimVersion = claimVersion,
                href = href, effectiveRoot = effectiveRoot)
            // 回帖前查已有回帖防重复（已有接口
            // agent_channel_messages）；已发齐就清 pending
            // 不重发，查失败 fail-open 到 effectKey 幂等。
            if (alreadyRepliedOnServer(
                    seat, runtime, transport, channelId, message.id,
                    chunks.size)) {
                diag(
                    seat, WebSeatDiagEventType.REPLY_DEDUP_SKIPPED,
                    outcome = "skipped",
                    channelId = channelId, messageId = message.id,
                    counts = mapOf("chunks" to chunks.size),
                )
                runtime.pendingChannel.remove(message.id)
                runtime.msgRoot[message.id] = effectiveRoot
                runtime.softRounds.remove(message.id)
                statuses[seat.seatId] = WebSeatStatus.ONLINE
                notifyChanged()
                return true
            }
            beatBeforeReply(seat)
            try {
                chunks.forEachIndexed { index, chunk ->
                    val postedId = transport.postMessageEx(
                        channelId = channelId,
                        text = chunk,
                        replyTo = message.id,
                        effectKey = "webseat-${seat.seatId}-${message.id}-$index",
                        claimMessageId = if (index == 0) message.id else null,
                        claimVersion = if (index == 0) claimVersion else null,
                        instance = if (index == 0) instance else null,
                        threadKey = message.threadKey,
                        logicalRequestId = "$channelId:${message.id}:" +
                            seat.effectivePlatformAgentId,
                        replyPart = index,
                    )
                    if (postedId.isNotEmpty()) runtime.msgRoot[postedId] = effectiveRoot
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // 409 duplicate_reply: the other leg already
                // completed this logical request. Clear pending
                // and advance instead of retaining it for retry.
                if (WebSeatReplyDedup.isDuplicateReplyError(e.message)) {
                    runtime.pendingChannel.remove(message.id)
                    runtime.msgRoot[message.id] = effectiveRoot
                    runtime.softRounds.remove(message.id)
                    diag(
                        seat, WebSeatDiagEventType.REPLY_DEDUP_SKIPPED,
                        outcome = "skipped",
                        channelId = channelId, messageId = message.id,
                        counts = mapOf("chunks" to chunks.size),
                    )
                    statuses[seat.seatId] = WebSeatStatus.ONLINE
                    notifyChanged()
                    return true
                }
                diag(
                    seat, WebSeatDiagEventType.REPLY_FAILED,
                    outcome = "fail",
                    channelId = channelId, messageId = message.id,
                    errorCode = WebSeatDiagSanitize.errorCodeOf(e),
                    counts = mapOf("chunks" to chunks.size),
                )
                Log.e("WebSeatEngine", "channel reply post failed; pending retained", e)
                return false
            }
            diag(
                seat, WebSeatDiagEventType.REPLY_POSTED,
                outcome = "ok",
                channelId = channelId, messageId = message.id,
                counts = mapOf(
                    "chunks" to chunks.size,
                    "reply_chars" to chunks.sumOf { it.length },
                ),
            )
            runtime.pendingChannel.remove(message.id)
            runtime.msgRoot[message.id] = effectiveRoot
            runtime.softRounds.remove(message.id)
            statuses[seat.seatId] = WebSeatStatus.ONLINE
            notifyChanged()
            return true
        } catch (e: CancellationException) {
            renewJob.cancel()
            try {
                transport.releaseClaim(
                    channelId, message.id, claimVersion,
                    if (submittedFlag) "submitted_unknown" else "not_submitted")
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
            val submitted = submittedFlag ||
                phase == "CONFIRM" || phase == "EXTRACT"
            val outcome = WebSeatAskPolicy.claimOutcome(submitted, sharedAttempts)
            try {
                transport.releaseClaim(channelId, message.id, claimVersion, outcome)
            } catch (ignored: Exception) {
            }
            Log.e("WebSeatEngine", "seat answer failed phase=$phase outcome=$outcome", e)
            return outcome != "not_submitted"
        }
    }
}
