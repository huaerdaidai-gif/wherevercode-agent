package wherevercode.agent.core.screenleg

/** Pure system-dialog button classification (unit-testable, no Android types).
 *  Deny is checked before allow because 不允许 contains 允许. Only exact
 *  normalized labels (plus known long permission variants) classify;
 *  anything else is UNKNOWN and never clicked by dialog actions. */
object ScreenSystemDialog {
    enum class Role { ALLOW, DENY, DISMISS, UNKNOWN }

    val SYSTEM_PACKAGES = setOf(
        "android",
        "com.android.systemui",
        "com.android.permissioncontroller",
        "com.google.android.permissioncontroller",
        "com.android.packageinstaller",
        "com.google.android.packageinstaller",
        "com.miui.securitycenter",
        "com.lbe.security.miui",
    )

    // AccessibilityWindowInfo types: 3 = system, 4 = accessibility overlay.
    fun isSystemWindow(packageName: String, windowType: Int): Boolean =
        packageName in SYSTEM_PACKAGES || windowType == 3 || windowType == 4

    private val DENY = setOf(
        "拒绝", "不允许", "禁止", "拒绝且不再询问", "不再询问",
        "deny", "don't allow", "do not allow", "拒绝访问",
    )
    private val DISMISS = setOf(
        "取消", "关闭", "稍后", "以后再说", "知道了", "暂不", "跳过",
        "cancel", "close", "later", "not now", "skip", "got it",
    )
    private val ALLOW = setOf(
        "允许", "始终允许", "仅这一次", "仅在使用该应用时允许",
        "仅在使用中允许", "使用应用时允许", "确定", "确认", "同意",
        "allow", "allow only while using the app", "only this time",
        "always allow", "ok", "yes", "agree",
    )

    fun classify(label: String): Role {
        val n = label.trim().lowercase()
            .replace(" ", "").replace("\u00a0", "")
        if (n.isEmpty()) return Role.UNKNOWN
        val spaced = label.trim().lowercase().replace(Regex("\\s+"), " ")
        if (n in DENY || spaced in DENY) return Role.DENY
        if (n in DISMISS || spaced in DISMISS) return Role.DISMISS
        if (n in ALLOW || spaced in ALLOW) return Role.ALLOW
        return Role.UNKNOWN
    }

    fun parseOp(op: String): Role? = when (op.trim().lowercase()) {
        "allow" -> Role.ALLOW
        "deny" -> Role.DENY
        "dismiss" -> Role.DISMISS
        else -> null
    }
}
