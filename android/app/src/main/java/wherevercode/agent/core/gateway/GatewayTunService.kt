package wherevercode.agent.core.gateway

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.VpnService
import android.os.Build
import android.os.ParcelFileDescriptor
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import java.io.File
import java.io.FileDescriptor

/**
 * 网关形态二（安卓 TUN 全局模式）VpnService 胶水层。
 *
 * 形态一（现行已通）：App 内 WebView 代理 -> 本地 SOCKS -> shoes
 * 子进程 -> 节点；小米自带浏览器等 App 外流量不经代理。
 * 形态二（本文件）：VpnService 系统授权一次，Builder 全局路由
 * 0.0.0.0/0（+ ::/0），全手机流量进 TUN fd，shoes 子进程读 fd
 * 按 [GatewayTunConfig] 规则分流：豆包/国内直连、广告 REJECT、
 * 其余走节点、节点挂 fail-closed（黑洞，绝不降级直连）。
 *
 * ================= 未证实，禁止宣称已通 =================
 * 1. 钉版 shoes v0.3.8 静态 musl CLI 二进制（现 libshoes.so exec
 *    形态）是否编入 TUN 入站、`device_fd` 在 exec 子进程下是否
 *    可用：未证实。现行上游文档有 TUN/device_fd，v0.3.8 release
 *    notes 提及 TUN，但上游移动端正路是 JNI 嵌入
 *    （aarch64-linux-android `--lib` + ShoesNative.protect 回调），
 *    不是 exec CLI。真机第一步：钉版二进制对渲染配置跑 `check`。
 * 2. fd 继承：持有 [ParcelFileDescriptor] 所有权、清 FD_CLOEXEC
 *    再 ProcessBuilder 启动子进程，是最佳努力实现，未证实。
 *    安卓 libcore 的 fork/exec 路径可能在子进程关闭 stdio 之外
 *    的 fd（同类 App 如 shadowsocks-android 是经 Unix socket
 *    SCM_RIGHTS 把 fd 传给 tun2socks，而非继承）；若继承不通，
 *    shoes 会因 device_fd 无效退出，本服务保持 TUN 已建立状态
 *    黑洞 fail-closed 并报 Failed（用户关开关恢复），绝不自动
 *    撤 VPN 降级直连。继承不通时的正路是切 JNI 嵌入形态
 *    （上游支持，protect 回调直达 [VpnService.protect]），
 *    或给内核加 SCM_RIGHTS 接收端——都不是本胶水层能单独解决的。
 * 3. protect：本实现靠 addDisallowedApplication(本包名) 使本 App
 *    全部进程（含 shoes 子进程，同 UID）绕过 TUN，子进程出站
 *    天然不回环、无需 protect 回调。代价：本 App 自身流量
 *    （含四腿 WebView）不进 TUN，仍须形态一 SOCKS 覆盖；
 *    若集成方在 TUN 开启时把形态一完全停掉并清 WebView 代理，
 *    App 内境外腿将直连（泄漏/被墙）。互斥回调
 *    [GatewayTunModeListener.onTunWillStart] 把这一决策交给
 *    集成方：推荐 TUN 模式下保留形态一 SOCKS 入站只服务本 App
 *    （两进程并存技术上无回环），或后续把 SOCKS+TUN 两入站
 *    合并进同一份 shoes 配置单进程。Funk 定的「互斥可切换」
 *    若指用户可见模式二选一、App 内腿仍走形态一，则与此一致；
 *    若指停形态一，则须先定 App 内腿去向，不得默认直连。
 * ==========================================================
 *
 * 授权流程（设置页发起，本服务不弹窗）：
 *   val intent = VpnService.prepare(context)
 *   if (intent != null) startActivityForResult(intent, REQ) // 系统授权框，一次
 *   // RESULT_OK 后（或 intent==null 已授权）：
 *   GatewayTunRuntime.requestStart(context, request, listener)
 * 授权一次后系统记住；用户在系统设置撤销、或另一 VPN
 * （如 Tailscale）启动顶掉本 VPN 时走 [onRevoke]。
 * 系统同时只能一个 VPN：开 TUN = Tailscale 断开（tailnet 不可达，
 * 含经 tailnet 的 Mac/手机互联）；开 Tailscale = 本 TUN 被 revoke。
 * 设置页 UI 必须明示这一点，不得默默顶掉。
 *
 * 与形态一互斥/切换经 [GatewayTunModeListener] 回调：
 * onTunWillStart 在 establish 前调用，集成方在此停/保留形态一，
 * 返回 false 则中止 TUN 启动（不 establish、不动现有流量）；
 * onTunStopped 在 TUN 完全拆除后调用，集成方恢复形态一。
 */
