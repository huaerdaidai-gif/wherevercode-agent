// WhereverCode Agent — Android
//
// 网页版 Agent 席位（chat 模式）：与 iOS 同构（方案便签 №21，
// 2026-11-28 Funk 定标）。席位住在 App 内嵌浏览器里，用户在官网
// 页面里登录自己的账号（密码只输在官网页面，App 不经手），App
// 打开时席位在线、被 @ 即应声；App 关了席位休息，界面如实标明。
//
// 本文件：站点目录、席位记录与存储、触发闸（纯函数）、Claude 驱
// 动的页面脚本、回复分片。频道轮询与回帖在 WebSeatEngine.kt。
//
// 触发纪律与 Mac 上的网页腿桥一致（Funk 2026-11-28 立规）：席位
// 之间可以交流，但必须带 @——@ 相当于按门铃，谁按都算数；不带 @
// 的消息只有机主发的能触发（私聊与话题内跟进），其他席位不带 @
// 的发言永不触发，杜绝机器人互接话。
//
// 与 iOS 的平台差：Android WebView 没有按席位隔离的浏览器数据
// 存储，登录态是 App 内全局共享的 Cookie——v1 只有一个站点一个
// 席位，不构成问题；多席位同站时如实共用登录，不假装隔离。

package wherevercode.agent.core.webseat

import android.app.AlarmManager
import android.app.usage.UsageStatsManager
import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import wherevercode.agent.core.agent.AgentSecretStore

/** 一个网页席位站点。驱动按站点写死一小段页面脚本；加站点 = 加一条目录 + 一份脚本。 */
data class WebSeatSite(
    val driverId: String,
    val shortName: String,
    val displayName: String,
    val homeUrl: String,
    /** 频道里能叫到这个席位的 @ 写法。 */
    val mentionHandles: List<String>,
    /** 席位在平台上发帖用的 Agent 编号（平台上须已存在；令牌由 App 用机主凭证签发）。 */
    val platformAgentId: String,
) {
    companion object {
        val CLAUDE = WebSeatSite(
            driverId = "claude-web",
            shortName = "Claude",
            displayName = "Claude",
            homeUrl = "https://claude.ai/new",
            mentionHandles = listOf(
                "@Claude", "@Claude（网页版）", "@Claude(网页版)",
                "@claude-web", "@所有人",
            ),
            platformAgentId = "claude-web",
        )

        val ALL: List<WebSeatSite> = listOf(CLAUDE)

        fun site(driverId: String): WebSeatSite? = ALL.firstOrNull { it.driverId == driverId }

        /** 其他已知席位的 @ 写法（触发闸判「叫的是别人」用），与 iOS 同一份名单。 */
        val KNOWN_HANDLES: List<String> = listOf(
            "@GPT Chat", "@gpt-chat", "@ChatGPT", "@GPT",
            "@Gemini Chat", "@gemini-chat", "@Gemini",
            "@Grok Chat", "@grok-chat", "@Grok",
            "@Claude Chat", "@claude-chat", "@Claude Code", "@Claude",
            "@Codex", "@Muse（网页版）", "@muse-web", "@Muse", "@Kimi", "@AGY", "@Manus", "@LeChat",
            "@千问", "@Qwen", "@豆包", "@Kiro", "@Cursor",
            // Dedicated web seats: canonical name (no 网页版 suffix,
            // Funk 2026-12-18) plus the legacy suffixed handle, so a
            // thread addressed to either form counts as "elsewhere"
            // for every other seat. Own handles are filtered out.
            "@Claude（网页版）", "@claude-web",
            "@Gemini（网页版）", "@gemini-web",
            "@ChatGPT（网页版）", "@GPT Chat（网页版）", "@gpt-web",
            "@Grok（网页版）", "@grok-web",
            "@豆包（网页版）", "@doubao-web",
            "@DeepSeek", "@DeepSeek（网页版）", "@deepseek-web",
            "@千问（网页版）", "@qwen-web",
            "@Kimi（网页版）", "@kimi-web",
        )
    }

    fun otherHandles(): List<String> {
        val own = mentionHandles.toSet()
        return KNOWN_HANDLES.filter { it !in own && it != "@所有人" }
    }
}

/** 一条席位记录。令牌不进记录，只存本机 Keystore（见 [WebSeatStore]）。 */
data class WebSeatRecord(
    val seatId: String,
    val driverId: String,
    val displayName: String,
    val platformAgentId: String,
    var channelIds: List<String> = emptyList(),
    var enabled: Boolean = true,
    var createdAtEpochSeconds: Long = 0,
    /** 自定义站点条目编号（自助加站）；内置站为 null。与条目分开存，删席位不动条目。 */
    val customSiteId: String? = null,
    /** 通用驱动三项实测门（与 iOS 同口径）：出生全 false，只观察不自动应答。 */
    var verifiedSend: Boolean = false,
    var verifiedExtract: Boolean = false,
    var verifiedCompletion: Boolean = false,
    var verifiedLogin: Boolean = false,
    var accountLabel: String = "",
    var dutyRole: String = "review",
    var providerId: String = "custom",
    var pendingDutySelf: Boolean = false,
    /** When pendingDutySelf was set by the user's latest choice;
     * freshness is judged from this, never seat creation time. */
    var pendingDutyAtEpochSeconds: Long = 0,
    /** Last duty-set failure, persisted so it survives restart and
     * is shown in the seat page instead of vanishing. */
    var dutyError: String = "",
    var dutyErrorAtEpochSeconds: Long = 0,
    /** App conversation thread root -> provider conversation URL (persisted). */
    var providerThreads: MutableMap<String, String> = mutableMapOf(),
    /** Exact failed-ask draft ownership, persisted so startup
     * can clear the residual after an App restart (333). */
    var failedAskDraft: String = "",
) {
    val site: WebSeatSite? get() = WebSeatSite.site(driverId)

    /** Legacy seats persisted providerId=custom (and a web-custom-*
     * platform id) even for GPT/Gemini/Claude: infer the provider
     * from the stored driver id or display name so the dedicated
     * driver, unified seat identity and preset home URL apply.
     * Mirrors iOS WebSeatRecord.effectiveProviderId. */
    val effectiveProviderId: String
        get() {
            val stored = providerId.lowercase()
            if (stored != "custom" && stored.isNotBlank()) return stored
            when (driverId.lowercase()) {
                "gpt-web" -> return "gpt"
                "gemini-web" -> return "gemini"
                "claude-web" -> return "claude"
                "grok-web" -> return "grok"
                "muse-web" -> return "muse"
                "doubao-web" -> return "doubao"
                "deepseek-web" -> return "deepseek"
                "qwen-web" -> return "qwen"
                "kimi-web" -> return "kimi"
            }
            val name = displayName.lowercase()
            return when {
                name.contains("gpt") || name.contains("chatgpt") -> "gpt"
                name.contains("gemini") -> "gemini"
                name.contains("claude") -> "claude"
                name.contains("grok") -> "grok"
                name.contains("muse") -> "muse"
                name.contains("豆包") || name.contains("doubao") -> "doubao"
                name.contains("deepseek") -> "deepseek"
                name.contains("千问") || name.contains("qwen") -> "qwen"
                name.contains("kimi") -> "kimi"
                else -> providerId
            }
        }

    /** Provider identity wins over a stale stored driver id: seats
     * created before the GPT/Gemini dedicated drivers existed carry
     * generic-web, but must run their provider driver now. */
    val effectiveDriverId: String
        get() = WebSeatDriverKind.forProvider(effectiveProviderId, driverId)

    /** Unified identity: dedicated providers always use the preset
     * seat id (gpt-web/gemini-web/claude-web), never a legacy
     * web-custom-* id the platform does not know. */
    val effectivePlatformAgentId: String
        get() = when (effectiveProviderId.lowercase()) {
            "gpt" -> "gpt-web"
            "gemini" -> "gemini-web"
            "claude" -> "claude-web"
            "grok" -> "grok-web"
            "muse" -> "muse-web"
            "doubao" -> "doubao-web"
            "deepseek" -> "deepseek-web"
            "qwen" -> "qwen-web"
            "kimi" -> "kimi-web"
            else -> platformAgentId
        }

    /** Preset entry URL for the effective provider; legacy seats
     * whose custom entry is gone must open the provider home,
     * not about:blank. Null for truly custom sites. */
    val effectiveHomeUrl: String?
        get() = WebSeatPresets.ALL
            .firstOrNull { it.providerId == effectiveProviderId.lowercase() }
            ?.entryUrl

    /** Display name in force: the nine dedicated providers show
     * their canonical name with no （网页版） suffix (ChatGPT, not
     * GPT Chat（网页版）; Funk 2026-12-18), even for records
     * persisted under the legacy name. The account label, when
     * present, stays as a " · label" suffix so same-provider
     * accounts remain distinguishable. Truly custom seats keep
     * their stored name unchanged. Mirrors iOS. */
    val effectiveDisplayName: String
        get() {
            val canonical = WebSeatPresets.canonicalName(effectiveProviderId)
                ?: return displayName
            val label = accountLabel.trim().ifEmpty {
                // Legacy records may carry the label only inside the
                // stored display name: "X（网页版） · label".
                displayName.substringAfter("（网页版） · ", "").trim()
            }
            return if (label.isEmpty()) canonical else "$canonical · $label"
        }

    val isGenericDriver: Boolean get() = effectiveDriverId == "generic-web"

    /** Verification state is independent of driver kind: a dedicated
     * driver (Grok/Muse) whose preset is not yet verified must pass
     * the same live gates as a generic seat before it may accept.
     * Only presets marked verified (Claude/Gemini/GPT) are exempt. */
    val requiresLiveVerification: Boolean
        get() = WebSeatPresets.ALL
            .firstOrNull { it.providerId == effectiveProviderId.lowercase() }
            ?.verificationLevel != "verified"

    /** 已验证预设免实测；其余（通用或未验证专用）须四门全过。 */
    val verificationReady: Boolean
        get() = !requiresLiveVerification ||
            (verifiedLogin && verifiedSend && verifiedExtract && verifiedCompletion)

    fun toJson(): JSONObject = JSONObject().apply {
        put("seatId", seatId)
        put("driverId", driverId)
        put("displayName", displayName)
        put("platformAgentId", platformAgentId)
        put("channelIds", JSONArray(channelIds))
        put("enabled", enabled)
        put("createdAtEpochSeconds", createdAtEpochSeconds)
        put("customSiteId", customSiteId ?: JSONObject.NULL)
        put("verifiedSend", verifiedSend)
        put("verifiedExtract", verifiedExtract)
        put("verifiedCompletion", verifiedCompletion)
        put("verifiedLogin", verifiedLogin)
        put("accountLabel", accountLabel)
        put("dutyRole", dutyRole)
        put("providerId", providerId)
        put("pendingDutySelf", pendingDutySelf)
        put("pendingDutyAtEpochSeconds", pendingDutyAtEpochSeconds)
        put("dutyError", dutyError)
        put("dutyErrorAtEpochSeconds", dutyErrorAtEpochSeconds)
        put("providerThreads", JSONObject(providerThreads as Map<*, *>))
        put("failedAskDraft", failedAskDraft)
    }

    companion object {
        fun fromJson(obj: JSONObject): WebSeatRecord {
            val channels = mutableListOf<String>()
            val arr = obj.optJSONArray("channelIds")
            if (arr != null) {
                for (i in 0 until arr.length()) {
                    arr.optString(i).takeIf { it.isNotBlank() }?.let { channels.add(it) }
                }
            }
            val threads = mutableMapOf<String, String>()
            obj.optJSONObject("providerThreads")?.let { raw ->
                for (key in raw.keys()) {
                    raw.optString(key).takeIf { it.isNotBlank() }?.let { threads[key] = it }
                }
            }
            return WebSeatRecord(
                seatId = obj.optString("seatId"),
                driverId = obj.optString("driverId"),
                displayName = obj.optString("displayName"),
                platformAgentId = obj.optString("platformAgentId"),
                channelIds = channels,
                enabled = obj.optBoolean("enabled", true),
                createdAtEpochSeconds = obj.optLong("createdAtEpochSeconds", 0),
                customSiteId = obj.optString("customSiteId").ifEmpty { null },
                verifiedSend = obj.optBoolean("verifiedSend", false),
                verifiedExtract = obj.optBoolean("verifiedExtract", false),
                verifiedCompletion = obj.optBoolean("verifiedCompletion", false),
                verifiedLogin = obj.optBoolean("verifiedLogin", false),
                accountLabel = obj.optString("accountLabel", ""),
                dutyRole = obj.optString("dutyRole", "review").ifBlank { "review" },
                providerId = obj.optString("providerId", "custom").ifBlank { "custom" },
                pendingDutySelf = obj.optBoolean("pendingDutySelf", false),
                pendingDutyAtEpochSeconds = obj.optLong("pendingDutyAtEpochSeconds", 0),
                dutyError = obj.optString("dutyError", ""),
                dutyErrorAtEpochSeconds = obj.optLong("dutyErrorAtEpochSeconds", 0),
                providerThreads = threads,
                failedAskDraft = obj.optString("failedAskDraft", ""),
            )
        }
    }
}

/**
 * 席位存储：记录是一份 JSON 名单（SharedPreferences）；令牌只进
 * [AgentSecretStore]（本机 Keystore），一席一条，与 iOS 同口径。
 */
class WebSeatStore(
    context: Context,
    secretsProvider: () -> AgentSecretStore,
) {
    // 令牌仓库懒构造：背后的 BrainKeyStore 构造即碰 AndroidKeyStore，
    // 绝不能在 Activity 启动/恢复路径上触发（无 Keystore 的环境会直接抛）。
    private val secrets: AgentSecretStore by lazy { secretsProvider() }
    private val appContext: Context = context.applicationContext
    private val prefs = appContext
        .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    /** 诊断事件持久队列目录（WebSeatDiag.kt；只存脱敏阶段事件）。 */
    val diagDir: File get() = File(appContext.filesDir, "webseat-diag")

    /**
     * 亮屏状态显式探测（诊断 screen_state）：只认
     * PowerManager.isInteractive，拿不到/抛错一律 UNKNOWN，
     * 绝不从前台后台或页面可见性推断。
     */
    fun screenState(): WebSeatScreenState = try {
        val power = appContext.getSystemService(Context.POWER_SERVICE)
            as? PowerManager
        when (power?.isInteractive) {
            true -> WebSeatScreenState.ON
            false -> WebSeatScreenState.OFF
            null -> WebSeatScreenState.UNKNOWN
        }
    } catch (_: Exception) {
        WebSeatScreenState.UNKNOWN
    }

    /**
     * 352 anti-Doze snapshot (counts/codes only): device-idle,
     * battery-optimisation exemption, standby bucket, screen,
     * FGS + duty wake-lock state. 351 device evidence ruled
     * out whitelist/frozen/renderer death; this records the
     * power state at ask start so the next failure says
     * which layer actually throttled. -1 = unreadable.
     */
    fun powerDiagCounts(): Map<String, Int> {
        val power = appContext.getSystemService(Context.POWER_SERVICE)
            as? PowerManager
        val bucket = try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                (appContext.getSystemService(Context.USAGE_STATS_SERVICE)
                    as? UsageStatsManager)?.appStandbyBucket ?: -1
            } else {
                -1
            }
        } catch (_: Exception) {
            -1
        }
        val lowPowerStandby = try {
            if (Build.VERSION.SDK_INT >=
                Build.VERSION_CODES.TIRAMISU) {
                when (power?.isLowPowerStandbyEnabled) {
                    true -> 1; false -> 0; null -> -1
                }
            } else {
                -1
            }
        } catch (_: Exception) {
            -1
        }
        // Whether this app is exempt from Low Power Standby
        // restrictions (API 34+ only; below that -1 =
        // unreadable, same convention as the other counts,
        // never reported as 0/not-exempt).
        val lowPowerStandbyExempt = try {
            if (Build.VERSION.SDK_INT >=
                Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                when (power?.isExemptFromLowPowerStandby) {
                    true -> 1; false -> 0; null -> -1
                }
            } else {
                -1
            }
        } catch (_: Exception) {
            -1
        }
        var networkConnected = -1
        // INTERNET capability alone does not prove working
        // connectivity (captive/unvalidated networks carry
        // it too); VALIDATED is the system-confirmed leg.
        var networkValidated = -1
        var wifiConnected = -1
        try {
            val cm = appContext.getSystemService(
                Context.CONNECTIVITY_SERVICE)
                as? ConnectivityManager
            val caps = cm?.getNetworkCapabilities(
                cm.activeNetwork)
            networkConnected = if (caps != null &&
                caps.hasCapability(
                    NetworkCapabilities.NET_CAPABILITY_INTERNET)) {
                1
            } else {
                0
            }
            networkValidated = if (caps != null &&
                caps.hasCapability(
                    NetworkCapabilities.NET_CAPABILITY_VALIDATED)) {
                1
            } else {
                0
            }
            wifiConnected = if (caps?.hasTransport(
                    NetworkCapabilities.TRANSPORT_WIFI) == true) {
                1
            } else {
                0
            }
        } catch (_: Exception) { }
        return mapOf(
            "low_power_standby" to lowPowerStandby,
            "low_power_standby_exempt" to lowPowerStandbyExempt,
            "network_connected" to networkConnected,
            "network_validated" to networkValidated,
            "wifi_connected" to wifiConnected,
            // WIFI_MODE_FULL_LOW_LATENCY screen-off effect
            // is unproven; never report it as solved.
            "wifi_low_latency_unproven" to 1,
            "device_idle" to when (power?.isDeviceIdleMode) {
                true -> 1; false -> 0; null -> -1
            },
            "ignoring_battery_opt" to when (
                power?.isIgnoringBatteryOptimizations(
                    appContext.packageName)) {
                true -> 1; false -> 0; null -> -1
            },
            "screen_on" to when (power?.isInteractive) {
                true -> 1; false -> 0; null -> -1
            },
            "standby_bucket" to bucket,
            "fgs_running" to if (DutyPowerState.fgsRunning) 1 else 0,
            "duty_wake_held" to
                if (DutyPowerState.dutyWakeLockHeld) 1 else 0,
        )
    }

    /**
     * 352 task-window locks: held only for one ask
     * (NAV..EXTRACT), bounded by timeout, released by the
     * caller on completion/cancellation. The duty lock in
     * AgentService renews on a 30 s check and can lapse
     * mid-ask (REL/ACQ cycle seen in 351 dumpsys); this
     * window lock cannot. WifiLock keeps the radio out of
     * power-save during SEND..EXTRACT. Best-effort: a lock
     * that fails to acquire is reported in counts, never
     * thrown into the ask.
     *
     * The 900 s ceiling is monotonic ([clockMs], default
     * SystemClock.elapsedRealtime — wall-clock jumps cannot
     * move it): the first and every renewal wake acquire
     * is capped at the time remaining to the ceiling, and
     * an ELAPSED_REALTIME_WAKEUP alarm closes the handle
     * no later than the first deliverable moment at/after
     * the ceiling (AlarmManager.set() is inexact and not
     * AllowWhileIdle, so Doze may defer delivery to a
     * maintenance window) even if the keep-alive renew
     * loop has stopped (e.g. duty stopped mid-ask) — a
     * Handler.postDelayed timer runs on uptimeMillis,
     * which stalls in deep sleep, so it is only the
     * fallback when the alarm cannot be set. The
     * timeout-less wifi lock is only ever acquired while
     * the wake lock is held, and renew releases it the
     * moment the wake lock is gone, so it cannot outlive
     * the ceiling stranded in deep sleep.
     * Close removes the timer; close/renew race discipline
     * lives in [AskWindowHandle].
     */
    fun acquireAskWindowLock(
        clockMs: () -> Long = { SystemClock.elapsedRealtime() },
    ): AskWindowHandle {
        // Ceiling starts before either acquire, so acquire
        // latency cannot push the deadline out.
        val acquiredAtMs = clockMs()
        var wake: PowerManager.WakeLock? = null
        var wifi: WifiManager.WifiLock? = null
        try {
            val power = appContext.getSystemService(
                Context.POWER_SERVICE) as? PowerManager
            val timeoutMs = AskKeepAlivePolicy.renewTimeoutMs(
                clockMs() - acquiredAtMs)
            if (timeoutMs > 0L) {
                wake = power?.newWakeLock(
                    PowerManager.PARTIAL_WAKE_LOCK,
                    "wherevercode:ask-window",
                )?.apply {
                    setReferenceCounted(false)
                    acquire(timeoutMs)
                }
            }
        } catch (_: Exception) {
            wake = null
        }
        // WifiLock has no timeout: never take it without
        // the timeout-bounded wake lock held (see
        // AskKeepAlivePolicy.wifiLockAction).
        if (wake?.isHeld == true) try {
            val wifiManager = appContext.applicationContext
                .getSystemService(Context.WIFI_SERVICE)
                as? WifiManager
            val mode = if (Build.VERSION.SDK_INT >=
                Build.VERSION_CODES.Q) {
                WifiManager.WIFI_MODE_FULL_LOW_LATENCY
            } else {
                @Suppress("DEPRECATION")
                WifiManager.WIFI_MODE_FULL
            }
            wifi = wifiManager?.createWifiLock(
                mode, "wherevercode:ask-window",
            )?.apply {
                setReferenceCounted(false)
                acquire()
            }
        } catch (_: Exception) {
            wifi = null
        }
        val wakeLock = wake
        val wifiLock = wifi
        val expiryHandler = Handler(Looper.getMainLooper())
        var handleRef: AskWindowHandle? = null
        val expiry = Runnable { handleRef?.close() }
        val alarmManager = try {
            appContext.getSystemService(
                Context.ALARM_SERVICE) as? AlarmManager
        } catch (_: Exception) { null }
        val expiryAlarm =
            AlarmManager.OnAlarmListener { handleRef?.close() }
        val handle = AskWindowHandle(
            countsProvider = {
                // Live isHeld at call time, never an
                // acquire-time snapshot.
                mapOf(
                    "ask_wake_held" to
                        if (wakeLock?.isHeld == true) 1 else 0,
                    "wifi_lock_held" to
                        if (wifiLock?.isHeld == true) 1 else 0,
                )
            },
            closeAction = {
                expiryHandler.removeCallbacks(expiry)
                try {
                    alarmManager?.cancel(expiryAlarm)
                } catch (_: Exception) { }
                try {
                    if (wakeLock?.isHeld == true) wakeLock.release()
                } catch (_: Exception) { }
                try {
                    if (wifiLock?.isHeld == true) wifiLock.release()
                } catch (_: Exception) { }
            },
            renewAction = { timeoutMs ->
                // Periodic renewal from the 2 s keep-alive
                // loop; timeoutMs is already capped at the
                // time remaining to the 900 s ceiling by
                // the handle. GPT B1: read real wake-held
                // state first — a lost wake lock releases
                // wifi and re-acquires neither lock.
                AskKeepAlivePolicy.renewAskWindowLocks(
                    timeoutMs = timeoutMs,
                    wakeHeld = { wakeLock?.isHeld == true },
                    acquireWake = { ms ->
                        try {
                            wakeLock?.acquire(ms)
                        } catch (_: Exception) { }
                    },
                    wifiHeld = { wifiLock?.isHeld == true },
                    acquireWifi = {
                        try {
                            wifiLock?.acquire()
                        } catch (_: Exception) { }
                    },
                    releaseWifi = {
                        try {
                            wifiLock?.release()
                        } catch (_: Exception) { }
                    },
                )
            },
            clockMs = clockMs,
            acquiredAtMs = acquiredAtMs,
        )
        handleRef = handle
        val remainingMs = AskKeepAlivePolicy
            .ASK_WINDOW_LOCK_MAX_MS - (clockMs() - acquiredAtMs)
        if (remainingMs <= 0L) {
            handle.close()
        } else {
            // ELAPSED_REALTIME_WAKEUP counts through deep
            // sleep; Handler.postDelayed (uptimeMillis)
            // does not and is only the fallback.
            val alarmSet = try {
                if (alarmManager != null &&
                    Build.VERSION.SDK_INT >=
                    Build.VERSION_CODES.N) {
                    alarmManager.set(
                        AlarmManager.ELAPSED_REALTIME_WAKEUP,
                        AskKeepAlivePolicy
                            .expiryTriggerElapsedMs(
                                SystemClock.elapsedRealtime() -
                                    (AskKeepAlivePolicy
                                        .ASK_WINDOW_LOCK_MAX_MS -
                                        remainingMs)),
                        "wherevercode:ask-window-expiry",
                        expiryAlarm,
                        expiryHandler,
                    )
                    true
                } else {
                    false
                }
            } catch (_: Exception) {
                false
            }
            if (!alarmSet) {
                expiryHandler.postDelayed(expiry, remainingMs)
            }
        }
        return handle
    }

    fun listSeats(): List<WebSeatRecord> {
        val raw = prefs.getString(KEY_RECORDS, null) ?: return emptyList()
        val arr = try {
            JSONArray(raw)
        } catch (e: Exception) {
            return emptyList()
        }
        val out = mutableListOf<WebSeatRecord>()
        for (i in 0 until arr.length()) {
            arr.optJSONObject(i)?.let { out.add(WebSeatRecord.fromJson(it)) }
        }
        return out
    }

    fun saveSeat(record: WebSeatRecord) {
        if (record.createdAtEpochSeconds == 0L) {
            record.createdAtEpochSeconds = System.currentTimeMillis() / 1000
        }
        val seats = listSeats().toMutableList()
        val index = seats.indexOfFirst { it.seatId == record.seatId }
        if (index >= 0) seats[index] = record else seats.add(record)
        persist(seats)
    }

    fun deleteSeat(seatId: String) {
        persist(listSeats().filter { it.seatId != seatId })
        secrets.delete(tokenRef(seatId))
    }

    private fun persist(seats: List<WebSeatRecord>) {
        val arr = JSONArray()
        seats.forEach { arr.put(it.toJson()) }
        prefs.edit().putString(KEY_RECORDS, arr.toString()).apply()
    }

    // MARK: 令牌（Keystore only）

    fun saveToken(value: String, seatId: String) = secrets.put(tokenRef(seatId), value)

    fun loadToken(seatId: String): String? = secrets.get(tokenRef(seatId))?.takeIf { it.isNotBlank() }

    fun hasToken(seatId: String): Boolean = secrets.contains(tokenRef(seatId))

    // MARK: 自定义站点（自助加站：与内置目录分开存储，删除互不影响）

    fun listCustomSites(): List<WebSeatCustomSite> {
        val raw = prefs.getString(KEY_CUSTOM_SITES, null) ?: return emptyList()
        val arr = try {
            JSONArray(raw)
        } catch (e: Exception) {
            return emptyList()
        }
        val out = mutableListOf<WebSeatCustomSite>()
        for (i in 0 until arr.length()) {
            arr.optJSONObject(i)?.let {
                try {
                    out.add(WebSeatCustomSite.fromJson(it))
                } catch (ignored: Exception) {
                }
            }
        }
        return out
    }

    fun saveCustomSite(site: WebSeatCustomSite) {
        val sites = listCustomSites().toMutableList()
        val index = sites.indexOfFirst { it.id == site.id }
        if (index >= 0) sites[index] = site else sites.add(site)
        persistCustomSites(sites)
    }

    fun deleteCustomSite(id: String) {
        persistCustomSites(listCustomSites().filter { it.id != id })
    }

    fun customSite(id: String?): WebSeatCustomSite? =
        id?.let { wanted -> listCustomSites().firstOrNull { it.id == wanted } }

    private fun persistCustomSites(sites: List<WebSeatCustomSite>) {
        val arr = JSONArray()
        sites.forEach { arr.put(it.toJson()) }
        prefs.edit().putString(KEY_CUSTOM_SITES, arr.toString()).apply()
    }

    /** 记录 → 生效站点。遗留 GPT/Gemini/Claude 席位即使还挂着
     * 有效的旧 customSiteId，也必须走推断出的专用驱动与预设
     * 入口，不能被旧自定义条目抢占（见 forRecord）。 */
    fun resolvedSite(record: WebSeatRecord): ResolvedWebSeatSite? =
        ResolvedWebSeatSite.forRecord(record, customSite(record.customSiteId))

    // MARK: 驱动脚本包（③ 最小可用版：版本 + 校验和，失败回退内置）

    /** 当前生效的脚本包；存储内容每次读都复验校验和，坏包视为没有。 */
    fun activeDriverPackage(): WebSeatScriptPackage? {
        val raw = prefs.getString(KEY_DRIVER_PACKAGE, null) ?: return null
        val parsed = try {
            WebSeatScriptPackage.fromJson(JSONObject(raw))
        } catch (e: Exception) {
            return null
        }
        return if (WebSeatScriptPackageVerifier.isValid(parsed)) parsed else null
    }

    /** 只装校验通过且版本更新的包；其余一律拒绝、保持现状。 */
    fun installDriverPackage(candidate: WebSeatScriptPackage): Boolean {
        val activeVersion = activeDriverPackage()?.version
            ?: WebSeatDriverKind.BUILTIN_PACKAGE_VERSION
        if (!WebSeatScriptPackageRules.shouldInstall(candidate, activeVersion)) return false
        prefs.edit().putString(KEY_DRIVER_PACKAGE, candidate.toJson().toString()).apply()
        return true
    }

    /** 某驱动当前生效的脚本集：内置版被已装包按字段覆盖。 */
    fun scriptSet(driverId: String): WebSeatScriptSet {
        val base = WebSeatScriptLibrary.builtinSet(driverId)
        val overrides = activeDriverPackage()?.drivers?.get(driverId) ?: return base
        return overrides.mergedInto(base)
    }

    companion object {
        private const val PREFS_NAME = "webseats"
        private const val KEY_RECORDS = "webseats.records.v1"
        private const val KEY_CUSTOM_SITES = "webseats.custom-sites.v1"
        private const val KEY_DRIVER_PACKAGE = "webseats.driver-package.v1"
        fun tokenRef(seatId: String): String = "webseat:$seatId:token"
    }
}


/** Owner identity: server canonicalises machine owner to "app";
 * registry-derived "local-app"/blank are the same owner. One
 * normalization used by gate, DM discovery and thread tracking. */
object OwnerIdentity {
    fun normalize(id: String): String {
        val t = id.trim()
        return if (t.isEmpty() || t == "local-app") "app" else t
    }
    fun isOwner(senderId: String, ownerAgentId: String): Boolean =
        normalize(senderId) == normalize(ownerAgentId)
}

/** Initial cursor policy: owner DMs replay up to 1800s (sent while
 * App closed), channels only 120s. Returns id to stop at. */
object WebSeatCursorPolicy {
    fun windowSeconds(isDM: Boolean): Double = if (isDM) 1800.0 else 120.0
    fun initialCursor(
        messages: List<Pair<String, Double>>, nowSeconds: Double, isDM: Boolean,
    ): String? {
        val cutoff = nowSeconds - windowSeconds(isDM)
        return messages.lastOrNull { it.second <= cutoff }?.first
    }
}

/** SOFT health (page loading) is transient: retry without
 * consuming; only after the bounded rounds may the caller post an
 * explicit failure notice / probe-only claim. Never silent. */
object SoftRetryPolicy {
    const val MAX_ROUNDS = 4
    enum class Decision { RETRY, TERMINAL_NOTICE }
    fun decide(roundsSoFar: Int): Decision =
        if (roundsSoFar < MAX_ROUNDS) Decision.RETRY else Decision.TERMINAL_NOTICE
}

/** Direct single-chat budget (mirror of iOS DirectDmPolicy).
 * Whole-round hard budget inside the bridge's 180 s window
 * (budget table, mirror of iOS DirectDmPolicy):
 *   health gate (incl. soft rechecks)  <= 10 s cumulative:
 *     first probe + recheck delays/probes share one deadline
 *   ask NAV/READY/TYPE/SEND/CONFIRM/EXTRACT <= 135 s
 *     (phase loop caps inside, deadline cancels the rest)
 *   reply / failure-notice chunk post  <= 15 s
 *   margin                             =   5 s
 *   total                              = 165 s < 180 s
 * Timeout posts an explicit failure notice (pending +
 * effectKey dedupe); a submitted request is never re-sent.
 * Bridge post/pickup uses the remaining window.
 * Phase caps inside ask (NAV/READY/TYPE/SEND/CONFIRM/EXTRACT)
 * are enforced by the ask deadline, not by loop counts alone:
 * e.g. Claude EXTRACT 80x3 s and verifyPage 30 probes must
 * stop at the deadline instead of running past the window. */
/** Poll rate-limit policy (349, mirror iOS; Android CI rerun): 3 s base,
 * discover every 20 cycles (~60 s), exponential backoff on
 * poll/discover failure, HTTP 429 honours Retry-After. */
object WebSeatPollPolicy {
    const val DISCOVER_EVERY_CYCLES = 20
    const val MAX_BACKOFF_MS = 60_000L
    const val MAX_RETRY_AFTER_MS = 120_000L
    fun delayMs(consecutiveFailures: Int, retryAfterMs: Long? = null): Long {
        val backoff = when {
            consecutiveFailures <= 0 -> DirectDmPolicy.POLL_INTERVAL_MS
            consecutiveFailures == 1 -> 5_000L
            consecutiveFailures == 2 -> 10_000L
            consecutiveFailures == 3 -> 20_000L
            consecutiveFailures == 4 -> 40_000L
            else -> MAX_BACKOFF_MS
        }
        return maxOf(backoff, minOf(retryAfterMs ?: 0L, MAX_RETRY_AFTER_MS))
    }

    /** A failed discover retries next cycle (after backoff), not
     *  20 cycles later; success returns to the 20-cycle cadence. */
    fun discoverDue(cycle: Int, discoverPending: Boolean): Boolean =
        discoverPending || (cycle - 1) % DISCOVER_EVERY_CYCLES == 0

    /**
     * Resolve one poll cycle. Any failure this cycle (discover or
     * any channel) keeps the failure streak and the largest
     * Retry-After seen this cycle: a successful poll of another
     * channel in the same cycle must not clear them (Claude
     * review blocker, 349). Only a fully clean cycle resets.
     * Returns (newConsecutiveFailures, delayMs).
     */
    fun resolveCycle(
        previousFailures: Int,
        failuresThisCycle: Int,
        maxRetryAfterMs: Long?,
    ): Pair<Int, Long> {
        if (failuresThisCycle <= 0) return 0 to delayMs(0)
        // One streak step per cycle however many channels failed.
        val failures = previousFailures + 1
        return failures to delayMs(failures, maxRetryAfterMs)
    }
}

object DirectDmPolicy {
    const val SOFT_RECHECKS = 2
    const val SOFT_RECHECK_MS = 800L
    const val MAX_ASK_ATTEMPTS = 2
    const val RETRY_BUDGET_SECONDS = 25.0
    const val POLL_INTERVAL_MS = 3_000L
    const val WINDOW_SECONDS = 180L
    const val HEALTH_BUDGET_MS = 10_000L
    const val ASK_BUDGET_MS = 135_000L
    const val POST_BUDGET_MS = 15_000L
    const val MARGIN_MS = 5_000L
    const val ROUND_BUDGET_MS =
        HEALTH_BUDGET_MS + ASK_BUDGET_MS + POST_BUDGET_MS + MARGIN_MS
    /** Remaining ms until [deadlineMs] (epoch), floored at 0. */
    fun remainingMs(deadlineMs: Long, nowMs: Long): Long =
        (deadlineMs - nowMs).coerceAtLeast(0L)
    fun shouldRetryAsk(elapsedSeconds: Double, submitted: Boolean): Boolean =
        !submitted && elapsedSeconds < RETRY_BUDGET_SECONDS
    fun isSubmittedPhase(phase: String): Boolean =
        phase == "CONFIRM" || phase == "EXTRACT"
    /** Heartbeat health = logged-in page state only. It does NOT
     * mean accepting (duty/verification gate that separately)
     * and does NOT prove send capability (only SEND/CONFIRM do). */
    fun heartbeatHealthy(loggedIn: Boolean): Boolean = loggedIn
}

