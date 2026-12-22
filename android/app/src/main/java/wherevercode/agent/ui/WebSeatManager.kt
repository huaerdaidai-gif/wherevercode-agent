// WhereverCode Agent — Android
//
// 网页版 Agent 管理界面（与 iOS WebSeatViews 同构）：Agent 页的
// 「网页版 Agent」分节入口 → 管理页（已添加的席位 + 添加席位）
// → 席位浏览器页（完成 / 检测登录 + 内嵌 WebView，用户在官网
// 页面里登录，密码不经 App 手）。
//
// WebView 托管：每个席位一张 WebView，平时挂在一个全屏垫底的
// 容器里保活（引擎提问用），打开浏览器页时临时搬进对话框，关
// 闭时搬回——同一张 WebView、同一份登录态。

package wherevercode.agent.ui

import android.app.Activity
import android.app.AlertDialog
import android.app.Dialog
import android.os.PowerManager
import java.io.File
import android.view.ViewGroup
import android.view.WindowManager
import android.view.inputmethod.InputMethodManager
import android.webkit.WebView
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.EditText
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import org.json.JSONArray
import wherevercode.agent.R
import wherevercode.agent.core.agent.PlatformChannelMcpTransport
import wherevercode.agent.core.webseat.WebSeatCustomSite
import wherevercode.agent.core.webseat.WebSeatEngine
import wherevercode.agent.core.webseat.WebSeatGeometryPolicy
import wherevercode.agent.core.webseat.WebSeatRecord
import wherevercode.agent.core.webseat.WebSeatPresets
import wherevercode.agent.core.webseat.WebSeatSite
import wherevercode.agent.core.webseat.WebSeatStatus
import wherevercode.agent.core.webseat.WebSeatStore
import wherevercode.agent.core.webseat.WebSeatWebViewHost

/**
 * 席位 WebView 的保活容器（挂在 Activity 的 decorView 最底层）。
 *
 * 必须是全屏尺寸，绝不能用 1×1 之类的小尺寸：246 版在真机上实测，
 * 1×1 容器里 WebView 的页面视口是 0×0（innerWidth/innerHeight 均为
 * 0），输入框拿不到可见几何、focus() 永远落空，引擎的页面校验阶段
 * 必然超时——席位在后台永远答不了话。容器垫在界面最底层（index 0），
 * App 自己的界面盖在上面，用户看不见它、不受它触摸影响。
 */
class WebSeatHost(private val activity: Activity) : WebSeatWebViewHost {
    // One pending global-layout rescue per view: repeated
    // probes screen-off (no global layout firing) must
    // not accumulate listeners (Claude non-blocking).
    private val pendingGlobalLayout: MutableSet<android.view.View> =
        java.util.Collections.newSetFromMap(
            java.util.WeakHashMap())
    private val containerDelegate = lazy {
        FrameLayout(activity).apply {
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
            isClickable = false
            isFocusable = false
        }.also { host ->
            (activity.window.decorView as? ViewGroup)?.addView(host, 0)
        }
    }
    private val container: FrameLayout by containerDelegate

    private val offscreen = SeatOffscreenDisplay(activity)

    override fun createWebView(providerId: String): WebView =
        if (providerId == "doubao" || providerId == "gemini") {
            SeatWebView(activity).apply {
                isFocusable = false
                isFocusableInTouchMode = false
            }
        } else {
            createWebView()
        }

    override fun createWebView(): WebView = WebView(activity).apply {
        // Born hidden-hosted: never focusable until the visible
        // login browser explicitly enables it (openBrowser).
        isFocusable = false
        isFocusableInTouchMode = false
    }

