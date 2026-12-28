package wherevercode.agent.core.screenleg

/** Pure system-dialog button classification and click planning
 *  (unit-testable, no Android types). Deny is checked before allow
 *  because 不允许 contains 允许. Only exact normalized labels (plus
 *  known long permission variants) classify; generic confirm labels
 *  （确定/确认/OK/yes/agree/同意） are UNKNOWN and never clicked.
 *  A window counts as a system dialog only when its package is a
 *  known system package AND its window type is application/system;
 *  accessibility overlays (type 4) never qualify, so a third-party
 *  overlay cannot impersonate a system permission dialog. */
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

    // AccessibilityWindowInfo types: 1 = application, 2 = input method,
    // 3 = system, 4 = accessibility overlay, 5 = split-screen divider,
    // 6 = magnification overlay. Only application/system windows owned
    // by a known system package qualify; overlays never do.
    fun isSystemWindow(packageName: String, windowType: Int): Boolean =
        packageName in SYSTEM_PACKAGES && (windowType == 1 || windowType == 3)

    private val DENY = setOf(
        "拒绝", "不允许", "禁止", "拒绝且不再询问", "不再询问",
        "deny", "don't allow", "do not allow", "拒绝访问",
    )
    private val DISMISS = setOf(
        "取消", "关闭", "稍后", "以后再说", "知道了", "暂不", "跳过",
        "cancel", "close", "later", "not now", "skip", "got it",
    )
    // Permission-specific labels only. Generic confirm wording is
    // deliberately absent: 确定/确认/OK/yes/agree/同意 classify UNKNOWN.
    private val ALLOW = setOf(
        "允许", "始终允许", "仅这一次", "仅在使用该应用时允许",
        "仅在使用中允许", "使用应用时允许",
        "allow", "allow only while using the app", "only this time",
        "always allow",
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

    /** One clickable labeled node as collected by the accessibility
     *  service, before any system-window/classification filtering. */
    data class Candidate(
        val label: String,
        val packageName: String,
        val windowType: Int,
        val bounds: String,
    )

    /** Role of [candidate] if it is a clickable system-dialog button,
     *  else null (non-system window, overlay, or unclassified label). */
    fun eligibleRole(candidate: Candidate): Role? {
        if (!isSystemWindow(candidate.packageName, candidate.windowType)) {
            return null
        }
        val role = classify(candidate.label)
        return if (role == Role.UNKNOWN) null else role
    }

    sealed interface Plan {
        /** Click candidates[index]; it is the unique eligible match. */
        data class Click(val index: Int) : Plan
        /** Refuse to click; [outcome] is the audit/result code. */
        data class Reject(val outcome: String, val matchCount: Int) : Plan
    }

    /** The exact decision the service click path executes: fail-closed
     *  on unarmed, zero matches, or ambiguous matches; overlays and
     *  generic confirm labels never become matches. */
    fun plan(role: Role, armed: Boolean, candidates: List<Candidate>): Plan {
        if (!armed) return Plan.Reject("REJECTED_CONFIRMATION_REQUIRED", 0)
        val matches = candidates.indices.filter {
            eligibleRole(candidates[it]) == role
        }
        return when {
            matches.isEmpty() -> Plan.Reject("REJECTED_NOT_FOUND", 0)
            matches.size > 1 ->
                Plan.Reject("REJECTED_AMBIGUOUS", matches.size)
            else -> Plan.Click(matches[0])
        }
    }
}
