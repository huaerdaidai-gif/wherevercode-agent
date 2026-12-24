package wherevercode.agent.localmodel

import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

enum class LocalModelPhase { IDLE, DOWNLOADING, PAUSED, VERIFYING, DONE, FAILED }

data class LocalModelDownloadState(
    val modelId: String,
    val phase: LocalModelPhase,
    val downloadedBytes: Long = 0L,
    val totalBytes: Long? = null,
    val message: String = "",
)

/**
 * 下载编排：单线程串行（一台手机同时只下一个大模型），
 * 暂停保留半成品，继续即断点续传。状态经 listener 回报 UI。
 * 拦截规则在入口执行：未同意许可证、内存 BLOCKED 都不启动。
 */
class LocalModelManager(
    val store: LocalModelStore,
    private val downloader: ResumableDownloader = ResumableDownloader(),
) {
    private val executor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "local-model-download").apply { isDaemon = true }
    }
    private val pauseRequested = AtomicBoolean(false)

    @Volatile
    var state: LocalModelDownloadState? = null
        private set

    @Volatile
    var listener: ((LocalModelDownloadState) -> Unit)? = null

    val isBusy: Boolean
        get() = state?.phase == LocalModelPhase.DOWNLOADING ||
            state?.phase == LocalModelPhase.VERIFYING

    private fun emit(next: LocalModelDownloadState) {
        state = next
        listener?.invoke(next)
    }

    /**
     * 启动/继续下载。返回 null = 已启动；非 null = 拦截原因（不启动）。
     */
    fun start(spec: LocalModelSpec, totalRamBytes: Long): String? {
        if (!store.hasConsent(spec.id)) {
            return "尚未同意 ${spec.licenseName}，同意后才能下载"
        }
        val assessment = LocalModelMemory.assess(spec, totalRamBytes)
        if (assessment.verdict == MemoryVerdict.BLOCKED) return assessment.reason
        if (isBusy) {
            return if (state?.modelId == spec.id) "该模型正在下载中"
            else "已有模型在下载，请先暂停或等它下完"
        }
        if (store.isInstalled(spec.id)) return "该模型已安装"
        store.savePending(spec)
        pauseRequested.set(false)
        emit(
            LocalModelDownloadState(
                modelId = spec.id,
                phase = LocalModelPhase.DOWNLOADING,
                downloadedBytes = store.partBytes(spec.id),
                totalBytes = spec.approxSizeBytes.takeIf { it > 0 },
                message = "开始下载",
            ),
        )
        executor.execute {
            var lastEmitAt = 0L
            try {
                val result = downloader.download(
                    url = spec.downloadUrl,
                    partFile = store.partFile(spec.id),
                    expectedSizeBytes = spec.exactSizeBytes ?: 0L,
                    shouldPause = { pauseRequested.get() },
                    onProgress = { downloaded, total ->
                        if (total != null && total > 0) {
                            val actual = LocalModelMemory.assess(spec, totalRamBytes, total)
                            if (actual.verdict == MemoryVerdict.BLOCKED) {
                                throw java.io.IOException(
                                    actual.reason + "（实际大小复核，半成品保留可删除）",
                                )
                            }
                        }
                        val now = System.currentTimeMillis()
                        if (now - lastEmitAt >= 400 || downloaded == total) {
                            lastEmitAt = now
                            emit(
                                LocalModelDownloadState(
                                    modelId = spec.id,
                                    phase = LocalModelPhase.DOWNLOADING,
                                    downloadedBytes = downloaded,
                                    totalBytes = total,
                                ),
                            )
                        }
                    },
                )
                if (result.outcome == DownloadOutcome.PAUSED) {
                    emit(
                        LocalModelDownloadState(
                            modelId = spec.id,
                            phase = LocalModelPhase.PAUSED,
                            downloadedBytes = result.downloadedBytes,
                            totalBytes = result.totalBytes,
                            message = "已暂停，半成品保留，可继续下载",
                        ),
                    )
                    return@execute
                }
                emit(
                    LocalModelDownloadState(
                        modelId = spec.id,
                        phase = LocalModelPhase.VERIFYING,
                        downloadedBytes = result.downloadedBytes,
                        totalBytes = result.totalBytes,
                        message = "下载完成，正在校验 SHA-256 与 GGUF 架构",
                    ),
                )
                val installed = store.verifyAndInstall(spec, totalRamBytes)
                emit(
                    LocalModelDownloadState(
                        modelId = spec.id,
                        phase = LocalModelPhase.DONE,
                        downloadedBytes = installed.sizeBytes,
                        totalBytes = installed.sizeBytes,
                        message = "已安装（架构 ${installed.architecture}），可点启用",
                    ),
                )
            } catch (e: Exception) {
                emit(
                    LocalModelDownloadState(
                        modelId = spec.id,
                        phase = LocalModelPhase.FAILED,
                        downloadedBytes = store.partBytes(spec.id),
                        totalBytes = spec.approxSizeBytes.takeIf { it > 0 },
                        message = e.message ?: "下载失败，半成品保留，可继续下载",
                    ),
                )
            }
        }
        return null
    }

    fun pause(modelId: String) {
        if (state?.modelId == modelId && state?.phase == LocalModelPhase.DOWNLOADING) {
            pauseRequested.set(true)
        }
    }

    companion object {
        /** App 私有 models 目录（filesDir/models，不进沙箱）。 */
        fun modelsDir(filesDir: File): File = File(filesDir, "models")
    }
}