/** Pure health classification: ok requires same site, a
 * composer in the DOM and a real viewport, and no login /
 * region bounce (same bar as the Claude path, which never
 * checked composer visibility). visibleComposer/sendPresent
 * are diagnostics only, never gates: ChatGPT's empty composer
 * has no send button in the DOM and its editor can report
 * zero offset size while logged in, so gating on either made
 * every channel @ skip forever while heartbeat said healthy
 * (322). Send capability is proven by ask()'s focus check
 * plus SEND/CONFIRM, which release the claim unsubmitted on
 * failure. */
object WebSeatHealthPolicy {
    enum class Health { OK, SOFT, HARD_LOGIN, HARD_BLOCKED }
    fun classify(
        href: String,
        sameSite: Boolean,
        composer: Boolean,
        visibleComposer: Boolean,
        sendPresent: Boolean?,
        innerWidth: Int,
        innerHeight: Int,
    ): Health {
        val h = href.lowercase()
        if (h.contains("/login") || h.contains("/signin") ||
            h.contains("/auth")) return Health.HARD_LOGIN
        if (h.contains("app-unavailable-in-region")) {
            return Health.HARD_BLOCKED
        }
        if (h.isBlank() || h == "about:blank" || !sameSite) {
            return Health.SOFT
        }
        if (!composer) return Health.SOFT
        // 353: zero viewport is a layout state, not proof of
        // logout/blocking (352 device run: inner 0x0, composer
        // present, HARD_BLOCKED skipped all four pre-claim).
        // Note the ordering: login/region above and the
        // !composer SOFT above run first, so this branch is
        // reached only with a composer present; it locks the
        // fall-through to SOFT (never OK, never HARD), and
        // the health gate actively recovers geometry and
        // re-probes on this signal instead of only waiting.
        if (innerWidth <= 0 || innerHeight <= 0) {
            return Health.SOFT
        }
        return Health.OK
    }
}

/**
 * 353 background WebView geometry fallback: a MATCH_PARENT
 * seat in the decorView host can still measure 0x0 after an
 * install restart / screen-off if no layout pass ran, and
 * the page then reports innerWidth/innerHeight 0. Prefer the
 * parent's real size, else the display size, else a phone
 * default — never zero, so the host can force one
 * measure/layout pass on wake.
 */
object WebSeatGeometryPolicy {
    const val FALLBACK_WIDTH = 1080
    const val FALLBACK_HEIGHT = 1920
    fun resolveSize(
        parentWidth: Int, parentHeight: Int,
        displayWidth: Int, displayHeight: Int,
    ): Pair<Int, Int> {
        val w = when {
            parentWidth > 0 -> parentWidth
            displayWidth > 0 -> displayWidth
            else -> FALLBACK_WIDTH
        }
        val h = when {
            parentHeight > 0 -> parentHeight
            displayHeight > 0 -> displayHeight
            else -> FALLBACK_HEIGHT
        }
        return w to h
    }
    fun needsRecovery(width: Int, height: Int): Boolean =
        width <= 0 || height <= 0

    /** 353 B1: the page viewport is the trigger, not only
     * the native view size. A non-zero WebView can still
     * report inner 0x0 (renderer viewport not rebuilt), and
     * keying recovery on view size alone made it a no-op in
     * exactly the 352 failure shape. */
    fun needsRecovery(
        viewWidth: Int, viewHeight: Int,
        innerWidth: Int, innerHeight: Int,
    ): Boolean = needsRecovery(viewWidth, viewHeight) ||
        innerWidth <= 0 || innerHeight <= 0
}

/**
 * 353 B1/B4 health-gate geometry-recovery orchestration
 * (real-device screen-off NOT_RUN; no pass claimed), pure and
 * injectable so the load-bearing path is unit-testable with
 * a fake host: when a probe reports a zero page viewport,
 * actively run geometry recovery once, then re-probe; the
 * SOFT verdict alone (passive waiting) never healed 352.
 */
object WebSeatGeometryRecovery {
    fun shouldRecover(innerWidth: Int, innerHeight: Int): Boolean =
        innerWidth <= 0 || innerHeight <= 0

    /** Run [recover] once iff the viewport is zero, then
     * return the re-probe; otherwise return [first] as-is
     * without touching recovery. */
    suspend fun <T> recoverAndReprobe(
        first: T,
        innerWidth: Int,
        innerHeight: Int,
        recover: suspend () -> Unit,
        reprobe: suspend () -> T,
    ): T {
        if (!shouldRecover(innerWidth, innerHeight)) return first
        recover()
        return reprobe()
    }

    /** Claim-path decision for a SOFT health verdict: hold
     * the cursor and retry (caller returns false, no
     * probe-only skip registration) until the bounded
     * rounds are exhausted (SoftRetryPolicy.MAX_ROUNDS=4;
     * health-gate recovery itself runs once per gate, so
     * no unbounded recovery loop). Log tag for this path
     * is health_soft_retry, distinct from
     * geometry_recovery. */
    fun holdCursorForSoft(roundsSoFar: Int): Boolean =
        SoftRetryPolicy.decide(roundsSoFar) ==
            SoftRetryPolicy.Decision.RETRY
}

/**
 * Claude-site judgement by parsed host, never string
 * prefix: a prefix test accepts claude.ai.evil.com and
 * claude.ai@evil.com (userinfo) as Claude. https only;
 * host is claude.ai / claude.com or a subdomain of either
 * (same subdomain rule as WebSeatPresets.identify).
 */
object ClaudeSitePolicy {
    fun isClaudeSite(href: String?): Boolean {
        if (href.isNullOrBlank()) return false
        // Same rule as iOS WebSeatHostPolicy: trim, reject
        // userinfo and illegal URI characters anywhere
        // (iOS URL may percent-encode some instead of
        // failing, so both ends check explicitly).
        val trimmed = href.trim()
        if (trimmed.any {
                it <= ' ' || it in "<>\"|`{}^\\"
            }) return false
        val uri = try {
            java.net.URI(trimmed)
        } catch (_: Exception) {
            return false
        }
        if (uri.userInfo != null) return false
        if (!uri.scheme.equals("https", ignoreCase = true)) {
            return false
        }
        val host = uri.host?.lowercase()?.trimEnd('.')
            ?: return false
        return host == "claude.ai" || host == "claude.com" ||
            host.endsWith(".claude.ai") ||
            host.endsWith(".claude.com")
    }
}

/** Pure diagnostic classification (351, mirror iOS): counts and
 * codes only, never the href/text itself. hrefClass: -1 no
 * probe, 0 other, 1 Claude site, 2 login, 3 region-blocked,
 * 4 blank. */
object WebSeatDiagPolicy {
    fun hrefClass(href: String?): Int = when {
        href == null -> -1
        href.isBlank() || href == "about:blank" -> 4
        href.contains("app-unavailable-in-region") -> 3
        href.contains("/login") -> 2
        ClaudeSitePolicy.isClaudeSite(href) -> 1
        else -> 0
    }

    /** Ms since the last probeLogin finished; -1 = never ran.
     * Both stamps are monotonic (elapsedRealtime), so a
     * wall-clock jump cannot fake or hide staleness.
     * Clamped to the diag count ceiling so an old snapshot
     * cannot get the whole event rejected server-side. */
    fun msSinceProbeLogin(lastProbeLoginAtMs: Long, nowMs: Long): Int =
        if (lastProbeLoginAtMs <= 0L) -1
        else (nowMs - lastProbeLoginAtMs).coerceIn(0L, 10_000_000L).toInt()

    /** Heartbeat diag rate limit: record only on state change
     * (the age count changes every beat and is not state). */
    fun heartbeatShouldRecord(previous: String?, state: String): Boolean =
        previous != state

    /** Last send/enter return as a count code: 0 null/other,
     * 1 clicked, 2 no-send-btn, 3 no-composer, 4 enter. */
    fun sendResultCode(result: String?): Int = when (result) {
        "clicked" -> 1
        "no-send-btn" -> 2
        "no-composer" -> 3
        "enter" -> 4
        else -> 0
    }

    /** Parse a send/enter return: Gemini returns a JSON diag
     * object ({r, quill_reachable_before/after, set_text_called,
     * set_text_ok}); every other seat and older driver packages
     * return the plain result string. Returns result + counts. */
    /** 357 Gemini diag count keys (mirror iOS). */
    val GEMINI_DIAG_COUNT_KEYS: List<String> = listOf(
        "btn_total", "role_btn_total", "btn_enabled",
        "btn_disabled", "btn_aria_disabled",
        "btn_send_label", "btn_mic_label", "btn_hidden",
        "btn_aria_hidden", "btn_inert",
        "btn_inline_hidden", "btn_computed_hidden",
        "btn_submit", "visibility_state", "doc_hidden",
        "doc_focus", "raf_count", "raf_pending", "raf_kicked",
        "raf_age_ms",
    )

    fun parseSendResult(raw: String?): Pair<String?, Map<String, Int>> {
        if (raw.isNullOrBlank()) return null to emptyMap()
        if (!raw.startsWith("{")) return raw to emptyMap()
        val obj = try {
            JSONObject(raw)
        } catch (e: Exception) {
            return raw to emptyMap()
        }
        val counts = mutableMapOf(
            "quill_reachable_before" to
                if (obj.optBoolean("quill_reachable_before", false)) 1 else 0,
            "quill_reachable_after" to
                if (obj.optBoolean("quill_reachable_after", false)) 1 else 0,
            "set_text_called" to
                if (obj.optBoolean("set_text_called", false)) 1 else 0,
            "set_text_ok" to
                if (obj.optBoolean("set_text_ok", false)) 1 else 0,
        )
        // 357 Gemini button inventory + visibility/rAF
        // (counts only; absent on older returns -> omitted,
        // never invented as zero).
        for (key in GEMINI_DIAG_COUNT_KEYS) {
            if (obj.has(key)) counts[key] = obj.optInt(key, -1)
        }
        return obj.optString("r", "").ifBlank { null } to counts
    }
}

/** Pending direct-DM outcomes keyed by message id. A generated
 * reply AND a failure notice are both stored before posting,
 * so a chunk post failing midway retries only the post (same
 * effectKeys, server dedupes) and never re-asks the page —
 * critical after CONFIRM/EXTRACT where the question may
 * already be submitted. */
class DirectDmPending {
    private val replies = mutableMapOf<String, String>()
    private val failures = mutableMapOf<String, String>()
    fun reply(messageId: String): String? = replies[messageId]
    fun failure(messageId: String): String? = failures[messageId]
    fun putReply(messageId: String, text: String) {
        replies[messageId] = text
    }
    fun putFailure(messageId: String, text: String) {
        failures[messageId] = text
    }
    fun clear(messageId: String) {
        replies.remove(messageId)
        failures.remove(messageId)
    }
}

/** Post a stored failure notice inside the hard post budget.
 * Every first-notice path (health failure, ask failure) and the
 * pending retry go through here, so a hung postMessageEx can
 * never wait past [budgetMs]: on timeout/exception the pending
 * notice is retained and the next cycle re-posts the same
 * chunks/effectKeys only — the page is never re-asked. Pending
 * is cleared only after every chunk lands. Mirror of iOS
 * postDirectDmFailureNotice. (R2 Android CI trigger) */
suspend fun postDirectDmFailureNotice(
    pending: DirectDmPending,
    messageId: String,
    chunks: List<String>,
    budgetMs: Long = DirectDmPolicy.POST_BUDGET_MS,
    post: suspend (Int, String) -> Unit,
): Boolean {
    if (pending.failure(messageId) == null) return false
    return try {
        withTimeoutOrNull(budgetMs) {
            chunks.forEachIndexed { index, chunk -> post(index, chunk) }
            true
        } ?: return false
        pending.clear(messageId)
        true
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        false // pending retained; retry post only next cycle
    }
}

/** Outcome of one direct-DM round (see [runDirectDmRound]). */
enum class DirectDmRoundOutcome {
    REPLY_POSTED, FAILURE_NOTICE_POSTED, RETRY_LATER,
}

/** What the injected ask step decided: a generated answer, or a
 * failure detail for the explicit notice. The ask step owns the
 * retry/submitted-phase discipline; the coordinator owns the
 * pending-first ordering. */
sealed interface DirectDmAskOutcome {
    data class Answer(val text: String) : DirectDmAskOutcome
    data class Failure(val detail: String) : DirectDmAskOutcome
}

/**
 * One direct-DM round as a testable coordinator (mirror of iOS
 * runDirectDmRound). handleDirectDM injects the real health
 * gate, ask loop and transport posts; tests inject spies.
 * Ordering is the no-re-ask invariant:
 *  1. a stored failure notice is re-posted first — health and
 *     ask are not even consulted, so re-entering the same
 *     message after a hung/failed first notice post can never
 *     re-ask a possibly-submitted question;
 *  2. a health failure stores its notice before posting it
 *     inside the post hard budget;
 *  3. a stored reply skips ask; an ask failure stores its
 *     notice before posting; a generated answer is stored
 *     before its reply post.
 * Pending is cleared only after every chunk lands; a timeout
 * or exception in any post returns RETRY_LATER with the pending
 * outcome retained for a post-only retry. [healthNotice]
 * returns null when healthy, else the failure notice text.
 */
suspend fun runDirectDmRound(
    pending: DirectDmPending,
    messageId: String,
    chunk: (String) -> List<String>,
    postBudgetMs: Long = DirectDmPolicy.POST_BUDGET_MS,
    healthNotice: suspend () -> String?,
    ask: suspend () -> DirectDmAskOutcome,
    postFailure: suspend (Int, String) -> Unit,
    postReply: suspend (Int, String) -> Unit,
): DirectDmRoundOutcome {
    suspend fun postNotice(notice: String): DirectDmRoundOutcome =
        if (postDirectDmFailureNotice(
                pending, messageId, chunk(notice), postBudgetMs,
                postFailure,
            )) DirectDmRoundOutcome.FAILURE_NOTICE_POSTED
        else DirectDmRoundOutcome.RETRY_LATER
    pending.failure(messageId)?.let { return postNotice(it) }
    healthNotice()?.let { notice ->
        pending.putFailure(messageId, notice)
        return postNotice(notice)
    }
    val reply = pending.reply(messageId)
        ?: when (val outcome = ask()) {
            is DirectDmAskOutcome.Answer -> {
                pending.putReply(messageId, outcome.text)
                outcome.text
            }
            is DirectDmAskOutcome.Failure -> {
                val notice = "发送失败：${outcome.detail}"
                pending.putFailure(messageId, notice)
                return postNotice(notice)
            }
        }
    return try {
        withTimeoutOrNull(postBudgetMs) {
            chunk(reply).forEachIndexed { index, text ->
                postReply(index, text)
            }
            true
        } ?: return DirectDmRoundOutcome.RETRY_LATER
        pending.clear(messageId)
        DirectDmRoundOutcome.REPLY_POSTED
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        // Reply pending retained; cursor must not advance.
        DirectDmRoundOutcome.RETRY_LATER
    }
}

/** Same-site host check: chat.openai.com redirects to
 * chatgpt.com; strict equality judged a healthy page soft. */
object WebSeatHostPolicy {
    fun isSameSite(homeUrl: String, href: String): Boolean {
        fun hostOf(u: String): String = try {
            java.net.URI(u).host?.lowercase() ?: ""
        } catch (e: Exception) { "" }
        val homeHost = hostOf(homeUrl)
        val hrefHost = hostOf(href)
        if (homeHost.isEmpty() || hrefHost.isEmpty()) return false
        if (homeHost == hrefHost) return true
        val homePreset = WebSeatPresets.identify(homeUrl) ?: return false
        val hrefPreset = WebSeatPresets.identify(href) ?: return false
        return homePreset.providerId == hrefPreset.providerId
    }
}

/** 触发闸（纯函数，与 iOS WebSeatGate 同逻辑、同样可单测）。 */
object WebSeatGate {
    /**
     * 门铃规则（Funk 2026-11-28）：带 @ 本席的消息谁发都触发；
     * 不带 @ 的只认机主——机主私聊必答、机主在话题内跟进续话
     * （除非他只 @ 了别人）；其他席位不带 @ 的发言永不触发。
     */
    fun shouldRespond(
        senderId: String,
        ownerAgentId: String,
        seatAgentId: String,
        text: String,
        threadRoot: String?,
        isDM: Boolean,
        handles: List<String>,
        otherHandles: List<String>,
        mentions: List<String>? = null,
        mentionsInvalidReason: String? = null,
        mentionsAll: Boolean = false,
        channelMemberIds: Set<String>? = null,
        diagnostic: ((String) -> Unit)? = null,
        // Server-canonical id when this seat was merged into another
        // seat (322: embedded gpt-web -> chatgpt). Structured
        // mentions and own posts carry the canonical id, while the
        // preset identity stays gpt-web; both name this seat.
        seatAgentAliases: Set<String> = emptySet(),
    ): Boolean {
        val selfIds = seatAgentAliases + seatAgentId
        if (senderId in selfIds) return false
        if (mentionsInvalidReason != null) {
            diagnostic?.invoke("invalid_mentions:$mentionsInvalidReason")
            return false
        }
        // Empty mentions wakes nobody in a channel (structured contract),
        // but the server also sends [] on owner DMs where the peer is the
        // implicit recipient: owner DM is the one exception, it goes
        // direct. Non-empty list is authoritative over body text.
        val fromOwner = OwnerIdentity.isOwner(senderId, ownerAgentId)
        if (mentions != null && mentions.isEmpty()) {
            return mentionsAll || (isDM && fromOwner)
        }
        if (!mentions.isNullOrEmpty()) {
            if (mentions.any { it.isBlank() || it != it.trim() }) {
                diagnostic?.invoke("invalid_mentions:invalid_member_id")
                return false
            }
            val members = channelMemberIds
            if (members == null) {
                diagnostic?.invoke("invalid_mentions:member_snapshot_unavailable")
                return false
            }
            if (mentions.any { it !in members }) {
                diagnostic?.invoke("invalid_mentions:non_member_id")
                return false
            }
            // Server-authorized broadcasts are explicit; otherwise the list
            // takes precedence over body text and owner-thread fallback.
            return mentionsAll || mentions.any { it in selfIds }
        }
        if (mentionsAll) return true
        // Longest handle at a position wins: canonical bare names
        // (@Claude, @GPT) must not swallow a longer address to a
        // different seat (@Claude Chat, @GPT Chat), and a longer
        // own legacy handle (@GPT Chat（网页版）) must not count
        // as addressed elsewhere.
        val ownSpans = handles.filter { it != "@所有人" }
            .flatMap { exactHandleSpans(text, it) }
        val otherSpans = otherHandles
            .flatMap { exactHandleSpans(text, it) }
        // Shadow spans ignore the after-boundary: in
        // "@Claude（网页版）Code" the longer legacy handle is not
        // itself an exact mention (Code attaches to it), but it
        // still proves the bare @Claude prefix was not addressed
        // to this seat.
        val ownShadow = handles.filter { it != "@所有人" }
            .flatMap { exactHandleSpans(text, it, requireAfter = false) }
        val otherShadow = otherHandles
            .flatMap { exactHandleSpans(text, it, requireAfter = false) }
        fun unshadowed(
            spans: List<IntRange>, rivals: List<IntRange>,
        ): Boolean = spans.any { span ->
            rivals.none {
                it.first == span.first && it.last > span.last
            }
        }
        val mentioned = (text.contains("@所有人") &&
            "@所有人" in handles) || unshadowed(ownSpans, otherShadow + ownShadow)
        if (mentioned) return true
        if (!fromOwner) return false
        if (isDM) return true
        val otherOnly = unshadowed(otherSpans, ownShadow + otherShadow)
        return threadRoot != null && !otherOnly
    }

    private fun exactHandleSpans(
        text: String,
        handle: String,
        requireAfter: Boolean = true,
    ): List<IntRange> {
        val spans = mutableListOf<IntRange>()
        var searchFrom = 0
        while (searchFrom <= text.length - handle.length) {
            val start = text.indexOf(handle, startIndex = searchFrom, ignoreCase = true)
            if (start < 0) break
            val end = start + handle.length
            val before = text.getOrNull(start - 1)
            val after = text.getOrNull(end)
            val beforeIsBoundary = before == null || (before != '@' && !isNameCharacter(before))
            val parenthesized = handle.endsWith(")") || handle.endsWith("）")
            val afterIsBoundary = when {
                after == null -> true
                parenthesized -> !isAsciiNameCharacter(after)
                else -> !isNameCharacter(after)
            }
            if (beforeIsBoundary && (!requireAfter || afterIsBoundary)) {
                spans.add(start until end)
            }
            searchFrom = start + 1
        }
        return spans
    }

    private fun isNameCharacter(char: Char): Boolean =
        char.isLetterOrDigit() || char == '_' || char == '-'

    private fun isAsciiNameCharacter(char: Char): Boolean =
        char.code < 128 && (char.isLetterOrDigit() || char == '_' || char == '-')

    /** 提问前剥掉叫本席的 @ 写法（与 Mac 桥同口径）。 */
    fun stripMentions(text: String, handles: List<String>): String {
        var out = text
        // Longest first: stripping @Claude before
        // @Claude（网页版） would leave the suffix behind.
        for (handle in handles.sortedByDescending { it.length }) {
            out = out.replace(handle, "", ignoreCase = true)
        }
        return out.trim()
    }
}

/** 回复分片：平台单条上限 20000 字，留余量按 19900 切（与 iOS 同逻辑）。 */
fun chunkWebSeatText(text: String, limit: Int = 19900): List<String> {
    if (text.length <= limit) return listOf(text)
    val chunks = mutableListOf<String>()
    var rest = text
    while (rest.length > limit) {
        val window = rest.substring(0, limit)
        val newline = window.lastIndexOf('\n')
        if (newline > 0) {
            // 在换行处切并丢掉换行符；硬切时一个字都不许丢。
            chunks.add(rest.substring(0, newline))
            rest = rest.substring(newline + 1)
        } else {
            chunks.add(window)
            rest = rest.substring(limit)
        }
    }
    if (rest.isNotEmpty()) chunks.add(rest)
    return chunks
}

/** Navigation stamp shared by every driver: set on the old
 * document before loading the target page; the new document has
 * no stamp, so probes can tell a stale page from the fresh one.
 * Site-neutral — non-Claude drivers must not reach into
 * [ClaudeSeatScripts] for it. Mirrors iOS WebSeatNavToken. */
object WebSeatNavToken {
    fun script(stamp: String): String = "window.__wcNavTok = '$stamp'; 'ok'"
}


/**
 * claude.ai 页面契约：从 Mac 的 claude-chat 桥已验证驱动（v2.2）
 * 移植——输入框是 `div[contenteditable="true"]`，消息行带
 * `data-testid="assistant-message"`，回复正文在新出现的那行
 * assistant 行的 `.standard-markdown` 块里。
 */
object ClaudeSeatScripts {
    /** Shared composer pick (346 screen-off): the page may
     * carry hidden contenteditables (inert / aria-hidden /
     * display:none / aria-disabled) ahead of the real
     * composer; picking eds[0] or the first sized one typed
     * into / focused the wrong node. Usable = none of those
     * hidden marks; score prefers geometry, then the
     * ProseMirror class, then a prompt/claude aria-label.
     * Zero-size usable composers still pick (screen-off),
     * they just score below any sized one. Returns the pick
     * plus raw eds count and usable-geometry count. */
    // 357: rejection counts per reason (each editor counted
    // under every reason that rejects it, so overlap is
    // visible); usable semantics unchanged from 356r.
    // Counts only, no text. Mirror iOS pickJS.
    const val PICK_JS: String =
        """const wcClaudePick = () => { """ +
            """const eds = Array.from(document.querySelectorAll('div[contenteditable="true"]')); """ +
            """const rej = {ariaDisabled: 0, inert: 0, ariaHidden: 0, hidden: 0, inlineDisplay: 0, inlineVisibility: 0, computedDisplay: 0, computedVisibility: 0}; """ +
            """const usable = eds.filter(e => { """ +
            """var bad = false; """ +
            """if (e.getAttribute('aria-disabled') === 'true') { rej.ariaDisabled++; bad = true; } """ +
            """var n = e; while (n) { """ +
            """if (n.hasAttribute && n.hasAttribute('inert')) { rej.inert++; bad = true; break; } n = n.parentElement; } """ +
            """n = e; while (n) { """ +
            """if (n.getAttribute && n.getAttribute('aria-hidden') === 'true') { rej.ariaHidden++; bad = true; break; } n = n.parentElement; } """ +
            """n = e; while (n) { """ +
            """if (n.hasAttribute && n.hasAttribute('hidden')) { rej.hidden++; bad = true; break; } n = n.parentElement; } """ +
            """n = e; while (n) { """ +
            """if (n.style && n.style.display === 'none') { rej.inlineDisplay++; bad = true; break; } n = n.parentElement; } """ +
            """n = e; while (n) { """ +
            """if (n.style && (n.style.visibility === 'hidden' || n.style.visibility === 'collapse')) { rej.inlineVisibility++; bad = true; break; } n = n.parentElement; } """ +
            """n = e; while (n) { """ +
            """var cs1 = null; try { cs1 = window.getComputedStyle ? window.getComputedStyle(n) : null; } catch (err) {} """ +
            """if (cs1 && cs1.display === 'none') { rej.computedDisplay++; bad = true; break; } n = n.parentElement; } """ +
            """n = e; while (n) { """ +
            """var cs2 = null; try { cs2 = window.getComputedStyle ? window.getComputedStyle(n) : null; } catch (err) {} """ +
            """if (cs2 && (cs2.visibility === 'hidden' || cs2.visibility === 'collapse')) { rej.computedVisibility++; bad = true; break; } n = n.parentElement; } """ +
            """return !bad; }); """ +
            """const scored = usable.map((e, i) => { """ +
            """const label = (e.getAttribute('aria-label') || '').toLowerCase(); """ +
            """const score = """ +
            """(String(e.className || '').indexOf('ProseMirror') >= 0 ? 2 : 0) + """ +
            """((label.indexOf('prompt') >= 0 || label.indexOf('claude') >= 0) ? 1 : 0); """ +
            """return {e: e, score: score, i: i}; }); """ +
            """scored.sort((a, b) => (b.score - a.score) || (a.i - b.i)); """ +
            """return {ce: scored.length ? scored[0].e : null, eds: eds.length, """ +
            """vis: usable.length, rej: rej}; }; """

    const val PROBE: String =
        """(() => { """ + PICK_JS +
            """const pick = wcClaudePick(); """ +
            """const msgs = document.querySelectorAll('[data-testid="assistant-message"], [data-testid="user-message"]').length; """ +
            """const sendPresent = Array.from(document.querySelectorAll('button')).some(x => /发送消息|send message/i.test(x.getAttribute('aria-label') || '')); """ +
            """const wcShown = e => { if (!e) return false; var n = e; while (n) { if ((n.hasAttribute && (n.hasAttribute('hidden') || n.hasAttribute('inert'))) || (n.getAttribute && n.getAttribute('aria-hidden') === 'true') || (n.style && (n.style.display === 'none' || n.style.visibility === 'hidden' || n.style.visibility === 'collapse')) || (typeof window !== 'undefined' && window.getComputedStyle && (function () { try { var cs = window.getComputedStyle(n); return !!cs && (cs.display === 'none' || cs.visibility === 'hidden' || cs.visibility === 'collapse'); } catch (err) { return false; } })())) return false; n = n.parentElement; } return true; }; """ +
            """const loginForm = Array.from(document.querySelectorAll('input[type="password"]')).some(wcShown) || Array.from(document.querySelectorAll('input[type="email"]')).some(e => wcShown(e) && !!e.closest('form') && /log in|sign in|continue with/i.test((e.closest('form').innerText || '') + ' ' + (e.closest('form').action || ''))); """ +
            """const challenge = Array.from(document.querySelectorAll('iframe[src*="challenges.cloudflare.com" i], iframe[src*="turnstile" i], iframe[src*="hcaptcha.com" i], iframe[src*="recaptcha" i]')).some(wcShown); """ +
            // 355 Claude-only: a visible usage-limit notice
            // (alert/dialog/live region, never message rows)
            // or the usage/upgrade page is a limit page,
            // distinct from a merely invisible composer.
            """const limitRe = /hit your (usage )?limit|limit will reset|reached your [^.]{0,40}limit|out of (free )?messages|用量上限|额度已用完|已达[^。]{0,20}上限|使用上限/i; """ +
            """const limitPage = /\/(settings\/usage|upgrade)(\/|$)/.test(location.pathname || '') || Array.from(document.querySelectorAll('[role="alert"],[role="dialog"],[aria-live]')).some(e => wcShown(e) && limitRe.test(e.textContent || e.innerText || '')); """ +
            """const composerEnabled = !!pick.ce && pick.ce.getAttribute('aria-disabled') !== 'true'; """ +
            """return JSON.stringify({href: location.href, path: location.pathname, composer: !!pick.ce, anyComposer: pick.eds > 0, visComposer: pick.vis > 0, composerEnabled: composerEnabled, loginForm: loginForm, challenge: challenge, limitPage: limitPage, readyState: document.readyState || '', sendPresent: sendPresent, msgs: msgs, msgsKnown: true, tok: window.__wcNavTok || '', iw: window.innerWidth, ih: window.innerHeight, edsCount: pick.eds, usableCount: pick.vis, rejAriaDisabled: pick.rej.ariaDisabled, rejInert: pick.rej.inert, rejAriaHidden: pick.rej.ariaHidden, rejHidden: pick.rej.hidden, rejInlineDisplay: pick.rej.inlineDisplay, rejInlineVisibility: pick.rej.inlineVisibility, rejComputedDisplay: pick.rej.computedDisplay, rejComputedVisibility: pick.rej.computedVisibility}); })()"""

    const val ASSISTANT_COUNT: String =
        """document.querySelectorAll('[data-testid="assistant-message"]').length"""

    const val USER_COUNT: String =
        """document.querySelectorAll('[data-testid="user-message"]').length"""

    /** 导航标记：加载目标页之前先打在旧文档上；新文档里没有它，探针据此识别「探到的还是旧页面」。 */
    fun navToken(stamp: String): String = WebSeatNavToken.script(stamp)

    /** 能力探针：输入框必须能真正拿到焦点，否则后面的打字必然失败——在校验阶段就判死。
     * 346: screen-off the document itself has no focus, so
     * activeElement never sticks even on the right composer;
     * that is degraded-ok (typing still lands), not a dead
     * page. Only a focused document where focus does not
     * stick, or no usable composer at all, fails. */
    const val FOCUS_PROBE: String =
        """(() => { """ + PICK_JS +
            """const pick = wcClaudePick(); const ce = pick.ce; """ +
            """if (!ce) return JSON.stringify({ok: false, err: 'no-usable-ce', eds: pick.eds, vis: pick.vis}); """ +
            """ce.focus(); """ +
            """const stuck = document.activeElement === ce || """ +
            """(!!ce.contains && ce.contains(document.activeElement)); """ +
            """const docFocus = document.hasFocus ? document.hasFocus() : true; """ +
            """return JSON.stringify({ok: stuck || !docFocus, stuck: stuck, """ +
            """degraded: !stuck && !docFocus, docFocus: docFocus, """ +
            """eds: pick.eds, vis: pick.vis}); })()"""

    /** 发送确认探针：网址 / 用户消息数 / 输入框是否已清空，三者居一即算发出。 */
    const val CONFIRM: String =
        """(() => { const ce = document.querySelector('div[contenteditable="true"]'); """ +
            """const txt = ce ? (ce.textContent || ce.innerText || '').trim() : ''; """ +
            """const users = document.querySelectorAll('[data-testid="user-message"]').length; """ +
            """return JSON.stringify({path: location.pathname, users: users, composerPresent: !!ce, composerEmpty: !!ce && txt.length === 0}); })()"""

    /** 失败时的页面体检：网址、可见性、焦点、视口尺寸、输入框个数、正文开头。 */
    const val HEALTH: String =
        """(() => { try { return JSON.stringify({href: location.href, title: document.title, """ +
            """vis: document.visibilityState, focus: document.hasFocus(), iw: window.innerWidth, ih: window.innerHeight, """ +
            """eds: document.querySelectorAll('div[contenteditable="true"]').length, """ +
            """body: (document.body ? document.body.textContent : '').slice(0, 200)}); } """ +
            """catch (e) { return JSON.stringify({err: '' + e}); } })()"""

    /**
     * 打字：选「可见的」输入框（页面里可能有多个 contenteditable），
     * 先 focus 并把选区置于末尾——没有选区时 execCommand('insertText')
     * 直接返回 false（245 版只 focus 不设选区，是快失败的头号嫌疑）。
     * insertText 不生效时降级为 paste 事件（ProseMirror 有明确处理），
     * 最后读回编辑器文本核对，宁可判失败也不假装打进去了。
     */
    /** Insert script as data (mirror iOS insertTemplate): the
     * placeholder sits BARE where a JSON string literal belongs.
     * Building the template via insert(placeholder) quotes the
     * placeholder, then WebSeatScriptSet.insert substitutes a
     * quoted literal inside those quotes: JS SyntaxError,
     * evaluateJavascript returns null instantly (334 device
     * TYPE no-return). */
    const val INSERT_TEMPLATE: String =
        """(() => { """ + PICK_JS +
            """const ce = wcClaudePick().ce; """ +
            """if (!ce) return JSON.stringify({ok: false, err: 'no-usable-ce'}); """ +
            """ce.focus(); """ +
            """const sel = window.getSelection(); const range = document.createRange(); """ +
            """range.selectNodeContents(ce); range.collapse(false); """ +
            """sel.removeAllRanges(); sel.addRange(range); """ +
            """let ok = false; try { ok = document.execCommand('insertText', false, __WC_QUESTION_JSON__); } catch (e) { ok = false; } """ +
            """let got = (ce.textContent || ce.innerText || ''); """ +
            """if (!ok || got.trim().length === 0) { """ +
            """try { const dt = new DataTransfer(); dt.setData('text/plain', __WC_QUESTION_JSON__); """ +
            """ce.dispatchEvent(new ClipboardEvent('paste', {clipboardData: dt, bubbles: true, cancelable: true})); } catch (e) {} """ +
            """got = (ce.textContent || ce.innerText || ''); } """ +
            """const q = __WC_QUESTION_JSON__; """ +
            """const hit = got.indexOf(q.slice(0, 20)) >= 0 || got.trim().length >= q.trim().length; """ +
            """const sendBtn = Array.from(document.querySelectorAll('button')).find(x => /发送消息|send message/i.test(x.getAttribute('aria-label') || '')); return JSON.stringify({ok: hit && got.trim().length > 0, typed: got.length, composer_len: got.trim().length, send_disabled: !sendBtn || !!sendBtn.disabled}); })()"""

