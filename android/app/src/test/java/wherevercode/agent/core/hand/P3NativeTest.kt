package wherevercode.agent.core.hand

import java.io.File
import java.nio.file.Files
import java.util.zip.GZIPOutputStream
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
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
    fun `small work created empty without p3 trees inside`() {
        val state = tempDir()
        // Simulate the big install trees next to the work.
        File(state, "p3/opencode").apply { parentFile.mkdirs() }
            .writeText("binary")
        File(state, "p3/xdg/config").mkdirs()
        File(state, "p3/tmp").mkdirs()
        File(state, "p3/bin").mkdirs()
        val work = P3Native.workDir(state)
        assertEquals(File(state, "p3/work").canonicalPath,
            work.canonicalPath)
        assertTrue(work.isDirectory)
        val children = work.list()?.toList().orEmpty()
        assertTrue(children.none {
            it in setOf("opencode", "xdg", "tmp", "bin", "lib") })
        // Idempotent, and a file in the way is a real error.
        assertEquals(work.canonicalPath,
            P3Native.workDir(state).canonicalPath)
        val blocked = tempDir()
        File(blocked, "p3").mkdirs()
        File(blocked, "p3/work").writeText("not a dir")
        try {
            P3Native.workDir(blocked)
            error("expected work failure")
        } catch (e: P3Native.P3Error) {
            assertTrue(e.message!!.contains("not a directory"))
        }
    }

    @Test
    fun `run folder maps default state dir and keeps explicit project`() {
        val state = tempDir()
        val work = P3Native.workDir(state)
        // Default dispatch / no folder -> small work.
        assertEquals(work.canonicalPath,
            P3Native.resolveRunFolder(state, state).canonicalPath)
        assertEquals(work.canonicalPath,
            P3Native.resolveRunFolder(state, null).canonicalPath)
        // The work itself stays the work.
        assertEquals(work.canonicalPath,
            P3Native.resolveRunFolder(state, work).canonicalPath)
        // Explicit project folder is preserved as-is.
        val project = tempDir()
        assertEquals(project.canonicalPath,
            P3Native.resolveRunFolder(state, project).canonicalPath)
    }

    @Test
    fun `hello agents advertises small work folder`() {
        val state = tempDir()
        P3Native.writeStatus(state, "ready", JSONObject()
            .put("agents", org.json.JSONArray().put(JSONObject()
                .put("agent_id", "opencode").put("installed", true)
                .put("available", true))))
        val agents = P3Native.helloAgents(state)
        assertEquals(1, agents.length())
        assertEquals(P3Native.workPath(state).path,
            agents.getJSONObject(0).optString("folder"))
    }


    @Test
    fun `manual opencode config not overwritten or bypassed`() {
        val state = tempDir()
        val cfg = File(state, "p3/xdg/config/opencode/opencode.json")
        cfg.parentFile.mkdirs()
        val manual = "{\"provider\":{\"deveco\":{\"options\":" +
            "{\"baseURL\":\"http://127.0.0.1:17128/v2\"}," +
            "\"models\":{\"DeepSeek-V4.1-Flash-1017\":{}}}}}"
        cfg.writeText(manual)
        // sandboxEnv (prepare path) must not overwrite the file.
        val env = P3Native.sandboxEnv(emptyMap(), state)
        assertEquals(manual, cfg.readText())
        // Injected env config must not bypass the manual provider.
        env.putAll(P3Native.devEcoFallbackEnv())
        assertTrue(env.containsKey("OPENCODE_CONFIG_CONTENT"))
        assertTrue(P3Native.preferManualProviderConfig(state, env))
        assertTrue(!env.containsKey("OPENCODE_CONFIG_CONTENT"))
        assertEquals(manual, cfg.readText())
        assertTrue(P3Native.providerConfigured(state, env))
        // Empty seeded config does not claim precedence.
        val empty = tempDir()
        val env2 = P3Native.sandboxEnv(emptyMap(), empty)
        env2.putAll(P3Native.devEcoFallbackEnv())
        assertTrue(!P3Native.preferManualProviderConfig(empty, env2))
        assertTrue(env2.containsKey("OPENCODE_CONFIG_CONTENT"))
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


    private fun providerEntry(
        baseUrl: String?, model: String, authRef: String?,
    ) = P3Native.OpencodeProviderEntry(baseUrl, model, authRef)

    private fun envFor(
        current: P3Native.OpencodeProviderEntry?,
        entries: List<P3Native.OpencodeProviderEntry>,
        secrets: Map<String, String> = emptyMap(),
    ): Map<String, String> = P3Native.opencodeEnvForModelEntries(
        current, entries, { secrets[it] },
        wherevercode.agent.brain.BrainConfigValidator::isLocalModelUrl)

    @Test
    fun `no-key loopback entry is selected for injection`() {
        // Current entry: saved local model, no Key at all.
        val env = envFor(
            providerEntry(
                "http://127.0.0.1:17128/v2", "DeepSeek-V4.1-Flash-1017", null),
            emptyList())
        val config = env["OPENCODE_CONFIG_CONTENT"]!!
        assertTrue(config.contains("http://127.0.0.1:17128/v2"))
        assertTrue(config.contains("wherevercode/DeepSeek-V4.1-Flash-1017"))
        // Placeholder rides only in env, never inside config content.
        assertEquals(
            P3Native.LOCAL_NO_KEY_PLACEHOLDER,
            env["WHEREVERCODE_OPENCODE_API_KEY"])
        assertTrue(!config.contains(P3Native.LOCAL_NO_KEY_PLACEHOLDER))
        assertTrue(config.contains("{env:WHEREVERCODE_OPENCODE_API_KEY}"))
        // localhost spelling and authRef-without-secret loopback too.
        val localhost = envFor(
            providerEntry("http://localhost:11434/v1", "local-model", null),
            emptyList())
        assertTrue(localhost["OPENCODE_CONFIG_CONTENT"]!!
            .contains("wherevercode/local-model"))
        val missingSecret = envFor(
            providerEntry(
                "http://127.0.0.1:17128/v2", "DeepSeek-V4.1-Flash-1017",
                "key:missing"),
            emptyList())
        assertEquals(
            P3Native.LOCAL_NO_KEY_PLACEHOLDER,
            missingSecret["WHEREVERCODE_OPENCODE_API_KEY"])
        // No current entry: no-key loopback in the list is selected.
        val listed = envFor(
            null,
            listOf(providerEntry(
                "http://127.0.0.1:8080/v1", "listed-local", null)))
        assertTrue(listed["OPENCODE_CONFIG_CONTENT"]!!
            .contains("wherevercode/listed-local"))
    }

    @Test
    fun `keyed entry unchanged and preferred over no-key loopback`() {
        val keyed = providerEntry(
            "https://example.com/v1/", "glm-test", "key:example")
        val secrets = mapOf("key:example" to "sk-test-value")
        // Current keyed entry: same env shape as before this change.
        val current = envFor(keyed, emptyList(), secrets)
        assertEquals("sk-test-value", current["WHEREVERCODE_OPENCODE_API_KEY"])
        assertTrue(current["OPENCODE_CONFIG_CONTENT"]!!
            .contains("https://example.com/v1"))
        assertTrue(current["OPENCODE_CONFIG_CONTENT"]!!
            .contains("wherevercode/glm-test"))
        assertTrue(!current["OPENCODE_CONFIG_CONTENT"]!!
            .contains("sk-test-value"))
        // No current entry: keyed wins over an earlier no-key loopback.
        val listed = envFor(
            null,
            listOf(
                providerEntry("http://127.0.0.1:8080/v1", "local", null),
                keyed),
            secrets)
        assertEquals("sk-test-value", listed["WHEREVERCODE_OPENCODE_API_KEY"])
        assertTrue(listed["OPENCODE_CONFIG_CONTENT"]!!
            .contains("wherevercode/glm-test"))
        // Current no-key loopback is the user's selection: it wins over
        // a keyed entry elsewhere in the list.
        val selected = envFor(
            providerEntry(
                "http://127.0.0.1:17128/v2", "DeepSeek-V4.1-Flash-1017", null),
            listOf(keyed), secrets)
        assertEquals(
            P3Native.LOCAL_NO_KEY_PLACEHOLDER,
            selected["WHEREVERCODE_OPENCODE_API_KEY"])
    }

    @Test
    fun `fallback model is DeepSeek and remote no-key never selected`() {
        assertEquals("DeepSeek-V4.1-Flash-1017", P3Native.FALLBACK_MODEL)
        val fallback = envFor(null, emptyList())
        val config = fallback["OPENCODE_CONFIG_CONTENT"]!!
        assertTrue(config.contains("http://127.0.0.1:17128/v2"))
        assertTrue(config.contains("wherevercode/DeepSeek-V4.1-Flash-1017"))
        assertTrue(!config.contains("GLM-5.3-DevEco"))
        // Remote entry without a key falls back, never injects keyless.
        val remote = envFor(
            providerEntry("https://example.com/v1", "remote-model", null),
            emptyList())
        assertTrue(remote["OPENCODE_CONFIG_CONTENT"]!!
            .contains("wherevercode/DeepSeek-V4.1-Flash-1017"))
        assertTrue(!remote["OPENCODE_CONFIG_CONTENT"]!!
            .contains("remote-model"))
        // Lookalike host is not loopback.
        val lookalike = envFor(
            providerEntry(
                "http://127.0.0.1.evil.example/v1", "evil-model", null),
            emptyList())
        assertTrue(!lookalike["OPENCODE_CONFIG_CONTENT"]!!
            .contains("evil-model"))
        // Userinfo authority confusion: real host is evil.example,
        // "localhost:80" / "127.0.0.1:80" is only userinfo, so the
        // no-key entry must not inject; it falls back to DeepSeek.
        for (evilUrl in listOf(
            "http://localhost:80@evil.example/v1",
            "http://127.0.0.1:80@evil.example/v1",
        )) {
            val confused = envFor(
                providerEntry(evilUrl, "evil-model", null),
                emptyList())
            val confusedConfig = confused["OPENCODE_CONFIG_CONTENT"]!!
            assertTrue(evilUrl, !confusedConfig.contains("evil-model"))
            assertTrue(evilUrl, !confusedConfig.contains("evil.example"))
            assertTrue(
                evilUrl,
                confusedConfig.contains(
                    "wherevercode/DeepSeek-V4.1-Flash-1017"))
        }
        // Keyed entry whose secret is missing (remote) falls back too.
        val missing = envFor(
            providerEntry("https://example.com/v1", "remote-model", "key:x"),
            emptyList())
        assertTrue(missing["OPENCODE_CONFIG_CONTENT"]!!
            .contains("wherevercode/DeepSeek-V4.1-Flash-1017"))
    }

    @Test
    fun `status round trip and hello agents empty when absent`() {
        val state = tempDir()
        assertEquals(0, P3Native.helloAgents(state).length())
        P3Native.writeStatus(state, "ready", JSONObject().put("wrapper", "/x/opencode"))
        assertEquals("ready", P3Native.readStatus(state).optString("state"))
    }

    @Test
    fun `provider base url strips chat completions suffix`() {
        assertEquals(
            "http://127.0.0.1:17128/v2",
            P3Native.normalizeProviderBaseUrl(
                "http://127.0.0.1:17128/v2/chat/completions"),
        )
        assertEquals(
            "http://127.0.0.1:17128/v2",
            P3Native.normalizeProviderBaseUrl("http://127.0.0.1:17128/v2/"),
        )
    }

    @Test
    fun `loopback preflight fails fast on dead proxy and model mismatch`() {
        val env = P3Native.opencodeProviderEnv(
            "http://127.0.0.1:17128/v2", "DeepSeek-V4.1-Flash-1017", "k")
        val dead = P3Native.preflightLoopbackProvider(env) { _, _ ->
            throw java.net.ConnectException("refused")
        }
        assertTrue(dead!!.contains("预检失败"))
        val mismatch = P3Native.preflightLoopbackProvider(env) { _, _ ->
            "{\"data\":[{\"id\":\"Other-Model\"}]}"
        }
        assertTrue(mismatch!!.contains("不在代理"))
        val ok = P3Native.preflightLoopbackProvider(env) { _, _ ->
            "{\"data\":[{\"id\":\"DeepSeek-V4.1-Flash-1017\"}]}"
        }
        assertNull(ok)
        // Remote providers are not probed.
        val remote = P3Native.opencodeProviderEnv(
            "https://api.example.com/v1", "m", "k")
        assertNull(P3Native.preflightLoopbackProvider(remote) { _, _ ->
            throw AssertionError("must not fetch")
        })
    }

    @Test
    fun `loopback preflight fails closed on invalid or empty model list`() {
        val env = P3Native.opencodeProviderEnv(
            "http://127.0.0.1:17128/v2", "DeepSeek-V4.1-Flash-1017", "k")
        val invalidBodies = listOf(
            "not json at all",
            """{"object":"list"}""",
            """{"data":{}}""",
            """{"data":[]}""",
            """{"data":[{"id":""},{"id":"  "},{}]}""",
        )
        for (body in invalidBodies) {
            val outcome = P3Native.preflightLoopbackProviderOutcome(env) { _, _ ->
                body
            }
            assertEquals(
                "body=$body",
                P3Native.PreflightStatus.FAILED, outcome.status)
            assertTrue(outcome.message!!.contains("预检失败"))
            assertTrue(
                P3Native.preflightLoopbackProvider(env) { _, _ -> body }!!
                    .contains("预检失败"))
        }
    }

    @Test
    fun `loopback preflight compat pass-through is unverified not verified`() {
        val env = P3Native.opencodeProviderEnv(
            "http://127.0.0.1:17128/v2", "DeepSeek-V4.1-Flash-1017", "k")
        for (code in listOf(404, 405, 401, 403)) {
            val outcome = P3Native.preflightLoopbackProviderOutcome(env) { _, _ ->
                throw P3Native.P3Error("HTTP $code: no models here")
            }
            assertEquals(
                "code=$code",
                P3Native.PreflightStatus.UNVERIFIED, outcome.status)
            assertTrue(outcome.message!!.contains("未核验"))
            assertTrue(outcome.message!!.contains("HTTP $code"))
            // Compatibility wrapper still lets chat proceed.
            assertNull(P3Native.preflightLoopbackProvider(env) { _, _ ->
                throw P3Native.P3Error("HTTP $code: no models here")
            })
        }
        val verified = P3Native.preflightLoopbackProviderOutcome(env) { _, _ ->
            """{"data":[{"id":"DeepSeek-V4.1-Flash-1017"}]}"""
        }
        assertEquals(P3Native.PreflightStatus.VERIFIED, verified.status)
    }

    @Test
    fun `preflight fetch hard deadline bounds slow drip response`() {
        val server = java.net.ServerSocket(
            0, 1, java.net.InetAddress.getByName("127.0.0.1"))
        val drip = Thread {
            try {
                server.accept().use { socket ->
                    socket.soTimeout = 5_000
                    val input = socket.getInputStream()
                    val request = StringBuilder()
                    while (!request.endsWith("\r\n\r\n")) {
                        val b = input.read()
                        if (b < 0) break
                        request.append(b.toChar())
                    }
                    val out = socket.getOutputStream()
                    out.write(
                        ("HTTP/1.1 200 OK\r\n" +
                            "Content-Type: application/json\r\n" +
                            "Content-Length: 100000\r\n" +
                            "Connection: close\r\n\r\n").toByteArray())
                    out.flush()
                    // One byte every 600ms: a per-read timeout alone
                    // would let this drip for ~60s; the shared 800ms
                    // hard deadline must cut it off.
                    repeat(100) {
                        out.write('x'.code)
                        out.flush()
                        Thread.sleep(600)
                    }
                }
            } catch (_: Exception) { }
        }.apply { isDaemon = true; start() }
        try {
            val started = System.currentTimeMillis()
            try {
                P3Native.fetchPreflightBody(
                    "http://127.0.0.1:${server.localPort}/v2/models",
                    null, timeoutMs = 800)
                error("expected preflight timeout")
            } catch (e: P3Native.P3Error) {
                assertTrue(e.message!!.contains("总截止"))
            }
            val elapsed = System.currentTimeMillis() - started
            assertTrue("elapsed=${elapsed}ms", elapsed < 3_000)
        } finally {
            server.close()
            drip.interrupt()
        }
    }

    @Test
    fun `preflight fetch returns fast response body`() {
        val server = java.net.ServerSocket(
            0, 1, java.net.InetAddress.getByName("127.0.0.1"))
        val body = """{"data":[{"id":"m"}]}"""
        val responder = Thread {
            try {
                server.accept().use { socket ->
                    socket.soTimeout = 5_000
                    val input = socket.getInputStream()
                    val request = StringBuilder()
                    while (!request.endsWith("\r\n\r\n")) {
                        val b = input.read()
                        if (b < 0) break
                        request.append(b.toChar())
                    }
                    val out = socket.getOutputStream()
                    out.write(
                        ("HTTP/1.1 200 OK\r\n" +
                            "Content-Type: application/json\r\n" +
                            "Content-Length: ${body.toByteArray().size}\r\n" +
                            "Connection: close\r\n\r\n" + body).toByteArray())
                    out.flush()
                }
            } catch (_: Exception) { }
        }.apply { isDaemon = true; start() }
        try {
            assertEquals(
                body,
                P3Native.fetchPreflightBody(
                    "http://127.0.0.1:${server.localPort}/v2/models",
                    null, timeoutMs = 5_000))
        } finally {
            server.close()
            responder.interrupt()
        }
    }
}
