// WhereverCode Agent — Android
//
// 网关一包 C（2026-12-24）：安卓 TUN 全局模式 + 全浏览器面走网关。
// 基线 main 5eae9ff2。形态一（APP 内嵌）= GatewayB2Runtime 本地
// loopback CONNECT 代理 + ProxyController 进程级覆盖 + shoes 内核
// SOCKS5 上游；本文件加形态二（TUN 全局）= VpnService 建 TUN 捕获
// 其他 App / 外部浏览器 / DownloadManager 系统进程流量。
//
// round2：已集成纯 Kotlin 用户态转发器 [GatewayTunForwarder]
// （tun2socks 等价，无 native 组件）：TCP 终止重组后 NODE 经
// 内核 SOCKS5、DIRECT/BYPASS/豆包直连经 protect() 直连、
// REJECT 回 RST；UDP 经 SOCKS5 UDP ASSOCIATE 或直连；
// DNS fake-IP 使域名规则在 TUN 层命中。失败 fail-closed，
// NODE 绝不改直连兜底。真机验证仍 NOT_RUN，不得声称真机已通。
//
// 防环：shoes 内核是子进程，其出站 socket 无法由本进程
// VpnService.protect()（protect 只作用于本进程 socket），故 Builder
// 必须 addDisallowedApplication(本包名) 把本 uid（含内核子进程）
// 排除出 TUN；代价是本 App 非 WebView 流量（HttpURLConnection 等）
// 不被 TUN 捕获，本进程 WebView 仍经形态一本地代理走同一分流
// （同一网关的防环实现细节，不是两个用户模式并存）。用户模式
// 三选一互斥：OFF / APP_EMBEDDED / TUN_GLOBAL，TUN 只能从
// APP_EMBEDDED 进入、关闭回 APP_EMBEDDED。
// 真机 / 真实节点 / 出口 IP：NOT_RUN。

package wherevercode.agent.core.gateway

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.VpnService
import android.os.Build
import android.os.ParcelFileDescriptor
import java.io.FileInputStream
import java.io.FileOutputStream
import java.net.Socket
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/** 用户模式三选一（互斥）。TUN 只能从 APP_EMBEDDED 进入。 */
enum class GatewayMode { OFF, APP_EMBEDDED, TUN_GLOBAL }

enum class GatewayTunState {
    STOPPED, AWAITING_PERMISSION, STARTING, RUNNING,
    STOPPING, FAILED, PERMISSION_DENIED, REVOKED,
}

/** 状态机副作用（由 Runtime/UI 执行，纯逻辑只产出清单）。 */
enum class GatewayTunEffect {
    START_EMBEDDED, STOP_EMBEDDED, REQUEST_VPN_PERMISSION,
    START_VPN_SERVICE, STOP_VPN_SERVICE, REAPPLY_PROXY_OVERRIDE,
    SHOW_PERMISSION_DENIED, SHOW_FORWARDER_GAP_WARNING,
    SHOW_TUN_REVOKED_FALLBACK,
}

/** 浏览器面 / 流量来源（诊断计数按此区分）。 */
enum class GatewayTrafficSource {
    /** 网页腿 WebSeatEngine WebView（CONNECT 层与通用内嵌不可分，见文档）。 */
    WEB_LEG,
    /** 通用内嵌 WebView（ProxyController 进程级覆盖的全部 CONNECT）。 */
    EMBEDDED_WEBVIEW,
    /** 打开链接 ACTION_VIEW / CustomTabs（外部浏览器进程）。 */
    OPEN_LINK,
    /** 下载 DownloadManager（系统服务进程）。 */
    DOWNLOAD,
    /** 图片 BitmapFactory（本地文件解码，非网络）。 */
    IMAGE,
    /** TUN 全局捕获的 IP 包（其他 App/外部浏览器/系统下载）。 */
    TUN_GLOBAL,
    /** 其他 App 流量（TUN 决策层口径，与 TUN_GLOBAL 包计数分开记）。 */
    OTHER_APP,
}

enum class GatewayCoverage {
    VIA_EMBEDDED_PROXY, VIA_TUN, DIRECT_NOT_COVERED,
    LOCAL_NO_NETWORK, FAIL_CLOSED_DROPPED,
}

/** TUN 包的 would-be 走向（转发组件缺失时实际一律丢弃）。 */
enum class GatewayTunAction {
    DIRECT_PROTECTED, VIA_CORE_SOCKS, DROP_FAIL_CLOSED,
}

