package wherevercode.agent.localmodel.ui

import android.app.Activity
import android.app.ActivityManager
import android.app.AlertDialog
import android.content.Context
import android.text.InputType
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import wherevercode.agent.R
import wherevercode.agent.localmodel.LocalModelCatalog
import wherevercode.agent.localmodel.LocalModelDownloadState
import wherevercode.agent.localmodel.LocalModelManager
import wherevercode.agent.localmodel.LocalModelMemory
import wherevercode.agent.localmodel.LocalModelPhase
import wherevercode.agent.localmodel.LocalModelSpec
import wherevercode.agent.localmodel.LocalModelStore
import wherevercode.agent.localmodel.MemoryVerdict

/**
 * 模型页「本地模型」区：推荐目录（大小/许可证/内存判定）、
 * 自定义 GGUF 地址、下载进度/暂停/继续/删除/切换启用。
 * 模型文件存 App 私有 filesDir/models，不进沙箱。
 * 推理运行时不在本单范围：启用只落 active 记录供运行时席位读取。
 */
object LocalModelSection {
    @Volatile
    private var manager: LocalModelManager? = null

    private fun manager(context: Context): LocalModelManager =
        manager ?: synchronized(this) {
            manager ?: LocalModelManager(
                LocalModelStore(LocalModelManager.modelsDir(context.filesDir)),
            ).also { manager = it }
        }

    fun bind(activity: Activity, screenRoot: View) {
        val container = screenRoot.findViewById<LinearLayout>(R.id.localModelContainer)
            ?: return
        val mgr = manager(activity.applicationContext)
        mgr.listener = { state: LocalModelDownloadState ->
            activity.runOnUiThread { render(activity, container, mgr, state) }
        }
        render(activity, container, mgr, mgr.state)
    }

    private fun totalRamBytes(context: Context): Long {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
            ?: return 0L
        val info = ActivityManager.MemoryInfo()
        am.getMemoryInfo(info)
        return info.totalMem
    }

    private fun render(
        activity: Activity,
        container: LinearLayout,
        mgr: LocalModelManager,
        state: LocalModelDownloadState?,
    ) {
        val store = mgr.store
        val totalRam = totalRamBytes(activity)
        val recommended = LocalModelMemory.recommend(totalRam)
        container.removeAllViews()

        container.addView(
            text(
                activity,
                "下载到本机私有目录运行，不进沙箱。设备内存 " +
                    "${LocalModelMemory.formatBytes(totalRam)}，" +
                    "按内存推荐：${recommended.displayName}（${recommended.quantLabel}）。",
                11f, R.color.text_tertiary,
            ),
        )

        val specs = LocalModelCatalog.models + store.listPendingCustom() +
            store.listInstalled()
                .filter { LocalModelCatalog.byId(it.id) == null }
                .mapNotNull { installed ->
                    // 已安装的自定义模型：用记录里的地址重建规格行。
                    LocalModelCatalog.customSpec(installed.downloadUrl, installed.sha256)
                        ?.copy(displayName = installed.displayName, fileName = installed.fileName)
                }
        for (spec in specs.distinctBy { it.id }) {
            container.addView(
                modelRow(activity, container, mgr, spec, totalRam, recommended.id, state),
            )
        }

        container.addView(customForm(activity, container, mgr, totalRam))
    }