    fun insert(question: String): String = INSERT_TEMPLATE.replace(
        WebSeatScriptSet.QUESTION_PLACEHOLDER,
        WebSeatScriptSet.jsonStringLiteral(question),
    )

    /** 回车兜底发送（与 iOS ClaudeSeatScripts.sendByEnter 同一份脚本）。 */
    const val SEND_BY_ENTER: String =
        """(() => { const ce = document.querySelector('div[contenteditable="true"]');         if (!ce) return 'no-ce'; ce.focus();         ce.dispatchEvent(new KeyboardEvent('keydown', {key: 'Enter', code: 'Enter', keyCode: 13, bubbles: true}));         return 'enter'; })()"""

    const val SEND: String =
        """(() => { const b = Array.from(document.querySelectorAll('button'))""" +
            """.find(x => /发送消息|send message/i.test(x.getAttribute('aria-label') || '')); """ +
            """if (!b) return JSON.stringify({ok: false, err: 'no-btn'}); """ +
            """if (b.disabled) return JSON.stringify({ok: false, err: 'disabled'}); """ +
            """b.click(); return JSON.stringify({ok: true}); })()"""

    /**
     * 读「最后一行 assistant 回复」：返回行数与最后一行正文。
     * 按下标定位在页面过渡期会错位（新对话导航未落定时行数会瞬时
     * 变化），改以最后一行正文与发送前快照比对判定新回复。
     */
    const val EXTRACT_LAST: String =
        """(() => { const stop = Array.from(document.querySelectorAll('button'))""" +
            """.some(x => /stop|停止/i.test(x.getAttribute('aria-label') || '')); """ +
            """const asst = document.querySelectorAll('[data-testid="assistant-message"]'); """ +
            """const users = document.querySelectorAll('[data-testid="user-message"]').length; """ +
            """const mdCount = document.querySelectorAll('[data-testid="assistant-message"] [class*="standard-markdown"], [data-testid="assistant-message"] .prose').length; """ +
            """let last = ''; let level = 'none'; """ +
            """if (asst.length > 0) { const row = asst[asst.length - 1]; """ +
            """const md = row.querySelector('[class*="standard-markdown"]') || row.querySelector('.prose'); """ +
            """last = ((md ? (md.textContent || md.innerText || '') : '') || '').trim(); if (last) level = 'markdown'; """ +
            """if (!last) { const parts = []; const walk = (node, skip) => { var kids = node.childNodes || []; for (var i = 0; i < kids.length; i++) { var c = kids[i]; if (c.nodeType === 3) { var t = (c.nodeValue || '').trim(); if (!skip && t) parts.push(t); continue; } if (c.nodeType !== 1) continue; var tag = (c.tagName || '').toLowerCase(); var cls = (typeof c.className === 'string') ? c.className : ''; var dt = c.getAttribute ? (c.getAttribute('data-testid') || '') : ''; var s2 = skip || tag === 'button' || tag === 'model-thoughts' || tag === 'script' || tag === 'style' || (c.getAttribute && (c.getAttribute('role') === 'button' || c.getAttribute('role') === 'toolbar' || c.getAttribute('aria-hidden') === 'true')) || (c.hasAttribute && c.hasAttribute('hidden')) || cls.indexOf('sr-only') >= 0 || cls.indexOf('visually-hidden') >= 0 || cls.indexOf('thinking') >= 0 || cls.indexOf('thought') >= 0 || cls.indexOf('tool-use') >= 0 || cls.indexOf('tool_use') >= 0 || dt.indexOf('thinking') >= 0 || dt.indexOf('thought') >= 0 || dt.indexOf('tool') >= 0 || (c.style && (c.style.display === 'none' || c.style.visibility === 'hidden' || c.style.visibility === 'collapse')) || (typeof window !== 'undefined' && window.getComputedStyle && (function () { try { var cs = window.getComputedStyle(c); return !!cs && (cs.display === 'none' || cs.visibility === 'hidden' || cs.visibility === 'collapse'); } catch (err) { return false; } })()); walk(c, s2); } }; walk(row, false); """ +
            """last = parts.join('\n').trim(); if (last) level = 'row-visible'; } } """ +
            """return JSON.stringify({stop: stop, count: asst.length, users: users, text: last, level: level, diag: {rows: asst.length, users: users, rowText: mdCount}, href: location.href}); })()"""

    /** /new 页有输入框且没被弹去登录页，就算已登录（与 iOS 同判据）。 */
    fun probeLooksLoggedIn(href: String, composer: Boolean): Boolean =
        composer && !href.contains("/login") && !href.contains("auth")

    /**
     * Claude 独立引擎的频道流脚本集（Funk 令四腿各自独立、
     * 不共享判定）：物理复制一份判定构建代码（Spec /
     * prelude / scriptSet），spec 只保留 Claude 分支；改
     * Claude 判定只改这里，不影响 GPT / 豆包 / Gemini。
     * 与 iOS ClaudeSeatScripts 同构。拆分时与原
     * SiteSeatScripts 的 claude 分支逐字等价，不改判定
     * 逻辑、选择器与字段。SiteSeatScripts.scriptSet(
     * "claude") 仅作兼容分发入口转到这里；上方 DM 行流
     * 常量（PROBE / CONFIRM / EXTRACT_LAST 等）与
     * WebSeatScriptLibrary 的 claude-web 路由不变。
     */
    private data class Spec(
        val composer: List<String>,
        val send: List<String>,
        val stop: List<String>,
        val replies: String,
        val gemini: Boolean,
        val users: String = "",
        val rows: String = "",
        // Row body selector for wcRowText; provider-scoped so
        // Claude-only blocks never leak into other seats.
        val rowText: String = ".markdown, .prose",
        // Strict body extraction (Claude): only the configured
        // rowText containers count; missing/empty returns empty
        // instead of TreeWalker-sweeping the whole row, so
        // Thinking/tool text never becomes a candidate.
        val strictRowText: Boolean = false,
        val countReliable: Boolean = false,
        // GPT-only opt-ins (344): screen-off stop control may
        // be zero-size and the generating indicator may be the
        // only positive evidence while no assistant row exists.
        // Defaults keep every other seat behaviour-equivalent.
        val stopAnySize: Boolean = false,
        val generatingSr: Boolean = false,
        val structureEmptyPolls: Int = 20,
        // Doubao/Gemini opt-ins (346 screen-off): the send
        // button and composer may be zero-size with the
        // screen off, so wcSendBtn falls back to any-size
        // matches and confirm reads the any-size composer.
        // Defaults keep every other seat's pick unchanged.
        val sendAnySize: Boolean = false,
        val confirmAnyComposer: Boolean = false,
        // Provider-owned send picker override (355r): a
        // Spec may carry its own wcSendBtn JS (selector
        // list via __WC_SEND_SELS__); null keeps the shared
        // pick unchanged. Provider logic lives in its own
        // Spec entry, not in the shared script constructor.
        val sendBtnJs: String? = null,
        // 355 Doubao-only: a ProseMirror empty editor may
        // still carry placeholder / zero-width text, so
        // confirm emptiness is normalized before it is
        // trusted (see the confirm script below). Default
        // keeps every other seat's confirm text unchanged.
        val confirmNormalizedEmpty: Boolean = false,
        // Claude-only: strict body missing/empty falls back to
        // row visible text excluding thinking/tool/button nodes.
        val rowVisibleFallback: Boolean = false,
        // 354r opt-ins: net probe (fetch hook + rAF/interval
        // diagnostics) and no-progress watchdog default OFF
        // so non-opt-in seats keep pre-354 behaviour
        // (behaviour-equivalent, not byte-identical:
        // extract gains inert fields). GPT: probe +
        // watchdog. Gemini: probe only (StreamGenerate).
        // Probe removal/downgrade plan: this is a
        // diagnostic, not a feature. Once device logs
        // settle GPT EXTRACT / Gemini CONFIRM, flip
        // netProbe off per provider (Spec opt-in, no
        // engine change); if counters must stay, downgrade
        // to fetch counting only and drop the resident
        // rAF/interval. Device A/B (probe on/off) before
        // any claim the probe does not alter behaviour.
        val netProbe: Boolean = false,
        val stallPolls: Int = Int.MAX_VALUE,
        // 355 GPT-only risk circuit: an Unusual-activity
        // banner latches a 10-minute page-local breaker;
        // insert/send/enter refuse (no blind retry), the
        // residual draft is cleared before typing and on
        // trip, and confirm never treats that cleared
        // composer as sent evidence. Default OFF keeps
        // every other seat behaviour-equivalent.
        val riskCircuit: Boolean = false,
    )

    // Claude channel spec (332): same frozen extract contract
    // as GPT (rows|replies|turn|main|sr|none + anchors counts).
    // The dedicated Claude row flow (ClaudeSeatScripts, DM
    // verified) is unchanged; this spec only gives the site
    // flow Claude selectors + sr segmentation instead of
    // silently falling through to the generic heuristic.
    private fun spec(): Spec = Spec(
        composer = listOf("div[contenteditable=\"true\"]"),
        send = listOf("button[aria-label*=\"发送消息\"]", "button[aria-label*=\"Send message\" i]"),
        stop = listOf("button[aria-label*=\"Stop\" i]", "button[aria-label*=\"停止\"]"),
        replies = "[data-testid=\"assistant-message\"] [class*=\"standard-markdown\"], [data-testid=\"assistant-message\"] .prose",
        gemini = false,
        countReliable = true,
        users = "[data-testid=\"user-message\"]",
        rows = "[data-testid=\"assistant-message\"]",
        rowText = "[class*=\"standard-markdown\"], .markdown, .prose",
        strictRowText = true,
        rowVisibleFallback = true,
    )

    private fun jsList(values: List<String>): String =
        values.joinToString(",", "[", "]") { "\"" + it.replace("\\", "\\\\").replace("\"", "\\\"") + "\"" }

    private fun prelude(spec: Spec): String {
        // 346 screen-off opt-in only (Doubao/Gemini): visible
        // send button first, then any-size fallback skipping
        // disabled/readOnly/aria-disabled (no size/display
        // check; 343 Doubao device-proven shape). Loop vars
        // are var for Rhino. Non-opt-in seats keep the
        // previous wcPick/wcSendBtn behaviour.
        val wcPickJs = if (spec.sendAnySize) {
            "const wcPick = sels => { for (var i = 0; i < sels.length; i++) { const els = document.querySelectorAll(sels[i]); for (var j = 0; j < els.length; j++) { if (wcVis(els[j])) return els[j]; } } return null; };"
        } else {
            "const wcPick = sels => { for (let i = 0; i < sels.length; i++) { const els = document.querySelectorAll(sels[i]); for (let j = 0; j < els.length; j++) { if (wcVis(els[j])) return els[j]; } } return null; };"
        }
        // 355r: provider-owned picker override from the
        // Spec entry wins; otherwise the shared pick below
        // is unchanged for every seat.
        val wcSendBtnJs = spec.sendBtnJs
            ?.replace("__WC_SEND_SELS__", jsList(spec.send))
            ?: if (spec.sendAnySize) {
            "const wcSendBtn = () => { const vis = wcPick(${jsList(spec.send)}); if (vis) return vis; const sels = ${jsList(spec.send)}; for (var i = 0; i < sels.length; i++) { const els = document.querySelectorAll(sels[i]); for (var j = 0; j < els.length; j++) { const el = els[j]; if (!el.disabled && !el.readOnly && el.getAttribute('aria-disabled') !== 'true' && wcVis(el)) return el; } } return null; };"
        } else {
            "const wcSendBtn = () => wcPick(${jsList(spec.send)});"
        }
        // 354r: strong-stop grading is GPT-only; every
        // other seat's stopStrong mirrors wcStop exactly
        // (pre-354 semantics, incl. sized disabled stop).
        val wcStopStrongJs = if (spec.stallPolls != Int.MAX_VALUE) {
            "const wcStopStrong = () => ${jsList(spec.stop)}.some(sel => Array.from(document.querySelectorAll(sel)).some(e => wcStopVis(e) && !e.disabled && e.getAttribute('aria-disabled') !== 'true'));"
        } else {
            "const wcStopStrong = wcStop;"
        }
        // 354r: fetch hook + rAF/interval probe only for
        // netProbe opt-in seats (GPT/Gemini); other seats'
        // scripts contain no __wcNet at all.
        val wcNetJs = if (spec.netProbe) {
            "const wcNet = (() => { if (window.__wcNet) return window.__wcNet; const n = {convStarted: 0, convHeaders: 0, convBytes: 0, convPrepareStarted: 0, convPrepareHeaders: 0, convPrepareBytes: 0, streamGenerate: 0, fetchTotal: 0, xhrOpenTotal: 0}; window.__wcNet = n; try { const of = window.fetch; if (of && !of.__wcWrapped) { const wf = function(input, init) { n.fetchTotal++; let u = ''; let m = 'GET'; try { u = typeof input === 'string' ? input : (input && input.url) || ''; m = ((init && init.method) || (input && input.method) || 'GET').toUpperCase(); } catch (e) {} const isPrepare = m === 'POST' && /\\/backend-api\\/conversation\\/prepare(\\?|$)/.test(u); const isConv = m === 'POST' && /\\/backend-api\\/conversation(\\?|$)/.test(u); const isStream = u.indexOf('StreamGenerate') >= 0; if (isConv) n.convStarted++; if (isPrepare) n.convPrepareStarted++; if (isStream) n.streamGenerate++; return of.apply(this, arguments); }; wf.__wcWrapped = true; window.fetch = wf; } } catch (e) {} try { const xo = XMLHttpRequest.prototype.open; if (xo && !xo.__wcWrapped) { const wo = function() { n.xhrOpenTotal++; return xo.apply(this, arguments); }; wo.__wcWrapped = true; XMLHttpRequest.prototype.open = wo; } } catch (e) {} return n; })(); " +
            "const wcNetDiag = () => ({convStarted: wcNet.convStarted, convHeaders: wcNet.convHeaders, convBytes: wcNet.convBytes, convPrepareStarted: wcNet.convPrepareStarted, convPrepareHeaders: wcNet.convPrepareHeaders, convPrepareBytes: wcNet.convPrepareBytes, streamGenerate: wcNet.streamGenerate, fetchTotal: wcNet.fetchTotal, xhrOpenTotal: wcNet.xhrOpenTotal, vis: document.visibilityState, hook: window.fetch && window.fetch.__wcWrapped ? 1 : 0, xhr: window.XMLHttpRequest && XMLHttpRequest.prototype.open && XMLHttpRequest.prototype.open.__wcWrapped ? 1 : 0, xhrNative: window.XMLHttpRequest && XMLHttpRequest.prototype.open && /\\[native code\\]/.test(String(XMLHttpRequest.prototype.open)) ? 1 : 0}); " +
            "const wcSample = cs => { const q = sel => { try { return sel ? document.querySelectorAll(sel).length : 0; } catch (e) { return -1; } }; const stops = []; ${jsList(spec.stop)}.forEach(sel => { try { document.querySelectorAll(sel).forEach(e => stops.push(e)); } catch (e) {} }); const a = wcAnchors(); return {primaryRows: q(wcRowsSel), fallbackRows: a.srAsst, turns: a.turns, markdown: a.mainMd, srAssistant: a.srAsst, generatingSr: wcGenerating() ? 1 : 0, stopCount: stops.length, stopDisabled: stops.filter(e => e.disabled || e.getAttribute('aria-disabled') === 'true').length, lastAssistantTextLength: cs && cs.length ? cs[cs.length - 1].length : 0, href: location.href}; };"
        } else {
            ""
        }
        // 355: risk-circuit helpers only for the opt-in
        // seat (GPT); other preludes gain no wcRisk* code.
        val wcRiskJs = if (spec.riskCircuit) {
            "const wcRiskRe = /(unusual activity|异常活动|活动异常)/i; const wcRiskHidden = node => { var n = node; while (n) { if (n.hasAttribute && (n.hasAttribute('hidden') || n.hasAttribute('inert'))) return true; if (n.getAttribute && n.getAttribute('aria-hidden') === 'true') return true; if ((n.style && (n.style.display === 'none' || n.style.visibility === 'hidden' || n.style.visibility === 'collapse')) || (typeof window !== 'undefined' && window.getComputedStyle && (function () { try { var cs = window.getComputedStyle(n); return !!cs && (cs.display === 'none' || cs.visibility === 'hidden' || cs.visibility === 'collapse'); } catch (err) { return false; } })())) return true; n = n.parentElement; } return false; }; const wcRiskBanner = () => { try { return Array.from(document.querySelectorAll('[role=\"alert\"], [role=\"alertdialog\"], [role=\"dialog\"], [role=\"status\"], [aria-live=\"assertive\"], [data-testid*=\"toast\" i], [class*=\"toast\" i], [class*=\"banner\" i]')).some(el => { if (!el || wcRiskHidden(el)) return false; if (el.closest && el.closest('[data-message-author-role], [data-testid^=\"conversation-turn\"], form, [contenteditable]')) return false; const t = (el.textContent || el.innerText || '').trim(); return t.length > 0 && t.length <= 500 && wcRiskRe.test(t); }); } catch (e) { return false; } }; const wcRiskLatched = () => { try { const t = window.__wcRiskCircuitAt || 0; return t > 0 && (Date.now() - t) < 600000; } catch (e) { return false; } }; const wcRiskCheck = () => { const b = wcRiskBanner(); if (b) { try { window.__wcRiskCircuitAt = Date.now(); } catch (e) {} } return b || wcRiskLatched(); }; const wcDraftLen = ce => ce ? wcText(ce).replace(/[\\u200b\\u200c\\u200d\\ufeff\\u00a0]/g, '').trim().length : -1; const wcClearDraft = ce => { if (!ce) return false; if (wcDraftLen(ce) === 0) return true; try { ce.focus(); } catch (e) {} if (ce.tagName === 'TEXTAREA' || ce.tagName === 'INPUT') { try { const setter = Object.getOwnPropertyDescriptor(Object.getPrototypeOf(ce), 'value').set; setter.call(ce, ''); } catch (e) { ce.value = ''; } } else { try { const sel = window.getSelection(); const range = document.createRange(); range.selectNodeContents(ce); sel.removeAllRanges(); sel.addRange(range); } catch (e) {} try { document.execCommand('delete', false, null); } catch (e) {} if (wcDraftLen(ce) > 0) { try { ce.innerHTML = ''; } catch (e) {} } } try { ce.dispatchEvent(new InputEvent('input', {inputType: 'deleteContentBackward', bubbles: true})); } catch (e) {} try { ce.dispatchEvent(new Event('change', {bubbles: true})); } catch (e) {} return wcDraftLen(ce) === 0; };"
        } else {
            ""
        }
        return """
        const wcVis = e => { if (!e || e.disabled || e.readOnly) return false; var n = e; while (n) { if ((n.hasAttribute && (n.hasAttribute('hidden') || n.hasAttribute('inert'))) || (n.getAttribute && n.getAttribute('aria-hidden') === 'true') || (n.style && (n.style.display === 'none' || n.style.visibility === 'hidden' || n.style.visibility === 'collapse')) || (typeof window !== 'undefined' && window.getComputedStyle && (function () { try { var cs = window.getComputedStyle(n); return !!cs && (cs.display === 'none' || cs.visibility === 'hidden' || cs.visibility === 'collapse'); } catch (err) { return false; } })())) return false; n = n.parentElement; } return true; };
        $wcPickJs
        const wcComposer = () => wcPick(${jsList(spec.composer)});
        const wcAnyComposer = () => { const sels = ${jsList(spec.composer)}; for (let i = 0; i < sels.length; i++) { const el = document.querySelector(sels[i]); if (el && !el.disabled && !el.readOnly && wcVis(el)) return el; } return null; };
        $wcSendBtnJs
        const wcNorm = s => (s || '').replace(/\r\n?/g, '\n').split('\n').map(x => x.trim()).filter(x => x.length).join('\n');
        const wcText = ce => wcNorm(ce.value !== undefined && ce.tagName !== 'DIV' ? ce.value : (ce.textContent || ce.innerText || ''));
        const wcRowsSel = ${jsList(listOf(spec.rows))}[0];
        /* 327: row-first extraction. Prefer the .markdown block;
           when absent/empty fall back to the row visible text,
           excluding buttons/toolbars/hidden/sr-only. Never body.
           Strict providers (Claude) never fall back: only the
           configured body containers count, missing/empty is
           empty, so Thinking/tool text cannot pollute replies.
           Block comment only: prelude newlines are flattened to
           spaces below, a line comment would comment out the
           whole script (327 SyntaxError, seat never healthy). */
        const wcRowTextSel = ${jsList(listOf(spec.rowText))}[0];
        const wcStrictRowText = ${spec.strictRowText};
        const wcRowVisibleFallback = ${spec.rowVisibleFallback};
        const wcVisibleText = row => {
          const parts = [];
          const walk = (node, skip) => {
            var kids = node.childNodes || [];
            for (var i = 0; i < kids.length; i++) {
              var c = kids[i];
              if (c.nodeType === 3) {
                var t = (c.nodeValue || '').trim();
                if (!skip && t) parts.push(t);
                continue;
              }
              if (c.nodeType !== 1) continue;
              var tag = (c.tagName || '').toLowerCase();
              var cls = (typeof c.className === 'string') ? c.className : '';
              var dt = c.getAttribute ? (c.getAttribute('data-testid') || '') : '';
              var s2 = skip || tag === 'button' || tag === 'model-thoughts' || tag === 'script' || tag === 'style' || (c.getAttribute && (c.getAttribute('role') === 'button' || c.getAttribute('role') === 'toolbar' || c.getAttribute('aria-hidden') === 'true')) || (c.hasAttribute && c.hasAttribute('hidden')) || cls.indexOf('sr-only') >= 0 || cls.indexOf('visually-hidden') >= 0 || cls.indexOf('thinking') >= 0 || cls.indexOf('thought') >= 0 || cls.indexOf('tool-use') >= 0 || cls.indexOf('tool_use') >= 0 || dt.indexOf('thinking') >= 0 || dt.indexOf('thought') >= 0 || dt.indexOf('tool') >= 0 || (c.style && (c.style.display === 'none' || c.style.visibility === 'hidden' || c.style.visibility === 'collapse')) || (typeof window !== 'undefined' && window.getComputedStyle && (function () { try { var cs = window.getComputedStyle(c); return !!cs && (cs.display === 'none' || cs.visibility === 'hidden' || cs.visibility === 'collapse'); } catch (err) { return false; } })());
              walk(c, s2);
            }
          };
          walk(row, false);
          return parts.join('\n').trim();
        };
        const wcRowText = row => {
          if (wcStrictRowText) {
            const boxes = [];
            if (wcRowTextSel && row.matches && row.matches(wcRowTextSel)) boxes.push(row);
            if (wcRowTextSel) row.querySelectorAll(wcRowTextSel).forEach(el => {
              if (!boxes.some(b => b.contains(el))) boxes.push(el);
            });
            const strict = boxes.map(el => (el.textContent || el.innerText || '').trim())
              .filter(t => t).join('\n').trim();
            if (strict) return strict;
            return wcRowVisibleFallback ? wcVisibleText(row) : '';
          }
          const md = wcRowTextSel ? row.querySelector(wcRowTextSel) : null;
          const mt = md ? (md.textContent || md.innerText || '').trim() : '';
          if (mt) return mt;
          return wcVisibleText(row);
        };
        const wcDiag = () => { const q = sel => { if (!sel) return 0; try { return document.querySelectorAll(sel).length; } catch (e) { return -1; } }; const btn = wcSendBtn(); return {composer: q(${jsList(spec.composer)}.join(',')), send: q(${jsList(spec.send)}.join(',')), send_disabled: !btn || !!btn.disabled || btn.getAttribute('aria-disabled') === 'true', stop: q(${jsList(spec.stop)}.join(',')), users: q(wcUsersSel), rows: q(wcRowsSel), replies: q(wcRepliesSel), rowText: q(wcRowTextSel), strict: wcStrictRowText, fallback: wcRowVisibleFallback, visibleLen: (() => { try { const r = wcRowsSel ? document.querySelector(wcRowsSel) : null; return r ? wcVisibleText(r).length : -1; } catch (e) { return -2; } })(), kids: (() => { try { const r = wcRowsSel ? document.querySelector(wcRowsSel) : null; return r && r.childNodes ? r.childNodes.length : -1; } catch (e) { return -2; } })(), rowTextLen: (() => { try { const r = wcRowsSel ? document.querySelector(wcRowsSel) : null; return r ? ((r.innerText || r.textContent || "").length) : -1; } catch (e) { return -2; } })(), role: (() => { try { const r = wcRowsSel ? document.querySelector(wcRowsSel) : null; return r ? wcRole(r) : ""; } catch (e) { return "err"; } })()}; };
        /* 330: rows=0 on device (assistant row selector dead,
           reply visible in page). Fall back in order: row
           selector, spec.replies, conversation-turn wrappers,
           main .markdown. User turns excluded; never body. */
        const wcRepliesSel = ${jsList(listOf(spec.replies))}[0];
        const wcUsersSel = ${jsList(listOf(spec.users))}[0];
        /* 330r2: every fallback level passes role attribution.
           Positively-user content (role attrs, users selector,
           user bubble, user turn) is never a candidate; the
           last main .markdown level requires a confirmable
           assistant container, else zero candidates rather
           than mistaking the user message for the reply. */
        const wcUserMark = (wcRowsSel ? '[data-message-author-' + 'role="user"], ' : '') + '[data-turn="user"], [data-role="user"], [data-testid="user' + '-message"], [class*="user' + '-message" i]';
        const wcAsstMark = (wcRowsSel ? '[data-message-author-' + 'role="assistant"], ' : '') + '[data-turn="assistant"], [data-role="assistant"], [data-testid="assistant' + '-message"]';
        const wcRole = el => { try {
          let n = el;
          while (n && n !== document.body) {
            if (n.matches && n.matches(wcUserMark)) return 'user';
            if (wcUsersSel && n.matches && n.matches(wcUsersSel)) return 'user';
            if (n.matches && n.matches(wcAsstMark)) return 'assistant';
            if (wcRowsSel && n.matches && n.matches(wcRowsSel)) return 'assistant';
            n = n.parentElement;
          }
          const turn = el.closest ? el.closest('[data-testid^="conversation-turn"], [data-turn]') : null;
          if (turn) {
            if (turn.querySelector(wcUserMark)) return 'user';
            if (wcUsersSel && turn.querySelector(wcUsersSel)) return 'user';
            if (turn.querySelector(wcAsstMark)) return 'assistant'; const sr = turn.querySelector('.sr-only, .visually-hidden'); if (sr && /(ChatGPT|Claude|Gemini|Grok|assistant|\bAI\b|助手|模型).{0,24}(说|said|says|antwortet|répond|dice|diz|言|답)/i.test(sr.textContent || '')) return 'assistant';
          }
        } catch (e) {} return ''; };
        const wcSrAsst = /(ChatGPT|Claude|Gemini|Grok|assistant|\bAI\b|助手|模型).{0,24}(说|said|says|antwortet|répond|dice|diz|言|답)/i; const wcSrUser = /^\s*(You|你|您|あなた|Du|Vous|Tú|Tu)[^\n]{0,12}(said|说|says|sagte|dit|dijiste|disse|言|말)/i; const wcSrAnchors = () => Array.from(document.querySelectorAll('.sr-only, .visually-hidden')).map(el => { const t = (el.textContent || '').trim(); if (!t || t.length > 60) return null; const r = wcSrAsst.test(t) ? 'assistant' : wcSrUser.test(t) ? 'user' : ''; return r ? {el: el, role: r, text: ''} : null; }).filter(Boolean); const wcSrSegments = () => { const anchors = wcSrAnchors(); if (!anchors.length) return []; const mainEl = document.querySelector('main'); const root = (mainEl && anchors.every(x => mainEl.contains(x.el))) ? mainEl : document.body; const w = document.createTreeWalker(root, NodeFilter.SHOW_TEXT); let cur = null, n; while (n = w.nextNode()) { let p = n.parentElement; if (!p) continue; let a = anchors.find(x => x.el === p || x.el.contains(p)); if (a) { cur = a; continue; } if (!cur) continue; if (p.closest('form, nav, aside, header, footer, button, [role="button"], [role="toolbar"], [contenteditable], textarea, script, style, [hidden], [aria-hidden="true"], .sr-only, .visually-hidden')) continue; if ((p.style && (p.style.display === 'none' || p.style.visibility === 'hidden' || p.style.visibility === 'collapse')) || (typeof window !== 'undefined' && window.getComputedStyle && (function () { try { var cs = window.getComputedStyle(p); return !!cs && (cs.display === 'none' || cs.visibility === 'hidden' || cs.visibility === 'collapse'); } catch (err) { return false; } })())) continue; let t = (n.nodeValue || '').trim(); if (/^(ChatGPT|Claude|AI).*(犯错|出错|make mistakes|can make mistakes)/i.test(t)) continue; if (t) cur.text += (cur.text ? '\n' : '') + t; } return anchors; }; let wcLevel = 'none'; const wcAnchors = () => { const q = sel => { try { return document.querySelectorAll(sel).length; } catch (e) { return -1; } }; const segs = wcSrSegments(); return {turns: q('[data-testid^="conversation-turn"]'), dataTurn: q('[data-turn]'), mainMd: q('main .markdown'), srOnly: q('.sr-only, .visually-hidden'), srAsst: segs.filter(x => x.role === 'assistant').length, srUser: segs.filter(x => x.role === 'user').length, segLens: segs.map(x => x.text.length)}; }; const wcCands = () => { wcLevel = 'none'; const out = []; const seen = new Set();
          const push = t => { t = (t || '').trim(); if (t && !seen.has(t)) { seen.add(t); out.push(t); } };
          const grab = (sel, needAsst) => { try { document.querySelectorAll(sel).forEach(el => { const r = wcRole(el); if (r === 'user') return; if (needAsst && r !== 'assistant') return; push(wcRowText(el)); }); } catch (e) {} };
          if (wcRowsSel) { grab(wcRowsSel, true); if (out.length) { wcLevel = 'rows'; return out; } }
          grab(wcRepliesSel, !!wcRowsSel);
          if (out.length) { wcLevel = 'replies'; return out; }
          /* turn/main/sr levels stay reachable for no-rows providers, each still needs positive assistant evidence, zero candidates stays none. */
          const turnSels = ['[data-turn="assistant"]', '[data-testid^="conversation-turn"]'];
          for (let ti = 0; ti < turnSels.length; ti++) { const sel = turnSels[ti];
            try { document.querySelectorAll(sel).forEach(turn => {
              if (wcRole(turn) !== 'assistant') return;
              if (sel.indexOf('conversation-turn') >= 0 && !turn.querySelector('.markdown')) return;
              push(wcRowText(turn));
            }); } catch (e) {}
            if (out.length) { wcLevel = 'turn'; return out; }
          }
          grab('main .markdown.prose, main .markdown', true);
          if (out.length) { wcLevel = 'main'; return out; }
          /* Strict providers: an assistant row with no body
             container must not be rescued by sr segmentation
             sweeping Thinking/tool text. */
          if (!(wcStrictRowText && wcRowsSel && document.querySelector(wcRowsSel))) {
            wcSrSegments().filter(x => x.role === 'assistant').forEach(x => push(x.text));
          }
          if (out.length) wcLevel = 'sr';
          return out; };
        const wcStopVis = e => { if (!e || e.disabled || e.getAttribute('aria-disabled') === 'true') return false; var n = e; while (n) { if ((n.hasAttribute && (n.hasAttribute('hidden') || n.hasAttribute('inert'))) || (n.getAttribute && n.getAttribute('aria-hidden') === 'true') || (n.style && (n.style.display === 'none' || n.style.visibility === 'hidden' || n.style.visibility === 'collapse')) || (typeof window !== 'undefined' && window.getComputedStyle && (function () { try { var cs = window.getComputedStyle(n); return !!cs && (cs.display === 'none' || cs.visibility === 'hidden' || cs.visibility === 'collapse'); } catch (err) { return false; } })())) return false; n = n.parentElement; } return true; };
        const wcStopAnySize = ${spec.stopAnySize};
        const wcGeneratingSr = ${spec.generatingSr};
        /* GPT opt-in: zero-size stop still counts when enabled
           and not display/visibility hidden; disabled, hidden
           and aria-hidden controls never count. */
        const wcStopAny = e => { if (!e || e.disabled || e.getAttribute('aria-disabled') === 'true' || e.hasAttribute('hidden') || e.getAttribute('aria-hidden') === 'true') return false; var n = e; while (n) { if ((n.hasAttribute && (n.hasAttribute('hidden') || n.hasAttribute('inert'))) || (n.getAttribute && n.getAttribute('aria-hidden') === 'true') || (n.style && (n.style.display === 'none' || n.style.visibility === 'hidden' || n.style.visibility === 'collapse')) || (typeof window !== 'undefined' && window.getComputedStyle && (function () { try { var cs = window.getComputedStyle(n); return !!cs && (cs.display === 'none' || cs.visibility === 'hidden' || cs.visibility === 'collapse'); } catch (err) { return false; } })())) return false; n = n.parentElement; } return true; };
        /* GPT opt-in generating evidence: sr/live/status text
           only, short status strings, never reply candidates. */
        const wcGenerating = () => wcGeneratingSr && Array.from(document.querySelectorAll('.sr-only, .visually-hidden, [aria-live], [role="status"]')).some(el => { const t = (el.textContent || '').trim(); return t.length > 0 && t.length <= 80 && /(ChatGPT.*(正在回应|正在生成|思考中)|ChatGPT is (responding|generating|thinking))/i.test(t); });
        const wcStopBtn = () => ${jsList(spec.stop)}.some(sel => Array.from(document.querySelectorAll(sel)).some(wcStopAnySize ? wcStopAny : wcStopVis));
        const wcStop = () => wcStopBtn() || wcGenerating();
        $wcStopStrongJs
        $wcNetJs
        $wcRiskJs
        const wcUsers = () => { const sel = ${jsList(listOf(spec.users))}[0]; const n = sel ? document.querySelectorAll(sel).length : 0; if (n > 0) return n; const turns = new Set(); document.querySelectorAll('[data-turn="user"], [data-testid^="conversation-turn"]').forEach(t => { if (wcRole(t) === 'user') turns.add(t); }); if (turns.size > 0) return turns.size; return wcSrAnchors().filter(x => x.role === 'user').length; };
        const wcRows = () => { const n = wcRowsSel ? document.querySelectorAll(wcRowsSel).length : 0; if (n > 0) return n; const sr = wcSrAnchors().filter(x => x.role === 'assistant').length; return sr > 0 ? sr : wcCands().length; };
    """.trimIndent().replace("\n", " ")
    }

