package wherevercode.agent.core.install

/**
 * 本机安装命令（纯逻辑，可单测）。
 *
 * 一键安装命令自带下载：先建 ~/wherevercode-hand-install 目录，
 * 从官方可信发布源下载完整安装包（install-hand.sh + hand_server.py
 * + acp_client.py + uninstall-hand.sh），再跑安装脚本。目标机上
 * 不需要预先有任何目录或文件，复制一行到任意终端回车即可。
 * 离线场景仍可用「分享安装包」导出文件后跑本机命令（unixLocalCommand）。
 */
object InstallCommand {
    /** Hand 默认端口（与 Hand 服务端 DEFAULT_PORT 一致）。 */
    const val HAND_PORT: Int = 18743

    /** 官方可信发布源（与 iOS DeviceInstallGuide.trustedBaseUrl、安装脚本默认源一致）。 */
    const val TRUSTED_BASE_URL: String =
        "https://raw.githubusercontent.com/huaerdaidai-gif/wherevercode-agent/main/android/app/src/main/assets/install"

    /** 一键安装包文件清单（缺 acp_client.py 会导致 ACP 发现关闭，必须下全）。 */
    val BUNDLE_FILES: List<String> =
        listOf("install-hand.sh", "hand_server.py", "acp_client.py", "uninstall-hand.sh", "uninstall-hand.ps1")

    /**
     * Mac/Linux 一键安装命令：建目录 → 下载完整安装包 → 安装。
     * 目录用不带引号的 ~/ 写法保证 shell 展开（单引号包住 ~/ 不展开，
     * 是 2026-12-15 Mac 上 cd 失败的根因之一）。
     */
    fun unixOneClickCommand(
        version: String,
        port: Int = HAND_PORT,
        deviceId: String? = null,
        displayName: String? = null,
    ): String {
        val files = BUNDLE_FILES.joinToString(" ")
        val sb = StringBuilder()
        sb.append("mkdir -p ~/wherevercode-hand-install && cd ~/wherevercode-hand-install && ")
        sb.append("for f in ").append(files).append("; do ")
        sb.append("curl -fsSL ").append(shellQuote("$TRUSTED_BASE_URL/")).append("\$f -o \$f")
        sb.append(" || wget -q -O \$f ").append(shellQuote("$TRUSTED_BASE_URL/")).append("\$f")
        sb.append(" || exit 1; [ -s \$f ] || exit 1; done && ")
        sb.append("sh install-hand.sh --version ").append(shellQuote(version))
        sb.append(" --port ").append(port)
        if (!deviceId.isNullOrBlank()) sb.append(" --device-id ").append(shellQuote(deviceId))
        if (!displayName.isNullOrBlank()) sb.append(" --display-name ").append(shellQuote(displayName))
        return sb.toString()
    }

    /**
     * Windows PowerShell 一键安装命令：建目录 → 下载完整安装包 → 安装。
     * 安装包目录与 Hand 状态目录（%LOCALAPPDATA%\\WhereverCode\\HandInstall）
     * 分开，避免状态目录标记校验把安装包文件判为外来文件而拒绝安装。
     */
    fun windowsOneClickCommand(
        version: String,
        port: Int = HAND_PORT,
        deviceId: String? = null,
        displayName: String? = null,
    ): String {
        val files = (listOf("install-hand.ps1") + BUNDLE_FILES.drop(1))
            .joinToString(",") { "'$it'" }
        val inner = StringBuilder()
        inner.append("\$ErrorActionPreference='Stop'; ")
        inner.append("\$d=Join-Path \$env:LOCALAPPDATA 'wherevercode-hand-install'; ")
        inner.append("New-Item -ItemType Directory -Force \$d | Out-Null; Set-Location \$d; ")
        inner.append("foreach(\$f in ").append(files).append("){")
        inner.append("Invoke-WebRequest -Uri ('").append(TRUSTED_BASE_URL).append("/'+\$f) -OutFile \$f; ")
        inner.append("if(-not (Test-Path \$f) -or (Get-Item \$f).Length -eq 0){throw ('download empty: '+\$f)}}; ")
        inner.append(".\\install-hand.ps1 -Version ").append(psQuote(version))
        inner.append(" -Port ").append(port)
        if (!deviceId.isNullOrBlank()) inner.append(" -DeviceId ").append(psQuote(deviceId))
        if (!displayName.isNullOrBlank()) inner.append(" -DisplayName ").append(psQuote(displayName))
        // 单引号包 -Command：外层 PowerShell 不展开 $d/$f，避免双层变量提前展开。
        return "powershell -ExecutionPolicy Bypass -Command '" +
            inner.toString().replace("'", "''") + "'"
    }

