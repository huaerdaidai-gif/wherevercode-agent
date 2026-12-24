// WhereverCode Agent — Android
//
// 本地模型席 B：状态发布 + 沙箱内部判断接口。
//
// 沙箱（Hand/ACP 子进程的宿主侧 Kotlin 代码）只经
// LocalModelJudgeApi.judge / judgeJson 调用判断，入参只有
// 「活状态 + 规则」文本，出参只有结构化 JSON 结论；
// 模型文件路径、权重与运行时句柄不外露，沙箱不碰模型文件。
// 判断期间持临时 partial WakeLock（判完即释放，带超时兜底），
// 熄屏也能判完这一次；服务没开/模型没加载直接等待不持锁。

package wherevercode.agent.core.localmodel

import android.content.Context
import android.os.PowerManager
import wherevercode.agent.LocalModelService

object LocalModelState {
    @Volatile var serviceRunning: Boolean = false
    @Volatile var modelName: String? = null

    /** ok / dir_missing / no_model / ambiguous / marker_invalid / gguf_header_invalid */
    @Volatile var modelReason: String = "no_model"
    @Volatile var runtimeState: LlamaRuntimeState = LlamaRuntimeState.IDLE
    @Volatile var runtimeError: String? = null
    @Volatile var lastDecisionJson: String? = null
    @Volatile var lastJudgeAtMs: Long = 0L

    fun resetRuntime() {
        modelName = null
        runtimeState = LlamaRuntimeState.IDLE
        runtimeError = null
    }

    /** 保活状态如实显示：每一行都是实读/实测状态，不写愿望。 */
    fun statusLines(context: Context): List<String> {
        val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
        val batteryExempt = pm?.isIgnoringBatteryOptimizations(
            context.packageName,
        )
        return listOf(
            "开关：" + if (LocalModelService.isEnabled(context)) "开" else "关",
            "前台服务：" + if (serviceRunning) "运行中" else "未运行",
            "启用模型：" + (modelName ?: "无（$modelReason）"),
            "llama.cpp 运行时：" + runtimeState.name +
                (runtimeError?.let { "（$it）" } ?: ""),
            "电池优化豁免：" + when (batteryExempt) {
                true -> "已豁免"
                false -> "未豁免（熄屏可能被系统冻结）"
                null -> "读不到"
            },
            "自启动：需在系统/厂商设置里手动允许（见下方引导按钮）",
            "最近判断：" + (lastDecisionJson ?: "无"),
            "真机熄屏保活/模型加载：NOT_RUN（未真机验证）",
        )
    }
}

object LocalModelJudgeApi {

    /** 服务持有并注入；服务销毁时置空。外部不可见。 */
    @Volatile
    internal var runtime: NativeLlamaRuntime? = null

    private val guarded = GuardedJudge(
        generate = { prompt ->
            runtime?.takeIf { it.state == LlamaRuntimeState.LOADED }
                ?.generate(prompt)
        },
    )

    /**
     * 统一判断接口（同步阻塞，勿在主线程调用）。
     * 服务未开、模型未加载、超时、输出不合格、防刷屏命中，
     * 一律返回 action=等待、should_send=false，reason 说明原因。
     */
    fun judge(context: Context, taskState: String, rules: String): JudgeDecision {
        if (!LocalModelService.isEnabled(context) ||
            !LocalModelState.serviceRunning
        ) {
            return record(JudgeDecision.wait("service_off"))
        }
        val rt = runtime
        if (rt == null || rt.state != LlamaRuntimeState.LOADED) {
            return record(
                JudgeDecision.wait(
                    "runtime_" + (rt?.state?.name?.lowercase() ?: "absent"),
                ),
            )
        }
        val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
        val wakeLock = pm?.newWakeLock(
            PowerManager.PARTIAL_WAKE_LOCK, "wherevercode:local-model-judge",
        )?.apply { setReferenceCounted(false) }
        return try {
            // 临时唤醒锁只罩住这一次判断，超时自动释放防泄漏。
            wakeLock?.acquire(WAKE_LOCK_TIMEOUT_MS)
            record(guarded.judge(taskState, rules))
        } finally {
            runCatching { wakeLock?.takeIf { it.isHeld }?.release() }
        }
    }

    fun judgeJson(context: Context, taskState: String, rules: String): String =
        judge(context, taskState, rules).toJson()

    private fun record(decision: JudgeDecision): JudgeDecision {
        LocalModelState.lastDecisionJson = decision.toJson()
        LocalModelState.lastJudgeAtMs = System.currentTimeMillis()
        return decision
    }

    private const val WAKE_LOCK_TIMEOUT_MS: Long =
        GuardedJudge.DEFAULT_TIMEOUT_MS + 5_000L
}
