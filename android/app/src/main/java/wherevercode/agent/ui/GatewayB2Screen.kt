// WhereverCode Agent — Android
//
// 网关设置页（B2 手填节点 + 一包 D UI 整合/诊断，2026-12-24）：
// 分区页签（总览/订阅/节点/规则/TUN/诊断）一次只显一个分区，
// 不堆长滚动。保存自动重启内核生效、空密码/空订阅链接保留已存值、
// 诊断透出内核真实错误（分类+脱敏原文）与命中规则、切换留痕。
// 订阅拉取（A）/规则引擎（B）/TUN 宿主（C）经 GatewaySubWiring
// 整合接线；失败如实透出，不伪造成功。密钥字段不回显原文。

package wherevercode.agent.ui

import android.app.Activity
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import wherevercode.agent.core.gateway.GatewayB2Runtime
import wherevercode.agent.core.gateway.GatewayB2Store
import wherevercode.agent.core.gateway.GatewayLocalProxy
import wherevercode.agent.core.gateway.GatewayMode
import wherevercode.agent.core.gateway.GatewayRuleSettings
import wherevercode.agent.core.gateway.GatewayRules
import wherevercode.agent.core.gateway.GatewayTunPolicy
import wherevercode.agent.core.gateway.GatewayTunRuntime
import wherevercode.agent.core.gateway.GatewayTunState
import wherevercode.agent.core.gateway.GatewayCoreError
import wherevercode.agent.core.gateway.GatewayUiCustomRules
import wherevercode.agent.core.gateway.GatewayNodeConfig
import wherevercode.agent.core.gateway.GatewayUiNodeEntry
import wherevercode.agent.core.gateway.GatewayNodeSelection
import wherevercode.agent.core.gateway.GatewayNodeType
import wherevercode.agent.core.gateway.GatewayRouteExplain
import wherevercode.agent.core.gateway.GatewaySaveMerge
import wherevercode.agent.core.gateway.GatewaySavePlan
import wherevercode.agent.core.gateway.GatewaySelectionMode
import wherevercode.agent.core.gateway.GatewaySubIntegration
import wherevercode.agent.core.gateway.GatewaySubUiState
import wherevercode.agent.core.gateway.GatewaySubUiStore
import wherevercode.agent.core.gateway.GatewaySubWiring
import wherevercode.agent.core.gateway.GatewaySwitchHistory
import wherevercode.agent.core.gateway.GatewayTunToggle
import wherevercode.agent.core.gateway.GatewayUiSwitchRecord
import wherevercode.agent.core.gateway.GatewayUiCopy
import wherevercode.agent.core.gateway.GatewayUiSection

class GatewayB2Activity : ComponentActivity() {
    // 一包 C：VPN 授权 ActivityResult（无 activity-compose 依赖，
    // launcher 注册在 Activity，状态经 mutableState 传入 Compose）。
    private val tunUiState = mutableStateOf("")
    private val vpnPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) { result ->
        val granted = result.resultCode == Activity.RESULT_OK
        GatewayTunRuntime.onPermissionResult(this, granted)
        // 授权结果同步 D 设置：拒绝回滚为关，不冒充已开。
        val ui = GatewaySubUiStore.load(this)
        GatewaySubUiStore.save(
            this,
            ui.copy(
                tunEnabled = granted &&
                    GatewayTunRuntime.mode == GatewayMode.TUN_GLOBAL,
            ),
        )
        tunUiState.value = if (granted) {
            "VPN 授权已通过：TUN 启动中（覆盖边界见下）"
        } else {
            "VPN 授权被拒绝：TUN 未开启，保持形态一（内嵌 WebView 仍走网关，" +
                "打开链接/下载/其他 App 不被覆盖）"
        }
    }

    /** TUN 开关打开：先决策（就绪/授权），需授权时拉系统授权页。 */
    fun requestTunStart() {
        val prepareIntent = GatewayTunRuntime.requestStart(this)
        if (prepareIntent != null) {
            tunUiState.value = "等待系统 VPN 授权…授权前保持形态一"
            vpnPermissionLauncher.launch(prepareIntent)
        } else {
            tunUiState.value = GatewayTunRuntime.lastError
                ?: "TUN 启动中：${GatewayTunRuntime.state}"
        }
    }

    fun requestTunStop() {
        GatewayTunRuntime.stop(this, returnToEmbedded = true)
        tunUiState.value = "TUN 已关：回形态一（内嵌 WebView 经本地代理走网关）"
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // 整合接线（A 订阅/C TUN）注册后 D 页钩子才有真实动作。
        // TUN 开：走 requestTunStart（VpnService.prepare 授权
        // launcher 并入本页）；授权等待中返回 null，授权结果在
        // launcher 回调同步 tunEnabled 设置（拒绝回滚为关）。
        GatewaySubWiring.register(
            this,
            tunStart = {
                requestTunStart()
                when (GatewayTunRuntime.state) {
                    GatewayTunState.AWAITING_PERMISSION,
                    GatewayTunState.STARTING,
                    GatewayTunState.RUNNING -> null
                    else -> GatewayTunRuntime.lastError ?: "TUN 未能开启"
                }
            },
            tunStop = {
                requestTunStop()
                null
            },
        )
        val composeView = ComposeView(this)
        composeView.setContent {
            MaterialTheme {
                GatewayB2Screen(
                    tunStatus = tunUiState.value,
                    onTunStart = { requestTunStart() },
                    onTunStop = { requestTunStop() },
                )
            }
        }
        setContentView(composeView)
    }
}

