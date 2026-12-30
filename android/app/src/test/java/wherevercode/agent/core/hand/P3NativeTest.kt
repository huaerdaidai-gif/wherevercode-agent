package wherevercode.agent.core.hand

import java.io.File
import java.nio.file.Files
import java.util.zip.GZIPOutputStream
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
        // Wrapper feeds the SandboxDns endpoint to the execshim
        // DNS redirect at launch.
        assertTrue(text.contains("sandbox-dns.endpoint"))
        assertTrue(text.contains("P3_SANDBOX_DNS"))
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

    @Test
    fun `diag log appends sanitized capped lines and status transitions`() {
        val state = tempDir()
        P3Native.appendDiag(state, "shell_exit", mapOf(
            "cmd" to "opencode", "note" to "line1\nline2"))
        val log = P3Native.diagPath(state).readText()
        assertTrue(log.contains("event=shell_exit"))
        assertTrue(log.contains("note=line1 line2"))
        assertEquals(1, log.trim().lines().size)
        P3Native.writeStatus(state, "preparing")
        P3Native.writeStatus(state, "ready")
        val log2 = P3Native.diagPath(state).readText()
        assertTrue(log2.contains("event=status_transition"))
        assertTrue(log2.contains("from=preparing"))
        assertTrue(log2.contains("to=ready"))
        // Cap: flooding keeps the file bounded with a marker.
        repeat(600) {
            P3Native.appendDiag(state, "flood", mapOf(
                "i" to it, "pad" to "x".repeat(2000)))
        }
        assertTrue(P3Native.diagPath(state).length() <=
            P3Native.DIAG_LOG_MAX_BYTES + 4096)
        assertTrue(P3Native.diagPath(state).readText()
            .contains("diag truncated"))
    }

    @Test
    fun `exit signal decode and descendant pids`() {
        assertEquals("SIGKILL", P3Native.exitSignalName(137))
        assertEquals("SIGSEGV", P3Native.exitSignalName(139))
        assertTrue(P3Native.exitSignalName(0) == null)
        assertTrue(P3Native.exitSignalName(1) == null)
        assertTrue(P3Native.describeExit(137).contains("signal=SIGKILL"))
        assertEquals(42L, P3Native.parseProcStatPpid(
            "123 (opencode serve) S 42 1 2 3"))
        assertEquals(-1L, P3Native.parseProcStatPpid("garbage"))
        val ppid = mapOf(2L to 1L, 3L to 2L, 4L to 1L, 5L to 99L)
        assertEquals(listOf(3L, 2L, 4L),
            P3Native.descendantPids(1L, ppid))
    }

    @Test
    fun `capped text keeps head and counts dropped`() {
        val cap = P3Native.CappedText(10)
        cap.appendLine("12345678")
        cap.appendLine("abcdefghij")
        assertTrue(cap.droppedChars > 0)
        assertTrue(cap.text().contains("output truncated"))
        assertTrue(cap.text().startsWith("12345678"))
    }

    @Test
    fun `proxy probe default off strips inherited proxy vars`() {
        val env = mutableMapOf(
            "HTTPS_PROXY" to "http://127.0.0.1:9999",
            "http_proxy" to "http://127.0.0.1:9999")
        val decision = P3Native.applyProxyProbe(env)
        assertEquals(false, decision.enabled)
        assertEquals("probe_off_default", decision.reason)
        assertTrue(env["HTTPS_PROXY"] == null)
        assertTrue(env["http_proxy"] == null)
    }

    @Test
    fun `proxy probe on only for loopback credential free url`() {
        val env = mutableMapOf(
            P3Native.PROXY_PROBE_ENV to "1",
            P3Native.PROXY_URL_ENV to "http://127.0.0.1:18080")
        val decision = P3Native.applyProxyProbe(env)
        assertEquals(true, decision.enabled)
        assertEquals("http://127.0.0.1:18080", env["HTTPS_PROXY"])
        assertEquals("http://127.0.0.1:18080", env["http_proxy"])
        assertEquals("127.0.0.1,localhost", env["NO_PROXY"])
        for (bad in listOf(
            "http://example.com:8080",
            "http://user:pass@127.0.0.1:8080",
            "https://127.0.0.1:8080",
            "http://127.0.0.1",
            "not a url",
        )) {
            val d = P3Native.proxyProbeDecision(mapOf(
                P3Native.PROXY_PROBE_ENV to "1",
                P3Native.PROXY_URL_ENV to bad))
            assertEquals("must reject $bad", false, d.enabled)
        }
    }

    @Test
    fun `port allocation persists avoids container port and retries`() {
        val state = tempDir()
        val first = P3Native.allocateOpencodePort(
            state, isFree = { true })
        assertEquals(P3Native.SANDBOX_PORT_RANGE_START, first.port)
        assertTrue(first.port != P3Native.RESERVED_CONTAINER_PORT)
        val second = P3Native.allocateOpencodePort(
            state, isFree = { true })
        assertEquals(first.port, second.port)
        assertEquals(first.instanceId, second.instanceId)
        assertEquals(true, second.reusedPersisted)
        // Persisted port occupied by a foreign listener: retry next.
        val third = P3Native.allocateOpencodePort(
            state, isFree = { it != first.port })
        assertEquals(first.port + 1, third.port)
        assertEquals(first.instanceId, third.instanceId)
        // Occupied but identity-verified as our own instance: reuse.
        val fourth = P3Native.allocateOpencodePort(
            state, isFree = { false },
            identityProbe = { port, id ->
                port == third.port && id == first.instanceId })
        assertEquals(third.port, fourth.port)
        assertEquals(true, fourth.identityVerified)
        // Range exhausted: loud failure, never 49374 fallback.
        try {
            P3Native.allocateOpencodePort(
                tempDir(), isFree = { false },
                rangeStart = 49375, rangeEnd = 49376)
            error("expected port exhaustion")
        } catch (e: P3Native.P3Error) {
            assertTrue(e.message!!.contains("49374"))
        }
    }

    @Test
    fun `sandbox env carries allocated port and no proxy by default`() {
        val state = tempDir()
        val env = P3Native.sandboxEnv(
            mapOf("HTTPS_PROXY" to "http://127.0.0.1:9999"), state)
        val port = env["P3_OPENCODE_PORT"]!!.toInt()
        assertTrue(port in P3Native.SANDBOX_PORT_RANGE_START..
            P3Native.SANDBOX_PORT_RANGE_END)
        assertTrue(port != P3Native.RESERVED_CONTAINER_PORT)
        assertEquals(port.toString(), env["OPENCODE_PORT"])
        assertTrue(env["P3_OPENCODE_INSTANCE_ID"]!!.isNotBlank())
        assertTrue(env["HTTPS_PROXY"] == null)
        val status = P3Native.readStatus(state)
        assertEquals("absent", status.optString("state"))
    }


    @Test
    fun `sandbox env does not drift when own instance holds persisted port`() {
        val state = tempDir()
        // Bind a free port inside the sandbox range and serve an
        // identity response carrying our instance id, like the real
        // serve would on /global/health.
        var server: java.net.ServerSocket? = null
        var port = -1
        for (p in P3Native.SANDBOX_PORT_RANGE_START..
            P3Native.SANDBOX_PORT_RANGE_END) {
            try {
                server = java.net.ServerSocket(
                    p, 5, java.net.InetAddress.getByName("127.0.0.1"))
                port = p
                break
            } catch (_: Exception) { }
        }
        assertTrue("no free sandbox-range port for test", server != null)
        val instanceId = "test-instance-c642"
        val thread = Thread {
            while (!server!!.isClosed) {
                try {
                    server.accept().use { socket ->
                        val body = "{\"healthy\":true," +
                            "\"instance_id\":\"$instanceId\"}"
                        socket.getOutputStream().write(
                            ("HTTP/1.1 200 OK\r\n" +
                                "Content-Type: application/json\r\n" +
                                "Content-Length: ${body.length}\r\n" +
                                "Connection: close\r\n\r\n" + body)
                                .toByteArray(Charsets.US_ASCII))
                        socket.getOutputStream().flush()
                    }
                } catch (_: Exception) {
                    break
                }
            }
        }.apply { isDaemon = true; start() }
        try {
            val portFile = P3Native.portFile(state)
            portFile.parentFile.mkdirs()
            portFile.writeText(JSONObject()
                .put("port", port)
                .put("instance_id", instanceId).toString())
            assertTrue(P3Native.probeOpencodeIdentity(port, instanceId))
            val first = P3Native.sandboxEnv(emptyMap(), state)
            val second = P3Native.sandboxEnv(emptyMap(), state)
            assertEquals(port.toString(), first["P3_OPENCODE_PORT"])
            assertEquals(port.toString(), second["P3_OPENCODE_PORT"])
            assertEquals(instanceId, second["P3_OPENCODE_INSTANCE_ID"])
            // Persisted file must not have drifted to another port.
            assertEquals(port, JSONObject(portFile.readText())
                .optInt("port"))
        } finally {
            server!!.close()
            thread.join(2000)
        }
    }

    @Test
    fun `proxy probe config file is app reachable switch`() {
        val state = tempDir()
        // No file: default off even though env has no probe vars.
        val off = P3Native.sandboxEnv(emptyMap(), state)
        assertTrue(off["HTTPS_PROXY"] == null)
        // Writing the state config file turns the probe on for the
        // next sandboxEnv, with no env injection needed.
        val cfg = P3Native.proxyProbeFile(state)
        cfg.parentFile.mkdirs()
        cfg.writeText(
            "{\"enabled\":true," +
                "\"proxy_url\":\"http://127.0.0.1:18080\"}")
        val on = P3Native.sandboxEnv(emptyMap(), state)
        assertEquals("http://127.0.0.1:18080", on["HTTPS_PROXY"])
        assertEquals("127.0.0.1,localhost", on["NO_PROXY"])
        assertTrue(P3Native.diagPath(state).readText()
            .contains("source=file"))
        // Non-loopback file URL is still rejected.
        cfg.writeText(
            "{\"enabled\":true," +
                "\"proxy_url\":\"http://example.com:8080\"}")
        val rejected = P3Native.sandboxEnv(emptyMap(), state)
        assertTrue(rejected["HTTPS_PROXY"] == null)
        // Explicit env still wins over the file.
        cfg.writeText(
            "{\"enabled\":true," +
                "\"proxy_url\":\"http://127.0.0.1:18080\"}")
        val envWins = P3Native.sandboxEnv(mapOf(
            P3Native.PROXY_PROBE_ENV to "1",
            P3Native.PROXY_URL_ENV to "http://127.0.0.1:19090"), state)
        assertEquals("http://127.0.0.1:19090", envWins["HTTPS_PROXY"])
    }

    @Test
    fun `single newline free huge line is capped while streaming`() {
        // Direct drain: 200k chars, no newline, cap 1000.
        val cap = P3Native.CappedText(1000)
        P3Native.drainCapped(
            "x".repeat(200_000).byteInputStream(), cap)
        assertEquals(199_000L, cap.droppedChars)
        assertTrue(cap.text().length < 1200)
        assertTrue(cap.text().contains("output truncated"))
        // Through runCapture with a real child emitting one long line.
        val sh = File("/bin/sh")
        if (!sh.canExecute()) return
        val state = tempDir()
        val env = mapOf("HOME" to state.path, "PATH" to "/usr/bin:/bin")
        val r = P3Native.runCapture(
            listOf(sh.path, "-c",
                "printf '%200000s' '' | tr ' ' x"),
            env, state, timeoutSeconds = 15, maxOutputChars = 1000)
        assertEquals(0, r.exitCode)
        assertTrue(r.droppedChars > 0)
        assertTrue(r.stdout.length < 1200)
        assertTrue(r.stdout.contains("output truncated"))
    }

    @Test
    fun `run capture caps output and timeout kills descendant tree`() {
        val sh = File("/bin/sh")
        if (!sh.canExecute()) return
        val state = tempDir()
        val env = mapOf("HOME" to state.path, "PATH" to "/usr/bin:/bin")
        val capped = P3Native.runCapture(
            listOf(sh.path, "-c",
                "i=0; while [ \$i -lt 200 ]; do echo 0123456789; " +
                    "i=\$((i+1)); done"),
            env, state, timeoutSeconds = 10, maxOutputChars = 100)
        assertEquals(0, capped.exitCode)
        assertTrue(capped.droppedChars > 0)
        assertTrue(capped.stdout.contains("output truncated"))
        assertTrue(P3Native.diagPath(state).readText()
            .contains("event=proc_exit"))
        // Timeout: background grandchild must not survive.
        val pidFile = File(state, "child.pid")
        try {
            P3Native.runCapture(
                listOf(sh.path, "-c",
                    "sleep 30 & echo \$! > ${pidFile.path}; wait"),
                env, state, timeoutSeconds = 1)
            error("expected timeout")
        } catch (e: P3Native.P3Error) {
            assertTrue(e.message!!.contains("timed out"))
            assertTrue(e.message!!.contains("killed descendants"))
        }
        val childPid = pidFile.readText().trim().toLong()
        var childGone = false
        repeat(40) {
            val stat = File("/proc/$childPid/stat")
            if (!stat.exists() ||
                stat.readText().substringAfterLast(')')
                    .trim().startsWith("Z")) {
                childGone = true
                return@repeat
            }
            Thread.sleep(100)
        }
        assertTrue(childGone)
        assertTrue(P3Native.diagPath(state).readText()
            .contains("event=proc_timeout"))
    }

    @Test
    fun `round3 identity response strict http and json`() {
        val id = "inst-123"
        fun raw(status: String, body: String,
                headers: String = "Content-Type: application/json"): String =
            "HTTP/1.1 $status\r\n$headers\r\n" +
                "Content-Length: ${body.toByteArray().size}\r\n\r\n" + body
        // Positive: matching instance id, chunked framing.
        assertTrue(P3Native.isOpencodeIdentityResponse(
            raw("200 OK",
                "{\"healthy\":true,\"instance_id\":\"$id\"}"), id))
        val chunkBody = "{\"healthy\":true,\"instance_id\":\"$id\"}"
        assertTrue(P3Native.isOpencodeIdentityResponse(
            "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\n" +
                "Transfer-Encoding: chunked\r\n\r\n" +
                "${chunkBody.length.toString(16)}\r\n$chunkBody\r\n" +
                "0\r\n\r\n", id))
        // Media-type parameters are fine; the type itself is exact.
        assertTrue(P3Native.isOpencodeIdentityResponse(
            raw("200 OK", "{\"healthy\":true,\"instance_id\":\"$id\"}",
                headers =
                    "Content-Type: application/json; charset=utf-8"),
            id))
        // Non-ASCII chunked body: chunk sizes count bytes, and a
        // chunk boundary may split a multi-byte UTF-8 sequence.
        val utf8Body = "{\"healthy\":true,\"instance_id\":\"$id\"," +
            "\"note\":\"中文健康\"}"
        val utf8Bytes = utf8Body.toByteArray(Charsets.UTF_8)
        assertTrue(P3Native.isOpencodeIdentityResponse(
            "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\n" +
                "Transfer-Encoding: chunked\r\n\r\n" +
                "${utf8Bytes.size.toString(16)}\r\n$utf8Body\r\n" +
                "0\r\n\r\n", id))
        fun chunk(bytes: ByteArray): ByteArray =
            "${bytes.size.toString(16)}\r\n"
                .toByteArray(Charsets.US_ASCII) + bytes +
                "\r\n".toByteArray(Charsets.US_ASCII)
        val splitAt = utf8Bytes.size - 4 // inside the last character
        val chunkedRaw =
            ("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\n" +
                "Transfer-Encoding: chunked\r\n\r\n")
                .toByteArray(Charsets.US_ASCII) +
                chunk(utf8Bytes.copyOfRange(0, splitAt)) +
                chunk(utf8Bytes.copyOfRange(splitAt, utf8Bytes.size)) +
                "0\r\n\r\n".toByteArray(Charsets.US_ASCII)
        assertTrue(P3Native.isOpencodeIdentityResponse(chunkedRaw, id))
        // Nested objects/arrays without duplicate keys pass.
        assertTrue(P3Native.isOpencodeIdentityResponse(
            raw("200 OK",
                "{\"healthy\":true,\"instance_id\":\"$id\"," +
                    "\"meta\":{\"a\":[1,{\"b\":\"x\\\"y\"}]}}"),
            id))
        // Negative: every loose shape the old substring probe passed.
        for (bad in listOf(
            raw("500 Internal Server Error",
                "{\"healthy\":true,\"instance_id\":\"$id\"}"),
            raw("404 Not Found", "{\"healthy\":true}"),
            raw("200 OK", "opencode healthy $id"),
            raw("200 OK", "{\"healthy\":\"true\"}"),
            raw("200 OK",
                "{\"healthy\":false,\"instance_id\":\"$id\"}"),
            raw("200 OK",
                "{\"healthy\":true,\"instance_id\":\"other\"}"),
            raw("200 OK", "{}"),
            raw("200 OK", "[]"),
            raw("200 OK", "{\"healthy\":true} trailing"),
            raw("200 OK", "{\"healthy\":true}",
                headers = "Content-Type: text/html"),
            // Missing or disguised Content-Type never passes.
            "HTTP/1.1 200 OK\r\nContent-Length: 16\r\n\r\n" +
                "{\"healthy\":true}",
            raw("200 OK", "{\"healthy\":true}",
                headers =
                    "Content-Type: text/plain; note=application/json"),
            raw("200 OK", "{\"healthy\":true}",
                headers = "Content-Type: application/jsonx"),
            "{\"healthy\":true,\"instance_id\":\"$id\"}",
            // Identity required: healthy alone / version shape,
            // missing id, conflicting id fields all reject.
            raw("200 OK", "{\"healthy\":true}"),
            raw("200 OK",
                "{\"healthy\":true,\"version\":\"2.5.1\"}"),
            raw("200 OK",
                "{\"healthy\":true,\"instance_id\":\"$id\"," +
                    "\"instanceId\":\"other\"}"),
            raw("200 OK",
                "{\"healthy\":true,\"instance_id\":123}"),
            // Duplicate JSON keys reject in either order: org.json
            // last-value-wins must not let a foreign id hide behind
            // a second matching member (or vice versa).
            raw("200 OK",
                "{\"healthy\":true,\"instance_id\":\"other\"," +
                    "\"instance_id\":\"$id\"}"),
            raw("200 OK",
                "{\"healthy\":true,\"instance_id\":\"$id\"," +
                    "\"instance_id\":\"other\"}"),
            raw("200 OK",
                "{\"healthy\":false,\"healthy\":true," +
                    "\"instance_id\":\"$id\"}"),
            raw("200 OK",
                "{\"healthy\":true,\"healthy\":false," +
                    "\"instance_id\":\"$id\"}"),
            // Escaped spelling of the same key still collides.
            raw("200 OK",
                "{\"healthy\":true,\"instance_id\":\"other\"," +
                    "\"instance\\u005fid\":\"$id\"}"),
            // Duplicates nested in objects/arrays reject too.
            raw("200 OK",
                "{\"healthy\":true,\"instance_id\":\"$id\"," +
                    "\"meta\":{\"a\":1,\"a\":2}}"),
            raw("200 OK",
                "{\"healthy\":true,\"instance_id\":\"$id\"," +
                    "\"meta\":[{\"a\":1,\"a\":1}]}"),
            // Framing must be complete and unambiguous.
            "HTTP/1.1 200 OK\r\n" +
                "Content-Type: application/json\r\n\r\n" +
                "{\"healthy\":true,\"instance_id\":\"$id\"}",
            raw("200 OK",
                "{\"healthy\":true,\"instance_id\":\"$id\"}") +
                "trailing",
            "HTTP/1.1 200 OK\r\n" +
                "Content-Type: application/json\r\n" +
                "Content-Type: application/json\r\n" +
                "Content-Length: 2\r\n\r\n{}",
            "HTTP/1.1 200 OK\r\n" +
                "Content-Type: application/json\r\n" +
                "Transfer-Encoding: chunked\r\n" +
                "Content-Length: 2\r\n\r\n0\r\n\r\n",
            "HTTP/1.1 200 OK\r\n" +
                "Content-Type: application/json\r\n" +
                "Transfer-Encoding: gzip, chunked\r\n\r\n" +
                "0\r\n\r\n",
            "HTTP/1.1 200 OK\r\n" +
                "Content-Type: application/json\r\n" +
                "Transfer-Encoding: chunkedx\r\n\r\n0\r\n\r\n",
            raw("200 OK",
                "{\"healthy\":true,\"instance_id\":\"$id\"}",
                headers =
                    "Content-Type: application/json; " +
                        "charset=iso-8859-1"),
            // Chunked: trailer/trailing/truncation strictness.
            "HTTP/1.1 200 OK\r\n" +
                "Content-Type: application/json\r\n" +
                "Transfer-Encoding: chunked\r\n\r\n" +
                "2\r\n{}\r\n0\r\n",
            "HTTP/1.1 200 OK\r\n" +
                "Content-Type: application/json\r\n" +
                "Transfer-Encoding: chunked\r\n\r\n" +
                "2\r\n{}\r\n0\r\n\r\nextra",
            "HTTP/1.1 200 OK\r\n" +
                "Content-Type: application/json\r\n" +
                "Transfer-Encoding: chunked\r\n\r\n" +
                "2\r\n{}\r\n0\r\nBadTrailer\r\n\r\n",
            "HTTP/1.1 200 OK\r\n" +
                "Content-Type: application/json\r\n" +
                "Transfer-Encoding: chunked\r\n\r\n" +
                "2\r\n{}\r\n0\r\nContent-Length: 2\r\n\r\n",
            "HTTP/1.1 200 OK\r\n" +
                "Content-Type: application/json\r\n" +
                "Transfer-Encoding: chunked\r\n\r\n" +
                "zz\r\n{}\r\n0\r\n\r\n",
            "HTTP/1.1 200 OK\r\n" +
                "Content-Type: application/json\r\n" +
                "Transfer-Encoding: chunked\r\n\r\n" +
                "fffffffff\r\n{}\r\n0\r\n\r\n",
        )) {
            assertFalse("must reject: $bad",
                P3Native.isOpencodeIdentityResponse(bad, id))
        }
    }


    @Test
    fun `round3 identity framing trailer cap and utf8 strict`() {
        val id = "inst-123"
        val body = "{\"healthy\":true,\"instance_id\":\"$id\"}"
        // Valid trailer + chunk extension pass.
        assertTrue(P3Native.isOpencodeIdentityResponse(
            "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\n" +
                "Transfer-Encoding: chunked\r\n\r\n" +
                "${body.length.toString(16)};ext=1\r\n$body\r\n" +
                "0\r\nX-Trace: abc\r\n\r\n", id))
        // Both id spellings agreeing pass; id without healthy passes.
        assertTrue(P3Native.isOpencodeIdentityResponse(
            "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\n" +
                "Content-Length: ${body.length}\r\n\r\n$body", id))
        // Oversize response rejects whole, never prefix-judged.
        val bigBody = "{\"healthy\":true,\"instance_id\":\"$id\"," +
            "\"pad\":\"" + "x".repeat(9000) + "\"}"
        assertFalse(P3Native.isOpencodeIdentityResponse(
            "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\n" +
                "Content-Length: ${bigBody.length}\r\n\r\n$bigBody",
            id))
        // Invalid UTF-8 in body rejects (no replacement decoding).
        val head = ("HTTP/1.1 200 OK\r\n" +
            "Content-Type: application/json\r\n").toByteArray()
        val badBody = ("{\"healthy\":true,\"instance_id\":\"$id\"," +
            "\"note\":\"").toByteArray() +
            byteArrayOf(0xC3.toByte(), 0x28) +
            "\"}".toByteArray()
        val rawBad = head +
            "Content-Length: ${badBody.size}\r\n\r\n".toByteArray() +
            badBody
        assertFalse(P3Native.isOpencodeIdentityResponse(rawBad, id))
        // LF-only framing and malformed header lines reject.
        assertFalse(P3Native.isOpencodeIdentityResponse(
            "HTTP/1.1 200 OK\nContent-Type: application/json\n" +
                "Content-Length: ${body.length}\n\n$body", id))
        assertFalse(P3Native.isOpencodeIdentityResponse(
            "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\n" +
                "BadHeaderLine\r\n" +
                "Content-Length: ${body.length}\r\n\r\n$body", id))
        assertFalse(P3Native.isOpencodeIdentityResponse(
            "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\n" +
                "Content-Length: ${body.length}\r\n" +
                "Content-Length: ${body.length}\r\n\r\n$body", id))
        // Chunked healthy-only (no identity) and duplicate
        // Transfer-Encoding reject as well.
        val healthyOnly = "{\"healthy\":true}"
        assertFalse(P3Native.isOpencodeIdentityResponse(
            "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\n" +
                "Transfer-Encoding: chunked\r\n\r\n" +
                "${healthyOnly.length.toString(16)}\r\n" +
                "$healthyOnly\r\n0\r\n\r\n", id))
        assertFalse(P3Native.isOpencodeIdentityResponse(
            "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\n" +
                "Transfer-Encoding: chunked\r\n" +
                "Transfer-Encoding: chunked\r\n\r\n0\r\n\r\n", id))
        // Duplicate identity key over chunked framing rejects too.
        val dupBody = "{\"healthy\":true,\"instance_id\":\"other\"," +
            "\"instance_id\":\"$id\"}"
        assertFalse(P3Native.isOpencodeIdentityResponse(
            "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\n" +
                "Transfer-Encoding: chunked\r\n\r\n" +
                "${dupBody.length.toString(16)}\r\n$dupBody\r\n" +
                "0\r\n\r\n", id))
    }

    @Test
    fun `round3 proxy url pure origin and diag redacted`() {
        for ((bad, reason) in listOf(
            "http://127.0.0.1:18080/path" to "proxy_url_has_path",
            "http://127.0.0.1:18080/?token=secret" to
                "proxy_url_has_query",
            "http://127.0.0.1:18080/#frag" to
                "proxy_url_has_fragment",
            "http://user:pass@127.0.0.1:18080" to
                "proxy_url_has_credentials",
        )) {
            val d = P3Native.proxyProbeDecision(mapOf(
                P3Native.PROXY_PROBE_ENV to "1",
                P3Native.PROXY_URL_ENV to bad))
            assertFalse("must reject $bad", d.enabled)
            assertEquals(reason, d.reason)
            assertEquals("", P3Native.proxyDiagValue(d))
        }
        // Bare origin (with or without trailing slash) normalizes.
        val ok = P3Native.proxyProbeDecision(mapOf(
            P3Native.PROXY_PROBE_ENV to "1",
            P3Native.PROXY_URL_ENV to "http://127.0.0.1:18080/"))
        assertTrue(ok.enabled)
        assertEquals("http://127.0.0.1:18080", ok.proxyUrl)
        assertEquals("http://127.0.0.1:18080",
            P3Native.proxyDiagValue(ok))
        // A token-bearing file URL never reaches diag.log.
        val state = tempDir()
        val cfg = P3Native.proxyProbeFile(state)
        cfg.parentFile.mkdirs()
        cfg.writeText(
            "{\"enabled\":true,\"proxy_url\":" +
                "\"http://127.0.0.1:18080/x?token=TOPSECRET\"}")
        val env = P3Native.sandboxEnv(emptyMap(), state)
        assertTrue(env["HTTPS_PROXY"] == null)
        val log = P3Native.diagPath(state).readText()
        assertFalse(log.contains("TOPSECRET"))
        assertFalse(log.contains("/x"))
        assertTrue(log.contains("reason=proxy_url_has_path"))
    }

    @Test
    fun `round3 persist failure and port alloc failure throw`() {
        // B: p3 is a regular file, so persist cannot mkdir/write.
        val blocked = tempDir()
        File(blocked, "p3").writeText("not a dir")
        try {
            P3Native.allocateOpencodePort(blocked, isFree = { true })
            error("expected persist failure")
        } catch (e: P3Native.P3Error) {
            assertTrue(e.message!!.contains("persist"))
        }
        // B+A: port file path is a directory, rename+copy both fail;
        // sandboxEnv must throw P3Error, not continue port-less.
        val state = tempDir()
        val portAsDir = P3Native.portFile(state)
        portAsDir.mkdirs()
        // Non-empty: an empty dir would be replaced by the copy
        // fallback (persist then genuinely succeeds).
        File(portAsDir, "keep").writeText("x")
        try {
            P3Native.sandboxEnv(emptyMap(), state)
            error("expected port allocation failure")
        } catch (e: P3Native.P3Error) {
            assertTrue(e.message!!.contains("persist"))
        }
        assertTrue(P3Native.diagPath(state).readText()
            .contains("event=port_alloc_failed"))
    }

    @Test
    fun `round3 diag tail is utf8 byte bounded`() {
        // Helper: tail starts at a line boundary, byte-bounded.
        val lines = (1..100).joinToString("\n") {
            "line$it-" + "界".repeat(20)
        } + "\n"
        val bytes = lines.toByteArray(Charsets.UTF_8)
        val tail = P3Native.diagTailBytes(bytes, 1000)
        assertTrue(tail.size <= 1000)
        val tailText = String(tail, Charsets.UTF_8)
        assertFalse(tailText.contains('\uFFFD'))
        assertTrue(tailText.startsWith("line"))
        // End to end: flooding with CJK keeps the file byte-bounded
        // with no split characters.
        val state = tempDir()
        repeat(600) {
            P3Native.appendDiag(state, "flood", mapOf(
                "i" to it, "pad" to "界".repeat(2000)))
        }
        assertTrue(P3Native.diagPath(state).length() <=
            P3Native.DIAG_LOG_MAX_BYTES + 4096)
        val log = P3Native.diagPath(state).readText()
        assertTrue(log.contains("diag truncated"))
        assertFalse(log.contains('\uFFFD'))
    }

    private fun sha256Hex(bytes: ByteArray): String =
        java.security.MessageDigest.getInstance("SHA-256")
            .digest(bytes).joinToString("") { "%02x".format(it) }

    /**
     * Raw HTTP/1.1 responder on loopback. The handler receives the
     * request index and Range header and returns the exact response
     * bytes; the socket then closes, so a handler may deliberately
     * truncate the body. Returns server to recorded Range headers.
     */
    private fun httpServer(
        handler: (Int, String?) -> ByteArray,
    ): Pair<java.net.ServerSocket, MutableList<String?>> {
        val server = java.net.ServerSocket(
            0, 50, java.net.InetAddress.getByName("127.0.0.1"))
        val ranges = java.util.Collections.synchronizedList(
            mutableListOf<String?>())
        kotlin.concurrent.thread(isDaemon = true) {
            var index = 0
            while (!server.isClosed) {
                try {
                    server.accept().use { socket ->
                        socket.soTimeout = 5000
                        val reader =
                            socket.getInputStream().bufferedReader()
                        var range: String? = null
                        while (true) {
                            val line = reader.readLine() ?: break
                            if (line.isEmpty()) break
                            if (line.startsWith("Range:", true)) {
                                range = line.substringAfter(':').trim()
                            }
                        }
                        ranges.add(range)
                        val response = handler(index++, range)
                        socket.getOutputStream().write(response)
                        socket.getOutputStream().flush()
                    }
                } catch (_: Exception) {
                    if (server.isClosed) break
                }
            }
        }
        return server to ranges
    }

    private fun httpResponse(
        status: String, headers: Map<String, String>, body: ByteArray,
    ): ByteArray {
        val head = buildString {
            append("HTTP/1.1 ").append(status).append("\r\n")
            for ((k, v) in headers) {
                append(k).append(": ").append(v).append("\r\n")
            }
            append("Connection: close\r\n\r\n")
        }
        return head.toByteArray(Charsets.US_ASCII) + body
    }

    @Test
    fun `download resumes partial after truncated stream`() {
        val payload = ByteArray(100_000) { (it % 251).toByte() }
        val (server, ranges) = httpServer { index, range ->
            if (index == 0) {
                // Full length promised, body cut at 40k then close:
                // the device ProtocolException/incomplete case.
                httpResponse("200 OK",
                    mapOf("Content-Length" to payload.size.toString()),
                    payload.copyOfRange(0, 40_000))
            } else {
                val start = range!!.removePrefix("bytes=")
                    .removeSuffix("-").toInt()
                httpResponse("206 Partial Content", mapOf(
                    "Content-Range" to
                        "bytes $start-${payload.size - 1}/${payload.size}",
                    "Content-Length" to
                        (payload.size - start).toString()),
                    payload.copyOfRange(start, payload.size))
            }
        }
        try {
            val state = tempDir()
            val dest = File(state, "p3/opencode.tar.gz")
            P3Native.downloadTarball(
                "http://127.0.0.1:${server.localPort}/opencode.tar.gz",
                dest, state, expectedSha256 = sha256Hex(payload),
                maxAttempts = 3, retryDelayMs = 1)
            assertTrue(dest.readBytes().contentEquals(payload))
            assertEquals(null, ranges[0])
            assertEquals("bytes=40000-", ranges[1])
            assertFalse(File(dest.path + ".tmp").exists())
        } finally {
            server.close()
        }
    }

    @Test
    fun `download restarts when range ignored and on sha mismatch`() {
        val payload = ByteArray(50_000) { (it % 241).toByte() }
        val wrong = ByteArray(payload.size) { 7 }
        val (server, ranges) = httpServer { index, _ ->
            // Always 200 full body (Range ignored); first body is
            // corrupt, so SHA-256 must reject it and retry clean.
            httpResponse("200 OK",
                mapOf("Content-Length" to payload.size.toString()),
                if (index == 0) wrong else payload)
        }
        try {
            val state = tempDir()
            val dest = File(state, "p3/opencode.tar.gz")
            dest.parentFile.mkdirs()
            File(dest.path + ".tmp").writeText("garbage")
            P3Native.downloadTarball(
                "http://127.0.0.1:${server.localPort}/opencode.tar.gz",
                dest, state, expectedSha256 = sha256Hex(payload),
                maxAttempts = 3, retryDelayMs = 1)
            assertTrue(dest.readBytes().contentEquals(payload))
            assertEquals("bytes=7-", ranges[0])
            // Corrupt file deleted: retry sends no Range.
            assertEquals(null, ranges[1])
        } finally {
            server.close()
        }
    }

    @Test
    fun `download stale partial on 416 restarts and failure status visible`() {
        val payload = ByteArray(30_000) { (it % 239).toByte() }
        val (server, ranges) = httpServer { index, _ ->
            if (index == 0) {
                httpResponse("416 Range Not Satisfiable", mapOf(
                    "Content-Range" to "bytes */${payload.size}",
                    "Content-Length" to "0"), ByteArray(0))
            } else {
                httpResponse("200 OK",
                    mapOf("Content-Length" to payload.size.toString()),
                    payload)
            }
        }
        try {
            val state = tempDir()
            val dest = File(state, "p3/opencode.tar.gz")
            dest.parentFile.mkdirs()
            // Stale partial longer than the real body.
            File(dest.path + ".tmp").writeBytes(ByteArray(payload.size + 5))
            P3Native.downloadTarball(
                "http://127.0.0.1:${server.localPort}/opencode.tar.gz",
                dest, state, expectedSha256 = sha256Hex(payload),
                maxAttempts = 3, retryDelayMs = 1)
            assertTrue(dest.readBytes().contentEquals(payload))
            assertEquals("bytes=${payload.size + 5}-", ranges[0])
            assertEquals(null, ranges[1])
        } finally {
            server.close()
        }
    }

    @Test
    fun `download failure leaves visible error status with resume bytes`() {
        val payload = ByteArray(60_000) { (it % 241).toByte() }
        val (server, _) = httpServer { _, _ ->
            httpResponse("200 OK",
                mapOf("Content-Length" to payload.size.toString()),
                payload.copyOfRange(0, 10_000))
        }
        try {
            val state = tempDir()
            val dest = File(state, "p3/opencode.tar.gz")
            try {
                P3Native.downloadTarball(
                    "http://127.0.0.1:${server.localPort}/opencode.tar.gz",
                    dest, state, expectedSha256 = sha256Hex(payload),
                    maxAttempts = 1, retryDelayMs = 1)
                error("expected download failure")
            } catch (_: P3Native.P3Error) {
            }
            val status = P3Native.readStatus(state)
            assertEquals("error", status.optString("state"))
            assertEquals("downloading", status.optString("phase"))
            assertEquals("download_incomplete",
                status.optString("error_code"))
            assertTrue(status.optBoolean("retryable"))
            assertEquals(10_000L, status.optLong("bytes_done"))
            assertTrue(status.optString("error").isNotEmpty())
            // Partial kept for the next resume.
            assertEquals(10_000L, File(dest.path + ".tmp").length())
        } finally {
            server.close()
        }
    }

    @Test
    fun `download rejects zero total 206 but accepts wildcard total`() {
        val payload = ByteArray(10) { it.toByte() }
        val (badServer, _) = httpServer { _, _ ->
            httpResponse("206 Partial Content", mapOf(
                "Content-Range" to "bytes 0-9/0",
                "Content-Length" to payload.size.toString()),
                payload)
        }
        try {
            val state = tempDir()
            val dest = File(state, "p3/opencode.tar.gz")
            try {
                P3Native.downloadTarball(
                    "http://127.0.0.1:${badServer.localPort}/opencode.tar.gz",
                    dest, state, expectedSha256 = sha256Hex(payload),
                    maxAttempts = 1, retryDelayMs = 1)
                error("expected zero-total Content-Range rejection")
            } catch (e: P3Native.P3Error) {
                assertTrue(e.message!!.contains("bad Content-Range"))
            }
            // Rejected before opening the partial: nothing accepted
            // or written to disk, and the failure stays visible.
            assertFalse(dest.exists())
            assertFalse(File(dest.path + ".tmp").exists())
            val status = P3Native.readStatus(state)
            assertEquals("error", status.optString("state"))
            assertEquals("download_range",
                status.optString("error_code"))
            assertEquals(0L, status.optLong("bytes_done"))
        } finally {
            badServer.close()
        }

        val (wildcardServer, _) = httpServer { _, _ ->
            httpResponse("206 Partial Content", mapOf(
                "Content-Range" to "bytes 0-9/*",
                "Content-Length" to payload.size.toString()),
                payload)
        }
        try {
            val state = tempDir()
            val dest = File(state, "p3/opencode.tar.gz")
            P3Native.downloadTarball(
                "http://127.0.0.1:${wildcardServer.localPort}/opencode.tar.gz",
                dest, state, expectedSha256 = sha256Hex(payload),
                maxAttempts = 1, retryDelayMs = 1)
            assertTrue(dest.readBytes().contentEquals(payload))
        } finally {
            wildcardServer.close()
        }
    }

    @Test
    fun `install state machine rejects unknown state and classifies errors`() {
        assertTrue(P3Native.isInstallState("downloading"))
        assertFalse(P3Native.isInstallState("bogus"))
        assertEquals("hash_mismatch", P3Native.installErrorCode(
            "opencode tarball sha256 mismatch: got x want y"))
        assertEquals("download_http", P3Native.installErrorCode(
            "download HTTP 404 for url"))
        assertEquals("download_range", P3Native.installErrorCode(
            "download stale partial: 9 bytes"))
        assertEquals("install_failed",
            P3Native.installErrorCode("something else"))
        val state = tempDir()
        try {
            P3Native.writeStatus(state, "bogus")
            error("expected unknown state rejection")
        } catch (_: IllegalArgumentException) {
        }
    }
}
