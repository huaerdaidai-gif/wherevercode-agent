// WhereverCode Agent — Android
//
// 网关阶段 A 探针页（开发者选项入口，默认关）。
// 打开开关才启动 loopback 代理；启动失败明说并拒绝加载，
// 绝不静默直连（fail-closed）。探针 WebView 在
// ProxyController 设置成功之后才创建，不碰四腿席位的 WebView。
// ProxyController 是进程级覆盖，故本页跑在独立进程
// :gatewayprobe（Manifest 声明），只创建探针 WebView，
// 设置/清除不影响主进程四腿；离开本页/关开关即清除。

package wherevercode.agent.ui

import android.view.ViewGroup
import android.webkit.HttpAuthHandler
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import wherevercode.agent.core.gateway.GatewayLoopbackProxy
import wherevercode.agent.core.gateway.GatewayProbeClient
import wherevercode.agent.core.gateway.GatewayProbePolicy
import wherevercode.agent.core.gateway.GatewayProbeToken
import wherevercode.agent.core.gateway.GatewayWebViewProxy

@Composable
fun GatewayProbeScreen(modifier: Modifier = Modifier) {
    var enabled by remember { mutableStateOf(GatewayProbePolicy.DEFAULT_ENABLED) }
    var port by remember { mutableStateOf<Int?>(null) }
    var showWebView by remember { mutableStateOf(false) }
    var webViewApplying by remember { mutableStateOf(false) }
    var webViewRun by remember { mutableStateOf(0) }
    val token = remember { GatewayProbeToken.make() }
    val log = remember { mutableStateListOf<String>() }
    var proxy by remember { mutableStateOf<GatewayLoopbackProxy?>(null) }
    // 启动/关闭竞态代次：关闭先于启动完成时丢弃迟到结果。
    var generation by remember { mutableStateOf(0) }
    val scope = rememberCoroutineScope()

    fun append(text: String) {
        if (text.isEmpty()) return
        val stamp = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date())
        log.add("[$stamp] $text")
        while (log.size > 200) log.removeAt(0)
    }

    fun appendSnapshot() {
        val snapshot = proxy?.snapshot() ?: return
        append(
            "代理计数 CONNECT=${snapshot.connectCount} HTTP=${snapshot.httpCount} " +
                "上行=${snapshot.bytesFromClient}B 下行=${snapshot.bytesFromTarget}B " +
                "最近目标=${snapshot.lastTarget ?: "-"}",
        )
    }

    fun stop() {
        generation += 1
        showWebView = false
        webViewApplying = false
        GatewayWebViewProxy.clear()
        proxy?.stop()
        proxy = null
        port = null
        append("探针已关：代理停止，WebView 代理覆盖已清除")
    }

    fun setEnabled(on: Boolean) {
        enabled = on
        if (!on) {
            stop()
            return
        }
        append("探针开关打开，随机串 gwprobe=$token，启动 loopback 代理…")
        val myGeneration = ++generation
        scope.launch {
            val started = GatewayLoopbackProxy(onEvent = { event ->
                scope.launch(Dispatchers.Main) { append(event) }
            })
            proxy = started
            try {
                val startedPort = withContext(Dispatchers.IO) { started.start() }
                if (myGeneration != generation || !enabled) {
                    // 关闭先于启动完成：立即停掉迟到 listener，不留后台代理。
                    started.stop()
                    if (proxy === started) proxy = null
                    append("探针已在启动完成前关闭，迟到 listener 已停止")
                    return@launch
                }
                port = startedPort
                append("代理就绪 127.0.0.1:$startedPort，可跑网络库 / WebView / WebSocket / 长连接探针")
            } catch (e: Exception) {
                if (myGeneration != generation) return@launch
                // fail-closed：代理没起来就不加载任何页面，不直连。
                append("代理启动失败：${e.message}。拒绝直连加载（fail-closed），开关已关。")
                enabled = false
                port = null
                proxy = null
            }
        }
    }

    fun requireCredential() = proxy?.credential.also {
        if (it == null) append("调用方凭证未就绪，拒绝加载（fail-closed）")
    }

    fun requirePort(): Int? =
        when (val decision = GatewayProbePolicy.decision(enabled, port)) {
            is GatewayProbePolicy.Decision.ViaProxy -> decision.port
            GatewayProbePolicy.Decision.Disabled -> {
                append("探针未打开，不加载"); null
            }
            is GatewayProbePolicy.Decision.FailClosed -> {
                append(decision.reason); null
            }
        }

    DisposableEffect(Unit) {
        onDispose {
            GatewayWebViewProxy.clear()
            proxy?.stop()
        }
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
    ) {
        Text("网关阶段 A 探针")
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("探针开关（默认关）", modifier = Modifier.weight(1f))
            Switch(checked = enabled, onCheckedChange = { setEnabled(it) })
        }
        Text(
            "打开才启动 127.0.0.1 loopback 代理（借系统出口）。启动失败拒绝直连加载" +
                "（fail-closed）。探针跑在独立进程 :gatewayprobe，WebView 代理" +
                "覆盖只作用于本进程，不影响主进程四腿；关开关/离开页面即清除。真机覆盖结论以本页日志为准：" +
                "随机串回显 + 代理 CONNECT 计数增加。",
        )
        Text("随机串 gwprobe：$token")
        Text("代理端口：${port?.toString() ?: "未启动"}")

        Button(
            enabled = port != null,
            onClick = {
                val p = requirePort() ?: return@Button
                val credential = requireCredential() ?: return@Button
                val url = GatewayProbeToken.echoUrl(token)
                append("网络库探针 GET $url（经 127.0.0.1:$p）")
                scope.launch {
                    try {
                        val (status, body) = withContext(Dispatchers.IO) {
                            GatewayProbeClient.httpsGetViaProxy(url, p, credential)
                        }
                        append("网络库回话 status=$status 随机串回显=${body.contains(token)}")
                    } catch (e: Exception) {
                        append("网络库探针失败（不改直连）：${e.message}")
                    }
                    appendSnapshot()
                }
            },
        ) { Text("网络库探针（HTTPS echo）") }

        Button(
            enabled = port != null && !webViewApplying,
            onClick = {
                val p = requirePort() ?: return@Button
                // 顺序即证据：异步设 ProxyController，主线程不等待
                // （旧同步 latch 等待真机死锁+ANR）；回调成功后才
                // 创建 WebView 并 load，失败/超时拒绝加载，不直连。
                val myGeneration = generation
                webViewApplying = true
                showWebView = false
                append("WebView 探针：ProxyController 设置中（127.0.0.1:$p）…")
                GatewayWebViewProxy.applyAsync(p) { failure ->
                    // 回调在主线程；关开关/重启后的迟到结果丢弃，
                    // 覆盖清理由 GatewayWebViewProxy 的取消门负责。
                    if (myGeneration != generation || !enabled) {
                        return@applyAsync
                    }
                    webViewApplying = false
                    if (failure != null) {
                        append(failure)
                        return@applyAsync
                    }
                    append(
                        "WebView 探针：ProxyController 已设（127.0.0.1:$p）" +
                            "→ 创建 WebView → load ${GatewayProbeToken.echoUrl(token)}",
                    )
                    webViewRun += 1
                    showWebView = true
                }
            },
        ) { Text("WebView 探针（echo）") }

        Button(
            enabled = port != null,
            onClick = {
                val p = requirePort() ?: return@Button
                val credential = requireCredential() ?: return@Button
                append("WebSocket 探针 wss://ws.postman-echo.com/raw（经 127.0.0.1:$p），发送随机串 $token")
                scope.launch {
                    try {
                        val reply = withContext(Dispatchers.IO) {
                            GatewayProbeClient.webSocketEchoViaProxy(
                                "ws.postman-echo.com", "/raw", token, p, credential,
                            )
                        }
                        append("WebSocket 回话：${reply.take(120)} 随机串回显=${reply.contains(token)}")
                    } catch (e: Exception) {
                        append("WebSocket 探针失败（看代理日志有无 CONNECT 判覆盖，不改直连）：${e.message}")
                    }
                    appendSnapshot()
                }
            },
        ) { Text("WebSocket 探针（WSS echo）") }

        Button(
            enabled = port != null,
            onClick = {
                val p = requirePort() ?: return@Button
                val credential = requireCredential() ?: return@Button
                val url = GatewayProbeToken.delayUrl(token)
                append("长连接探针 GET $url（服务端延迟 3 秒，经 127.0.0.1:$p）")
                scope.launch {
                    val startedAt = System.currentTimeMillis()
                    try {
                        val (status, body) = withContext(Dispatchers.IO) {
                            GatewayProbeClient.httpsGetViaProxy(url, p, credential)
                        }
                        val elapsed = (System.currentTimeMillis() - startedAt) / 1000.0
                        append(
                            "长连接回话 status=$status 耗时=${"%.1f".format(elapsed)}s " +
                                "随机串回显=${body.contains(token)}",
                        )
                    } catch (e: Exception) {
                        append("长连接探针失败（不改直连）：${e.message}")
                    }
                    appendSnapshot()
                }
            },
        ) { Text("长连接探针（延迟 3 秒）") }

        if (showWebView) {
            // 每轮新 WebView：重跑探针不复用旧实例的已加载页面。
            key(webViewRun) {
            AndroidView(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(260.dp),
                factory = { context ->
                    WebView(context).apply {
                        settings.javaScriptEnabled = true
                        // 只应答本机 loopback 代理的 407 调用方认证，
                        // 其他 host 的 HTTP auth 一律取消（fail-closed）。
                        webViewClient = object : WebViewClient() {
                            // 渲染进程隔离：恒返回 true 只销毁探针
                            // WebView，App 与四腿不受影响；不自动
                            // 重建防崩溃循环，点按钮手动重跑。
                            override fun onRenderProcessGone(
                                view: WebView?,
                                detail: RenderProcessGoneDetail?,
                            ): Boolean {
                                append(
                                    "WebView 渲染进程已终止" +
                                        "（didCrash=${detail?.didCrash()}）：" +
                                        "只销毁探针 WebView，App 与四腿" +
                                        "不受影响；点「WebView 探针」可重跑")
                                try {
                                    (view?.parent as? ViewGroup)
                                        ?.removeView(view)
                                } catch (_: Throwable) {}
                                try { view?.destroy() } catch (_: Throwable) {}
                                showWebView = false
                                return true
                            }

                            override fun onReceivedHttpAuthRequest(
                                view: WebView?, handler: HttpAuthHandler?,
                                host: String?, realm: String?,
                            ) {
                                val credential = proxy?.credential
                                if (host == "127.0.0.1" && credential != null) {
                                    handler?.proceed(
                                        credential.username, credential.password)
                                } else {
                                    handler?.cancel()
                                }
                            }
                        }
                        loadUrl(GatewayProbeToken.echoUrl(token))
                    }
                },
                onRelease = { it.destroy() },
            )
            }
        }

        Text("探针日志（出口证据）")
        if (log.isEmpty()) {
            Text("尚无日志。打开开关后先跑网络库，再跑 WebView，对比 CONNECT 计数。")
        }
        log.forEach { line -> Text(line) }
    }
}
