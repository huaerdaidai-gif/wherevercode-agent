import Foundation

/// 设备端一键安装与安装包引导（对齐 Android DeviceInstallController / HandInstallBundle）
/// 严格遵守契约：
/// 1. 脚本从可信发布地址获取，提供 SHA-256 校验和；
/// 2. 支持重复安装、平滑升级和干净卸载（带时间戳备份）；
/// 3. 不要求用户编造配对码或端口（默认统一使用 18743，启动后自动打印 6 位配对码与指纹）；
/// 4. 安装步骤全终端通用：任意终端可跑、装后自动发现、配对后授权新老项目、与 Paseo 等工具并行不冲突；云端走适配器/连接器。
public enum DeviceTargetOs: String, CaseIterable, Identifiable, Sendable {
    case mac = "Mac"
    case linux = "Linux"
    case windows = "Windows"
    case vps = "机房服务器 / VPS"
    case android = "Android"
    case ios = "iOS"
    case cloud = "云端 Agent"

    public var id: String { rawValue }

    public var iconName: String {
        switch self {
        case .mac: return "laptopcomputer"
        case .linux: return "server.rack"
        case .windows: return "desktopcomputer"
        case .vps: return "cloud"
        case .android: return "phone"
        case .ios: return "iphone"
        case .cloud: return "network"
        }
    }

    public var subtitle: String {
        switch self {
        case .mac: return "macOS 12+ · LaunchAgent 守护服务"
        case .linux: return "Ubuntu / Debian / CentOS · systemd 用户服务"
        case .windows: return "Windows 10/11 / Server · PowerShell 脚本"
        case .vps: return "云端 VPS / 远程 Linux 主机"
        case .android: return "移动端算力节点 · Termux 执行宿主 / Tailscale 专网"
        case .ios: return "本机沙盒与审批中心"
        case .cloud: return "API / Bot / MCP 适配器或连接器，无需安装 Hand"
        }
    }
}

public struct DeviceInstallGuide: Sendable {
    public static let defaultPort: Int = 18743
    /// release 名与 Android 一致：hand_server.py 的 SHA-256 前 12 位（内容定版本）。
    public static let defaultVersion: String = "ef1a6b15a3d8"

    public static let trustedBaseUrl = "https://raw.githubusercontent.com/huaerdaidai-gif/wherevercode-agent/main/android/app/src/main/assets/install"

    public static let scriptSha256: [String: String] = [
        "install-hand.sh": "13adebb124128b0dad509340265dc0958f1b45fc49715a4454e87c0da37b9f70",
        "install-hand.ps1": "a60e17391ab2e26a8eed54c4d4e47552f4127c1b63c482c7874bfdfc736ef82e",
        "uninstall-hand.sh": "b427c1efd0f58fdd8876bf1e1ddba18627a4f1de991357882362141c51c50e69",
        "hand_server.py": "ef1a6b15a3d8eaed1b1275c1959fd858ad534c70a363e8322be2a0d1bda2bf26",
        "uninstall-hand.ps1": "9cc6c91201b765ed6edb7c9a7dab37d9e6e978b13a980bdc94007ccaf39fe712",
        "acp_client.py": "43719e8889742083623d45f4b23e3e43442239e81f0361a9d61817fe5167a68f"
    ]

    /// 一键安装包文件清单（缺 acp_client.py 会导致 ACP 发现关闭，必须下全）。
    public static let bundleFiles: [String] =
        ["install-hand.sh", "hand_server.py", "acp_client.py", "uninstall-hand.sh", "uninstall-hand.ps1"]

    /// Mac/Linux 一键命令：建目录 → 下载完整安装包 → 安装。
    /// 目录用不带引号的 ~/ 写法保证 shell 展开（单引号包住 ~/ 不展开）。
    private static func unixOneClickCommand(port: Int) -> String {
        let files = bundleFiles.joined(separator: " ")
        return "mkdir -p ~/wherevercode-hand-install && cd ~/wherevercode-hand-install && "
            + "for f in \(files); do curl -fsSL '\(trustedBaseUrl)/'$f -o $f"
            + " || wget -q -O $f '\(trustedBaseUrl)/'$f || exit 1; [ -s $f ] || exit 1; done && "
            + "sh install-hand.sh --version '\(defaultVersion)' --port \(port)"
    }

