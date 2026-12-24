package wherevercode.agent.localmodel

import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.io.InputStream

class GgufParseException(message: String) : IOException(message)

data class GgufInfo(
    val version: Int,
    val tensorCount: Long,
    val metadataCount: Long,
    val architecture: String?,
    val name: String?,
    val contextLength: Long?,
    val blockCount: Long?,
)

/**
 * GGUF 头解析（只读元数据区，不加载张量）：校验魔数/版本，
 * 流式跳过元数据值（词表数组可达十余万条，绝不整表入内存），
 * 取 general.architecture 等启用判定所需字段。
 *
 * 格式：magic "GGUF" + version u32 + tensor_count u64 + kv_count u64，
 * 其后 kv_count 条 {key: string, value_type: u32, value}，全小端。
 * string = u64 长度 + UTF-8 字节。
 */
object GgufHeader {
    /** 本地运行时计划支持的架构（席位 B 推理接入时以此为准扩充）。 */
    val SUPPORTED_ARCHITECTURES: Set<String> = setOf(
        "llama", "lfm2", "lfm2moe", "lfm3",
        "qwen2", "qwen3", "gemma2", "gemma3", "phi3",
    )

    private const val MAX_METADATA_COUNT = 10_000L
    private const val MAX_KEY_BYTES = 1_024L
    private const val MAX_STRING_BYTES = 64L * 1024 * 1024
    private const val MAX_ARRAY_COUNT = 10_000_000L

    fun parse(file: File): GgufInfo = FileInputStream(file).use { parse(it) }

    fun parse(input: InputStream): GgufInfo {
        val reader = Reader(input)
        val magic = reader.readBytes(4)
        if (magic.decodeToString() != "GGUF") {
            throw GgufParseException("不是 GGUF 文件（魔数不符），拒绝启用")
        }
        val version = reader.readU32()
        if (version < 2 || version > 3) {
            throw GgufParseException("不支持的 GGUF 版本 v$version（只支持 v2/v3），拒绝启用")
        }
        val tensorCount = reader.readU64()
        val metadataCount = reader.readU64()
        if (metadataCount < 0 || metadataCount > MAX_METADATA_COUNT) {
            throw GgufParseException("GGUF 元数据条数异常（$metadataCount），文件可能已损坏")
        }
        var architecture: String? = null
        var name: String? = null
        var contextLength: Long? = null
        var blockCount: Long? = null
        repeat(metadataCount.toInt()) {
            val key = reader.readString(MAX_KEY_BYTES)
            val type = reader.readU32()
            when {
                key == "general.architecture" && type == TYPE_STRING ->
                    architecture = reader.readString(MAX_STRING_BYTES)
                key == "general.name" && type == TYPE_STRING ->
                    name = reader.readString(MAX_STRING_BYTES)
                key.endsWith(".context_length") ->
                    contextLength = reader.readUnsignedValue(type) ?: contextLength
                key.endsWith(".block_count") ->
                    blockCount = reader.readUnsignedValue(type) ?: blockCount
                else -> reader.skipValue(type)
            }
        }
        return GgufInfo(
            version = version.toInt(),
            tensorCount = tensorCount,
            metadataCount = metadataCount,
            architecture = architecture,
            name = name,
            contextLength = contextLength,
            blockCount = blockCount,
        )
    }

    /**
     * 架构兼容判定：返回 null = 兼容；非 null = 拒绝启用的原因。
     * 目录模型还须与期望架构一致（防下错文件/被替换）。
     */
    fun incompatibilityReason(info: GgufInfo, expectedArchitecture: String?): String? {
        val arch = info.architecture?.trim()?.lowercase()
        if (arch.isNullOrEmpty()) {
            return "GGUF 元数据缺少 general.architecture，无法确认兼容性，拒绝启用"
        }
        if (expectedArchitecture != null && arch != expectedArchitecture.lowercase()) {
            return "架构不符：文件为 $arch，目录期望 $expectedArchitecture，" +
                "可能下错或文件被替换，拒绝启用"
        }
        if (arch !in SUPPORTED_ARCHITECTURES) {
            return "架构 $arch 不在本地运行时支持列表" +
                "（${SUPPORTED_ARCHITECTURES.sorted().joinToString("/")}），拒绝启用"
        }
        return null
    }

