package wherevercode.agent.ui

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.view.View
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import androidx.appcompat.app.AlertDialog
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import wherevercode.agent.R
import wherevercode.agent.core.agent.PublicMcpOwnerClient

/**
 * 「已连接应用」屏（公开 MCP 机主确认面）。
 *
 * 纯渲染 + 回调，与 [McpPluginScreenController] 同形态：数据全部来自
 * MainActivity 传进来的 [State]（owner API 的真实响应），操作只调
 * 回调，网络在 MainActivity 后台线程做。服务端错误如实显示，
 * 空列表如实写空，绝不假装成功。
 *
 * 批准流程防钓鱼：须先开限时配对窗口，再输入外部网页上显示的
 * 一次性匹配码；读取频道消息默认不给，勾选才附带。
 */
class ConnectedAppsScreenController(
    private val context: Context,
    private val onBack: () -> Unit,
    private val onRefresh: () -> Unit,
    private val onOpenPairingWindow: () -> Unit,
    private val onApprove: (String, String, Boolean) -> Unit,
    private val onDeny: (String) -> Unit,
    private val onRevoke: (String) -> Unit,
    private val onCleanup: () -> Unit = {},
) {
    data class State(
        val loading: Boolean = false,
        val error: String? = null,
        val notice: String? = null,
        /** 配对窗口到期时刻（epoch 秒）；null 或已过期 = 未开启。 */
        val pairingExpiresAtEpochSec: Long? = null,
        val pending: List<PublicMcpOwnerClient.PendingRequest> = emptyList(),
        val authorizations: List<PublicMcpOwnerClient.Authorization> = emptyList(),
        /** 正在执行的操作标识（防重复点）；null = 空闲。 */
        val busyAction: String? = null,
    )

    val root: ScrollView = ScrollView(context).apply {
        visibility = View.GONE
        isFillViewport = true
    }

    private val content: LinearLayout = UiKit.vertical(context).apply {
        setPadding(dp(16), dp(8), dp(16), dp(20))
    }
    private val body: LinearLayout = UiKit.vertical(context)
    private val handler = Handler(Looper.getMainLooper())
    private var lastState: State = State()
    private var tickerRunning = false

    private val ticker = object : Runnable {
        override fun run() {
            if (root.visibility != View.VISIBLE) {
                tickerRunning = false
                return
            }
            render(lastState, keepScroll = true)
            handler.postDelayed(this, 1000L)
        }
    }

    init {
        root.addView(content)
        val header = UiKit.horizontal(context).apply { setPadding(0, dp(4), 0, dp(2)) }
        header.addView(
            UiKit.text(context, "‹ 返回", 14f, R.color.accent, bold = true).apply {
                setPadding(0, dp(6), dp(12), dp(6))
                setOnClickListener { onBack() }
            },
        )
        header.addView(
            UiKit.text(context, "已连接应用", 20f, R.color.text_primary, bold = true),
        )
        content.addView(header)
        content.addView(
            UiKit.text(
                context,
                "外部 AI 应用只能只读查看你批准的范围；批准前核对回调域名，撤销立即生效。",
                11f,
                R.color.text_tertiary,
            ).apply { setPadding(0, 0, 0, dp(8)) },
        )
        val refreshRow = UiKit.horizontal(context).apply { setPadding(0, 0, 0, dp(10)) }
        refreshRow.addView(actionButton("刷新") { onRefresh() })
        content.addView(refreshRow)
        content.addView(body)
    }

    fun render(state: State, keepScroll: Boolean = false) {
        lastState = state
        val scrollY = if (keepScroll) root.scrollY else 0
        body.removeAllViews()
        state.error?.let { err ->
            body.addView(
                UiKit.text(context, err, 12f, R.color.danger).apply {
                    setPadding(0, 0, 0, dp(10))
                },
            )
        }
        state.notice?.let { note ->
            body.addView(
                UiKit.text(context, note, 12f, R.color.success).apply {
                    setPadding(0, 0, 0, dp(10))
                },
            )
        }
        if (state.loading) {
            body.addView(
                UiKit.text(context, "加载中…", 13f, R.color.text_secondary)
                    .apply { setPadding(0, 0, 0, dp(10)) },
            )
        }
        body.addView(pairingCard(state))
        body.addView(pendingCard(state))
        body.addView(authorizationsCard(state))
        if (keepScroll) root.post { root.scrollTo(0, scrollY) }
        startTickerIfNeeded(state)
    }

    private fun startTickerIfNeeded(state: State) {
        val expires = state.pairingExpiresAtEpochSec ?: return
        if (expires <= System.currentTimeMillis() / 1000 || tickerRunning) return
        tickerRunning = true
        handler.postDelayed(ticker, 1000L)
    }

    private fun pairingCard(state: State): LinearLayout = sectionCard("配对窗口") { card ->
        val remaining = state.pairingExpiresAtEpochSec
            ?.let { it - System.currentTimeMillis() / 1000 }
            ?.takeIf { it > 0 }
        if (remaining != null) {
            card.addView(
                UiKit.text(
                    context,
                    "配对窗口已开启，剩余 ${remaining / 60} 分 ${remaining % 60} 秒。" +
                        "只批准你自己发起的连接。",
                    12f,
                    R.color.success,
                ).apply { setPadding(0, dp(4), 0, dp(8)) },
            )
        } else {
            card.addView(
                UiKit.text(
                    context,
                    "批准新连接前，先开启限时配对窗口（5 分钟）。",
                    12f,
                    R.color.text_secondary,
                ).apply { setPadding(0, dp(4), 0, dp(8)) },
            )
        }
        val busy = state.busyAction == ACTION_PAIRING
        card.addView(actionButton(if (busy) "开启中…" else "开启配对窗口") {
            if (state.busyAction == null) onOpenPairingWindow()
        })
    }

    private fun pendingCard(state: State): LinearLayout = sectionCard("待确认请求") { card ->
        if (state.pending.isEmpty()) {
            card.addView(
                UiKit.text(context, "暂无待确认请求。", 12f, R.color.text_secondary)
                    .apply { setPadding(0, dp(4), 0, 0) },
            )
        } else {
            state.pending.forEach { request -> card.addView(pendingRow(state, request)) }
        }
    }

    private fun pendingRow(
        state: State,
        request: PublicMcpOwnerClient.PendingRequest,
    ): LinearLayout {
        val row = UiKit.vertical(context).apply { setPadding(0, dp(8), 0, dp(8)) }
        val head = UiKit.horizontal(context)
        head.addView(
            UiKit.text(context, request.clientName, 13f, R.color.text_primary, bold = true),
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f),
        )
        if (!request.clientVerified) {
            head.addView(UiKit.text(context, "未验证", 11f, R.color.danger, bold = true))
        }
        row.addView(head)
        row.addView(
            UiKit.text(
                context,
                "请求 ${request.id.take(8)} · ${formatTime(request.createdAtEpochSec)} 发起\n" +
                    "回调域名　${request.callbackHost.ifBlank { "未知" }}\n" +
                    "申请范围　${PublicMcpOwnerClient.scopesLabel(request.requestedScopes)}",
                11f,
                R.color.text_tertiary,
            ).apply { setPadding(0, dp(2), 0, dp(6)) },
        )
        val codeInput = EditText(context).apply {
            hint = "输入网页上的一次性匹配码"
            inputType = InputType.TYPE_CLASS_NUMBER
        }
        row.addView(codeInput)
        val grantMessages = CheckBox(context).apply {
            text = "同时允许读取频道消息"
            isChecked = false
            isEnabled = PublicMcpOwnerClient.SCOPE_MESSAGES_READ in request.requestedScopes
        }
        row.addView(grantMessages)
        val actions = UiKit.horizontal(context).apply { setPadding(0, dp(6), 0, 0) }
        val approveBusy = state.busyAction == "approve:${request.id}"
        val pairingOpen = (state.pairingExpiresAtEpochSec ?: 0L) >
            System.currentTimeMillis() / 1000
        actions.addView(actionButton(
            when {
                approveBusy -> "批准中…"
                pairingOpen -> "批准"
                else -> "批准（先开配对窗口）"
            },
        ) {
            if (state.busyAction == null && pairingOpen) {
                onApprove(request.id, codeInput.text.toString(), grantMessages.isChecked)
            }
        })
        val denyBusy = state.busyAction == "deny:${request.id}"
        actions.addView(actionButton(if (denyBusy) "拒绝中…" else "拒绝") {
            if (state.busyAction == null) onDeny(request.id)
        })
        row.addView(actions)
        return row
    }

    private fun authorizationsCard(state: State): LinearLayout =
        sectionCard("已连接应用") { card ->
            if (state.authorizations.isEmpty()) {
                card.addView(
                    UiKit.text(context, "暂无已连接应用。", 12f, R.color.text_secondary)
                        .apply { setPadding(0, dp(4), 0, 0) },
                )
            } else {
                state.authorizations.forEach { auth ->
                    card.addView(authorizationRow(state, auth))
                }
                if (state.authorizations.any {
                        it.status in listOf("revoked", "expired", "denied")
                    }) {
                    card.addView(actionButton("清理已撤销记录") {
                        if (state.busyAction == null) onCleanup()
                    })
                }
            }
        }

    private fun authorizationRow(
        state: State,
        auth: PublicMcpOwnerClient.Authorization,
    ): LinearLayout {
        val row = UiKit.vertical(context).apply { setPadding(0, dp(8), 0, dp(8)) }
        val head = UiKit.horizontal(context)
        head.addView(
            UiKit.text(context, auth.clientName, 13f, R.color.text_primary, bold = true),
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f),
        )
        head.addView(
            UiKit.text(
                context,
                PublicMcpOwnerClient.statusLabel(auth.status),
                11f,
                if (auth.status == "active") R.color.success else R.color.text_secondary,
                bold = true,
            ),
        )
        row.addView(head)
        val lastUsed = auth.lastUsedAtEpochSec
            ?.let { formatTime(it) } ?: "从未使用"
        row.addView(
            UiKit.text(
                context,
                "范围　${PublicMcpOwnerClient.scopesLabel(auth.grantedScopes)}\n" +
                    "频道　${auth.channelCount} 个　·　最近使用　$lastUsed" +
                    if (auth.clientVerified) "" else "\n未验证客户端",
                11f,
                R.color.text_tertiary,
            ).apply { setPadding(0, dp(2), 0, dp(6)) },
        )
        if (PublicMcpOwnerClient.isRevocable(auth.status)) {
            val busy = state.busyAction == "revoke:${auth.id}"
            row.addView(actionButton(if (busy) "撤销中…" else "撤销") {
                if (state.busyAction == null) confirmRevoke(auth)
            })
        }
        return row
    }

    private fun confirmRevoke(auth: PublicMcpOwnerClient.Authorization) {
        AlertDialog.Builder(context)
            .setTitle("撤销连接")
            .setMessage("撤销后「${auth.clientName}」立即失去访问权限，确定撤销？")
            .setPositiveButton("撤销") { _, _ -> onRevoke(auth.id) }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun sectionCard(title: String, fill: (LinearLayout) -> Unit): LinearLayout {
        val section = UiKit.vertical(context).apply {
            setBackgroundResource(R.drawable.bg_card)
            setPadding(dp(14), dp(12), dp(14), dp(12))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(10) }
        }
        section.addView(UiKit.text(context, title, 15f, R.color.text_primary, bold = true))
        fill(section)
        return section
    }

    private fun actionButton(label: String, onClick: () -> Unit): View {
        return UiKit.text(context, label, 11f, R.color.text_primary, bold = true).apply {
            setBackgroundResource(R.drawable.bg_chip)
            setPadding(dp(12), dp(7), dp(12), dp(7))
            setOnClickListener { onClick() }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { marginEnd = dp(8) }
        }
    }

    private fun formatTime(epochSec: Long): String =
        SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()).format(Date(epochSec * 1000))

    private fun dp(value: Int): Int = UiKit.dp(context, value)

    companion object {
        const val ACTION_PAIRING = "pairing-window"
    }
}