object GatewayTunPolicy {
    /**
     * IP 包级转发是否已集成。round2 起 true：用户态转发器
     * [GatewayTunForwarder] 做 TCP/UDP 转发（真机 NOT_RUN）。
     */
    const val FORWARDER_AVAILABLE = true

    data class SwitchDecision(
        val allowed: Boolean,
        val nextMode: GatewayMode,
        val nextState: GatewayTunState,
        val effects: List<GatewayTunEffect>,
        val reason: String? = null,
    )

    /**
     * 模式切换决策（纯逻辑）。
     * @param permissionGranted VpnService.prepare() 是否已授权（返回 null）。
     * @param gatewayReady 形态一是否就绪（开关开+节点已配置+内核 Ready+
     *   本地代理在听）。不就绪时拒绝进 TUN，留在形态一 fail-closed，
     *   不建一个无上游的 TUN 把全机流量黑洞化还不报错。
     */
    fun decideSwitch(
        from: GatewayMode,
        to: GatewayMode,
        permissionGranted: Boolean,
        gatewayReady: Boolean,
    ): SwitchDecision {
        if (from == to) {
            return SwitchDecision(true, from, stateFor(from), emptyList())
        }
        return when (to) {
            GatewayMode.OFF -> SwitchDecision(
                allowed = true,
                nextMode = GatewayMode.OFF,
                nextState = GatewayTunState.STOPPED,
                effects = if (from == GatewayMode.TUN_GLOBAL) {
                    listOf(
                        GatewayTunEffect.STOP_VPN_SERVICE,
                        GatewayTunEffect.STOP_EMBEDDED,
                    )
                } else {
                    listOf(GatewayTunEffect.STOP_EMBEDDED)
                },
            )
            GatewayMode.APP_EMBEDDED -> SwitchDecision(
                allowed = true,
                nextMode = GatewayMode.APP_EMBEDDED,
                nextState = GatewayTunState.STOPPED,
                effects = if (from == GatewayMode.TUN_GLOBAL) {
                    // 关闭 TUN 回形态一：停 VpnService，本地代理覆盖
                    // 本就保留（防环），补设一次确认 + WebView 不降级。
                    listOf(
                        GatewayTunEffect.STOP_VPN_SERVICE,
                        GatewayTunEffect.REAPPLY_PROXY_OVERRIDE,
                    )
                } else {
                    listOf(GatewayTunEffect.START_EMBEDDED)
                },
            )
            GatewayMode.TUN_GLOBAL -> when {
                from == GatewayMode.OFF -> SwitchDecision(
                    allowed = false,
                    nextMode = GatewayMode.OFF,
                    nextState = GatewayTunState.STOPPED,
                    effects = emptyList(),
                    reason = "TUN 全局须先开启形态一网关（节点+内核就绪）再进入，拒绝直跳",
                )
                !gatewayReady -> SwitchDecision(
                    allowed = false,
                    nextMode = GatewayMode.APP_EMBEDDED,
                    nextState = GatewayTunState.FAILED,
                    effects = emptyList(),
                    reason = "网关未就绪（节点未配置/内核未 Ready/本地代理未起），" +
                        "拒绝建立 TUN，留在形态一 fail-closed",
                )
                !permissionGranted -> SwitchDecision(
                    allowed = true,
                    nextMode = GatewayMode.APP_EMBEDDED,
                    nextState = GatewayTunState.AWAITING_PERMISSION,
                    effects = listOf(GatewayTunEffect.REQUEST_VPN_PERMISSION),
                    reason = "等待系统 VPN 授权；授权前保持形态一，不泄漏",
                )
                else -> SwitchDecision(
                    allowed = true,
                    nextMode = GatewayMode.TUN_GLOBAL,
                    nextState = GatewayTunState.STARTING,
                    effects = buildList {
                        add(GatewayTunEffect.START_VPN_SERVICE)
                        if (!FORWARDER_AVAILABLE) {
                            add(GatewayTunEffect.SHOW_FORWARDER_GAP_WARNING)
                        }
                    },
                )
            }
        }
    }

