// WhereverCode Agent — Android
//
// 本地模型席 B：开机自启。只认用户开关（enabled 且未
// user_stopped）；厂商自启动策略仍可能拦下，设置页有引导，
// 状态行如实显示服务是否真的在跑，不假装已常驻。

package wherevercode.agent.core.localmodel

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import wherevercode.agent.LocalModelService

class LocalModelBootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != Intent.ACTION_BOOT_COMPLETED) return
        if (!LocalModelService.isEnabled(context)) return
        runCatching {
            val service = Intent(context, LocalModelService::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(service)
            } else {
                context.startService(service)
            }
        }
    }
}
