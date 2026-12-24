// WhereverCode Agent — Android
//
// 本地模型席 B：App models 目录的启用模型解析 + GGUF 头校验（纯逻辑）。
//
// 目录约定（与下载器席 A 的接口，见同目录 README.md）：
//   <filesDir>/models/*.gguf          模型权重文件
//   <filesDir>/models/enabled.txt     可选，第一行是启用模型的纯文件名
// 无 enabled.txt 时：恰好一个 .gguf 才启用；0 个=无模型，
// 多个=ambiguous 不猜（判断一律等待），避免下错/下半截被误用。
// enabled.txt 只认纯文件名（拒绝路径分隔与 ..），不许指到目录外。

package wherevercode.agent.core.localmodel

import java.io.File
import java.io.RandomAccessFile

data class ModelResolution(
    val file: File?,
    /** ok / dir_missing / no_model / ambiguous / marker_invalid */
    val reason: String,
)

object LocalModelStore {
    const val MODELS_DIR_NAME: String = "models"
    const val ENABLED_MARKER_NAME: String = "enabled.txt"

    fun resolveEnabledModel(modelsDir: File): ModelResolution {
        if (!modelsDir.isDirectory) return ModelResolution(null, "dir_missing")
        val marker = File(modelsDir, ENABLED_MARKER_NAME)
        if (marker.isFile) {
            val name = runCatching {
                marker.readLines().firstOrNull { it.isNotBlank() }?.trim()
            }.getOrNull()
            if (name.isNullOrBlank() ||
                '/' in name || '\\' in name || name == ".." ||
                !name.endsWith(".gguf", ignoreCase = true)
            ) {
                return ModelResolution(null, "marker_invalid")
            }
            val file = File(modelsDir, name)
            return if (file.isFile && file.length() > 0L) {
                ModelResolution(file, "ok")
            } else {
                ModelResolution(null, "marker_invalid")
            }
        }
        val candidates = modelsDir.listFiles()
            ?.filter {
                it.isFile && it.length() > 0L &&
                    it.name.endsWith(".gguf", ignoreCase = true)
            }
            ?.sortedBy { it.name }
            .orEmpty()
        return when (candidates.size) {
            0 -> ModelResolution(null, "no_model")
            1 -> ModelResolution(candidates[0], "ok")
            else -> ModelResolution(null, "ambiguous")
        }
    }
}

data class GgufHeader(
    val version: Int,
    val tensorCount: Long,
    val metadataKvCount: Long,
) {
    companion object {
        private const val HEADER_BYTES: Long = 24L
        private const val MAX_COUNT: Long = 1_000_000L

        /**
         * 只读 GGUF 头（magic + version + 两个计数），不读权重。
         * 半截下载/错文件在这里被挡下，不进 llama.cpp 加载。
         */
        fun parse(file: File): GgufHeader? {
            if (!file.isFile || file.length() < HEADER_BYTES) return null
            return runCatching {
                RandomAccessFile(file, "r").use { raf ->
                    val magic = ByteArray(4)
                    raf.readFully(magic)
                    if (!magic.contentEquals(byteArrayOf(
                            'G'.code.toByte(), 'G'.code.toByte(),
                            'U'.code.toByte(), 'F'.code.toByte(),
                        ))
                    ) {
                        return null
                    }
                    val version = readIntLe(raf)
                    val tensorCount = readLongLe(raf)
                    val kvCount = readLongLe(raf)
                    if (version !in 1..3 ||
                        tensorCount !in 0..MAX_COUNT ||
                        kvCount !in 0..MAX_COUNT
                    ) {
                        return null
                    }
                    GgufHeader(version, tensorCount, kvCount)
                }
            }.getOrNull()
        }

        private fun readIntLe(raf: RandomAccessFile): Int {
            var v = 0
            for (i in 0 until 4) v = v or (raf.read() shl (8 * i))
            return v
        }

        private fun readLongLe(raf: RandomAccessFile): Long {
            var v = 0L
            for (i in 0 until 8) v = v or (raf.read().toLong() shl (8 * i))
            return v
        }
    }
}
