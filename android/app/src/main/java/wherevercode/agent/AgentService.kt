package wherevercode.agent

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import wherevercode.agent.core.dispatch.McpDispatchRuntime
import wherevercode.agent.core.webseat.KeepAliveGuard
import wherevercode.agent.core.webseat.WebSeatEngine

/**
 * Foreground service: keeps the agent process in the foreground class while
 * the user switches away, so a long agent run is not frozen immediately.
 * While the service runs it also holds a partial wake lock so the duty
 * seat's 15 s heartbeat keeps firing with the screen off instead of the
 * CPU sleeping and the seat going offline. The heartbeat lifecycle is
 * owned here, not by the Activity: Activity onPause pauses only the
 * WebView poll loop (WebSeatEngine.onHostBackground), while stopping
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
            ).apply { setReferenceCounted(false); acquire() }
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
            .setContentText("当值席位待命 / 运行中，熄屏保活已开启")
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .build()
        startForeground(NOTIFICATION_ID, notification)
        // Screen-off keep-alive: partial wake lock for the duty
        // heartbeat; released on destroy, never leaked.
        keepAlive.start()
        McpDispatchRuntime.restore(applicationContext)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Keep the service (and its wake lock) until explicitly stopped.
        keepAlive.start()
        return START_STICKY
    }

    override fun onDestroy() {
        // Stop duty before releasing the wake lock: cancel the
        // heartbeat loop and report resting while the CPU is
        // still held awake, then release the lock exactly once.
        WebSeatEngine.stopDutyFromService()
        keepAlive.stop()
        stopForeground(STOP_FOREGROUND_REMOVE)
        McpDispatchRuntime.stop()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        private const val CHANNEL_ID = "wherevercode-agent"
        private const val NOTIFICATION_ID = 1
    }
}
