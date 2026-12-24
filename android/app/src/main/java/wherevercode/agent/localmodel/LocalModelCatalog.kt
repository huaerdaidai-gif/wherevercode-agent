package wherevercode.agent.localmodel

import java.net.URI
import java.security.MessageDigest

/**
 * 本地小模型席位 A（模型下载器）：推荐目录与内存适配判定。
 *
 * 目录条目只指向官方发布仓的 Q4_K_M GGUF。exactSizeBytes 与
 * sha256 均从官方仓 LFS 元数据取得并钉住；approxSizeBytes 只作
 * 展示/进度估算，exact 校验只用 exactSizeBytes。
 */
data class LocalModelSpec(
    val id: String,
    val displayName: String,
    val fileName: String,
    val downloadUrl: String,
    /** 目录标注大小（字节）；自定义来源未知时为 0。 */
    val approxSizeBytes: Long,
    /** 可核实的精确字节数；null = 未知（自定义），不得拿约数冒充。 */
    val exactSizeBytes: Long? = null,
    /** 期望 SHA-256（小写十六进制）；null = 无可核实值，下完实算记录。 */
    val sha256: String?,
    val licenseName: String,
    /** 展示给用户的许可证要点文本（摘要，完整文本见 licenseUrl）。 */
    val licenseText: String,
    val licenseUrl: String,
    /** 期望的 GGUF general.architecture；自定义来源为 null。 */
    val expectedArchitecture: String?,
    val paramsLabel: String,
    val quantLabel: String,
    val sourceLabel: String,
    /** 低于此设备总内存直接拦截（明显跑不动）。 */
    val minDeviceRamBytes: Long,
) {
    /** 运行时内存粗估：权重常驻 + KV/运行时余量。 */
    fun estimatedRuntimeRamBytes(actualSizeBytes: Long? = null): Long {
        val weights = actualSizeBytes?.takeIf { it > 0 }
            ?: exactSizeBytes?.takeIf { it > 0 }
            ?: approxSizeBytes.takeIf { it > 0 }
            ?: DEFAULT_CUSTOM_SIZE_BYTES
        return (weights * 1.35).toLong() + RUNTIME_OVERHEAD_BYTES
    }

    companion object {
        const val RUNTIME_OVERHEAD_BYTES: Long = 512L * 1024 * 1024
        const val DEFAULT_CUSTOM_SIZE_BYTES: Long = 1024L * 1024 * 1024
    }
}

object LocalModelCatalog {
    private const val GB: Long = 1024L * 1024 * 1024

    private const val APACHE_TEXT =
        "Apache License 2.0 要点：允许使用、复制、修改与分发（含商业用途）；" +
            "分发时须保留许可证与版权声明、标注修改；不提供任何担保，" +
            "作者不对使用后果负责；不授予商标权。完整文本见许可证链接，" +
            "以下载源页面公布的版本为准。"

    private const val LFM_TEXT =
        "LFM Open License v1.0 要点：允许使用、复制、修改与分发；" +
            "年营收达到许可证所定门槛（1000 万美元）以上的商业使用需另行取得授权；" +
            "分发时须保留许可证与版权声明；不提供任何担保。完整文本见许可证链接，" +
            "以下载源页面公布的版本为准，商用前请自行核对门槛条款。"