    override fun attachBackground(webView: WebView) {
        detach(webView)
        // Background seat must never raise the soft keyboard:
        // JS focus() into the page composer would otherwise pop
        // it over the chat (same root cause as iOS).
        webView.isFocusable = false
        webView.isFocusableInTouchMode = false
        webView.clearFocus()
        // Returning from the visible login browser must not leave
        // its soft keyboard floating over the host UI.
        (activity.getSystemService(Activity.INPUT_METHOD_SERVICE) as? InputMethodManager)
            ?.hideSoftInputFromWindow(webView.windowToken, 0)
        container.addView(
            webView,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            ),
        )
        // 353: layout may not have run yet (install restart);
        // recover geometry now and again on the next frame.
        ensureGeometry(webView)
        webView.post { ensureGeometry(webView) }
    }

    override fun dispose() {
        offscreen.release()
        val root = if (containerDelegate.isInitialized()) container else null
        try {
            while (root != null && root.childCount > 0) {
                val child = root.getChildAt(0)
                root.removeViewAt(0)
                (child as? WebView)?.let { try { it.destroy() } catch (_: Throwable) {} }
            }
        } catch (_: Throwable) {}
        try { (root?.parent as? ViewGroup)?.removeView(root) } catch (_: Throwable) {}
    }

    override fun detach(webView: WebView) {
        (webView.parent as? ViewGroup)?.removeView(webView)
    }

    override fun geometryCounts(
        webView: WebView,
    ): Map<String, Int> {
        // Bounds-read failure must degrade to -1 layers,
        // never throw into the health gate / diagnostics.
        return try {
        val parent = webView.parent as? ViewGroup
        val dm = activity.resources.displayMetrics
        mapOf(
            "webview_w" to webView.width,
            "webview_h" to webView.height,
            "container_w" to (parent?.width ?: -1),
            "container_h" to (parent?.height ?: -1),
            "attached" to
                if (webView.isAttachedToWindow) 1 else 0,
            "display_w" to dm.widthPixels,
            "display_h" to dm.heightPixels,
        )
        } catch (_: Exception) {
            mapOf(
                "webview_w" to -1, "webview_h" to -1,
                "container_w" to -1, "container_h" to -1,
                "attached" to -1,
                "display_w" to -1, "display_h" to -1,
            )
        }
    }

    override fun ensureGeometry(
        webView: WebView, force: Boolean,
    ) {
        routeForScreenState(webView)
        ensureViewGeometry(webView, force)
    }

    /** 363 fallback, off unless the flag file exists: screen off
     *  moves a doubao/gemini WebView to a virtual display, screen
     *  on moves it back. Runs on every engine wake. */
    private fun routeForScreenState(webView: WebView) {
        if (webView !is SeatWebView) return
        val power = activity.getSystemService(Activity.POWER_SERVICE) as PowerManager
        val enabled = File(activity.getExternalFilesDir(null), "webseat_vd").exists()
        // Only move views we own the parent of: never pull one
        // out of the visible login dialog.
        if (enabled && !power.isInteractive &&
            containerDelegate.isInitialized() && webView.parent === container
        ) {
            offscreen.take(webView)
        } else if (power.isInteractive && offscreen.holds(webView)) {
            attachBackground(webView)
        }
    }

    /** Geometry core on a plain View so the actual-size
     * contract is testable: Robolectric's WebView shadow
     * resets actual frame to 0x0 even after layout()
     * (measured/container stay real), so WebView actual
     * width cannot be asserted there. On device this is
     * the same code path the seat WebView runs. */
    fun ensureViewGeometry(
        webView: android.view.View, force: Boolean,
    ) {
        // 353 B1: [force] means the page probe reported
        // inner <= 0; native size may be non-zero while the
        // renderer viewport is zero, so recovery must run
        // regardless of webView.width/height then.
        if (!force && !WebSeatGeometryPolicy.needsRecovery(
                webView.width, webView.height)) return
        val parent = webView.parent as? ViewGroup
        // Prefer the container's measured size, then the
        // window visible frame (excludes system bars),
        // then display metrics as last resort.
        val visible = android.graphics.Rect()
        activity.window.decorView
            .getWindowVisibleDisplayFrame(visible)
        val dm = activity.resources.displayMetrics
        val (w, h) = WebSeatGeometryPolicy.resolveSize(
            parent?.width ?: 0, parent?.height ?: 0,
            if (visible.width() > 0) visible.width()
            else dm.widthPixels,
            if (visible.height() > 0) visible.height()
            else dm.heightPixels)
        // Container first: MATCH_PARENT against an unlaid-out
        // decorView is how the seat ended up 0x0.
        if (parent != null &&
            WebSeatGeometryPolicy.needsRecovery(
                parent.width, parent.height)) {
            parent.measure(
                android.view.View.MeasureSpec.makeMeasureSpec(
                    w, android.view.View.MeasureSpec.EXACTLY),
                android.view.View.MeasureSpec.makeMeasureSpec(
                    h, android.view.View.MeasureSpec.EXACTLY))
            parent.layout(0, 0, w, h)
        }
        // Layout params must survive the next system
        // layout pass (GPT B2 device-shape test: explicit
        // pixel params were re-zeroed by the following
        // traversal while measured size stayed real).
        // Claude B3 comment alignment: the container
        // branch above already stretched a zero parent to
        // w x h, so with any parent present this takes
        // MATCH_PARENT and tracks the container (resize
        // included); the explicit-size else is reachable
        // only when parent == null (detached view), where
        // MATCH_PARENT has nothing to track.
        webView.layoutParams =
            if (parent != null &&
                !WebSeatGeometryPolicy.needsRecovery(
                    parent.width, parent.height)) {
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT)
            } else {
                FrameLayout.LayoutParams(w, h)
            }
        webView.measure(
            android.view.View.MeasureSpec.makeMeasureSpec(
                w, android.view.View.MeasureSpec.EXACTLY),
            android.view.View.MeasureSpec.makeMeasureSpec(
                h, android.view.View.MeasureSpec.EXACTLY))
        webView.layout(0, 0, w, h)
        webView.requestLayout()
        // Bounded next-frame re-apply as well: whichever
        // of post/global-layout runs after the system
        // pass that re-zeroed the seat restores it once.
        webView.post {
            if (WebSeatGeometryPolicy.needsRecovery(
                    webView.width, webView.height)) {
                webView.measure(
                    android.view.View.MeasureSpec
                        .makeMeasureSpec(
                            w, android.view.View
                                .MeasureSpec.EXACTLY),
                    android.view.View.MeasureSpec
                        .makeMeasureSpec(
                            h, android.view.View
                                .MeasureSpec.EXACTLY))
                webView.layout(0, 0, w, h)
            }
        }
        // Next-pass verification (GPT B2): the following
        // system layout pass re-zeroed the actual size
        // while measured size stayed real. One bounded
        // global-layout check re-applies the manual pass
        // once if that happens; the listener removes
        // itself first, so it cannot loop.
        val observer = webView.viewTreeObserver
        if (observer.isAlive &&
            pendingGlobalLayout.add(webView)) {
            lateinit var listener:
                android.view.ViewTreeObserver
                    .OnGlobalLayoutListener
            listener = android.view.ViewTreeObserver
                .OnGlobalLayoutListener {
                    pendingGlobalLayout.remove(webView)
                    if (observer.isAlive) {
                        observer
                            .removeOnGlobalLayoutListener(
                                listener)
                    }
                    if (WebSeatGeometryPolicy
                            .needsRecovery(
                                webView.width,
                                webView.height)) {
                        webView.measure(
                            android.view.View.MeasureSpec
                                .makeMeasureSpec(
                                    w,
                                    android.view.View
                                        .MeasureSpec.EXACTLY),
                            android.view.View.MeasureSpec
                                .makeMeasureSpec(
                                    h,
                                    android.view.View
                                        .MeasureSpec.EXACTLY))
                        webView.layout(0, 0, w, h)
                    }
                }
            observer.addOnGlobalLayoutListener(listener)
        }
    }
}

