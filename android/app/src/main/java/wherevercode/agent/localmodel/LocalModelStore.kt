package wherevercode.agent.localmodel

import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.security.MessageDigest
import java.util.Properties

data class InstalledLocalModel(
    val id: String,
    val displayName: String,
    val fileName: String,
    val sizeBytes: Long,
    val architecture: String?,
    val sha256: String?,
    val downloadUrl: String,
)

/**
 * 本地模型存储：App 私有目录下的 models/（filesDir/models，
 * 不进沙箱、不放外部存储）。布局：
 * - `<id>.gguf` 已安装模型，`<id>.part` 半成品，`<id>.meta` 记录；
 * - `<id>.pending` 未下完的自定义规格（重启后可续）；
 * - `active.txt` 当前启用模型 id，`consents.txt` 已同意许可证的 id。
 */
class LocalModelStore(private val rootDir: File) {

    init {
        rootDir.mkdirs()
    }

    fun modelFile(id: String): File = File(rootDir, "$id.gguf")
    fun partFile(id: String): File = File(rootDir, "$id.part")
    private fun metaFile(id: String): File = File(rootDir, "$id.meta")
    private fun pendingFile(id: String): File = File(rootDir, "$id.pending")
    private fun activeFile(): File = File(rootDir, "active.txt")
    private fun consentsFile(): File = File(rootDir, "consents.txt")

    fun isInstalled(id: String): Boolean = modelFile(id).exists()

    fun partBytes(id: String): Long =
        partFile(id).takeIf { it.exists() }?.length() ?: 0L

    fun installed(id: String): InstalledLocalModel? {
        val file = modelFile(id)
        if (!file.exists()) return null
        val meta = loadProperties(metaFile(id))
        return InstalledLocalModel(
            id = id,
            displayName = meta.getProperty("displayName") ?: id,
            fileName = meta.getProperty("fileName") ?: file.name,
            sizeBytes = file.length(),
            architecture = meta.getProperty("architecture"),
            sha256 = meta.getProperty("sha256"),
            downloadUrl = meta.getProperty("downloadUrl") ?: "",
        )
    }

    fun listInstalled(): List<InstalledLocalModel> =
        (rootDir.listFiles { f -> f.name.endsWith(".gguf") } ?: emptyArray())
            .mapNotNull { installed(it.name.removeSuffix(".gguf")) }
            .sortedBy { it.displayName }

    // ---- 许可证同意 ----

    fun hasConsent(id: String): Boolean = consentIds().contains(id)

    fun recordConsent(id: String) {
        val ids = consentIds() + id
        consentsFile().writeText(ids.sorted().joinToString("\n") + "\n")
    }

    private fun consentIds(): Set<String> =
        consentsFile().takeIf { it.exists() }
            ?.readLines()?.map { it.trim() }?.filter { it.isNotEmpty() }?.toSet()
            ?: emptySet()

    // ---- 自定义规格的待续记录 ----

    fun savePending(spec: LocalModelSpec) {
        val props = Properties()
        props.setProperty("displayName", spec.displayName)
        props.setProperty("fileName", spec.fileName)
        props.setProperty("downloadUrl", spec.downloadUrl)
        spec.sha256?.let { props.setProperty("sha256", it) }
        pendingFile(spec.id).outputStream().use { props.store(it, "local model pending") }
    }

    fun pendingSpec(id: String): LocalModelSpec? {
        val file = pendingFile(id)
        if (!file.exists()) return null
        val props = loadProperties(file)
        val url = props.getProperty("downloadUrl") ?: return null
        val base = LocalModelCatalog.customSpec(url, props.getProperty("sha256")) ?: return null
        return base.copy(
            displayName = props.getProperty("displayName") ?: base.displayName,
            fileName = props.getProperty("fileName") ?: base.fileName,
        )
    }

    fun listPendingCustom(): List<LocalModelSpec> =
        (rootDir.listFiles { f -> f.name.endsWith(".pending") } ?: emptyArray())
            .mapNotNull { pendingSpec(it.name.removeSuffix(".pending")) }
            .filter { LocalModelCatalog.byId(it.id) == null && !isInstalled(it.id) }

    // ---- 校验与安装 ----

