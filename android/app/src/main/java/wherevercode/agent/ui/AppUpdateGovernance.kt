package wherevercode.agent.ui

/**
 * 检查更新（Android 设置首页「关于」分节）的治理口径，纯逻辑可单测：
 *
 * - 检查更新是 Android 专属入口：更新源要么是 GitHub Releases（公开，
 *   未配 Drive 文件时），要么是 Google Drive（配了 Drive 文件时）；
 *   iOS 不走这个入口。GitHub 模式下 Drive 登录/客户端 ID/密钥行与
 *   检查逻辑无关，不得展示成可用路径。
 * - 断开 Drive、清客户端密钥、打开安装器失败时只报失败，绝不报
 *   「已断开 / 已清除」之类的假成功。
 */
object AppUpdateGovernance {

    /** Drive 登录与客户端配置行只在 Drive 更新源模式下展示。 */
    fun driveControlsVisible(driveConfigured: Boolean): Boolean = driveConfigured

    /** GitHub 更新源模式的初始状态文案；Drive 模式返回 null（由登录状态决定）。 */
    fun githubModeStatus(driveConfigured: Boolean): String? =
        if (driveConfigured) {
            null
        } else {
            "检查更新为 Android 专属入口，iOS 不使用此更新方式。" +
                "更新源：GitHub Releases（公开）。点“检查更新”。"
        }

    /** 断开 Drive 的结果文案：失败不冒充已断开。 */
    fun signOutStatus(failure: Throwable?): String =
        if (failure == null) {
            "已断开 Google Drive。"
        } else {
            "断开 Google Drive 失败（${failure.message ?: "未知错误"}），" +
                "未确认已断开，请重试。"
        }

    /** 清客户端密钥的结果文案：失败不冒充已清除。 */
    fun clearSecretNote(failure: Throwable?): String =
        if (failure == null) {
            "已清除 Google OAuth 客户端密钥。"
        } else {
            "清除 Google OAuth 客户端密钥失败（${failure.message ?: "本机安全存储不可用"}），" +
                "未确认已清除。"
        }

    /** 打开系统安装器失败的文案：明确未安装、包还留着可重试。 */
    fun installFailureStatus(failure: Throwable): String =
        "打开安装器失败（${failure.message ?: "未知错误"}），更新包未安装；" +
            "已下载的包还留着，可再点“安装更新包”重试。"
}