    fun scriptSet(
        // 354 B4 test hook: probe-retirement shape.
        netProbeOverride: Boolean? = null,
    ): WebSeatScriptSet {
        val baseSpec = spec()
        val spec = if (netProbeOverride == null) baseSpec
            else baseSpec.copy(netProbe = netProbeOverride)
        val pre = prelude(spec)
        // 355 GPT-only snippets; empty for every other seat.
        val riskProbeField = if (spec.riskCircuit) "risk: wcRiskCheck(), " else ""
        val riskInsertJs = if (spec.riskCircuit) "if (wcRiskCheck()) { const cleared = wcClearDraft(ce); return JSON.stringify({ok: false, err: 'risk-circuit', risk: true, exact: false, editorOk: false, sendReady: false, typed: 0, composer_len: wcText(ce).length, send_disabled: true, draft_cleared: cleared, diag: wcDiag()}); } if (!exact() && wcDraftLen(ce) > 0 && !wcClearDraft(ce)) { return JSON.stringify({ok: false, err: 'draft-clear-failed', risk: false, exact: false, editorOk: false, sendReady: false, typed: 0, composer_len: wcText(ce).length, send_disabled: true, draft_cleared: false, diag: wcDiag()}); }" else ""
        val riskInsertField = if (spec.riskCircuit) "risk: false, " else ""
        val riskConfirmJs = if (spec.riskCircuit) "const wcRiskNow = wcRiskCheck();" else ""
        val riskConfirmObj = if (spec.riskCircuit) ", {risk: wcRiskNow}" else ""
        val riskExtractField = if (spec.riskCircuit) "risk: wcRiskCheck(), " else ""
        val probe = "(() => { $pre const ce = wcAnyComposer(); const sendPresent = ${jsList(spec.send)}.some(sel => !!document.querySelector(sel)); return JSON.stringify({href: location.href, path: location.pathname, composer: !!ce, visComposer: wcVis(ce), sendPresent: sendPresent, msgs: wcCands().length, msgsKnown: ${spec.countReliable}, tok: window.__wcNavTok || '', ${riskProbeField}iw: window.innerWidth, ih: window.innerHeight}); })()"
        val focus = "(() => { $pre const ce = wcComposer(); if (!ce) return JSON.stringify({ok: false, err: 'no-composer'}); ce.focus(); return JSON.stringify({ok: document.activeElement === ce || ce.contains(document.activeElement)}); })()"
        // Gemini-only Quill lookup (351 screen-off): the
        // instance may hang on .ql-container or another
        // ancestor/subtree node, not ce/rich-textarea; the
        // narrow lookup left DOM text the model never saw,
        // so send stayed missing/disabled (350 tries=10).
        val geminiQuillJs = if (spec.gemini) {
            "const wcFindQuill = ce => { try { var n = ce; " +
                "while (n) { if (n.__quill) return n.__quill; " +
                "n = n.parentElement; } " +
                "var host = ce.closest ? ce.closest('rich-textarea') : null; " +
                "if (host) { var all = host.querySelectorAll('*'); " +
                "for (var i = 0; i < all.length; i++) " +
                "if (all[i].__quill) return all[i].__quill; } " +
                "} catch (e) {} return null; }; " +
                "const wcGeminiResync = ce => { const draft = wcText(ce); " +
                "const diag = {quill_reachable_before: false, " +
                "quill_reachable_after: false, set_text_called: false, " +
                "set_text_ok: false}; if (!draft) return diag; " +
                "const quill = wcFindQuill(ce); " +
                "diag.quill_reachable_before = !!quill; " +
                "if (quill && typeof quill.setText === 'function' && " +
                "(typeof quill.getText !== 'function' || " +
                "wcNorm(quill.getText()) !== draft)) { " +
                "diag.set_text_called = true; " +
                "try { quill.setText(draft + '\\n', 'user'); " +
                "diag.set_text_ok = true; } catch (e) {} } " +
                "diag.quill_reachable_after = !!wcFindQuill(ce); " +
                "return diag; }; " +
                // 357 Gemini-only diag: button inventory
                // (counts by state/label class/hidden chain),
                // visibilityState code and page-level
                // one-shot rAF liveness: kicked latch allows
                // only the first schedule per page, even
                // after its callback completes (357r B1;
                // never recursive, 354 removed the loop).
                // Snapshot reads the previous kick's
                // pending/count/kicked before any kick.
                "const wcGeminiBtnDiag = () => { try { " +
                "const btns = Array.from(document.querySelectorAll('button')); " +
                "const chain = (e, pred) => { var n = e; while (n) { if (pred(n)) return true; n = n.parentElement; } return false; }; " +
                "const cnt = f => btns.filter(f).length; " +
                "const label = e => (e.getAttribute && e.getAttribute('aria-label')) || ''; " +
                "const raf = window.__wcRaf || {count: 0, pending: 0, last: 0, kicked: 0}; " +
                "const out = {btn_total: btns.length, " +
                "role_btn_total: document.querySelectorAll('[role=\"button\"]').length, " +
                "btn_enabled: cnt(e => !e.disabled && e.getAttribute('aria-disabled') !== 'true'), " +
                "btn_disabled: cnt(e => !!e.disabled), " +
                "btn_aria_disabled: cnt(e => e.getAttribute('aria-disabled') === 'true'), " +
                "btn_send_label: cnt(e => /send|发送/i.test(label(e))), " +
                "btn_mic_label: cnt(e => /mic|microphone|语音|麦克风/i.test(label(e))), " +
                "btn_hidden: cnt(e => chain(e, n => !!(n.hasAttribute && n.hasAttribute('hidden')))), " +
                "btn_aria_hidden: cnt(e => chain(e, n => !!(n.getAttribute && n.getAttribute('aria-hidden') === 'true'))), " +
                "btn_inert: cnt(e => chain(e, n => !!(n.hasAttribute && n.hasAttribute('inert')))), " +
                "btn_inline_hidden: cnt(e => chain(e, n => !!(n.style && (n.style.display === 'none' || n.style.visibility === 'hidden' || n.style.visibility === 'collapse')))), " +
                "btn_computed_hidden: cnt(e => chain(e, n => { try { var cs = window.getComputedStyle ? window.getComputedStyle(n) : null; return !!cs && (cs.display === 'none' || cs.visibility === 'hidden' || cs.visibility === 'collapse'); } catch (err) { return false; } })), " +
                "btn_submit: cnt(e => ((e.getAttribute('type') || '').toLowerCase() === 'submit')), " +
                "visibility_state: document.visibilityState === 'visible' ? 1 : document.visibilityState === 'hidden' ? 2 : document.visibilityState === 'prerender' ? 3 : 0, " +
                "doc_hidden: document.hidden ? 1 : 0, " +
                "doc_focus: document.hasFocus && document.hasFocus() ? 1 : 0, " +
                "raf_count: raf.count || 0, raf_pending: raf.pending ? 1 : 0, raf_kicked: raf.kicked ? 1 : 0, " +
                "raf_age_ms: raf.last ? Math.max(0, Math.round(Date.now() - raf.last)) : -1}; " +
                "if (!raf.kicked && !raf.pending && typeof requestAnimationFrame === 'function') { raf.kicked = 1; raf.pending = 1; window.__wcRaf = raf; try { requestAnimationFrame(() => { raf.count = (raf.count || 0) + 1; raf.pending = 0; raf.last = Date.now(); }); } catch (e) { raf.pending = 0; } } " +
                "return out; } catch (e) { return {btn_total: -1}; } }; "
        } else {
            ""
        }
        val geminiState = if (spec.gemini) """
            const host = ce.closest('rich-textarea');
            const quill = wcFindQuill(ce);
            const quillOk = !quill || typeof quill.getText !== 'function' || wcNorm(quill.getText()).replace(/\s+/g, '') === wcNorm(q).replace(/\s+/g, '');
            const editorOk = !ce.classList.contains('ql-blank') && quillOk;
            const quillReachable = !!quill;
            const quillLen = quill && typeof quill.getText === 'function' ? wcNorm(quill.getText()).length : -1;
        """ else "const editorOk = true; const quillReachable = false; const quillLen = -1;"
        val geminiInsert = if (spec.gemini) """
            /* 334 device: DOM text exact but Quill model blank
               (editorOk/sendReady false, draft never sends).
               Drive Quill itself first so its model, ql-blank
               class and the send button all agree. */
            try { const host0 = ce.closest('rich-textarea');
              const quill0 = wcFindQuill(ce);
              if (quill0 && typeof quill0.setText === 'function') {
                quill0.setText(q + '\n', 'user');
                if (typeof quill0.setSelection === 'function') quill0.setSelection(q.length, 0, 'user');
                ce.dispatchEvent(new InputEvent('input', {inputType: 'insertText', data: q, bubbles: true}));
                if (host0) { host0.dispatchEvent(new Event('input', {bubbles: true})); host0.dispatchEvent(new Event('change', {bubbles: true})); }
              } } catch (e) {}
        """ else ""
        val insert = """(() => { $pre $geminiQuillJs const ce = wcComposer();
            if (!ce) return JSON.stringify({ok: false, err: 'no-composer'});
            const q = __WC_QUESTION_JSON__; ce.focus();
            $geminiInsert
            /* 357 device: multiline q lands as <p> per line;
               textContent concatenates blocks with no newline
               (typed 965 vs composer_len 962, diff = 3 breaks),
               so exact compares whitespace-stripped text. */
            const wcFoldWs = t => wcNorm(t).replace(/\s+/g, '');
            const exact = () => wcFoldWs(wcText(ce)) === wcFoldWs(q);
            const selectAll = () => { const sel = window.getSelection(); const range = document.createRange();
              range.selectNodeContents(ce); sel.removeAllRanges(); sel.addRange(range); };
            $riskInsertJs
            if (exact()) {
              /* Quill-first insert already landed; do not let the
                 generic fallbacks re-type over it. */
            } else if (ce.tagName === 'TEXTAREA' || ce.tagName === 'INPUT') {
              const setter = Object.getOwnPropertyDescriptor(Object.getPrototypeOf(ce), 'value').set;
              setter.call(ce, q); ce.dispatchEvent(new InputEvent('input', {inputType: 'insertText', data: q, bubbles: true}));
            } else {
              selectAll();
              try { document.execCommand('insertText', false, q); } catch (e) {}
              if (!exact()) { try { const dt = new DataTransfer(); dt.setData('text/plain', q);
                selectAll(); ce.dispatchEvent(new ClipboardEvent('paste', {clipboardData: dt, bubbles: true, cancelable: true})); } catch (e) {} }
              if (!exact()) { try { selectAll();
                ce.dispatchEvent(new InputEvent('beforeinput', {inputType: 'insertText', data: q, bubbles: true, cancelable: true})); } catch (e) {} }
              if (!exact()) { const esc = q.split('\n').map(line => '<p>' +
                line.replace(/&/g, '&amp;').replace(/</g, '&lt;').replace(/>/g, '&gt;') + '</p>').join('');
                ce.innerHTML = esc;
                ce.dispatchEvent(new InputEvent('input', {inputType: 'insertText', data: q, bubbles: true})); }
            }
            $geminiState
            const btn = wcSendBtn();
            const sendReady = !!btn && !btn.disabled && btn.getAttribute('aria-disabled') !== 'true';
            const ok = exact() && editorOk;
            return JSON.stringify({ok: ok, exact: exact(), editorOk: editorOk, sendReady: sendReady, typed: q.length, composer_len: wcText(ce).length, send_disabled: !sendReady, quill_reachable: quillReachable, quill_len: quillLen, actual: wcText(ce).length, ${riskInsertField}geminiDiag: ${if (spec.gemini) "wcGeminiBtnDiag()" else "null"}, diag: wcDiag()});
          })()""".replace("\n", " ")
        // Gemini-only send (346 screen-off): the draft may sit
        // in a zero-size composer with Quill's model out of
        // sync, so the click alone never submits. Re-sync
        // Quill from the DOM draft, focus, fire input/change,
        // then the same send-button click as every seat.
        // Non-Gemini send keeps the previous click text.
        val send = if (spec.gemini) {
            "(() => { $pre $geminiQuillJs const ce = wcComposer() || wcAnyComposer(); " +
                "var diag = {quill_reachable_before: false, quill_reachable_after: false, set_text_called: false, set_text_ok: false}; " +
                "if (ce) { const host = ce.closest ? ce.closest('rich-textarea') : null; " +
                "const draft = wcText(ce); diag = wcGeminiResync(ce); " +
                "ce.focus(); " +
                "try { ce.dispatchEvent(new InputEvent('input', {inputType: 'insertText', data: draft, bubbles: true})); } catch (e) {} " +
                "if (host) { try { host.dispatchEvent(new Event('input', {bubbles: true})); host.dispatchEvent(new Event('change', {bubbles: true})); } catch (e) {} } } " +
                "const b = wcSendBtn(); var r = 'no-send-btn'; " +
                "if (b && !b.disabled && b.getAttribute('aria-disabled') !== 'true') { b.click(); r = 'clicked'; } " +
                "Object.assign(diag, wcGeminiBtnDiag()); diag.r = r; return JSON.stringify(diag); })()"
        } else if (spec.riskCircuit) {
            // 355 GPT: risk banner/latch -> clear draft, no
            // click, explicit refusal (engine retries then
            // re-refuse; never a blind send).
            "(() => { $pre if (wcRiskCheck()) { const wcRiskCe = wcComposer() || wcAnyComposer(); if (wcRiskCe) wcClearDraft(wcRiskCe); return 'risk-circuit'; } const b = wcSendBtn(); if (b && !b.disabled && b.getAttribute('aria-disabled') !== 'true') { b.click(); return 'clicked'; } return 'no-send-btn'; })()"
        } else {
            "(() => { $pre const b = wcSendBtn(); if (b && !b.disabled && b.getAttribute('aria-disabled') !== 'true') { b.click(); return 'clicked'; } return 'no-send-btn'; })()"
        }
        // Gemini-only enter (346): any-size composer plus the
        // full keydown/keypress/keyup sequence with legacy
        // keyCode/which pinned to 13 (Quill/Angular handlers
        // key off different fields). Non-Gemini enter keeps
        // the previous single-keydown text.
        val enter = if (spec.gemini) {
            "(() => { $pre $geminiQuillJs const ce = wcComposer() || wcAnyComposer(); " +
                "if (!ce) return JSON.stringify(Object.assign({r: 'no-composer', quill_reachable_before: false, quill_reachable_after: false, set_text_called: false, set_text_ok: false}, wcGeminiBtnDiag())); " +
                "const diag = wcGeminiResync(ce); ce.focus(); " +
                "['keydown', 'keypress', 'keyup'].forEach(function (t) { " +
                "var ev = new KeyboardEvent(t, {key: 'Enter', code: 'Enter', bubbles: true, cancelable: true}); " +
                "try { Object.defineProperty(ev, 'keyCode', {value: 13}); } catch (e) {} " +
                "try { Object.defineProperty(ev, 'which', {value: 13}); } catch (e) {} " +
                "ce.dispatchEvent(ev); }); Object.assign(diag, wcGeminiBtnDiag()); diag.r = 'enter'; return JSON.stringify(diag); })()"
        } else if (spec.riskCircuit) {
            // 355 GPT: Enter fallback is also circuit-broken.
            "(() => { $pre if (wcRiskCheck()) { const wcRiskCe = wcComposer() || wcAnyComposer(); if (wcRiskCe) wcClearDraft(wcRiskCe); return 'risk-circuit'; } const ce = wcComposer(); if (!ce) return 'no-composer'; ce.focus(); ce.dispatchEvent(new KeyboardEvent('keydown', {key: 'Enter', code: 'Enter', keyCode: 13, bubbles: true})); return 'enter'; })()"
        } else {
            "(() => { $pre const ce = wcComposer(); if (!ce) return 'no-composer'; ce.focus(); ce.dispatchEvent(new KeyboardEvent('keydown', {key: 'Enter', code: 'Enter', keyCode: 13, bubbles: true})); return 'enter'; })()"
        }
        // confirmAnyComposer opt-in (Doubao/Gemini): a
        // zero-size composer still proves present/empty.
        // Non-opt-in confirm keeps wcComposer() only.
        val confirmCe = if (spec.confirmAnyComposer) {
            "wcComposer() || wcAnyComposer()"
        } else {
            "wcComposer()"
        }
        // 352 Gemini-only confirm evidence: normalized-empty
        // (ql-blank OR zero-width/nbsp-stripped text empty),
        // prompt-carrying user-query node (strong signal;
        // the question placeholder is substituted by
        // WebSeatScriptSet.confirmFor, absent in driver
        // packages -> userMatch stays false), and generating
        // (stop control at any size, screen-off geometry).
        // Non-Gemini confirm text is unchanged.
        val geminiConfirmJs = if (spec.gemini) {
            "const wcStripZw = s => (s || '').replace(/[\\u200b\\u200c\\u200d\\ufeff\\u00a0]/g, ''); " +
                "const wcEmptyNorm = !!ce && (ce.classList.contains('ql-blank') && wcStripZw(wcText(ce)).trim().length === 0); " +
                "const wcPrompt = wcStripZw(wcNorm(__WC_QUESTION_JSON__)); " +
                "const wcUserNodes = Array.from(document.querySelectorAll('user-query')); " +
                "const wcUserMatch = wcPrompt.length > 0 && wcUserNodes.slice(__WC_BEFORE_USERS__).some(n => wcStripZw(wcNorm(n.textContent || n.innerText || '')).indexOf(wcPrompt.slice(0, 120)) >= 0); " +
                "const wcGeneratingNow = ${jsList(spec.stop)}.some(sel => Array.from(document.querySelectorAll(sel)).some(wcStopAny)); " +
                "const wcGeminiConfirm = {composerEmpty: wcEmptyNorm, qlBlank: !!ce && ce.classList.contains('ql-blank'), composerLenNorm: ce ? wcStripZw(wcText(ce)).trim().length : -1, userMatch: wcUserMatch, generating: wcGeneratingNow, " +
                // 354 B4: probe retired (netProbe=false) must
                // not ReferenceError on wcNet; zero fields keep
                // confirm fail-closed (uncertain, no resend).
                (if (spec.netProbe) "streamGenerate: wcNet.streamGenerate, hook: wcNetDiag().hook, xhr: wcNetDiag().xhr, xhrNative: wcNetDiag().xhrNative, fetchTotal: wcNet.fetchTotal, xhrOpenTotal: wcNet.xhrOpenTotal}; "
                 else "streamGenerate: 0, hook: 0, xhr: 0, xhrNative: 0, fetchTotal: 0, xhrOpenTotal: 0}; ")
        } else {
            "const wcGeminiConfirm = {}; "
        }
        // 355 Doubao-only confirm evidence: normalized
        // emptiness (zero-width/nbsp stripped, placeholder
        // text equal to the placeholder attribute counts
        // as empty; any other draft text stays non-empty,
        // fail-closed) plus any-size generating for
        // diagnostics. Non-opt-in confirm text unchanged.
        val doubaoConfirmJs = if (spec.confirmNormalizedEmpty) {
            "const wcStripZw = s => (s || '').replace(/[\\u200b\\u200c\\u200d\\ufeff\\u00a0]/g, ''); " +
                "const wcPlaceholder = ce ? (ce.getAttribute('data-placeholder') || ce.getAttribute('aria-placeholder') || ce.getAttribute('placeholder') || '') : ''; " +
                "const wcComposerNorm = ce ? wcStripZw(wcText(ce)).trim() : ''; " +
                "const wcPlaceholderNorm = wcStripZw(wcNorm(wcPlaceholder)).trim(); " +
                "const wcEmptyNorm = !!ce && (wcComposerNorm.length === 0 || (wcPlaceholderNorm.length > 0 && wcComposerNorm === wcPlaceholderNorm)); " +
                "const wcGeneratingNow = ${jsList(spec.stop)}.some(sel => Array.from(document.querySelectorAll(sel)).some(wcStopAny)); " +
                "const wcDoubaoConfirm = {composerEmpty: wcEmptyNorm, composerLenNorm: ce ? wcComposerNorm.length : -1, generating: wcGeneratingNow}; "
        } else {
            ""
        }
        val confirmEmptyJs = when {
            spec.gemini -> "wcGeminiConfirm.composerEmpty"
            spec.confirmNormalizedEmpty ->
                "wcDoubaoConfirm.composerEmpty"
            spec.riskCircuit ->
                "!!ce && wcText(ce).length === 0 && !wcRiskNow"
            else -> "!!ce && wcText(ce).length === 0"
        }
        val confirm = if (spec.confirmNormalizedEmpty) {
            "(() => { $pre const ce = $confirmCe; $doubaoConfirmJs return JSON.stringify(Object.assign({path: location.pathname, blocks: wcCands().length, users: wcUsers(), rows: wcRows(), composerPresent: !!ce, composerEmpty: $confirmEmptyJs, diag: wcDiag()}, wcDoubaoConfirm)); })()"
        } else {
            "(() => { $pre const ce = $confirmCe; $geminiConfirmJs $riskConfirmJs return JSON.stringify(Object.assign({path: location.pathname, blocks: wcCands().length, users: wcUsers(), rows: wcRows(), composerPresent: !!ce, composerEmpty: $confirmEmptyJs, diag: wcDiag()}, wcGeminiConfirm$riskConfirmObj)); })()"
        }
        val extractNetJs = if (spec.netProbe) {
            "net: wcNetDiag(), sample: wcSample(wcCs), "
        } else {
            ""
        }
        val extract = "(() => { $pre const wcCs = wcCands(); return JSON.stringify({stop: wcStop(), stopStrong: wcStopStrong(), stopBtn: wcStopBtn(), generatingSr: wcGenerating(), $extractNetJs" +
            "${riskExtractField}emptyPolls: ${spec.structureEmptyPolls}, stallPolls: ${spec.stallPolls}, candidates: wcCs, users: wcUsers(), rows: wcRows(), level: wcLevel, anchors: wcAnchors(), diag: wcDiag(), path: location.pathname, href: location.href}); })()"
        val health = "(() => { try { $pre return JSON.stringify({href: location.href, title: document.title, vis: document.visibilityState, focus: document.hasFocus(), iw: window.innerWidth, ih: window.innerHeight, eds: wcComposer() ? 1 : 0, body: (document.body ? document.body.textContent : '').slice(0, 200)}); } catch (e) { return JSON.stringify({err: '' + e}); } })()"
        return WebSeatScriptSet(probe, focus, insert, send, enter, confirm, extract, health)
    }
}

/**
 * 352 Claude login three-state (mirror iOS ClaudeLoginPolicy).
 * 351: any_composer=1 composer=0 vis_composer=0 inner
 * 392x872 — the only composer was hidden (display/aria), so
 * the usable-composer boolean read logged-out for 20 polls
 * and duty went offline. A hidden composer is not a logout:
 * only strong negative evidence (login URL, visible login
 * form) is LOGGED_OUT; composer DOM presence on the Claude
 * site with no strong negative is LOGGED_IN even at zero
 * geometry; everything else is UNKNOWN and must not clear
 * the previous state. Reason codes are diag counts only.
 */
object ClaudeLoginPolicy {
    enum class State { LOGGED_IN, LOGGED_OUT, UNKNOWN }

    enum class Reason(val code: Int) {
        COMPOSER_VISIBLE(1), COMPOSER_HIDDEN(2),
        LOGIN_URL(3), LOGIN_FORM(4), CHALLENGE(5),
        PAGE_LOADING(6), DOM_NOT_READY(7), LAYOUT_ZERO(8),
        PROBE_NULL(9), OFF_SITE(10),
        // Challenge widget coexisting with a composer:
        // explicitly NOT a strong negative (see classify).
        CHALLENGE_WITH_COMPOSER(11),
        // 355: visible usage-limit page/notice. UNKNOWN,
        // never LOGGED_OUT and never a quota verdict:
        // login three-state does not judge quota, it only
        // separates this from COMPOSER_HIDDEN so health
        // stays SOFT instead of claiming into a limit page.
        LIMIT_PAGE(12),
    }

    data class Verdict(val state: State, val reason: Reason) {
        /** Strong negative: counts toward early stop.
         *  A challenge counts only when no composer exists
         *  at all (Reason.CHALLENGE); with any composer
         *  present classify never emits that reason. */
        val strongNegative: Boolean
            get() = state == State.LOGGED_OUT ||
                reason == Reason.CHALLENGE
    }

    fun classify(
        href: String?,
        anyComposer: Boolean,
        visibleComposer: Boolean,
        loginForm: Boolean,
        challenge: Boolean,
        readyState: String,
        innerWidth: Int,
        innerHeight: Int,
        // 355 Claude-only opt-in (probe limitPage); other
        // drivers never emit it and keep the default.
        limitPage: Boolean = false,
    ): Verdict {
        if (href == null) {
            return Verdict(State.UNKNOWN, Reason.PROBE_NULL)
        }
        val h = href.lowercase()
        if (h.contains("/login") || h.contains("/signin")) {
            return Verdict(State.LOGGED_OUT, Reason.LOGIN_URL)
        }
        val claudeSite = ClaudeSitePolicy.isClaudeSite(href)
        // Visible login form has the highest priority
        // (GPT B2, mirror iOS): it beats a visible
        // composer, a hidden composer and a challenge
        // widget alike — visibleComposer + loginForm +
        // challenge is LOGGED_OUT on both ends, never
        // LOGGED_IN or UNKNOWN over a stale state.
        if (loginForm) {
            return Verdict(State.LOGGED_OUT, Reason.LOGIN_FORM)
        }
        // 355: limit page beats composer visibility (a
        // hidden or even visible composer beside a limit
        // notice is not ready), but it is not a logout and
        // not a quota judgement: UNKNOWN, not strong
        // negative, previous known state is preserved by
        // merge. Off-site limit text never counts; the
        // usage/upgrade path counts even if an older probe
        // did not report limitPage.
        val limitPath = try {
            val p = java.net.URI(href.trim()).path ?: ""
            p == "/settings/usage" ||
                p.startsWith("/settings/usage/") ||
                p == "/upgrade" || p.startsWith("/upgrade/")
        } catch (_: Exception) {
            false
        }
        if (claudeSite && (limitPage || limitPath)) {
            return Verdict(State.UNKNOWN, Reason.LIMIT_PAGE)
        }
        // Visible composer beats a resident challenge
        // widget (Cloudflare/reCAPTCHA badge): positive
        // evidence when no login form is visible.
        if (claudeSite && visibleComposer) {
            return Verdict(
                State.LOGGED_IN, Reason.COMPOSER_VISIBLE)
        }
        if (challenge) {
            // Challenge + a (hidden) composer coexisting is
            // not a strong negative: only a challenge with
            // no composer at all counts toward early stop.
            // On the Claude site the hidden composer is the
            // same LOGGED_IN evidence as without the widget;
            // off-site it stays UNKNOWN but still never
            // counts as strong negative.
            if (!anyComposer) {
                return Verdict(State.UNKNOWN, Reason.CHALLENGE)
            }
            if (claudeSite) {
                return Verdict(
                    State.LOGGED_IN,
                    if (innerWidth <= 0 || innerHeight <= 0) {
                        Reason.LAYOUT_ZERO
                    } else {
                        Reason.COMPOSER_HIDDEN
                    },
                )
            }
            return Verdict(
                State.UNKNOWN, Reason.CHALLENGE_WITH_COMPOSER)
        }
        if (!claudeSite) {
            return Verdict(
                State.UNKNOWN,
                if (h.isBlank() || h == "about:blank") {
                    Reason.PAGE_LOADING
                } else {
                    Reason.OFF_SITE
                },
            )
        }
        if (anyComposer) {
            return Verdict(
                State.LOGGED_IN,
                when {
                    visibleComposer -> Reason.COMPOSER_VISIBLE
                    innerWidth <= 0 || innerHeight <= 0 ->
                        Reason.LAYOUT_ZERO
                    else -> Reason.COMPOSER_HIDDEN
                },
            )
        }
        return Verdict(
            State.UNKNOWN,
            if (readyState == "loading" ||
                readyState == "interactive") {
                Reason.PAGE_LOADING
            } else {
                Reason.DOM_NOT_READY
            },
        )
    }

    /** UNKNOWN never clears a known previous state (stale
     * beats false logout); a definite verdict replaces it.
     * The 600 s TTL is measured on a monotonic clock
     * (elapsedRealtime): wall-clock jumps must not expire
     * or resurrect a known state. */
    const val UNKNOWN_STALE_MS: Long = 600_000L

    /** Age of the previous definite verdict on the
     *  monotonic clock; 0 stamp = never known, age is
     *  unbounded so UNKNOWN cannot merge over nothing. */
    fun previousAgeMs(
        lastStateAtMonotonicMs: Long,
        nowMonotonicMs: Long,
    ): Long =
        if (lastStateAtMonotonicMs == 0L) {
            Long.MAX_VALUE
        } else {
            nowMonotonicMs - lastStateAtMonotonicMs
        }

    fun merge(
        previous: State?,
        next: State,
        previousAgeMs: Long = 0L,
    ): State =
        if (next == State.UNKNOWN && previous != null &&
            previous != State.UNKNOWN &&
            previousAgeMs <= UNKNOWN_STALE_MS) {
            previous
        } else {
            next
        }

    /** Consecutive strong negatives before probeLogin may
     * stop early instead of burning all 20 polls. */
    const val STRONG_NEGATIVE_EARLY_STOP: Int = 3

    /** UNKNOWN backoff between probeLogin polls (ms): grows
     * with the unknown streak, capped — intermediate states
     * get time to settle instead of a fixed 500 ms hammer. */
    fun unknownBackoffMs(unknownStreak: Int): Long =
        (500L * (unknownStreak + 1)).coerceAtMost(2_000L)
}

/**
 * 352 Gemini send-confirm state machine (mirror iOS
 * GeminiConfirmPolicy). 351: Quill reachable, draft typed,
 * composer never emptied, CONFIRM failed — the old confirm
 * had no strong signal (user node carrying the prompt) and
 * no generating signal, and composer-empty counted
 * zero-width residue as a draft. Strong confirmation is
 * only a new user-query node (after [beforeUsers]) whose
 * text matches the prompt. Auxiliary signals (generating,
 * normalized-empty composer) never confirm alone; they
 * only keep the verdict SENT_UNCERTAIN instead of
 * SUBMIT_FAILED. SUBMIT_FAILED requires the draft provably
 * never left (composer present and non-empty, user count
 * unchanged, no match, not generating) at poll exhaustion
 * — the only state a re-send may retry from.
 */
object GeminiConfirmPolicy {
    enum class State(val code: Int) {
        PREPARED(0), SUBMITTING(1), SENT_CONFIRMED(2),
        SENT_UNCERTAIN(3), SUBMIT_FAILED(4),
    }

    fun decide(
        beforeUsers: Int,
        users: Int,
        userMatch: Boolean,
        generating: Boolean,
        composerPresent: Boolean,
        composerEmptyNorm: Boolean,
        pollsExhausted: Boolean,
        streamGenerate: Int = 0,
        // 354r2: page-lifetime cumulative count; only the
        // delta over the pre-send baseline proves this
        // round reached the network. Null baseline (the
        // pre-send snapshot failed) is unconditionally
        // fail-closed (GPT B1): SENT_UNCERTAIN even at
        // count 0, never resend. A count below the
        // baseline means the document was replaced and
        // the counter reset (Claude B1): also uncertain.
        // NOTE: fetch-hook visibility of StreamGenerate
        // itself is NOT yet device-verified (the page may
        // cache fetch or use XHR); a non-growing count is
        // NOT evidence the ask never left and never alone
        // authorises a resend -- SUBMIT_FAILED below
        // rests on the draft-provably-present evidence.
        beforeStreamGenerate: Int? = 0,
        // 354r3 GPT B1: draft still present + users not
        // grown + not generating + count not growing do
        // NOT prove the request never left (fetch hook
        // may miss XHR/cached fetch). SUBMIT_FAILED --
        // the only resend state -- additionally requires
        // reliable unsent evidence, which no current
        // probe provides (default false, engine never
        // sets it until probe coverage is device-proven).
        reliableUnsentEvidence: Boolean = false,
    ): State = when {
        // Strong confirmation only: this attempt's user
        // node appeared. Auxiliary signals (generating,
        // normalized-empty) never confirm alone.
        userMatch && users > beforeUsers ->
            State.SENT_CONFIRMED
        // 354 anti-duplicate: a StreamGenerate request
        // already left the page, so the ask may exist
        // server-side even if the DOM never updated.
        beforeStreamGenerate == null ||
            streamGenerate != beforeStreamGenerate ->
            State.SENT_UNCERTAIN
        !pollsExhausted -> State.SENT_UNCERTAIN
        reliableUnsentEvidence && composerPresent &&
            !composerEmptyNorm &&
            users <= beforeUsers && !userMatch &&
            !generating ->
            State.SUBMIT_FAILED
        else -> State.SENT_UNCERTAIN
    }

    /** A re-send (enter/send retry) is allowed only from
     * SUBMIT_FAILED evidence: draft still present, user
     * count has not grown, no prompt-carrying user node,
     * not generating. Checked again on a fresh snapshot
     * immediately before every retry click, never blind. */
    fun mayResend(state: State): Boolean =
        state == State.SUBMIT_FAILED
}

/** One parsed Gemini confirm snapshot (counts/flags only). */
data class GeminiConfirmSnapshot(
    val composerPresent: Boolean = false,
    val composerEmpty: Boolean = false,
    val users: Int = 0,
    val userMatch: Boolean = false,
    val generating: Boolean = false,
    val qlBlank: Boolean = false,
    // 354: cumulative StreamGenerate requests observed
    // in-page; only growth over the pre-send baseline
    // proves this round reached the network.
    val streamGenerate: Int = 0,
    val composerLen: Int = -1,
    // 354r2 probe liveness: hook=fetch wrapper still
    // installed, xhr=XMLHttpRequest.open wrapped by us
    // (always 0 today), xhrNative=open still native.
    // delta=0 with hook=0 is unreadable, not "unsent".
    val hook: Int = -1,
    val xhr: Int = -1,
    val xhrNative: Int = -1,
    // 354r3 Claude: pure counters through our wrappers.
    // fetchTotal>0 + streamGenerate flat = wrapper sees
    // fetch traffic but no StreamGenerate; fetchTotal==0
    // = wrapper blind, delta=0 unreadable.
    val fetchTotal: Int = -1,
    val xhrOpenTotal: Int = -1,
)

data class GeminiConfirmOutcome(
    val confirmed: Boolean,
    val state: GeminiConfirmPolicy.State,
    val snapshot: GeminiConfirmSnapshot,
    /** Last eval was fresh (parsed); false = null/unparseable
     *  tail, stale cache was not terminal-judged. */
    val fresh: Boolean,
    /** Re-sends actually performed (0..2). */
    val resends: Int,
)

/**
 * Gemini CONFIRM poll + re-send loop, extracted from the
 * engine session so a fake host can feed evalString
 * sequences in unit tests. Behaviour: 12 polls (500 ms
 * apart), extended to 24 while SENT_UNCERTAIN with an
 * empty composer or a grown user count; a null/unparseable
 * eval marks the tail stale and terminal-judges
 * SENT_UNCERTAIN from no cache. Re-send (at most twice,
 * [resend] attempt 1 then 2) only from SUBMIT_FAILED, and
 * every re-send — not just the first — first takes a
 * fresh confirm snapshot: a null/unparseable or vetoing
 * snapshot (match/generating/grown/empty) blocks the
 * re-send, a confirming snapshot confirms without one.
 * SENT_UNCERTAIN never re-sends.
 */