    /**
     * 下载完成后校验并安装：SHA-256（目录有期望值时必须一致）+
     * GGUF 头解析 + 架构兼容。任一失败删除半成品并抛带原因的
     * IOException——不把坏文件留成“已下完”状态反复续传。
     */
    fun verifyAndInstall(spec: LocalModelSpec, totalRamBytes: Long = 0L): InstalledLocalModel {
        val part = partFile(spec.id)
        if (!part.exists() || part.length() == 0L) {
            throw IOException("下载文件不存在或为空，无法安装")
        }
        if (totalRamBytes > 0) {
            val assessment = LocalModelMemory.assess(spec, totalRamBytes, part.length())
            if (assessment.verdict == MemoryVerdict.BLOCKED) {
                throw IOException(
                    assessment.reason + "（按实际文件大小复核，拒绝安装，文件保留可删除）",
                )
            }
        }
        val actualSha = sha256OfFile(part)
        val expectedSha = spec.sha256?.lowercase()
        if (expectedSha != null && actualSha != expectedSha) {
            part.delete()
            throw IOException(
                "SHA-256 校验失败：期望 $expectedSha，实际 $actualSha，" +
                    "文件可能损坏或被替换，已删除，请重新下载",
            )
        }
        val info = try {
            GgufHeader.parse(part)
        } catch (e: GgufParseException) {
            part.delete()
            throw IOException("GGUF 校验失败：${e.message}，已删除该文件")
        }
        val incompatible = GgufHeader.incompatibilityReason(info, spec.expectedArchitecture)
        if (incompatible != null) {
            part.delete()
            throw IOException("$incompatible，已删除该文件")
        }
        val target = modelFile(spec.id)
        if (target.exists()) target.delete()
        if (!part.renameTo(target)) {
            part.copyTo(target, overwrite = true)
            part.delete()
        }
        val meta = Properties()
        meta.setProperty("displayName", spec.displayName)
        meta.setProperty("fileName", spec.fileName)
        meta.setProperty("downloadUrl", spec.downloadUrl)
        meta.setProperty("architecture", info.architecture ?: "")
        meta.setProperty("sha256", actualSha)
        meta.setProperty("sizeBytes", target.length().toString())
        metaFile(spec.id).outputStream().use { meta.store(it, "local model") }
        pendingFile(spec.id).delete()
        return installed(spec.id)
            ?: throw IOException("安装后读取记录失败")
    }

    // ---- 启用 / 删除 ----

    fun activeId(): String? =
        activeFile().takeIf { it.exists() }?.readText()?.trim()?.takeIf { it.isNotEmpty() }

    /**
     * 启用（切换）模型：重新解析 GGUF 头并做架构兼容判定，
     * 不兼容拒绝启用并说明原因（不改当前启用状态）。
     */
    fun enable(
        id: String,
        expectedArchitecture: String? = null,
        totalRamBytes: Long = 0L,
    ): InstalledLocalModel {
        val model = installed(id) ?: throw IOException("模型未安装，不能启用")
        if (totalRamBytes > 0) {
            val spec = LocalModelCatalog.byId(id)
            val assessment = if (spec != null) {
                LocalModelMemory.assess(spec, totalRamBytes, model.sizeBytes)
            } else {
                LocalModelMemory.assessActualSize(model.sizeBytes, totalRamBytes)
            }
            if (assessment.verdict == MemoryVerdict.BLOCKED) {
                throw IOException(
                    assessment.reason + "（按实际文件大小复核，拒绝启用，文件保留可删除）",
                )
            }
        }
        val info = GgufHeader.parse(modelFile(id))
        val incompatible = GgufHeader.incompatibilityReason(info, expectedArchitecture)
        if (incompatible != null) throw IOException(incompatible)
        activeFile().writeText(id + "\n")
        return model
    }

    fun delete(id: String) {
        modelFile(id).delete()
        partFile(id).delete()
        metaFile(id).delete()
        pendingFile(id).delete()
        if (activeId() == id) activeFile().delete()
    }

    private fun loadProperties(file: File): Properties {
        val props = Properties()
        if (file.exists()) {
            try {
                file.inputStream().use { props.load(it) }
            } catch (_: Exception) {
            }
        }
        return props
    }

    companion object {
        fun sha256OfFile(file: File): String {
            val digest = MessageDigest.getInstance("SHA-256")
            FileInputStream(file).use { input ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    digest.update(buffer, 0, read)
                }
            }
            return digest.digest().joinToString("") { "%02x".format(it) }
        }
    }
}