    private fun modelRow(
        activity: Activity,
        container: LinearLayout,
        mgr: LocalModelManager,
        spec: LocalModelSpec,
        totalRam: Long,
        recommendedId: String,
        state: LocalModelDownloadState?,
    ): View {
        val store = mgr.store
        val installed = store.installed(spec.id)
        val partBytes = store.partBytes(spec.id)
        val assessment = LocalModelMemory.assess(
            spec, totalRam,
            store.installed(spec.id)?.sizeBytes ?: store.partBytes(spec.id).takeIf { it > 0 },
        )
        val isActive = store.activeId() == spec.id
        val rowState = state?.takeIf { it.modelId == spec.id }
        val downloading = rowState?.phase == LocalModelPhase.DOWNLOADING ||
            rowState?.phase == LocalModelPhase.VERIFYING

        val card = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundResource(R.drawable.bg_card)
            setPadding(dp(activity, 14), dp(activity, 12), dp(activity, 14), dp(activity, 12))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(activity, 8) }
        }

        val title = buildString {
            append(spec.displayName)
            append(" · ").append(spec.paramsLabel).append(" · ").append(spec.quantLabel)
            if (spec.id == recommendedId) append(" · 推荐")
            if (isActive) append(" · 使用中")
        }
        card.addView(text(activity, title, 13f, R.color.text_primary, bold = true))

        val sizeText = when {
            installed != null -> "已安装 ${LocalModelMemory.formatBytes(installed.sizeBytes)}" +
                " · 架构 ${installed.architecture ?: "未知"}"
            spec.approxSizeBytes > 0 ->
                "约 ${LocalModelMemory.formatBytes(spec.approxSizeBytes)}"
            else -> "大小未知（下载时以服务器为准）"
        }
        card.addView(
            text(
                activity,
                "$sizeText · ${spec.sourceLabel} · 许可证 ${spec.licenseName}",
                11f, R.color.text_secondary,
            ),
        )
        card.addView(text(activity, assessment.reason, 11f, R.color.text_tertiary))

        val statusText = when {
            rowState != null && rowState.message.isNotEmpty() -> rowState.message
            downloading -> "下载中…"
            partBytes > 0 -> "已下 ${LocalModelMemory.formatBytes(partBytes)}，可继续下载（断点续传）"
            installed != null -> if (isActive) "当前启用模型" else "已下载，未启用"
            assessment.verdict == MemoryVerdict.BLOCKED -> "内存不足，已拦截下载"
            else -> "未下载"
        }
        card.addView(text(activity, statusText, 11f, R.color.text_secondary))

        val downloaded = rowState?.downloadedBytes ?: partBytes
        val total = rowState?.totalBytes ?: spec.approxSizeBytes.takeIf { it > 0 }
        if (downloading || (partBytes > 0 && installed == null)) {
            val bar = ProgressBar(
                activity, null, android.R.attr.progressBarStyleHorizontal,
            ).apply {
                max = 1000
                progress = if (total != null && total > 0) {
                    ((downloaded * 1000) / total).toInt().coerceIn(0, 1000)
                } else {
                    0
                }
                isIndeterminate = total == null || total <= 0
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, dp(activity, 6),
                ).apply { topMargin = dp(activity, 6) }
            }
            card.addView(bar)
            card.addView(
                text(
                    activity,
                    "${LocalModelMemory.formatBytes(downloaded)} / " +
                        LocalModelMemory.formatBytes(total ?: 0),
                    11f, R.color.text_tertiary,
                ),
            )
        }

        val buttons = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(activity, 8) }
        }
        fun addButton(label: String, enabled: Boolean = true, action: () -> Unit) {
            buttons.addView(
                Button(activity).apply {
                    text = label
                    isAllCaps = false
                    textSize = 11f
                    isEnabled = enabled
                    setBackgroundResource(R.drawable.bg_chip)
                    setTextColor(activity.getColor(R.color.text_primary))
                    layoutParams = LinearLayout.LayoutParams(
                        0, dp(activity, 40), 1f,
                    ).apply { marginEnd = dp(activity, 6) }
                    setOnClickListener { action() }
                },
            )
        }

        when {
            downloading -> addButton("暂停") { mgr.pause(spec.id) }
            installed != null -> {
                if (!isActive) {
                    addButton("启用") {
                        try {
                            store.enable(spec.id, spec.expectedArchitecture, totalRam)
                            toast(activity, "已启用 ${spec.displayName}")
                        } catch (e: Exception) {
                            showMessage(activity, "拒绝启用", e.message ?: "架构不兼容")
                        }
                        render(activity, container, mgr, mgr.state)
                    }
                }
            }
            assessment.verdict == MemoryVerdict.BLOCKED ->
                addButton("内存不足", enabled = false) {}
            else -> addButton(if (partBytes > 0) "继续下载" else "下载") {
                confirmLicenseThenDownload(activity, container, mgr, spec, totalRam)
            }
        }
        addButton("许可证") {
            showMessage(
                activity,
                "${spec.displayName} · ${spec.licenseName}",
                spec.licenseText + "\n\n来源：${spec.sourceLabel}\n${spec.licenseUrl}",
            )
        }
        if (installed != null || partBytes > 0) {
            addButton("删除", enabled = !downloading) {
                AlertDialog.Builder(activity)
                    .setTitle("删除 ${spec.displayName}？")
                    .setMessage("将删除本机模型文件与半成品，不可恢复。")
                    .setNegativeButton("取消", null)
                    .setPositiveButton("删除") { _, _ ->
                        store.delete(spec.id)
                        render(activity, container, mgr, mgr.state)
                    }
                    .show()
            }
        }
        card.addView(buttons)
        return card
    }

    private fun customForm(
        activity: Activity,
        container: LinearLayout,
        mgr: LocalModelManager,
        totalRam: Long,
    ): View {
        val card = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundResource(R.drawable.bg_card)
            setPadding(dp(activity, 14), dp(activity, 12), dp(activity, 14), dp(activity, 12))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(activity, 8) }
        }
        card.addView(text(activity, "自定义 GGUF 地址", 13f, R.color.text_primary, bold = true))
        card.addView(
            text(
                activity,
                "只接受 https 的 .gguf 直链；下完校验 GGUF 架构，不兼容拒绝启用。",
                11f, R.color.text_tertiary,
            ),
        )
        val urlInput = EditText(activity).apply {
            hint = "https://…/model-Q4_K_M.gguf"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            textSize = 12f
            minimumHeight = dp(activity, 48)
        }
        val shaInput = EditText(activity).apply {
            hint = "期望 SHA-256（可选，64 位十六进制）"
            inputType = InputType.TYPE_CLASS_TEXT
            textSize = 12f
            minimumHeight = dp(activity, 48)
        }
        card.addView(urlInput)
        card.addView(shaInput)
        card.addView(
            Button(activity).apply {
                text = "添加并下载"
                isAllCaps = false
                textSize = 11f
                setBackgroundResource(R.drawable.bg_chip)
                setTextColor(activity.getColor(R.color.accent))
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, dp(activity, 42),
                ).apply { topMargin = dp(activity, 6) }
                setOnClickListener {
                    val url = urlInput.text.toString()
                    val sha = shaInput.text.toString()
                    val error = LocalModelCatalog.customSpecError(url, sha)
                    if (error != null) {
                        toast(activity, error)
                        return@setOnClickListener
                    }
                    val spec = LocalModelCatalog.customSpec(url, sha)
                    if (spec == null) {
                        toast(activity, "地址不合法")
                        return@setOnClickListener
                    }
                    confirmLicenseThenDownload(activity, container, mgr, spec, totalRam)
                }
            },
        )
        return card
    }

    /** 用户同意许可证后才下载：未同意先弹许可证文本，同意才落记录并启动。 */
    private fun confirmLicenseThenDownload(
        activity: Activity,
        container: LinearLayout,
        mgr: LocalModelManager,
        spec: LocalModelSpec,
        totalRam: Long,
    ) {
        fun start() {
            val blocked = mgr.start(spec, totalRam)
            if (blocked != null) toast(activity, blocked)
            render(activity, container, mgr, mgr.state)
        }
        if (mgr.store.hasConsent(spec.id)) {
            start()
            return
        }
        AlertDialog.Builder(activity)
            .setTitle("${spec.displayName} · ${spec.licenseName}")
            .setMessage(
                "下载大小约 ${LocalModelMemory.formatBytes(spec.approxSizeBytes)}，" +
                    "存入 App 私有目录。\n\n${spec.licenseText}\n\n来源：${spec.sourceLabel}",
            )
            .setNegativeButton("不同意", null)
            .setPositiveButton("同意并下载") { _, _ ->
                mgr.store.recordConsent(spec.id)
                start()
            }
            .show()
    }

    private fun showMessage(activity: Activity, title: String, message: String) {
        AlertDialog.Builder(activity)
            .setTitle(title)
            .setMessage(message)
            .setPositiveButton("知道了", null)
            .show()
    }

    private fun toast(activity: Activity, message: String) {
        Toast.makeText(activity, message, Toast.LENGTH_LONG).show()
    }

    private fun text(
        activity: Activity,
        value: String,
        sizeSp: Float,
        colorRes: Int,
        bold: Boolean = false,
    ): TextView = TextView(activity).apply {
        text = value
        textSize = sizeSp
        setTextColor(activity.getColor(colorRes))
        if (bold) setTypeface(typeface, android.graphics.Typeface.BOLD)
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT,
        ).apply { topMargin = dp(activity, 2) }
    }

    private fun dp(context: Context, value: Int): Int =
        (value * context.resources.displayMetrics.density).toInt()
}