class WebSeatManager(
    private val activity: Activity,
    private val engine: WebSeatEngine,
    private val store: WebSeatStore,
    private val host: WebSeatHost,
    /** 机主自己的平台传输（拉频道名单用）；未配置平台时为 null。 */
    private val appTransportProvider: () -> PlatformChannelMcpTransport?,
) {
    private var dialog: Dialog? = null
    private var content: LinearLayout? = null

    /** 平台已有站点定义（web_seat_site_list 拉取缓存）；null = 还没拉到。 */
    private var platformSites: List<PlatformWebSeatSite>? = null
    private var platformSitesError: String? = null
    private var platformSitesLoading = false
    private val joiningPlatformSeatIds = mutableSetOf<String>()

    init {
        engine.onStatusesChanged = {
            activity.runOnUiThread { render() }
        }
    }

    fun show() {
        engine.seats().forEach { engine.refreshInstances(it) }
        val root = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        val scroll = ScrollView(activity).apply { addView(root) }
        content = root
        val d = Dialog(activity)
        d.setContentView(scroll)
        d.setOnDismissListener {
            dialog = null
            content = null
        }
        dialog = d
        render()
        fetchPlatformSites()
        d.show()
        d.window?.setLayout(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
        )
    }

    private fun render() {
        val root = content ?: return
        root.removeAllViews()
        root.setPadding(dp(16), dp(16), dp(16), dp(16))
        root.addView(
            UiKit.text(activity, "网页版 Agent", 22f, R.color.text_primary, bold = true),
        )
        root.addView(sectionTitle("已添加的席位"))
        val seats = store.listSeats()
        if (seats.isEmpty()) {
            root.addView(noteCard("还没有网页版 Agent。在下面添加一个，然后在打开的网页里登录你的账号。"))
        } else {
            seats.forEach { seat -> root.addView(seatCard(seat)) }
        }
        root.addView(
            UiKit.text(
                activity,
                "席位只在 App 打开时在线；关掉 App 就休息中，不会冒充常驻。",
                12f, R.color.text_secondary,
            ).apply { setPadding(0, dp(6), 0, 0) },
        )
        renderPlatformSites(root, seats)
        root.addView(sectionTitle("添加席位"))
        for (preset in WebSeatPresets.ALL) {
            val existing = seats.firstOrNull { it.platformAgentId == preset.seatId }
            val row = UiKit.horizontal(activity).apply {
                setBackgroundResource(R.drawable.bg_card)
                setPadding(dp(14), dp(12), dp(14), dp(12))
            }
            if (existing != null) {
                row.addView(
                    UiKit.text(activity, preset.displayName, 15f, R.color.text_primary),
                    LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
                )
                row.addView(UiKit.text(activity, "已添加", 13f, R.color.text_secondary))
            } else {
                row.addView(
                    UiKit.text(
                        activity, "＋ 添加 ${preset.displayName}",
                        15f, R.color.accent, bold = true,
                    ).apply {
                        setOnClickListener {
                            showCustomSiteForm(preset.name, preset.entryUrl)
                        }
                    },
                    LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
                )
                row.addView(UiKit.text(
                    activity,
                    when (preset.verificationLevel) {
                        "verified" -> "${preset.region} · 已实测（本机仍须四门）"
                        "first_batch_unverified" ->
                            "${preset.region} · 首批待实测"
                        else -> "${preset.region} · 二批候选未实测"
                    },
                    13f, R.color.text_secondary,
                ))
            }
            root.addView(row)
        }
        for (custom in engine.customSites()) {
            val existing = seats.firstOrNull { it.customSiteId == custom.id }
            val row = UiKit.horizontal(activity).apply {
                setBackgroundResource(R.drawable.bg_card)
                setPadding(dp(14), dp(12), dp(14), dp(12))
            }
            if (existing != null) {
                row.addView(
                    UiKit.text(activity, custom.displayName, 15f, R.color.text_primary),
                    LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
                )
                row.addView(UiKit.text(activity, "自定义 · 已添加", 13f, R.color.text_secondary))
                row.addView(actionButton("删条目") { confirmDeleteCustom(custom) })
            } else {
                row.addView(
                    UiKit.text(activity, "＋ 添加 ${custom.displayName}", 15f, R.color.accent, bold = true)
                        .apply { setOnClickListener { addCustomSeat(custom) } },
                    LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
                )
                row.addView(UiKit.text(activity, "自定义", 13f, R.color.text_secondary))
                row.addView(actionButton("删除") { confirmDeleteCustom(custom) })
            }
            root.addView(row)
        }
        val customAdd = UiKit.text(
            activity, "＋ 自定义站点（填网址添加）", 15f, R.color.accent, bold = true,
        ).apply {
            setBackgroundResource(R.drawable.bg_card)
            setPadding(dp(14), dp(12), dp(14), dp(12))
            setOnClickListener { showCustomSiteForm() }
        }
        root.addView(customAdd)
        root.addView(
            UiKit.text(
                activity,
                "登录在官网页面里完成，密码只输在网页里，不经过 App。添加后席位会加入你现有的全部频道，可在「服务的频道」里改。自定义站点用通用驱动：先只观察，在 App 里实测一轮真实收发通过后才开始自动应答。",
                12f, R.color.text_secondary,
            ).apply { setPadding(0, dp(6), 0, 0) },
        )
    }

    private fun seatCard(seat: WebSeatRecord): LinearLayout {
        val card = UiKit.vertical(activity).apply {
            setBackgroundResource(R.drawable.bg_card)
            setPadding(dp(14), dp(12), dp(14), dp(12))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(10) }
        }
        val header = UiKit.horizontal(activity)
        header.addView(
            UiKit.text(activity, seat.effectiveDisplayName, 16f, R.color.text_primary, bold = true),
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
        )
        header.addView(
            UiKit.text(activity, statusLabel(seat), 13f, R.color.text_secondary),
        )
        card.addView(header)
        val dutyLabel = dutyLabel(seat.dutyRole)
        card.addView(UiKit.text(
            activity,
            listOf(seat.effectivePlatformAgentId, seat.accountLabel, dutyLabel)
                .filter { it.isNotBlank() }.joinToString(" · "),
            12f, R.color.text_secondary,
        ))
        val actions = UiKit.horizontal(activity).apply { setPadding(0, dp(8), 0, 0) }
        actions.addView(actionButton("打开 / 登录") { openBrowser(seat) })
        actions.addView(actionButton("重新检测") {
            engine.refreshLogin(seat)
            engine.refreshInstances(seat)
            toast("正在重新检测登录状态…")
        })
        actions.addView(actionButton("服务的频道") { pickChannels(seat) })
        actions.addView(actionButton("删除") { confirmDelete(seat) })
        card.addView(actions)
        if (!store.hasToken(seat.seatId)) {
            val retryRow = UiKit.horizontal(activity).apply { setPadding(0, dp(6), 0, 0) }
            retryRow.addView(actionButton("重新签发令牌") {
                toast("正在重新签发令牌…")
                engine.retryProvision(seat) { failure ->
                    activity.runOnUiThread {
                        render()
                        toast(failure ?: "令牌已签发，席位已加入频道")
                    }
                }
            })
            card.addView(retryRow)
            card.addView(
                UiKit.text(
                    activity,
                    "令牌没签发下来，席位进不了频道。点上面重新签发，不用删掉重加，登录状态保留。",
                    12f, R.color.text_secondary,
                ),
            )
        }
        val toggleRow = UiKit.horizontal(activity).apply { setPadding(0, dp(6), 0, 0) }
        toggleRow.addView(
            UiKit.text(activity, "启用", 14f, R.color.text_primary),
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
        )
        val toggle = Switch(activity).apply {
            isChecked = seat.enabled
            setOnCheckedChangeListener { _, checked -> engine.setEnabled(seat, checked) }
        }
        toggleRow.addView(toggle)
        card.addView(toggleRow)
        if (seat.requiresLiveVerification) {
            val gates = "登录 ${if (seat.verifiedLogin) "✓" else "…"} · " +
                "发送 ${if (seat.verifiedSend) "✓" else "…"} · " +
                "抽取 ${if (seat.verifiedExtract) "✓" else "…"} · " +
                "完成 ${if (seat.verifiedCompletion) "✓" else "…"}"
            card.addView(
                UiKit.text(
                    activity, "${if (seat.isGenericDriver) "自定义站点 · 通用驱动" else "专用驱动 · 待实测"} · 实测门：$gates",
                    12f, R.color.text_secondary,
                ).apply { setPadding(0, dp(8), 0, 0) },
            )
            if (seat.verificationReady) {
                card.addView(
                    UiKit.text(activity, "已通过实测，可以自动应答。", 12f, R.color.text_secondary),
                )
            } else {
                val verifyRow = UiKit.horizontal(activity).apply { setPadding(0, dp(6), 0, 0) }
                verifyRow.addView(actionButton("实测验证（一轮真实收发）") {
                    toast("正在实测：会向本站真实发送一条验证消息…")
                    engine.verifyGenericSeat(seat) { failure ->
                        activity.runOnUiThread {
                            render()
                            toast(failure ?: "实测完成，三项全过")
                        }
                    }
                })
                card.addView(verifyRow)
                card.addView(
                    UiKit.text(
                        activity,
                        "先在上面「打开 / 登录」里登录，再点实测。未通过实测前只观察、不自动应答。",
                        12f, R.color.text_secondary,
                    ),
                )
            }
        }
        if (seat.dutyError.isNotBlank()) {
            card.addView(UiKit.text(
                activity, "当值设置失败：${seat.dutyError}",
                12f, R.color.text_secondary,
            ))
        }
        // 在岗设备（平台席位实例登记）：这个身份现在在哪些设备上岗。
        val instanceList = engine.instances[seat.seatId].orEmpty()
        if (instanceList.isNotEmpty()) {
            card.addView(
                UiKit.text(activity, "在岗设备", 13f, R.color.text_secondary, bold = true)
                    .apply { setPadding(0, dp(10), 0, dp(2)) },
            )
            for (inst in instanceList) {
                val line = StringBuilder()
                line.append(inst.alias.ifBlank { inst.instanceId })
                if (inst.instanceId == seat.seatId) line.append("（这台设备）")
                if (inst.answering) line.append(" · 应答中")
                line.append(
                    when (inst.state) {
                        "online" -> " · 在线"
                        "background" -> " · 后台休眠"
                        else -> " · 离线"
                    },
                )
                if (inst.isActive) line.append(" · 当值")
                val row = UiKit.horizontal(activity)
                row.addView(
                    UiKit.text(activity, line.toString(), 12f, R.color.text_secondary),
                    LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
                )
                if (!inst.isActive) {
                    row.addView(actionButton("设为当值") {
                        engine.setDuty(seat, inst.instanceId) { error ->
                            activity.runOnUiThread {
                                render()
                                toast(error ?: "已设为当值")
                            }
                        }
                    })
                }
                card.addView(row)
            }
            val active = engine.activeInstances[seat.seatId]
            card.addView(UiKit.text(
                activity,
                if (active?.instanceId == null) {
                    "当值：全部待命（统一席位不会自动应答）"
                } else {
                    "当值：${active.instanceId}；掉线不自动切换"
                },
                12f, R.color.text_secondary,
            ))
            if (active?.instanceId != null) {
                card.addView(actionButton("取消当值（全部待命）") {
                    engine.setDuty(seat, null) { error ->
                        activity.runOnUiThread {
                            render()
                            toast(error ?: "已取消当值")
                        }
                    }
                })
            }
        } else {
            card.addView(UiKit.text(activity, "当值：未拉到在岗设备", 12f, R.color.text_secondary))
            card.addView(actionButton("设本机当值") {
                engine.setDuty(seat, seat.seatId) { error ->
                    activity.runOnUiThread { render(); toast(error ?: "已设为当值") }
                }
            })
        }
        return card
    }

    private fun statusLabel(seat: WebSeatRecord): String {
        if (!seat.enabled) return WebSeatStatus.OFF.label
        if (!store.hasToken(seat.seatId)) return WebSeatStatus.NEEDS_TOKEN.label
        return engine.statuses[seat.seatId]?.label ?: WebSeatStatus.RESTING.label
    }

    private fun fetchChannelIds(): List<String> = try {
        appTransportProvider()?.listChannels()
            ?.filter { !it.archived && it.kind != "dm" }
            ?.map { it.id }
            ?: emptyList()
    } catch (e: Exception) {
        emptyList()
    }

    private fun addSeat(site: WebSeatSite) {
        toast("正在添加席位并签发令牌…")
        Thread {
            val (record, error) = engine.addSeat(site, fetchChannelIds())
            activity.runOnUiThread {
                render()
                if (error != null) {
                    toast(error)
                } else {
                    openBrowser(record)
                }
            }
        }.start()
    }

    private fun addCustomSeat(site: WebSeatCustomSite) {
        toast("正在添加席位并签发令牌…")
        Thread {
            val (record, error) = engine.addSeatForCustomSite(site, fetchChannelIds())
            activity.runOnUiThread {
                render()
                if (error != null) {
                    toast(error)
                } else {
                    openBrowser(record)
                }
            }
        }.start()
    }

    private fun dutyLabel(role: String): String = when (role) {
        "dev" -> "开发"
        "chat" -> "聊天"
        else -> "审查"
    }

    /**
     * 「平台已有站点」分节：其他设备已添加的站点定义，过滤掉本机
     * 已有的 platformAgentId 后逐条给「加入本机」。只读缓存状态，
     * 拉取在 [fetchPlatformSites] 后台跑，render 不触发网络。
     */
    private fun renderPlatformSites(root: LinearLayout, seats: List<WebSeatRecord>) {
        root.addView(sectionTitle("平台已有站点"))
        root.addView(
            UiKit.text(
                activity,
                "其他设备已添加的站点定义，加入后本机成为同一席位的实例，登录态留在本机。",
                12f, R.color.text_secondary,
            ).apply { setPadding(0, 0, 0, dp(6)) },
        )
        val error = platformSitesError
        val sites = platformSites
        when {
            error != null -> {
                root.addView(noteCard(error))
                val retryRow = UiKit.horizontal(activity).apply {
                    setPadding(0, dp(6), 0, 0)
                }
                retryRow.addView(actionButton("重新拉取") { fetchPlatformSites() })
                root.addView(retryRow)
            }
            sites == null -> root.addView(noteCard("正在拉取平台已有站点…"))
            else -> {
                val localIds = seats.map { it.platformAgentId }.toSet()
                val available = sites.filter { it.seatId !in localIds }
                if (available.isEmpty()) {
                    root.addView(
                        noteCard("平台上暂无可加入的站点：其他设备添加的站点会出现在这里，已加入本机的不在此列。"),
                    )
                } else {
                    available.forEach { site -> root.addView(platformSiteRow(site)) }
                }
            }
        }
    }

    private fun platformSiteRow(site: PlatformWebSeatSite): LinearLayout {
        val row = UiKit.horizontal(activity).apply {
            setBackgroundResource(R.drawable.bg_card)
            setPadding(dp(14), dp(12), dp(14), dp(12))
        }
        val texts = UiKit.vertical(activity)
        texts.addView(
            UiKit.text(activity, site.displayName, 15f, R.color.text_primary),
        )
        texts.addView(
            UiKit.text(
                activity,
                listOf(
                    site.seatId,
                    site.accountLabel,
                    dutyLabel(site.dutyRole),
                    site.providerId.takeIf { it.isNotBlank() && it != "custom" } ?: "",
                ).filter { it.isNotBlank() }.joinToString(" · "),
                12f, R.color.text_secondary,
            ),
        )
        if (site.entryUrl.isNotBlank()) {
            texts.addView(
                UiKit.text(activity, site.entryUrl, 12f, R.color.text_secondary),
            )
        }
        row.addView(
            texts,
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
        )
        val joining = site.seatId in joiningPlatformSeatIds
        row.addView(actionButton(if (joining) "加入中…" else "加入本机") {
            if (!joining) joinPlatformSite(site)
        })
        return row
    }

    /** 后台拉平台已有站点定义；无平台连接或拉取失败只显示可读提示。 */
    private fun fetchPlatformSites() {
        if (platformSitesLoading) return
        val transport = try {
            appTransportProvider()
        } catch (e: Exception) {
            platformSitesError =
                "拉取平台已有站点失败：${e.message ?: e.javaClass.simpleName}"
            render()
            return
        }
        if (transport == null) {
            platformSites = null
            platformSitesError =
                "未连接平台：先在设置里连好平台，这里会显示其他设备已添加的站点。"
            render()
            return
        }
        platformSitesLoading = true
        platformSitesError = null
        render()
        Thread {
            val result = try {
                Result.success(parsePlatformSites(transport.webSeatSites()))
            } catch (e: Exception) {
                Result.failure(e)
            }
            activity.runOnUiThread {
                platformSitesLoading = false
                result
                    .onSuccess {
                        platformSites = it
                        platformSitesError = null
                    }
                    .onFailure {
                        platformSitesError =
                            "拉取平台已有站点失败：${it.message ?: it.javaClass.simpleName}"
                    }
                render()
            }
        }.start()
    }

    private fun parsePlatformSites(array: JSONArray): List<PlatformWebSeatSite> {
        val out = mutableListOf<PlatformWebSeatSite>()
        for (i in 0 until array.length()) {
            val obj = array.optJSONObject(i) ?: continue
            val seatId = obj.optString("seat_id").trim()
            val entryUrl = obj.optString("entry_url").trim()
            if (seatId.isEmpty() || entryUrl.isEmpty()) continue
            val accountLabel = obj.optString("account_label").trim()
            val displayName = obj.optString("display_name").trim()
            // addCustomSite 传 name（非 display_name），免得本地再拼一层
            // 「（网页版） · 账号备注」后缀。
            val name = obj.optString("name").trim().ifBlank {
                displayName
                    .removeSuffix(
                        if (accountLabel.isEmpty()) "" else " · $accountLabel",
                    )
                    .removeSuffix("（网页版）")
                    .trim()
            }
            if (name.isEmpty()) continue
            // Dedicated providers display canonically (ChatGPT,
            // no 网页版 suffix) even when the platform definition
            // still carries the legacy name.
            val canonical = WebSeatPresets.canonicalName(
                obj.optString("provider_id").trim(),
            ) ?: WebSeatPresets.identify(entryUrl)
                ?.let { WebSeatPresets.canonicalName(it.providerId) }
            val shownName = canonical?.let {
                if (accountLabel.isEmpty()) it else "$it · $accountLabel"
            }
            val dutyRole = obj.optString("duty_role", "review").trim().lowercase()
                .takeIf { it in setOf("review", "dev", "chat") } ?: "review"
            out.add(
                PlatformWebSeatSite(
                    seatId = seatId,
                    name = name,
                    displayName = shownName ?: displayName.ifBlank {
                        if (accountLabel.isEmpty()) {
                            "$name（网页版）"
                        } else {
                            "$name（网页版） · $accountLabel"
                        }
                    },
                    entryUrl = entryUrl,
                    loginUrl = obj.optString("login_url").trim(),
                    accountLabel = accountLabel,
                    dutyRole = dutyRole,
                    providerId = obj.optString("provider_id").trim(),
                ),
            )
        }
        return out.distinctBy { it.seatId }
    }

    /**
     * 加入平台已有站点：走与自定义站点表单同一条 addCustomSite 路径，
     * 同入口网址 + 账号备注派生同一稳定 platformAgentId，本机只是
     * 该席位的新实例；dutySelf=false，不抢当值。
     */
    private fun joinPlatformSite(site: PlatformWebSeatSite) {
        if (!joiningPlatformSeatIds.add(site.seatId)) return
        render()
        toast("正在加入本机并签发令牌…")
        Thread {
            val (record, error) = try {
                engine.addCustomSite(
                    site.name,
                    site.entryUrl,
                    site.loginUrl,
                    fetchChannelIds(),
                    accountLabel = site.accountLabel,
                    dutyRole = site.dutyRole,
                    dutySelf = false,
                )
            } catch (e: Exception) {
                Pair(null, e.message ?: "加入失败")
            }
            activity.runOnUiThread {
                joiningPlatformSeatIds.remove(site.seatId)
                render()
                if (error != null) {
                    toast(error)
                } else if (record != null) {
                    toast("已加入本机：${record.effectiveDisplayName}，请在本机登录。")
                    if (dialog != null) openBrowser(record)
                    fetchPlatformSites()
                } else {
                    toast("加入失败：平台没有返回席位。")
                }
            }
        }.start()
    }

    /** 统一自定义站点表单：预设只预填名称/网址。 */
    private fun showCustomSiteForm(
        presetName: String = "",
        presetUrl: String = "",
    ) {
        val nameInput = EditText(activity).apply {
            hint = "站点名称（如：Gemini）"
            setText(presetName)
        }
        val homeInput = EditText(activity).apply {
            hint = "入口网址 https://example.com/chat"
            setText(presetUrl)
        }
        val loginInput = EditText(activity).apply {
            hint = "登录网址（可空，空着就用入口网址）"
        }
        val accountInput = EditText(activity).apply {
            hint = "账号备注（多账号区分，勿填密码）"
        }
        val dutyInput = EditText(activity).apply {
            hint = "职责：审查 / 开发 / 聊天"
            setText("审查")
        }
        val dutySelf = Switch(activity).apply {
            text = "本机当值"
            isChecked = false
        }
        val form = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(8), dp(16), dp(8))
            addView(nameInput)
            addView(homeInput)
            addView(loginInput)
            addView(accountInput)
            addView(dutyInput)
            addView(dutySelf)
            addView(UiKit.text(
                activity,
                "同一平台账号只建一个稳定席位，其他设备加入为实例。" +
                    "未实测站点先只观察，过登录/发送/抽取/完成判定门后才自动应答。" +
                    "无连接器验证的站点只能聊天/审查回帖，不能真领单提交。",
                12f, R.color.text_secondary,
            ))
        }
        AlertDialog.Builder(activity)
            .setTitle("自定义站点")
            .setView(form)
            .setPositiveButton("添加") { _, _ ->
                val dutyRole = when (dutyInput.text.toString().trim()) {
                    "开发", "dev" -> "dev"
                    "聊天", "chat" -> "chat"
                    else -> "review"
                }
                toast("正在添加站点并签发令牌…")
                Thread {
                    val (record, error) = engine.addCustomSite(
                        nameInput.text.toString(),
                        homeInput.text.toString(),
                        loginInput.text.toString(),
                        fetchChannelIds(),
                        accountLabel = accountInput.text.toString(),
                        dutyRole = dutyRole,
                        dutySelf = dutySelf.isChecked,
                    )
                    activity.runOnUiThread {
                        render()
                        if (error != null) {
                            toast(error)
                        } else if (record != null) {
                            openBrowser(record)
                        }
                    }
                }.start()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun confirmDeleteCustom(site: WebSeatCustomSite) {
        AlertDialog.Builder(activity)
            .setTitle("删除 ${site.displayName}？")
            .setMessage("自定义条目与绑定它的席位会一并删除；内置席位不受影响。")
            .setPositiveButton("删除") { _, _ ->
                engine.deleteCustomSite(site)
                render()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    /** 席位浏览器页：把席位 WebView 搬进对话框，用户在官网登录。 */
    private fun openBrowser(seat: WebSeatRecord) {
        val session = engine.sessionFor(seat)
        val webView = session.webViewOnMain()
        host.detach(webView)
        webView.isFocusable = true
        webView.isFocusableInTouchMode = true
        val root = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        val bar = UiKit.horizontal(activity).apply {
            setPadding(dp(12), dp(10), dp(12), dp(10))
        }
        lateinit var browserDialog: Dialog
        bar.addView(actionButton("完成") {
            host.attachBackground(webView)
            browserDialog.dismiss()
            engine.refreshLogin(seat)
        })
        bar.addView(
            UiKit.text(activity, seat.effectiveDisplayName, 16f, R.color.text_primary, bold = true),
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
        )
        bar.addView(actionButton("检测登录") {
            engine.refreshLogin(seat)
            toast("正在检测登录状态…")
        })
        root.addView(bar)
        root.addView(
            webView,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f,
            ),
        )
        browserDialog = Dialog(activity)
        browserDialog.setContentView(root)
        browserDialog.setOnDismissListener { host.attachBackground(webView) }
        if (webView.url.isNullOrBlank()) session.loadHome()
        browserDialog.show()
        browserDialog.window?.setLayout(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
        )
    }

    private fun pickChannels(seat: WebSeatRecord) {
        Thread {
            val all = try {
                appTransportProvider()?.listChannels() ?: emptyList()
            } catch (e: Exception) {
                emptyList()
            }
            // Real channels only: DMs are not served channels.
            // Prune DM ids wrongly stored on the seat.
            val dmIds = all.filter { it.kind == "dm" }.map { it.id }.toSet()
            val cleaned = seat.channelIds.filter { it !in dmIds }
            if (cleaned != seat.channelIds) {
                engine.setChannels(seat, cleaned)
            }
            val channels = all.filter { !it.archived && it.kind != "dm" }
            activity.runOnUiThread {
                if (channels.isEmpty()) {
                    toast("还没有可加入的频道（先连好平台、建好频道）。")
                    return@runOnUiThread
                }
                val names = channels.map { it.name.ifBlank { it.id } }.toTypedArray()
                val checked = BooleanArray(channels.size) { seat.channelIds.contains(channels[it].id) }
                AlertDialog.Builder(activity)
                    .setTitle("服务的频道")
                    .setMultiChoiceItems(names, checked) { _, which, on -> checked[which] = on }
                    .setPositiveButton("保存") { _, _ ->
                        val ids = channels.filterIndexed { i, _ -> checked[i] }.map { it.id }
                        engine.setChannels(seat, ids)
                        render()
                    }
                    .setNegativeButton("取消", null)
                    .show()
            }
        }.start()
    }

    private fun confirmDelete(seat: WebSeatRecord) {
        AlertDialog.Builder(activity)
            .setTitle("删除 ${seat.effectiveDisplayName}？")
            .setMessage("席位记录与它的平台令牌会一并删除；网页登录态是 App 全局共享的，不会因此清除。")
            .setPositiveButton("删除") { _, _ ->
                engine.deleteSeat(seat)
                render()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun sectionTitle(text: String): TextView =
        UiKit.text(activity, text, 13f, R.color.text_primary, bold = true).apply {
            setPadding(0, dp(14), 0, dp(6))
        }

    private fun noteCard(text: String): TextView =
        UiKit.text(activity, text, 14f, R.color.text_secondary).apply {
            setBackgroundResource(R.drawable.bg_card)
            setPadding(dp(14), dp(12), dp(14), dp(12))
        }

    private fun actionButton(label: String, onClick: () -> Unit): TextView =
        UiKit.text(activity, label, 12f, R.color.accent, bold = true).apply {
            setBackgroundResource(R.drawable.bg_chip)
            setPadding(dp(10), dp(6), dp(10), dp(6))
            setOnClickListener { onClick() }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { marginEnd = dp(8) }
        }

    private fun toast(message: String) {
        Toast.makeText(activity, message, Toast.LENGTH_LONG).show()
    }

    private fun dp(value: Int): Int = UiKit.dp(activity, value)
}

/** 平台已有站点定义（web_seat_site_list 一条）；不含登录态。 */
private data class PlatformWebSeatSite(
    /** 稳定席位编号，即本机加入后的 platformAgentId。 */
    val seatId: String,
    val name: String,
    val displayName: String,
    val entryUrl: String,
    val loginUrl: String,
    val accountLabel: String,
    val dutyRole: String,
    val providerId: String,
)
