package wherevercode.agent

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.IBinder
import android.net.wifi.WifiManager
import android.os.PowerManager
import android.os.Process
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import com.chaquo.python.Python
import com.chaquo.python.android.AndroidPlatform
import java.io.File

/**
 * P0: 本机当主机。Hand 在 App 前台服务里托管（Chaquopy 内嵌 Python），
 * Partial WakeLock 保 CPU，中继出站由 Hand 本体负责。
 * 诚实边界：前台服务不是 Doze 豁免，熄屏可用性以真机实测为准。
 */
class HandHostService : Service() {

    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null

    override fun onCreate() {
        super.onCreate()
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
        val pm = getSystemService(POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "wherevercode:hand-host")
            .apply { setReferenceCounted(false); acquire() }
        val wifi = applicationContext.getSystemService(WIFI_SERVICE) as WifiManager
        wifiLock = wifi.createWifiLock(WifiManager.WIFI_MODE_FULL_LOW_LATENCY, "wherevercode:hand-host")
            .apply { setReferenceCounted(false); acquire() }
        startHand()
        startHeartbeat()
    }

    private fun startHeartbeat() {
        if (!heartbeatRunning.compareAndSet(false, true)) return
        Thread {
            val file = File(getExternalFilesDir(null) ?: filesDir, "hand-host-heartbeat-kotlin.log")
            try {
                file.appendText("session pid=" + Process.myPid() + " t=" + System.currentTimeMillis() + "\n")
            } catch (_: Exception) { }
            while (heartbeatRunning.get()) {
                try {
                    val raw = try { File("/proc/self/stat").readText() } catch (_: Exception) { "" }
                    val stat = raw.substringAfterLast(") ").split(" ")
                    val line = "t=" + System.currentTimeMillis() +
                        " elapsed=" + SystemClock.elapsedRealtime() +
                        " uptime=" + SystemClock.uptimeMillis() +
                        " pid=" + Process.myPid() +
                        " utime=" + (stat.getOrNull(11) ?: "?") +
                        " stime=" + (stat.getOrNull(12) ?: "?") +
                        " wake=" + (wakeLock?.isHeld ?: false) +
                        " wifi=" + (wifiLock?.isHeld ?: false) +
                        " screen=" + (getSystemService(POWER_SERVICE) as PowerManager).isInteractive +
                        " doze=" + (getSystemService(POWER_SERVICE) as PowerManager).isDeviceIdleMode + "\n"
                    if (file.length() > 5_000_000) file.renameTo(File(file.path + ".1"))
                    file.appendText(line)
                } catch (_: Exception) { }
                Thread.sleep(1000)
            }
        }.start()
    }

    private fun startHand() {
        Thread {
            try {
                if (!Python.isStarted()) Python.start(AndroidPlatform(applicationContext))
                val prefs = getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                val stateDir = File(filesDir, "hand-host").absolutePath
                Python.getInstance().getModule("hand_host").callAttr(
                    "start", stateDir,
                    prefs.getString("relay_addr", "") ?: "",
                    prefs.getString("relay_token", "") ?: "",
                    (getExternalFilesDir(null) ?: filesDir).absolutePath,
                )
            } catch (e: Exception) {
                File(filesDir, "hand-host-error.txt").writeText(e.toString())
            }
        }.start()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int = START_STICKY

    override fun onDestroy() {
        heartbeatRunning.set(false)
        wakeLock?.let { if (it.isHeld) it.release() }
        wifiLock?.let { if (it.isHeld) it.release() }
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        val heartbeatRunning = java.util.concurrent.atomic.AtomicBoolean(false)
        private const val CHANNEL_ID = "wherevercode-hand-host"
        private const val NOTIFICATION_ID = 2
        const val PREFS = "hand_host"
    }
}