suspend fun runGeminiConfirmLoop(
    beforeUsers: Int,
    beforeStreamGenerate: Int? = 0,
    // 354r3: production never sets this (no reliable
    // unsent evidence yet) so the loop never resends.
    reliableUnsentEvidence: Boolean = false,
    evalConfirm: suspend () -> String?,
    resend: suspend (attempt: Int) -> Unit,
    sleep: suspend (Long) -> Unit = { delay(it) },
    onPoll: (polls: Int, snapshot: GeminiConfirmSnapshot) -> Unit =
        { _, _ -> },
): GeminiConfirmOutcome {
    var snapshot = GeminiConfirmSnapshot(users = beforeUsers)
    var state = GeminiConfirmPolicy.State.SUBMITTING
    var fresh = false
    var resends = 0

    fun parse(raw: String?): GeminiConfirmSnapshot? {
        if (raw == null) return null
        val obj = try {
            JSONObject(raw)
        } catch (_: Exception) {
            return null
        }
        return GeminiConfirmSnapshot(
            composerPresent =
                obj.optBoolean("composerPresent", false),
            composerEmpty =
                obj.optBoolean("composerEmpty", false),
            users = obj.optInt("users", 0),
            userMatch = obj.optBoolean("userMatch", false),
            generating = obj.optBoolean("generating", false),
            qlBlank = obj.optBoolean("qlBlank", false),
            streamGenerate =
                obj.optInt("streamGenerate", 0),
            composerLen = obj.optInt("composerLenNorm", -1),
            hook = obj.optInt("hook", -1),
            xhr = obj.optInt("xhr", -1),
            xhrNative = obj.optInt("xhrNative", -1),
            fetchTotal = obj.optInt("fetchTotal", -1),
            xhrOpenTotal = obj.optInt("xhrOpenTotal", -1),
        )
    }

    fun decide(pollsExhausted: Boolean) =
        GeminiConfirmPolicy.decide(
            beforeUsers = beforeUsers,
            users = snapshot.users,
            userMatch = snapshot.userMatch,
            generating = snapshot.generating,
            composerPresent = snapshot.composerPresent,
            composerEmptyNorm = snapshot.composerEmpty,
            pollsExhausted = pollsExhausted,
            streamGenerate = snapshot.streamGenerate,
            beforeStreamGenerate = beforeStreamGenerate,
            reliableUnsentEvidence = reliableUnsentEvidence,
        )

    suspend fun confirmPoll(): Boolean {
        // Freshness is per-round: a resend round whose
        // evals all return null must report fresh=false,
        // never inherit the pre-resend snapshot's fresh.
        fresh = false
        var polls = 0
        while (polls < 12 ||
            (polls < 24 &&
                state ==
                GeminiConfirmPolicy.State.SENT_UNCERTAIN &&
                (snapshot.composerEmpty ||
                    snapshot.users > beforeUsers))
        ) {
            sleep(500)
            polls += 1
            val parsed = parse(evalConfirm())
            if (parsed == null) {
                // Stale tail: keep the old snapshot for diag
                // only; it must not terminal-judge or resend.
                fresh = false
                continue
            }
            fresh = true
            snapshot = parsed
            onPoll(polls, snapshot)
            state = decide(pollsExhausted = false)
            if (state ==
                GeminiConfirmPolicy.State.SENT_CONFIRMED) {
                return true
            }
        }
        state = if (!fresh) {
            GeminiConfirmPolicy.State.SENT_UNCERTAIN
        } else {
            decide(pollsExhausted = true)
        }
        return false
    }

    var confirmed = confirmPoll()
    while (!confirmed && resends < 2 &&
        GeminiConfirmPolicy.mayResend(state)
    ) {
        // Fresh snapshot immediately before every re-send
        // click: stale poll cache never authorises retry.
        val parsed = parse(evalConfirm())
        if (parsed == null) {
            fresh = false
            state = GeminiConfirmPolicy.State.SENT_UNCERTAIN
            break
        }
        fresh = true
        snapshot = parsed
        state = decide(pollsExhausted = true)
        if (state ==
            GeminiConfirmPolicy.State.SENT_CONFIRMED) {
            confirmed = true
            break
        }
        if (!GeminiConfirmPolicy.mayResend(state) ||
            !WebSeatAskPolicy.geminiConfirmRetry(
                providerId = "gemini",
                confirmed = confirmed,
                composerPresent = snapshot.composerPresent,
                composerEmpty = snapshot.composerEmpty,
                attempt = resends + 1,
                users = snapshot.users,
                beforeUsers = beforeUsers,
                userMatch = snapshot.userMatch,
                generating = snapshot.generating,
                reliableUnsentEvidence =
                    reliableUnsentEvidence,
            )
        ) {
            break
        }
        resends += 1
        resend(resends)
        confirmed = confirmPoll()
    }
    return GeminiConfirmOutcome(
        confirmed = confirmed,
        state = state,
        snapshot = snapshot,
        fresh = fresh,
        resends = resends,
    )
}

// MARK: - 自助加站（公开版一期，与 iOS 同构）

/** 驱动编号。generic = 通用兜底驱动（目录外站点共用一份启发式脚本）。 */
object WebSeatDriverKind {
    const val GENERIC = "generic-web"
    const val GPT = "gpt-web"
    const val GEMINI = "gemini-web"
    const val CLAUDE = "claude-web"
    const val GROK = "grok-web"
    const val MUSE = "muse-web"
    const val DOUBAO = "doubao-web"
    const val DEEPSEEK = "deepseek-web"
    const val QWEN = "qwen-web"
    const val KIMI = "kimi-web"

    fun forProvider(providerId: String, fallbackDriverId: String = GENERIC): String =
        when (providerId.lowercase()) {
            "gpt" -> GPT
            "gemini" -> GEMINI
            "claude" -> CLAUDE
            "grok" -> GROK
            "muse" -> MUSE
            "doubao" -> DOUBAO
            "deepseek" -> DEEPSEEK
            "qwen" -> QWEN
            "kimi" -> KIMI
            else -> if (fallbackDriverId in setOf(CLAUDE, GPT, GEMINI, GROK, MUSE, DOUBAO, DEEPSEEK, QWEN, KIMI)) {
                fallbackDriverId
            } else {
                GENERIC
            }
        }

    /** 内置脚本包的版本号：平台下发的包必须比它新才装。 */
    const val BUILTIN_PACKAGE_VERSION = 1
}

/**
 * 用户自定义站点条目：只存名称与两个网址，存本机、标「自定义」，
 * 与内置目录分开存储——删条目不动内置席位，删席位不动车目条目。
 */
data class WebSeatCustomSite(
    val id: String,
    val name: String,
    val homeUrl: String,
    val loginUrl: String,
    val createdAtEpochSeconds: Long = 0,
    val accountLabel: String = "",
    val dutyRole: String = "review",
) {
    val displayName: String
        get() {
            // Dedicated-provider entries show the canonical name
            // with no （网页版） suffix; other sites keep it.
            val base = WebSeatPresets.canonicalName(providerId)
                ?: "$name（网页版）"
            return if (accountLabel.isBlank()) base
            else "$base · $accountLabel"
        }
    val preset: WebSeatPreset? get() = WebSeatPresets.identify(homeUrl)
    val providerId: String get() = preset?.providerId ?: "custom"
    val platformAgentId: String
        get() = WebSeatPresets.stableSeatId(homeUrl, accountLabel)

    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("name", name)
        put("homeUrl", homeUrl)
        put("loginUrl", loginUrl)
        put("createdAtEpochSeconds", createdAtEpochSeconds)
        put("accountLabel", accountLabel)
        put("dutyRole", dutyRole)
    }

    companion object {
        fun fromJson(obj: JSONObject): WebSeatCustomSite = WebSeatCustomSite(
            id = obj.getString("id"),
            name = obj.getString("name"),
            homeUrl = obj.getString("homeUrl"),
            loginUrl = obj.optString("loginUrl").ifEmpty { obj.getString("homeUrl") },
            createdAtEpochSeconds = obj.optLong("createdAtEpochSeconds", 0),
            accountLabel = obj.optString("accountLabel", ""),
            dutyRole = obj.optString("dutyRole", "review").ifBlank { "review" },
        )

        /** 表单校验（纯函数，可单测）：名称非空、网址须是带主机的 http(s)。 */
        fun validate(
            id: String,
            name: String,
            homeText: String,
            loginText: String,
            accountLabel: String = "",
            dutyRole: String = "review",
        ): Pair<WebSeatCustomSite?, String?> {
            val preset = WebSeatPresets.identify(homeText)
            val trimmedName = name.trim().ifEmpty { preset?.name ?: "" }
            if (trimmedName.isEmpty()) return Pair(null, "请填写站点名称。")
            if (accountLabel.trim().length > 60) {
                return Pair(null, "账号备注不能超过 60 个字符（勿填密码）。")
            }
            if (dutyRole !in setOf("review", "dev", "chat")) {
                return Pair(null, "职责只能是审查、开发或聊天。")
            }
            val home = parseHttpUrl(homeText)
                ?: return Pair(null, "入口网址不对：需要完整的 http(s) 网址。")
            val loginRaw = loginText.trim()
            val login = if (loginRaw.isEmpty()) {
                home
            } else {
                parseHttpUrl(loginRaw)
                    ?: return Pair(null, "登录网址不对：需要完整的 http(s) 网址。")
            }
            return Pair(
                WebSeatCustomSite(
                    id, trimmedName, home, login,
                    accountLabel = accountLabel.trim(), dutyRole = dutyRole,
                ), null,
            )
        }

        private fun parseHttpUrl(text: String): String? {
            val trimmed = text.trim()
            if (trimmed.isEmpty() || trimmed.contains(' ')) return null
            val uri = try {
                java.net.URI(trimmed)
            } catch (e: Exception) {
                return null
            }
            val scheme = uri.scheme?.lowercase()
            if (scheme != "http" && scheme != "https") return null
            if (uri.host.isNullOrEmpty() || uri.userInfo != null) return null
            val host = uri.host.lowercase()
            val privateHost = host == "localhost" || host.startsWith("127.") ||
                host.startsWith("10.") || host.startsWith("192.168.") ||
                Regex("^172\\.(1[6-9]|2[0-9]|3[01])\\..*").matches(host)
            if (scheme == "http" && !privateHost) return null
            return trimmed.substringBefore('#')
        }
    }
}

/** Ask-flow routing (pure, unit-tested): Claude row flow vs
 * site-Spec candidate flow. See [ResolvedWebSeatSite.askFlow]. */
enum class WebSeatAskFlow { CLAUDE, SITE }

/** Conversation policy (Funk 2026-12-19): single chat is
 * automatic — one conversation box continues its provider
 * thread, a new conversation (new threadKey) starts fresh.
 * Channel mentions are always independent sessions: every
 * channel ask starts a new provider conversation, follow-ups
 * included, and no channel thread mapping is stored. */
object WebSeatConversationPolicy {
    fun target(isDM: Boolean, storedThread: String?): String =
        if (isDM) storedThread ?: "new" else "new"
    fun shouldRememberThread(isDM: Boolean): Boolean = isDM
}


/** Declarative per-provider isolation descriptor (generic layer).
 * Engine criteria are uniform; a site only declares parameters.
 * countReliable=false means no real-device probe evidence yet for
 * user+assistant row counting: a new topic must fail closed
 * instead of guessing an empty conversation from msgs==0. */
data class WebSeatIsolationDescriptor(
    val providerId: String,
    val freshPaths: List<String>,
    val userRowSelector: String,
    val assistantRowSelector: String,
    val pseudoTargetPatterns: List<String>,
    val newChatSelectors: List<String>,
    val editorKind: String,
    val countReliable: Boolean,
) {
    fun isFreshPath(path: String): Boolean =
        path in freshPaths || (path.isEmpty() && "/" in freshPaths) ||
            (providerId == "doubao" && path.startsWith("/chat/local_"))
}

object WebSeatIsolationDescriptors {
    private val NEW_CHAT_SELECTORS = listOf(
        "button[aria-label*=\"New chat\" i]",
        "button[aria-label*=\"新对话\"]",
        "button[aria-label*=\"新建对话\"]",
        "a[href*=\"/new\"]",
    )
    val ALL: List<WebSeatIsolationDescriptor> = listOf(
        WebSeatIsolationDescriptor("claude", listOf("/new", "/new/"), "[data-testid=\"user-message\"]", "[data-testid=\"assistant-message\"]", listOf("/c/local-", "/chat/local_"), NEW_CHAT_SELECTORS, "contenteditable", true),
        WebSeatIsolationDescriptor("gemini", listOf("/app", "/app/"), "user-query", "model-response", listOf("/c/local-", "/chat/local_"), NEW_CHAT_SELECTORS, "quill", true),
        WebSeatIsolationDescriptor("gpt", listOf("/"), "[data-message-author-role=\"user\"]", "[data-message-author-role=\"assistant\"]", listOf("/c/local-", "/chat/local_"), NEW_CHAT_SELECTORS, "contenteditable", true),
        WebSeatIsolationDescriptor("meta", listOf("/"), "", "", listOf("/c/local-", "/chat/local_"), NEW_CHAT_SELECTORS, "unknown", false),
        WebSeatIsolationDescriptor("grok", listOf("/"), "", ".message-bubble", listOf("/c/local-", "/chat/local_"), NEW_CHAT_SELECTORS, "prosemirror", false),
        WebSeatIsolationDescriptor("muse", listOf("/"), "[data-message-author-role=\"user\"]", "[data-message-author-role=\"assistant\"]", listOf("/c/local-", "/chat/local_"), NEW_CHAT_SELECTORS, "unknown", true),
        WebSeatIsolationDescriptor("doubao", listOf("/chat", "/chat/"), "", "[data-testid=\"receive_message\"]", listOf("/c/local-", "/chat/local_"), NEW_CHAT_SELECTORS, "prosemirror", true),
        WebSeatIsolationDescriptor("deepseek", listOf("/"), "", ".ds-markdown", listOf("/c/local-", "/chat/local_"), NEW_CHAT_SELECTORS, "textarea", false),
        WebSeatIsolationDescriptor("qwen", listOf("/"), "", "[data-role=\"assistant\"]", listOf("/c/local-", "/chat/local_"), NEW_CHAT_SELECTORS, "unknown", false),
        WebSeatIsolationDescriptor("kimi", listOf("/"), "", ".segment-content-box", listOf("/c/local-", "/chat/local_"), NEW_CHAT_SELECTORS, "contenteditable", false),
        WebSeatIsolationDescriptor("copilot", listOf("/"), "", "", listOf("/c/local-", "/chat/local_"), NEW_CHAT_SELECTORS, "unknown", false),
        WebSeatIsolationDescriptor("perplexity", listOf("/"), "", "", listOf("/c/local-", "/chat/local_"), NEW_CHAT_SELECTORS, "unknown", false),
        WebSeatIsolationDescriptor("poe", listOf("/"), "", "", listOf("/c/local-", "/chat/local_"), NEW_CHAT_SELECTORS, "unknown", false),
        WebSeatIsolationDescriptor("mistral", listOf("/"), "", "", listOf("/c/local-", "/chat/local_"), NEW_CHAT_SELECTORS, "unknown", false),
        WebSeatIsolationDescriptor("huggingchat", listOf("/chat", "/chat/"), "", "", listOf("/c/local-", "/chat/local_"), NEW_CHAT_SELECTORS, "unknown", false),
        WebSeatIsolationDescriptor("falcon", listOf("/"), "", "", listOf("/c/local-", "/chat/local_"), NEW_CHAT_SELECTORS, "unknown", false),
        WebSeatIsolationDescriptor("sarvam", listOf("/"), "", "", listOf("/c/local-", "/chat/local_"), NEW_CHAT_SELECTORS, "unknown", false),
        WebSeatIsolationDescriptor("sakana", listOf("/"), "", "", listOf("/c/local-", "/chat/local_"), NEW_CHAT_SELECTORS, "unknown", false),
        WebSeatIsolationDescriptor("zhipu", listOf("/"), "", "", listOf("/c/local-", "/chat/local_"), NEW_CHAT_SELECTORS, "unknown", false),
        WebSeatIsolationDescriptor("wenxin", listOf("/"), "", "", listOf("/c/local-", "/chat/local_"), NEW_CHAT_SELECTORS, "unknown", false),
        WebSeatIsolationDescriptor("yuanbao", listOf("/"), "", "", listOf("/c/local-", "/chat/local_"), NEW_CHAT_SELECTORS, "unknown", false),
        WebSeatIsolationDescriptor("minimax", listOf("/"), "", "", listOf("/c/local-", "/chat/local_"), NEW_CHAT_SELECTORS, "unknown", false),
        WebSeatIsolationDescriptor("xinghuo", listOf("/"), "", "", listOf("/c/local-", "/chat/local_"), NEW_CHAT_SELECTORS, "unknown", false),
        WebSeatIsolationDescriptor("stepfun", listOf("/"), "", "", listOf("/c/local-", "/chat/local_"), NEW_CHAT_SELECTORS, "unknown", false),
        WebSeatIsolationDescriptor("qwen-global", listOf("/"), "", "", listOf("/c/local-", "/chat/local_"), NEW_CHAT_SELECTORS, "unknown", false),
        WebSeatIsolationDescriptor("kimi-global", listOf("/"), "", "", listOf("/c/local-", "/chat/local_"), NEW_CHAT_SELECTORS, "unknown", false),
        WebSeatIsolationDescriptor("zhipu-global", listOf("/"), "", "", listOf("/c/local-", "/chat/local_"), NEW_CHAT_SELECTORS, "unknown", false),
    )
    /** The 23 non-dedicated-leg providers: 5 site-Spec drivers
     * (grok/muse/deepseek/qwen/kimi) + 18 generic presets. */
    val GENERIC_LAYER_PROVIDER_IDS: Set<String> =
        ALL.map { it.providerId }.toSet() -
            setOf("claude", "gemini", "gpt", "doubao")
    fun forProvider(providerId: String): WebSeatIsolationDescriptor? =
        ALL.firstOrNull { it.providerId == providerId.lowercase() }
    fun forDriver(driverId: String): WebSeatIsolationDescriptor? =
        forProvider(driverId.lowercase().removeSuffix("-web"))
}

/** Pure verifyPage target predicate (mirror of iOS
 * WebSeatVerifyPolicy): a fresh conversation is Claude's empty
 * /new only for the Claude driver; every other driver accepts
 * its own site with a composer (ChatGPT's home is /, Gemini's
 * is /app — neither is /new, and a home page may already list
 * past conversations, so message count must not gate it).
 * Continuing a conversation always requires the target href. */
object WebSeatVerifyPolicy {
    /** ChatGPT mints a local pseudo-conversation URL
     * (/c/local-chatgpt:<uuid>) for an unsent draft; loading it
     * lands on the fresh home page (/), so it must verify as a
     * new conversation, never as a continuation href (333:
     * stored pseudo target + path=/ refused all 30+30 polls). */
    fun isLocalPseudoTarget(target: String): Boolean {
        val decoded = try {
            java.net.URLDecoder.decode(target, "UTF-8")
        } catch (_: Exception) { target }
        return decoded.contains("/c/local-") || decoded.contains("/chat/local_")
    }

    fun effectiveTarget(target: String): String =
        if (isLocalPseudoTarget(target)) "new" else target

    /** Alias used by the placeholder-thread fix tests. */
    fun normalizedTarget(target: String): String = effectiveTarget(target)

    fun targetOk(
        usesClaudeDriver: Boolean,
        target: String,
        path: String,
        messageCount: Int,
        sameSite: Boolean,
        composer: Boolean,
        href: String,
        driverId: String = "",
        providerId: String = "",
        messagesKnown: Boolean = true,
    ): Boolean = if (target == "new" || isLocalPseudoTarget(target)) {
        // Generic layer: every provider goes through its
        // descriptor. No descriptor, an unreliable row count,
        // a non-fresh path, or any existing row fails closed:
        // a new topic is never appended to an old conversation
        // on a guess (23 generic providers included).
        val descriptor = WebSeatIsolationDescriptors
            .forProvider(providerId)
            ?: WebSeatIsolationDescriptors.forDriver(driverId)
            ?: if (usesClaudeDriver) {
                WebSeatIsolationDescriptors.forProvider("claude")
            } else {
                null
            }
        descriptor != null && descriptor.countReliable &&
            messagesKnown && sameSite && composer &&
            messageCount == 0 && descriptor.isFreshPath(path)
    } else {
        href.startsWith(target)
    }

    /** Already sitting on the fresh target page: navigation must
     * be skipped entirely. Planting the nav token and loading the
     * same home URL does not swap the document, so verifyPage
     * would reject every poll on tok == stamp (332 GPT
     * regression: 30 + 30 polls all refused). Skipping keeps
     * verifyPage's other gates: targetOk twice in a row plus a
     * real focus probe, against a stamp that was never planted. */
    fun canSkipNavigation(
        target: String,
        targetOk: Boolean,
        messageCount: Int,
        visibleComposer: Boolean,
    ): Boolean = (target == "new" || isLocalPseudoTarget(target)) && targetOk &&
        messageCount == 0 && visibleComposer

    /** Verify-retry navigation choice: when the current URL is
     * already the wanted one, loadUrl(same) may keep the same
     * document (and its planted nav token) alive forever, so the
     * retry must reload() to force a fresh document. Trailing
     * slashes are ignored (home URL vs location.href). */
    fun shouldReloadInsteadOfLoad(
        currentUrl: String?,
        want: String,
    ): Boolean {
        val current = currentUrl?.takeIf { it.isNotBlank() }
            ?: return false
        fun norm(u: String): String = u.trim().trimEnd('/')
        return norm(current) == norm(want)
    }
}

/** Pure ask CONFIRM/EXTRACT decisions for site drivers (326,
 * mirror of iOS WebSeatAskPolicy). CONFIRM needs site evidence
 * the question left (new user row / conversation path change /
 * composer really cleared / new reply block). EXTRACT never
 * returns a partial reply: slow generation waits, a confirmed
 * submit with no reply row and no stop control is an explicit
 * page-structure failure, and deadline expiry is unknown. */
object WebSeatAskPolicy {
    const val EXTRACT_MAX_POLLS = 300
    const val EXTRACT_POLL_MS = 800L
    const val STRUCTURE_EMPTY_POLLS = 20
    const val STALL_EMPTY_POLLS = 90
    // 354r: watchdog is opt-in per provider (GPT only);
    // every other seat keeps the pre-354 behaviour.
    const val STALL_DISABLED = Int.MAX_VALUE

    /** 354r no-progress signature: only quantities that
     * represent page progress. Dynamic diagnostics
     * (vis) is logged but never enters the
     * signature, or it changes every poll and the
     * watchdog can never fire (GPT/Claude B1). */
    fun progressSignature(
        rows: Int, users: Int, anchors: String,
        candidateLengths: List<Int>,
        convBytes: Int, convHeaders: Int,
    ): String =
        "$rows|$users|${signatureAnchors(anchors)}|" +
            "$candidateLengths|$convBytes|$convHeaders"

    /** 354r2: anchors for the signature with srOnly
     * removed -- unrelated sr-only UI (toasts) must not
     * reset the watchdog. Full anchors stay in diag.
     * Unparseable input is returned unchanged. */
    fun signatureAnchors(anchors: String): String {
        if (anchors.isEmpty()) return anchors
        return try {
            val obj = JSONObject(anchors)
            obj.remove("srOnly")
            sortedJson(obj)
        } catch (_: Exception) {
            anchors
        }
    }

    /** Sorted-key JSON: stable diagnostics across polls,
     * mirror iOS JSONSerialization .sortedKeys. */
    fun sortedJson(value: Any?): String = when (value) {
        null, JSONObject.NULL -> "null"
        is JSONObject -> value.keys().asSequence().toList()
            .sorted().joinToString(",", "{", "}") { k ->
                JSONObject.quote(k) + ":" +
                    sortedJson(value.opt(k))
            }
        is JSONArray -> (0 until value.length())
            .joinToString(",", "[", "]") {
                sortedJson(value.opt(it))
            }
        is String -> JSONObject.quote(value)
        else -> value.toString()
    }

    /** 354r2 soft-refresh gate (engine-loop state,
     * unit-tested as a sequence): at most one refresh
     * per ask, only of the first recognised same-
     * conversation URL observed; a changed/invalid URL,
     * a second stall, or a failed refresh navigation
     * is terminal-unknown. Never authorises a re-send;
     * the submitted state is preserved by the caller. */
    class StallRefreshGate {
        enum class Action { REFRESH_ONCE, TERMINAL_UNKNOWN }
        var refreshed: Boolean = false
            private set
        private var conversationHref: String = ""
        private var navigationFailed: Boolean = false

        fun observe(providerId: String, href: String) {
            if (conversationHref.isEmpty() &&
                stallRefreshAllowed(providerId, href)) {
                conversationHref = href
            }
        }

        fun onStalled(
            providerId: String, href: String,
        ): Action {
            observe(providerId, href)
            if (refreshed || navigationFailed ||
                href != conversationHref ||
                !stallRefreshAllowed(providerId, href)) {
                return Action.TERMINAL_UNKNOWN
            }
            refreshed = true
            return Action.REFRESH_ONCE
        }

        fun markNavigationFailed() {
            navigationFailed = true
        }
    }

    /** 354r soft-refresh identity: only a recognised
     * same-conversation URL for this provider may be
     * refreshed once (never a re-send). Anything else
     * is identity-unknown and terminal-unknown. */
    fun stallRefreshAllowed(
        providerId: String, href: String,
    ): Boolean {
        val uri = try {
            java.net.URI(href)
        } catch (_: Exception) {
            return false
        }
        if (uri.scheme != "https" || uri.userInfo != null) {
            return false
        }
        val path = uri.path ?: return false
        return when (providerId) {
            "gpt" -> (uri.host == "chatgpt.com" ||
                uri.host == "chat.openai.com") &&
                Regex("^/c/[^/]+/?$").matches(path)
            "gemini" -> uri.host == "gemini.google.com" &&
                Regex("^/app/[^/]+/?$").matches(path)
            else -> false
        }
    }

    fun confirmOk(
        beforeBlocks: Int,
        beforeUsers: Int,
        blocks: Int,
        users: Int,
        composerEmpty: Boolean,
        pathChanged: Boolean,
    ): Boolean = users > beforeUsers || pathChanged ||
        composerEmpty || blocks > beforeBlocks

    /** Gemini-only CONFIRM retry gate. 354 B5: draft still
     * present / users flat / not generating does NOT prove
     * the request never left (hook-invisible send), so retry
     * additionally requires [reliableUnsentEvidence], which
     * production never sets today — default false keeps this
     * fail-closed and consistent with GeminiConfirmPolicy.
     * [attempt] is the 1-based retry about to run; at most 2. */
    fun geminiConfirmRetry(
        providerId: String,
        confirmed: Boolean,
        composerPresent: Boolean,
        composerEmpty: Boolean,
        attempt: Int,
        // 352: pre-retry re-check evidence. Defaults keep
        // legacy callers/tests on the old gate; the engine
        // always passes the last confirm snapshot.
        users: Int = 0,
        beforeUsers: Int = 0,
        userMatch: Boolean = false,
        generating: Boolean = false,
        reliableUnsentEvidence: Boolean = false,
    ): Boolean = reliableUnsentEvidence &&
        providerId == "gemini" && !confirmed &&
        composerPresent && !composerEmpty && attempt in 1..2 &&
        users <= beforeUsers && !userMatch && !generating

    /** 354 B3: no-progress accumulation. Existing-session
     * asks start with rows = beforeRows > 0, so the gate is
     * rows <= beforeRows (no new assistant row), not
     * rows == 0 — the old form never fired in DM reuse. */
    fun noProgressPolls(
        pickEmpty: Boolean, rows: Int, beforeRows: Int,
        signature: String, lastSignature: String,
        current: Int,
    ): Int = if (pickEmpty && rows <= beforeRows &&
        signature.isNotEmpty() && signature == lastSignature
    ) current + 1 else 0

    enum class ExtractDecision { WAIT, SETTLED, STRUCTURE_CHANGED, STALLED_NO_ASSISTANT, TIMEOUT_UNKNOWN }

    fun extractDecision(
        pickEmpty: Boolean,
        stopVisible: Boolean,
        stableCount: Int,
        emptyStreak: Int,
        poll: Int,
        maxPolls: Int = EXTRACT_MAX_POLLS,
        // Provider opt-in only (GPT slow generation, 344):
        // other seats keep the 20-poll structure verdict.
        structureEmptyPolls: Int = STRUCTURE_EMPTY_POLLS,
        // 354: only a sized, enabled stop button (strong)
        // may shield the structure verdict; weak evidence
        // (zero-size stop / sr generating text) may not.
        stopStrong: Boolean = stopVisible,
        // 354 no-progress watchdog: consecutive polls with
        // no new row (rows<=beforeRows) and unchanged sig.
        noProgressPolls: Int = 0,
        stallPolls: Int = STALL_DISABLED,
    ): ExtractDecision = when {
        !pickEmpty && !stopVisible && stableCount >= 2 ->
            ExtractDecision.SETTLED
        pickEmpty && noProgressPolls >= maxOf(1, stallPolls) ->
            ExtractDecision.STALLED_NO_ASSISTANT
        pickEmpty && !stopStrong &&
            emptyStreak >= maxOf(1, structureEmptyPolls) ->
            ExtractDecision.STRUCTURE_CHANGED
        poll >= maxPolls -> ExtractDecision.TIMEOUT_UNKNOWN
        else -> ExtractDecision.WAIT
    }

    /** 329 structured EXTRACT diagnostic (GPT report): one
     * line per poll, counts/lengths/flags only — never reply
     * text, drafts or conversation content. Distinguishes
     * rows=0 (row selector dead) / candidates=0 (in-row text
     * dead) / picked=false (new-row pick dead) / stop stuck. */
    fun extractDiag(
        poll: Int, rows: Int, candidates: Int,
        lastCandidateLength: Int, picked: Boolean,
        stopVisible: Boolean, stable: Int, href: String,
        decision: ExtractDecision, level: String = "", anchors: String = "",
    ): String =
        "extractDiag poll=$poll rows=$rows candidates=$candidates " +
            "lastCandidateLength=$lastCandidateLength picked=$picked " +
            "stopVisible=$stopVisible stable=$stable level=$level anchors=$anchors href=$href " +
            "extractDecision=" + when (decision) {
                ExtractDecision.WAIT -> "WAIT"
                ExtractDecision.SETTLED -> "SETTLED"
                ExtractDecision.STRUCTURE_CHANGED -> "STRUCTURE_CHANGED"
                ExtractDecision.STALLED_NO_ASSISTANT -> "STALLED_NO_ASSISTANT"
                ExtractDecision.TIMEOUT_UNKNOWN -> "TIMEOUT_UNKNOWN"
            }

    /** Claim outcome after a failure: anything at/after submit
     * is submitted_unknown (never handed over for a duplicate
     * ask); only a provably unsubmitted failure may retry. */
    fun claimOutcome(submitted: Boolean, sharedAttempts: Int): String = when {
        submitted -> "submitted_unknown"
        sharedAttempts >= 3 -> "failed_final"
        else -> "not_submitted"
    }
}

/** 生效站点：引擎与会话只认这一种形态，内置与自定义同路。 */
class ResolvedWebSeatSite(
    val driverId: String,
    val displayName: String,
    val homeUrl: String,
    val loginUrl: String,
    val mentionHandles: List<String>,
    val platformAgentId: String,
    val isCustom: Boolean,
) {
    val usesGenericDriver: Boolean get() = driverId == WebSeatDriverKind.GENERIC
    /** Preset provider for descriptor lookup; generic-driver
     * presets (meta/copilot/…) keep their own providerId even
     * though they share generic-web scripts. */
    val providerId: String
        get() = WebSeatPresets.identify(homeUrl)?.providerId
            ?: driverId.removeSuffix("-web")
    /** Only Claude keeps the claude.ai-specific health/login
     * criteria; every other dedicated driver (GPT/Gemini/…)
     * and generic use the same-site generic criteria. */
    val usesClaudeDriver: Boolean get() = driverId == WebSeatDriverKind.CLAUDE

    /** Which ask flow this seat runs. Only Claude runs the
     * claude.ai row flow (USER_COUNT / confirm.users /
     * extract.text); every other driver — the eight dedicated
     * site drivers and generic — runs the candidate flow whose
     * confirm/extract formats match its own site Spec
     * (confirm.blocks / extract.candidates). Routing a dedicated
     * seat into the Claude flow was the 321 channel-@ silence:
     * verify demanded Claude's /new + 0 messages, confirm read
     * a `users` field the site script never emits, and extract
     * read `text`/`count` the site script never emits. */
    val askFlow: WebSeatAskFlow
        get() = if (usesClaudeDriver) WebSeatAskFlow.CLAUDE
        else WebSeatAskFlow.SITE

    fun otherHandles(): List<String> {
        val own = mentionHandles.toSet()
        return WebSeatSite.KNOWN_HANDLES.filter { it !in own && it != "@所有人" }
    }

    companion object {
        /** Final session site for a record. Priority: an inferred
         * dedicated provider (GPT/Gemini/Claude) wins over a legacy
         * custom entry — driver, script set (keyed by driverId),
         * home/login URL and platform identity all come from the
         * preset. A custom entry that already points at that same
         * provider keeps its own URLs. Truly custom sites keep the
         * old behaviour unchanged. Mirrors iOS resolvedSite. */
        fun forRecord(
            record: WebSeatRecord,
            customSite: WebSeatCustomSite?,
        ): ResolvedWebSeatSite? {
            val provider = record.effectiveProviderId.lowercase()
            if (provider in setOf("gpt", "gemini", "claude", "grok", "muse", "doubao", "deepseek", "qwen", "kimi")) {
                val preset = WebSeatPresets.ALL
                    .firstOrNull { it.providerId == provider }
                val matching = customSite
                    ?.takeIf { it.preset?.providerId == provider }
                val home = matching?.homeUrl ?: preset?.entryUrl
                    ?: record.effectiveHomeUrl ?: "about:blank"
                return ResolvedWebSeatSite(
                    driverId = record.effectiveDriverId,
                    displayName = record.effectiveDisplayName,
                    homeUrl = home,
                    loginUrl = matching?.loginUrl ?: home,
                    mentionHandles = (listOf(
                        "@${record.effectiveDisplayName}",
                        "@${record.effectivePlatformAgentId}", "@所有人",
                    ) + (preset?.mentionHandles ?: emptyList())).distinct(),
                    platformAgentId = record.effectivePlatformAgentId,
                    isCustom = record.customSiteId != null,
                )
            }
            record.site?.let {
                return builtin(it, record.effectivePlatformAgentId)
            }
            return customSite?.let {
                custom(it, record.effectivePlatformAgentId)
            }
        }

        fun builtin(site: WebSeatSite, platformAgentId: String): ResolvedWebSeatSite =
            ResolvedWebSeatSite(
                driverId = site.driverId,
                displayName = site.displayName,
                homeUrl = site.homeUrl,
                loginUrl = site.homeUrl,
                mentionHandles = site.mentionHandles,
                platformAgentId = platformAgentId,
                isCustom = false,
            )

        fun custom(site: WebSeatCustomSite, platformAgentId: String): ResolvedWebSeatSite {
            val preset = site.preset
            return ResolvedWebSeatSite(
                // GPT/Gemini/Claude each run a provider-specific
                // driver selected by providerId; unknown sites use
                // generic. GPT/Gemini still need live gates for
                // channel answering (owner DM is the test round).
                driverId = WebSeatDriverKind.forProvider(
                    preset?.providerId ?: "custom",
                ),
                displayName = site.displayName,
                homeUrl = site.homeUrl,
                loginUrl = site.loginUrl,
                mentionHandles = (listOf(
                    "@${site.displayName}", "@$platformAgentId", "@所有人",
                ) + (preset?.mentionHandles ?: emptyList())).distinct(),
                platformAgentId = platformAgentId,
                isCustom = true,
            )
        }
    }
}

