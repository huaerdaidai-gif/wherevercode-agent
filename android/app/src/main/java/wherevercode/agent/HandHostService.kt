package wherevercode.agent

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.IBinder
import android.os.PowerManager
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
        startHand()
    }

    private fun startHand() {
        Thread {
            try {
                if (!Python.isStarted()) Python.start(AndroidPlatform(applicationContext))
                val prefs = getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                val stateDir = File(filesDir, "hand-host").absolutePath
                // P3: extract bundled musl shim for opencode; hand_host
                // downloads/verifies the binary and registers it for ACP.
                val shimDir = File(filesDir, "p3-shim").apply { mkdirs() }
                for (name in listOf("ld-musl-aarch64.so.1", "libstdc++.so.6", "libgcc_s.so.1")) {
                    val dst = File(shimDir, name)
                    assets.open("p3/$name").use { input ->
                        val bytes = input.readBytes()
                        require(bytes.isNotEmpty()) { "p3 shim asset empty: $name" }
                        if (!dst.exists() || dst.length() != bytes.size.toLong()) {
                            dst.writeBytes(bytes)
                        }
                    }
                    dst.setExecutable(true, false)
                }
                Python.getInstance().getModule("hand_host").callAttr(
                    "start", stateDir,
                    prefs.getString("relay_addr", "") ?: "",
                    prefs.getString("relay_token", "") ?: "",
                    shimDir.absolutePath,
                    File(filesDir, "p3-import.tar.gz")
                        .takeIf { it.exists() && it.length() > 0 }
                        ?.absolutePath ?: "",
                )
            } catch (e: Exception) {
                File(filesDir, "hand-host-error.txt").writeText(e.toString())
            }
        }.start()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int = START_STICKY

    override fun onDestroy() {
        wakeLock?.let { if (it.isHeld) it.release() }
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        private const val CHANNEL_ID = "wherevercode-hand-host"
        private const val NOTIFICATION_ID = 2
        const val PREFS = "hand_host"
    }
}
