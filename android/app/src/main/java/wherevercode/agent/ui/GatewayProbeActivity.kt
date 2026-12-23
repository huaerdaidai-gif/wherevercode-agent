// WhereverCode Agent — Android
//
// 网关阶段 A 探针宿主（设置 → 开发者选项 → 开发者诊断进入）。
// 探针默认关；本 Activity 只承载 GatewayProbeScreen，
// 不启动任何代理、不加载任何页面，开关在页面内。
// Manifest 声明独立进程 :gatewayprobe：ProxyController 的
// 进程级覆盖只作用于本进程探针 WebView，不影响主进程四腿。
// 独立进程必须配独立 WebView 数据目录后缀，否则与主进程共用
// app_webview 锁，366 真机报 "Using WebView from more than
// one process at once with the same data directory"。

package wherevercode.agent.ui

import android.os.Build
import android.os.Bundle
import android.webkit.WebView
import androidx.activity.ComponentActivity
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.platform.ComposeView

class GatewayProbeActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        // 必须在本进程任何 WebView/ProxyController 初始化之前
        // 设置（API 28+）；同进程只设一次，Activity 重建不重设。
        if (Build.VERSION.SDK_INT >= 28 && !dataDirectorySuffixSet) {
            WebView.setDataDirectorySuffix("gatewayprobe")
            dataDirectorySuffixSet = true
        }
        super.onCreate(savedInstanceState)
        val composeView = ComposeView(this)
        composeView.setContent {
            MaterialTheme {
                GatewayProbeScreen()
            }
        }
        setContentView(composeView)
    }

    companion object {
        @Volatile
        private var dataDirectorySuffixSet = false
    }
}
