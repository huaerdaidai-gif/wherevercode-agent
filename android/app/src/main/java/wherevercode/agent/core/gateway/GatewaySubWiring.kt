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
) {
    /**
     * 导入/更新订阅。成功返回 null；失败返回错误文案且旧节点
     * 保留（Updater Failed 状态只记 lastError 落盘）。
     * [url] 为空时用已存 URL；两者皆空明说无链接。
     */
    fun importSubscription(url: String): String? {
        val existing = loadState()
        val target = url.trim().ifBlank { existing?.url.orEmpty() }
        if (target.isBlank()) return "尚无订阅链接，未拉取"
        val base = existing?.copy(url = target)
            ?: GatewaySubscriptionState(url = target)
        return when (val result = GatewaySubscriptionUpdater(fetch, clock).update(base)) {
            is GatewaySubscriptionUpdater.Result.Updated -> {
                saveState(result.state)
                refreshCoordinator()
                log(
                    "订阅已导入 ${result.state.nodes.size} 个节点" +
                        if (result.parseErrors.isEmpty()) "" else
                            "，${result.parseErrors.size} 条解析失败已跳过",
                )
                null
            }
            is GatewaySubscriptionUpdater.Result.Failed -> {
                // 保留旧节点与 updatedAt，只把错误记入状态供 UI 显示。
                saveState(result.state)
                result.state.lastError ?: "订阅更新失败，保留旧节点"
            }
        }
    }

    /** 订阅节点展示项（不含密钥/凭据字段）。 */
    fun nodeEntries(): List<GatewayUiNodeEntry> =
        loadState()?.nodes.orEmpty().map { entry ->
            GatewayUiNodeEntry(
                id = entry.id,
                name = entry.name,
                typeLabel = entry.config.type.name,
                server = entry.config.server,
                port = entry.config.port,
                latencyMs = null,
                source = "订阅",
            )
        }

    /**
     * 手动选择订阅节点：偏好落 A 状态并刷新协调器（手动优先，
     * 故障切换保留偏好）。节点不存在返回错误文案。
     */
    fun selectManual(id: String): String? {
        val state = loadState() ?: return "尚无订阅节点"
        if (state.nodes.none { it.id == id }) return "手动选择的节点不存在"
        saveState(state.copy(manualId = id, currentId = id))
        refreshCoordinator()
        return null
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

    /** TUN 开关委托 C 宿主；错误文案原样透出供 D 页回滚。 */
    fun applyTun(on: Boolean): String? =
        runCatching { if (on) tunStart() else tunStop() }
            .getOrElse { it.message ?: "TUN 宿主异常" }
}

/** 生产注册：Activity onCreate 调用（TUN 授权须 Activity 拉起）。 */
object GatewaySubWiring {
    private val importExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "gateway-sub-import").apply { isDaemon = true }
    }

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
        GatewaySubIntegration.tunApplier = { on -> core.applyTun(on) }
        // 手动选择入口供 D 页节点点击同步 A 状态。
        manualSelector = { id -> core.selectManual(id) }
        manualClearer = { core.clearManual() }
    }

    @Volatile var manualSelector: ((String) -> String?)? = null
        private set
    @Volatile var manualClearer: (() -> String?)? = null
        private set
}