class GatewayTunService : VpnService() {

    /** TUN fd 所有权：持有 PFD 至拆除时 close，fd 整数只作 device_fd 编号。 */
    private var tunPfd: ParcelFileDescriptor? = null
    private var coreProcess: Process? = null
    private var configFile: File? = null
    @Volatile private var stopping = false
    @Volatile private var lastCoreLine: String? = null
    /** onTunWillStart 已成功调用、形态一已被集成方处置的标记。 */
    private var modeSwitched = false

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopTun(finalState = GatewayTunState.Stopped)
                return START_NOT_STICKY
            }
            ACTION_START -> startTun()
            else -> {
                // 系统重启服务（always-on VPN/进程被杀后拉起）时
                // intent 可能为空：无内存中请求（节点/规则在
                // GatewayTunRuntime，进程死即丢）则 fail-closed
                // 自停，绝不无配置 establish 黑洞全手机。
                // always-on + lockdown 场景须另行把请求持久化
                // （Keystore）后在此恢复，本版不支持，明示。
                if (GatewayTunRuntime.request == null) {
                    setState(GatewayTunState.Failed("TUN 服务被系统拉起但无节点配置，已自停（fail-closed）"))
                    stopSelf()
                    return START_NOT_STICKY
                }
                startTun()
            }
        }
        return START_STICKY
    }

    @Synchronized
    private fun startTun() {
        if (tunPfd != null) return // 已在运行，重复 start 幂等
        stopping = false
        val request = GatewayTunRuntime.request
        if (request == null) {
            setState(GatewayTunState.Failed("TUN 未启动：无节点/规则请求（fail-closed）"))
            stopSelf()
            return
        }
        // 未授权不 establish：prepare 非空说明需先走系统授权框，
        // 由设置页发起；服务内无 Activity 不能弹窗。
        if (prepare(this) != null) {
            setState(GatewayTunState.Failed("TUN 未启动：VPN 未授权，请在设置页完成系统授权"))
            stopSelf()
            return
        }
        // 形态一互斥决策点：集成方返回 false 则中止，现有流量不动。
        val listener = GatewayTunRuntime.listener
        if (listener != null && !listener.onTunWillStart()) {
            setState(GatewayTunState.Failed("TUN 未启动：形态一互斥回调拒绝切换"))
            stopSelf()
            return
        }
        modeSwitched = listener != null
        setState(GatewayTunState.Starting)
        try {
            val pfd = buildTunInterface()
                ?: run {
                    setState(GatewayTunState.Failed("TUN 建立失败：establish() 返回 null（授权被撤销或已有 VPN）"))
                    notifyTunStoppedOnce()
                    stopSelf()
                    return
                }
            // 不 detachFd：本服务持有 PFD 所有权至拆除（上游要求 App
            // 保留 device_fd 所有权至原生服务停止），拆除时 pfd.close()
            // 关 fd。fd 整数只写进配置作 device_fd 编号；Os.* 须传
            // FileDescriptor 对象（pfd.fileDescriptor），传 Int 编译不过。
            // 清 CLOEXEC 为最佳努力，未证实继承。
            tunPfd = pfd
            val fd = pfd.fd
            clearCloseOnExec(pfd.fileDescriptor)

            val binary = File(applicationInfo.nativeLibraryDir, "libshoes.so")
            if (!binary.isFile) {
                failKeepTun("TUN 内核二进制缺失（libshoes.so 未 provision），流量黑洞 fail-closed，请关开关恢复")
                return
            }
            val cfg = File(filesDir, "gateway-tun-core.yaml")
            cfg.writeText(
                GatewayTunConfig.renderTunConfig(
                    node = request.node,
                    deviceFd = fd,
                    userRules = request.userRules,
                    adBlock = request.adBlock,
                ),
            )
            runCatching {
                java.nio.file.Files.setPosixFilePermissions(
                    cfg.toPath(),
                    java.nio.file.attribute.PosixFilePermissions.fromString("rw-------"),
                )
            }
            configFile = cfg

            val proc = ProcessBuilder(binary.absolutePath, cfg.absolutePath)
                .redirectErrorStream(true)
                .start()
            coreProcess = proc
            drainCoreOutput(proc, request.node)
            watchCoreExit(proc)

            startForeground(NOTIFICATION_ID, buildNotification("网关 TUN 全局模式运行中"))
            // 注意：Running 只表示 TUN 已建立 + 子进程已拉起；
            // fd 继承/真实流量未验通前，UI 不得显示「已通」，
            // 须以出口 IP/浏览器实测为准（见交付报告验证步骤）。
            setState(GatewayTunState.Running)
        } catch (e: Exception) {
            // 配置渲染抛错（节点/规则非法）等：若 TUN 已建立则
            // 保持黑洞 fail-closed 并报 Failed；未建立则自停。
            if (tunPfd != null) {
                failKeepTun("TUN 内核启动失败：${e.message}，流量黑洞 fail-closed，请关开关恢复")
            } else {
                setState(GatewayTunState.Failed("TUN 启动失败：${e.message}（fail-closed）"))
                notifyTunStoppedOnce()
                stopSelf()
            }
        }
    }

    /**
     * Builder 全局路由。地址/路由/DNS 与 [GatewayTunConfig] 约定：
     * 172.19.0.1/30、MTU 1500、DNS 指向公网解析器但流量进 TUN
     * 后被 dns_hijack 拦截（劫持不通时 DNS 包按规则走节点，
     * 仍不直连泄漏，只是解析走境外）。
     */
    private fun buildTunInterface(): ParcelFileDescriptor? {
        val builder = Builder()
            .setSession("WhereverCode 网关")
            .setMtu(GatewayTunConfig.MTU)
            .addAddress("172.19.0.1", 30)
            .addRoute("0.0.0.0", 0)
            .addDnsServer("1.1.1.1")
            .addDnsServer("8.8.8.8")
        if (CAPTURE_IPV6) {
            // 捕获 IPv6 防泄漏：只加 v4 路由时 v6 流量绕过 VPN
            // 直连。捕获后 v6 目标按规则走节点/直连；节点不支持
            // v6 出站时 v6 连接失败（fail-closed）而非泄漏。
            // 真机若证实 v6 全断且不可接受，再议关此开关——
            // 关 = 明确接受 v6 直连泄漏，须 Funk 点头。
            builder.addAddress("fdfe:dcba:9876::1", 126)
            builder.addRoute("::", 0)
        }
        try {
            // 本 App（含 shoes 子进程）绕过 TUN：防内核出站回环，
            // 免 protect 回调；本 App 流量走形态一（见类注释 3）。
            builder.addDisallowedApplication(packageName)
        } catch (e: PackageManager.NameNotFoundException) {
            // 本包名查不到属异常：宁可不启动也不冒回环风险。
            throw IllegalStateException("addDisallowedApplication 失败: ${e.message}", e)
        }
        // 不调用 allowBypass()：那会允许 App 绑定底层网络绕过
        // VPN，等于给全局模式开后门泄漏。
        // 不调用 setBlocking(true)：fd 交原生栈，阻塞模式由内核
        // 自行设置（未证实点，真机验）。
        packageManager.getLaunchIntentForPackage(packageName)?.let { launch ->
            val pending = PendingIntent.getActivity(
                this, 0, launch,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            builder.setConfigureIntent(pending)
        }
        return builder.establish()
    }

    /** 清 FD_CLOEXEC，使 fd 有机会被 exec 的子进程继承（未证实）。 */
    private fun clearCloseOnExec(fd: FileDescriptor) {
        try {
            val flags = Os.fcntlInt(fd, OsConstants.F_GETFD, 0)
            Os.fcntlInt(fd, OsConstants.F_SETFD, flags and OsConstants.FD_CLOEXEC.inv())
        } catch (e: ErrnoException) {
            // 清不掉则子进程大概率拿不到 fd，内核会退出走
            // watchCoreExit 的 Failed 黑洞路径；此处只记录。
            lastCoreLine = "清 FD_CLOEXEC 失败: ${e.message}"
        }
    }

    /** 排空子进程输出防管道堵死；脱敏后只留最后一行诊断。 */
    private fun drainCoreOutput(proc: Process, node: GatewayNodeConfig) {
        val secrets = listOf(node.password, node.uuid, node.realityPublicKey)
            .filter { it.isNotBlank() }
        Thread {
            runCatching {
                proc.inputStream.bufferedReader().forEachLine { line ->
                    var safe = line.trim()
                    secrets.forEach { safe = safe.replace(it, "<redacted>") }
                    if (safe.isNotEmpty()) lastCoreLine = safe.take(300)
                }
            }
        }.apply { isDaemon = true; name = "gateway-tun-core-drain"; start() }
    }

    /**
     * 内核退出看守：非主动停止时内核死 = TUN 无人读包。
     * 保持 TUN 建立黑洞 fail-closed（绝不自动撤 VPN 降级直连），
     * 报 Failed 并更新通知，用户关开关或切回形态一恢复。
     */
    private fun watchCoreExit(proc: Process) {
        Thread {
            val code = runCatching { proc.waitFor() }.getOrDefault(-1)
            if (!stopping && coreProcess === proc) {
                failKeepTun(
                    "TUN 内核已退出（code=$code${lastCoreLine?.let { "：$it" } ?: ""}），" +
                        "流量黑洞 fail-closed，请关开关恢复",
                )
            }
        }.apply { isDaemon = true; name = "gateway-tun-core-watch"; start() }
    }

    @Synchronized
    private fun failKeepTun(reason: String) {
        setState(GatewayTunState.Failed(reason))
        // TUN 保持黑洞，但本 App 被 disallowed 不受影响，
        // 形态一可恢复只服务本 App，不必陪全手机一起断。
        notifyTunStoppedOnce()
        runCatching {
            val manager = getSystemService(NotificationManager::class.java)
            manager?.notify(NOTIFICATION_ID, buildNotification("网关 TUN 故障：流量已阻断，请关开关"))
        }
    }

    /**
     * 主动停止/被 revoke 的统一拆除：先杀内核、再关 fd
     * （关 fd 即撤 TUN 接口与全局路由，系统流量恢复直连/
     * 其他 VPN），删含密钥配置，回调形态一恢复。
     */
    @Synchronized
    private fun stopTun(finalState: GatewayTunState) {
        stopping = true
        runCatching { coreProcess?.destroy() }
        coreProcess = null
        runCatching { tunPfd?.close() }
        tunPfd = null
        runCatching { configFile?.delete() }
        configFile = null
        @Suppress("DEPRECATION")
        runCatching { stopForeground(true) }
        setState(finalState)
        notifyTunStoppedOnce()
        stopSelf()
    }

    /** 形态一恢复回调只发一次，且仅在 onTunWillStart 成功后。 */
    private fun notifyTunStoppedOnce() {
        if (modeSwitched) {
            modeSwitched = false
            GatewayTunRuntime.listener?.onTunStopped()
        }
    }

    /**
     * 系统撤销：用户在系统设置断开、或另一 VPN（如 Tailscale）
     * 启动顶掉。拆除并报 Revoked，不自动重连、不与系统抢 VPN；
     * 形态一经 onTunStopped 恢复。撤销后流量去向由系统/新 VPN
     * 决定，非本服务降级。
     */
    override fun onRevoke() {
        stopTun(finalState = GatewayTunState.Revoked)
        super.onRevoke()
    }

    override fun onDestroy() {
        if (tunPfd != null || coreProcess != null) {
            stopping = true
            runCatching { coreProcess?.destroy() }
            coreProcess = null
            runCatching { tunPfd?.close() }
            tunPfd = null
            runCatching { configFile?.delete() }
            configFile = null
        }
        super.onDestroy()
    }

    private fun setState(state: GatewayTunState) {
        GatewayTunRuntime.state = state
        GatewayTunRuntime.listener?.onTunStateChanged(state)
    }

    private fun buildNotification(text: String): Notification {
        val manager = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && manager != null) {
            manager.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_ID, "网关 TUN", NotificationManager.IMPORTANCE_LOW,
                ),
            )
        }
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
        return builder
            .setContentTitle("WhereverCode 网关")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.sym_def_app_icon)
            .setOngoing(true)
            .build()
    }

    companion object {
        const val ACTION_START = "wherevercode.agent.gateway.TUN_START"
        const val ACTION_STOP = "wherevercode.agent.gateway.TUN_STOP"
        private const val CHANNEL_ID = "gateway_tun"
        private const val NOTIFICATION_ID = 0x7A11

        /** 捕获 IPv6 防泄漏；关掉等于接受 v6 直连，须 Funk 点头。 */
        const val CAPTURE_IPV6 = true
    }
}

