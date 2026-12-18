package wherevercode.agent.core.hand

import java.io.File
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.flowOn
import wherevercode.agent.core.agent.AgentRecord
import wherevercode.agent.core.mcp.AcpModelOption
import wherevercode.agent.core.mcp.HandEvent

/**
 * 本机 ACP 单聊口（OpenCode 沙盒）：与远端 Hand 里同一套 ACP 通道
 * （[AcpSession]），只是不经网络。单聊直连不建任务、不进 queued；
 * 失败以 [HandEvent.Blocked] 带完整原因收尾，不截断、不假装成功。
 */
interface LocalAcpChatPort {
    fun run(
        agent: AgentRecord,
        taskId: String,
        text: String,
        timeoutSeconds: Long = 300,
        modelId: String? = null,
    ): Flow<HandEvent>

    /** 掐断在途本机 ACP 进程（停止/切会话用）。 */
    fun abortRun(taskId: String) {}
}

/**
 * 生产实现：wrapper 就绪（p3-status available）才调；未就绪、未配
 * 服务商都如实报错并指明下一步。env 由调用方注入（模型页当前
 * 服务商，与 NativeHandServer 同一注入路径，Key 只进子进程 env）。
 */
class SandboxLocalAcpChatPort(
    private val stateDirProvider: () -> File,
    private val envProvider: () -> Map<String, String>,
) : LocalAcpChatPort {

    private val sessions = ConcurrentHashMap<String, AcpSession>()

    override fun abortRun(taskId: String) {
        sessions[taskId]?.destroy()
    }

    override fun run(
        agent: AgentRecord,
        taskId: String,
        text: String,
        timeoutSeconds: Long,
        modelId: String?,
    ): Flow<HandEvent> = callbackFlow {
        val stateDir = stateDirProvider()
        val wrapper = P3Native.wrapperIfReady(stateDir)
        if (wrapper == null) {
            trySend(
                HandEvent.Blocked(
                    "${agent.displayName} 本机沙盒未就绪：请先开启「本机当主机」等它下载/校验完成，" +
                        "或在设备页导入 opencode 安装包，再重新发送。本次消息未发出。",
                    "opencode_not_ready",
                ),
            )
            close()
            return@callbackFlow
        }
        val env = P3Native.sandboxEnv(System.getenv(), stateDir)
        try {
            env.putAll(envProvider())
        } catch (_: Exception) {
            // env 注入失败按未配置服务商如实报错（下方判定）。
        }
        // Hand-written opencode.json provider config must not be
        // bypassed by injected OPENCODE_CONFIG_CONTENT.
        P3Native.preferManualProviderConfig(stateDir, env)
        val preflight = P3Native.preflightLoopbackProviderOutcome(env)
        if (preflight.status == P3Native.PreflightStatus.FAILED) {
            trySend(HandEvent.Blocked(
                preflight.message.orEmpty(), "provider_preflight_failed"))
            close()
            return@callbackFlow
        }
        if (preflight.status == P3Native.PreflightStatus.UNVERIFIED) {
            // Compatibility pass-through, explicitly not verified.
            trySend(HandEvent.Progress(
                0L, preflight.message.orEmpty(), kind = "status"))
        }
        if (!P3Native.providerConfigured(stateDir, env)) {
            trySend(
                HandEvent.Blocked(
                    "opencode 未配置模型服务商：沙盒配置为空且 App 模型页" +
                        "没有可注入的服务商（地址+模型+Key）。请先在模型页" +
                        "添加并设为当前模型，再重新发送。",
                    "provider_not_configured",
                ),
            )
            close()
            return@callbackFlow
        }
        // Process cwd, authorized folder and session/new cwd are the
        // same small work; the state dir holds the p3 binary,
        // xdg and tmp trees and must not be scanned as the project.
        val work = try {
            P3Native.workDir(stateDir)
        } catch (e: Exception) {
            trySend(HandEvent.Blocked(
                e.message ?: "opencode work create failed",
                "opencode_work_failed"))
            close()
            return@callbackFlow
        }
        val session = AcpSession(listOf(wrapper.path, "acp"), env, work, work)
        sessions[taskId] = session
        val worker = Thread {
            val seq = java.util.concurrent.atomic.AtomicLong(1L)
            val startedAtMs = System.currentTimeMillis()
            val done = java.util.concurrent.atomic.AtomicBoolean(false)
            val heartbeat = Thread {
                while (!done.get()) {
                    try {
                        Thread.sleep(15_000)
                        if (!done.get()) {
                            val elapsed =
                                (System.currentTimeMillis() - startedAtMs) / 1000
                            trySend(HandEvent.Progress(
                                seq.getAndIncrement(), "OpenCode 仍在执行（已 ${elapsed} 秒）",
                                kind = "status"))
                        }
                    } catch (_: InterruptedException) { break }
                }
            }.apply { isDaemon = true; name = "local-acp-heartbeat"; start() }
            try {
                val startedAt = System.currentTimeMillis()
                fun remaining(): Long {
                    val left = timeoutSeconds - 5 -
                        (System.currentTimeMillis() - startedAt) / 1000
                    if (left <= 0) {
                        throw P3Native.P3Error(
                            "Agent 执行超时（${timeoutSeconds} 秒）" +
                                "\nstderr: ${session.stderrText()}",
                        )
                    }
                    return left
                }
                session.initialize(minOf(30L, remaining()))
                val sessionResult = session.sessionNewResult(work, minOf(30L, remaining()))
                val sessionId = sessionResult.optString("sessionId")
                val (models, currentModel) = AcpSessionModels.parse(sessionResult)
                var effectiveModel = currentModel
                if (!modelId.isNullOrBlank() && modelId != currentModel) {
                    session.sessionSetModel(sessionId, modelId, minOf(15L, remaining()))
                    effectiveModel = modelId
                }
                val result = session.sessionPrompt(sessionId, text, remaining()) { kind, chunk ->
                    trySend(HandEvent.Progress(seq.getAndIncrement(), chunk, kind = kind))
                }
                trySend(
                    HandEvent.Result(
                        seq = seq.getAndIncrement(),
                        output = result.optString("output"),
                        thought = result.optString("thought"),
                        acpModels = models.map { AcpModelOption(it.first, it.second) },
                        acpCurrentModel = effectiveModel,
                    ),
                )
            } catch (e: Exception) {
                trySend(
                    HandEvent.Blocked(
                        e.message ?: "本机 ACP 调用失败（未知错误）",
                        "local_acp_failed",
                    ),
                )
            } finally {
                done.set(true)
                heartbeat.interrupt()
                sessions.remove(taskId)
                try {
                    session.close()
                } catch (_: Exception) {
                }
                close()
            }
        }.apply { isDaemon = true; name = "local-acp-dm"; start() }
        awaitClose {
            // 收集方取消（停止/切会话）：杀进程，worker 随之收尾。
            session.destroy()
            worker.interrupt()
        }
    }.flowOn(Dispatchers.IO)
}