/** Known-site presets for the one custom-site form. Not a cap. */
data class WebSeatPreset(
    val providerId: String,
    val name: String,
    val hosts: List<String>,
    val entryUrl: String,
    val seatId: String,
    val mentionHandles: List<String>,
    val connectorVerified: Boolean = false,
    val region: String = "自定义",
    val verificationLevel: String = "second_batch_unverified",
) {
    /** Name shown for this preset's seat: canonical, no
     * （网页版） suffix, for the nine dedicated providers;
     * suffixed for every other preset. */
    val displayName: String
        get() = WebSeatPresets.canonicalName(providerId)
            ?: "$name（网页版）"
}

object WebSeatPresets {
    val ALL = listOf(
        WebSeatPreset("claude", "Claude", listOf("claude.ai"),
            "https://claude.ai/new", "claude-web",
            listOf("@Claude", "@Claude（网页版）", "@claude-web"), region = "北美", verificationLevel = "verified"),
        WebSeatPreset("gemini", "Gemini", listOf("gemini.google.com"),
            "https://gemini.google.com/app", "gemini-web",
            listOf("@Gemini", "@Gemini（网页版）", "@gemini-web"),
            connectorVerified = true, region = "北美", verificationLevel = "verified"),
        WebSeatPreset("gpt", "ChatGPT", listOf("chatgpt.com", "chat.openai.com"),
            "https://chatgpt.com/", "gpt-web",
            listOf("@ChatGPT", "@GPT Chat（网页版）", "@GPT Chat", "@gpt-web", "@GPT"),
            region = "北美", verificationLevel = "verified"),
        WebSeatPreset("meta", "Meta AI", listOf("meta.ai", "www.meta.ai"),
            "https://www.meta.ai/", "meta-web",
            listOf("@Meta AI（网页版）", "@meta-web", "@Meta AI"), region = "北美"),
        WebSeatPreset("grok", "Grok", listOf("grok.com"),
            "https://grok.com/", "grok-web",
            listOf("@Grok", "@Grok（网页版）", "@grok-web"), region = "北美"),
        WebSeatPreset("muse", "Muse", listOf("muse.ai", "www.muse.ai"),
            "https://muse.ai/", "muse-web",
            listOf("@Muse", "@Muse（网页版）", "@muse-web"), region = "北美"),
        WebSeatPreset("doubao", "豆包", listOf("doubao.com", "www.doubao.com"),
            "https://www.doubao.com/chat/", "doubao-web",
            listOf("@豆包", "@豆包（网页版）", "@doubao-web"), region = "中国", verificationLevel = "first_batch_unverified"),
        WebSeatPreset("deepseek", "DeepSeek",
            listOf("chat.deepseek.com", "deepseek.com"),
            "https://chat.deepseek.com/", "deepseek-web",
            listOf("@DeepSeek", "@DeepSeek（网页版）", "@deepseek-web"), region = "中国", verificationLevel = "first_batch_unverified"),
        WebSeatPreset("qwen", "千问", listOf("qianwen.com", "tongyi.aliyun.com"),
            "https://www.qianwen.com/", "qwen-web",
            listOf("@千问", "@千问（网页版）", "@qwen-web"), region = "中国", verificationLevel = "first_batch_unverified"),
        WebSeatPreset("kimi", "Kimi", listOf("kimi.com", "kimi.moonshot.cn"),
            "https://www.kimi.com/", "kimi-web",
            listOf("@Kimi", "@Kimi（网页版）", "@kimi-web"), region = "中国", verificationLevel = "first_batch_unverified"),
        WebSeatPreset("copilot", "Microsoft Copilot",
            listOf("copilot.microsoft.com"),
            "https://copilot.microsoft.com/", "copilot-web",
            listOf("@Microsoft Copilot（网页版）", "@copilot-web", "@Microsoft Copilot"),
            region = "北美"),
        WebSeatPreset("perplexity", "Perplexity",
            listOf("perplexity.ai", "www.perplexity.ai"),
            "https://www.perplexity.ai/", "perplexity-web",
            listOf("@Perplexity（网页版）", "@perplexity-web", "@Perplexity"),
            region = "北美"),
        WebSeatPreset("poe", "Poe",
            listOf("poe.com", "www.poe.com"),
            "https://poe.com/", "poe-web",
            listOf("@Poe（网页版）", "@poe-web", "@Poe"),
            region = "北美"),
        WebSeatPreset("mistral", "Mistral Le Chat",
            listOf("chat.mistral.ai", "mistral.ai"),
            "https://chat.mistral.ai/", "mistral-web",
            listOf("@Mistral Le Chat（网页版）", "@mistral-web", "@Mistral Le Chat"),
            region = "欧洲", verificationLevel = "first_batch_unverified"),
        WebSeatPreset("huggingchat", "HuggingChat",
            listOf("huggingface.co"),
            "https://huggingface.co/chat/", "huggingchat-web",
            listOf("@HuggingChat（网页版）", "@huggingchat-web", "@HuggingChat"),
            region = "欧洲", verificationLevel = "first_batch_unverified"),
        WebSeatPreset("falcon", "Falcon / TII",
            listOf("falconllm.tii.ae", "tii.ae"),
            "https://falconllm.tii.ae/", "falcon-web",
            listOf("@Falcon / TII（网页版）", "@falcon-web", "@Falcon / TII"),
            region = "中东"),
        WebSeatPreset("sarvam", "Sarvam",
            listOf("sarvam.ai", "www.sarvam.ai"),
            "https://www.sarvam.ai/", "sarvam-web",
            listOf("@Sarvam（网页版）", "@sarvam-web", "@Sarvam"),
            region = "印度"),
        WebSeatPreset("sakana", "Sakana Chat",
            listOf("chat.sakana.ai", "sakana.ai"),
            "https://chat.sakana.ai/", "sakana-web",
            listOf("@Sakana Chat（网页版）", "@sakana-web", "@Sakana Chat"),
            region = "日本", verificationLevel = "first_batch_unverified"),
        WebSeatPreset("zhipu", "智谱清言",
            listOf("chatglm.cn", "www.chatglm.cn"),
            "https://chatglm.cn/", "zhipu-web",
            listOf("@智谱清言（网页版）", "@zhipu-web", "@智谱清言"),
            region = "中国"),
        WebSeatPreset("wenxin", "文心一言",
            listOf("wenxin.baidu.com", "yiyan.baidu.com"),
            "https://wenxin.baidu.com/", "wenxin-web",
            listOf("@文心一言（网页版）", "@wenxin-web", "@文心一言"),
            region = "中国"),
        WebSeatPreset("yuanbao", "腾讯元宝",
            listOf("yuanbao.tencent.com"),
            "https://yuanbao.tencent.com/", "yuanbao-web",
            listOf("@腾讯元宝（网页版）", "@yuanbao-web", "@腾讯元宝"),
            region = "中国", verificationLevel = "first_batch_unverified"),
        WebSeatPreset("minimax", "MiniMax Agent",
            listOf("agent.minimaxi.com", "agent.minimax.io"),
            "https://agent.minimaxi.com/", "minimax-web",
            listOf("@MiniMax Agent（网页版）", "@minimax-web", "@MiniMax Agent"),
            region = "中国"),
        WebSeatPreset("xinghuo", "讯飞星火",
            listOf("xinghuo.xfyun.cn"),
            "https://xinghuo.xfyun.cn/", "xinghuo-web",
            listOf("@讯飞星火（网页版）", "@xinghuo-web", "@讯飞星火"),
            region = "中国"),
        WebSeatPreset("stepfun", "阶跃 AI",
            listOf("stepfun.com", "www.stepfun.com"),
            "https://www.stepfun.com/", "stepfun-web",
            listOf("@阶跃 AI（网页版）", "@stepfun-web", "@阶跃 AI"),
            region = "中国"),
        WebSeatPreset("qwen-global", "Qwen Chat（海外）",
            listOf("chat.qwen.ai"),
            "https://chat.qwen.ai/", "qwen-global-web",
            listOf("@Qwen Chat（海外）（网页版）", "@qwen-global-web", "@Qwen Chat（海外）"),
            region = "全球"),
        WebSeatPreset("kimi-global", "Kimi（海外）",
            listOf("kimi.ai", "www.kimi.ai"),
            "https://www.kimi.ai/", "kimi-global-web",
            listOf("@Kimi（海外）（网页版）", "@kimi-global-web", "@Kimi（海外）"),
            region = "全球"),
        WebSeatPreset("zhipu-global", "Z.ai（智谱国际）",
            listOf("chat.z.ai", "z.ai"),
            "https://chat.z.ai/", "zhipu-global-web",
            listOf("@Z.ai（智谱国际）（网页版）", "@zhipu-global-web", "@Z.ai（智谱国际）"),
            region = "全球"),
    )

    /** The nine providers with a dedicated driver. Their seats
     * show the canonical name with no （网页版） suffix
     * (Funk 2026-12-18: 席位统一显 ChatGPT，不显网页版);
     * legacy suffixed handles stay as mention aliases. */
    val DEDICATED_PROVIDER_IDS: Set<String> = setOf(
        "claude", "gemini", "gpt", "grok", "muse",
        "doubao", "deepseek", "qwen", "kimi",
    )

    /** The other 18 presets run the generic driver. Verification
     * status (real-device login/send/extract/complete gates):
     * dedicated 9 — claude/gemini/gpt verified; grok/muse/doubao/
     * deepseek/qwen/kimi NOT_RUN. Generic 18 — meta/copilot/
     * perplexity/poe/mistral/huggingchat/falcon/sarvam/sakana/
     * zhipu/wenxin/yuanbao/minimax/xinghuo/stepfun/qwen-global/
     * kimi-global/zhipu-global, all NOT_RUN. Catalog presence is
     * never proof of a working seat. */
    val GENERIC_PROVIDER_IDS: Set<String>
        get() = ALL.map { it.providerId }.toSet() - DEDICATED_PROVIDER_IDS

    fun canonicalName(providerId: String): String? =
        when (providerId.lowercase()) {
            "claude" -> "Claude"
            "gemini" -> "Gemini"
            "gpt" -> "ChatGPT"
            "grok" -> "Grok"
            "muse" -> "Muse"
            "doubao" -> "豆包"
            "deepseek" -> "DeepSeek"
            "qwen" -> "千问"
            "kimi" -> "Kimi"
            else -> null
        }

    fun identify(url: String): WebSeatPreset? {
        val host = try {
            java.net.URI(url.trim()).host?.lowercase()?.trimEnd('.')
        } catch (e: Exception) {
            null
        } ?: return null
        // Longest declared host wins, so an overlapping subdomain
        // (chat.z.ai) resolves to its own preset, never to the
        // preset that merely declares the parent domain (z.ai).
        return ALL.flatMap { preset ->
            preset.hosts.filter { host == it || host.endsWith(".$it") }
                .map { preset to it.length }
        }.maxByOrNull { it.second }?.first
    }

    fun origin(url: String): String {
        val uri = java.net.URI(url.trim())
        val scheme = uri.scheme.lowercase()
        val host = uri.host.lowercase().trimEnd('.')
        val port = uri.port
        val defaultPort = if (scheme == "https") 443 else 80
        return if (port == -1 || port == defaultPort) {
            "$scheme://$host"
        } else {
            "$scheme://$host:$port"
        }
    }

    fun stableSeatId(url: String, accountLabel: String): String {
        val preset = identify(url)
        val label = accountLabel.trim().lowercase()
        if (preset != null && label.isEmpty()) return preset.seatId
        val origin = origin(url)
        val base = if (preset != null) {
            "${preset.providerId}-web"
        } else {
            val host = java.net.URI(url.trim()).host.lowercase()
            "web-" + host.replace(Regex("[^a-z0-9]+"), "-").trim('-').take(40)
        }
        val material = if (label.isEmpty()) origin else "$origin\n$label"
        val digest = java.security.MessageDigest.getInstance("SHA-256")
            .digest(material.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }.take(8)
        return "$base-$digest"
    }
}

/** 328: auto-clear a residual composer draft left by a failed
 * ask, so the seat recovers healthy/accepting without manual
 * cleanup. Ownership (GPT 328 review): only a draft exactly matching
 * the app-recorded failed ask clears; a user draft (even
 * unfocused) or unknown draft is never cleared. Focused
 * composer is also kept. Mirror of iOS clearIfOwned. */
object WebSeatDraftScripts {
    /** Marker lifecycle (GPT 328 re-review): mismatch or an
     * empty composer destroys the marker at once, so a later
     * user draft that happens to match can never be cleared.
     * Focused-but-exact and no-composer keep it. */
    fun shouldDestroyMarker(reason: String?, cleared: Boolean): Boolean =
        cleared || reason == "not-owned" || reason == "empty"

    /** Only a draft exactly matching the app-recorded failed
     * ask may clear; unknown/user drafts are kept. */
    fun clearIfOwned(owned: String): String {
        val quoted = org.json.JSONObject.quote(owned)
        return CLEAR_TEMPLATE.replace("__OWNED__", quoted)
    }

    /** Funk 2026-12-19: residual draft in the seat composer is
     * cleared at startup, before typing a fresh ask, and on
     * ask failure. The seat page is the agent workspace; a
     * leftover draft otherwise appends to the next question
     * and breaks exact-insert verification. */
    const val CLEAR_ANY: String = """(() => { const pri = ['#prompt-textarea', 'rich-textarea .ql-editor', '.ql-editor[contenteditable="true"]', 'div[contenteditable="true"][aria-label*="prompt" i]', 'textarea[data-testid="prompt-textarea"]', '.ProseMirror[contenteditable="true"]']; const eds = Array.from(document.querySelectorAll('textarea, input[type="text"], [contenteditable="true"], [contenteditable=""]')); let ce = null; for (let pi = 0; pi < pri.length; pi++) { const el = document.querySelector(pri[pi]); if (el && !el.disabled && !el.readOnly) { ce = el; break; } } if (!ce) ce = eds.find(e => !e.disabled && !e.readOnly) || null; if (!ce) return JSON.stringify({cleared: false, reason: 'no-composer', before: 0, after: 0}); const txt = () => ((ce.value !== undefined && ce.tagName !== 'DIV' ? ce.value : (ce.textContent || ce.innerText || '')) || '').trim(); const before = txt().length; if (!before) return JSON.stringify({cleared: false, reason: 'empty', before: 0, after: 0}); if (document.activeElement === ce && ce.blur) ce.blur(); if (ce.tagName === 'TEXTAREA' || ce.tagName === 'INPUT') { const setter = Object.getOwnPropertyDescriptor(Object.getPrototypeOf(ce), 'value').set; setter.call(ce, ''); ce.dispatchEvent(new InputEvent('input', {inputType: 'deleteContentBackward', bubbles: true})); ce.dispatchEvent(new Event('change', {bubbles: true})); } else { ce.focus(); const sel = window.getSelection(); const range = document.createRange(); range.selectNodeContents(ce); sel.removeAllRanges(); sel.addRange(range); try { document.execCommand('delete', false, null); } catch (e) {} if (txt().length) { ce.innerHTML = ''; } ce.dispatchEvent(new InputEvent('input', {inputType: 'deleteContentBackward', bubbles: true})); if (ce.blur) ce.blur(); } const after = txt().length; return JSON.stringify({cleared: after === 0, reason: 'any', before: before, after: after}); })()"""
    private const val CLEAR_TEMPLATE: String = """(() => { const owned = __OWNED__; const norm = x => (x || '').replace(/\r\n?/g, '\n').split('\n').map(v => v.trim()).filter(v => v.length).join('\n'); const pri = ['#prompt-textarea', 'rich-textarea .ql-editor', '.ql-editor[contenteditable="true"]', 'div[contenteditable="true"][aria-label*="prompt" i]', 'textarea[data-testid="prompt-textarea"]', '.ProseMirror[contenteditable="true"]']; const eds = Array.from(document.querySelectorAll('textarea, input[type="text"], [contenteditable="true"], [contenteditable=""]')); let ce = null; for (let pi = 0; pi < pri.length; pi++) { const el = document.querySelector(pri[pi]); if (el && !el.disabled && !el.readOnly) { ce = el; break; } } if (!ce) ce = eds.find(e => !e.disabled && !e.readOnly) || null; if (!ce) return JSON.stringify({cleared: false, reason: 'no-composer'}); const txt = () => norm(ce.value !== undefined && ce.tagName !== 'DIV' ? ce.value : (ce.textContent || ce.innerText || '')); const before = txt().length; if (!before) return JSON.stringify({cleared: false, reason: 'empty', before: 0, after: 0}); if (!owned || txt() !== norm(owned)) return JSON.stringify({cleared: false, reason: 'not-owned', before: before, after: before}); if (document.activeElement === ce) return JSON.stringify({cleared: false, reason: 'focused', before: before, after: before}); if (ce.tagName === 'TEXTAREA' || ce.tagName === 'INPUT') { const setter = Object.getOwnPropertyDescriptor(Object.getPrototypeOf(ce), 'value').set; setter.call(ce, ''); ce.dispatchEvent(new InputEvent('input', {inputType: 'deleteContentBackward', bubbles: true})); ce.dispatchEvent(new Event('change', {bubbles: true})); } else { ce.focus(); const sel = window.getSelection(); const range = document.createRange(); range.selectNodeContents(ce); sel.removeAllRanges(); sel.addRange(range); try { document.execCommand('delete', false, null); } catch (e) {} if (txt().length) { ce.innerHTML = ''; } ce.dispatchEvent(new InputEvent('input', {inputType: 'deleteContentBackward', bubbles: true})); if (ce.blur) ce.blur(); } const after = txt().length; return JSON.stringify({cleared: after === 0, reason: 'owned', before: before, after: after}); })()"""
}

/** 通用兜底驱动的页面脚本（与 iOS GenericSeatScripts 逐字一致）。 */
object GenericSeatScripts {
    const val PROBE: String = """(() => {         const wcVis = e => { if (!e || e.disabled || e.readOnly) return false; var n = e; while (n) { if ((n.hasAttribute && (n.hasAttribute('hidden') || n.hasAttribute('inert'))) || (n.getAttribute && n.getAttribute('aria-hidden') === 'true') || (n.style && (n.style.display === 'none' || n.style.visibility === 'hidden' || n.style.visibility === 'collapse')) || (typeof window !== 'undefined' && window.getComputedStyle && (function () { try { var cs = window.getComputedStyle(n); return !!cs && (cs.display === 'none' || cs.visibility === 'hidden' || cs.visibility === 'collapse'); } catch (err) { return false; } })())) return false; n = n.parentElement; } return true; };  const wcEds = () => Array.from(document.querySelectorAll('textarea, input[type="text"], [contenteditable="true"], [contenteditable=""]'));  const wcComposer = () => { const pri = ['#prompt-textarea', 'rich-textarea .ql-editor', '.ql-editor[contenteditable="true"]', 'div[contenteditable="true"][aria-label*="prompt" i]', 'textarea[data-testid="prompt-textarea"]'];  for (let pi = 0; pi < pri.length; pi++) { const el = document.querySelector(pri[pi]); if (wcVis(el)) return el; }  const eds = wcEds(); return eds.find(wcVis) || eds[0] || null; };  const ce = wcComposer();  return JSON.stringify({href: location.href, path: location.pathname, composer: !!ce, visComposer: wcVis(ce), msgs: document.querySelectorAll('[data-testid*="message" i], [data-message]').length, msgsKnown: false, tok: window.__wcNavTok || '', iw: window.innerWidth, ih: window.innerHeight}); })()"""

    const val FOCUS_PROBE: String = """(() => {         const wcVis = e => { if (!e || e.disabled || e.readOnly) return false; var n = e; while (n) { if ((n.hasAttribute && (n.hasAttribute('hidden') || n.hasAttribute('inert'))) || (n.getAttribute && n.getAttribute('aria-hidden') === 'true') || (n.style && (n.style.display === 'none' || n.style.visibility === 'hidden' || n.style.visibility === 'collapse')) || (typeof window !== 'undefined' && window.getComputedStyle && (function () { try { var cs = window.getComputedStyle(n); return !!cs && (cs.display === 'none' || cs.visibility === 'hidden' || cs.visibility === 'collapse'); } catch (err) { return false; } })())) return false; n = n.parentElement; } return true; };  const wcEds = () => Array.from(document.querySelectorAll('textarea, input[type="text"], [contenteditable="true"], [contenteditable=""]'));  const wcComposer = () => { const pri = ['#prompt-textarea', 'rich-textarea .ql-editor', '.ql-editor[contenteditable="true"]', 'div[contenteditable="true"][aria-label*="prompt" i]', 'textarea[data-testid="prompt-textarea"]'];  for (let pi = 0; pi < pri.length; pi++) { const el = document.querySelector(pri[pi]); if (wcVis(el)) return el; }  const eds = wcEds(); return eds.find(wcVis) || eds[0] || null; };  const ce = wcComposer();  if (!ce) return JSON.stringify({ok: false, err: 'no-composer'});  ce.focus();  return JSON.stringify({ok: document.activeElement === ce || ce.contains(document.activeElement)}); })()"""

    const val INSERT_TEMPLATE: String = """(() => {         const wcVis = e => { if (!e || e.disabled || e.readOnly) return false; var n = e; while (n) { if ((n.hasAttribute && (n.hasAttribute('hidden') || n.hasAttribute('inert'))) || (n.getAttribute && n.getAttribute('aria-hidden') === 'true') || (n.style && (n.style.display === 'none' || n.style.visibility === 'hidden' || n.style.visibility === 'collapse')) || (typeof window !== 'undefined' && window.getComputedStyle && (function () { try { var cs = window.getComputedStyle(n); return !!cs && (cs.display === 'none' || cs.visibility === 'hidden' || cs.visibility === 'collapse'); } catch (err) { return false; } })())) return false; n = n.parentElement; } return true; };  const wcEds = () => Array.from(document.querySelectorAll('textarea, input[type="text"], [contenteditable="true"], [contenteditable=""]'));  const wcComposer = () => { const pri = ['#prompt-textarea', 'rich-textarea .ql-editor', '.ql-editor[contenteditable="true"]', 'div[contenteditable="true"][aria-label*="prompt" i]', 'textarea[data-testid="prompt-textarea"]'];  for (let pi = 0; pi < pri.length; pi++) { const el = document.querySelector(pri[pi]); if (wcVis(el)) return el; }  const eds = wcEds(); return eds.find(wcVis) || eds[0] || null; };  const ce = wcComposer();  if (!ce) return JSON.stringify({ok: false, err: 'no-composer'});  const q = __WC_QUESTION_JSON__;  ce.focus();  let ok = false;  if (ce.tagName === 'TEXTAREA' || ce.tagName === 'INPUT') {  const setter = Object.getOwnPropertyDescriptor(Object.getPrototypeOf(ce), 'value').set;  setter.call(ce, q);  ce.dispatchEvent(new Event('input', {bubbles: true}));  ok = ce.value === q;  } else {  const sel = window.getSelection(); const range = document.createRange();  range.selectNodeContents(ce); range.collapse(false);  sel.removeAllRanges(); sel.addRange(range);  try { ok = document.execCommand('insertText', false, q); } catch (e) { ok = false; }  if (!ok || (ce.textContent || ce.innerText || '').trim().length === 0) {  try { const dt = new DataTransfer(); dt.setData('text/plain', q);  ce.dispatchEvent(new ClipboardEvent('paste', {clipboardData: dt, bubbles: true, cancelable: true})); } catch (e) {} }  if ((ce.textContent || ce.innerText || '').replace(/\s+/g, ' ').trim() !== q.replace(/\s+/g, ' ').trim()) {  try { ce.dispatchEvent(new InputEvent('beforeinput', {inputType: 'insertText', data: q, bubbles: true, cancelable: true})); } catch (e) {} }  if ((ce.textContent || ce.innerText || '').replace(/\s+/g, ' ').trim() !== q.replace(/\s+/g, ' ').trim()) {  const esc = q.replace(/&/g, '&amp;').replace(/</g, '&lt;').replace(/>/g, '&gt;');  ce.innerHTML = '<p>' + esc + '</p>';  ce.dispatchEvent(new InputEvent('input', {inputType: 'insertText', data: q, bubbles: true})); }  ok = (ce.textContent || ce.innerText || '').replace(/\s+/g, ' ').trim() === q.replace(/\s+/g, ' ').trim(); }  return JSON.stringify({ok: ok, typed: q.length}); })()"""

    const val SEND: String = """(() => { const vis = e => { if (!e || e.disabled || e.getAttribute('aria-disabled') === 'true') return false; var n = e; while (n) { if ((n.hasAttribute && (n.hasAttribute('hidden') || n.hasAttribute('inert'))) || (n.getAttribute && n.getAttribute('aria-hidden') === 'true') || (n.style && (n.style.display === 'none' || n.style.visibility === 'hidden' || n.style.visibility === 'collapse')) || (typeof window !== 'undefined' && window.getComputedStyle && (function () { try { var cs = window.getComputedStyle(n); return !!cs && (cs.display === 'none' || cs.visibility === 'hidden' || cs.visibility === 'collapse'); } catch (err) { return false; } })())) return false; n = n.parentElement; } return true; };  const pri = ['button[data-testid="send-button"]', '#composer-submit-button', 'button[aria-label="Send message"]', 'button[aria-label*="Send prompt" i]', 'button.send-button', 'button[data-test-id="send-button"]'];  for (let pi = 0; pi < pri.length; pi++) { const el = document.querySelector(pri[pi]); if (vis(el)) { el.click(); return 'clicked'; } }  const btns = Array.from(document.querySelectorAll('button, [role="button"], input[type="submit"]'));  const b = btns.find(x => vis(x) && /send|发送|提交|submit/i.test((x.getAttribute('aria-label') || '') + ' ' + (x.textContent || '') + ' ' + (x.value || '')) && !/stop|voice|dictat|停止|语音/i.test(x.getAttribute('aria-label') || ''));  if (b) { b.click(); return 'clicked'; } return 'no-send-btn'; })()"""

    const val SEND_BY_ENTER: String = """(() => {         const wcVis = e => { if (!e || e.disabled || e.readOnly) return false; var n = e; while (n) { if ((n.hasAttribute && (n.hasAttribute('hidden') || n.hasAttribute('inert'))) || (n.getAttribute && n.getAttribute('aria-hidden') === 'true') || (n.style && (n.style.display === 'none' || n.style.visibility === 'hidden' || n.style.visibility === 'collapse')) || (typeof window !== 'undefined' && window.getComputedStyle && (function () { try { var cs = window.getComputedStyle(n); return !!cs && (cs.display === 'none' || cs.visibility === 'hidden' || cs.visibility === 'collapse'); } catch (err) { return false; } })())) return false; n = n.parentElement; } return true; };  const wcEds = () => Array.from(document.querySelectorAll('textarea, input[type="text"], [contenteditable="true"], [contenteditable=""]'));  const wcComposer = () => { const pri = ['#prompt-textarea', 'rich-textarea .ql-editor', '.ql-editor[contenteditable="true"]', 'div[contenteditable="true"][aria-label*="prompt" i]', 'textarea[data-testid="prompt-textarea"]'];  for (let pi = 0; pi < pri.length; pi++) { const el = document.querySelector(pri[pi]); if (wcVis(el)) return el; }  const eds = wcEds(); return eds.find(wcVis) || eds[0] || null; };  const ce = wcComposer();  if (!ce) return 'no-composer'; ce.focus();  ce.dispatchEvent(new KeyboardEvent('keydown', {key: 'Enter', code: 'Enter', keyCode: 13, bubbles: true}));  return 'enter'; })()"""

    const val CONFIRM: String = """(() => {         const wcVis = e => { if (!e || e.disabled || e.readOnly) return false; var n = e; while (n) { if ((n.hasAttribute && (n.hasAttribute('hidden') || n.hasAttribute('inert'))) || (n.getAttribute && n.getAttribute('aria-hidden') === 'true') || (n.style && (n.style.display === 'none' || n.style.visibility === 'hidden' || n.style.visibility === 'collapse')) || (typeof window !== 'undefined' && window.getComputedStyle && (function () { try { var cs = window.getComputedStyle(n); return !!cs && (cs.display === 'none' || cs.visibility === 'hidden' || cs.visibility === 'collapse'); } catch (err) { return false; } })())) return false; n = n.parentElement; } return true; };  const wcEds = () => Array.from(document.querySelectorAll('textarea, input[type="text"], [contenteditable="true"], [contenteditable=""]'));  const wcComposer = () => { const pri = ['#prompt-textarea', 'rich-textarea .ql-editor', '.ql-editor[contenteditable="true"]', 'div[contenteditable="true"][aria-label*="prompt" i]', 'textarea[data-testid="prompt-textarea"]'];  for (let pi = 0; pi < pri.length; pi++) { const el = document.querySelector(pri[pi]); if (wcVis(el)) return el; }  const eds = wcEds(); return eds.find(wcVis) || eds[0] || null; };         const wcSrAsst = /(ChatGPT|Claude|Gemini|Grok|assistant|\bAI\b|助手|模型).{0,24}(说|said|says|antwortet|répond|dice|diz|言|답)/i; const wcSrUser = /^\s*(You|你|您|あなた|Du|Vous|Tú|Tu)[^\n]{0,12}(said|说|says|sagte|dit|dijiste|disse|言|말)/i; const wcSrAnchors = () => Array.from(document.querySelectorAll('.sr-only, .visually-hidden')).map(el => { const t = (el.textContent || '').trim(); if (!t || t.length > 60) return null; const r = wcSrAsst.test(t) ? 'assistant' : wcSrUser.test(t) ? 'user' : ''; return r ? {el: el, role: r, text: ''} : null; }).filter(Boolean); const wcSrSegments = () => { const anchors = wcSrAnchors(); if (!anchors.length) return []; const mainEl = document.querySelector('main'); const root = (mainEl && anchors.every(x => mainEl.contains(x.el))) ? mainEl : document.body; const w = document.createTreeWalker(root, NodeFilter.SHOW_TEXT); let cur = null, n; while (n = w.nextNode()) { let p = n.parentElement; if (!p) continue; let a = anchors.find(x => x.el === p || x.el.contains(p)); if (a) { cur = a; continue; } if (!cur) continue; if (p.closest('form, nav, aside, header, footer, button, [role="button"], [role="toolbar"], [contenteditable], textarea, script, style, [hidden], [aria-hidden="true"], .sr-only, .visually-hidden')) continue; if ((p.style && (p.style.display === 'none' || p.style.visibility === 'hidden' || p.style.visibility === 'collapse')) || (typeof window !== 'undefined' && window.getComputedStyle && (function () { try { var cs = window.getComputedStyle(p); return !!cs && (cs.display === 'none' || cs.visibility === 'hidden' || cs.visibility === 'collapse'); } catch (err) { return false; } })())) continue; let t = (n.nodeValue || '').trim(); if (/^(ChatGPT|Claude|AI).*(犯错|出错|make mistakes|can make mistakes)/i.test(t)) continue; if (t) cur.text += (cur.text ? '\n' : '') + t; } return anchors; }; let wcLevel = 'none'; const wcAnchors = () => { const q = sel => { try { return document.querySelectorAll(sel).length; } catch (e) { return -1; } }; const segs = wcSrSegments(); return {turns: q('[data-testid^="conversation-turn"]'), dataTurn: q('[data-turn]'), mainMd: q('main .markdown'), srOnly: q('.sr-only, .visually-hidden'), srAsst: segs.filter(x => x.role === 'assistant').length, srUser: segs.filter(x => x.role === 'user').length, segLens: segs.map(x => x.text.length)}; }; const wcCands = () => { wcLevel = 'none'; const out = [];  const asst = document.querySelectorAll('[data-message-author-role="assistant"] .markdown, [data-message-author-role="assistant"], model-response message-content, model-response .model-response-text, .model-response-text');  if (asst.length) { const seen = new Set(); asst.forEach(el => { const t = (el.textContent || el.innerText || '').trim(); if (t && !seen.has(t)) { seen.add(t); out.push(t); } }); return out; }  const sels = '[data-testid*="message" i], [data-message], [class*="message" i], [class*="markdown" i], [class*="prose" i]';  document.querySelectorAll(sels).forEach(el => { const t = (el.textContent || el.innerText || '').trim(); if (t) out.push(t); });  if (out.length === 0) { const main = document.querySelector('main') || document.body;  if (main) { main.querySelectorAll('p, li, pre, blockquote').forEach(el => { const t = (el.textContent || el.innerText || '').trim(); if (t.length > 1) out.push(t); }); } }  return out; };  const ce = wcComposer();  const txt = ce ? ((ce.value !== undefined ? ce.value : (ce.textContent || ce.innerText)) || '').trim() : '';  return JSON.stringify({path: location.pathname, blocks: wcCands().length, composerPresent: !!ce, composerEmpty: !!ce && txt.length === 0}); })()"""

