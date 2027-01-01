// WhereverCode Agent — Android
//
// 网关整合接线（2026-12-25）：把 D 页 GatewaySubIntegration
// 三个钩子接到 A（订阅拉取/节点列表/手动选择）与 C（TUN
// 宿主）。订阅 URL 与节点凭据只经加密存储，不进日志/展示项；
// 失败返回真实错误文案并保留旧节点，绝不伪造成功、不直连兜底。
// 真机/真实订阅 NOT_RUN。

package wherevercode.agent.core.gateway

import android.content.Context
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import wherevercode.agent.rustcore.RustGatewaySubscription

/**
 * 可注入的接线核心（生产与单测共用）：订阅导入
 * fetch→parse（Updater 内）→save→coordinator refresh；
 * 节点展示项不含密钥；TUN 开关委托宿主并透出错误。
 */
class GatewaySubWiringCore(
    private val loadState: () -> GatewaySubscriptionState?,
    private val saveState: (GatewaySubscriptionState) -> Unit,
    private val fetch: (String) -> String,
    private val refreshCoordinator: () -> Unit = {},
    private val tunStart: () -> String? = { "TUN 宿主未接线" },
    private val tunStop: () -> String? = { null },
    private val log: (String) -> Unit = {},
    private val clock: () -> Long = System::currentTimeMillis,
    private val latencies: () -> List<GatewayNodeLatency> = { emptyList() },
) {
    /**
     * 导入/更新订阅。成功返回 null；失败返回错误文案且旧节点
     * 保留（Updater Failed 状态只记 lastError 落盘）。
     * [url] 为空时用已存 URL；两者皆空明说无链接。
     */
    fun importSubscription(
        url: String,
        intervalHours: Int? = null,
    ): String? {
        val existing = loadState()
        val target = url.trim().ifBlank { existing?.url.orEmpty() }
        if (target.isBlank()) return "尚无订阅链接，未拉取"
        // UI 间隔同步进 A 状态（合法值才写），两处 isDue 口径一致。
        val interval = intervalHours?.takeIf { it == 0 || it in 1..720 }
        val base = existing?.copy(
            url = target,
            intervalHours = interval ?: existing.intervalHours,
        ) ?: GatewaySubscriptionState(
            url = target,
            intervalHours = interval ?: 24,
        )
        return when (val result = GatewaySubscriptionUpdater(fetch, clock).update(base)) {
            is GatewaySubscriptionUpdater.Result.Updated -> {
                try {
                    saveState(result.state)
                } catch (e: Exception) {
                    return "订阅导入保存失败，保留旧节点：${e.message ?: "存储异常"}"
                }
                try {
                    refreshCoordinator()
                } catch (e: Exception) {
                    return "订阅已导入但协调器刷新失败：${e.message ?: "异常"}"
                }
                log(
                    "订阅已导入 ${result.state.nodes.size} 个节点" +
                        if (result.parseErrors.isEmpty()) "" else
                            "，${result.parseErrors.size} 条解析失败已跳过",
                )
                null
            }
            is GatewaySubscriptionUpdater.Result.Failed -> {
                // 保留旧节点与 updatedAt，只把错误记入状态供 UI 显示。
                runCatching { saveState(result.state) }
                result.state.lastError ?: "订阅更新失败，保留旧节点"
            }
        }
    }

    /**
     * 订阅自动更新触发（设置页打开/register 时调用）：UI 设置
     * autoUpdate 开且到期才拉取；成功回写 lastUpdatedAtMs 并
     * 清错误，失败保留旧节点、回写 lastError 且不推进
     * lastUpdatedAtMs。未到期/关自动更新返回 false 不拉取；
     * 返回 true 表示已实际触发一次拉取。同步阻塞，调用方
     * 须在后台线程执行。
     */
    fun autoUpdateIfDue(
        settings: GatewaySubscriptionSettings,
        nowMs: Long = clock(),
        saveSettings: (GatewaySubscriptionSettings) -> Unit = {},
    ): Boolean {
        if (!settings.isDue(nowMs)) return false
        log("订阅已到期，自动更新中（失败保留旧节点）")
        val error = importSubscription(settings.url, settings.intervalHours)
        if (error == null) {
            saveSettings(
                settings.copy(lastUpdatedAtMs = nowMs, lastError = null),
            )
        } else {
            saveSettings(settings.copy(lastError = error))
        }
        return true
    }

    /** 订阅节点展示项（不含密钥/凭据字段）。 */
    fun nodeEntries(): List<GatewayUiNodeEntry> {
        val measured = GatewayLatency.validById(
            runCatching { latencies() }.getOrDefault(emptyList()),
        )
        val nodes = loadState()?.nodes.orEmpty()
        val ranked = RustGatewaySubscription.selection(nodes,
            measured.values.toList(), emptyMap(), null, null, false)?.rankedIds
        val ordered = if (ranked == null) nodes else ranked.mapNotNull { id -> nodes.firstOrNull { it.id == id } }
        return ordered.map { entry ->
            GatewayUiNodeEntry(
                id = entry.id,
                name = entry.name,
                typeLabel = entry.config.type.name,
                server = entry.config.server,
                port = entry.config.port,
                latencyMs = measured[entry.id]?.latencyMs
                    ?.coerceAtMost(Int.MAX_VALUE.toLong())?.toInt(),
                source = "订阅",
            )
        }
    }

    /**
     * 手动选择订阅节点：偏好落 A 状态并刷新协调器（手动优先，
     * 故障切换保留偏好）。节点不存在返回错误文案。
     */
    fun selectManual(id: String): String? {
        val state = loadState() ?: return "尚无订阅节点"
        val known = RustGatewaySubscription.selection(state.nodes, emptyList(), emptyMap(), id, id, false)
            ?.rankedIds?.contains(id) ?: state.nodes.any { it.id == id }
        if (!known) return "手动选择的节点不存在"
        try {
            saveState(state.copy(manualId = id, currentId = id))
        } catch (e: Exception) {
            return "手动选择保存失败：${e.message ?: "存储异常"}"
        }
        return runCatching { refreshCoordinator(); null }
            .getOrElse { "手动选择已保存但刷新失败：${it.message ?: "异常"}" }
    }

    /** 回自动选择：清手动偏好，当前节点保留待测速/failover 裁定。 */
    fun clearManual(): String? {
        val state = loadState() ?: return null
        if (state.manualId != null) {
            saveState(state.copy(manualId = null))
            refreshCoordinator()
        }
        return null
    }

    /**
     * TUN 开关委托 C 宿主；开启失败时尽力停宿主回滚半开状态，
     * 错误文案原样透出供 D 页回滚设置。关闭失败不擅自重开。
     */
    fun applyTun(on: Boolean): String? {
        val error = runCatching { if (on) tunStart() else tunStop() }
            .getOrElse { it.message ?: "TUN 宿主异常" }
        if (on && error != null) {
            val rollbackError = runCatching { tunStop() }
                .getOrElse { it.message ?: "TUN 回滚异常" }
            if (rollbackError != null) {
                return "$error；回滚停 TUN 亦失败：$rollbackError"
            }
        }
        return error
    }
}

