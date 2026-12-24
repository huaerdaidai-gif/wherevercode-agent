package wherevercode.agent.localmodel

import java.io.ByteArrayOutputStream

/** 合成最小 GGUF 头字节，供解析/存储单测使用（非真实权重）。 */
object GgufTestBytes {
    fun gguf(
        architecture: String = "llama",
        name: String = "Test Model",
        version: Int = 3,
        includeArchitecture: Boolean = true,
    ): ByteArray {
        val entries = mutableListOf<ByteArray>()
        if (includeArchitecture) entries += stringEntry("general.architecture", architecture)
        entries += stringEntry("general.name", name)
        entries += uint32Entry("$architecture.context_length", 131072)
        entries += uint32Entry("$architecture.block_count", 24)
        entries += stringArrayEntry("tokenizer.ggml.tokens", listOf("a", "bb", "ccc"))
        entries += float32Entry("general.sampling.temp", 0.7f)

        val out = ByteArrayOutputStream()
        out.write("GGUF".toByteArray(Charsets.UTF_8))
        out.write(u32(version.toLong()))
        out.write(u64(10)) // tensor_count
        out.write(u64(entries.size.toLong()))
        entries.forEach { out.write(it) }
        out.write(ByteArray(64)) // 假装张量区
        return out.toByteArray()
    }

    private fun stringEntry(key: String, value: String): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(ggufString(key))
        out.write(u32(8)) // STRING
        out.write(ggufString(value))
        return out.toByteArray()
    }

    private fun uint32Entry(key: String, value: Long): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(ggufString(key))
        out.write(u32(4)) // UINT32
        out.write(u32(value))
        return out.toByteArray()
    }

    private fun float32Entry(key: String, value: Float): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(ggufString(key))
        out.write(u32(6)) // FLOAT32
        out.write(u32(value.toRawBits().toLong() and 0xFFFFFFFFL))
        return out.toByteArray()
    }

    private fun stringArrayEntry(key: String, values: List<String>): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(ggufString(key))
        out.write(u32(9)) // ARRAY
        out.write(u32(8)) // element STRING
        out.write(u64(values.size.toLong()))
        values.forEach { out.write(ggufString(it)) }
        return out.toByteArray()
    }

    private fun ggufString(value: String): ByteArray {
        val bytes = value.toByteArray(Charsets.UTF_8)
        val out = ByteArrayOutputStream()
        out.write(u64(bytes.size.toLong()))
        out.write(bytes)
        return out.toByteArray()
    }

    private fun u32(value: Long): ByteArray =
        ByteArray(4) { i -> ((value shr (8 * i)) and 0xFF).toByte() }

    private fun u64(value: Long): ByteArray =
        ByteArray(8) { i -> ((value shr (8 * i)) and 0xFF).toByte() }
}