    // GGUF 元数据类型编号。
    private const val TYPE_UINT8 = 0L
    private const val TYPE_INT8 = 1L
    private const val TYPE_UINT16 = 2L
    private const val TYPE_INT16 = 3L
    private const val TYPE_UINT32 = 4L
    private const val TYPE_INT32 = 5L
    private const val TYPE_FLOAT32 = 6L
    private const val TYPE_BOOL = 7L
    private const val TYPE_STRING = 8L
    private const val TYPE_ARRAY = 9L
    private const val TYPE_UINT64 = 10L
    private const val TYPE_INT64 = 11L
    private const val TYPE_FLOAT64 = 12L

    private class Reader(private val input: InputStream) {
        fun readBytes(count: Int): ByteArray {
            val buf = ByteArray(count)
            var offset = 0
            while (offset < count) {
                val read = input.read(buf, offset, count - offset)
                if (read < 0) throw GgufParseException("GGUF 文件截断（读头时提前结束）")
                offset += read
            }
            return buf
        }

        private fun skipFully(count: Long) {
            var remaining = count
            val buf = ByteArray(8192)
            while (remaining > 0) {
                val want = minOf(remaining, buf.size.toLong()).toInt()
                val read = input.read(buf, 0, want)
                if (read < 0) throw GgufParseException("GGUF 文件截断（跳过元数据时提前结束）")
                remaining -= read
            }
        }

        fun readU32(): Long {
            val b = readBytes(4)
            return (b[0].toLong() and 0xFF) or
                ((b[1].toLong() and 0xFF) shl 8) or
                ((b[2].toLong() and 0xFF) shl 16) or
                ((b[3].toLong() and 0xFF) shl 24)
        }

        fun readU64(): Long {
            val b = readBytes(8)
            var value = 0L
            for (i in 7 downTo 0) value = (value shl 8) or (b[i].toLong() and 0xFF)
            return value
        }

        fun readString(maxBytes: Long): String {
            val length = readU64()
            if (length < 0 || length > maxBytes) {
                throw GgufParseException("GGUF 字符串长度异常（$length），文件可能已损坏")
            }
            return readBytes(length.toInt()).decodeToString()
        }

        /** 读无符号整数型元数据值；非整数型则跳过并返回 null。 */
        fun readUnsignedValue(type: Long): Long? = when (type) {
            TYPE_UINT8, TYPE_INT8, TYPE_BOOL -> readBytes(1)[0].toLong() and 0xFF
            TYPE_UINT16, TYPE_INT16 -> {
                val b = readBytes(2)
                (b[0].toLong() and 0xFF) or ((b[1].toLong() and 0xFF) shl 8)
            }
            TYPE_UINT32, TYPE_INT32 -> readU32()
            TYPE_UINT64, TYPE_INT64 -> readU64()
            else -> {
                skipValue(type)
                null
            }
        }

        fun skipValue(type: Long) {
            when (type) {
                TYPE_UINT8, TYPE_INT8, TYPE_BOOL -> skipFully(1)
                TYPE_UINT16, TYPE_INT16 -> skipFully(2)
                TYPE_UINT32, TYPE_INT32, TYPE_FLOAT32 -> skipFully(4)
                TYPE_UINT64, TYPE_INT64, TYPE_FLOAT64 -> skipFully(8)
                TYPE_STRING -> {
                    val length = readU64()
                    if (length < 0 || length > MAX_STRING_BYTES) {
                        throw GgufParseException("GGUF 字符串长度异常（$length），文件可能已损坏")
                    }
                    skipFully(length)
                }
                TYPE_ARRAY -> {
                    val elementType = readU32()
                    val count = readU64()
                    if (count < 0 || count > MAX_ARRAY_COUNT) {
                        throw GgufParseException("GGUF 数组长度异常（$count），文件可能已损坏")
                    }
                    // 定长元素整段跳过；字符串数组逐条流式跳过。
                    val fixedSize = fixedElementSize(elementType)
                    if (fixedSize != null) {
                        skipFully(count * fixedSize)
                    } else {
                        repeat(count.toInt()) { skipValue(elementType) }
                    }
                }
                else -> throw GgufParseException("未知 GGUF 元数据类型 $type，文件可能已损坏")
            }
        }

        private fun fixedElementSize(type: Long): Long? = when (type) {
            TYPE_UINT8, TYPE_INT8, TYPE_BOOL -> 1L
            TYPE_UINT16, TYPE_INT16 -> 2L
            TYPE_UINT32, TYPE_INT32, TYPE_FLOAT32 -> 4L
            TYPE_UINT64, TYPE_INT64, TYPE_FLOAT64 -> 8L
            else -> null
        }
    }
}
