package wherevercode.agent.core.install

/**
 * 一键安装流程的状态机（纯逻辑，可单测；渲染在 DeviceInstallController）。
 *
 * 流程（maintainer 2026-11-10 09:18）：
 * 管理 → 添加设备 → 选系统 → 安装/配对 → 授权项目目录与执行能力 → 在线管理。
 * 本文件只管“安装”这一段；装好后交回 MainActivity 现有的
 * hello → 指纹 → 配对流程（probeAndAddRemoteDevice），再由配对
 * 成功后的 offerAddProjectAfterPairing 问授权项目。
 */
sealed interface InstallStep {
    /** 选系统。 */
    data object SelectOs : InstallStep

    /** 选安装方式。 */
    data class SelectMethod(val os: DeviceOs) : InstallStep

    /** SSH 一键安装表单（主机/端口/用户名/密码或密钥）。 */
    data class SshForm(val os: DeviceOs) : InstallStep

    /** 显示本机安装命令（复制 / 分享安装包 / 我已装好，继续配对）。 */
    data class ShowCommand(
        val os: DeviceOs,
        val method: InstallMethod,
        val command: String,
        val note: String,
    ) : InstallStep

    /** 正在安装（SSH 上传 + 跑脚本）。 */
    data class Installing(val os: DeviceOs, val status: String) : InstallStep

    /** 已装好（交回配对流程）。 */
    data class Installed(
        val deviceId: String,
        val fingerprint: String,
        val port: Int,
        val host: String,
        val displayName: String,
    ) : InstallStep

    /** 失败（显示原因，可重试）。 */
    data class Failed(val message: String) : InstallStep

    /** 纯指引（iOS / Android 扫码 / 云端适配，暂无一键安装）。 */
    data class Guidance(val os: DeviceOs, val method: InstallMethod, val text: String) : InstallStep
}

object InstallFlow {
    /** 流程起点。 */
    fun firstStep(): InstallStep = InstallStep.SelectOs

    /** 某系统选方式后，下一步是什么。 */
    fun stepAfterMethod(os: DeviceOs, method: InstallMethod, bundle: HandInstallBundle): InstallStep {
        return when (method) {
            InstallMethod.SSH -> InstallStep.SshForm(os)
            InstallMethod.LOCAL_COMMAND -> InstallStep.ShowCommand(
                os = os,
                method = method,
                command = InstallCommand.unixLocalCommand(bundle.version, "~/wherevercode-hand-install"),
                note = "先把安装包传到目标机（App 里点“分享安装包”可导出 4 个文件），再在目标机任意终端里跑这条命令（系统终端、iTerm、VS Code 终端、SSH 会话都可以）。装好后 Hand 会自动在局域网广播，回到 App 点“我已装好，继续配对”；配对后可授权这台设备上的新老项目。设备上装了 Paseo 等其他工具也不影响，可并行运行。",
            )
            InstallMethod.POWERSHELL -> InstallStep.ShowCommand(
                os = os,
                method = method,
                command = InstallCommand.windowsLocalCommand(bundle.version, "\$env:LOCALAPPDATA\\WhereverCode\\HandInstall"),
                note = "先把安装包传到目标机（App 里点“分享安装包”可导出 4 个文件），再在目标机的 PowerShell 里跑这条命令。装好后 Hand 会自动在局域网广播，回到 App 点“我已装好，继续配对”；配对后可授权这台设备上的新老项目。设备上装了 Paseo 等其他工具也不影响，可并行运行。",
            )
            InstallMethod.EXISTING_HAND -> InstallStep.Guidance(
                os = os,
                method = method,
                text = "目标机上已经装好 Hand 就不用再装：确认 Hand 正在运行，直接配对即可。不管 Hand 是随哪个项目装的、设备上有没有 Paseo 等其他工具，都不影响配对；配对后可授权设备上的新老项目。",
            )
            InstallMethod.QR_PAIR -> InstallStep.Guidance(
                os = os,
                method = method,
                text = "已装 WhereverCode 的 Android 设备走局域网发现或直接配对；Termux 里跑 Hand 的设备用“已装 Hand，直接配对”。扫码配对暂未实现。",
            )
            InstallMethod.GUIDANCE -> InstallStep.Guidance(
                os = os,
                method = method,
                text = "iOS 按合法签名安装/配对，不承诺静默安装。先在目标 iOS 设备上装好 WhereverCode（或 Hand），再用“已装 Hand，直接配对”。",
            )
            InstallMethod.ADAPTER -> InstallStep.Guidance(
                os = os,
                method = method,
                text = "云端 Agent 不装 Hand，走 API / Bot / MCP 等适配器或连接器接入。在 Agent 页添加对应 Agent 即可。",
            )
        }
    }

    /** 是否终态（不用再往下走）。 */
    fun isTerminal(step: InstallStep): Boolean = step is InstallStep.Installed || step is InstallStep.Failed
}

/**
 * Hand 安装页单页结构（A16 返修，与 iOS InstallGuideSheet 对齐）：
 * 选系统分段 → 一键安装命令 → 操作说明 → 卸载命令（Mac/Linux/VPS）
 * → 工作路径（默认授权目录）。Android 超集（SSH 一键安装、分享安装包、
 * 已装直接配对）不删，收进页面「更多 / 高级」区，见
 * DeviceInstallController。纯逻辑，可单测。
 */
object InstallGuide {
    /** 工作路径默认值（与 iOS 手动连接「默认授权目录」默认 ~/Projects 一致）。 */
    const val DEFAULT_WORK_PATH: String = "~/Projects"

