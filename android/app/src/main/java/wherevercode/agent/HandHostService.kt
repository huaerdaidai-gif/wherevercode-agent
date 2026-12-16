package wherevercode.agent

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import com.chaquo.python.Python
import com.chaquo.python.android.AndroidPlatform
import java.io.File
import wherevercode.agent.core.hand.HandDiagnostics
import wherevercode.agent.core.hand.HandRuntime

/**
 * P0: 本机当主机。Hand 在 App 前台服务里托管（Chaquopy 内嵌 Python），
 * Partial WakeLock 保 CPU，中继出站由 Hand 本体负责。
 * 诚实边界：前台服务不是 Doze 豁免，熄屏可用性以真机实测为准。
 *
 * 原生 Hand 阶段1：生命周期/health 统一报 HandRuntime，状态行/错误
 * 全显统一报 HandDiagnostics；30s 心跳供 health 新鲜度判定，服务
 * 销毁即停心跳（health 转 STOPPED/STALE，不假装常驻）。
 */
class HandHostService : Service() {

    private var wakeLock: PowerManager.WakeLock? = null
    private var generation: Long = 0L
    private val heartbeatHandler = Handler(Looper.getMainLooper())
    private val heartbeatRunnable = object : Runnable {
        override fun run() {
            if (HandRuntime.heartbeat(generation)) {
                heartbeatHandler.postDelayed(this, HEARTBEAT_INTERVAL_MS)
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        generation = HandRuntime.beginStart()
        val manager = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "本机主机", NotificationManager.IMPORTANCE_LOW),
        )
        val notification: Notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("WhereverCode 本机主机运行中")
            .setContentText("Hand 在本机托管，熄屏待命")
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .build()
        startForeground(NOTIFICATION_ID, notification)
        HandDiagnostics.recordForeground(true)
        val pm = getSystemService(POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "wherevercode:hand-host")
            .apply { setReferenceCounted(false); acquire() }
        HandDiagnostics.recordWakeLock(wakeLock?.isHeld == true)
        startHand()
    }

    private fun startHand() {
        val gen = generation
        Thread {
            try {
                if (!Python.isStarted()) Python.start(AndroidPlatform(applicationContext))
                val prefs = getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                val stateDir = File(filesDir, "hand-host").absolutePath
                Python.getInstance().getModule("hand_host").callAttr(
                    "start", stateDir,
                    prefs.getString("relay_addr", "") ?: "",
                    prefs.getString("relay_token", "") ?: "",
                )
                // 迟到成功（已被用户停止/新一代取代）由 generation 栅栏忽略。
                if (HandRuntime.markRunning(gen)) {
                    heartbeatHandler.removeCallbacks(heartbeatRunnable)
                    heartbeatHandler.postDelayed(heartbeatRunnable, HEARTBEAT_INTERVAL_MS)
                }
            } catch (e: Exception) {
                File(filesDir, "hand-host-error.txt").writeText(e.stackTraceToString())
                if (HandRuntime.markFailed(gen, e)) {
                    // 启动失败不留假常驻：放 WakeLock、撤前台通知、自停；
                    // FAILED 状态与错误全文保留在 HandRuntime/Diagnostics。
                    wakeLock?.let { if (it.isHeld) it.release() }
                    HandDiagnostics.recordWakeLock(false)
                    HandDiagnostics.recordForeground(false)
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    stopSelf()
                }
            }
        }.start()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int = START_STICKY

    override fun onDestroy() {
        heartbeatHandler.removeCallbacks(heartbeatRunnable)
        wakeLock?.let { if (it.isHeld) it.release() }
        HandDiagnostics.recordWakeLock(false)
        HandDiagnostics.recordForeground(false)
        // 用户停止时 phase 已是 USER_STOPPED，markStopped 不覆盖。
        HandRuntime.markStopped(generation)
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        private const val CHANNEL_ID = "wherevercode-hand-host"
        private const val NOTIFICATION_ID = 2
        const val PREFS = "hand_host"
        /** 与 HandRuntime.HEARTBEAT_STALE_MS(90s) 配套：30s 一拍。 */
        const val HEARTBEAT_INTERVAL_MS: Long = 30_000L
        /** 用户停止落盘键：重启不自动拉起（SPEC 存储与备份节）。 */
        const val KEY_USER_STOPPED = "user_stopped"
        const val KEY_ENABLED = "enabled"
    }
}
