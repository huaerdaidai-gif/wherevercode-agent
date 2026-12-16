package wherevercode.agent.core.hand

/**
 * HandDiagnostics: status line + full error. Owner muse3.
 *
 * 真实诊断状态（原生 Hand 阶段1）：前台服务/运行时把状态迁移、心跳与
 * 失败原因写进来，诊断页与通知只读这里，不再各读一份文件猜状态。
 * 错误全显：recordError 保存异常类名+消息+完整堆栈（上限
 * [MAX_ERROR_CHARS] 防无界增长），statusLine 给一行摘要，
 * detailedReport 给诊断页全文。线程：任意线程可写，内部同步；
 * 时间由调用方注入（默认系统时钟），便于单测。
 */
object HandDiagnostics {

    const val MAX_ERROR_CHARS = 8_000

    /** 一行状态名（stopped/starting/running/failed/user_stopped 等）。 */
    @Volatile var state: String = "stopped"
        private set

    /** 最近一次错误全文（类名: 消息 + 堆栈）；无错误为空串。 */
    @Volatile var lastError: String = ""
        private set

    @Volatile var lastErrorAtMs: Long = 0L
        private set

    @Volatile var startedAtMs: Long = 0L
        private set

    @Volatile var lastHeartbeatAtMs: Long = 0L
        private set

    @Volatile var heartbeatCount: Long = 0L
        private set

    @Volatile var wakeLockHeld: Boolean = false
        private set

    @Volatile var foreground: Boolean = false
        private set

    @Synchronized
    fun recordState(newState: String, nowMs: Long = System.currentTimeMillis()) {
        state = newState
        if (newState == "starting" || newState == "running") {
            if (startedAtMs == 0L || newState == "starting") startedAtMs = nowMs
        }
        if (newState == "stopped" || newState == "user_stopped") {
            wakeLockHeld = false
            foreground = false
        }
    }

    @Synchronized
    fun recordHeartbeat(nowMs: Long = System.currentTimeMillis()) {
        lastHeartbeatAtMs = nowMs
        heartbeatCount += 1
    }

    @Synchronized
    fun recordWakeLock(held: Boolean) {
        wakeLockHeld = held
    }

    @Synchronized
    fun recordForeground(isForeground: Boolean) {
        foreground = isForeground
    }

    /** 错误全显：不截断成一行，堆栈完整保存（仅防无界的硬上限）。 */
    @Synchronized
    fun recordError(e: Throwable, nowMs: Long = System.currentTimeMillis()) {
        val full = e.stackTraceToString()
        lastError = if (full.length > MAX_ERROR_CHARS) {
            full.take(MAX_ERROR_CHARS) + "\n…(truncated ${full.length - MAX_ERROR_CHARS} chars)"
        } else {
            full
        }
        lastErrorAtMs = nowMs
        state = "failed"
    }

    @Synchronized
    fun recordErrorMessage(message: String, nowMs: Long = System.currentTimeMillis()) {
        lastError = message.take(MAX_ERROR_CHARS)
        lastErrorAtMs = nowMs
        state = "failed"
    }

    @Synchronized
    fun clearError() {
        lastError = ""
        lastErrorAtMs = 0L
        if (state == "failed") state = "stopped"
    }

    /** 仅供单测/进程重启后复位；生产路径不调用。 */
    @Synchronized
    fun resetForTest() {
        state = "stopped"
        lastError = ""
        lastErrorAtMs = 0L
        startedAtMs = 0L
        lastHeartbeatAtMs = 0L
        heartbeatCount = 0L
        wakeLockHeld = false
        foreground = false
    }

    fun uptimeMs(nowMs: Long = System.currentTimeMillis()): Long =
        if (startedAtMs == 0L) 0L else (nowMs - startedAtMs).coerceAtLeast(0L)

    fun heartbeatAgeMs(nowMs: Long = System.currentTimeMillis()): Long? =
        if (lastHeartbeatAtMs == 0L) null else (nowMs - lastHeartbeatAtMs).coerceAtLeast(0L)

    /** 一行状态：通知/诊断页首行。错误只带首行，全文见 detailedReport。 */
    fun statusLine(nowMs: Long = System.currentTimeMillis()): String {
        val age = heartbeatAgeMs(nowMs)
        val firstErrorLine = lastError.lineSequence().firstOrNull().orEmpty()
        return buildString {
            append("state=").append(state)
            append(" uptime_s=").append(uptimeMs(nowMs) / 1000)
            append(" heartbeat_age_s=").append(age?.div(1000)?.toString() ?: "never")
            append(" heartbeats=").append(heartbeatCount)
            append(" wakelock=").append(if (wakeLockHeld) "held" else "released")
            append(" foreground=").append(foreground)
            if (firstErrorLine.isNotEmpty()) append(" error=").append(firstErrorLine)
        }
    }

    /** 诊断页全文：状态行 + 错误全文，不截断到 200 字。 */
    fun detailedReport(nowMs: Long = System.currentTimeMillis()): String = buildString {
        append(statusLine(nowMs))
        if (lastError.isNotEmpty()) {
            append("\nlast_error_at_ms=").append(lastErrorAtMs)
            append("\n").append(lastError)
        }
    }
}
