package wherevercode.agent.core.hand

import java.io.File
import java.nio.file.Files
import java.util.zip.GZIPOutputStream
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class P3NativeTest {

    private fun tempDir(): File = Files.createTempDirectory("p3-native").toFile()

    private fun tarGz(members: List<Pair<String, ByteArray>>): File {
        val file = File(tempDir(), "test.tar.gz")
        GZIPOutputStream(file.outputStream()).use { gz ->
            for ((name, data) in members) {
                val header = ByteArray(512)
                name.toByteArray().copyInto(header, 0)
                val sizeText = "%011o\u0000".format(data.size)
                sizeText.toByteArray().copyInto(header, 124)
                header[156] = '0'.code.toByte()
                // checksum
                for (i in 148 until 156) header[i] = ' '.code.toByte()
                val sum = header.sumOf { it.toInt() and 0xff }
                "%06o\u0000 ".format(sum).toByteArray().copyInto(header, 148)
                gz.write(header)
                gz.write(data)
                val pad = (512 - data.size % 512) % 512
                gz.write(ByteArray(pad))
            }
            gz.write(ByteArray(1024))
        }
        return file
    }

    @Test
    fun `extract single opencode member and reject others`() {
        val dest = File(tempDir(), "opencode")
        P3Native.extractOpencode(tarGz(listOf("opencode" to "binary".toByteArray())), dest)
        assertEquals("binary", dest.readText())
        assertTrue(dest.canExecute())
        try {
            P3Native.extractOpencode(
                tarGz(listOf("opencode" to byteArrayOf(1), "evil" to byteArrayOf(2))),
                File(tempDir(), "opencode2"))
            error("expected rejection")
        } catch (e: P3Native.P3Error) {
            assertTrue(e.message!!.contains("unexpected tarball members"))
        }
    }

    @Test
    fun `sandbox env pins writable dirs and seeds config`() {
        val state = tempDir()
        val env = P3Native.sandboxEnv(mapOf("PATH" to "/usr/bin"), state)
        assertEquals(state.path, env["HOME"])
        assertTrue(env["TMPDIR"]!!.startsWith(state.path))
        assertTrue(File(env["XDG_CONFIG_HOME"], "opencode/opencode.json").isFile)
        assertTrue(env["PATH"]!!.contains("/system/bin"))
        // models.dev fetch must never hang session/prompt (314)
        assertEquals("1", env["OPENCODE_DISABLE_MODELS_FETCH"])
        assertEquals("1", env["OPENCODE_DISABLE_AUTOUPDATE"])
    }

    @Test
    fun `provider configured detection and env injection`() {
        val state = tempDir()
        val env = P3Native.sandboxEnv(emptyMap(), state)
        // Seeded empty {} config is NOT configured (315 hang).
        assertTrue(!P3Native.providerConfigured(state, env))
        val injected = P3Native.opencodeProviderEnv(
            "https://example.com/v1/", "glm-test", "sk-test-value")
        assertTrue(P3Native.providerConfigured(state, env + injected))
        // Key rides only in its env var, never inside config content.
        assertTrue(!injected["OPENCODE_CONFIG_CONTENT"]!!
            .contains("sk-test-value"))
        assertTrue(injected["OPENCODE_CONFIG_CONTENT"]!!
            .contains("{env:WHEREVERCODE_OPENCODE_API_KEY}"))
        assertTrue(injected["OPENCODE_CONFIG_CONTENT"]!!
            .contains("wherevercode/glm-test"))
        // Provider block written into opencode.json also counts.
        val cfg = java.io.File(env["XDG_CONFIG_HOME"],
            "opencode/opencode.json")
        cfg.writeText("{\"provider\":{\"x\":{}}}")
        assertTrue(P3Native.providerConfigured(state, env))
    }

    @Test
    fun `acp session models parse standard and configOptions shapes`() {
        val standard = JSONObject(
            """{"models":{"availableModels":[{"modelId":"m1","name":"M1"},{"modelId":"m2"}],
            "currentModelId":"m1"}} """,
        )
        val (models, current) = AcpSessionModels.parse(standard)
        assertEquals(listOf("m1" to "M1", "m2" to "m2"), models)
        assertEquals("m1", current)

        val configOptions = JSONObject(
            """{"configOptions":[{"id":"model","currentValue":"x",
            "options":[{"value":"x","name":"X"}]}]} """,
        )
        val (models2, current2) = AcpSessionModels.parse(configOptions)
        assertEquals(listOf("x" to "X"), models2)
        assertEquals("x", current2)

        val (models3, current3) = AcpSessionModels.parse(JSONObject("{}"))
        assertTrue(models3.isEmpty())
        assertEquals(null, current3)
    }

    @Test
    fun `wrapper uses loader argv0 and execshim`() {
        val state = tempDir()
        val lib = File(state, "p3/lib").apply { mkdirs() }
        File(lib, "execshim.so").writeBytes(byteArrayOf(1))
        File(lib, "ld-musl-aarch64.so.1").writeBytes(byteArrayOf(1))
        val bin = File(state, "p3/bin")
        val binary = File(state, "p3/opencode")
        val wrapper = P3Native.writeWrapper(bin, lib, binary)
        val text = wrapper.readText()
        assertTrue(text.contains("LD_PRELOAD="))
        assertTrue(text.contains("execshim.so"))
        assertTrue(text.contains("--argv0"))
        assertTrue(text.contains("OPENCODE_DISABLE_MODELS_FETCH=1"))
        assertTrue(wrapper.canExecute())
    }

    @Test
    fun `acp initialize probe against fake agent`() {
        val state = tempDir()
        val fake = File(state, "fake-acp.sh")
        fake.writeText(
            "#!/bin/sh\n" +
            "while IFS= read -r line; do\n" +
            "  case \"\$line\" in\n" +
            "    *initialize*) echo '{\"jsonrpc\":\"2.0\",\"id\":1,\"result\":{\"protocolVersion\":1}}' ;;\n" +
            "  esac\n" +
            "done\n")
        fake.setExecutable(true)
        val result = P3Native.probeAcpInitialize(
            fake, P3Native.sandboxEnv(System.getenv(), state), state, 10)
        assertEquals(1, result.optInt("protocolVersion"))
    }

    @Test
    fun `status round trip and hello agents empty when absent`() {
        val state = tempDir()
        assertEquals(0, P3Native.helloAgents(state).length())
        P3Native.writeStatus(state, "ready", JSONObject().put("wrapper", "/x/opencode"))
        assertEquals("ready", P3Native.readStatus(state).optString("state"))
    }
}