    /** 授权结果回填：拒绝则留在形态一并明示，绝不降级直连或静默重试。 */
    fun onPermissionResult(granted: Boolean, gatewayReady: Boolean): SwitchDecision =
        if (!granted) {
            SwitchDecision(
                allowed = false,
                nextMode = GatewayMode.APP_EMBEDDED,
                nextState = GatewayTunState.PERMISSION_DENIED,
                effects = listOf(GatewayTunEffect.SHOW_PERMISSION_DENIED),
                reason = "用户拒绝 VPN 授权：TUN 未开启，保持形态一（内嵌 WebView 仍走网关）",
            )
        } else {
            decideSwitch(
                GatewayMode.APP_EMBEDDED, GatewayMode.TUN_GLOBAL,
                permissionGranted = true, gatewayReady = gatewayReady,
            )
        }

    /** 系统撤销（用户在系统设置断开/其他 VPN 抢占）：回形态一，不回直连。 */
    fun onRevoked(): SwitchDecision = SwitchDecision(
        allowed = true,
        nextMode = GatewayMode.APP_EMBEDDED,
        nextState = GatewayTunState.REVOKED,
        effects = listOf(
            GatewayTunEffect.STOP_VPN_SERVICE,
            GatewayTunEffect.REAPPLY_PROXY_OVERRIDE,
            GatewayTunEffect.SHOW_TUN_REVOKED_FALLBACK,
        ),
        reason = "TUN 被系统撤销：已回形态一，内嵌 WebView 仍走网关；" +
            "其他 App 恢复系统直连（非本 App 泄漏，诊断明示）",
    )

    /** establish() 失败：留在形态一 fail-closed 明示，不假装 TUN 已通。 */
    fun onEstablishFailed(reason: String): SwitchDecision = SwitchDecision(
        allowed = false,
        nextMode = GatewayMode.APP_EMBEDDED,
        nextState = GatewayTunState.FAILED,
        effects = listOf(GatewayTunEffect.REAPPLY_PROXY_OVERRIDE),
        reason = "TUN 建立失败：$reason（留在形态一，不直连兜底）",
    )

    private fun stateFor(mode: GatewayMode): GatewayTunState =
        if (mode == GatewayMode.TUN_GLOBAL) GatewayTunState.RUNNING
        else GatewayTunState.STOPPED

    /**
     * 某来源在某模式下是否走网关（纯逻辑，计数与 UI 标注共用）。
     * 打开链接/下载/其他 App：形态一不覆盖（外部/系统进程），
     * TUN 下被捕获——转发组件缺失时实际 fail-closed 丢弃，如实记
     * FAIL_CLOSED_DROPPED 而非 VIA_TUN。
     */
    fun coverage(source: GatewayTrafficSource, mode: GatewayMode): GatewayCoverage =
        when (source) {
            GatewayTrafficSource.IMAGE -> GatewayCoverage.LOCAL_NO_NETWORK
            GatewayTrafficSource.WEB_LEG,
            GatewayTrafficSource.EMBEDDED_WEBVIEW -> when (mode) {
                GatewayMode.OFF -> GatewayCoverage.DIRECT_NOT_COVERED
                // TUN 下本进程 self-exclusion 防环，WebView 仍经本地代理。
                GatewayMode.APP_EMBEDDED,
                GatewayMode.TUN_GLOBAL -> GatewayCoverage.VIA_EMBEDDED_PROXY
            }
            GatewayTrafficSource.OPEN_LINK,
            GatewayTrafficSource.DOWNLOAD,
            GatewayTrafficSource.OTHER_APP,
            GatewayTrafficSource.TUN_GLOBAL -> when (mode) {
                GatewayMode.TUN_GLOBAL ->
                    if (FORWARDER_AVAILABLE) GatewayCoverage.VIA_TUN
                    else GatewayCoverage.FAIL_CLOSED_DROPPED
                GatewayMode.OFF,
                GatewayMode.APP_EMBEDDED -> GatewayCoverage.DIRECT_NOT_COVERED
            }
        }

    /**
     * TUN 分流决策（复用 [GatewayB2RoutePolicy]，豆包直连规则在
     * 决策层生效）。[host] 为域名时按域名判；只有 IP 字面量时
     * （无 fake-ip DNS 时 TUN 包只有 IP）豆包域名规则无法命中，
     * 公网 IP 一律 NODE，私网/回环 BYPASS——绝不因判不出域名
     * 就直连。转发组件缺失时实际动作一律 DROP_FAIL_CLOSED，
     * would-be 路由由调用方计数。
     */
    fun tunRoute(host: String): GatewayRoute {
        val h = host.lowercase()
        // IPv6 私网/链路本地/回环 bypass；公网 v6 一律 NODE。
        if (h == "::1" || h.startsWith("fe8") || h.startsWith("fe9") ||
            h.startsWith("fea") || h.startsWith("feb") ||
            h.startsWith("fc") || h.startsWith("fd")
        ) return GatewayRoute.BYPASS
        return GatewayB2RoutePolicy.decide(host)
    }

