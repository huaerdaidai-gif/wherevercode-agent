package wherevercode.agent

import android.app.ActivityManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import android.net.wifi.WifiManager
import android.os.PowerManager
import android.os.Process
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import com.chaquo.python.Python
import com.chaquo.python.android.AndroidPlatform
import java.io.File
import java.util.UUID

/**
 * P0: 本机当主机。Hand 在 App 前台服务里托管（Chaquopy 内嵌 Python），
 * Partial WakeLock 保 CPU，中继出站由 Hand 本体负责。
 * 诚实边界：前台服务不是 Doze 豁免，熄屏可用性以真机实测为准。
 */
class HandHostService : Service() {

    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private val sessionId: String get() = processSessionId

    private fun logDir(): File = getExternalFilesDir(null) ?: filesDir

    private fun marker(event: String) {
        try {
            File(logDir(), "hand-host-events.log").appendText(
                "event=" + event + " session_id=" + sessionId +
                    " pid=" + Process.myPid() + " t=" + System.currentTimeMillis() + "\n",
            )
        } catch (_: Exception) { }
    }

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
        wifiLock = wifi.createWifiLock(
                if (Build.VERSION.SDK_INT >= 29) WifiManager.WIFI_MODE_FULL_LOW_LATENCY
                else WifiManager.WIFI_MODE_FULL_HIGH_PERF,
                "wherevercode:hand-host")
            .apply { setReferenceCounted(false); acquire() }
        marker("onCreate dir=" + logDir().absolutePath)
        startHand()
        startHeartbeat()
    }

    private fun startHeartbeat() {
        if (!heartbeatRunning.compareAndSet(false, true)) return
        val generation = heartbeatGeneration.incrementAndGet()
        Thread {
            val file = File(logDir(), "hand-host-heartbeat-kotlin.log")
            val events = File(logDir(), "hand-host-events.log")
            try {
                events.appendText(
                    "session src=kt session_id=" + sessionId + " pid=" + Process.myPid() +
                        " t=" + System.currentTimeMillis() + " dir=" + logDir().absolutePath + "\n",
                )
            } catch (_: Throwable) { }
            try {
                events.appendText(envInfo() + "\n")
            } catch (_: Throwable) { }
            try {
                if (Build.VERSION.SDK_INT >= 30) {
                    val am = getSystemService(ACTIVITY_SERVICE) as ActivityManager
                    for (info in am.getHistoricalProcessExitReasons(packageName, 0, 3)) {
                        events.appendText(
                            "prev_exit reason=" + info.reason + " status=" + info.status +
                                " t=" + info.timestamp + " desc=" + (info.description ?: "") + "\n",
                        )
                    }
                }
            } catch (_: Throwable) { }
            var beats = 0
            var logFailures = 0
            var lastOk = 0L
            while (heartbeatRunning.get() && heartbeatGeneration.get() == generation) {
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
                        " doze=" + (getSystemService(POWER_SERVICE) as PowerManager).isDeviceIdleMode +
                        " kt_log_failures=" + logFailures + " kt_last_ok=" + lastOk + "\n"
                    if (file.length() > 5_000_000) {
                        val old = File(file.path + ".1")
                        if (old.exists()) old.delete()
                        if (!file.renameTo(old)) file.writeText("")
                    }
                    file.appendText(line)
                    lastOk = System.currentTimeMillis()
                    beats++
                    if (beats % 300 == 0) {
                        try { events.appendText(envInfo() + "\n") } catch (_: Throwable) { }
                    }
                } catch (_: Exception) { logFailures++ }
                try {
                    Thread.sleep(1000)
                } catch (_: InterruptedException) {
                    break
                }
            }
        }.start()
    }

    private fun envInfo(): String {
        val pm = getSystemService(POWER_SERVICE) as PowerManager
        val am = getSystemService(ACTIVITY_SERVICE) as ActivityManager
        val version = try {
            packageManager.getPackageInfo(packageName, 0).versionName
        } catch (_: Exception) { "?" }
        val standby = if (Build.VERSION.SDK_INT >= 28) {
            try {
                (getSystemService("usagestats") as android.app.usage.UsageStatsManager).appStandbyBucket
            } catch (_: Throwable) { -1 }
        } else { -1 }
        val battery = getSystemService(BATTERY_SERVICE) as android.os.BatteryManager
        val cm = getSystemService(CONNECTIVITY_SERVICE) as android.net.ConnectivityManager
        val caps = cm.getNetworkCapabilities(cm.activeNetwork)
        val net = when {
            caps == null -> "none"
            caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI) -> "wifi"
            caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_CELLULAR) -> "cellular"
            else -> "other"
        }
        return "env session_id=" + sessionId +
            " model=" + Build.MANUFACTURER + "/" + Build.MODEL +
            " sdk=" + Build.VERSION.SDK_INT +
            " fingerprint=" + Build.FINGERPRINT +
            " version=" + version +
            " battery_whitelist=" + pm.isIgnoringBatteryOptimizations(packageName) +
            " power_save=" + pm.isPowerSaveMode +
            " bg_restricted=" + (if (Build.VERSION.SDK_INT >= 28) am.isBackgroundRestricted else false) +
            " standby_bucket=" + standby +
            " net=" + net +
            " battery_pct=" + battery.getIntProperty(android.os.BatteryManager.BATTERY_PROPERTY_CAPACITY) +
            " charging=" + battery.isCharging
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
                    logDir().absolutePath,
                    sessionId,
                )
            } catch (e: Throwable) {
                val text = "error t=" + System.currentTimeMillis() +
                    " session_id=" + sessionId + "\n" + e.toString() + "\n"
                try {
                    File(filesDir, "hand-host-error.txt").appendText(text)
                } catch (_: Exception) { }
                try {
                    File(logDir(), "hand-host-error.txt").appendText(text)
                } catch (_: Exception) { }
            }
        }.start()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        marker("onStartCommand intent_null=" + (intent == null) + " flags=" + flags)
        return START_STICKY
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        marker("onTaskRemoved")
        super.onTaskRemoved(rootIntent)
    }

    override fun onTrimMemory(level: Int) {
        marker("onTrimMemory level=" + level)
        super.onTrimMemory(level)
    }

    override fun onDestroy() {
        marker("onDestroy")
        heartbeatGeneration.incrementAndGet()
        heartbeatRunning.set(false)
        wakeLock?.let { if (it.isHeld) it.release() }
        wifiLock?.let { if (it.isHeld) it.release() }
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        val heartbeatRunning = java.util.concurrent.atomic.AtomicBoolean(false)
        val heartbeatGeneration = java.util.concurrent.atomic.AtomicInteger(0)
        val processSessionId: String = UUID.randomUUID().toString()
        private const val CHANNEL_ID = "wherevercode-hand-host"
        private const val NOTIFICATION_ID = 2
        const val PREFS = "hand_host"
    }
}