/** TUN 启动请求：节点 + 用户规则 + 广告开关，与形态一共用同一份。 */
data class GatewayTunRequest(
    val node: GatewayNodeConfig,
    val userRules: List<GatewayRule> = emptyList(),
    val adBlock: Boolean = true,
)

/** TUN 状态；Running 不等于流量已通（见 GatewayTunService 类注释）。 */
sealed interface GatewayTunState {
    data object Stopped : GatewayTunState
    data object Starting : GatewayTunState
    data object Running : GatewayTunState
    data object Revoked : GatewayTunState
    data class Failed(val reason: String) : GatewayTunState
}

/**
 * 形态一互斥/状态回调，集成方（设置页/运行时）实现。
 * 回调在服务线程触发，实现方须自行切主线程更新 UI；
 * onTunWillStart 不得阻塞过久（establish 前同步调用）。
 */
interface GatewayTunModeListener {
    /**
     * TUN establish 前：停形态一或保留其 SOCKS 只服务本 App
     * （决策见 GatewayTunService 类注释 3）。返回 false 中止启动。
     */
    fun onTunWillStart(): Boolean

    /**
     * TUN 不再接管（主动停/revoke/启动失败/内核死黑洞）：
     * 恢复形态一。黑洞情形下 TUN 接口仍在，但本 App 被
     * disallowed 不受影响，形态一恢复只服务本 App。
     */
    fun onTunStopped()

