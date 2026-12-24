// WhereverCode Agent — Android
//
// 网关阶段 B2 设置页（主进程）：开关默认关、手填一个节点
// （VLESS+REALITY 或 AnyTLS 二选一）、
// 诊断出口/走向/错误。节点参数保存即 Keystore 加密落盘，
// 页面不回显密钥字段原文（只显示已配置）。开关打开后代理
// 覆盖设置成功才允许四腿 load；失败 fail-closed 明说。

package wherevercode.agent.ui

import android.app.Activity
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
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
import wherevercode.agent.core.gateway.GatewayMode
import wherevercode.agent.core.gateway.GatewayNodeType
import wherevercode.agent.core.gateway.GatewayTunPolicy
import wherevercode.agent.core.gateway.GatewayTunRuntime
import wherevercode.agent.core.gateway.GatewayTunState

class GatewayB2Activity : ComponentActivity() {
    // 一包 C：VPN 授权 ActivityResult（无 activity-compose 依赖，
    // launcher 注册在 Activity，状态经 mutableState 传入 Compose）。
    private val tunUiState = mutableStateOf("")
    private val vpnPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) { result ->
        val granted = result.resultCode == Activity.RESULT_OK
        GatewayTunRuntime.onPermissionResult(this, granted)
        tunUiState.value = if (granted) {
            "VPN 授权已通过：TUN 启动中（转发组件缺失警告见下）"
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

    fun refreshDiag() { diag = GatewayB2Runtime.diagnostics().lines() }

    Column(
        modifier = modifier.fillMaxSize().padding(16.dp)
            .verticalScroll(rememberScrollState()),
    ) {
        Text("网关阶段 B2（安卓最小交付）")
        Text("开关默认关。豆包直连，其余走节点；节点/内核不可用时 fail-closed，绝不直连兜底。真实节点/出口/真机未验（NOT_RUN）。")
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
        // 一包 C TUN 全局：与形态一互斥的用户模式。网关关时不可开
        // TUN（须先形态一就绪）；关 TUN 回形态一；关网关全关（含 TUN）。
        var tunOn by remember(enabled, tunStatus) {
            mutableStateOf(GatewayTunRuntime.mode == GatewayMode.TUN_GLOBAL)
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("TUN 全局模式（其他 App/外部浏览器/下载）",
                modifier = Modifier.weight(1f))
            Switch(
                checked = tunOn,
                enabled = enabled,
                onCheckedChange = { on ->
                    if (on) {
                        onTunStart()
                        tunOn = GatewayTunRuntime.mode == GatewayMode.TUN_GLOBAL ||
                            GatewayTunRuntime.state ==
                            GatewayTunState.AWAITING_PERMISSION
                    } else {
                        onTunStop()
                        tunOn = false
                    }
                    refreshDiag()
                },
            )
        }
        if (!enabled) {
            Text("TUN 须先开启上方网关开关（形态一）并等节点/内核就绪；" +
                "形态一下打开链接/下载/其他 App 不走网关（诊断按来源计数）。")
        }
        if (!GatewayTunPolicy.FORWARDER_AVAILABLE) {
            Text("警告：转发组件 tun2socks 缺失（缺口）。开启 TUN 后其他 App/" +
                "外部浏览器/下载流量将被 fail-closed 阻断计数，不会直连泄漏，" +
                "但也不会通；本 App 内嵌 WebView 仍经本地代理走网关。" +
                "补齐转发组件前请勿当作全流量已通。")
        }
        if (tunStatus.isNotEmpty()) Text(tunStatus)
        GatewayTunRuntime.diagnosticsLines().forEach { Text(it) }
        Text(if (existing != null) "节点已配置（密钥不回显，重新保存需重填密钥字段）" else "节点未配置")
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
                label = { Text("AnyTLS 密码") },
                visualTransformation = PasswordVisualTransformation(),
                modifier = Modifier.fillMaxWidth())
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("跳过 TLS 证书校验（机场自签证书才开）",
                    modifier = Modifier.weight(1f))
                Switch(checked = skipCertVerify,
                    onCheckedChange = { skipCertVerify = it })
            }
        } else {
            OutlinedTextField(uuid, { uuid = it }, label = { Text("UUID") },
                visualTransformation = PasswordVisualTransformation(),
                modifier = Modifier.fillMaxWidth())
            OutlinedTextField(pubKey, { pubKey = it },
                label = { Text("REALITY public key") },
                visualTransformation = PasswordVisualTransformation(),
                modifier = Modifier.fillMaxWidth())
            OutlinedTextField(shortId, { shortId = it },
                label = { Text("REALITY short id (hex)") },
                visualTransformation = PasswordVisualTransformation(),
                modifier = Modifier.fillMaxWidth())
        }
        OutlinedTextField(sni, { sni = it }, label = { Text("SNI") },
            modifier = Modifier.fillMaxWidth())
        Text("本地内核由主进程托管启动（libshoes.so），不手填外部 SOCKS 端口；二进制缺失时诊断明说 fail-closed。")
        Button(onClick = {
            val node = GatewayNodeConfig(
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
            val error = node.validate()
            if (error != null) {
                status = "保存拒绝：$error"
            } else {
                GatewayB2Store.saveNode(context, node)
                uuid = ""; pubKey = ""; shortId = ""; nodePassword = ""
                status = "节点已保存（Keystore 加密，不进日志）"
            }
            refreshDiag()
        }) { Text("保存节点") }
        Button(onClick = {
            GatewayB2Store.clearNode(context)
            status = "节点已清除"
            refreshDiag()
        }) { Text("清除节点") }
        Button(onClick = { refreshDiag() }) { Text("刷新诊断") }
        if (status.isNotEmpty()) Text(status)
        Text("诊断")
        diag.forEach { Text(it) }
        GatewayB2Runtime.events().takeLast(20).forEach { Text(it) }
    }
}
