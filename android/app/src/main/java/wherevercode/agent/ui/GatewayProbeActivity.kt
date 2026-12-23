// WhereverCode Agent — Android
//
// 网关阶段 A 探针宿主（设置 → 开发者选项 → 开发者诊断进入）。
// 探针默认关；本 Activity 只承载 GatewayProbeScreen，
// 不启动任何代理、不加载任何页面，开关在页面内。
// Manifest 声明独立进程 :gatewayprobe：ProxyController 的
// 进程级覆盖只作用于本进程探针 WebView，不影响主进程四腿。

package wherevercode.agent.ui

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.platform.ComposeView

class GatewayProbeActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val composeView = ComposeView(this)
        composeView.setContent {
            MaterialTheme {
                GatewayProbeScreen()
            }
        }
        setContentView(composeView)
    }
}