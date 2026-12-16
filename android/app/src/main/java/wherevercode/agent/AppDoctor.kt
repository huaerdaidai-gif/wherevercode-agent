package wherevercode.agent

/** Whole-App doctor: one page, every subsystem status + fix entry. */
object AppDoctor {
    data class Check(
        val name: String,
        val ok: Boolean,
        val detail: String,
        /** Fix action key handled by UI; null when nothing to fix. */
        val fix: String? = null,
        val fixLabel: String? = null,
    )

    data class Inputs(
        val notificationsGranted: Boolean,
        val cameraGranted: Boolean,
        val installGranted: Boolean,
        val batteryIgnored: Boolean,
        val hostEnabled: Boolean,
        val relayAddr: String,
        val hostError: String,
        val p3State: String,
        val p3Available: Boolean,
        val p3Error: String,
        val updateSource: String,
        val freeBytes: Long,
        val versionName: String,
        val extra: List<Check> = emptyList(),
    )

    /** Plain-text rendering for the shell `doctor` command. */
    fun renderText(checks: List<Check>): String =
        checks.joinToString("\n") { c ->
            (if (c.ok) "[OK] " else "[FAIL] ") + c.name + ": " + c.detail +
                if (c.fixLabel != null) "  -> 修复: " + c.fixLabel else ""
        } + "\n"

    fun checks(i: Inputs): List<Check> = listOf(
        Check("版本", true, i.versionName),
        Check("通知权限", i.notificationsGranted,
            if (i.notificationsGranted) "已授权" else "未授权，前台服务通知可能不显示",
            if (i.notificationsGranted) null else "permissions",
            if (i.notificationsGranted) null else "去授权"),
        Check("相机权限（扫码配对）", i.cameraGranted,
            if (i.cameraGranted) "已授权" else "未授权，扫码配对不可用",
            if (i.cameraGranted) null else "permissions",
            if (i.cameraGranted) null else "去授权"),
        Check("安装未知应用（自动更新）", i.installGranted,
            if (i.installGranted) "已授权" else "未授权，更新包无法安装",
            if (i.installGranted) null else "install",
            if (i.installGranted) null else "去授权"),
        Check("电池优化", i.batteryIgnored,
            if (i.batteryIgnored) "已忽略（好）" else "未忽略，熄屏可能被杀",
            if (i.batteryIgnored) null else "battery",
            if (i.batteryIgnored) null else "去设置"),
        Check("本机主机 Hand", i.hostEnabled && i.hostError.isBlank(),
            when {
                !i.hostEnabled -> "未开启"
                i.hostError.isNotBlank() -> "错误：" + i.hostError
                else -> "已开启"
            },
            if (i.hostEnabled && i.hostError.isBlank()) null else "host",
            if (i.hostEnabled && i.hostError.isBlank()) null else "开启/重启主机"),
        Check("中继", i.relayAddr.isNotBlank(),
            if (i.relayAddr.isNotBlank()) i.relayAddr else "未配置（开启主机时自动取）",
            if (i.relayAddr.isNotBlank()) null else "host",
            if (i.relayAddr.isNotBlank()) null else "开启主机自动取"),
        Check("opencode / ACP", i.p3Available,
            "状态 " + i.p3State +
                if (i.p3Error.isNotBlank()) "，错误：" + i.p3Error else "",
            if (i.p3Available) null else "opencode",
            if (i.p3Available) null else "下载/修复 opencode"),
        Check("更新源", true, i.updateSource, "update", "检查更新"),
        Check("存储", i.freeBytes > 500L * 1024 * 1024,
            "可用 " + (i.freeBytes / 1024 / 1024) + " MB" +
                if (i.freeBytes > 500L * 1024 * 1024) "" else "，不足 500MB，opencode 下载可能失败",
            if (i.freeBytes > 500L * 1024 * 1024) null else "storage",
            if (i.freeBytes > 500L * 1024 * 1024) null else "清理缓存"),
    ) + i.extra
}
