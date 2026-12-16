package wherevercode.agent.core.hand

/**
 * HandRuntime: lifecycle state. Owner muse3. User stop persisted by caller.
 *
 * 真实运行时状态机（原生 Hand 阶段1）：前台服务/WakeLock/health 的
 * 单一事实源。App 启动只问 [shouldAutoStart]（用户停止落盘后重启不
 * 自动拉起，SPEC 存储与备份节）；HandHostService 把 onCreate/启动
 * 成功/失败/onDestroy 回报进来；health 由心跳新鲜度判定，不靠
 * “服务对象还在”假装健康。
 *
 * generation 防迟到污染：每次 beginStart 自增一代，旧一代的
 * markRunning/markFailed/heartbeat 回调一律忽略（服务被 stop 后
 * 旧线程才返回成功，不能把已停止状态改回 running）。
 * 线程：任意线程可调用，内部同步；时间注入便于单测。
 */
object HandRuntime {

    enum class Phase { STOPPED, STARTING, RUNNING, FAILED, USER_STOPPED }

    enum class Health { STOPPED, STARTING, HEALTHY, STALE, FAILED, USER_STOPPED }

    /** 心跳超过此年龄判定 STALE（服务心跳周期 30s，容忍两次丢失）。 */
    const val HEARTBEAT_STALE_MS: Long = 90_000L

    @Volatile var phase: Phase = Phase.STOPPED
        private set

    @Volatile var running: Boolean = false
        private set

    @Volatile var userStopped: Boolean = false
        private set

    @Volatile var generation: Long = 0L
        private set

    @Volatile var startCount: Long = 0L
        private set

    @Volatile var lastTransitionAtMs: Long = 0L
        private set

    /**
     * App 启动决策：仅当用户开过本机主机（enabled 落盘）且没有
     * 用户停止记录时才自动拉起。旧版本只有 enabled、无 user_stopped
     * 记录时按未停止处理（兼容已开启用户）。
     */
    fun shouldAutoStart(enabledPersisted: Boolean, userStoppedPersisted: Boolean): Boolean =
        enabledPersisted && !userStoppedPersisted

    /**
     * App 启动时同步落盘状态到内存，并返回是否应拉起前台服务。
     * 用户停止过则 phase=USER_STOPPED，诊断如实显示，不假装 stopped 原因不明。
     */
    @Synchronized
    fun onAppStart(
        enabledPersisted: Boolean,
        userStoppedPersisted: Boolean,
        nowMs: Long = System.currentTimeMillis(),
    ): Boolean {
        userStopped = userStoppedPersisted
        val start = shouldAutoStart(enabledPersisted, userStoppedPersisted)
        if (!start && phase != Phase.RUNNING && phase != Phase.STARTING) {
            phase = if (userStoppedPersisted) Phase.USER_STOPPED else Phase.STOPPED
            running = false
            lastTransitionAtMs = nowMs
            HandDiagnostics.recordState(phase.name.lowercase(), nowMs)
        }
        return start
    }

    /** 开始一次启动，返回本代 generation；回调必须带同一代才生效。 */
    @Synchronized
    fun beginStart(nowMs: Long = System.currentTimeMillis()): Long {
        generation += 1
        startCount += 1
        userStopped = false
        phase = Phase.STARTING
        running = false
        lastTransitionAtMs = nowMs
        HandDiagnostics.recordState("starting", nowMs)
        return generation
    }

    @Synchronized
    fun markRunning(gen: Long, nowMs: Long = System.currentTimeMillis()): Boolean {
        if (gen != generation || phase == Phase.USER_STOPPED) return false
        phase = Phase.RUNNING
        running = true
        lastTransitionAtMs = nowMs
        HandDiagnostics.recordState("running", nowMs)
        HandDiagnostics.recordHeartbeat(nowMs)
        return true
    }

    @Synchronized
    fun markFailed(gen: Long, error: Throwable, nowMs: Long = System.currentTimeMillis()): Boolean {
        if (gen != generation || phase == Phase.USER_STOPPED) return false
        phase = Phase.FAILED
        running = false
        lastTransitionAtMs = nowMs
        HandDiagnostics.recordError(error, nowMs)
        return true
    }

    /**
     * 服务销毁/系统回收：回 STOPPED 可由下次启动再拉；但 FAILED 与
     * USER_STOPPED 不覆盖——启动失败后服务自停，诊断必须保留失败
     * 原因，不能被随后的 onDestroy 洗成普通停止。
     */
    @Synchronized
    fun markStopped(gen: Long, nowMs: Long = System.currentTimeMillis()): Boolean {
        if (gen != generation) return false
        if (phase != Phase.USER_STOPPED && phase != Phase.FAILED) {
            phase = Phase.STOPPED
            HandDiagnostics.recordState("stopped", nowMs)
        }
        running = false
        lastTransitionAtMs = nowMs
        return true
    }

    /**
     * 用户主动停止：内存立即 USER_STOPPED 并作废当前代（迟到回调
     * 不得复活）；落盘由调用方写 user_stopped=true 后重启不自动拉起。
     */
    @Synchronized
    fun markUserStopped(nowMs: Long = System.currentTimeMillis()) {
        generation += 1
        userStopped = true
        phase = Phase.USER_STOPPED
        running = false
        lastTransitionAtMs = nowMs
        HandDiagnostics.recordState("user_stopped", nowMs)
    }

    /** 用户重新开启：清停止标记，后续 beginStart 正常计数。 */
    @Synchronized
    fun clearUserStopped(nowMs: Long = System.currentTimeMillis()) {
        userStopped = false
        if (phase == Phase.USER_STOPPED) {
            phase = Phase.STOPPED
            lastTransitionAtMs = nowMs
            HandDiagnostics.recordState("stopped", nowMs)
        }
    }

    @Synchronized
    fun heartbeat(gen: Long, nowMs: Long = System.currentTimeMillis()): Boolean {
        if (gen != generation || phase != Phase.RUNNING) return false
        HandDiagnostics.recordHeartbeat(nowMs)
        return true
    }

    fun health(nowMs: Long = System.currentTimeMillis()): Health = when (phase) {
        Phase.USER_STOPPED -> Health.USER_STOPPED
        Phase.STOPPED -> Health.STOPPED
        Phase.STARTING -> Health.STARTING
        Phase.FAILED -> Health.FAILED
        Phase.RUNNING -> {
            val age = HandDiagnostics.heartbeatAgeMs(nowMs)
            if (age != null && age <= HEARTBEAT_STALE_MS) Health.HEALTHY else Health.STALE
        }
    }

    /** 仅供单测复位；生产路径不调用。 */
    @Synchronized
    fun resetForTest() {
        phase = Phase.STOPPED
        running = false
        userStopped = false
        generation = 0L
        startCount = 0L
        lastTransitionAtMs = 0L
        HandDiagnostics.resetForTest()
    }
}