    val models: List<LocalModelSpec> = listOf(
        LocalModelSpec(
            id = "minicpm5-1b-q4km",
            displayName = "MiniCPM5-1B",
            fileName = "MiniCPM5-1B-Q4_K_M.gguf",
            downloadUrl =
                "https://huggingface.co/openbmb/MiniCPM5-1B-GGUF/resolve/main/MiniCPM5-1B-Q4_K_M.gguf",
            approxSizeBytes = 688_065_920L,
            exactSizeBytes = 688_065_920L,
            sha256 = "81b64d05a23b17b34c475f42b3e72fbde62d4b92cc34541f7a8031d0752deafa",
            licenseName = "Apache-2.0",
            licenseText = APACHE_TEXT,
            licenseUrl = "https://huggingface.co/openbmb/MiniCPM5-1B-GGUF",
            expectedArchitecture = "llama",
            paramsLabel = "1.08B 参数",
            quantLabel = "Q4_K_M",
            sourceLabel = "OpenBMB 官方仓 openbmb/MiniCPM5-1B-GGUF",
            minDeviceRamBytes = 4 * GB,
        ),
        LocalModelSpec(
            id = "lfm3-1.7b-q4km",
            displayName = "LFM3-1.7B",
            fileName = "LFM3-1.7B-Q4_K_M.gguf",
            downloadUrl =
                "https://huggingface.co/LiquidAI/LFM3-1.7B-GGUF/resolve/main/LFM3-1.7B-Q4_K_M.gguf",
            approxSizeBytes = 1_099_627_808L,
            exactSizeBytes = 1_099_627_808L,
            sha256 = "3793e1e6e2266919d6e015287221b41100175a98eddaba92e111aed3b05c93c4",
            licenseName = "LFM Open License v1.0",
            licenseText = LFM_TEXT,
            licenseUrl = "https://huggingface.co/LiquidAI/LFM3-1.7B-GGUF",
            expectedArchitecture = "lfm3",
            paramsLabel = "1.73B 参数",
            quantLabel = "Q4_K_M",
            sourceLabel = "Liquid AI 官方仓 LiquidAI/LFM3-1.7B-GGUF",
            minDeviceRamBytes = 6 * GB,
        ),
        LocalModelSpec(
            id = "minicpm5-2b-q4km",
            displayName = "MiniCPM5-2B",
            fileName = "MiniCPM5-2B-Q4_K_M.gguf",
            downloadUrl =
                "https://huggingface.co/openbmb/MiniCPM5-2B-GGUF/resolve/main/MiniCPM5-2B-Q4_K_M.gguf",
            approxSizeBytes = 1_561_318_368L,
            exactSizeBytes = 1_561_318_368L,
            sha256 = "ec2d5801640099e97d8d7e8003ad4d81f336e757811f03a26173dddf386602fd",
            licenseName = "Apache-2.0",
            licenseText = APACHE_TEXT,
            licenseUrl = "https://huggingface.co/openbmb/MiniCPM5-2B-GGUF",
            expectedArchitecture = "llama",
            paramsLabel = "2.52B 参数",
            quantLabel = "Q4_K_M",
            sourceLabel = "OpenBMB 官方仓 openbmb/MiniCPM5-2B-GGUF",
            minDeviceRamBytes = 8 * GB,
        ),
    )

    fun byId(id: String): LocalModelSpec? = models.firstOrNull { it.id == id }

    /**
     * 自定义 GGUF 地址校验：只收 https、路径以 .gguf 结尾。
     * 文件名取路径末段并清洗，拒绝路径穿越与空名。
     * 返回 null 表示不合法，原因见 [customSpecError]。
     */
    fun customSpec(url: String, expectedSha256: String? = null): LocalModelSpec? {
        if (customSpecError(url, expectedSha256) != null) return null
        val normalizedUrl = normalizeUrl(url)
        val uri = URI(normalizedUrl)
        val rawName = uri.path.substringAfterLast('/')
        val fileName = sanitizeFileName(rawName)
        val sha = expectedSha256?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
        val id = "custom-" + sha256Hex(normalizedUrl.toByteArray(Charsets.UTF_8)).take(12)
        return LocalModelSpec(
            id = id,
            displayName = fileName.removeSuffix(".gguf"),
            fileName = fileName,
            downloadUrl = normalizedUrl,
            approxSizeBytes = 0L,
            sha256 = sha,
            licenseName = "自定义来源（许可证由用户确认）",
            licenseText = "该模型来自用户填写的自定义地址，本应用未核实其许可证。" +
                "下载即表示你已确认有权下载并使用该文件，并自行承担许可证义务。",
            licenseUrl = normalizedUrl,
            expectedArchitecture = null,
            paramsLabel = "自定义",
            quantLabel = "GGUF",
            sourceLabel = uri.host ?: "自定义地址",
            minDeviceRamBytes = 4 * GB,
        )
    }

    /** 用户粘贴的地址常含空格（如文件名带空格）：规范化为 %20 后再解析与存储。 */
    private fun normalizeUrl(url: String): String = url.trim().replace(" ", "%20")