    /** 覆盖边界用户可见清单（设置页/诊断共用，不得宣称全局全覆盖）。 */
    fun coverageLines(): List<String> = listOf(
        "覆盖：其他 App/外部浏览器/DownloadManager 经 TUN 转发分流" +
            "（NODE 走节点、豆包/DIRECT 直连、REJECT 阻断）",
        "覆盖：本 App 内嵌 WebView 经本地代理走同一分流（防环）",
        "不覆盖：本 App 非 WebView 网络（HttpURLConnection/API 腿）" +
            "因防环排除本 uid 不进 TUN，也不经本地代理，如实明示",
        "形态一下不覆盖：打开链接/CustomTabs/下载/其他 App 直连" +
            "（诊断计数）；开 TUN 后被捕获转发",
        "DNS：fake-IP 应答使域名规则命中；DoH 绕过时公网 IP 一律 NODE",
        "冲突警告：系统 VPN 同时只能一个，开 TUN 会顶掉 Tailscale；" +
            "小米 12 作 7x24 Tailscale host 时请先确认再开",
        "实验预览：全局模式未经真机验收（授权/捕获/DNS/出口/切网" +
            "熄屏 NOT_RUN），TCP 重传为最小实现，不得视为已可用的" +
            "生产级全局代理",
    )

    fun tunAction(route: GatewayRoute): GatewayTunAction {
        if (!FORWARDER_AVAILABLE) return GatewayTunAction.DROP_FAIL_CLOSED
        return when (route) {
            GatewayRoute.BYPASS, GatewayRoute.DOUBAO_DIRECT,
            GatewayRoute.DIRECT -> GatewayTunAction.DIRECT_PROTECTED
            GatewayRoute.NODE -> GatewayTunAction.VIA_CORE_SOCKS
            GatewayRoute.REJECT -> GatewayTunAction.DROP_FAIL_CLOSED
        }
    }
}

/** 按来源区分的诊断计数（线程安全；假数据可单测，无密钥）。 */
class GatewaySourceCounters {
    data class SourceCount(
        val total: Long = 0,
        val viaGateway: Long = 0,
        val directNotCovered: Long = 0,
        val failClosedDropped: Long = 0,
        val localNoNetwork: Long = 0,
    )

    private val lock = Any()
    private val counts = mutableMapOf<GatewayTrafficSource, SourceCount>()

    fun record(source: GatewayTrafficSource, coverage: GatewayCoverage) {
        synchronized(lock) {
            val c = counts[source] ?: SourceCount()
            counts[source] = c.copy(
                total = c.total + 1,
                viaGateway = c.viaGateway + if (
                    coverage == GatewayCoverage.VIA_EMBEDDED_PROXY ||
                    coverage == GatewayCoverage.VIA_TUN
                ) 1 else 0,
                directNotCovered = c.directNotCovered +
                    if (coverage == GatewayCoverage.DIRECT_NOT_COVERED) 1 else 0,
                failClosedDropped = c.failClosedDropped +
                    if (coverage == GatewayCoverage.FAIL_CLOSED_DROPPED) 1 else 0,
                localNoNetwork = c.localNoNetwork +
                    if (coverage == GatewayCoverage.LOCAL_NO_NETWORK) 1 else 0,
            )
        }
    }

    fun snapshot(): Map<GatewayTrafficSource, SourceCount> =
        synchronized(lock) { counts.toMap() }

    fun lines(): List<String> = GatewayTrafficSource.values().map { source ->
        val c = snapshot()[source] ?: SourceCount()
        "来源 ${source.name}：总=${c.total} 走网关=${c.viaGateway} " +
            "未覆盖直连=${c.directNotCovered} failClosed丢弃=${c.failClosedDropped} " +
            "本地无网络=${c.localNoNetwork}"
    }
}

/** 全局诊断计数 + 表面打点入口（打开链接/下载等调用点用）。 */
object GatewayTrafficDiag {
    val counters = GatewaySourceCounters()

