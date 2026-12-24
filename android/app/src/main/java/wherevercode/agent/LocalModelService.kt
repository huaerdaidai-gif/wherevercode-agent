// WhereverCode Agent — Android
//
// 本地模型席 B：常驻判断前台服务。
//
// 开关开（设置页 LocalModelActivity）才启动：前台通知常驻、
// 把 App models 目录的启用模型经 llama.cpp 加载进内存闲置
// （不推理）；判断走 LocalModelJudgeApi，判断时才临时持
// WakeLock。开关关/服务销毁即释放权重内存。用户关过开关
// 落盘 user_stopped，开机不自动拉起（BootReceiver 只认
// enabled 且未 user_stopped）。
//
// 诚实边界：前台服务不是 Doze/厂商后台策略豁免，熄屏保活
// 以真机实测为准（NOT_RUN）；native 库未打包时运行时如实
// 报 UNAVAILABLE，判断等待，不假装常驻模型已就绪。

package wherevercode.agent

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import java.io.File
import wherevercode.agent.core.localmodel.GgufHeader
import wherevercode.agent.core.localmodel.LlamaRuntimeState
import wherevercode.agent.core.localmodel.LocalModelJudgeApi
import wherevercode.agent.core.localmodel.LocalModelState
import wherevercode.agent.core.localmodel.LocalModelStore
import wherevercode.agent.core.localmodel.NativeLlamaRuntime

class LocalModelService : Service() {

    private val runtime = NativeLlamaRuntime()
    @Volatile private var destroyed: Boolean = false

    override fun onCreate() {
        super.onCreate()
        // startForegroundService 拉起时必须先进前台，再判断是否该停，
        // 否则系统按未及时 startForeground 杀进程报错。
        startForegroundWith(notification("本地模型判断服务启动中"))
        if (!isEnabled(this)) {
            stopSelf()
            return
        }
        LocalModelState.serviceRunning = true
        LocalModelJudgeApi.runtime = runtime
        loadEnabledModelAsync()
    }

    override fun onStartCommand(
        intent: Intent?,
        flags: Int,
        startId: Int,
    ): Int {
        if (!isEnabled(this)) {
            stopSelf()
            return START_NOT_STICKY
        }
        if (intent?.action == ACTION_RELOAD_MODEL) loadEnabledModelAsync()
        return START_STICKY
    }

    override fun onDestroy() {
        destroyed = true
        LocalModelJudgeApi.runtime = null
        runtime.close() // 释放权重内存
        LocalModelState.serviceRunning = false
        LocalModelState.resetRuntime()
        stopForeground(STOP_FOREGROUND_REMOVE)
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun loadEnabledModelAsync() {
        Thread({
            val modelsDir = File(filesDir, LocalModelStore.MODELS_DIR_NAME)
            modelsDir.mkdirs()
            val resolution = LocalModelStore.resolveEnabledModel(modelsDir)
            val file = resolution.file
            if (file == null) {
                runtime.close()
                LocalModelState.modelName = null
                LocalModelState.modelReason = resolution.reason
                LocalModelState.runtimeState = runtime.state
                LocalModelState.runtimeError = runtime.lastError
                updateNotification("本地模型：无启用模型（${resolution.reason}），判断等待")
                return@Thread
            }
            if (GgufHeader.parse(file) == null) {
                runtime.close()
                LocalModelState.modelName = file.name
                LocalModelState.modelReason = "gguf_header_invalid"
                LocalModelState.runtimeState = LlamaRuntimeState.LOAD_FAILED
                LocalModelState.runtimeError = "gguf_header_invalid: ${file.name}"
                updateNotification("本地模型：${file.name} GGUF 头不合格，判断等待")
                return@Thread
            }
            LocalModelState.modelName = file.name
            LocalModelState.modelReason = "ok"
            LocalModelState.runtimeState = LlamaRuntimeState.LOADING
            val loaded = runtime.load(file) // 权重进内存闲置，不推理
            if (destroyed) {
                runtime.close()
                return@Thread
            }
            LocalModelState.runtimeState = runtime.state
            LocalModelState.runtimeError = runtime.lastError
            updateNotification(
                if (loaded) {
                    "本地模型：${file.name} 已加载闲置，等待判断"
                } else {
                    "本地模型：${file.name} 未加载（${runtime.lastError}），判断等待"
                },
            )
        }, "local-model-load").apply { isDaemon = true }.start()
    }

    private fun notification(text: String): Notification =
        NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("WhereverCode 本地模型判断")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setOngoing(true)
            .build()

    private fun startForegroundWith(notification: Notification) {
        val manager =
            getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        manager.createNotificationChannel(
            NotificationChannel(
                CHANNEL_ID, "本地模型判断", NotificationManager.IMPORTANCE_LOW,
            ),
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(
                NOTIFICATION_ID, notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE,
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun updateNotification(text: String) {
        if (destroyed) return
        val manager =
            getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        runCatching { manager.notify(NOTIFICATION_ID, notification(text)) }
    }

    companion object {
        const val PREFS: String = "local_model"
        const val KEY_ENABLED: String = "enabled"
        const val KEY_USER_STOPPED: String = "user_stopped"
        const val ACTION_RELOAD_MODEL: String =
            "wherevercode.agent.localmodel.RELOAD_MODEL"

        private const val CHANNEL_ID: String = "wherevercode-local-model"
        private const val NOTIFICATION_ID: Int = 41

        fun isEnabled(context: Context): Boolean {
            val prefs = context.getSharedPreferences(PREFS, MODE_PRIVATE)
            return prefs.getBoolean(KEY_ENABLED, false) &&
                !prefs.getBoolean(KEY_USER_STOPPED, false)
        }

        /**
         * App 开关：落盘 + 启停服务。关=用户停止（开机不拉起）且
         * 服务销毁释放权重；开=清停止标记并启动（后台启动被系统
         * 拒绝时返回错误说明，不假装已开）。
         */
        fun setEnabled(context: Context, on: Boolean): String? {
            context.getSharedPreferences(PREFS, MODE_PRIVATE).edit()
                .putBoolean(KEY_ENABLED, on)
                .putBoolean(KEY_USER_STOPPED, !on)
                .apply()
            return try {
                if (on) {
                    val intent = Intent(context, LocalModelService::class.java)
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                        context.startForegroundService(intent)
                    } else {
                        context.startService(intent)
                    }
                } else {
                    context.stopService(
                        Intent(context, LocalModelService::class.java),
                    )
                }
                null
            } catch (e: Exception) {
                "服务${if (on) "启动" else "停止"}失败：${e.message}"
            }
        }

        /** 模型下载/启用标记变更后重读 models 目录（服务未开则无操作）。 */
        fun requestReload(context: Context) {
            if (!isEnabled(context)) return
            runCatching {
                context.startService(
                    Intent(context, LocalModelService::class.java)
                        .setAction(ACTION_RELOAD_MODEL),
                )
            }
        }
    }
}