@Composable
fun GatewayB2Screen(
    modifier: Modifier = Modifier,
    tunStatus: String = "",
    onTunStart: () -> Unit = {},
    onTunStop: () -> Unit = {},
) {
    val context = LocalContext.current
    var section by remember { mutableStateOf(GatewayUiSection.OVERVIEW) }
    var enabled by remember { mutableStateOf(GatewayB2Store.isEnabled(context)) }
    var status by remember { mutableStateOf("") }
    var diag by remember { mutableStateOf(GatewayB2Runtime.diagnostics().lines()) }
    var uiState by remember { mutableStateOf(GatewaySubUiStore.load(context)) }
    var existing by remember { mutableStateOf(GatewayB2Store.loadNode(context)) }

    // 手填节点表单（密钥不回显；留空保存保留已存密钥）
    var server by remember { mutableStateOf(existing?.server ?: "") }
    var port by remember { mutableStateOf(existing?.port?.toString() ?: "") }
    var uuid by remember { mutableStateOf("") }
    var pubKey by remember { mutableStateOf("") }
    var shortId by remember { mutableStateOf("") }
    var sni by remember { mutableStateOf(existing?.sni ?: "") }
    var nodeType by remember {
        mutableStateOf(existing?.type ?: GatewayNodeType.ANYTLS)
    }
    var nodePassword by remember { mutableStateOf("") }
    var skipCertVerify by remember {
        mutableStateOf(existing?.let { !it.tlsVerify } ?: false)
    }

    // 订阅表单（链接不回显；留空保留已存链接）
    var subUrl by remember { mutableStateOf("") }
    var subInterval by remember {
        mutableStateOf(uiState.subscription.intervalHours.toString())
    }
    // 规则编辑（粘贴导入同一文本框）
    var rulesText by remember { mutableStateOf(uiState.customRulesText) }
    var rulesFeedback by remember { mutableStateOf("") }
    // 诊断命中试算
    var probeHost by remember { mutableStateOf("") }
    var probeResult by remember { mutableStateOf("") }

    fun refreshDiag() {
        diag = GatewayB2Runtime.diagnostics().lines() +
            GatewayTunRuntime.diagnosticsLines()
    }

    // 规则接线（B）：开关/自定义规则经 updateRuleSettings 落盘，
    // 代理每次连接读 store 生效，不重启；报错行不导入并明说。
    fun saveRulesNow(
        cn: Boolean = uiState.ruleToggles.cnDirect,
        foreign: Boolean = uiState.ruleToggles.foreignNode,
        ad: Boolean = uiState.ruleToggles.adBlock,
        text: String = rulesText,
    ): String {
        val parsed = GatewayRules.parseImport(text)
        GatewayB2Runtime.updateRuleSettings(
            context,
            GatewayRuleSettings(cn, foreign, ad, parsed.rules),
        )
        return "规则已保存生效：国内直连=${if (cn) "开" else "关"} " +
            "国外节点=${if (foreign) "开" else "关"} " +
            "广告拦截=${if (ad) "开" else "关"} 自定义 ${parsed.rules.size} 条" +
            if (parsed.errors.isEmpty()) "" else
                "，${parsed.errors.size} 条报错未导入：${parsed.errors.joinToString("；")}"
    }

    fun persist(next: GatewaySubUiState) {
        uiState = next
        GatewaySubUiStore.save(context, next)
    }

    fun recordSwitch(from: String, to: String, reason: String) {
        persist(
            uiState.copy(
                switchHistory = GatewaySwitchHistory.append(
                    uiState.switchHistory,
                    GatewayUiSwitchRecord(System.currentTimeMillis(), from, to, reason),
                ),
            ),
        )
    }

    fun nodeEntries(): List<GatewayUiNodeEntry> {
        val manual = existing?.let {
            GatewayUiNodeEntry(
                id = "manual",
                name = "手填节点",
                typeLabel = it.type.name,
                server = it.server,
                port = it.port,
                latencyMs = null,
                source = "手动",
            )
        }
        val fromSubscription =
            GatewaySubIntegration.nodeEntriesProvider?.invoke().orEmpty()
        return GatewayNodeSelection.sortedByLatency(
            listOfNotNull(manual) + fromSubscription,
        )
    }

    Column(modifier = modifier.fillMaxSize().padding(16.dp)) {
        Text("网关（安卓）")
        Text(
            "豆包/字节系直连，其余走节点；节点/内核不可用 fail-closed，" +
                "绝不直连兜底。真实出口/真机以诊断实测为准。",
        )
        Row(
            modifier = Modifier.fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
        ) {
            GatewayUiSection.values().forEach { item ->
                if (item == section) {
                    Button(onClick = { section = item }) { Text(item.label) }
                } else {
                    OutlinedButton(onClick = { section = item }) {
                        Text(item.label)
                    }
                }
            }
        }
        if (status.isNotEmpty()) Text(status)

        Column(
            modifier = Modifier.fillMaxSize()
                .verticalScroll(rememberScrollState()),
        ) {
            when (section) {
                GatewayUiSection.OVERVIEW -> {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("网关开关", modifier = Modifier.weight(1f))
                        Switch(
                            checked = enabled,
                            onCheckedChange = { on ->
                                enabled = on
                                GatewayB2Runtime.setEnabled(context, on) { error ->
                                    status = error ?: if (on) {
                                        "已开：代理覆盖设置成功，可经本地代理 load"
                                    } else {
                                        "已关：代理覆盖已清除，WebView 已重建，不自动降级"
                                    }
                                    if (error != null) {
                                        enabled = GatewayB2Store.isEnabled(context)
                                    }
                                    refreshDiag()
                                }
                            },
                        )
                    }
                    val selection = GatewayNodeSelection.resolve(
                        nodeEntries(), uiState.selectionMode, uiState.manualNodeId,
                    )
                    Text(
                        "当前选择：${selection.entry?.displayLine() ?: "未定"}" +
                            "（${selection.reason}）",
                    )
                    Text("订阅：${uiState.subscription.maskedUrl()}")
                    Text(
                        "TUN：${if (uiState.tunEnabled) "开（设置）" else "关"}" +
                            if (GatewaySubIntegration.tunApplier == null) {
                                "，宿主待 C 模块整合"
                            } else {
                                ""
                            },
                    )
                    Text(GatewayUiCopy.IOS_NOTE)
                    Text(
                        "Termux/沙箱：网关开时本机固定端口 HTTP " +
                            "127.0.0.1:${GatewayLocalProxy.HTTP_PORT} / SOCKS5 " +
                            "127.0.0.1:${GatewayLocalProxy.SOCKS_PORT}（仅回环、无凭证）。" +
                            "Termux 里 export https_proxy=http://127.0.0.1:" +
                            "${GatewayLocalProxy.HTTP_PORT} http_proxy 同值，或 " +
                            "ALL_PROXY=socks5://127.0.0.1:${GatewayLocalProxy.SOCKS_PORT}；" +
                            "沙箱经 p3/proxy-probe.json 自动注入。关网关即关闭端口。",
                    )
                    Button(onClick = { refreshDiag() }) { Text("刷新诊断") }
                    diag.forEach { Text(it) }
                }

                GatewayUiSection.SUBSCRIPTION -> {
                    Text(GatewayUiCopy.SUBSCRIPTION_NOTE)
                    Text("已存订阅：${uiState.subscription.maskedUrl()}")
                    OutlinedTextField(
                        subUrl, { subUrl = it },
                        label = { Text("订阅链接（留空保留已存）") },
                        visualTransformation = PasswordVisualTransformation(),
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("自动更新", modifier = Modifier.weight(1f))
                        Switch(
                            checked = uiState.subscription.autoUpdate,
                            onCheckedChange = { on ->
                                persist(
                                    uiState.copy(
                                        subscription = uiState.subscription
                                            .copy(autoUpdate = on),
                                    ),
                                )
                            },
                        )
                    }
                    OutlinedTextField(
                        subInterval,
                        { subInterval = it.filter { c -> c.isDigit() } },
                        label = { Text("更新间隔（小时）") },
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Text(
                        "上次更新：" +
                            if (uiState.subscription.lastUpdatedAtMs > 0) {
                                "已更新（时间戳 ${uiState.subscription.lastUpdatedAtMs}）"
                            } else {
                                "尚未成功更新"
                            },
                    )
                    uiState.subscription.lastError?.let {
                        Text("上次更新错误：${GatewayCoreError.display(it)}")
                    }
                    Button(onClick = {
                        val mergedUrl = GatewaySaveMerge.mergeSubscriptionUrl(
                            uiState.subscription.url, subUrl,
                        )
                        val next = uiState.subscription.copy(
                            url = mergedUrl,
                            // 间隔框留空保留已存间隔，不写 0 挡 URL 保存
                            // （自动更新关时 validate 也不校验间隔）。
                            intervalHours = subInterval.toIntOrNull()
                                ?: uiState.subscription.intervalHours,
                        )
                        val error = next.validate()
                        if (error != null) {
                            status = "订阅保存拒绝：$error"
                        } else {
                            persist(uiState.copy(subscription = next))
                            subUrl = ""
                            val importer = GatewaySubIntegration.subscriptionImporter
                            status = if (importer == null) {
                                "订阅已保存（加密、不回显）；节点拉取/解析待 A 模块" +
                                    "整合接线，当前未拉取、不编造节点"
                            } else {
                                val error = importer(mergedUrl)
                                // 手动导入结果回写自动更新口径：成功推进
                                // lastUpdatedAtMs，失败只记错误不推进。
                                persist(
                                    uiState.copy(
                                        subscription = if (error == null) {
                                            next.copy(
                                                lastUpdatedAtMs =
                                                    System.currentTimeMillis(),
                                                lastError = null,
                                            )
                                        } else {
                                            next.copy(lastError = error)
                                        },
                                    ),
                                )
                                error?.let { "订阅导入失败：$it" }
                                    ?: "订阅已导入并保存"
                            }
                        }
                        refreshDiag()
                    }) { Text("保存并导入订阅") }
                    Button(onClick = {
                        val importer = GatewaySubIntegration.subscriptionImporter
                        status = when {
                            uiState.subscription.url.isBlank() -> "尚无订阅链接"
                            importer == null ->
                                "立即更新待 A 模块整合接线，旧节点保留不变"
                            else -> {
                                val error =
                                    importer(uiState.subscription.url)
                                persist(
                                    uiState.copy(
                                        subscription = if (error == null) {
                                            uiState.subscription.copy(
                                                lastUpdatedAtMs =
                                                    System.currentTimeMillis(),
                                                lastError = null,
                                            )
                                        } else {
                                            uiState.subscription.copy(
                                                lastError = error,
                                            )
                                        },
                                    ),
                                )
                                error?.let { "更新失败（保留旧节点）：$it" }
                                    ?: "订阅已更新"
                            }
                        }
                    }) { Text("立即更新订阅") }
                }

                GatewayUiSection.NODES -> {
                    Text("选择方式（手动优先于自动）")
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        RadioButton(
                            selected =
                                uiState.selectionMode == GatewaySelectionMode.AUTO,
                            onClick = {
                                persist(
                                    uiState.copy(
                                        selectionMode = GatewaySelectionMode.AUTO,
                                    ),
                                )
                                GatewaySubWiring.manualClearer?.invoke()
                                recordSwitch("手动", "自动最快", "用户切换选择方式")
                            },
                        )
                        Text("自动选最快（故障切换）")
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        RadioButton(
                            selected =
                                uiState.selectionMode == GatewaySelectionMode.MANUAL,
                            onClick = {
                                persist(
                                    uiState.copy(
                                        selectionMode = GatewaySelectionMode.MANUAL,
                                    ),
                                )
                                recordSwitch("自动最快", "手动", "用户切换选择方式")
                            },
                        )
                        Text("手动选择")
                    }
                    val entries = nodeEntries()
                    if (entries.isEmpty()) {
                        Text("暂无节点：导入订阅或在下方手填一个节点")
                    }
                    entries.forEach { entry ->
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            RadioButton(
                                selected = uiState.manualNodeId == entry.id,
                                onClick = {
                                    val from = entries.firstOrNull {
                                        it.id == uiState.manualNodeId
                                    }?.name ?: "未选"
                                    persist(
                                        uiState.copy(
                                            manualNodeId = entry.id,
                                            selectionMode =
                                                GatewaySelectionMode.MANUAL,
                                        ),
                                    )
                                    recordSwitch(from, entry.name, "手动选择节点")
                                    status = if (entry.id == "manual") {
                                        GatewaySubWiring.manualClearer?.invoke()
                                        "已手动选择手填节点（优先于自动）"
                                    } else {
                                        GatewaySubWiring.manualSelector
                                            ?.invoke(entry.id)
                                            ?.let { "手动选择失败：$it" }
                                            ?: "已手动选择 ${entry.name}（优先于自动）"
                                    }
                                },
                            )
                            Text(entry.displayLine())
                        }
                    }
                    Button(onClick = {
                        status = "测速中（后台；手动优先，全部不可达保持当前）…"
                        GatewayB2Runtime.speedTestNodes { count ->
                            status = if (count > 0) {
                                "测速完成：$count 个节点可达，已按规则选节点"
                            } else {
                                "测速无可达节点，保持当前 fail-closed 不直连"
                            }
                            refreshDiag()
                        }
                    }) { Text("测速并选节点") }
                    Text(
                        if (existing != null) {
                            "手填节点已配置（密钥不回显；密钥留空保存保留已存密钥）"
                        } else {
                            "手填节点未配置"
                        },
                    )
                    OutlinedTextField(
                        server, { server = it }, label = { Text("server") },
                        modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedTextField(
                        port, { port = it.filter { c -> c.isDigit() } },
                        label = { Text("port") },
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Text("节点类型")
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        RadioButton(
                            selected = nodeType == GatewayNodeType.ANYTLS,
                            onClick = { nodeType = GatewayNodeType.ANYTLS },
                        )
                        Text("AnyTLS（机场节点：server/port/密码/SNI）")
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        RadioButton(
                            selected = nodeType == GatewayNodeType.VLESS_REALITY,
                            onClick = { nodeType = GatewayNodeType.VLESS_REALITY },
                        )
                        Text("VLESS+REALITY（UUID/public key/short id/SNI）")
                    }
                    if (nodeType == GatewayNodeType.ANYTLS) {
                        OutlinedTextField(
                            nodePassword, { nodePassword = it },
                            label = { Text("AnyTLS 密码（留空保留已存）") },
                            visualTransformation = PasswordVisualTransformation(),
                            modifier = Modifier.fillMaxWidth(),
                        )
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                "跳过 TLS 证书校验（机场自签证书才开）",
                                modifier = Modifier.weight(1f),
                            )
                            Switch(
                                checked = skipCertVerify,
                                onCheckedChange = { skipCertVerify = it },
                            )
                        }
                        if (skipCertVerify) Text(GatewayUiCopy.SKIP_CERT_VERIFY_RISK)
                    } else {
                        OutlinedTextField(
                            uuid, { uuid = it },
                            label = { Text("UUID（留空保留已存）") },
                            visualTransformation = PasswordVisualTransformation(),
                            modifier = Modifier.fillMaxWidth(),
                        )
                        OutlinedTextField(
                            pubKey, { pubKey = it },
                            label = { Text("REALITY public key（留空保留已存）") },
                            visualTransformation = PasswordVisualTransformation(),
                            modifier = Modifier.fillMaxWidth(),
                        )
                        OutlinedTextField(
                            shortId, { shortId = it },
                            label = { Text("REALITY short id hex（留空保留已存）") },
                            visualTransformation = PasswordVisualTransformation(),
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                    OutlinedTextField(
                        sni, { sni = it }, label = { Text("SNI") },
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Text("本地内核由主进程托管启动（libshoes.so），不手填外部 SOCKS 端口。")
                    Button(onClick = {
                        val edited = GatewayNodeConfig(
                            server = server.trim(),
                            port = port.toIntOrNull() ?: 0,
                            uuid = uuid.trim(),
                            realityPublicKey = pubKey.trim(),
                            shortId = shortId.trim(),
                            sni = sni.trim(),
                            type = nodeType,
                            password = nodePassword,
                            tlsVerify = !skipCertVerify,
                        )
                        val merged = GatewaySaveMerge.mergeSecrets(existing, edited)
                        val error = merged.node.validate()
                        if (error != null) {
                            status = "保存拒绝：$error"
                        } else {
                            GatewayB2Store.saveNode(context, merged.node)
                            existing = merged.node
                            uuid = ""; pubKey = ""; shortId = ""; nodePassword = ""
                            val plan = GatewaySavePlan.plan(enabled)
                            if (plan.restartCore) {
                                GatewayB2Runtime.restartCoreIfEnabled("保存节点")
                            }
                            recordSwitch(
                                "旧节点配置", "${merged.node.server}:${merged.node.port}",
                                "保存自动重启",
                            )
                            status = plan.message +
                                if (merged.preservedFields.isNotEmpty()) {
                                    "；已保留已存${merged.preservedFields.joinToString("、")}"
                                } else {
                                    ""
                                }
                        }
                        refreshDiag()
                    }) { Text("保存节点并生效") }
                    Button(onClick = {
                        GatewayB2Store.clearNode(context)
                        existing = null
                        status = "手填节点已清除"
                        refreshDiag()
                    }) { Text("清除手填节点") }
                }

                GatewayUiSection.RULES -> {
                    val toggles = uiState.ruleToggles
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("国内直连（规则集）", modifier = Modifier.weight(1f))
                        Switch(
                            checked = toggles.cnDirect,
                            onCheckedChange = { on ->
                                persist(
                                    uiState.copy(
                                        ruleToggles = toggles.copy(cnDirect = on),
                                    ),
                                )
                                status = saveRulesNow(cn = on)
                            },
                        )
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("国外走节点（规则集）", modifier = Modifier.weight(1f))
                        Switch(
                            checked = toggles.foreignNode,
                            onCheckedChange = { on ->
                                persist(
                                    uiState.copy(
                                        ruleToggles = toggles.copy(foreignNode = on),
                                    ),
                                )
                                status = saveRulesNow(foreign = on)
                            },
                        )
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("广告拦截", modifier = Modifier.weight(1f))
                        Switch(
                            checked = toggles.adBlock,
                            onCheckedChange = { on ->
                                persist(
                                    uiState.copy(
                                        ruleToggles = toggles.copy(adBlock = on),
                                    ),
                                )
                                status = saveRulesNow(ad = on)
                            },
                        )
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("豆包/字节系直连（锁定开）", modifier = Modifier.weight(1f))
                        Switch(checked = true, onCheckedChange = null, enabled = false)
                    }
                    Text(
                        "开关拨动即保存生效（B 规则引擎）；自定义规则" +
                            "优先级最高，编辑后点校验并保存生效。",
                    )
                    Text(
                        "自定义规则（Clash 文本，每行一条，可粘贴导入）：\n" +
                            "DOMAIN,example.com,DIRECT\n" +
                            "DOMAIN-SUFFIX,example.com,PROXY\n" +
                            "DOMAIN-KEYWORD,ads,REJECT\n" +
                            "IP-CIDR,203.0.113.0/24,DIRECT",
                    )
                    OutlinedTextField(
                        rulesText, { rulesText = it },
                        label = { Text("自定义规则编辑/导入") },
                        modifier = Modifier.fillMaxWidth(),
                        minLines = 6,
                    )
                    if (rulesFeedback.isNotEmpty()) Text(rulesFeedback)
                    Button(onClick = {
                        val parsed = GatewayUiCustomRules.parse(rulesText)
                        if (parsed.errors.isNotEmpty()) {
                            rulesFeedback = "规则未保存，${parsed.errors.size} 处错误：\n" +
                                parsed.errors.joinToString("\n")
                        } else {
                            persist(uiState.copy(customRulesText = rulesText))
                            rulesFeedback = saveRulesNow(text = rulesText)
                            status = rulesFeedback
                        }
                    }) { Text("校验并保存自定义规则") }
                    Button(onClick = {
                        val parsed = GatewayUiCustomRules.parse(rulesText)
                        rulesFeedback = if (parsed.errors.isNotEmpty()) {
                            "导出前先修错误：\n" + parsed.errors.joinToString("\n")
                        } else {
                            "导出（Clash 文本）：\n" +
                                GatewayUiCustomRules.export(parsed.rules)
                        }
                    }) { Text("导出自定义规则") }
                }

                GatewayUiSection.TUN -> {
                    Text(GatewayUiCopy.TUN_NOTE)
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("TUN 全局模式", modifier = Modifier.weight(1f))
                        Switch(
                            checked = uiState.tunEnabled,
                            onCheckedChange = { on ->
                                // 先应用宿主再落盘：失败回滚到切换前状态，
                                // 界面/存储不冒充已开（GatewayTunToggle 裁定）。
                                val previous = uiState.tunEnabled
                                val applier = GatewaySubIntegration.tunApplier
                                val applierError = applier?.let {
                                    runCatching { it(on) }
                                        .getOrElse { e -> e.message ?: "宿主异常" }
                                }
                                val outcome = GatewayTunToggle.resolve(
                                    previous = previous,
                                    requested = on,
                                    applierPresent = applier != null,
                                    applierError = applierError,
                                )
                                persist(uiState.copy(tunEnabled = outcome.tunEnabled))
                                status = outcome.status
                                recordSwitch(
                                    if (previous) "TUN 开" else "TUN 关",
                                    if (outcome.tunEnabled) "TUN 开" else "TUN 关",
                                    outcome.recordReason,
                                )
                            },
                        )
                    }
                    Text(
                        "关闭 TUN 后回到 App 内网关（浏览器面经本地代理）；" +
                            "两种形态都不直连兜底。",
                    )
                    if (!enabled) {
                        Text(
                            "TUN 须先开启总览的网关开关（形态一）并等节点/" +
                                "内核就绪；形态一下打开链接/下载/其他 App " +
                                "不走网关（诊断按来源计数）。",
                        )
                    }
                    // 覆盖边界 + 单 VPN 冲突用户可见提示（不得宣称全局全覆盖）。
                    GatewayTunPolicy.coverageLines().forEach { Text(it) }
                    if (tunStatus.isNotEmpty()) Text(tunStatus)
                    GatewayTunRuntime.diagnosticsLines().forEach { Text(it) }
                }

                GatewayUiSection.DIAGNOSTICS -> {
                    Button(onClick = { refreshDiag() }) { Text("刷新诊断") }
                    diag.forEach { Text(it) }
                    Text("命中规则试算（按已保存生效规则，含开关；未保存编辑不计）")
                    OutlinedTextField(
                        probeHost, { probeHost = it },
                        label = { Text("域名或 IP") },
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Button(onClick = {
                        probeResult = if (probeHost.isBlank()) {
                            "请输入域名或 IP"
                        } else {
                            GatewayRouteExplain.explain(
                                probeHost,
                                GatewayB2Store.loadRuleSettings(context),
                            ).line()
                        }
                    }) { Text("试算命中规则") }
                    if (probeResult.isNotEmpty()) Text(probeResult)
                    Text("切换记录（最近 ${uiState.switchHistory.size} 条）")
                    if (uiState.switchHistory.isEmpty()) Text("暂无切换记录")
                    uiState.switchHistory.takeLast(20).reversed().forEach {
                        Text(it.line())
                    }
                    Text("运行时事件")
                    GatewayB2Runtime.events().takeLast(20).forEach { Text(it) }
                }
            }
        }
    }
}
