// WhereverCode Agent — Android
//
// 网关设置页（主进程）：开关默认关；订阅链接导入全部节点（列表/测速/
// 自动选最快/手动选择/故障切换/定时更新）或手填一个节点
// （VLESS+REALITY 或 AnyTLS）；主流分流规则（国内直连/国外走节点/
// 广告拦截开关/用户自定义规则）；诊断显示命中规则与切换记录。
// 订阅链接与节点参数 Keystore 加密落盘，页面不回显密钥原文；
// 保存后自动重启内核生效。开关打开后代理覆盖设置成功才允许四腿
// load；失败 fail-closed 明说。

package wherevercode.agent.ui

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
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
import wherevercode.agent.core.gateway.GatewayNodeConfig
import wherevercode.agent.core.gateway.GatewayNodeType
import wherevercode.agent.core.gateway.GatewayRuleTextParser
import wherevercode.agent.core.gateway.GatewaySubscriptionParser
import wherevercode.agent.core.gateway.GatewayTunRequest
import wherevercode.agent.core.gateway.GatewayTunRuntime
import wherevercode.agent.core.gateway.GatewayTunState
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import android.app.Activity

class GatewayB2Activity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val composeView = ComposeView(this)
        composeView.setContent {
            MaterialTheme { GatewayB2Screen() }
        }
        setContentView(composeView)
    }
}