    /**
     * 记录一次表面流量并返回其覆盖判定。非 http(s)（content://
     * 本地附件等）不计网络面，返回 LOCAL_NO_NETWORK。
     */
    fun recordSurface(
        source: GatewayTrafficSource,
        url: String?,
        mode: GatewayMode = GatewayTunRuntime.mode,
    ): GatewayCoverage {
        val isNetwork = url != null &&
            (url.startsWith("http://") || url.startsWith("https://"))
        if (!isNetwork && source != GatewayTrafficSource.IMAGE) {
            return GatewayCoverage.LOCAL_NO_NETWORK
        }
        val coverage = GatewayTunPolicy.coverage(source, mode)
        counters.record(source, coverage)
        return coverage
    }
}

/** TUN IP 包头最小解析（纯逻辑可单测；只取分流/计数所需字段）。 */
object GatewayTunPacket {
    data class Parsed(
        val version: Int,
        val protocol: Int,
        val dstHost: String,
        val dstPort: Int?,
    )

    fun parse(bytes: ByteArray, length: Int): Parsed? {
        if (length < 1 || length > bytes.size) return null
        return when ((bytes[0].toInt() shr 4) and 0x0f) {
            4 -> parseV4(bytes, length)
            6 -> parseV6(bytes, length)
            else -> null
        }
    }

    private fun parseV4(bytes: ByteArray, length: Int): Parsed? {
        val ihl = (bytes[0].toInt() and 0x0f) * 4
        if (ihl < 20 || length < ihl) return null
        val protocol = bytes[9].toInt() and 0xff
        val dst = (16..19).joinToString(".") { (bytes[it].toInt() and 0xff).toString() }
        return Parsed(4, protocol, dst, dstPort(bytes, length, ihl, protocol))
    }

    private fun parseV6(bytes: ByteArray, length: Int): Parsed? {
        if (length < 40) return null
        val protocol = bytes[6].toInt() and 0xff
        val groups = (0 until 8).map { i ->
            val hi = bytes[24 + i * 2].toInt() and 0xff
            val lo = bytes[25 + i * 2].toInt() and 0xff
            Integer.toHexString((hi shl 8) or lo)
        }
        // 不做 :: 压缩：诊断/分流只需稳定字面量，IPv6 公网一律 NODE。
        return Parsed(6, protocol, groups.joinToString(":"), dstPort(bytes, length, 40, protocol))
    }

    private fun dstPort(bytes: ByteArray, length: Int, offset: Int, protocol: Int): Int? {
        if (protocol != 6 && protocol != 17) return null // 仅 TCP/UDP 有端口
        if (length < offset + 4) return null
        val hi = bytes[offset + 2].toInt() and 0xff
        val lo = bytes[offset + 3].toInt() and 0xff
        return (hi shl 8) or lo
    }
}

/**
 * TUN 运行时状态（进程内单例）：模式/状态/计数/持久化期望开关。
 * 服务启停经 Intent 到 [GatewayTunService]；授权流程由设置页
 * ActivityResult 驱动，本对象只产出 prepare Intent 与回填结果。
 */
object GatewayTunRuntime {
    private const val PREFS = "gateway_tun"
    private const val KEY_DESIRED = "tun_desired"

    @Volatile var mode: GatewayMode = GatewayMode.OFF
        private set
    @Volatile var state: GatewayTunState = GatewayTunState.STOPPED
        private set
    @Volatile var lastError: String? = null
        private set
    val packetCount = AtomicLong(0)
    val droppedCount = AtomicLong(0)
    val wouldBypassCount = AtomicLong(0)
    val wouldDoubaoDirectCount = AtomicLong(0)
    val wouldNodeCount = AtomicLong(0)
    val permissionDeniedCount = AtomicLong(0)
    @Volatile var forwarder: GatewayTunForwarder? = null

    /** 与形态一同步：网关开关开=APP_EMBEDDED（TUN 运行中不覆盖）。 */
    @Synchronized
    fun syncEmbedded(enabled: Boolean) {
        if (mode == GatewayMode.TUN_GLOBAL) return
        mode = if (enabled) GatewayMode.APP_EMBEDDED else GatewayMode.OFF
        if (!enabled) state = GatewayTunState.STOPPED
    }

    fun isDesired(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getBoolean(KEY_DESIRED, false)

    private fun setDesired(context: Context, desired: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_DESIRED, desired).apply()
    }