    /// 生成一键安装命令
    public static func installCommand(for os: DeviceTargetOs, port: Int = defaultPort) -> String {
        switch os {
        case .mac, .linux, .vps:
            return unixOneClickCommand(port: port)
        case .windows:
            // 安装包目录与 Hand 状态目录分开，避免状态目录标记校验拒绝安装。
            return "powershell -ExecutionPolicy Bypass -Command '$ErrorActionPreference=''Stop''; $d=Join-Path $env:LOCALAPPDATA ''wherevercode-hand-install''; New-Item -ItemType Directory -Force $d | Out-Null; Set-Location $d; foreach($f in ''install-hand.ps1'',''hand_server.py'',''acp_client.py'',''uninstall-hand.sh'',''uninstall-hand.ps1''){Invoke-WebRequest -Uri (''\(trustedBaseUrl)/''+$f) -OutFile $f; if(-not (Test-Path $f) -or (Get-Item $f).Length -eq 0){throw (''download empty: ''+$f)}}; .\\install-hand.ps1 -Version ''\(defaultVersion)'' -Port \(port)'"
        case .android:
            return "pkg install -y curl python python-cryptography && " + unixOneClickCommand(port: port)
        case .ios:
            return "iOS 作为控制端和审批中心，在沙盒内运行，无需安装 Hand 服务端。"
        case .cloud:
            return "云端 Agent 走 API / Bot / MCP 等适配器或连接器接入，无需在远端安装 Hand 服务。"
        }
    }

    /// 本地已下载安装包时的执行命令
    public static func localRunCommand(for os: DeviceTargetOs, port: Int = defaultPort) -> String {
        switch os {
        case .mac, .linux, .vps, .android:
            return "cd ~/wherevercode-hand-install && sh install-hand.sh --version '\(defaultVersion)' --port \(port)"
        case .windows:
            return "powershell -ExecutionPolicy Bypass -File .\\install-hand.ps1 -Version \(defaultVersion) -Port \(port)"
        default:
            return installCommand(for: os, port: port)
        }
    }

    /// 卸载命令
    public static func uninstallCommand(for os: DeviceTargetOs) -> String {
        switch os {
        case .mac, .linux, .vps, .android:
            return "if [ -f ~/wherevercode-hand-install/uninstall-hand.sh ]; then cd ~/wherevercode-hand-install && sh uninstall-hand.sh; else curl -fsSL \(trustedBaseUrl)/uninstall-hand.sh | sh; fi"
        case .windows:
            return "powershell -ExecutionPolicy Bypass -Command '$ErrorActionPreference=''Stop''; $d=Join-Path $env:LOCALAPPDATA ''wherevercode-hand-install''; $local=Join-Path $d ''uninstall-hand.ps1''; if(Test-Path $local){& $local}else{$tmp=Join-Path $env:TEMP ''uninstall-hand.ps1''; Invoke-WebRequest -Uri ''\(trustedBaseUrl)/uninstall-hand.ps1'' -OutFile $tmp; if(-not (Test-Path $tmp) -or (Get-Item $tmp).Length -eq 0){throw ''download empty''}; & $tmp}'"
        default:
            return "无须执行卸载操作。"
        }
    }

    /// 安装与配对说明（全终端通用化：兼容系统终端/iTerm/VSCode/SSH、新老项目、Paseo、适配器与连接器）
    public static func stepInstructions(for os: DeviceTargetOs) -> [String] {
        switch os {
        case .mac:
            return [
                "在 Mac 任意终端（系统终端、iTerm、VS Code 终端或 SSH）运行安装命令。",
                "脚本自动配置 Python 环境与 LaunchAgent 守护服务；与 Paseo 等工具并行运行互不冲突。",
                "装好后 Hand 会自动在局域网广播，回到 App 即可自动发现；配对后可授权新老项目。"
            ]
        case .linux, .vps:
            return [
                "在 Linux 主机或 VPS 终端（SSH 会话、tmux 或控制台）运行安装命令。",
                "脚本配置 systemd 用户服务监听 18743 端口；与 Paseo 等工具并行运行不冲突。",
                "输出末尾打印 6 位配对码与指纹；在 App 确认局域网发现或填入 IP 配对，可授权新老项目。"
            ]
        case .windows:
            return [
                "在 Windows PowerShell 或终端中粘贴并执行安装命令。",
                "脚本自动配置后台服务；与 Paseo 等工具并行运行不冲突。",
                "运行完成后展示配对码与指纹，回到 App 填入配对码完成连接；配对后可授权新老项目。"
            ]
        case .android:
            return [
                "在 Android 手机（如 Redmi K70 / 小米）打开 Termux 终端运行安装命令。",
                "脚本自动申请唤醒锁防休眠，启动 Hand 18743 服务；与 Paseo 等工具并行不冲突。",
                "装好后打印配对码与 IP（含 Tailscale 专网），回到 App 输入配对码秒级连接，可授权新老项目。"
            ]
        case .ios:
            return [
                "iOS 作为控制端和审批中心在沙盒内运行，无需部署 Hand 服务端。"
            ]
        case .cloud:
            return [
                "云端 Agent 不装 Hand，走 API / Bot / MCP 等适配器或连接器接入。在 Agent 页添加对应 Agent 即可。"
            ]
        }
    }
}