    const val EXTRACT: String = """(() => {         const wcSrAsst = /(ChatGPT|Claude|Gemini|Grok|assistant|\bAI\b|助手|模型).{0,24}(说|said|says|antwortet|répond|dice|diz|言|답)/i; const wcSrUser = /^\s*(You|你|您|あなた|Du|Vous|Tú|Tu)[^\n]{0,12}(said|说|says|sagte|dit|dijiste|disse|言|말)/i; const wcSrAnchors = () => Array.from(document.querySelectorAll('.sr-only, .visually-hidden')).map(el => { const t = (el.textContent || '').trim(); if (!t || t.length > 60) return null; const r = wcSrAsst.test(t) ? 'assistant' : wcSrUser.test(t) ? 'user' : ''; return r ? {el: el, role: r, text: ''} : null; }).filter(Boolean); const wcSrSegments = () => { const anchors = wcSrAnchors(); if (!anchors.length) return []; const mainEl = document.querySelector('main'); const root = (mainEl && anchors.every(x => mainEl.contains(x.el))) ? mainEl : document.body; const w = document.createTreeWalker(root, NodeFilter.SHOW_TEXT); let cur = null, n; while (n = w.nextNode()) { let p = n.parentElement; if (!p) continue; let a = anchors.find(x => x.el === p || x.el.contains(p)); if (a) { cur = a; continue; } if (!cur) continue; if (p.closest('form, nav, aside, header, footer, button, [role="button"], [role="toolbar"], [contenteditable], textarea, script, style, [hidden], [aria-hidden="true"], .sr-only, .visually-hidden')) continue; if ((p.style && (p.style.display === 'none' || p.style.visibility === 'hidden' || p.style.visibility === 'collapse')) || (typeof window !== 'undefined' && window.getComputedStyle && (function () { try { var cs = window.getComputedStyle(p); return !!cs && (cs.display === 'none' || cs.visibility === 'hidden' || cs.visibility === 'collapse'); } catch (err) { return false; } })())) continue; let t = (n.nodeValue || '').trim(); if (/^(ChatGPT|Claude|AI).*(犯错|出错|make mistakes|can make mistakes)/i.test(t)) continue; if (t) cur.text += (cur.text ? '\n' : '') + t; } return anchors; }; let wcLevel = 'none'; const wcAnchors = () => { const q = sel => { try { return document.querySelectorAll(sel).length; } catch (e) { return -1; } }; const segs = wcSrSegments(); return {turns: q('[data-testid^="conversation-turn"]'), dataTurn: q('[data-turn]'), mainMd: q('main .markdown'), srOnly: q('.sr-only, .visually-hidden'), srAsst: segs.filter(x => x.role === 'assistant').length, srUser: segs.filter(x => x.role === 'user').length, segLens: segs.map(x => x.text.length)}; }; const wcCands = () => { wcLevel = 'none'; const out = [];  const asst = document.querySelectorAll('[data-message-author-role="assistant"] .markdown, [data-message-author-role="assistant"], model-response message-content, model-response .model-response-text, .model-response-text');  if (asst.length) { const seen = new Set(); asst.forEach(el => { const t = (el.textContent || el.innerText || '').trim(); if (t && !seen.has(t)) { seen.add(t); out.push(t); } }); return out; }  const sels = '[data-testid*="message" i], [data-message], [class*="message" i], [class*="markdown" i], [class*="prose" i]';  document.querySelectorAll(sels).forEach(el => { const t = (el.textContent || el.innerText || '').trim(); if (t) out.push(t); });  if (out.length === 0) { const main = document.querySelector('main') || document.body;  if (main) { main.querySelectorAll('p, li, pre, blockquote').forEach(el => { const t = (el.textContent || el.innerText || '').trim(); if (t.length > 1) out.push(t); }); } }  return out; };  const wcStopVis = e => { if (!e || e.disabled || e.getAttribute('aria-disabled') === 'true') return false; var n = e; while (n) { if ((n.hasAttribute && (n.hasAttribute('hidden') || n.hasAttribute('inert'))) || (n.getAttribute && n.getAttribute('aria-hidden') === 'true') || (n.style && (n.style.display === 'none' || n.style.visibility === 'hidden' || n.style.visibility === 'collapse')) || (typeof window !== 'undefined' && window.getComputedStyle && (function () { try { var cs = window.getComputedStyle(n); return !!cs && (cs.display === 'none' || cs.visibility === 'hidden' || cs.visibility === 'collapse'); } catch (err) { return false; } })())) return false; n = n.parentElement; } return true; };  const stop = Array.from(document.querySelectorAll('button[data-testid="stop-button"], button, [role="button"]'))  .some(x => wcStopVis(x) && /stop|停止生成|停止/i.test((x.getAttribute('aria-label') || '') + ' ' + (x.textContent || '') + ' ' + (x.getAttribute('data-testid') || '')));  const wcCs = wcCands();  return JSON.stringify({stop: stop, candidates: wcCs, users: 0, rows: wcCs.length, path: location.pathname, href: location.href}); })()"""

    const val HEALTH: String = """(() => { try { return JSON.stringify({href: location.href, title: document.title,  vis: document.visibilityState, focus: document.hasFocus(), iw: window.innerWidth, ih: window.innerHeight,  eds: document.querySelectorAll('textarea, [contenteditable="true"], [contenteditable=""]').length,  body: (document.body ? document.body.textContent : '').slice(0, 200)}); }  catch (e) { return JSON.stringify({err: '' + e}); } })()"""

    fun insert(question: String): String = INSERT_TEMPLATE.replace(
        WebSeatScriptSet.QUESTION_PLACEHOLDER,
        WebSeatScriptSet.jsonStringLiteral(question),
    )

    /** 通用登录判据：有输入框、且不在登录/授权路径上（与 iOS 同口径）。 */
    fun probeLooksLoggedIn(href: String, composer: Boolean): Boolean {
        val lower = href.lowercase()
        return composer && !lower.contains("/login") && !lower.contains("/signin") &&
            !lower.contains("/auth") && !href.contains("登录")
    }
}


/**
 * 共享站点脚本模板：只剩 grok / muse / deepseek / qwen /
 * kimi 五家共用。GPT / 豆包 / Gemini / Claude 四腿已各自
 * 独立引擎（GptSeatScripts / DoubaoSeatScripts /
 * GeminiSeatScripts / ClaudeSeatScripts），本对象的
 * scriptSet 对四家只作兼容分发，不再持有四家 spec；
 * 改四家判定去各自引擎，改这里只影响共享五家。
 * Insert succeeds only when the WHOLE normalized composer
 * text equals the question AND the editor's own state
 * agrees (send control enabled; Quill not blank / Quill
 * text matching when the instance is reachable).
 */
object SiteSeatScripts {
    private data class Spec(
        val composer: List<String>,
        val send: List<String>,
        val stop: List<String>,
        val replies: String,
        val gemini: Boolean,
        val users: String = "",
        val rows: String = "",
        // Row body selector for wcRowText; provider-scoped so
        // Claude-only blocks never leak into other seats.
        val rowText: String = ".markdown, .prose",
        // Strict body extraction (Claude): only the configured
        // rowText containers count; missing/empty returns empty
        // instead of TreeWalker-sweeping the whole row, so
        // Thinking/tool text never becomes a candidate.
        val strictRowText: Boolean = false,
        val countReliable: Boolean = false,
        // GPT-only opt-ins (344): screen-off stop control may
        // be zero-size and the generating indicator may be the
        // only positive evidence while no assistant row exists.
        // Defaults keep every other seat behaviour-equivalent.
        val stopAnySize: Boolean = false,
        val generatingSr: Boolean = false,
        val structureEmptyPolls: Int = 20,
        // Doubao/Gemini opt-ins (346 screen-off): the send
        // button and composer may be zero-size with the
        // screen off, so wcSendBtn falls back to any-size
        // matches and confirm reads the any-size composer.
        // Defaults keep every other seat's pick unchanged.
        val sendAnySize: Boolean = false,
        val confirmAnyComposer: Boolean = false,
        // Provider-owned send picker override (355r): a
        // Spec may carry its own wcSendBtn JS (selector
        // list via __WC_SEND_SELS__); null keeps the shared
        // pick unchanged. Provider logic lives in its own
        // Spec entry, not in the shared script constructor.
        val sendBtnJs: String? = null,
        // 355 Doubao-only: a ProseMirror empty editor may
        // still carry placeholder / zero-width text, so
        // confirm emptiness is normalized before it is
        // trusted (see the confirm script below). Default
        // keeps every other seat's confirm text unchanged.
        val confirmNormalizedEmpty: Boolean = false,
        // Claude-only: strict body missing/empty falls back to
        // row visible text excluding thinking/tool/button nodes.
        val rowVisibleFallback: Boolean = false,
        // 354r opt-ins: net probe (fetch hook + rAF/interval
        // diagnostics) and no-progress watchdog default OFF
        // so non-opt-in seats keep pre-354 behaviour
        // (behaviour-equivalent, not byte-identical:
        // extract gains inert fields). GPT: probe +
        // watchdog. Gemini: probe only (StreamGenerate).
        // Probe removal/downgrade plan: this is a
        // diagnostic, not a feature. Once device logs
        // settle GPT EXTRACT / Gemini CONFIRM, flip
        // netProbe off per provider (Spec opt-in, no
        // engine change); if counters must stay, downgrade
        // to fetch counting only and drop the resident
        // rAF/interval. Device A/B (probe on/off) before
        // any claim the probe does not alter behaviour.
        val netProbe: Boolean = false,
        val stallPolls: Int = Int.MAX_VALUE,
        // 355 GPT-only risk circuit: an Unusual-activity
        // banner latches a 10-minute page-local breaker;
        // insert/send/enter refuse (no blind retry), the
        // residual draft is cleared before typing and on
        // trip, and confirm never treats that cleared
        // composer as sent evidence. Default OFF keeps
        // every other seat behaviour-equivalent.
        val riskCircuit: Boolean = false,
    )

    private fun spec(providerId: String): Spec? = when (providerId) {
        "grok" -> Spec(
            composer = listOf(".ProseMirror[contenteditable=\"true\"]", "div.ProseMirror", "textarea[aria-label=\"Ask Grok anything\"]", "textarea[placeholder*=\"Ask\" i]"),
            send = listOf("button[aria-label=\"Submit\"]", "button[aria-label*=\"Submit\" i]", "button[aria-label=\"Send\"]", "button[type=\"submit\"]"),
            stop = listOf("button[aria-label*=\"Stop\" i]"),
            replies = ".message-bubble .markdown, [class*=\"response\" i] .markdown, [data-testid*=\"message\" i] .markdown",
            gemini = false,
        )
        "muse" -> Spec(
            composer = listOf("textarea[aria-label*=\"message\" i]", "div[contenteditable=\"true\"][aria-label*=\"message\" i]", "form textarea", "form div[contenteditable=\"true\"]"),
            send = listOf("button[aria-label*=\"Send\" i]", "button[data-testid*=\"send\" i]", "button[type=\"submit\"]"),
            stop = listOf("button[aria-label*=\"Stop\" i]"),
            replies = "[data-message-author-role=\"assistant\"] .markdown, [class*=\"assistant\" i] .markdown, [class*=\"markdown\" i]",
            gemini = false,
            countReliable = true,
            users = "[data-message-author-role=\"user\"]",
            rows = "[data-message-author-role=\"assistant\"]",
        )
        "deepseek" -> Spec(
            composer = listOf("#chat-input", "textarea[placeholder*=\"DeepSeek\" i]", "textarea[placeholder*=\"发送消息\"]", "textarea[placeholder*=\"给 DeepSeek\"]"),
            send = listOf("div[role=\"button\"][aria-label*=\"发送\"]", "div[role=\"button\"][aria-label*=\"Send\" i]", "button[aria-label*=\"发送\"]", "button[aria-label*=\"Send\" i]"),
            stop = listOf("[role=\"button\"][aria-label*=\"停止\"]", "button[aria-label*=\"停止\"]"),
            replies = ".ds-markdown.ds-markdown--block, .ds-markdown",
            gemini = false,
        )
        "qwen" -> Spec(
            composer = listOf("textarea[placeholder*=\"千问\"]", "textarea[placeholder*=\"提问\"]", "div[contenteditable=\"true\"][aria-label*=\"千问\"]", "form textarea"),
            send = listOf("button[aria-label*=\"发送\"]", "button[data-testid*=\"send\" i]", "form button[type=\"submit\"]"),
            stop = listOf("button[aria-label*=\"停止\"]"),
            replies = "[data-role=\"assistant\"] [class*=\"markdown\" i], [class*=\"answer\" i] [class*=\"markdown\" i], .markdown-body",
            gemini = false,
        )
        "kimi" -> Spec(
            composer = listOf(".chat-input-editor[contenteditable=\"true\"]", "div[contenteditable=\"true\"][aria-label*=\"Kimi\" i]", "textarea[placeholder*=\"Kimi\" i]", "form div[contenteditable=\"true\"]"),
            send = listOf("button[aria-label*=\"发送\"]", ".send-button", "button[data-testid*=\"send\" i]"),
            stop = listOf("button[aria-label*=\"停止\"]"),
            replies = ".segment-content-box .markdown, [class*=\"segment-assistant\" i] .markdown, [class*=\"assistant\" i] .markdown",
            gemini = false,
        )
        // Unknown provider: never silently run another site's
        // selectors (this used to fall through to Gemini).
        else -> null
    }

    private fun jsList(values: List<String>): String =
        values.joinToString(",", "[", "]") { "\"" + it.replace("\\", "\\\\").replace("\"", "\\\"") + "\"" }

    private fun prelude(spec: Spec): String {
        // 346 screen-off opt-in only (Doubao/Gemini): visible
        // send button first, then any-size fallback skipping
        // disabled/readOnly/aria-disabled (no size/display
        // check; 343 Doubao device-proven shape). Loop vars
        // are var for Rhino. Non-opt-in seats keep the
        // previous wcPick/wcSendBtn behaviour.
        val wcPickJs = if (spec.sendAnySize) {
            "const wcPick = sels => { for (var i = 0; i < sels.length; i++) { const els = document.querySelectorAll(sels[i]); for (var j = 0; j < els.length; j++) { if (wcVis(els[j])) return els[j]; } } return null; };"
        } else {
            "const wcPick = sels => { for (let i = 0; i < sels.length; i++) { const els = document.querySelectorAll(sels[i]); for (let j = 0; j < els.length; j++) { if (wcVis(els[j])) return els[j]; } } return null; };"
        }
        // 355r: provider-owned picker override from the
        // Spec entry wins; otherwise the shared pick below
        // is unchanged for every seat.
        val wcSendBtnJs = spec.sendBtnJs
            ?.replace("__WC_SEND_SELS__", jsList(spec.send))
            ?: if (spec.sendAnySize) {
            "const wcSendBtn = () => { const vis = wcPick(${jsList(spec.send)}); if (vis) return vis; const sels = ${jsList(spec.send)}; for (var i = 0; i < sels.length; i++) { const els = document.querySelectorAll(sels[i]); for (var j = 0; j < els.length; j++) { const el = els[j]; if (!el.disabled && !el.readOnly && el.getAttribute('aria-disabled') !== 'true' && wcVis(el)) return el; } } return null; };"
        } else {
            "const wcSendBtn = () => wcPick(${jsList(spec.send)});"
        }
        // 354r: strong-stop grading is GPT-only; every
        // other seat's stopStrong mirrors wcStop exactly
        // (pre-354 semantics, incl. sized disabled stop).
        val wcStopStrongJs = if (spec.stallPolls != Int.MAX_VALUE) {
            "const wcStopStrong = () => ${jsList(spec.stop)}.some(sel => Array.from(document.querySelectorAll(sel)).some(e => wcStopVis(e) && !e.disabled && e.getAttribute('aria-disabled') !== 'true'));"
        } else {
            "const wcStopStrong = wcStop;"
        }
        // 354r: fetch hook + rAF/interval probe only for
        // netProbe opt-in seats (GPT/Gemini); other seats'
        // scripts contain no __wcNet at all.
        val wcNetJs = if (spec.netProbe) {
            "const wcNet = (() => { if (window.__wcNet) return window.__wcNet; const n = {convStarted: 0, convHeaders: 0, convBytes: 0, convPrepareStarted: 0, convPrepareHeaders: 0, convPrepareBytes: 0, streamGenerate: 0, fetchTotal: 0, xhrOpenTotal: 0}; window.__wcNet = n; try { const of = window.fetch; if (of && !of.__wcWrapped) { const wf = function(input, init) { n.fetchTotal++; let u = ''; let m = 'GET'; try { u = typeof input === 'string' ? input : (input && input.url) || ''; m = ((init && init.method) || (input && input.method) || 'GET').toUpperCase(); } catch (e) {} const isPrepare = m === 'POST' && /\\/backend-api\\/conversation\\/prepare(\\?|$)/.test(u); const isConv = m === 'POST' && /\\/backend-api\\/conversation(\\?|$)/.test(u); const isStream = u.indexOf('StreamGenerate') >= 0; if (isConv) n.convStarted++; if (isPrepare) n.convPrepareStarted++; if (isStream) n.streamGenerate++; return of.apply(this, arguments); }; wf.__wcWrapped = true; window.fetch = wf; } } catch (e) {} try { const xo = XMLHttpRequest.prototype.open; if (xo && !xo.__wcWrapped) { const wo = function() { n.xhrOpenTotal++; return xo.apply(this, arguments); }; wo.__wcWrapped = true; XMLHttpRequest.prototype.open = wo; } } catch (e) {} return n; })(); " +
            "const wcNetDiag = () => ({convStarted: wcNet.convStarted, convHeaders: wcNet.convHeaders, convBytes: wcNet.convBytes, convPrepareStarted: wcNet.convPrepareStarted, convPrepareHeaders: wcNet.convPrepareHeaders, convPrepareBytes: wcNet.convPrepareBytes, streamGenerate: wcNet.streamGenerate, fetchTotal: wcNet.fetchTotal, xhrOpenTotal: wcNet.xhrOpenTotal, vis: document.visibilityState, hook: window.fetch && window.fetch.__wcWrapped ? 1 : 0, xhr: window.XMLHttpRequest && XMLHttpRequest.prototype.open && XMLHttpRequest.prototype.open.__wcWrapped ? 1 : 0, xhrNative: window.XMLHttpRequest && XMLHttpRequest.prototype.open && /\\[native code\\]/.test(String(XMLHttpRequest.prototype.open)) ? 1 : 0}); " +
            "const wcSample = cs => { const q = sel => { try { return sel ? document.querySelectorAll(sel).length : 0; } catch (e) { return -1; } }; const stops = []; ${jsList(spec.stop)}.forEach(sel => { try { document.querySelectorAll(sel).forEach(e => stops.push(e)); } catch (e) {} }); const a = wcAnchors(); return {primaryRows: q(wcRowsSel), fallbackRows: a.srAsst, turns: a.turns, markdown: a.mainMd, srAssistant: a.srAsst, generatingSr: wcGenerating() ? 1 : 0, stopCount: stops.length, stopDisabled: stops.filter(e => e.disabled || e.getAttribute('aria-disabled') === 'true').length, lastAssistantTextLength: cs && cs.length ? cs[cs.length - 1].length : 0, href: location.href}; };"
        } else {
            ""
        }
        // 355: risk-circuit helpers only for the opt-in
        // seat (GPT); other preludes gain no wcRisk* code.
        val wcRiskJs = if (spec.riskCircuit) {
            "const wcRiskRe = /(unusual activity|异常活动|活动异常)/i; const wcRiskHidden = node => { var n = node; while (n) { if (n.hasAttribute && (n.hasAttribute('hidden') || n.hasAttribute('inert'))) return true; if (n.getAttribute && n.getAttribute('aria-hidden') === 'true') return true; if ((n.style && (n.style.display === 'none' || n.style.visibility === 'hidden' || n.style.visibility === 'collapse')) || (typeof window !== 'undefined' && window.getComputedStyle && (function () { try { var cs = window.getComputedStyle(n); return !!cs && (cs.display === 'none' || cs.visibility === 'hidden' || cs.visibility === 'collapse'); } catch (err) { return false; } })())) return true; n = n.parentElement; } return false; }; const wcRiskBanner = () => { try { return Array.from(document.querySelectorAll('[role=\"alert\"], [role=\"alertdialog\"], [role=\"dialog\"], [role=\"status\"], [aria-live=\"assertive\"], [data-testid*=\"toast\" i], [class*=\"toast\" i], [class*=\"banner\" i]')).some(el => { if (!el || wcRiskHidden(el)) return false; if (el.closest && el.closest('[data-message-author-role], [data-testid^=\"conversation-turn\"], form, [contenteditable]')) return false; const t = (el.textContent || el.innerText || '').trim(); return t.length > 0 && t.length <= 500 && wcRiskRe.test(t); }); } catch (e) { return false; } }; const wcRiskLatched = () => { try { const t = window.__wcRiskCircuitAt || 0; return t > 0 && (Date.now() - t) < 600000; } catch (e) { return false; } }; const wcRiskCheck = () => { const b = wcRiskBanner(); if (b) { try { window.__wcRiskCircuitAt = Date.now(); } catch (e) {} } return b || wcRiskLatched(); }; const wcDraftLen = ce => ce ? wcText(ce).replace(/[\\u200b\\u200c\\u200d\\ufeff\\u00a0]/g, '').trim().length : -1; const wcClearDraft = ce => { if (!ce) return false; if (wcDraftLen(ce) === 0) return true; try { ce.focus(); } catch (e) {} if (ce.tagName === 'TEXTAREA' || ce.tagName === 'INPUT') { try { const setter = Object.getOwnPropertyDescriptor(Object.getPrototypeOf(ce), 'value').set; setter.call(ce, ''); } catch (e) { ce.value = ''; } } else { try { const sel = window.getSelection(); const range = document.createRange(); range.selectNodeContents(ce); sel.removeAllRanges(); sel.addRange(range); } catch (e) {} try { document.execCommand('delete', false, null); } catch (e) {} if (wcDraftLen(ce) > 0) { try { ce.innerHTML = ''; } catch (e) {} } } try { ce.dispatchEvent(new InputEvent('input', {inputType: 'deleteContentBackward', bubbles: true})); } catch (e) {} try { ce.dispatchEvent(new Event('change', {bubbles: true})); } catch (e) {} return wcDraftLen(ce) === 0; };"
        } else {
            ""
        }
        return """
        const wcVis = e => { if (!e || e.disabled || e.readOnly) return false; var n = e; while (n) { if ((n.hasAttribute && (n.hasAttribute('hidden') || n.hasAttribute('inert'))) || (n.getAttribute && n.getAttribute('aria-hidden') === 'true') || (n.style && (n.style.display === 'none' || n.style.visibility === 'hidden' || n.style.visibility === 'collapse')) || (typeof window !== 'undefined' && window.getComputedStyle && (function () { try { var cs = window.getComputedStyle(n); return !!cs && (cs.display === 'none' || cs.visibility === 'hidden' || cs.visibility === 'collapse'); } catch (err) { return false; } })())) return false; n = n.parentElement; } return true; };
        $wcPickJs
        const wcComposer = () => wcPick(${jsList(spec.composer)});
        const wcAnyComposer = () => { const sels = ${jsList(spec.composer)}; for (let i = 0; i < sels.length; i++) { const el = document.querySelector(sels[i]); if (el && !el.disabled && !el.readOnly && wcVis(el)) return el; } return null; };
        $wcSendBtnJs
        const wcNorm = s => (s || '').replace(/\r\n?/g, '\n').split('\n').map(x => x.trim()).filter(x => x.length).join('\n');
        const wcText = ce => wcNorm(ce.value !== undefined && ce.tagName !== 'DIV' ? ce.value : (ce.textContent || ce.innerText || ''));
        const wcRowsSel = ${jsList(listOf(spec.rows))}[0];
        /* 327: row-first extraction. Prefer the .markdown block;
           when absent/empty fall back to the row visible text,
           excluding buttons/toolbars/hidden/sr-only. Never body.
           Strict providers (Claude) never fall back: only the
           configured body containers count, missing/empty is
           empty, so Thinking/tool text cannot pollute replies.
           Block comment only: prelude newlines are flattened to
           spaces below, a line comment would comment out the
           whole script (327 SyntaxError, seat never healthy). */
        const wcRowTextSel = ${jsList(listOf(spec.rowText))}[0];
        const wcStrictRowText = ${spec.strictRowText};
        const wcRowVisibleFallback = ${spec.rowVisibleFallback};
        const wcVisibleText = row => {
          const parts = [];
          const walk = (node, skip) => {
            var kids = node.childNodes || [];
            for (var i = 0; i < kids.length; i++) {
              var c = kids[i];
              if (c.nodeType === 3) {
                var t = (c.nodeValue || '').trim();
                if (!skip && t) parts.push(t);
                continue;
              }
              if (c.nodeType !== 1) continue;
              var tag = (c.tagName || '').toLowerCase();
              var cls = (typeof c.className === 'string') ? c.className : '';
              var dt = c.getAttribute ? (c.getAttribute('data-testid') || '') : '';
              var s2 = skip || tag === 'button' || tag === 'model-thoughts' || tag === 'script' || tag === 'style' || (c.getAttribute && (c.getAttribute('role') === 'button' || c.getAttribute('role') === 'toolbar' || c.getAttribute('aria-hidden') === 'true')) || (c.hasAttribute && c.hasAttribute('hidden')) || cls.indexOf('sr-only') >= 0 || cls.indexOf('visually-hidden') >= 0 || cls.indexOf('thinking') >= 0 || cls.indexOf('thought') >= 0 || cls.indexOf('tool-use') >= 0 || cls.indexOf('tool_use') >= 0 || dt.indexOf('thinking') >= 0 || dt.indexOf('thought') >= 0 || dt.indexOf('tool') >= 0 || (c.style && (c.style.display === 'none' || c.style.visibility === 'hidden' || c.style.visibility === 'collapse')) || (typeof window !== 'undefined' && window.getComputedStyle && (function () { try { var cs = window.getComputedStyle(c); return !!cs && (cs.display === 'none' || cs.visibility === 'hidden' || cs.visibility === 'collapse'); } catch (err) { return false; } })());
              walk(c, s2);
            }
          };
          walk(row, false);
          return parts.join('\n').trim();
        };
        const wcRowText = row => {
          if (wcStrictRowText) {
            const boxes = [];
            if (wcRowTextSel && row.matches && row.matches(wcRowTextSel)) boxes.push(row);
            if (wcRowTextSel) row.querySelectorAll(wcRowTextSel).forEach(el => {
              if (!boxes.some(b => b.contains(el))) boxes.push(el);
            });
            const strict = boxes.map(el => (el.textContent || el.innerText || '').trim())
              .filter(t => t).join('\n').trim();
            if (strict) return strict;
            return wcRowVisibleFallback ? wcVisibleText(row) : '';
          }
          const md = wcRowTextSel ? row.querySelector(wcRowTextSel) : null;
          const mt = md ? (md.textContent || md.innerText || '').trim() : '';
          if (mt) return mt;
          return wcVisibleText(row);
        };
        const wcDiag = () => { const q = sel => { if (!sel) return 0; try { return document.querySelectorAll(sel).length; } catch (e) { return -1; } }; const btn = wcSendBtn(); return {composer: q(${jsList(spec.composer)}.join(',')), send: q(${jsList(spec.send)}.join(',')), send_disabled: !btn || !!btn.disabled || btn.getAttribute('aria-disabled') === 'true', stop: q(${jsList(spec.stop)}.join(',')), users: q(wcUsersSel), rows: q(wcRowsSel), replies: q(wcRepliesSel), rowText: q(wcRowTextSel), strict: wcStrictRowText, fallback: wcRowVisibleFallback, visibleLen: (() => { try { const r = wcRowsSel ? document.querySelector(wcRowsSel) : null; return r ? wcVisibleText(r).length : -1; } catch (e) { return -2; } })(), kids: (() => { try { const r = wcRowsSel ? document.querySelector(wcRowsSel) : null; return r && r.childNodes ? r.childNodes.length : -1; } catch (e) { return -2; } })(), rowTextLen: (() => { try { const r = wcRowsSel ? document.querySelector(wcRowsSel) : null; return r ? ((r.innerText || r.textContent || "").length) : -1; } catch (e) { return -2; } })(), role: (() => { try { const r = wcRowsSel ? document.querySelector(wcRowsSel) : null; return r ? wcRole(r) : ""; } catch (e) { return "err"; } })()}; };
        /* 330: rows=0 on device (assistant row selector dead,
           reply visible in page). Fall back in order: row
           selector, spec.replies, conversation-turn wrappers,
           main .markdown. User turns excluded; never body. */
        const wcRepliesSel = ${jsList(listOf(spec.replies))}[0];
        const wcUsersSel = ${jsList(listOf(spec.users))}[0];
        /* 330r2: every fallback level passes role attribution.
           Positively-user content (role attrs, users selector,
           user bubble, user turn) is never a candidate; the
           last main .markdown level requires a confirmable
           assistant container, else zero candidates rather
           than mistaking the user message for the reply. */
        const wcUserMark = (wcRowsSel ? '[data-message-author-' + 'role="user"], ' : '') + '[data-turn="user"], [data-role="user"], [data-testid="user' + '-message"], [class*="user' + '-message" i]';
        const wcAsstMark = (wcRowsSel ? '[data-message-author-' + 'role="assistant"], ' : '') + '[data-turn="assistant"], [data-role="assistant"], [data-testid="assistant' + '-message"]';
        const wcRole = el => { try {
          let n = el;
          while (n && n !== document.body) {
            if (n.matches && n.matches(wcUserMark)) return 'user';
            if (wcUsersSel && n.matches && n.matches(wcUsersSel)) return 'user';
            if (n.matches && n.matches(wcAsstMark)) return 'assistant';
            if (wcRowsSel && n.matches && n.matches(wcRowsSel)) return 'assistant';
            n = n.parentElement;
          }
          const turn = el.closest ? el.closest('[data-testid^="conversation-turn"], [data-turn]') : null;
          if (turn) {
            if (turn.querySelector(wcUserMark)) return 'user';
            if (wcUsersSel && turn.querySelector(wcUsersSel)) return 'user';
            if (turn.querySelector(wcAsstMark)) return 'assistant'; const sr = turn.querySelector('.sr-only, .visually-hidden'); if (sr && /(ChatGPT|Claude|Gemini|Grok|assistant|\bAI\b|助手|模型).{0,24}(说|said|says|antwortet|répond|dice|diz|言|답)/i.test(sr.textContent || '')) return 'assistant';
          }
        } catch (e) {} return ''; };
        const wcSrAsst = /(ChatGPT|Claude|Gemini|Grok|assistant|\bAI\b|助手|模型).{0,24}(说|said|says|antwortet|répond|dice|diz|言|답)/i; const wcSrUser = /^\s*(You|你|您|あなた|Du|Vous|Tú|Tu)[^\n]{0,12}(said|说|says|sagte|dit|dijiste|disse|言|말)/i; const wcSrAnchors = () => Array.from(document.querySelectorAll('.sr-only, .visually-hidden')).map(el => { const t = (el.textContent || '').trim(); if (!t || t.length > 60) return null; const r = wcSrAsst.test(t) ? 'assistant' : wcSrUser.test(t) ? 'user' : ''; return r ? {el: el, role: r, text: ''} : null; }).filter(Boolean); const wcSrSegments = () => { const anchors = wcSrAnchors(); if (!anchors.length) return []; const mainEl = document.querySelector('main'); const root = (mainEl && anchors.every(x => mainEl.contains(x.el))) ? mainEl : document.body; const w = document.createTreeWalker(root, NodeFilter.SHOW_TEXT); let cur = null, n; while (n = w.nextNode()) { let p = n.parentElement; if (!p) continue; let a = anchors.find(x => x.el === p || x.el.contains(p)); if (a) { cur = a; continue; } if (!cur) continue; if (p.closest('form, nav, aside, header, footer, button, [role="button"], [role="toolbar"], [contenteditable], textarea, script, style, [hidden], [aria-hidden="true"], .sr-only, .visually-hidden')) continue; if ((p.style && (p.style.display === 'none' || p.style.visibility === 'hidden' || p.style.visibility === 'collapse')) || (typeof window !== 'undefined' && window.getComputedStyle && (function () { try { var cs = window.getComputedStyle(p); return !!cs && (cs.display === 'none' || cs.visibility === 'hidden' || cs.visibility === 'collapse'); } catch (err) { return false; } })())) continue; let t = (n.nodeValue || '').trim(); if (/^(ChatGPT|Claude|AI).*(犯错|出错|make mistakes|can make mistakes)/i.test(t)) continue; if (t) cur.text += (cur.text ? '\n' : '') + t; } return anchors; }; let wcLevel = 'none'; const wcAnchors = () => { const q = sel => { try { return document.querySelectorAll(sel).length; } catch (e) { return -1; } }; const segs = wcSrSegments(); return {turns: q('[data-testid^="conversation-turn"]'), dataTurn: q('[data-turn]'), mainMd: q('main .markdown'), srOnly: q('.sr-only, .visually-hidden'), srAsst: segs.filter(x => x.role === 'assistant').length, srUser: segs.filter(x => x.role === 'user').length, segLens: segs.map(x => x.text.length)}; }; const wcCands = () => { wcLevel = 'none'; const out = []; const seen = new Set();
          const push = t => { t = (t || '').trim(); if (t && !seen.has(t)) { seen.add(t); out.push(t); } };
          const grab = (sel, needAsst) => { try { document.querySelectorAll(sel).forEach(el => { const r = wcRole(el); if (r === 'user') return; if (needAsst && r !== 'assistant') return; push(wcRowText(el)); }); } catch (e) {} };
          if (wcRowsSel) { grab(wcRowsSel, true); if (out.length) { wcLevel = 'rows'; return out; } }
          grab(wcRepliesSel, !!wcRowsSel);
          if (out.length) { wcLevel = 'replies'; return out; }
          /* turn/main/sr levels stay reachable for no-rows providers, each still needs positive assistant evidence, zero candidates stays none. */
          const turnSels = ['[data-turn="assistant"]', '[data-testid^="conversation-turn"]'];
          for (let ti = 0; ti < turnSels.length; ti++) { const sel = turnSels[ti];
            try { document.querySelectorAll(sel).forEach(turn => {
              if (wcRole(turn) !== 'assistant') return;
              if (sel.indexOf('conversation-turn') >= 0 && !turn.querySelector('.markdown')) return;
              push(wcRowText(turn));
            }); } catch (e) {}
            if (out.length) { wcLevel = 'turn'; return out; }
          }
          grab('main .markdown.prose, main .markdown', true);
          if (out.length) { wcLevel = 'main'; return out; }
          /* Strict providers: an assistant row with no body
             container must not be rescued by sr segmentation
             sweeping Thinking/tool text. */
          if (!(wcStrictRowText && wcRowsSel && document.querySelector(wcRowsSel))) {
            wcSrSegments().filter(x => x.role === 'assistant').forEach(x => push(x.text));
          }
          if (out.length) wcLevel = 'sr';
          return out; };
        const wcStopVis = e => { if (!e || e.disabled || e.getAttribute('aria-disabled') === 'true') return false; var n = e; while (n) { if ((n.hasAttribute && (n.hasAttribute('hidden') || n.hasAttribute('inert'))) || (n.getAttribute && n.getAttribute('aria-hidden') === 'true') || (n.style && (n.style.display === 'none' || n.style.visibility === 'hidden' || n.style.visibility === 'collapse')) || (typeof window !== 'undefined' && window.getComputedStyle && (function () { try { var cs = window.getComputedStyle(n); return !!cs && (cs.display === 'none' || cs.visibility === 'hidden' || cs.visibility === 'collapse'); } catch (err) { return false; } })())) return false; n = n.parentElement; } return true; };
        const wcStopAnySize = ${spec.stopAnySize};
        const wcGeneratingSr = ${spec.generatingSr};
        /* GPT opt-in: zero-size stop still counts when enabled
           and not display/visibility hidden; disabled, hidden
           and aria-hidden controls never count. */
        const wcStopAny = e => { if (!e || e.disabled || e.getAttribute('aria-disabled') === 'true' || e.hasAttribute('hidden') || e.getAttribute('aria-hidden') === 'true') return false; var n = e; while (n) { if ((n.hasAttribute && (n.hasAttribute('hidden') || n.hasAttribute('inert'))) || (n.getAttribute && n.getAttribute('aria-hidden') === 'true') || (n.style && (n.style.display === 'none' || n.style.visibility === 'hidden' || n.style.visibility === 'collapse')) || (typeof window !== 'undefined' && window.getComputedStyle && (function () { try { var cs = window.getComputedStyle(n); return !!cs && (cs.display === 'none' || cs.visibility === 'hidden' || cs.visibility === 'collapse'); } catch (err) { return false; } })())) return false; n = n.parentElement; } return true; };
        /* GPT opt-in generating evidence: sr/live/status text
           only, short status strings, never reply candidates. */
        const wcGenerating = () => wcGeneratingSr && Array.from(document.querySelectorAll('.sr-only, .visually-hidden, [aria-live], [role="status"]')).some(el => { const t = (el.textContent || '').trim(); return t.length > 0 && t.length <= 80 && /(ChatGPT.*(正在回应|正在生成|思考中)|ChatGPT is (responding|generating|thinking))/i.test(t); });
        const wcStopBtn = () => ${jsList(spec.stop)}.some(sel => Array.from(document.querySelectorAll(sel)).some(wcStopAnySize ? wcStopAny : wcStopVis));
        const wcStop = () => wcStopBtn() || wcGenerating();
        $wcStopStrongJs
        $wcNetJs
        $wcRiskJs
        const wcUsers = () => { const sel = ${jsList(listOf(spec.users))}[0]; const n = sel ? document.querySelectorAll(sel).length : 0; if (n > 0) return n; const turns = new Set(); document.querySelectorAll('[data-turn="user"], [data-testid^="conversation-turn"]').forEach(t => { if (wcRole(t) === 'user') turns.add(t); }); if (turns.size > 0) return turns.size; return wcSrAnchors().filter(x => x.role === 'user').length; };
        const wcRows = () => { const n = wcRowsSel ? document.querySelectorAll(wcRowsSel).length : 0; if (n > 0) return n; const sr = wcSrAnchors().filter(x => x.role === 'assistant').length; return sr > 0 ? sr : wcCands().length; };
    """.trimIndent().replace("\n", " ")
    }