/** 生产注册：Activity onCreate 调用（TUN 授权须 Activity 拉起）。 */
object GatewaySubWiring {
    private val importExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "gateway-sub-import").apply { isDaemon = true }
    }
    /** 自动更新防重入：并发 register/页面重建只跑一轮。 */
    private val autoUpdateRunning = AtomicBoolean(false)
    /** 上次自动更新尝试时刻：失败后 1 小时内不因重开页面重试。 */
    private val lastAutoAttemptMs = AtomicLong(0L)
    private const val AUTO_RETRY_FLOOR_MS = 3_600_000L

    /**
     * [tunStart]/[tunStop] 由设置页 Activity 提供（内部走
     * GatewayTunRuntime.requestStart/stop + VpnService.prepare
     * 授权 launcher）；返回错误文案或 null（授权等待中也返回
     * null，授权结果由 Activity 回填同步 tunEnabled 设置）。
     */
    fun register(
        context: Context,
        tunStart: () -> String?,
        tunStop: () -> String?,
    ) {
        val app = context.applicationContext
        val core = GatewaySubWiringCore(
            loadState = { GatewaySubscriptionStore.load(app) },
            saveState = { GatewaySubscriptionStore.save(app, it) },
            fetch = { GatewaySubscriptionFetcher.fetch(it) },
            refreshCoordinator = { GatewayB2Runtime.refreshSubscriptionNodes() },
            tunStart = tunStart,
            tunStop = tunStop,
            log = { GatewayB2Runtime.logTunEvent(it) },
            latencies = { GatewayB2Runtime.nodeLatencies() },
        )
        // D 页钩子为同步签名：fetch 在后台线程跑，调用方等待
        // 结果（网络不走主线程；超时明说失败保留旧节点）。
        GatewaySubIntegration.subscriptionImporter = { url ->
            runCatching {
                importExecutor.submit<String?> { core.importSubscription(url) }
                    .get(90, TimeUnit.SECONDS)
            }.getOrElse { e ->
                "订阅导入失败，保留旧节点：${e.cause?.message ?: e.message ?: "超时"}"
            }
        }
        GatewaySubIntegration.nodeEntriesProvider = { core.nodeEntries() }
        // 订阅自动更新触发点：设置页打开（register）时检查 UI
        // 设置到期，后台拉取；成功/失败回写 UI 设置的
        // lastUpdatedAtMs/lastError（与 A 状态同口径）。
        maybeAutoUpdate(app, core)
        GatewaySubIntegration.tunApplier = { on -> core.applyTun(on) }
        // 手动选择入口供 D 页节点点击同步 A 状态。
        manualSelector = { id -> core.selectManual(id) }
        manualClearer = { core.clearManual() }
    }

    private fun maybeAutoUpdate(
        app: Context,
        core: GatewaySubWiringCore,
    ) {
        val settings = GatewaySubUiStore.load(app).subscription
        val nowMs = System.currentTimeMillis()
        if (!settings.isDue(nowMs)) return
        val lastAttempt = lastAutoAttemptMs.get()
        if (lastAttempt > 0 &&
            nowMs - lastAttempt < AUTO_RETRY_FLOOR_MS
        ) {
            return
        }
        if (!autoUpdateRunning.compareAndSet(false, true)) return
        lastAutoAttemptMs.set(nowMs)
        importExecutor.execute {
            try {
                core.autoUpdateIfDue(settings, nowMs) { updated ->
                    val ui = GatewaySubUiStore.load(app)
                    // 用户已改订阅链接/关自动更新时不回写旧设置。
                    if (ui.subscription.url == settings.url) {
                        GatewaySubUiStore.save(
                            app, ui.copy(subscription = updated),
                        )
                    }
                }
            } finally {
                autoUpdateRunning.set(false)
            }
        }
    }

    @Volatile var manualSelector: ((String) -> String?)? = null
        private set
    @Volatile var manualClearer: (() -> String?)? = null
        private set
}