    /**
     * Mac/Linux 本机安装命令（安装包已在目标机 bundleDir 时用，
     * 如离线分享安装包或 SSH 上传后）。
     * @param version release 名（HandInstallBundle.version）。
     * @param bundleDir 安装包在目标机上的目录（含 hand_server.py 与脚本）。
     * @param port Hand 监听端口。
     * @param deviceId 设备 id（可空，空 = 目标机 hostname）。
     * @param displayName 显示名（可空，空 = hostname）。
     */
    fun unixLocalCommand(
        version: String,
        bundleDir: String,
        port: Int = HAND_PORT,
        deviceId: String? = null,
        displayName: String? = null,
    ): String {
        val sb = StringBuilder()
        sb.append("cd ").append(shellDirQuote(bundleDir)).append(" && ")
        sb.append("sh install-hand.sh --version ").append(shellQuote(version))
        sb.append(" --port ").append(port)
        if (!deviceId.isNullOrBlank()) sb.append(" --device-id ").append(shellQuote(deviceId))
        if (!displayName.isNullOrBlank()) sb.append(" --display-name ").append(shellQuote(displayName))
        return sb.toString()
    }

    /** Windows PowerShell 本机安装命令（安装包已在目标机 bundleDir 时用）。 */
    fun windowsLocalCommand(
        version: String,
        bundleDir: String,
        port: Int = HAND_PORT,
        deviceId: String? = null,
        displayName: String? = null,
    ): String {
        val sb = StringBuilder()
        sb.append("cd ").append(psDirQuote(bundleDir)).append("; ")
        sb.append("powershell -ExecutionPolicy Bypass -File .\\install-hand.ps1 -Version ").append(psQuote(version))
        sb.append(" -Port ").append(port)
        if (!deviceId.isNullOrBlank()) sb.append(" -DeviceId ").append(psQuote(deviceId))
        if (!displayName.isNullOrBlank()) sb.append(" -DisplayName ").append(psQuote(displayName))
        return sb.toString()
    }

    /**
     * SSH 一键安装时 App 在目标机上跑的命令（安装包已由 App 上传到
     * remoteBundleDir）。与 unixLocalCommand 同形，只是 bundle 已就位。
     */
    fun sshInstallCommand(
        version: String,
        remoteBundleDir: String,
        port: Int = HAND_PORT,
        deviceId: String? = null,
        displayName: String? = null,
    ): String = unixLocalCommand(version, remoteBundleDir, port, deviceId, displayName)

    /** 卸载命令（卸载脚本在一键安装目录里时直接跑；目录不存在时回退在线下载）。 */
    fun uninstallCommand(bundleDir: String): String =
        "if [ -f " + shellDirQuote(bundleDir) + "/uninstall-hand.sh ]; then cd " +
            shellDirQuote(bundleDir) + " && sh uninstall-hand.sh; else curl -fsSL " +
            shellQuote("$TRUSTED_BASE_URL/uninstall-hand.sh") + " | sh; fi"

    /** Windows 卸载：本地脚本优先（执行失败即停，不回退）；不存在才在线下载。 */
    fun windowsUninstallCommand(): String {
        val inner = "\$ErrorActionPreference='Stop'; " +
            "\$d=Join-Path \$env:LOCALAPPDATA 'wherevercode-hand-install'; " +
            "\$local=Join-Path \$d 'uninstall-hand.ps1'; " +
            "if(Test-Path \$local){& \$local}else{" +
            "\$tmp=Join-Path \$env:TEMP 'uninstall-hand.ps1'; " +
            "Invoke-WebRequest -Uri '" + TRUSTED_BASE_URL + "/uninstall-hand.ps1' -OutFile \$tmp; " +
            "if(-not (Test-Path \$tmp) -or (Get-Item \$tmp).Length -eq 0){throw 'download empty'}; & \$tmp}"
        return "powershell -ExecutionPolicy Bypass -Command '" + inner.replace("'", "''") + "'"
    }

    /**
     * shell 目录引用：~/ 前缀必须留在引号外才能展开，
     * 其余部分单引号转义。cd '~/x' 不展开 ~，是 cd 失败根因。
     */
    fun shellDirQuote(value: String): String = when {
        value == "~" -> "~"
        value.startsWith("~/") -> "~/" + shellQuote(value.removePrefix("~/"))
        else -> shellQuote(value)
    }

    /**
     * PowerShell 目录引用：$env: 前缀在单引号里不展开，
     * 须用双引号包住整串才能展开环境变量。
     */
    fun psDirQuote(value: String): String =
        if (value.startsWith("\$env:")) "\"" + value.replace("\"", "\\\"") + "\""
        else psQuote(value)

    /** shell 单引号转义（' → '\\''). */
    fun shellQuote(value: String): String = "'" + value.replace("'", "'\\''") + "'"

    /** PowerShell 单引号转义（' → ''）。 */
    fun psQuote(value: String): String = "'" + value.replace("'", "''") + "'"
}