    /** 形态一是否就绪到可进 TUN（开关+代理在听+覆盖已设+内核 Ready）。 */
    fun gatewayReady(): Boolean {
        val diag = GatewayB2Runtime.diagnostics()
        return diag.enabled && diag.proxyPort != null &&
            diag.proxyApplied && diag.nodeConfigured && diag.coreReady
    }

    /**
     * 请求开启 TUN。返回需要 UI 启动的授权 Intent（null=已授权且
     * 已按决策处理）；决策拒绝时返回 null 并把原因记 lastError，
     * UI 读 [state]/[lastError] 明示。
     */
    @Synchronized
    fun requestStart(context: Context): Intent? {
        syncEmbedded(GatewayB2Runtime.isEnabled())
        val prepareIntent = VpnService.prepare(context)
        val decision = GatewayTunPolicy.decideSwitch(
            from = if (mode == GatewayMode.TUN_GLOBAL) {
                GatewayMode.TUN_GLOBAL
            } else {
                GatewayMode.APP_EMBEDDED
            },
            to = GatewayMode.TUN_GLOBAL,
            permissionGranted = prepareIntent == null,
            gatewayReady = gatewayReady(),
        )
        applyDecision(context, decision)
        return if (decision.effects.contains(GatewayTunEffect.REQUEST_VPN_PERMISSION)) {
            prepareIntent
        } else {
            null
        }
    }

    /** 设置页 ActivityResult 回填授权结果。 */
    @Synchronized
    fun onPermissionResult(context: Context, granted: Boolean) {
        if (!granted) permissionDeniedCount.incrementAndGet()
        val decision = GatewayTunPolicy.onPermissionResult(granted, gatewayReady())
        applyDecision(context, decision)
    }

    /** 关闭 TUN 回形态一（网关仍开）或全关时停服务。 */
    @Synchronized
    fun stop(context: Context, returnToEmbedded: Boolean) {
        setDesired(context, false)
        val decision = GatewayTunPolicy.decideSwitch(
            from = GatewayMode.TUN_GLOBAL,
            to = if (returnToEmbedded) GatewayMode.APP_EMBEDDED else GatewayMode.OFF,
            permissionGranted = true,
            gatewayReady = gatewayReady(),
        )
        // decideSwitch 的 STOP_EMBEDDED 由调用方（GatewayB2Runtime）负责，
        // 这里只停 VPN 服务，避免循环调用。
        val wasTun = mode == GatewayMode.TUN_GLOBAL ||
            state == GatewayTunState.RUNNING ||
            state == GatewayTunState.STARTING
        mode = decision.nextMode
        state = GatewayTunState.STOPPED
        if (wasTun) context.startService(
            Intent(context, GatewayTunService::class.java)
                .setAction(GatewayTunService.ACTION_STOP),
        )
        GatewayB2Runtime.logTunEvent(
            if (returnToEmbedded) "TUN 已关：回形态一（内嵌代理）"
            else "TUN 已关：网关全关",
        )
    }

    private fun applyDecision(
        context: Context,
        decision: GatewayTunPolicy.SwitchDecision,
    ) {
        mode = decision.nextMode
        state = decision.nextState
        lastError = decision.reason
        if (decision.effects.contains(GatewayTunEffect.SHOW_FORWARDER_GAP_WARNING)) {
            GatewayB2Runtime.logTunEvent(
                "TUN 警告：转发组件（tun2socks）缺失，TUN 流量 fail-closed " +
                    "丢弃计数，不直连泄漏、不声称已转发",
            )
        }
        if (decision.effects.contains(GatewayTunEffect.START_VPN_SERVICE)) {
            setDesired(context, true)
            context.startService(
                Intent(context, GatewayTunService::class.java)
                    .setAction(GatewayTunService.ACTION_START),
            )
        }
        decision.reason?.let { GatewayB2Runtime.logTunEvent(it) }
    }

    // ---- 服务回调（GatewayTunService 调用） ----

    @Synchronized
    fun onServiceEstablished() {
        mode = GatewayMode.TUN_GLOBAL
        state = GatewayTunState.RUNNING
        lastError = if (GatewayTunPolicy.FORWARDER_AVAILABLE) null else {
            "TUN 已建立但转发器缺失：流量 fail-closed 丢弃"
        }
        GatewayB2Runtime.logTunEvent("TUN 已建立（VpnService establish 成功，真机 NOT_RUN）")
    }

