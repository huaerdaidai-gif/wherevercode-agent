package wherevercode.agent.ui

import android.app.Activity
import android.app.AlertDialog
import android.app.Dialog
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import android.view.ViewGroup
import wherevercode.agent.R
import wherevercode.agent.core.agent.SeatPoolGroup
import wherevercode.agent.core.agent.SeatPoolMember
import wherevercode.agent.core.agent.SeatPoolRepository

/**
 * 号池管理界面（与 iOS `SeatPoolManagerView` 同构）。
 *
 * 界面只展示组、成员、能力标签和额度台账；添加成员时只提交号池标签、
 * 账号别名、用户自填服务标签、能力和额度偏好。不收集令牌、地址或密钥。
 */
class SeatPoolManager(
    private val activity: Activity,
    private val repositoryProvider: () -> SeatPoolRepository?,
) {
    private var dialog: Dialog? = null
    private var content: LinearLayout? = null
    private var statusText: TextView? = null

    fun show() {
        val root = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        val scroll = ScrollView(activity).apply { addView(root) }
        content = root
        statusText = UiKit.text(activity, "", 12f, R.color.text_secondary)

        val d = Dialog(activity)
        d.setContentView(scroll)
        d.setOnDismissListener {
            dialog = null
            content = null
            statusText = null
        }
        dialog = d
        render(emptyList(), null)
        d.show()
        d.window?.setLayout(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT,
        )
        loadGroups()
    }

    private fun loadGroups() {
        val repository = repositoryProvider()
        if (repository == null) {
            render(emptyList(), "未连接平台：请先在设置 → 平台连接中配置平台。")
            return
        }
        Thread {
            try {
                val groups = repository.listGroups()
                activity.runOnUiThread { render(groups, null) }
            } catch (e: Exception) {
                activity.runOnUiThread { render(emptyList(), e.message ?: "号池加载失败。") }
            }
        }.start()
    }

    private fun render(groups: List<SeatPoolGroup>, error: String?) {
        val root = content ?: return
        root.removeAllViews()
        root.setPadding(dp(16), dp(16), dp(16), dp(16))
        root.addView(UiKit.text(activity, "号池", 22f, R.color.text_primary, bold = true))
        statusText?.let { text ->
            text.text = error ?: "组与成员来自平台号池台账；服务名只是用户自填标签。"
            root.addView(text)
        }

        if (groups.isEmpty()) {
            root.addView(noteCard("还没有号池组。在下面填写号池标签并加入当前席位；平台会按标签归类成员。"))
        } else {
            groups.forEach { group -> root.addView(groupCard(group)) }
        }
        root.addView(addMemberForm())
    }

    private fun groupCard(group: SeatPoolGroup): LinearLayout {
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
            UiKit.text(activity, group.label.ifBlank { group.name }, 16f, R.color.text_primary, bold = true),
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
        )
        header.addView(UiKit.text(activity, "${group.members.size} 位成员", 13f, R.color.text_secondary))
        card.addView(header)

        if (group.members.isEmpty()) {
            card.addView(UiKit.text(activity, "暂无成员。", 13f, R.color.text_secondary))
        } else {
            group.members.forEach { member -> card.addView(memberCard(group.label, member)) }
        }
        return card
    }

    private fun memberCard(poolLabel: String, member: SeatPoolMember): LinearLayout {
        val card = UiKit.vertical(activity).apply {
            setBackgroundResource(R.drawable.bg_chip)
            setPadding(dp(12), dp(10), dp(12), dp(10))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(8) }
        }
        val title = member.alias.ifBlank { member.agentId.ifBlank { member.memberId } }
        card.addView(UiKit.text(activity, title, 15f, R.color.text_primary, bold = true))
        val detail = buildList {
            if (member.provider.isNotBlank()) add("服务标签：${member.provider}")
            if (member.capabilities.isNotEmpty()) add("能力：${member.capabilities.joinToString("、")}")
            add("额度：剩余 ${member.remainingQuota} / 上限 ${member.quotaLimit}（已用 ${member.usedQuota}）")
            add("状态：${statusLabel(member)}")
        }.joinToString("\n")
        card.addView(UiKit.text(activity, detail, 13f, R.color.text_secondary))

        val actions = UiKit.horizontal(activity).apply { setPadding(0, dp(8), 0, 0) }
        val toggle = Switch(activity).apply {
            text = "启用"
            isChecked = member.status != SeatPoolMember.STATUS_DISABLED
            setOnCheckedChangeListener { _, enabled ->
                Thread {
                    try {
                        repositoryProvider()?.setMemberEnabled(poolLabel, member.memberId, enabled)
                        activity.runOnUiThread { loadGroups() }
                    } catch (e: Exception) {
                        activity.runOnUiThread { toast(e.message ?: "启停失败。") }
                    }
                }.start()
            }
        }
        actions.addView(toggle)
        actions.addView(actionButton("删除") { confirmDelete(poolLabel, member) })
        card.addView(actions)
        return card
    }

    private fun addMemberForm(): LinearLayout {
        val form = UiKit.vertical(activity).apply {
            setBackgroundResource(R.drawable.bg_card)
            setPadding(dp(14), dp(12), dp(14), dp(12))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(10) }
        }
        form.addView(UiKit.text(activity, "加入号池", 15f, R.color.text_primary, bold = true))

        val poolInput = EditText(activity).apply { hint = "号池标签，例如：日常工作" }
        val aliasInput = EditText(activity).apply { hint = "账号名 / 别名" }
        val providerInput = EditText(activity).apply { hint = "服务或渠道标签（自填，不填地址）" }
        val quotaInput = EditText(activity).apply {
            hint = "额度上限（默认 100）"
            inputType = android.text.InputType.TYPE_CLASS_NUMBER
        }
        val workCheck = CheckBox(activity).apply { text = "可承接开发任务（work）"; isChecked = true }
        val reviewCheck = CheckBox(activity).apply { text = "可承接审查任务（review）" }
        listOf(poolInput, aliasInput, providerInput, quotaInput, workCheck, reviewCheck).forEach { form.addView(it) }

        form.addView(actionButton("加入号池") {
            val repository = repositoryProvider()
            if (repository == null) {
                toast("未连接平台。")
                return@actionButton
            }
            val capabilities = buildList {
                if (workCheck.isChecked) add(SeatPoolMember.CAPABILITY_WORK)
                if (reviewCheck.isChecked) add(SeatPoolMember.CAPABILITY_REVIEW)
            }
            val quota = quotaInput.text.toString().trim().toIntOrNull() ?: 100
            Thread {
                try {
                    repository.joinPool(
                        poolLabel = poolInput.text.toString(),
                        alias = aliasInput.text.toString(),
                        provider = providerInput.text.toString(),
                        capabilities = capabilities,
                        quotaLimit = quota,
                    )
                    activity.runOnUiThread { loadGroups() }
                } catch (e: Exception) {
                    activity.runOnUiThread { toast(e.message ?: "加入号池失败。") }
                }
            }.start()
        })
        return form
    }

    private fun confirmDelete(poolLabel: String, member: SeatPoolMember) {
        AlertDialog.Builder(activity)
            .setTitle("删除号池成员？")
            .setMessage("删除后该席位不再参与这个号池的自动选号。现有席位令牌不受影响。")
            .setPositiveButton("删除") { _, _ ->
                Thread {
                    try {
                        repositoryProvider()?.removeMember(poolLabel, member.memberId)
                        activity.runOnUiThread { loadGroups() }
                    } catch (e: Exception) {
                        activity.runOnUiThread { toast(e.message ?: "删除失败。") }
                    }
                }.start()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun statusLabel(member: SeatPoolMember): String = when (member.status) {
        SeatPoolMember.STATUS_ACTIVE -> "可用"
        SeatPoolMember.STATUS_DISABLED -> "已停用"
        SeatPoolMember.STATUS_EXHAUSTED -> "额度耗尽"
        SeatPoolMember.STATUS_COOLDOWN -> "冷却中"
        else -> member.status.ifBlank { "未知" }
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
            ).apply { topMargin = dp(8) }
        }

    private fun toast(message: String) {
        Toast.makeText(activity, message, Toast.LENGTH_LONG).show()
    }

    private fun dp(value: Int): Int = UiKit.dp(activity, value)
}