    fun scriptSet(
        providerId: String,
        // 354 B4 test hook: probe-retirement shape.
        netProbeOverride: Boolean? = null,
    ): WebSeatScriptSet {
        // 四腿独立引擎兼容分发：判定在各自对象里，
        // 共享模板下方只服务 grok/muse/deepseek/qwen/kimi。
        when (providerId) {
            "gpt" -> return GptSeatScripts.scriptSet(netProbeOverride)
            "doubao" -> return DoubaoSeatScripts.scriptSet(netProbeOverride)
            "gemini" -> return GeminiSeatScripts.scriptSet(netProbeOverride)
            "claude" -> return ClaudeSeatScripts.scriptSet(netProbeOverride)
        }
        val spec = spec(providerId)?.let {
            if (netProbeOverride == null) it
            else it.copy(netProbe = netProbeOverride)
        }
            ?: return WebSeatScriptLibrary.genericSet()
        val pre = prelude(spec)
        // 355 GPT-only snippets; empty for every other seat.
        val riskProbeField = if (spec.riskCircuit) "risk: wcRiskCheck(), " else ""
        val riskInsertJs = if (spec.riskCircuit) "if (wcRiskCheck()) { const cleared = wcClearDraft(ce); return JSON.stringify({ok: false, err: 'risk-circuit', risk: true, exact: false, editorOk: false, sendReady: false, typed: 0, composer_len: wcText(ce).length, send_disabled: true, draft_cleared: cleared, diag: wcDiag()}); } if (!exact() && wcDraftLen(ce) > 0 && !wcClearDraft(ce)) { return JSON.stringify({ok: false, err: 'draft-clear-failed', risk: false, exact: false, editorOk: false, sendReady: false, typed: 0, composer_len: wcText(ce).length, send_disabled: true, draft_cleared: false, diag: wcDiag()}); }" else ""
        val riskInsertField = if (spec.riskCircuit) "risk: false, " else ""
        val riskConfirmJs = if (spec.riskCircuit) "const wcRiskNow = wcRiskCheck();" else ""
        val riskConfirmObj = if (spec.riskCircuit) ", {risk: wcRiskNow}" else ""
        val riskExtractField = if (spec.riskCircuit) "risk: wcRiskCheck(), " else ""
        val probe = "(() => { $pre const ce = wcAnyComposer(); const sendPresent = ${jsList(spec.send)}.some(sel => !!document.querySelector(sel)); return JSON.stringify({href: location.href, path: location.pathname, composer: !!ce, visComposer: wcVis(ce), sendPresent: sendPresent, msgs: wcCands().length, msgsKnown: ${spec.countReliable}, tok: window.__wcNavTok || '', ${riskProbeField}iw: window.innerWidth, ih: window.innerHeight}); })()"
        val focus = "(() => { $pre const ce = wcComposer(); if (!ce) return JSON.stringify({ok: false, err: 'no-composer'}); ce.focus(); return JSON.stringify({ok: document.activeElement === ce || ce.contains(document.activeElement)}); })()"
        // Gemini-only Quill lookup (351 screen-off): the
        // instance may hang on .ql-container or another
        // ancestor/subtree node, not ce/rich-textarea; the
        // narrow lookup left DOM text the model never saw,
        // so send stayed missing/disabled (350 tries=10).
        val geminiQuillJs = if (spec.gemini) {
            "const wcFindQuill = ce => { try { var n = ce; " +
                "while (n) { if (n.__quill) return n.__quill; " +
                "n = n.parentElement; } " +
                "var host = ce.closest ? ce.closest('rich-textarea') : null; " +
                "if (host) { var all = host.querySelectorAll('*'); " +
                "for (var i = 0; i < all.length; i++) " +
                "if (all[i].__quill) return all[i].__quill; } " +
                "} catch (e) {} return null; }; " +
                "const wcGeminiResync = ce => { const draft = wcText(ce); " +
                "const diag = {quill_reachable_before: false, " +
                "quill_reachable_after: false, set_text_called: false, " +
                "set_text_ok: false}; if (!draft) return diag; " +
                "const quill = wcFindQuill(ce); " +
                "diag.quill_reachable_before = !!quill; " +
                "if (quill && typeof quill.setText === 'function' && " +
                "(typeof quill.getText !== 'function' || " +
                "wcNorm(quill.getText()) !== draft)) { " +
                "diag.set_text_called = true; " +
                "try { quill.setText(draft + '\\n', 'user'); " +
                "diag.set_text_ok = true; } catch (e) {} } " +
                "diag.quill_reachable_after = !!wcFindQuill(ce); " +
                "return diag; }; " +
                // 357 Gemini-only diag: button inventory
                // (counts by state/label class/hidden chain),
                // visibilityState code and page-level
                // one-shot rAF liveness: kicked latch allows
                // only the first schedule per page, even
                // after its callback completes (357r B1;
                // never recursive, 354 removed the loop).
                // Snapshot reads the previous kick's
                // pending/count/kicked before any kick.
                "const wcGeminiBtnDiag = () => { try { " +
                "const btns = Array.from(document.querySelectorAll('button')); " +
                "const chain = (e, pred) => { var n = e; while (n) { if (pred(n)) return true; n = n.parentElement; } return false; }; " +
                "const cnt = f => btns.filter(f).length; " +
                "const label = e => (e.getAttribute && e.getAttribute('aria-label')) || ''; " +
                "const raf = window.__wcRaf || {count: 0, pending: 0, last: 0, kicked: 0}; " +
                "const out = {btn_total: btns.length, " +
                "role_btn_total: document.querySelectorAll('[role=\"button\"]').length, " +
                "btn_enabled: cnt(e => !e.disabled && e.getAttribute('aria-disabled') !== 'true'), " +
                "btn_disabled: cnt(e => !!e.disabled), " +
                "btn_aria_disabled: cnt(e => e.getAttribute('aria-disabled') === 'true'), " +
                "btn_send_label: cnt(e => /send|发送/i.test(label(e))), " +
                "btn_mic_label: cnt(e => /mic|microphone|语音|麦克风/i.test(label(e))), " +
                "btn_hidden: cnt(e => chain(e, n => !!(n.hasAttribute && n.hasAttribute('hidden')))), " +
                "btn_aria_hidden: cnt(e => chain(e, n => !!(n.getAttribute && n.getAttribute('aria-hidden') === 'true'))), " +
                "btn_inert: cnt(e => chain(e, n => !!(n.hasAttribute && n.hasAttribute('inert')))), " +
                "btn_inline_hidden: cnt(e => chain(e, n => !!(n.style && (n.style.display === 'none' || n.style.visibility === 'hidden' || n.style.visibility === 'collapse')))), " +
                "btn_computed_hidden: cnt(e => chain(e, n => { try { var cs = window.getComputedStyle ? window.getComputedStyle(n) : null; return !!cs && (cs.display === 'none' || cs.visibility === 'hidden' || cs.visibility === 'collapse'); } catch (err) { return false; } })), " +
                "btn_submit: cnt(e => ((e.getAttribute('type') || '').toLowerCase() === 'submit')), " +
                "visibility_state: document.visibilityState === 'visible' ? 1 : document.visibilityState === 'hidden' ? 2 : document.visibilityState === 'prerender' ? 3 : 0, " +
                "doc_hidden: document.hidden ? 1 : 0, " +
                "doc_focus: document.hasFocus && document.hasFocus() ? 1 : 0, " +
                "raf_count: raf.count || 0, raf_pending: raf.pending ? 1 : 0, raf_kicked: raf.kicked ? 1 : 0, " +
                "raf_age_ms: raf.last ? Math.max(0, Math.round(Date.now() - raf.last)) : -1}; " +
                "if (!raf.kicked && !raf.pending && typeof requestAnimationFrame === 'function') { raf.kicked = 1; raf.pending = 1; window.__wcRaf = raf; try { requestAnimationFrame(() => { raf.count = (raf.count || 0) + 1; raf.pending = 0; raf.last = Date.now(); }); } catch (e) { raf.pending = 0; } } " +
                "return out; } catch (e) { return {btn_total: -1}; } }; "
        } else {
            ""
        }
        val geminiState = if (spec.gemini) """
            const host = ce.closest('rich-textarea');
            const quill = wcFindQuill(ce);
            const quillOk = !quill || typeof quill.getText !== 'function' || wcNorm(quill.getText()).replace(/\s+/g, '') === wcNorm(q).replace(/\s+/g, '');
            const editorOk = !ce.classList.contains('ql-blank') && quillOk;
            const quillReachable = !!quill;
            const quillLen = quill && typeof quill.getText === 'function' ? wcNorm(quill.getText()).length : -1;
        """ else "const editorOk = true; const quillReachable = false; const quillLen = -1;"
        val geminiInsert = if (spec.gemini) """
            /* 334 device: DOM text exact but Quill model blank
               (editorOk/sendReady false, draft never sends).
               Drive Quill itself first so its model, ql-blank
               class and the send button all agree. */
            try { const host0 = ce.closest('rich-textarea');
              const quill0 = wcFindQuill(ce);
              if (quill0 && typeof quill0.setText === 'function') {
                quill0.setText(q + '\n', 'user');
                if (typeof quill0.setSelection === 'function') quill0.setSelection(q.length, 0, 'user');
                ce.dispatchEvent(new InputEvent('input', {inputType: 'insertText', data: q, bubbles: true}));
                if (host0) { host0.dispatchEvent(new Event('input', {bubbles: true})); host0.dispatchEvent(new Event('change', {bubbles: true})); }
              } } catch (e) {}
        """ else ""
        val insert = """(() => { $pre $geminiQuillJs const ce = wcComposer();
            if (!ce) return JSON.stringify({ok: false, err: 'no-composer'});
            const q = __WC_QUESTION_JSON__; ce.focus();
            $geminiInsert
            /* 357 device: multiline q lands as <p> per line;
               textContent concatenates blocks with no newline
               (typed 965 vs composer_len 962, diff = 3 breaks),
               so exact compares whitespace-stripped text. */
            const wcFoldWs = t => wcNorm(t).replace(/\s+/g, '');
            const exact = () => wcFoldWs(wcText(ce)) === wcFoldWs(q);
            const selectAll = () => { const sel = window.getSelection(); const range = document.createRange();
              range.selectNodeContents(ce); sel.removeAllRanges(); sel.addRange(range); };
            $riskInsertJs
            if (exact()) {
              /* Quill-first insert already landed; do not let the
                 generic fallbacks re-type over it. */
            } else if (ce.tagName === 'TEXTAREA' || ce.tagName === 'INPUT') {
              const setter = Object.getOwnPropertyDescriptor(Object.getPrototypeOf(ce), 'value').set;
              setter.call(ce, q); ce.dispatchEvent(new InputEvent('input', {inputType: 'insertText', data: q, bubbles: true}));
            } else {
              selectAll();
              try { document.execCommand('insertText', false, q); } catch (e) {}
              if (!exact()) { try { const dt = new DataTransfer(); dt.setData('text/plain', q);
                selectAll(); ce.dispatchEvent(new ClipboardEvent('paste', {clipboardData: dt, bubbles: true, cancelable: true})); } catch (e) {} }
              if (!exact()) { try { selectAll();
                ce.dispatchEvent(new InputEvent('beforeinput', {inputType: 'insertText', data: q, bubbles: true, cancelable: true})); } catch (e) {} }
              if (!exact()) { const esc = q.split('\n').map(line => '<p>' +
                line.replace(/&/g, '&amp;').replace(/</g, '&lt;').replace(/>/g, '&gt;') + '</p>').join('');
                ce.innerHTML = esc;
                ce.dispatchEvent(new InputEvent('input', {inputType: 'insertText', data: q, bubbles: true})); }
            }
            $geminiState
            const btn = wcSendBtn();
            const sendReady = !!btn && !btn.disabled && btn.getAttribute('aria-disabled') !== 'true';
            const ok = exact() && editorOk;
            return JSON.stringify({ok: ok, exact: exact(), editorOk: editorOk, sendReady: sendReady, typed: q.length, composer_len: wcText(ce).length, send_disabled: !sendReady, quill_reachable: quillReachable, quill_len: quillLen, actual: wcText(ce).length, ${riskInsertField}geminiDiag: ${if (spec.gemini) "wcGeminiBtnDiag()" else "null"}, diag: wcDiag()});
          })()""".replace("\n", " ")
        // Gemini-only send (346 screen-off): the draft may sit
        // in a zero-size composer with Quill's model out of
        // sync, so the click alone never submits. Re-sync
        // Quill from the DOM draft, focus, fire input/change,
        // then the same send-button click as every seat.
        // Non-Gemini send keeps the previous click text.
        val send = if (spec.gemini) {
            "(() => { $pre $geminiQuillJs const ce = wcComposer() || wcAnyComposer(); " +
                "var diag = {quill_reachable_before: false, quill_reachable_after: false, set_text_called: false, set_text_ok: false}; " +
                "if (ce) { const host = ce.closest ? ce.closest('rich-textarea') : null; " +
                "const draft = wcText(ce); diag = wcGeminiResync(ce); " +
                "ce.focus(); " +
                "try { ce.dispatchEvent(new InputEvent('input', {inputType: 'insertText', data: draft, bubbles: true})); } catch (e) {} " +
                "if (host) { try { host.dispatchEvent(new Event('input', {bubbles: true})); host.dispatchEvent(new Event('change', {bubbles: true})); } catch (e) {} } } " +
                "const b = wcSendBtn(); var r = 'no-send-btn'; " +
                "if (b && !b.disabled && b.getAttribute('aria-disabled') !== 'true') { b.click(); r = 'clicked'; } " +
                "Object.assign(diag, wcGeminiBtnDiag()); diag.r = r; return JSON.stringify(diag); })()"
        } else if (spec.riskCircuit) {
            // 355 GPT: risk banner/latch -> clear draft, no
            // click, explicit refusal (engine retries then
            // re-refuse; never a blind send).
            "(() => { $pre if (wcRiskCheck()) { const wcRiskCe = wcComposer() || wcAnyComposer(); if (wcRiskCe) wcClearDraft(wcRiskCe); return 'risk-circuit'; } const b = wcSendBtn(); if (b && !b.disabled && b.getAttribute('aria-disabled') !== 'true') { b.click(); return 'clicked'; } return 'no-send-btn'; })()"
        } else {
            "(() => { $pre const b = wcSendBtn(); if (b && !b.disabled && b.getAttribute('aria-disabled') !== 'true') { b.click(); return 'clicked'; } return 'no-send-btn'; })()"
        }
        // Gemini-only enter (346): any-size composer plus the
        // full keydown/keypress/keyup sequence with legacy
        // keyCode/which pinned to 13 (Quill/Angular handlers
        // key off different fields). Non-Gemini enter keeps
        // the previous single-keydown text.
        val enter = if (spec.gemini) {
            "(() => { $pre $geminiQuillJs const ce = wcComposer() || wcAnyComposer(); " +
                "if (!ce) return JSON.stringify(Object.assign({r: 'no-composer', quill_reachable_before: false, quill_reachable_after: false, set_text_called: false, set_text_ok: false}, wcGeminiBtnDiag())); " +
                "const diag = wcGeminiResync(ce); ce.focus(); " +
                "['keydown', 'keypress', 'keyup'].forEach(function (t) { " +
                "var ev = new KeyboardEvent(t, {key: 'Enter', code: 'Enter', bubbles: true, cancelable: true}); " +
                "try { Object.defineProperty(ev, 'keyCode', {value: 13}); } catch (e) {} " +
                "try { Object.defineProperty(ev, 'which', {value: 13}); } catch (e) {} " +
                "ce.dispatchEvent(ev); }); Object.assign(diag, wcGeminiBtnDiag()); diag.r = 'enter'; return JSON.stringify(diag); })()"
        } else if (spec.riskCircuit) {
            // 355 GPT: Enter fallback is also circuit-broken.
            "(() => { $pre if (wcRiskCheck()) { const wcRiskCe = wcComposer() || wcAnyComposer(); if (wcRiskCe) wcClearDraft(wcRiskCe); return 'risk-circuit'; } const ce = wcComposer(); if (!ce) return 'no-composer'; ce.focus(); ce.dispatchEvent(new KeyboardEvent('keydown', {key: 'Enter', code: 'Enter', keyCode: 13, bubbles: true})); return 'enter'; })()"
        } else {
            "(() => { $pre const ce = wcComposer(); if (!ce) return 'no-composer'; ce.focus(); ce.dispatchEvent(new KeyboardEvent('keydown', {key: 'Enter', code: 'Enter', keyCode: 13, bubbles: true})); return 'enter'; })()"
        }
        // confirmAnyComposer opt-in (Doubao/Gemini): a
        // zero-size composer still proves present/empty.
        // Non-opt-in confirm keeps wcComposer() only.
        val confirmCe = if (spec.confirmAnyComposer) {
            "wcComposer() || wcAnyComposer()"
        } else {
            "wcComposer()"
        }
        // 352 Gemini-only confirm evidence: normalized-empty
        // (ql-blank OR zero-width/nbsp-stripped text empty),
        // prompt-carrying user-query node (strong signal;
        // the question placeholder is substituted by
        // WebSeatScriptSet.confirmFor, absent in driver
        // packages -> userMatch stays false), and generating
        // (stop control at any size, screen-off geometry).
        // Non-Gemini confirm text is unchanged.
        val geminiConfirmJs = if (spec.gemini) {
            "const wcStripZw = s => (s || '').replace(/[\\u200b\\u200c\\u200d\\ufeff\\u00a0]/g, ''); " +
                "const wcEmptyNorm = !!ce && (ce.classList.contains('ql-blank') && wcStripZw(wcText(ce)).trim().length === 0); " +
                "const wcPrompt = wcStripZw(wcNorm(__WC_QUESTION_JSON__)); " +
                "const wcUserNodes = Array.from(document.querySelectorAll('user-query')); " +
                "const wcUserMatch = wcPrompt.length > 0 && wcUserNodes.slice(__WC_BEFORE_USERS__).some(n => wcStripZw(wcNorm(n.textContent || n.innerText || '')).indexOf(wcPrompt.slice(0, 120)) >= 0); " +
                "const wcGeneratingNow = ${jsList(spec.stop)}.some(sel => Array.from(document.querySelectorAll(sel)).some(wcStopAny)); " +
                "const wcGeminiConfirm = {composerEmpty: wcEmptyNorm, qlBlank: !!ce && ce.classList.contains('ql-blank'), composerLenNorm: ce ? wcStripZw(wcText(ce)).trim().length : -1, userMatch: wcUserMatch, generating: wcGeneratingNow, " +
                // 354 B4: probe retired (netProbe=false) must
                // not ReferenceError on wcNet; zero fields keep
                // confirm fail-closed (uncertain, no resend).
                (if (spec.netProbe) "streamGenerate: wcNet.streamGenerate, hook: wcNetDiag().hook, xhr: wcNetDiag().xhr, xhrNative: wcNetDiag().xhrNative, fetchTotal: wcNet.fetchTotal, xhrOpenTotal: wcNet.xhrOpenTotal}; "
                 else "streamGenerate: 0, hook: 0, xhr: 0, xhrNative: 0, fetchTotal: 0, xhrOpenTotal: 0}; ")
        } else {
            "const wcGeminiConfirm = {}; "
        }
        // 355 Doubao-only confirm evidence: normalized
        // emptiness (zero-width/nbsp stripped, placeholder
        // text equal to the placeholder attribute counts
        // as empty; any other draft text stays non-empty,
        // fail-closed) plus any-size generating for
        // diagnostics. Non-opt-in confirm text unchanged.
        val doubaoConfirmJs = if (spec.confirmNormalizedEmpty) {
            "const wcStripZw = s => (s || '').replace(/[\\u200b\\u200c\\u200d\\ufeff\\u00a0]/g, ''); " +
                "const wcPlaceholder = ce ? (ce.getAttribute('data-placeholder') || ce.getAttribute('aria-placeholder') || ce.getAttribute('placeholder') || '') : ''; " +
                "const wcComposerNorm = ce ? wcStripZw(wcText(ce)).trim() : ''; " +
                "const wcPlaceholderNorm = wcStripZw(wcNorm(wcPlaceholder)).trim(); " +
                "const wcEmptyNorm = !!ce && (wcComposerNorm.length === 0 || (wcPlaceholderNorm.length > 0 && wcComposerNorm === wcPlaceholderNorm)); " +
                "const wcGeneratingNow = ${jsList(spec.stop)}.some(sel => Array.from(document.querySelectorAll(sel)).some(wcStopAny)); " +
                "const wcDoubaoConfirm = {composerEmpty: wcEmptyNorm, composerLenNorm: ce ? wcComposerNorm.length : -1, generating: wcGeneratingNow}; "
        } else {
            ""
        }
        val confirmEmptyJs = when {
            spec.gemini -> "wcGeminiConfirm.composerEmpty"
            spec.confirmNormalizedEmpty ->
                "wcDoubaoConfirm.composerEmpty"
            spec.riskCircuit ->
                "!!ce && wcText(ce).length === 0 && !wcRiskNow"
            else -> "!!ce && wcText(ce).length === 0"
        }
        val confirm = if (spec.confirmNormalizedEmpty) {
            "(() => { $pre const ce = $confirmCe; $doubaoConfirmJs return JSON.stringify(Object.assign({path: location.pathname, blocks: wcCands().length, users: wcUsers(), rows: wcRows(), composerPresent: !!ce, composerEmpty: $confirmEmptyJs, diag: wcDiag()}, wcDoubaoConfirm)); })()"
        } else {
            "(() => { $pre const ce = $confirmCe; $geminiConfirmJs $riskConfirmJs return JSON.stringify(Object.assign({path: location.pathname, blocks: wcCands().length, users: wcUsers(), rows: wcRows(), composerPresent: !!ce, composerEmpty: $confirmEmptyJs, diag: wcDiag()}, wcGeminiConfirm$riskConfirmObj)); })()"
        }
        val extractNetJs = if (spec.netProbe) {
            "net: wcNetDiag(), sample: wcSample(wcCs), "
        } else {
            ""
        }
        val extract = "(() => { $pre const wcCs = wcCands(); return JSON.stringify({stop: wcStop(), stopStrong: wcStopStrong(), stopBtn: wcStopBtn(), generatingSr: wcGenerating(), $extractNetJs" +
            "${riskExtractField}emptyPolls: ${spec.structureEmptyPolls}, stallPolls: ${spec.stallPolls}, candidates: wcCs, users: wcUsers(), rows: wcRows(), level: wcLevel, anchors: wcAnchors(), diag: wcDiag(), path: location.pathname, href: location.href}); })()"
        val health = "(() => { try { $pre return JSON.stringify({href: location.href, title: document.title, vis: document.visibilityState, focus: document.hasFocus(), iw: window.innerWidth, ih: window.innerHeight, eds: wcComposer() ? 1 : 0, body: (document.body ? document.body.textContent : '').slice(0, 200)}); } catch (e) { return JSON.stringify({err: '' + e}); } })()"
        return WebSeatScriptSet(probe, focus, insert, send, enter, confirm, extract, health)
    }
}

/** 通用驱动回复挑选（纯函数，与 iOS GenericReplyPicker 同逻辑）。 */
object GenericReplyPicker {
    fun pickReply(
        before: List<String>,
        after: List<String>,
        question: String,
        beforeRows: Int = 0,
        afterRows: Int = 0,
    ): String? {
        val own = question.trim()
        // A new assistant row is the reply even when its text
        // repeats an earlier short answer verbatim (326).
        if (afterRows > beforeRows) {
            val last = after.lastOrNull { it.isNotBlank() }
            if (last != null && last != own) return last
        }
        val beforeCounts = before.groupingBy { it }.eachCount()
        for (i in after.indices.reversed()) {
            val candidate = after[i]
            if (candidate.isBlank()) continue
            val total = after.subList(0, i + 1).count { it == candidate }
            if (total > (beforeCounts[candidate] ?: 0)) {
                return if (candidate == own) null else candidate
            }
        }
        return null
    }

    fun isSettled(previous: String?, current: String, stopVisible: Boolean): Boolean =
        !stopVisible && current.isNotEmpty() && previous == current
}

/** 一份驱动的完整脚本集（数据形态：可被脚本包按字段覆盖）。 */
data class WebSeatScriptSet(
    val probe: String,
    val focusProbe: String,
    val insertTemplate: String,
    val send: String,
    val sendEnter: String,
    val confirm: String,
    val extract: String,
    val health: String,
) {
    fun insert(question: String): String = insertTemplate.replace(
        QUESTION_PLACEHOLDER,
        jsonStringLiteral(question),
    )

    /** True while the raw [confirm] still carries an
     *  unsubstituted placeholder (Gemini): evaluating it
     *  as-is would run broken JS / match nothing, so raw
     *  use must go through [rawConfirmOrNull] and fail
     *  closed instead. */
    val confirmHasPlaceholders: Boolean
        get() = confirm.contains(QUESTION_PLACEHOLDER) ||
            confirm.contains(BEFORE_USERS_PLACEHOLDER)

    /** Raw confirm script only when it needs no
     *  substitution; null = caller must use [confirmFor]
     *  (or fail closed), never evaluate the template. */
    fun rawConfirmOrNull(): String? =
        confirm.takeIf { !confirmHasPlaceholders }

    /** 352: Gemini confirm carries the prompt placeholder
     * for the user-node match; every other seat's confirm
     * has no placeholder and is returned unchanged.
     * beforeUsers is substituted first so a question that
     * itself contains a placeholder string cannot be
     * rewritten inside its JSON literal. */
    fun confirmFor(
        question: String,
        beforeUsers: Int = 0,
    ): String = confirm.replace(
        BEFORE_USERS_PLACEHOLDER,
        beforeUsers.coerceAtLeast(0).toString(),
    ).replace(
        QUESTION_PLACEHOLDER,
        jsonStringLiteral(question),
    )

    companion object {
        const val QUESTION_PLACEHOLDER = "__WC_QUESTION_JSON__"
        const val BEFORE_USERS_PLACEHOLDER =
            "__WC_BEFORE_USERS__"

        /** 问题文本 → JS 字符串字面量（含引号），与 ClaudeSeatScripts.insert 同法。 */
        fun jsonStringLiteral(value: String): String {
            val arr = JSONArray(listOf(value)).toString()
            return arr.substring(1, arr.length - 1)
        }
    }
}

/** 脚本包里对某驱动的覆盖：只给要换的字段，其余沿用内置。 */
data class WebSeatScriptOverrides(
    val probe: String? = null,
    val insert: String? = null,
    val send: String? = null,
    val sendEnter: String? = null,
    val confirm: String? = null,
    val extract: String? = null,
    val focusProbe: String? = null,
    val health: String? = null,
) {
    fun mergedInto(base: WebSeatScriptSet): WebSeatScriptSet = WebSeatScriptSet(
        probe = probe ?: base.probe,
        focusProbe = focusProbe ?: base.focusProbe,
        insertTemplate = insert ?: base.insertTemplate,
        send = send ?: base.send,
        sendEnter = sendEnter ?: base.sendEnter,
        confirm = confirm ?: base.confirm,
        extract = extract ?: base.extract,
        health = health ?: base.health,
    )

    fun toJson(): JSONObject = JSONObject().apply {
        probe?.let { put("probe", it) }
        insert?.let { put("insert", it) }
        send?.let { put("send", it) }
        sendEnter?.let { put("sendEnter", it) }
        confirm?.let { put("confirm", it) }
        extract?.let { put("extract", it) }
        focusProbe?.let { put("focusProbe", it) }
        health?.let { put("health", it) }
    }

    companion object {
        fun fromJson(obj: JSONObject): WebSeatScriptOverrides = WebSeatScriptOverrides(
            probe = obj.optString("probe").ifEmpty { null },
            insert = obj.optString("insert").ifEmpty { null },
            send = obj.optString("send").ifEmpty { null },
            sendEnter = obj.optString("sendEnter").ifEmpty { null },
            confirm = obj.optString("confirm").ifEmpty { null },
            extract = obj.optString("extract").ifEmpty { null },
            focusProbe = obj.optString("focusProbe").ifEmpty { null },
            health = obj.optString("health").ifEmpty { null },
        )
    }
}

/** 可刷新驱动脚本包：版本号 + SHA-256 校验和 + 按驱动分的覆盖表。 */
data class WebSeatScriptPackage(
    val version: Int,
    val checksum: String,
    val drivers: Map<String, WebSeatScriptOverrides>,
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("version", version)
        put("checksum", checksum)
        val map = JSONObject()
        for ((id, overrides) in drivers) map.put(id, overrides.toJson())
        put("drivers", map)
    }

    companion object {
        fun fromJson(obj: JSONObject): WebSeatScriptPackage {
            val map = mutableMapOf<String, WebSeatScriptOverrides>()
            val driversObj = obj.optJSONObject("drivers")
            if (driversObj != null) {
                val keys = driversObj.keys()
                while (keys.hasNext()) {
                    val key = keys.next()
                    driversObj.optJSONObject(key)?.let { map[key] = WebSeatScriptOverrides.fromJson(it) }
                }
            }
            return WebSeatScriptPackage(
                version = obj.optInt("version", 0),
                checksum = obj.optString("checksum", ""),
                drivers = map,
            )
        }
    }
}

/**
 * 脚本包完整性校验：校验和覆盖一份双端逐字一致的规范串（版本 +
 * 驱动编号排序 + 八个字段定序）。注意：校验和只防传输损坏/误装，
 * 不是发布者签名——边界写在 docs/webseat-self-service-add-site.md。
 */
object WebSeatScriptPackageVerifier {
    fun canonicalPayload(pkg: WebSeatScriptPackage): String {
        val sb = StringBuilder()
        sb.append("v=").append(pkg.version).append('\n')
        for (driverId in pkg.drivers.keys.sorted()) {
            sb.append(driverId).append('\n')
            val o = pkg.drivers.getValue(driverId)
            sb.append("probe=").append(o.probe ?: "").append('\n')
            sb.append("insert=").append(o.insert ?: "").append('\n')
            sb.append("send=").append(o.send ?: "").append('\n')
            sb.append("sendEnter=").append(o.sendEnter ?: "").append('\n')
            sb.append("confirm=").append(o.confirm ?: "").append('\n')
            sb.append("extract=").append(o.extract ?: "").append('\n')
            sb.append("focusProbe=").append(o.focusProbe ?: "").append('\n')
            sb.append("health=").append(o.health ?: "").append('\n')
        }
        return sb.toString()
    }

    fun checksum(of: WebSeatScriptPackage): String {
        val digest = java.security.MessageDigest.getInstance("SHA-256")
            .digest(canonicalPayload(of).toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it.toInt() and 0xFF) }
    }

    fun isValid(pkg: WebSeatScriptPackage): Boolean =
        pkg.version > 0 && pkg.checksum == checksum(pkg)
}

/** 安装门（纯函数，可单测）：校验通过且版本严格更新才装。 */
object WebSeatScriptPackageRules {
    fun shouldInstall(candidate: WebSeatScriptPackage, activeVersion: Int): Boolean =
        WebSeatScriptPackageVerifier.isValid(candidate) && candidate.version > activeVersion
}

/** 内置脚本集（脚本包未装/拉取失败时的回退版，版本 1）。 */
object WebSeatScriptLibrary {
    fun genericSet(): WebSeatScriptSet = WebSeatScriptSet(
        probe = GenericSeatScripts.PROBE,
        focusProbe = GenericSeatScripts.FOCUS_PROBE,
        insertTemplate = GenericSeatScripts.INSERT_TEMPLATE,
        send = GenericSeatScripts.SEND,
        sendEnter = GenericSeatScripts.SEND_BY_ENTER,
        confirm = GenericSeatScripts.CONFIRM,
        extract = GenericSeatScripts.EXTRACT,
        health = GenericSeatScripts.HEALTH,
    )

    fun builtinSet(driverId: String): WebSeatScriptSet = when (driverId) {
        WebSeatDriverKind.GPT -> GptSeatScripts.scriptSet()
        WebSeatDriverKind.GEMINI -> GeminiSeatScripts.scriptSet()
        WebSeatDriverKind.GROK -> SiteSeatScripts.scriptSet("grok")
        WebSeatDriverKind.MUSE -> SiteSeatScripts.scriptSet("muse")
        WebSeatDriverKind.DOUBAO -> DoubaoSeatScripts.scriptSet()
        WebSeatDriverKind.DEEPSEEK -> SiteSeatScripts.scriptSet("deepseek")
        WebSeatDriverKind.QWEN -> SiteSeatScripts.scriptSet("qwen")
        WebSeatDriverKind.KIMI -> SiteSeatScripts.scriptSet("kimi")
        WebSeatDriverKind.CLAUDE -> WebSeatScriptSet(
            probe = ClaudeSeatScripts.PROBE,
            focusProbe = ClaudeSeatScripts.FOCUS_PROBE,
            insertTemplate = ClaudeSeatScripts.INSERT_TEMPLATE,
            send = ClaudeSeatScripts.SEND,
            sendEnter = ClaudeSeatScripts.SEND_BY_ENTER,
            confirm = ClaudeSeatScripts.CONFIRM,
            extract = ClaudeSeatScripts.EXTRACT_LAST,
            health = ClaudeSeatScripts.HEALTH,
        )
        // Generic and any unknown driver id: generic scripts.
        // Unknown ids used to fall through to Claude's scripts,
        // probing claude.ai DOM on another site (iOS already
        // fell back to generic; this restores parity).
        else -> genericSet()
    }
}

/** 通用一轮的阶段标记（引用传递：后段失败也能读到已达成的门）。 */
class GenericAskMarks {
    @Volatile var sendConfirmed: Boolean = false
    @Volatile var replyExtracted: Boolean = false
    @Volatile var completionObserved: Boolean = false
}

/** 通用一轮的结果：回复正文 + 本轮证明了哪几项实测门。 */
data class GenericAskOutcome(
    val text: String,
    val href: String,
    val sendConfirmed: Boolean,
    val extractOk: Boolean,
    val completionOk: Boolean,
)