    @Synchronized
    fun onServiceFailed(context: Context, reason: String) {
        setDesired(context, false)
        val decision = GatewayTunPolicy.onEstablishFailed(reason)
        mode = decision.nextMode
        state = decision.nextState
        lastError = decision.reason
        decision.reason?.let { GatewayB2Runtime.logTunEvent(it) }
    }

    @Synchronized
    fun onServiceRevoked(context: Context) {
        setDesired(context, false)
        val decision = GatewayTunPolicy.onRevoked()
        mode = decision.nextMode
        state = decision.nextState
        lastError = decision.reason
        decision.reason?.let { GatewayB2Runtime.logTunEvent(it) }
    }

    /** 读包线程打点：would-be 路由计数 + fail-closed 丢弃计数。 */
    fun onPacket(parsed: GatewayTunPacket.Parsed?) {
        packetCount.incrementAndGet()
        val route = parsed?.let { GatewayTunPolicy.tunRoute(it.dstHost) }
            ?: GatewayRoute.REJECT
        when (route) {
            GatewayRoute.BYPASS -> wouldBypassCount.incrementAndGet()
            GatewayRoute.DOUBAO_DIRECT -> wouldDoubaoDirectCount.incrementAndGet()
            GatewayRoute.NODE -> wouldNodeCount.incrementAndGet()
            GatewayRoute.DIRECT -> wouldBypassCount.incrementAndGet()
            GatewayRoute.REJECT -> droppedCount.incrementAndGet()
        }
        GatewayTrafficDiag.counters.record(
            GatewayTrafficSource.TUN_GLOBAL,
            if (route == GatewayRoute.REJECT) {
                GatewayCoverage.FAIL_CLOSED_DROPPED
            } else {
                GatewayCoverage.VIA_TUN
            },
        )
    }

    fun diagnosticsLines(): List<String> = listOf(
        "模式：$mode（OFF/APP内嵌/TUN全局互斥）；TUN 状态：$state",
        "转发器：${if (GatewayTunPolicy.FORWARDER_AVAILABLE) {
            "用户态已集成（TCP/UDP+fake-IP，真机 NOT_RUN）"
        } else {
            "缺失：TUN 流量 fail-closed 丢弃，不直连"
        }}",
        "TUN 包：总=${packetCount.get()} 丢弃=${droppedCount.get()} " +
            "would-be bypass=${wouldBypassCount.get()} " +
            "豆包直连=${wouldDoubaoDirectCount.get()} 节点=${wouldNodeCount.get()}",
        "VPN 授权拒绝次数：${permissionDeniedCount.get()}",
        "TUN 最近错误：${lastError ?: "-"}",
    ) + (forwarder?.diagnosticsLines() ?: emptyList()) +
        GatewayTunPolicy.coverageLines() +
        GatewayTrafficDiag.counters.lines()
}

/**
 * TUN 全局 VpnService。建立 TUN（v4+v6 全路由防 v6 泄漏）、
 * self-exclusion 防环、读包解析计数后 fail-closed 丢弃（转发
 * 组件缺失，见文件头）。[protectSocket] 为将来转发器出站预留：
 * 本进程 socket 出站前必须 protect 防环；shoes 子进程无法
 * protect，故靠 self-exclusion 排除整个 uid。
 */
class GatewayTunService : VpnService() {
    companion object {
        const val ACTION_START = "wherevercode.agent.gateway.TUN_START"
        const val ACTION_STOP = "wherevercode.agent.gateway.TUN_STOP"
        private const val NOTIFICATION_ID = 3701
        private const val CHANNEL_ID = "gateway-tun"
    }

    private val running = AtomicBoolean(false)
    @Volatile private var tunFd: ParcelFileDescriptor? = null
    private var readerThread: Thread? = null
    @Volatile private var forwarder: GatewayTunForwarder? = null

