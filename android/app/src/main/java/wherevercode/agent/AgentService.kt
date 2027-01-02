package wherevercode.agent

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.os.IBinder
import android.os.Handler
import android.os.Looper
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import wherevercode.agent.core.dispatch.McpDispatchRuntime
import wherevercode.agent.core.gateway.GatewayB2Runtime
import wherevercode.agent.core.webseat.DutyPowerState
import wherevercode.agent.core.webseat.KeepAliveGuard
import wherevercode.agent.core.webseat.WebSeatEngine
import wherevercode.agent.rustcore.RustRuntimeRules

/**
 * Foreground service: keeps the agent process in the foreground class while
 * the user switches away, so a long agent run is not frozen immediately.
 * While a seat is actually on duty it also holds a partial wake lock
 * (bounded by a timeout and renewed only while duty continues) so the
 * 15 s heartbeat can keep firing with the screen off instead of the
 * CPU sleeping and the seat going offline. With no duty seat the lock
 * is released. The duty lifecycle is
 * owned here, not by the Activity: Activity onPause (screen off)
 * keeps poll/answer and heartbeat running so duty seats really
 * claim mentions screen-off, while stopping
 * this service stops duty for real -- [onDestroy] cancels the
 * heartbeat loop, reports resting, then releases the wake lock.
 *
 * Honest limit (see android/README.md): this alone cannot promise "never
 * killed". Battery optimization and vendor (MIUI) background policy still
 * apply; the app asks the user to exempt it, and the probe reports the
 * current state. Screen-off standby is NOT_RUN on a real device until
 * verified there.
 */
class AgentService : Service() {

    private var wakeLock: PowerManager.WakeLock? = null
    private val keepAlive = KeepAliveGuard(
        acquire = {
            val pm = getSystemService(POWER_SERVICE) as PowerManager
            wakeLock = pm.newWakeLock(
                PowerManager.PARTIAL_WAKE_LOCK, "wherevercode:seat-duty",
            ).apply { setReferenceCounted(false); acquire(WAKE_LOCK_TIMEOUT_MS) }
        },
        release = {
            wakeLock?.let { if (it.isHeld) it.release() }
            wakeLock = null
        },
    )

    override fun onCreate() {
        super.onCreate()
        val manager = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        val channel = NotificationChannel(
            CHANNEL_ID, "Agent 运行中", NotificationManager.IMPORTANCE_LOW,
        )
        manager.createNotificationChannel(channel)
        val notification: Notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("WhereverCode Agent 运行中")
            .setContentText("Agent 后台运行中")
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .build()
        // 352: specialUse FGS type (Android 14+ requires a
        // declared type; manifest carries the subtype
        // property). Older runtimes keep the two-arg call.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(
                NOTIFICATION_ID, notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE,
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
        DutyPowerState.fgsRunning = true
        // Wake lock is duty-bound, not service-bound: the periodic
        // check acquires/renews it only while a duty seat exists.
        dutyCheckHandler.post(dutyCheck)
        McpDispatchRuntime.restore(applicationContext)
        // B2 网关宿主：本 specialUse FGS 同进程托管（开关默认关，
        // 关时不启动代理/锁；开时恢复代理+覆盖，失败 fail-closed）。
        // Whole Rust runtime session: root injected from filesDir
        // (filesDir/wc-runtime, no tmpdir fallback); open eagerly
        // and read status once. No verdict -> legacy paths only.
        RustRuntimeRules.init(applicationContext)
        RustRuntimeRules.status()
        GatewayB2Runtime.init(applicationContext)
        if (GatewayB2Runtime.isEnabled()) {
            GatewayB2Runtime.ensureApplied { }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        refreshWakeLock()
        return START_STICKY
    }

    private val dutyCheckHandler = Handler(Looper.getMainLooper())
    private val dutyCheck = object : Runnable {
        override fun run() {
            refreshWakeLock()
            dutyCheckHandler.postDelayed(this, DUTY_CHECK_MS)
        }
    }

    private fun refreshWakeLock() {
        if (WebSeatEngine.hasDutySeatFromService()) {
            // Renew the bounded lock before it can expire; duty
            // ending stops renewal and releases it on the next check.
            if (keepAlive.held) keepAlive.renew() else keepAlive.start()
        } else {
            keepAlive.stop()
        }
        // Publish after acquire/renew/stop so the first
        // duty check never reports a lagging 0.
        DutyPowerState.dutyWakeLockHeld =
            wakeLock?.isHeld == true || keepAlive.held
    }

    override fun onDestroy() {
        // Stop duty before releasing the wake lock: cancel the
        // heartbeat loop and report resting while the CPU is
        // still held awake, then release the lock exactly once.
        dutyCheckHandler.removeCallbacks(dutyCheck)
        WebSeatEngine.stopDutyFromService()
        keepAlive.stop()
        DutyPowerState.dutyWakeLockHeld = false
        DutyPowerState.fgsRunning = false
        stopForeground(STOP_FOREGROUND_REMOVE)
        GatewayB2Runtime.stop()
        McpDispatchRuntime.stop()
        RustRuntimeRules.close()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        private const val CHANNEL_ID = "wherevercode-agent"
        private const val NOTIFICATION_ID = 1
        private const val DUTY_CHECK_MS = 30_000L
        private const val WAKE_LOCK_TIMEOUT_MS = 90_000L
    }
}