    /** 目标系统副标题（与 iOS DeviceTargetOs.subtitle 同文案）。 */
    fun subtitleFor(os: DeviceOs): String = when (os) {
        DeviceOs.MAC -> "macOS 12+ · LaunchAgent 守护服务"
        DeviceOs.LINUX -> "Ubuntu / Debian / CentOS · systemd 用户服务"
        DeviceOs.WINDOWS -> "Windows 10/11 / Server · PowerShell 脚本"
        DeviceOs.VPS -> "云端 VPS / 远程 Linux 主机"
        DeviceOs.ANDROID -> "移动端算力节点 · Termux 执行宿主 / Tailscale 专网"
        DeviceOs.IOS -> "本机沙盒与审批中心"
        DeviceOs.CLOUD -> "API / Bot / MCP 适配器或连接器，无需安装 Hand"
    }

    /**
     * 单页「一键安装命令」区展示的命令。Mac/Linux/VPS/Windows 用既有
     * 本机安装命令（安装包经「更多 / 高级 → 分享安装包」导出，不从
     * 服务器下载）；Android/iOS/云端无本机命令，给与 iOS 同口径的说明。
     */
    fun installCommandFor(os: DeviceOs, bundle: HandInstallBundle): String = when (os) {
        DeviceOs.MAC, DeviceOs.LINUX, DeviceOs.VPS ->
            InstallCommand.unixLocalCommand(bundle.version, "~/wherevercode-hand-install")
        DeviceOs.WINDOWS ->
            InstallCommand.windowsLocalCommand(bundle.version, "\$env:LOCALAPPDATA\\WhereverCode\\HandInstall")
        DeviceOs.ANDROID ->
            "在目标 Android 设备的 Termux 里装好 Hand 后，回到本 App 用扫码或手动连接配对；Termux 暂无一键安装命令。"
        DeviceOs.IOS ->
            "iOS 作为控制端和审批中心，在沙盒内运行，无需安装 Hand 服务端。"
        DeviceOs.CLOUD ->
            "云端 Agent 走 API / Bot / MCP 等适配器或连接器接入，无需在远端安装 Hand 服务。"
    }

    /** 单页「操作说明」步骤（与 iOS stepInstructions 同结构，Android 适配安装包分享）。 */
    fun stepInstructionsFor(os: DeviceOs): List<String> = when (os) {
        DeviceOs.MAC -> listOf(
            "先在下方「更多 / 高级」里分享安装包，把 4 个文件传到 Mac 的 ~/wherevercode-hand-install 目录。",
            "在 Mac 任意终端（系统终端、iTerm、VS Code 终端或 SSH）运行上方安装命令。",
            "脚本自动配置 Python 环境与 LaunchAgent 守护服务；与 Paseo 等工具并行运行互不冲突。",
            "装好后 Hand 会自动在局域网广播，回到 App 即可自动发现或手动连接；配对后可授权新老项目，默认授权目录见下方工作路径。",
        )
        DeviceOs.LINUX, DeviceOs.VPS -> listOf(
            "先在下方「更多 / 高级」里分享安装包，把 4 个文件传到目标机的 ~/wherevercode-hand-install 目录。",
            "在 Linux 主机或 VPS 终端（SSH 会话、tmux 或控制台）运行上方安装命令。",
            "脚本配置 systemd 用户服务监听 18743 端口；与 Paseo 等工具并行运行不冲突。",
            "输出末尾打印 6 位配对码与指纹；在 App 确认局域网发现或填入 IP 配对，可授权新老项目，默认授权目录见下方工作路径。",
        )
        DeviceOs.WINDOWS -> listOf(
            "先在下方「更多 / 高级」里分享安装包，把 4 个文件传到 Windows 的 %LOCALAPPDATA%\\WhereverCode\\HandInstall 目录。",
            "在 Windows PowerShell 或终端中粘贴并执行上方安装命令。",
            "脚本自动配置后台服务；与 Paseo 等工具并行运行不冲突。",
            "运行完成后展示配对码与指纹，回到 App 填入配对码完成连接；配对后可授权新老项目，默认授权目录见下方工作路径。",
        )
        DeviceOs.ANDROID -> listOf(
            "在 Android 手机打开 Termux 终端装好并启动 Hand（18743 服务）；与 Paseo 等工具并行不冲突。",
            "装好后打印配对码与 IP（含 Tailscale 专网），回到 App 用扫码或手动连接配对，可授权新老项目。",
        )
        DeviceOs.IOS -> listOf(
            "iOS 作为控制端和审批中心在沙盒内运行，无需部署 Hand 服务端。",
            "先在目标 iOS 设备上装好 WhereverCode（或 Hand），再用手动连接配对。",
        )
        DeviceOs.CLOUD -> listOf(
            "云端 Agent 不装 Hand，走 API / Bot / MCP 等适配器或连接器接入。在 Agent 页添加对应 Agent 即可。",
        )
    }

    /**
     * 单页「卸载命令」区：仅 Mac/Linux/VPS 展示（与 iOS 一致），
     * 其余系统返回 null（不展示该区）。
     */
    fun uninstallCommandFor(os: DeviceOs): String? = when (os) {
        DeviceOs.MAC, DeviceOs.LINUX, DeviceOs.VPS ->
            InstallCommand.uninstallCommand("~/wherevercode-hand-install")
        else -> null
    }

    /** 单页「工作路径」区说明：装后配对承接默认授权目录。 */
    fun workPathNote(): String =
        "默认授权目录：配对成功后作为这台设备的默认授权目录保存（与 iOS 手动连接一致）；" +
            "之后仍可在设备详情里改授权目录，或配对后从已发现的 Agent 文件夹里选项目。"
}