    /** 出站 socket 防环（转发器接入时每条出站连接必须调用）。 */
    fun protectSocket(socket: Socket): Boolean = protect(socket)

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopTun()
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_START, null -> {
                // null = 系统重启（always-on VPN 等）：只在用户期望开
                // 且形态一就绪时恢复，否则停自身，不擅自建 TUN。
                if (intent == null &&
                    !(GatewayTunRuntime.isDesired(this) &&
                        GatewayTunRuntime.gatewayReady())
                ) {
                    stopSelf()
                    return START_NOT_STICKY
                }
                startTun()
                return START_STICKY
            }
            else -> return START_NOT_STICKY
        }
    }

    private fun startTun() {
        if (running.get()) return
        if (!GatewayTunRuntime.gatewayReady()) {
            GatewayTunRuntime.onServiceFailed(
                this, "形态一未就绪（节点/内核/代理），拒绝建立无上游 TUN",
            )
            stopSelf()
            return
        }
        startForegroundNotification()
        val fd = try {
            Builder()
                .setSession("WhereverCode 网关 TUN")
                .setMtu(1400)
                .addAddress("172.19.0.1", 30)
                .addRoute("0.0.0.0", 0)
                .addAddress("fd00:7763::1", 128)
                .addRoute("::", 0)
                .addDnsServer("172.19.0.2")
                // 防环：排除本 uid（含 shoes 内核子进程，无法 protect）。
                .addDisallowedApplication(packageName)
                .setBlocking(true)
                .establish()
        } catch (e: Exception) {
            GatewayTunRuntime.onServiceFailed(this, "Builder/establish 异常：${e.message}")
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return
        }
        if (fd == null) {
            GatewayTunRuntime.onServiceFailed(
                this, "establish() 返回 null（授权被撤销或系统拒绝）",
            )
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return
        }
        tunFd = fd
        running.set(true)
        GatewayTunRuntime.onServiceEstablished()
        readerThread = Thread({ readLoop(fd) }, "gateway-tun-reader")
            .apply { isDaemon = true; start() }
    }

    /**
     * 读包循环：包交用户态转发器终止/分流/出站，回包写 TUN。
     * NODE 经内核 SOCKS5、直连先 protect 防环、REJECT RST；
     * 拨号失败 fail-closed 不改直连。
     */
    private fun readLoop(fd: ParcelFileDescriptor) {
        val input = FileInputStream(fd.fileDescriptor)
        val output = FileOutputStream(fd.fileDescriptor)
        val fwd = GatewayTunForwarder(
            writePacket = { packet -> output.write(packet); output.flush() },
            dialTcp = GatewayTunDialers.tcp(
                corePortProvider = { GatewayB2Runtime.coreSocksPort() },
                protect = { socket -> protect(socket) },
            ),
            dialUdp = GatewayTunDialers.udp(
                corePortProvider = { GatewayB2Runtime.coreSocksPort() },
                protectDatagram = { socket -> protect(socket) },
            ),
        )
        forwarder = fwd
        GatewayTunRuntime.forwarder = fwd
        val buffer = ByteArray(32_767)
        try {
            while (running.get()) {
                val length = input.read(buffer)
                if (length <= 0) break
                GatewayTunRuntime.onPacket(
                    GatewayTunPacket.parse(buffer, length),
                )
                fwd.handle(buffer, length)
            }
        } catch (_: Exception) {
            // fd 关闭（stop/revoke）即退出；状态由 stopTun/onRevoke 记。
        } finally {
            runCatching { fwd.close() }
            if (GatewayTunRuntime.forwarder === fwd) {
                GatewayTunRuntime.forwarder = null
            }
        }
    }

    private fun stopTun() {
        running.set(false)
        runCatching { forwarder?.close() }
        forwarder = null
        runCatching { tunFd?.close() }
        tunFd = null
        readerThread = null
        runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
    }

    override fun onRevoke() {
        stopTun()
        GatewayTunRuntime.onServiceRevoked(this)
        stopSelf()
        super.onRevoke()
    }

    override fun onDestroy() {
        stopTun()
        super.onDestroy()
    }

    private fun startForegroundNotification() {
        val manager = getSystemService(NotificationManager::class.java)
        if (manager != null &&
            manager.getNotificationChannel(CHANNEL_ID) == null
        ) {
            manager.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_ID, "网关 TUN 全局",
                    NotificationManager.IMPORTANCE_LOW,
                ),
            )
        }
        val notification = Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(applicationInfo.icon)
            .setContentTitle("网关 TUN 全局已开启")
            .setContentText(
                if (GatewayTunPolicy.FORWARDER_AVAILABLE) {
                    "其他 App 流量经网关分流"
                } else {
                    "转发器缺失：TUN 流量 fail-closed 阻断中（不直连）"
                },
            )
            .setOngoing(true)
            .build()
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(
                NOTIFICATION_ID, notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE,
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }
}