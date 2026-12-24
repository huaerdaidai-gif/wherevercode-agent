// WhereverCode Agent — Android
//
// 本地模型席 B 设置页：开关启停常驻判断服务、保活状态如实
// 显示、电池优化豁免与厂商自启动引导、判断自测（走统一
// 接口 LocalModelJudgeApi）。模型文件由下载器席放进
// filesDir/models，本页不碰权重；真机 NOT_RUN。

package wherevercode.agent.ui

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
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
import androidx.compose.ui.unit.dp
import wherevercode.agent.LocalModelService
import wherevercode.agent.core.localmodel.LocalModelJudgeApi
import wherevercode.agent.core.localmodel.LocalModelState

class LocalModelActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val composeView = ComposeView(this)
        composeView.setContent {
            MaterialTheme { LocalModelScreen() }
        }
        setContentView(composeView)
    }
}

@Composable
fun LocalModelScreen(modifier: Modifier = Modifier) {
    val context = LocalContext.current
    var enabled by remember {
        mutableStateOf(LocalModelService.isEnabled(context))
    }
    var statusLines by remember {
        mutableStateOf(LocalModelState.statusLines(context))
    }
    var note by remember { mutableStateOf("") }

    fun refresh() {
        enabled = LocalModelService.isEnabled(context)
        statusLines = LocalModelState.statusLines(context)
    }

    Column(
        modifier = modifier.fillMaxSize().padding(16.dp)
            .verticalScroll(rememberScrollState()),
    ) {
        Text("本地模型常驻判断（席 B）")
        Text(
            "开关开：前台服务常驻，启用模型权重加载进内存闲置不推理；" +
                "判断时临时唤醒、判完释放。关：停服务并释放权重内存。" +
                "超时/输出不合格/无模型一律等待不发。真机未验（NOT_RUN）。",
        )
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("常驻判断开关", modifier = Modifier.weight(1f))
            Switch(
                checked = enabled,
                onCheckedChange = { on ->
                    val error = LocalModelService.setEnabled(context, on)
                    note = error ?: if (on) {
                        "已开：服务启动中，模型加载状态见下方（稍后刷新）"
                    } else {
                        "已关：服务停止，权重内存释放"
                    }
                    refresh()
                },
            )
        }
        statusLines.forEach { Text(it) }
        if (note.isNotBlank()) Text(note)
        Button(onClick = { refresh() }) { Text("刷新状态") }
        Button(onClick = {
            LocalModelService.requestReload(context)
            note = "已请求重读 models 目录（服务未开时无操作），稍后刷新"
        }) { Text("重读启用模型") }
        Button(onClick = { note = requestBatteryExemption(context) }) {
            Text("电池优化豁免")
        }
        Button(onClick = { note = openAutostartGuide(context) }) {
            Text("自启动引导（厂商设置）")
        }
        Text(
            "自启动说明：小米/红米在「设置→应用设置→授权管理→自启动管理」" +
                "允许本 App；华为/荣耀在「设置→应用→应用启动管理」改为手动管理" +
                "并允许自启动/后台活动；OPPO/vivo 在电池或应用管理里允许" +
                "后台运行。按钮会尝试直达厂商页，打不开则落到应用详情页。",
        )
        Button(onClick = {
            note = "判断自测中…"
            Thread {
                val json = LocalModelJudgeApi.judgeJson(
                    context,
                    taskState = "示例：任务 queued 已 30 分钟无人领，席位空闲。",
                    rules = "queued 超过 15 分钟无人领则催领；拿不准等待。",
                )
                Handler(Looper.getMainLooper()).post {
                    note = "自测结论：$json"
                    refresh()
                }
            }.apply { isDaemon = true }.start()
        }) { Text("判断自测（示例状态）") }
    }
}

private fun requestBatteryExemption(context: Context): String {
    val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
    if (pm?.isIgnoringBatteryOptimizations(context.packageName) == true) {
        return "已豁免电池优化"
    }
    val direct = Intent(
        Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
        Uri.parse("package:" + context.packageName),
    )
    return try {
        context.startActivity(direct)
        "已打开电池优化豁免请求，允许后回来刷新状态"
    } catch (_: Exception) {
        try {
            context.startActivity(
                Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS),
            )
            "直达失败，已打开电池优化列表，请找到本 App 设为不优化"
        } catch (_: Exception) {
            "打不开系统电池设置，请手动在系统设置里豁免本 App"
        }
    }
}

private fun openAutostartGuide(context: Context): String {
    // 常见厂商自启动管理页；逐个尝试，全部失败落应用详情。
    val candidates = listOf(
        ComponentName(
            "com.miui.securitycenter",
            "com.miui.permcenter.autostart.AutoStartManagementActivity",
        ),
        ComponentName(
            "com.huawei.systemmanager",
            "com.huawei.systemmanager.startupmgr.ui.StartupNormalAppListActivity",
        ),
        ComponentName(
            "com.coloros.safecenter",
            "com.coloros.safecenter.startupapp.StartupAppListActivity",
        ),
        ComponentName(
            "com.vivo.permissionmanager",
            "com.vivo.permissionmanager.activity.BgStartUpManagerActivity",
        ),
        ComponentName(
            "com.samsung.android.lool",
            "com.samsung.android.sm.ui.battery.BatteryActivity",
        ),
    )
    for (component in candidates) {
        try {
            context.startActivity(
                Intent().setComponent(component)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            )
            return "已打开厂商自启动/后台管理页，请允许本 App 自启动与后台运行"
        } catch (_: Exception) {
            // 下一个候选
        }
    }
    return try {
        context.startActivity(
            Intent(
                Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                Uri.parse("package:" + context.packageName),
            ),
        )
        "厂商页打不开，已打开应用详情；按上方说明手动允许自启动/后台运行"
    } catch (_: Exception) {
        "打不开系统设置，请按上方说明手动允许自启动/后台运行"
    }
}
