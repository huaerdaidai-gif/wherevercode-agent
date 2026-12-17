package wherevercode.agent

import android.app.ActivityManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Build
import android.net.wifi.WifiManager
import android.os.PowerManager
import android.os.Process
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import java.io.File
import wherevercode.agent.core.hand.HandDiagnostics
import wherevercode.agent.core.hand.HandRuntime
import wherevercode.agent.core.hand.NativeHandServer
import wherevercode.agent.core.hand.P3Native
import wherevercode.agent.core.screenleg.ScreenLegHost
import wherevercode.agent.brain.BrainKeyStore
import wherevercode.agent.models.ModelConfigStore
import java.util.UUID

/**
 * P0: 本机当主机。Hand 在 App 前台服务里原生托管（NativeHandServer + P3Native，无 Python），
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
        val gen = generation
        Thread {
            try {
                val shimDir = ensureShim(this)
                val stateDir = File(filesDir, "hand-host").apply { mkdirs() }
                val server = NativeHandServer(stateDir, screenHandler = { action, args -> ScreenLegHost.handle(action, args) }, onRelayConfig = { addr, secret ->
                    getSharedPreferences(PREFS, MODE_PRIVATE).edit()
                        .putString("relay_addr", addr)
                        .putString("relay_token", secret)
                        .apply()
                }, opencodeEnvProvider = {
                    // Inject the App model page's current provider into
                    // sandbox opencode (315: empty {} config hung the
                    // prompt). Key stays in Keystore; only env carries
                    // it into the child process, never a file.
                    try {
                        val store = ModelConfigStore(applicationContext)
                        val entry = store.currentModelId()
                            ?.let { store.getEntry(it) }
                            ?: store.listEntries().firstOrNull {
                                !it.baseUrl.isNullOrBlank() &&
                                    it.model.isNotBlank() &&
                                    !it.authRef.isNullOrBlank()
                            }
                        val base = entry?.baseUrl
                        val model = entry?.model
                        val ref = entry?.authRef
                        if (!base.isNullOrBlank() && !model.isNullOrBlank() &&
                            !ref.isNullOrBlank()) {
                            val key = BrainKeyStore(applicationContext)
                                .getSecret(ref)
                            if (!key.isNullOrBlank()) {
                                P3Native.opencodeProviderEnv(base, model, key)
                            } else devEcoFallbackEnv()
                        } else devEcoFallbackEnv()
                    } catch (_: Exception) { emptyMap() }
                })
                server.getOrCreatePairCode()
                nativeServer = server
                server.start()
                val prefs = getSharedPreferences(PREFS, MODE_PRIVATE)
                val relayAddr = prefs.getString("relay_addr", "").orEmpty()
                val relayToken = prefs.getString("relay_token", "").orEmpty()
                server.setRelay(relayAddr, relayToken)
                writeHostStatus(server, relayAddr, relayToken.isNotBlank())
                // P3 prepare in background: download/import failure is
                // recorded in p3-status.json, never blocks Hand itself.
                Thread {
                    try {
                        val importFile = File(filesDir, "p3-import.tar.gz")
                        P3Native.prepare(
                            stateDir, shimDir,
                            tarball = if (importFile.exists() && importFile.length() > 0)
                                importFile else null,
                        )
                        if (importFile.exists()) importFile.delete()
                        File(stateDir, "p3-error.txt").delete()
                    } catch (e: Throwable) {
                        try {
                            File(stateDir, "p3-error.txt")
                                .writeText("p3 opencode prepare failed: $e")
                        } catch (_: Exception) { }
                    }
                }.apply { isDaemon = true; name = "p3-prepare"; start() }
                // Status refresh loop: relay registration truth, pair code.
                Thread {
                    while (nativeServer === server && server.isRunning()) {
                        Thread.sleep(5000)
                        writeHostStatus(server, server.relayAddress, server.relayHasSecret())
                    }
                }.apply { isDaemon = true; name = "hand-host-status"; start() }
                if (HandRuntime.markRunning(gen)) {
                    heartbeatHandler.removeCallbacks(heartbeatRunnable)
                    heartbeatHandler.postDelayed(heartbeatRunnable, HEARTBEAT_INTERVAL_MS)
                }
            } catch (e: Throwable) {
                val text = "error t=" + System.currentTimeMillis() +
                    " session_id=" + sessionId + "\n" + e.stackTraceToString() + "\n"
                try {
                    File(filesDir, "hand-host-error.txt").appendText(text)
                } catch (_: Exception) { }
                try {
                    File(logDir(), "hand-host-error.txt").appendText(text)
                } catch (_: Exception) { }
                if (HandRuntime.markFailed(gen, e)) {
                    wakeLock?.let { if (it.isHeld) it.release() }
                    wifiLock?.let { if (it.isHeld) it.release() }
                    HandDiagnostics.recordWakeLock(false)
                    HandDiagnostics.recordForeground(false)
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    stopSelf()
                }
            }
        }.start()
    }

    private fun writeHostStatus(server: NativeHandServer, relayAddr: String, hasSecret: Boolean) {
        val relayState = when {
            relayAddr.isBlank() -> "relay_state=off"
            !hasSecret -> "relay_state=missing_secret last_error=" +
                server.relayLastError().replace("\n", " ").take(200)
            server.relayRegistered() -> "relay_state=registered"
            else -> "relay_state=not_registered last_error=" +
                server.relayLastError().replace("\n", " ").take(200)
                    .ifEmpty { "none_yet" }
        }
        val pair = server.pairCodeInfo()
        val pairText = if (pair.optString("status") == "ACTIVE") {
            "pair_code=" + pair.optString("code")
        } else "pair_code=none"
        val base = "relay=" + relayAddr.ifEmpty { "none" } +
            " secret" + "=" + (if (hasSecret) "set" else "empty") +
            " status=running " + relayState +
            " t=" + System.currentTimeMillis() +
            " hand_alive=" + (if (server.isRunning()) 1 else 0) +
            " agents_count=" + server.agents().length()
        try {
            File(filesDir, "hand-host-status.txt").writeText(base + " " + pairText + "\n")
        } catch (_: Exception) { }
        try {
            if (logDir().absolutePath != filesDir.absolutePath) {
                File(logDir(), "hand-host-status.txt").writeText(base + "\n")
            }
        } catch (_: Exception) { }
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
        heartbeatHandler.removeCallbacks(heartbeatRunnable)
        wakeLock?.let { if (it.isHeld) it.release() }
        HandDiagnostics.recordWakeLock(false)
        HandDiagnostics.recordForeground(false)
        // 用户停止时 phase 已是 USER_STOPPED，markStopped 不覆盖。
        HandRuntime.markStopped(generation)
        marker("onDestroy")
        nativeServer?.stop()
        nativeServer = null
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
        @Volatile var nativeServer: NativeHandServer? = null
        private const val CHANNEL_ID = "wherevercode-hand-host"
        private const val NOTIFICATION_ID = 2
        const val PREFS = "hand_host"
        /** 与 HandRuntime.HEARTBEAT_STALE_MS(90s) 配套：30s 一拍。 */
        const val HEARTBEAT_INTERVAL_MS: Long = 30_000L
        /** 用户停止落盘键：重启不自动拉起（SPEC 存储与备份节）。 */
        const val KEY_USER_STOPPED = "user_stopped"
        const val KEY_ENABLED = "enabled"

        /** Extract+verify bundled musl shim; returns shim dir. */
        fun ensureShim(context: Context): File {
        val shimDir = File(context.filesDir, "p3-shim").apply { mkdirs() }
        // Pinned shim hashes: verify on every start; corrupt or
        // missing copies restore from assets via temp+verify+
        // atomic rename, never trusted by size alone.
        val shimSha256 = mapOf(
            "ld-musl-aarch64.so.1" to "44647d7cfa8cceb2ed06ff43b8bcde6c2e6a960ae4d1ca25f010d5b4f4bfe870",
            "libstdc++.so.6" to "b626ff6f60950cddabc0c71ee4c92fb09a15f6874802fd37f4515696752dbfb9",
            "libgcc_s.so.1" to "69c45f16064b7b61b9a3d64c37395d13368a8fe719745d49e9508ec650fea971",
            // LD_PRELOAD spawn-rewrite shim: ACP private-server
            // re-exec fix (see p3_opencode.py / execshim.c).
            "execshim.so" to "c5fe2bab2a689ec789d87e8f16960e86bb7beca33a34da68a12a27544052d8bc",
        )
        fun sha256(f: File): String =
            java.security.MessageDigest.getInstance("SHA-256")
                .digest(f.readBytes())
                .joinToString("") { "%02x".format(it) }
        for ((name, want) in shimSha256) {
            val dst = File(shimDir, name)
            if (!dst.exists() || sha256(dst) != want) {
                val tmp = File(shimDir, "$name.tmp")
                context.assets.open("p3/$name").use { input ->
                    tmp.outputStream().use { input.copyTo(it) }
                }
                require(tmp.length() > 0 && sha256(tmp) == want) {
                    "p3 shim asset sha256 mismatch: $name"
                }
                tmp.setExecutable(true, false)
                check(tmp.renameTo(dst)) { "p3 shim restore failed: $name" }
            }
            dst.setExecutable(true, false)
        }
            return shimDir
        }

        /**
         * P3 import/download/extract trigger callable any time.
         * 308 root cause: stop/startService never stops the Python
         * hand_host thread and start() early-returns while it lives,
         * so imported tarballs were never extracted. Call prepare_p3
         * directly instead of restarting the service.
         */
        fun prepareP3(context: Context, onDone: (String) -> Unit) {
            Thread {
                val result = try {
                    val shimDir = ensureShim(context)
                    val stateDir = File(context.filesDir, "hand-host")
                        .apply { mkdirs() }
                    val importFile = File(context.filesDir, "p3-import.tar.gz")
                    P3Native.prepare(
                        stateDir, shimDir,
                        tarball = if (importFile.exists() && importFile.length() > 0)
                            importFile else null,
                    )
                    if (importFile.exists()) importFile.delete()
                    File(stateDir, "p3-error.txt").delete()
                    "ready"
                } catch (e: Throwable) {
                    try {
                        val stateDir = File(context.filesDir, "hand-host")
                            .apply { mkdirs() }
                        File(stateDir, "p3-error.txt")
                            .writeText("p3 opencode prepare failed: $e")
                    } catch (_: Exception) { }
                    "error: $e"
                }
                onDone(result)
            }.start()
        }
    }

    /**
     * Huawei DevEco proxy runs in the K70 Termux container on the same
     * loopback (127.0.0.1:17128/v2, GLM-5.3-DevEco): sandbox opencode
     * shares the loopback, so inject it when the model page has no
     * usable entry. If the proxy is down the prompt fails with a real
     * error frame instead of hanging on an empty config.
     */
    private fun devEcoFallbackEnv(): Map<String, String> =
        P3Native.opencodeProviderEnv(
            "http://127.0.0.1:17128/v2", "GLM-5.3-DevEco", "deveco-local")
}