@Composable
fun GatewayB2Screen(modifier: Modifier = Modifier) {
    val context = LocalContext.current
    var enabled by remember { mutableStateOf(GatewayB2Store.isEnabled(context)) }
    var status by remember { mutableStateOf("") }
    var diag by remember { mutableStateOf(GatewayB2Runtime.diagnostics().lines()) }
    val existing = remember { GatewayB2Store.loadNode(context) }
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
    var subscription by remember {
        mutableStateOf(GatewayB2Store.loadSubscription(context))
    }
    var subUrl by remember { mutableStateOf("") }
    var intervalHours by remember {
        mutableStateOf((subscription?.intervalHours ?: 24).toString())
    }
    var userRules by remember {
        mutableStateOf(GatewayB2Store.loadUserRules(context))
    }
    var ruleText by remember { mutableStateOf("") }
    var adBlock by remember {
        mutableStateOf(GatewayB2Store.isAdBlockEnabled(context))
    }

    var tunOn by remember {
        mutableStateOf(GatewayTunRuntime.state is GatewayTunState.Running)
    }
    fun startTun() {
        val node = GatewayB2Runtime.activeNodeConfig(context)
        if (node == null || node.validate() != null) {
            status = "TUN 未启动：先导入订阅或保存节点"
            tunOn = false
            return
        }
        GatewayTunRuntime.requestStart(
            context,
            GatewayTunRequest(node, userRules, adBlock),
            null,
        )
        status = "TUN 全局模式启动中：全手机流量走网关规则；" +
            "系统同时只能一个 VPN，Tailscale 将断开"
        refreshDiag()
    }
    val vpnPrepareLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            startTun()
        } else {
            tunOn = false
            status = "未授权 VPN，TUN 未启动，形态一不受影响"
        }
    }
    fun refreshDiag() { diag = GatewayB2Runtime.diagnostics().lines() }
    fun refreshSubscription() {
        subscription = GatewayB2Store.loadSubscription(context)
        refreshDiag()
    }

    Column(
        modifier = modifier.fillMaxSize().padding(16.dp)
            .verticalScroll(rememberScrollState()),
    ) {
        Text("网关（订阅节点 + 分流规则）")
        Text("开关默认关。国内与豆包字节系直连，国外走节点，节点/内核不可用时 fail-closed，绝不直连兜底。")
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("网关开关", modifier = Modifier.weight(1f))
            Switch(
                checked = enabled,
                onCheckedChange = { on ->
                    enabled = on
                    GatewayB2Runtime.setEnabled(context, on) { error ->
                        status = error ?: if (on) {
                            "已开：代理覆盖设置成功，四腿可经本地代理 load"
                        } else {
                            "已关：代理覆盖已清除，WebView 已重建，不自动降级"
                        }
                        if (error != null) enabled = GatewayB2Store.isEnabled(context)
                        refreshDiag()
                    }
                },
            )
        }

        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("TUN 全局模式（全手机流量，含系统浏览器）",
                modifier = Modifier.weight(1f))
            Switch(checked = tunOn, onCheckedChange = { on ->
                tunOn = on
                if (!on) {
                    GatewayTunRuntime.requestStop(context)
                    status = "TUN 已关，回形态一 App 内网关"
                    refreshDiag()
                } else {
                    val prepare = GatewayTunRuntime.prepareIntent(context)
                    if (prepare != null) {
                        vpnPrepareLauncher.launch(prepare)
                    } else {
                        startTun()
                    }
                }
            })
        }
        Text("开启 TUN 须系统授权一次；安卓同时只能一个 VPN，开 TUN 会顶掉 Tailscale。" +
            "本 App 流量仍走形态一，豆包等直连规则在 TUN 下同样生效，失败 fail-closed 不直连。")
        Text("订阅导入（全部节点一次导入）")
        Text(
            if (subscription != null) {
                "已导入 ${subscription!!.nodes.size} 个节点，当前 " +
                    "${subscription!!.activeNode()?.name ?: "未选"}" +
                    if (subscription!!.manualName != null) "（手动）" else "（自动最快）"
            } else {
                "尚未导入订阅，可粘贴订阅链接导入，也可下方手填一个节点"
            },
        )
        OutlinedTextField(subUrl, { subUrl = it },
            label = { Text("订阅链接（加密存，不回显）") },
            visualTransformation = PasswordVisualTransformation(),
            modifier = Modifier.fillMaxWidth())
        OutlinedTextField(intervalHours,
            { intervalHours = it.filter { c -> c.isDigit() } },
            label = { Text("自动更新间隔（小时，0=不自动更新）") },
            modifier = Modifier.fillMaxWidth())
        Button(onClick = {
            val url = subUrl.trim()
            if (url.isEmpty() && subscription?.url.isNullOrBlank()) {
                status = "先粘贴订阅链接"
            } else {
                status = "正在导入订阅并测速选最快…"
                GatewayB2Runtime.importSubscription(
                    context,
                    url.ifEmpty { subscription!!.url },
                    intervalHours.toIntOrNull() ?: 24,
                ) { error ->
                    status = error ?: "订阅导入完成，已自动选最快节点并生效"
                    subUrl = ""
                    refreshSubscription()
                }
            }
        }) { Text(if (subscription == null) "导入订阅" else "更新订阅") }
        if (subscription != null) {
            Button(onClick = {
                status = "正在测速全部节点…"
                GatewayB2Runtime.speedTestAll(context) { error ->
                    status = error ?: "测速完成，已按延迟排序"
                    refreshSubscription()
                }
            }) { Text("一键测速") }
            Button(onClick = {
                GatewayB2Runtime.selectManualNode(context, null) { error ->
                    status = error ?: "已切回自动选最快"
                    refreshSubscription()
                }
            }) { Text("自动选最快（取消手动）") }
            val sorted = subscription!!.nodes.sortedBy {
                subscription!!.latenciesMs[it.name] ?: Long.MAX_VALUE
            }
            sorted.forEach { node ->
                val latency = subscription!!.latenciesMs[node.name]
                val active = subscription!!.activeNode()?.name == node.name
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.fillMaxWidth().clickable {
                        GatewayB2Runtime.selectManualNode(context, node.name) { error ->
                            status = error ?: "已手动选择 ${node.name} 并生效"
                            refreshSubscription()
                        }
                    }.padding(vertical = 4.dp),
                ) {
                    RadioButton(selected = active, onClick = {
                        GatewayB2Runtime.selectManualNode(context, node.name) { error ->
                            status = error ?: "已手动选择 ${node.name} 并生效"
                            refreshSubscription()
                        }
                    })
                    Text(
                        "${node.name} · ${GatewaySubscriptionParser.regionOf(node.name)}" +
                            " · ${node.config.type.name}" +
                            (latency?.let { " · ${it}ms" } ?: " · 未测速"),
                        modifier = Modifier.weight(1f),
                    )
                }
            }
            Button(onClick = {
                GatewayB2Store.clearSubscription(context)
                status = "订阅已清除（回落手填节点）"
                GatewayB2Runtime.onNodeConfigChanged(context)
                refreshSubscription()
            }) { Text("清除订阅") }
        }

        Text("分流规则")
        Text("内置：国内域名与豆包字节系直连，国外走节点。用户规则优先级最高。")
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("广告域名拦截（内置广告规则）", modifier = Modifier.weight(1f))
            Switch(checked = adBlock, onCheckedChange = { on ->
                adBlock = on
                GatewayB2Store.setAdBlockEnabled(context, on)
                status = if (on) "广告拦截已开" else "广告拦截已关"
                refreshDiag()
            })
        }
        userRules.forEach { rule ->
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(rule.toLine(), modifier = Modifier.weight(1f))
                Button(onClick = {
                    userRules = userRules - rule
                    GatewayB2Store.saveUserRules(context, userRules)
                    status = "规则已删除"
                }) { Text("删除") }
            }
        }
        OutlinedTextField(ruleText, { ruleText = it },
            label = { Text("粘贴规则（每行 DOMAIN-SUFFIX,example.com,DIRECT）") },
            modifier = Modifier.fillMaxWidth())
        Button(onClick = {
            val parsed = GatewayRuleTextParser.parse(ruleText)
            if (parsed.rules.isEmpty()) {
                status = "规则导入失败：" +
                    (parsed.errors.firstOrNull() ?: "无可用规则")
            } else {
                userRules = userRules + parsed.rules
                GatewayB2Store.saveUserRules(context, userRules)
                ruleText = ""
                status = "已导入 ${parsed.rules.size} 条规则" +
                    if (parsed.errors.isNotEmpty()) {
                        "，${parsed.errors.size} 条失败：${parsed.errors.first()}"
                    } else {
                        ""
                    }
            }
            refreshDiag()
        }) { Text("导入规则") }

        Text("手填一个节点（无订阅时用）")
        Text(if (existing != null) "节点已配置（密钥不回显，空着保存保留已存密钥）" else "节点未配置")
        OutlinedTextField(server, { server = it }, label = { Text("server") },
            modifier = Modifier.fillMaxWidth())
        OutlinedTextField(port, { port = it.filter { c -> c.isDigit() } },
            label = { Text("port") }, modifier = Modifier.fillMaxWidth())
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
            OutlinedTextField(nodePassword, { nodePassword = it },
                label = { Text("AnyTLS 密码（空=保留已存）") },
                visualTransformation = PasswordVisualTransformation(),
                modifier = Modifier.fillMaxWidth())
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("跳过 TLS 证书校验（机场自签证书才开）",
                    modifier = Modifier.weight(1f))
                Switch(checked = skipCertVerify,
                    onCheckedChange = { skipCertVerify = it })
            }
        } else {
            OutlinedTextField(uuid, { uuid = it },
                label = { Text("UUID（空=保留已存）") },
                visualTransformation = PasswordVisualTransformation(),
                modifier = Modifier.fillMaxWidth())
            OutlinedTextField(pubKey, { pubKey = it },
                label = { Text("REALITY public key（空=保留已存）") },
                visualTransformation = PasswordVisualTransformation(),
                modifier = Modifier.fillMaxWidth())
            OutlinedTextField(shortId, { shortId = it },
                label = { Text("REALITY short id (hex)（空=保留已存）") },
                visualTransformation = PasswordVisualTransformation(),
                modifier = Modifier.fillMaxWidth())
        }
        OutlinedTextField(sni, { sni = it }, label = { Text("SNI") },
            modifier = Modifier.fillMaxWidth())
        Text("本地内核由主进程托管启动（libshoes.so）；保存后自动重启内核生效，不用手动关开开关。")
        Button(onClick = {
            val sameType = existing?.takeIf { it.type == nodeType }
            val node = GatewayNodeConfig(
                server = server.trim(),
                port = port.toIntOrNull() ?: 0,
                uuid = uuid.trim().ifEmpty { sameType?.uuid ?: "" },
                realityPublicKey = pubKey.trim()
                    .ifEmpty { sameType?.realityPublicKey ?: "" },
                shortId = shortId.trim().ifEmpty { sameType?.shortId ?: "" },
                sni = sni.trim(),
                type = nodeType,
                password = nodePassword.ifEmpty { sameType?.password ?: "" },
                tlsVerify = !skipCertVerify,
            )
            val error = node.validate()
            if (error != null) {
                status = "保存拒绝：$error"
            } else {
                GatewayB2Store.saveNode(context, node)
                uuid = ""; pubKey = ""; shortId = ""; nodePassword = ""
                GatewayB2Runtime.onNodeConfigChanged(context)
                status = "节点已保存并自动生效（Keystore 加密，不进日志）"
            }
            refreshDiag()
        }) { Text("保存节点") }
        Button(onClick = {
            GatewayB2Store.clearNode(context)
            GatewayB2Runtime.onNodeConfigChanged(context)
            status = "手填节点已清除"
            refreshDiag()
        }) { Text("清除手填节点") }
        Button(onClick = { refreshDiag() }) { Text("刷新诊断") }
        if (status.isNotEmpty()) Text(status)
        Text("诊断")
        diag.forEach { Text(it) }
        GatewayB2Runtime.events().takeLast(20).forEach { Text(it) }
    }
}