    /** 状态变化通知（Starting/Running/Failed/Revoked/Stopped）。 */
    fun onTunStateChanged(state: GatewayTunState)
}

/**
 * TUN 运行时入口：设置页先完成 VpnService.prepare 授权，
 * 再经此启停。请求/监听只存内存，进程死即丢（always-on
 * 恢复不支持，见 GatewayTunService.onStartCommand 注释）。
 */
object GatewayTunRuntime {
    @Volatile var request: GatewayTunRequest? = null
        private set
    @Volatile var listener: GatewayTunModeListener? = null
        private set
    @Volatile var state: GatewayTunState = GatewayTunState.Stopped
        internal set

    /**
     * 授权意图：非空时设置页须 startActivityForResult 弹系统
     * 授权框，RESULT_OK 后再调 [requestStart]；为空表示已授权。
     * 注意另一 VPN（如 Tailscale）正运行时，授权通过即顶掉它。
     */
    fun prepareIntent(context: Context): Intent? = VpnService.prepare(context)

    fun requestStart(
        context: Context,
        request: GatewayTunRequest,
        listener: GatewayTunModeListener?,
    ) {
        this.request = request
        this.listener = listener
        val intent = Intent(context, GatewayTunService::class.java)
            .setAction(GatewayTunService.ACTION_START)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            context.startForegroundService(intent)
        } else {
            context.startService(intent)
        }
    }

    fun requestStop(context: Context) {
        val intent = Intent(context, GatewayTunService::class.java)
            .setAction(GatewayTunService.ACTION_STOP)
        // 服务未运行时 startService 会拉起再自停，无副作用；
        // 用普通 startService 避免前台服务启动时限约束。
        runCatching { context.startService(intent) }
    }
}