    fun customSpecError(url: String, expectedSha256: String? = null): String? {
        val trimmed = normalizeUrl(url)
        if (trimmed.isEmpty()) return "请填写 GGUF 下载地址"
        val uri = try {
            URI(trimmed)
        } catch (_: Exception) {
            return "地址格式不正确"
        }
        if (!uri.scheme.equals("https", ignoreCase = true)) {
            return "只接受 https 地址（明文 http 有被篡改风险）"
        }
        if (uri.host.isNullOrBlank()) return "地址缺少主机名"
        val name = uri.path?.substringAfterLast('/') ?: ""
        if (!name.lowercase().endsWith(".gguf")) return "地址须指向 .gguf 文件"
        if (sanitizeFileName(name).length <= ".gguf".length) return "文件名不合法"
        val sha = expectedSha256?.trim().orEmpty()
        if (sha.isNotEmpty() && !sha.matches(Regex("[0-9a-fA-F]{64}"))) {
            return "SHA-256 须为 64 位十六进制（可留空）"
        }
        return null
    }

    fun sanitizeFileName(raw: String): String {
        val cleaned = raw.replace(Regex("[^A-Za-z0-9._-]"), "_")
            .trimStart('.')
        return cleaned.ifEmpty { "model.gguf" }
    }

    fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { "%02x".format(it) }
}

enum class MemoryVerdict { OK, TIGHT, BLOCKED }

data class MemoryAssessment(
    val verdict: MemoryVerdict,
    val reason: String,
)

/** 按设备总内存判定单个模型能不能跑；BLOCKED 时 UI 拦截下载/启用。 */
object LocalModelMemory {
    fun assess(
        spec: LocalModelSpec,
        totalRamBytes: Long,
        actualSizeBytes: Long? = null,
    ): MemoryAssessment {
        if (totalRamBytes <= 0) {
            return MemoryAssessment(MemoryVerdict.TIGHT, "读不到设备内存，下载前请自行确认空间与内存")
        }
        if (totalRamBytes < spec.minDeviceRamBytes) {
            return MemoryAssessment(
                MemoryVerdict.BLOCKED,
                "设备内存 ${formatBytes(totalRamBytes)} 低于该模型最低要求 " +
                    "${formatBytes(spec.minDeviceRamBytes)}，明显跑不动，已拦截",
            )
        }
        val need = spec.estimatedRuntimeRamBytes(actualSizeBytes)
        if (need > totalRamBytes * 3 / 4) {
            return MemoryAssessment(
                MemoryVerdict.BLOCKED,
                "预计运行时占用约 ${formatBytes(need)}，超过设备内存 " +
                    "${formatBytes(totalRamBytes)} 的四分之三，已拦截",
            )
        }
        if (need > totalRamBytes / 2) {
            return MemoryAssessment(
                MemoryVerdict.TIGHT,
                "预计运行时占用约 ${formatBytes(need)}，设备内存 ${formatBytes(totalRamBytes)}，" +
                    "能跑但余量不大，长上下文可能被系统回收",
            )
        }
        return MemoryAssessment(
            MemoryVerdict.OK,
            "预计运行时占用约 ${formatBytes(need)}，设备内存 ${formatBytes(totalRamBytes)}，余量充足",
        )
    }

    /** 按实际文件大小复核（自定义模型下载中/下完/启用时）。 */
    fun assessActualSize(
        actualSizeBytes: Long,
        totalRamBytes: Long,
        minDeviceRamBytes: Long = 0L,
    ): MemoryAssessment {
        val probe = LocalModelCatalog.models.first().copy(
            approxSizeBytes = actualSizeBytes,
            exactSizeBytes = actualSizeBytes,
            minDeviceRamBytes = minDeviceRamBytes,
        )
        return assess(probe, totalRamBytes, actualSizeBytes)
    }

    /**
     * 推荐：内存判定不为 BLOCKED 的目录模型里取最大的一档；
     * 全部被拦时返回最小的一档（UI 仍显示拦截原因，不误导下载）。
     */
    fun recommend(totalRamBytes: Long): LocalModelSpec {
        val usable = LocalModelCatalog.models
            .filter { assess(it, totalRamBytes).verdict != MemoryVerdict.BLOCKED }
        return usable.maxByOrNull { it.approxSizeBytes }
            ?: LocalModelCatalog.models.minByOrNull { it.approxSizeBytes }
            ?: LocalModelCatalog.models.first()
    }

    fun formatBytes(bytes: Long): String = when {
        bytes <= 0 -> "未知大小"
        bytes < 1024L * 1024 -> "${bytes / 1024} KB"
        bytes < 1024L * 1024 * 1024 ->
            String.format("%.0f MB", bytes / (1024.0 * 1024))
        else -> String.format("%.2f GB", bytes / (1024.0 * 1024 * 1024))
    }
}