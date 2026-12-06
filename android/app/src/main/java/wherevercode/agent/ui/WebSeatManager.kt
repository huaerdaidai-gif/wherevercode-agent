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
import android.content.Intent
import android.net.Uri
import android.view.ViewGroup
import android.view.WindowManager
import android.webkit.WebView
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import androidx.browser.customtabs.CustomTabsIntent
import wherevercode.agent.R
import wherevercode.agent.core.agent.PlatformChannelMcpTransport
import wherevercode.agent.core.webseat.DriverGate
import wherevercode.agent.core.webseat.WebSeatConsent
import wherevercode.agent.core.webseat.WebSeatConsentScope
import wherevercode.agent.core.webseat.WebSeatDriverRegistry
import wherevercode.agent.core.webseat.WebSeatEngine
import wherevercode.agent.core.webseat.WebSeatRecord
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
    private val container: FrameLayout by lazy {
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

    override fun createWebView(): WebView = WebView(activity)

    override fun attachBackground(webView: WebView) {
        detach(webView)
        container.addView(
            webView,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            ),
        )
    }

    override fun detach(webView: WebView) {
        (webView.parent as? ViewGroup)?.removeView(webView)
    }

    override fun openExternalTrustedBrowser(url: String) {
        activity.runOnUiThread {
            val uri = Uri.parse(url)
            try {
                CustomTabsIntent.Builder().build().launchUrl(activity, uri)
            } catch (_: Exception) {
                runCatching {
                    activity.startActivity(Intent(Intent.ACTION_VIEW, uri))
                }
            }
            Toast.makeText(
                activity,
                "Google 登录已转至系统受信浏览器，完成后请手动返回；App 不读取或回拷 Cookie。",
                Toast.LENGTH_LONG,
            ).show()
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
        val availableSites = WebSeatDriverRegistry.DEFAULT.allSites()
        root.addView(sectionTitle("添加席位（${availableSites.size} 站可插拔驱动）"))
        for (site in availableSites) {
            val existing = seats.firstOrNull { it.driverId == site.driverId }
            if (existing != null) {
                val row = UiKit.horizontal(activity).apply {
                    setBackgroundResource(R.drawable.bg_card)
                    setPadding(dp(14), dp(12), dp(14), dp(12))
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                    ).apply { bottomMargin = dp(6) }
                }
                row.addView(
                    UiKit.text(activity, site.displayName, 15f, R.color.text_primary),
                    LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
                )
                row.addView(UiKit.text(activity, "已添加", 13f, R.color.text_secondary))
                root.addView(row)
            } else {
                val add = UiKit.text(
                    activity, "＋ 一键添加 ${site.displayName}", 15f, R.color.accent, bold = true,
                ).apply {
                    setBackgroundResource(R.drawable.bg_card)
                    setPadding(dp(14), dp(12), dp(14), dp(12))
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                    ).apply { bottomMargin = dp(6) }
                    setOnClickListener { confirmOptInAndAddSeat(site) }
                }
                root.addView(add)
            }
        }
        root.addView(
            UiKit.text(
                activity,
                "登录在官网页面里完成，密码只输在网页里，不经过 App；Google 登录外跳系统浏览器且不回拷 Cookie。驱动默认「仅观察」，未通过实测门前不会自动发送。",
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
            UiKit.text(activity, seat.displayName, 16f, R.color.text_primary, bold = true),
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
        )
        header.addView(
            UiKit.text(activity, statusLabel(seat), 13f, R.color.text_secondary),
        )
        card.addView(header)
        card.addView(
            UiKit.text(
                activity,
                "驱动门：${seat.driverGate.label} · 授权：${seat.consentScope.label}",
                12f, R.color.text_secondary,
            ).apply { setPadding(0, dp(4), 0, 0) },
        )
        if (seat.submissionUnknownThreads.isNotEmpty()) {
            val lockRow = UiKit.vertical(activity).apply { setPadding(0, dp(6), 0, 0) }
            lockRow.addView(
                UiKit.text(
                    activity,
                    "存在 ${seat.submissionUnknownThreads.size} 条未确认发送锁（SUBMISSION_UNKNOWN），已禁止自动重发。",
                    12f, R.color.text_secondary,
                ),
            )
            lockRow.addView(actionButton("已人工核对，解除锁定") {
                seat.submissionUnknownThreads.toList().forEach { engine.resolveSubmissionUnknown(seat, it) }
                render()
            })
            card.addView(lockRow)
        }
        val actions = UiKit.horizontal(activity).apply { setPadding(0, dp(8), 0, 0) }
        actions.addView(actionButton("打开 / 登录") { openBrowser(seat) })
        actions.addView(actionButton("重新检测") {
            engine.refreshLogin(seat)
            engine.refreshInstances(seat)
            toast("正在重新检测登录状态…")
        })
        if (seat.manualHandoff) {
            actions.addView(actionButton("恢复自动") {
                engine.resumeFromHandoff(seat)
                render()
            })
        } else {
            actions.addView(actionButton("暂停并接管") {
                engine.pauseAndHandoff(seat)
                openBrowser(seat)
            })
        }
        card.addView(actions)
        val actions2 = UiKit.horizontal(activity).apply { setPadding(0, dp(6), 0, 0) }
        actions2.addView(actionButton("服务的频道") { pickChannels(seat) })
        actions2.addView(actionButton("删除") { confirmDelete(seat) })
        card.addView(actions2)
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
        val killRow = UiKit.horizontal(activity).apply { setPadding(0, dp(4), 0, 0) }
        killRow.addView(
            UiKit.text(activity, "安全停机（Kill Switch）", 13f, R.color.text_secondary),
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
        )
        val killToggle = Switch(activity).apply {
            isChecked = seat.killSwitch
            setOnCheckedChangeListener { _, checked -> engine.setKillSwitch(seat, checked) }
        }
        killRow.addView(killToggle)
        card.addView(killRow)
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
                card.addView(UiKit.text(activity, line.toString(), 12f, R.color.text_secondary))
            }
        }
        return card
    }

    private fun statusLabel(seat: WebSeatRecord): String {
        if (!seat.enabled) return WebSeatStatus.OFF.label
        if (seat.killSwitch) return WebSeatStatus.KILL_SWITCHED.label
        if (seat.manualHandoff) return WebSeatStatus.MANUAL_HANDOFF.label
        if (!store.hasToken(seat.seatId)) return WebSeatStatus.NEEDS_TOKEN.label
        if (seat.driverGate != DriverGate.READY) return WebSeatStatus.OBSERVE_ONLY.label
        return engine.statuses[seat.seatId]?.label ?: WebSeatStatus.RESTING.label
    }

    /** 逐站首次 Opt-in 授权确认（f916285d §2.5），默认「仅观察」。 */
    private fun confirmOptInAndAddSeat(site: WebSeatSite) {
        AlertDialog.Builder(activity)
            .setTitle("授权添加 ${site.displayName}")
            .setMessage(WebSeatConsent.baselineNotice(site))
            .setPositiveButton("仅观察（默认）") { _, _ ->
                addSeat(site, WebSeatConsentScope.OBSERVE_ONLY)
            }
            .setNeutralButton("允许发送") { _, _ ->
                addSeat(site, WebSeatConsentScope.ALLOW_SEND)
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun addSeat(
        site: WebSeatSite,
        consentScope: WebSeatConsentScope = WebSeatConsentScope.OBSERVE_ONLY,
    ) {
        toast("正在添加席位并签发令牌…")
        Thread {
            val channelIds = try {
                appTransportProvider()?.listChannels()
                    ?.filter { !it.archived }
                    ?.map { it.id }
                    ?: emptyList()
            } catch (e: Exception) {
                emptyList()
            }
            val (record, error) = engine.addSeat(
                site = site,
                channelIds = channelIds,
                consentScope = consentScope,
                grantConsent = true,
            )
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

    /** 席位浏览器页：把席位 WebView 搬进对话框，用户在官网登录。 */
    private fun openBrowser(seat: WebSeatRecord) {
        val session = engine.sessionFor(seat)
        val webView = session.webViewOnMain()
        host.detach(webView)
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
            UiKit.text(activity, seat.displayName, 16f, R.color.text_primary, bold = true),
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
        )
        if (!seat.site?.loginUrl.isNullOrBlank()) {
            bar.addView(actionButton("登录页") {
                session.loadLogin()
                toast("已打开官方登录页，请按指引完成登录。")
            })
        }
        bar.addView(actionButton("暂停并接管") {
            engine.pauseAndHandoff(seat)
            toast("已暂停自动驱动，当前页面交由你人工接管。")
        })
        bar.addView(actionButton("检测登录") {
            engine.refreshLogin(seat)
            toast("正在检测登录状态…")
        })
        root.addView(bar)
        val loginGuidance = seat.site?.loginGuidance?.trim()
        if (!loginGuidance.isNullOrEmpty()) {
            root.addView(
                UiKit.text(activity, loginGuidance, 12f, R.color.text_secondary).apply {
                    setBackgroundResource(R.drawable.bg_card)
                    setPadding(dp(12), dp(8), dp(12), dp(8))
                },
            )
        }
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
            val channels = try {
                appTransportProvider()?.listChannels()?.filter { !it.archived } ?: emptyList()
            } catch (e: Exception) {
                emptyList()
            }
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
            .setTitle("删除 ${seat.displayName}？")
            .setMessage("仅删除此网页席位记录与它的平台令牌，不影响设备、项目、模型或其他 Agent；网页登录态不会因此清除。")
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
