package wherevercode.agent.core.hand

import java.io.BufferedReader
import java.io.File
import java.io.InputStream
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import java.util.zip.GZIPInputStream
import org.json.JSONArray
import org.json.JSONObject

/**
 * P3 native hosting: Kotlin port of the former embedded-Python
 * p3_opencode.py. Makes the musl opencode binary runnable inside the
 * App sandbox via the bundled Alpine loader + execshim, and proves it
 * with a real ACP initialize handshake before reporting available.
 *
 * Layout under the Hand state dir (unchanged from the Python era, so
 * existing installs keep working):
 *   <state>/p3/lib/{ld-musl-aarch64.so.1,libstdc++.so.6,libgcc_s.so.1,execshim.so}
 *   <state>/p3/opencode          (downloaded/imported binary)
 *   <state>/p3/bin/opencode      (wrapper discovered by Hand)
 *   <state>/p3/work         (small ACP project/cwd; no binary/xdg/tmp inside)
 *   <state>/p3-status.json       (UI status, atomic writes)
 *   <state>/p3/acp-probe.log     (last ACP probe evidence, full text)
 *   <state>/p3/diag.log          (hosting diagnostics, capped)
 *   <state>/p3/opencode-port.json (allocated sandbox port + instance id)
 *
 * Every file is size- and SHA-256-checked; a zero-byte or mismatched
 * file is rejected loudly (the exact failure that once produced
 * exit-0 zero output on device).
 */
object P3Native {
    const val OPENCODE_VERSION = "2.5.1"
    const val OPENCODE_URL =
        "https://github.com/anomalyco/opencode/releases/download/" +
            "v$OPENCODE_VERSION/opencode-linux-arm64-musl.tar.gz"
    const val OPENCODE_TARBALL_SHA256 =
        "befa94dd732dbb13cfc10c01bb5c84cba25885ee82b4fa8edf656d6958ff96d7"
    /** Hard cap so a bad mirror/redirect cannot fill the sandbox. */
    const val OPENCODE_TARBALL_MAX_BYTES = 512L * 1024 * 1024

    val SHIM_FILES = listOf(
        "ld-musl-aarch64.so.1", "libstdc++.so.6", "libgcc_s.so.1", "execshim.so",
    )
    val SHIM_SHA256 = mapOf(
        "ld-musl-aarch64.so.1" to
            "44647d7cfa8cceb2ed06ff43b8bcde6c2e6a960ae4d1ca25f010d5b4f4bfe870",
        "libstdc++.so.6" to
            "b626ff6f60950cddabc0c71ee4c92fb09a15f6874802fd37f4515696752dbfb9",
        "libgcc_s.so.1" to
            "69c45f16064b7b61b9a3d64c37395d13368a8fe719745d49e9508ec650fea971",
        // LD_PRELOAD spawn-rewrite shim (android/p3-execshim/execshim.c):
        // without it opencode's ACP private-server re-exec is
        // [loader, "serve", ...] and exits before readiness.
        "execshim.so" to
            "1ed4eeeeb6160f27070e4ce27a65050783c7cf83be3e8f0bf2dca0313745577b",
    )

    class P3Error(message: String) : RuntimeException(message)

    fun statusPath(stateDir: File): File = File(stateDir, "p3-status.json")

    /** Path of the small opencode work dir (not created by this call). */
    fun workPath(stateDir: File): File = File(stateDir, "p3/work")

    /**
     * The one small working directory for opencode ACP runs. The state
     * dir also holds the p3 binary, xdg and tmp trees; using it as the
     * ACP project cwd makes opencode scan all of that. The work dir
     * is a sibling leaf under p3/ and contains none of those trees.
     * Creation failure is a real error, never a silent fallback to
     * the big state dir.
     */
    fun workDir(stateDir: File): File {
        val work = workPath(stateDir)
        if (work.exists() && !work.isDirectory) {
            throw P3Error(
                "opencode work dir is not a directory: ${work.path}")
        }
        if (!work.isDirectory && !work.mkdirs() &&
            !work.isDirectory) {
            throw P3Error(
                "opencode work dir create failed: ${work.path}")
        }
        return work
    }

    /**
     * Resolve the folder an opencode run actually executes in: no
     * folder, or the default state dir, maps to the small work dir;
     * any explicitly authorized project folder is preserved as-is.
     */
    fun resolveRunFolder(stateDir: File, folder: File?): File {
        if (folder == null) return workDir(stateDir)
        return if (folder.canonicalPath == stateDir.canonicalPath) {
            workDir(stateDir)
        } else {
            folder
        }
    }

    /** Install lifecycle states persisted in p3-status.json. */
    val INSTALL_STATES = setOf(
        "absent", "preparing", "importing", "downloading",
        "verifying", "extracting", "ready", "error")

    /** True when [state] is a known install state. */
    fun isInstallState(state: String): Boolean = state in INSTALL_STATES

    /**
     * Classify a failure for the UI: stable [code], whether a retry
     * can heal it, and the phase it came from. Unknown failures stay
     * visible as `install_failed`, never swallowed.
     */
    fun installErrorCode(message: String): String = when {
        message.contains("sha256 mismatch") -> "hash_mismatch"
        message.contains("download HTTP") -> "download_http"
        message.contains("download incomplete") ||
            message.contains("unexpected end of stream") ->
            "download_incomplete"
        message.contains("Content-Range") ||
            message.contains("resume offset") ||
            message.contains("stale partial") -> "download_range"
        message.contains("download too large") -> "download_too_large"
        message.contains("download") -> "download_failed"
        message.contains("tarball") || message.contains("extract") ->
            "extract_failed"
        else -> "install_failed"
    }

    fun writeStatus(stateDir: File, state: String, fields: JSONObject = JSONObject()): JSONObject {
        require(isInstallState(state)) { "unknown install state: $state" }
        val previous = readStatus(stateDir)
        val previousState = previous.optString("state", "absent")
        stateDir.mkdirs()
        val payload = JSONObject()
            .put("state", state)
            .put("version", OPENCODE_VERSION)
            .put("updated_at", System.currentTimeMillis() / 1000)
            .put("error", "")
            .put("phase", if (state == "error")
                previous.optString("phase",
                    previousState.takeIf { it != "error" } ?: "")
                else state)
            .put("previous_state", previousState)
        val keys = fields.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            payload.put(k, fields.get(k))
        }
        val tmp = File(statusPath(stateDir).path + ".tmp")
        tmp.writeText(payload.toString())
        check(tmp.renameTo(statusPath(stateDir))) { "p3 status rename failed" }
        if (previousState != state) {
            appendDiag(stateDir, "status_transition", mapOf(
                "from" to previousState, "to" to state))
        }
        return payload
    }

    fun readStatus(stateDir: File): JSONObject = try {
        JSONObject(statusPath(stateDir).readText())
    } catch (_: Exception) {
        JSONObject().put("state", "absent").put("error", "")
    }

    // ---- Sandbox diagnostics / port / proxy probe (20261223) ----
    // First step of the sandbox-opencode repair: evidence on disk
    // before any behaviour change is claimed. Nothing here proves
    // the sandbox opencode can reach the network; the B-route proxy
    // probe is default-off and must be verified on a real device.

    /** Container (Termux) opencode owns this port on K70; never reuse. */
    const val RESERVED_CONTAINER_PORT = 49374
    const val SANDBOX_PORT_RANGE_START = 49375
    const val SANDBOX_PORT_RANGE_END = 49474
    const val DIAG_LOG_MAX_BYTES = 256 * 1024
    const val PROC_OUTPUT_MAX_CHARS = 256_000
    const val PROXY_PROBE_ENV = "P3_PROXY_PROBE"
    const val PROXY_URL_ENV = "P3_PROXY_URL"
    /** App-reachable proxy-probe switch: <state>/p3/proxy-probe.json. */
    const val PROXY_PROBE_FILE = "p3/proxy-probe.json"

    fun diagPath(stateDir: File): File = File(stateDir, "p3/diag.log")

    /** App pid via /proc/self (no Android API dependency); -1 unknown. */
    fun appPid(): Long = try {
        File("/proc/self").canonicalFile.name.toLongOrNull() ?: -1L
    } catch (_: Exception) {
        -1L
    }

    /** One sanitized diag line; values never carry raw newlines. */
    fun diagLine(
        event: String,
        fields: Map<String, Any?> = emptyMap(),
        epochMs: Long = System.currentTimeMillis(),
        pid: Long = appPid(),
    ): String {
        fun clean(v: Any?): String = v.toString()
            .replace('\n', ' ').replace('\r', ' ')
            .take(500)
        val sb = StringBuilder()
        sb.append(epochMs).append(" pid=").append(pid)
            .append(" event=").append(clean(event))
        for ((k, v) in fields) {
            sb.append(' ').append(clean(k)).append('=').append(clean(v))
        }
        return sb.toString()
    }

    /**
     * Last [maxBytes] bytes of [bytes], cut at a line boundary so a
     * multi-byte UTF-8 sequence is never split: the partial first
     * line (which may start mid-character) is dropped entirely.
     * Byte-accurate: a char-count tail would keep up to 3x the byte
     * budget for CJK text and could start inside a character.
     */
    fun diagTailBytes(bytes: ByteArray, maxBytes: Int): ByteArray {
        if (bytes.size <= maxBytes) return bytes
        val start = bytes.size - maxBytes
        var cut = start
        while (cut < bytes.size && bytes[cut] != '\n'.code.toByte()) cut++
        if (cut < bytes.size) return bytes.copyOfRange(cut + 1, bytes.size)
        // No newline in the tail window: skip UTF-8 continuation
        // bytes so the kept tail starts on a character boundary.
        var i = start
        while (i < bytes.size &&
            (bytes[i].toInt() and 0xC0) == 0x80) i++
        return bytes.copyOfRange(i, bytes.size)
    }

    /**
     * Append one diag line to <state>/p3/diag.log, trimming the head
     * past [DIAG_LOG_MAX_BYTES] by UTF-8 bytes (see [diagTailBytes]).
     * Fail-soft: diagnostics must never break hosting, so IO errors
     * are swallowed after one attempt.
     */
    @Synchronized
    fun appendDiag(
        stateDir: File,
        event: String,
        fields: Map<String, Any?> = emptyMap(),
    ) {
        try {
            val log = diagPath(stateDir)
            log.parentFile?.mkdirs()
            log.appendText(diagLine(event, fields) + "\n")
            if (log.length() > DIAG_LOG_MAX_BYTES) {
                val tail = diagTailBytes(
                    log.readBytes(), DIAG_LOG_MAX_BYTES / 2)
                log.outputStream().use { out ->
                    out.write(
                        "[diag truncated, head dropped]\n"
                            .toByteArray(Charsets.UTF_8))
                    out.write(tail)
                }
            }
        } catch (_: Exception) {
            // Diagnostics are evidence, not a hosting dependency.
        }
    }

    /** Signal name for a 128+signal exit code, else null. */
    fun exitSignalName(exitCode: Int): String? {
        if (exitCode <= 128 || exitCode > 192) return null
        return when (exitCode - 128) {
            1 -> "SIGHUP"; 2 -> "SIGINT"; 3 -> "SIGQUIT"
            4 -> "SIGILL"; 6 -> "SIGABRT"; 7 -> "SIGBUS"
            8 -> "SIGFPE"; 9 -> "SIGKILL"; 11 -> "SIGSEGV"
            13 -> "SIGPIPE"; 15 -> "SIGTERM"
            else -> "SIG${exitCode - 128}"
        }
    }

    /** Human exit description: code plus signal when 128+signal. */
    fun describeExit(exitCode: Int): String {
        val sig = exitSignalName(exitCode)
        return if (sig != null) "exit=$exitCode signal=$sig"
        else "exit=$exitCode"
    }

    /** Pid of a child process via reflection; -1 when unavailable. */
    fun processPid(proc: Process): Long = try {
        val m = proc.javaClass.getMethod("pid")
        (m.invoke(proc) as Number).toLong()
    } catch (_: Exception) {
        Regex("""pid=(\d+)""").find(proc.toString())
            ?.groupValues?.get(1)?.toLongOrNull() ?: -1L
    }

    /** Parse ppid from /proc/<pid>/stat content; -1 when malformed. */
    fun parseProcStatPpid(stat: String): Long {
        // comm may contain spaces/parens: fields after the last ')'.
        val close = stat.lastIndexOf(')')
        if (close < 0) return -1L
        val rest = stat.substring(close + 1).trim().split(Regex("\\s+"))
        // rest[0]=state, rest[1]=ppid
        return rest.getOrNull(1)?.toLongOrNull() ?: -1L
    }

    /** All descendants of [root] in [ppidByPid], deepest first. */
    fun descendantPids(root: Long, ppidByPid: Map<Long, Long>): List<Long> {
        val children = HashMap<Long, MutableList<Long>>()
        for ((pid, ppid) in ppidByPid) {
            children.getOrPut(ppid) { mutableListOf() }.add(pid)
        }
        val out = mutableListOf<Long>()
        fun walk(pid: Long) {
            for (child in children[pid].orEmpty()) {
                walk(child)
                out.add(child)
            }
        }
        walk(root)
        return out
    }

    /** Snapshot pid->ppid from /proc; empty when unreadable. */
    fun readPpidMap(procRoot: File = File("/proc")): Map<Long, Long> {
        val map = HashMap<Long, Long>()
        try {
            procRoot.listFiles()?.forEach { dir ->
                val pid = dir.name.toLongOrNull() ?: return@forEach
                try {
                    val ppid = parseProcStatPpid(
                        File(dir, "stat").readText())
                    if (ppid >= 0) map[pid] = ppid
                } catch (_: Exception) { }
            }
        } catch (_: Exception) { }
        return map
    }

    /**
     * Kill [proc] and its whole descendant tree (timeout path only:
     * a shell that daemonized a service and exited normally must not
     * have that service killed). Descendants are snapshotted before
     * the root dies, then SIGKILLed deepest-first via /system/bin/kill
     * (fallback: kill on PATH). Returns descendant pids signalled.
     */
    fun killProcessTree(proc: Process): List<Long> {
        val rootPid = processPid(proc)
        val descendants = if (rootPid > 0) {
            descendantPids(rootPid, readPpidMap())
        } else {
            emptyList()
        }
        if (descendants.isNotEmpty()) {
            for (kill in listOf("/system/bin/kill", "kill")) {
                try {
                    val p = ProcessBuilder(
                        listOf(kill, "-9") +
                            descendants.map { it.toString() })
                        .redirectErrorStream(true).start()
                    p.waitFor(2, TimeUnit.SECONDS)
                    break
                } catch (_: Exception) {
                    // Try the next kill location.
                }
            }
        }
        try { proc.destroyForcibly() } catch (_: Exception) { }
        return descendants
    }

    /** Bounded text accumulator: keeps head, counts dropped chars. */
    class CappedText(private val maxChars: Int) {
        private val buf = StringBuilder()
        var droppedChars: Long = 0L
            private set

        @Synchronized
        fun appendLine(line: String) {
            val text = line + "\n"
            val room = maxChars - buf.length
            if (room <= 0) {
                droppedChars += text.length
            } else if (text.length <= room) {
                buf.append(text)
            } else {
                buf.append(text.substring(0, room))
                droppedChars += text.length - room
            }
        }

        /**
         * Append one streamed chunk, keeping at most [maxChars] total.
         * The chunk is a fixed-size read buffer, so a single line with
         * no newline can never be materialised whole in memory: the
         * cap is enforced as bytes arrive, not after a line is read.
         */
        @Synchronized
        fun appendChunk(chunk: CharArray, count: Int) {
            if (count <= 0) return
            val room = maxChars - buf.length
            if (room <= 0) {
                droppedChars += count
            } else if (count <= room) {
                buf.append(chunk, 0, count)
            } else {
                buf.append(chunk, 0, room)
                droppedChars += count - room
            }
        }

        @Synchronized
        fun text(): String = if (droppedChars > 0) {
            buf.toString() +
                "[output truncated: $droppedChars chars dropped, " +
                "cap $maxChars]\n"
        } else {
            buf.toString()
        }
    }

    /**
     * Drain [input] into [out] in fixed 8K-char chunks. Never reads a
     * whole line: a newline-free multi-MB line is capped chunk by
     * chunk instead of being loaded into memory first (OOM guard).
     */
    fun drainCapped(input: InputStream, out: CappedText) {
        val reader = InputStreamReader(input, Charsets.UTF_8)
        val chunk = CharArray(8192)
        while (true) {
            val n = reader.read(chunk)
            if (n < 0) break
            out.appendChunk(chunk, n)
        }
    }

    data class ProxyProbeDecision(
        val enabled: Boolean,
        val proxyUrl: String?,
        val reason: String,
        val source: String = "env",
    )

    fun proxyProbeFile(stateDir: File): File =
        File(stateDir, PROXY_PROBE_FILE)

    /**
     * Proxy-probe settings from the App-reachable config file
     * <state>/p3/proxy-probe.json, e.g.
     * {"enabled": true, "proxy_url": "http://127.0.0.1:18080"}
     * (the P3_PROXY_PROBE / P3_PROXY_URL key spellings are also
     * accepted). This is the on-device switch: sandboxEnv runs before
     * any Shell command, so variables set inside a Shell command can
     * never reach the probe decision; writing this file from the
     * Shell (HOME is the state dir) and re-running can. Missing or
     * corrupt file means no file settings (probe stays default-off).
     */
    fun proxyProbeFileEnv(stateDir: File): Map<String, String> {
        val file = proxyProbeFile(stateDir)
        if (!file.isFile) return emptyMap()
        return try {
            val obj = JSONObject(file.readText())
            val out = mutableMapOf<String, String>()
            val enabled = when {
                obj.has("enabled") -> obj.optBoolean("enabled", false)
                obj.optString(PROXY_PROBE_ENV) == "1" -> true
                else -> false
            }
            if (enabled) out[PROXY_PROBE_ENV] = "1"
            val url = obj.optString("proxy_url")
                .ifBlank { obj.optString(PROXY_URL_ENV) }
            if (url.isNotBlank()) out[PROXY_URL_ENV] = url
            out
        } catch (_: Exception) {
            emptyMap()
        }
    }

    /**
     * B-route proxy probe decision (default OFF). Enabled only when
     * P3_PROXY_PROBE=1 and P3_PROXY_URL is a credential-free loopback
     * http URL (the App-local proxy). Anything else stays off with a
     * reason; whether sandbox opencode/pair honours proxy env at all
     * is unverified until real-device testing.
     */
    fun proxyProbeDecision(env: Map<String, String>): ProxyProbeDecision {
        if (env[PROXY_PROBE_ENV] != "1") {
            return ProxyProbeDecision(false, null, "probe_off_default")
        }
        val url = env[PROXY_URL_ENV]?.trim().orEmpty()
        if (url.isEmpty()) {
            return ProxyProbeDecision(false, null, "proxy_url_missing")
        }
        val parsed = try { URL(url) } catch (_: Exception) { null }
            ?: return ProxyProbeDecision(false, null, "proxy_url_invalid")
        if (parsed.protocol != "http") {
            return ProxyProbeDecision(false, null, "proxy_url_not_http")
        }
        if (!parsed.userInfo.isNullOrEmpty()) {
            return ProxyProbeDecision(
                false, null, "proxy_url_has_credentials")
        }
        val host = parsed.host.orEmpty()
        if (host != "127.0.0.1" && host != "localhost" && host != "::1") {
            return ProxyProbeDecision(false, null, "proxy_url_not_loopback")
        }
        if (parsed.port !in 1..65535) {
            return ProxyProbeDecision(false, null, "proxy_url_no_port")
        }
        // Pure origin only: a path/query/fragment can carry a token
        // and is meaningless for a proxy origin; reject, never strip
        // silently. A bare "/" is the origin itself.
        val path = parsed.path.orEmpty()
        if (path.isNotEmpty() && path != "/") {
            return ProxyProbeDecision(false, null, "proxy_url_has_path")
        }
        if (parsed.query != null) {
            return ProxyProbeDecision(false, null, "proxy_url_has_query")
        }
        if (parsed.ref != null) {
            return ProxyProbeDecision(
                false, null, "proxy_url_has_fragment")
        }
        val hostPart = if (host.contains(':')) "[$host]" else host
        return ProxyProbeDecision(
            true, "http://$hostPart:${parsed.port}",
            "probe_on_loopback")
    }

    /**
     * Diag-safe proxy value: scheme://host:port origin only, never
     * userinfo/path/query/fragment, so diag.log can never carry a
     * credential or token from a configured proxy URL.
     */
    fun proxyDiagValue(decision: ProxyProbeDecision): String {
        val url = decision.proxyUrl ?: return ""
        val parsed = try { URL(url) } catch (_: Exception) {
            return ""
        }
        val host = parsed.host.orEmpty()
        if (host.isEmpty() || parsed.port !in 1..65535) return ""
        val hostPart = if (host.contains(':')) "[$host]" else host
        return "${parsed.protocol}://$hostPart:${parsed.port}"
    }

    /**
     * Apply the proxy probe to a sandbox env copy: probe on sets
     * HTTP(S)_PROXY (both cases) + NO_PROXY loopback; probe off
     * strips inherited proxy vars so the default really is direct.
     */
    fun applyProxyProbe(
        env: MutableMap<String, String>,
        stateDir: File? = null,
    ): ProxyProbeDecision {
        // Explicit env wins; the config file only fills gaps, so the
        // on-device file switch works when no env was injected.
        val fileEnv = stateDir?.let { proxyProbeFileEnv(it) }
            ?: emptyMap()
        val effective = fileEnv + env
        val fromFile = env[PROXY_PROBE_ENV] != "1" &&
            fileEnv[PROXY_PROBE_ENV] == "1"
        val raw = proxyProbeDecision(effective)
        val decision = if (fromFile) {
            raw.copy(source = "file")
        } else {
            raw
        }
        val proxyKeys = listOf(
            "HTTPS_PROXY", "HTTP_PROXY", "https_proxy", "http_proxy",
            "NO_PROXY", "no_proxy")
        if (!decision.enabled) {
            proxyKeys.forEach { env.remove(it) }
            return decision
        }
        env["HTTPS_PROXY"] = decision.proxyUrl!!
        env["HTTP_PROXY"] = decision.proxyUrl
        env["https_proxy"] = decision.proxyUrl
        env["http_proxy"] = decision.proxyUrl
        env["NO_PROXY"] = "127.0.0.1,localhost"
        env["no_proxy"] = "127.0.0.1,localhost"
        return decision
    }

    /** Hard cap for an identity-probe response; over-cap rejects. */
    const val IDENTITY_RESPONSE_MAX_BYTES = 8192

    data class PortAllocation(
        val port: Int,
        val instanceId: String,
        val reusedPersisted: Boolean,
        val identityVerified: Boolean,
    )

    fun portFile(stateDir: File): File =
        File(stateDir, "p3/opencode-port.json")

    /** True when nothing listens on 127.0.0.1:[port] right now. */
    fun isLoopbackPortFree(port: Int): Boolean = try {
        java.net.ServerSocket(
            port, 1, java.net.InetAddress.getByName("127.0.0.1"))
            .use { true }
    } catch (_: Exception) {
        false
    }

    /**
     * Allocate the sandbox opencode port: persisted under
     * <state>/p3/opencode-port.json with a stable instance id,
     * always avoiding the container port 49374. A persisted port
     * that is free is reused; an occupied persisted port is reused
     * only when [identityProbe] proves the listener is our own
     * instance (response carries our instance id), otherwise the
     * next free ports in range are tried and persisted. Exhausting
     * the range is a loud P3Error, never a silent fallback to 49374.
     * Note the free-check is inherently racy (TOCTOU): the caller
     * must still handle bind failure on the real device.
     */
    /**
     * Real identity probe for an occupied persisted port: bounded
     * HTTP GET /global/health on loopback, capped read. True only
     * when the listener answers like our sandbox opencode instance
     * (carries our instance id, or an opencode health payload).
     * Anything else (refused, timeout, foreign service) is false, so
     * allocation moves on instead of pointing env at a stranger.
     * Whether the real serve echoes the instance id is a device
     * probe item; the health shape is the fallback evidence.
     */
    /**
     * Strict identity verdict for a raw /global/health response:
     * HTTP 200 only, a required application/json media type, and
     * a body that is exactly one JSON object under complete,
     * unambiguous framing (exactly one of strict chunked or an
     * exact Content-Length; no duplicate/conflicting framing
     * headers, no trailing bytes). An instance id field
     * (instance_id or instanceId) is REQUIRED and every such
     * field present must equal [instanceId] exactly: healthy=true
     * alone never proves ownership, because any local service can
     * answer that. `healthy` when present must be boolean true.
     * Duplicate JSON object keys at any depth reject before
     * parsing, so last-value-wins cannot smuggle a foreign id
     * past the check behind a second, matching member.
     * Responses over the 8192-byte probe cap are rejected whole,
     * never judged on a truncated prefix.
     */
    fun isOpencodeIdentityResponse(
        raw: String,
        instanceId: String,
    ): Boolean = isOpencodeIdentityResponse(
        raw.toByteArray(Charsets.UTF_8), instanceId)

    fun isOpencodeIdentityResponse(
        raw: ByteArray,
        instanceId: String,
    ): Boolean {
        if (instanceId.isBlank() || raw.size > IDENTITY_RESPONSE_MAX_BYTES) {
            return false
        }
        // Framing (header split, chunk sizes, Content-Length) is
        // byte-counted, so the verdict walks the raw socket bytes
        // and only decodes the final body as UTF-8 JSON text.
        // Only CRLF framing is accepted; LF-only is malformed here.
        val sep = indexOfBytes(raw, byteArrayOf(13, 10, 13, 10))
        if (sep < 0) return false
        val headBytes = raw.copyOfRange(0, sep)
        // Header block must be printable ASCII plus CRLF/TAB:
        // control bytes (including a bare LF) are malformed.
        for (i in headBytes.indices) {
            val c = headBytes[i].toInt() and 0xff
            if (c == 10 && (i == 0 ||
                    headBytes[i - 1] != 13.toByte())) return false
            if (c == 13 && (i + 1 >= headBytes.size ||
                    headBytes[i + 1] != 10.toByte())) return false
            if ((c < 32 && c != 13 && c != 10 && c != 9) || c > 126) {
                return false
            }
        }
        val head = String(headBytes, Charsets.US_ASCII)
        var bodyBytes = raw.copyOfRange(sep + 4, raw.size)
        val lines = head.split("\r\n")
        val status = lines.firstOrNull().orEmpty()
        if (!Regex("""HTTP/1\.[01] 200( [ -~]*)?""").matches(status)) {
            return false
        }
        // Collect every header occurrence: duplicates of framing /
        // identity headers are ambiguous and rejected below, and a
        // malformed header line (no colon, empty name, obs-fold)
        // rejects the whole response instead of being skipped.
        val headers = mutableMapOf<String, MutableList<String>>()
        for (line in lines.drop(1)) {
            if (line.isEmpty() || line[0] == ' ' || line[0] == '\t') {
                return false
            }
            val colon = line.indexOf(':')
            if (colon <= 0) return false
            val name = line.substring(0, colon)
            if (!Regex("[!#\$%&'*+.^_`|~0-9A-Za-z-]+").matches(name)) {
                return false
            }
            val value = line.substring(colon + 1).trim()
            headers.getOrPut(name.lowercase()) { mutableListOf() }
                .add(value)
        }
        fun single(name: String): String? {
            val values = headers[name] ?: return null
            return if (values.size == 1) values[0] else null
        }
        if (listOf("content-type", "content-length",
                "transfer-encoding").any {
                (headers[it]?.size ?: 0) > 1 }) {
            return false
        }
        // Content-Type is required and its media type (before any
        // parameters) must be exactly application/json: a missing
        // header or a disguised value such as
        // "text/plain; note=application/json" never passes. A
        // declared charset, when present, must be UTF-8.
        val contentType = single("content-type") ?: return false
        val ctParts = contentType.split(';').map { it.trim() }
        if (ctParts.firstOrNull()?.lowercase() != "application/json") {
            return false
        }
        for (param in ctParts.drop(1)) {
            val eq = param.indexOf('=')
            if (eq <= 0) return false
            val pName = param.substring(0, eq).trim().lowercase()
            val pValue = param.substring(eq + 1).trim()
                .trim('"').lowercase()
            if (pName == "charset" && pValue != "utf-8") return false
        }
        // Exactly one complete framing: strict chunked XOR an
        // exact Content-Length. Transfer-Encoding must be the
        // single token "chunked" (gzip etc. is not decoded, and
        // "gzip, chunked" must not be read as plain chunked);
        // TE together with Content-Length is a smuggling shape.
        // No framing header at all means completeness is unproven
        // (close-delimited), so it is rejected too.
        val transferEncoding = single("transfer-encoding")
        val contentLength = single("content-length")
        if (transferEncoding != null && contentLength != null) {
            return false
        }
        if (transferEncoding != null) {
            val tokens = transferEncoding.split(',')
                .map { it.trim().lowercase() }
            if (tokens != listOf("chunked")) return false
            bodyBytes = decodeChunked(bodyBytes) ?: return false
        } else if (contentLength != null) {
            if (!Regex("[0-9]+").matches(contentLength)) return false
            val declared = contentLength.toLongOrNull() ?: return false
            // Exact length: short is truncated, long is trailing
            // data; neither may be judged as the identity body.
            if (declared != bodyBytes.size.toLong()) return false
        } else {
            return false
        }
        // Strict UTF-8: malformed sequences reject instead of
        // being replacement-char decoded into a passing body.
        val body = try {
            Charsets.UTF_8.newDecoder()
                .onMalformedInput(
                    java.nio.charset.CodingErrorAction.REPORT)
                .onUnmappableCharacter(
                    java.nio.charset.CodingErrorAction.REPORT)
                .decode(java.nio.ByteBuffer.wrap(bodyBytes))
                .toString()
        } catch (_: Exception) {
            return false
        }
        if (!DuplicateKeyScanner(body).scan()) return false
        val obj = try {
            val tokener = org.json.JSONTokener(body.trim())
            val value = tokener.nextValue()
            if (tokener.nextClean().code != 0) return false
            value as? JSONObject ?: return false
        } catch (_: Exception) {
            return false
        }
        if (obj.has("healthy") && obj.opt("healthy") != true) {
            return false
        }
        // Identity is required: at least one id field, and every
        // id field present must be a string exactly equal to our
        // instance id. healthy=true with no id (another local
        // service), a mismatched id, or conflicting id fields all
        // reject; the port then moves on instead of adopting a
        // stranger. If the real serve never echoes the id, reuse
        // simply never happens (safe direction, device probe item).
        val idFields = listOf("instance_id", "instanceId")
            .filter { obj.has(it) }
        if (idFields.isEmpty()) return false
        return idFields.all { obj.opt(it) == instanceId }
    }

    /**
     * Strict JSON shape scan run before org.json parsing: true
     * only for exactly one well-formed JSON value whose objects
     * carry no duplicate member name at any depth. Keys are
     * compared after string unescaping, so an escaped spelling
     * of instance_id still collides with the plain one. Without
     * this, org.json last-value-wins semantics would let
     * {"instance_id":"foreign","instance_id":"<ours>"} pass the
     * identity check as our own instance.
     */
    private class DuplicateKeyScanner(private val text: String) {
        private var pos = 0

        fun scan(): Boolean {
            if (!value(0)) return false
            skipWhitespace()
            return pos == text.length
        }

        private fun skipWhitespace() {
            while (pos < text.length &&
                text[pos] in " \t\n\r") pos++
        }

        private fun value(depth: Int): Boolean {
            if (depth > 64) return false
            skipWhitespace()
            if (pos >= text.length) return false
            return when (text[pos]) {
                '{' -> objectValue(depth)
                '[' -> arrayValue(depth)
                '"' -> stringValue() != null
                't' -> literal("true")
                'f' -> literal("false")
                'n' -> literal("null")
                else -> numberValue()
            }
        }

        private fun objectValue(depth: Int): Boolean {
            pos++ // '{'
            skipWhitespace()
            if (pos < text.length && text[pos] == '}') {
                pos++
                return true
            }
            val keys = mutableSetOf<String>()
            while (true) {
                skipWhitespace()
                val key = stringValue() ?: return false
                if (!keys.add(key)) return false
                skipWhitespace()
                if (pos >= text.length || text[pos] != ':') {
                    return false
                }
                pos++
                if (!value(depth + 1)) return false
                skipWhitespace()
                if (pos >= text.length) return false
                when (text[pos]) {
                    ',' -> pos++
                    '}' -> {
                        pos++
                        return true
                    }
                    else -> return false
                }
            }
        }

        private fun arrayValue(depth: Int): Boolean {
            pos++ // '['
            skipWhitespace()
            if (pos < text.length && text[pos] == ']') {
                pos++
                return true
            }
            while (true) {
                if (!value(depth + 1)) return false
                skipWhitespace()
                if (pos >= text.length) return false
                when (text[pos]) {
                    ',' -> pos++
                    ']' -> {
                        pos++
                        return true
                    }
                    else -> return false
                }
            }
        }

        private fun stringValue(): String? {
            if (pos >= text.length || text[pos] != '"') return null
            pos++
            val out = StringBuilder()
            while (pos < text.length) {
                val c = text[pos++]
                when {
                    c == '"' -> return out.toString()
                    c == '\\' -> {
                        if (pos >= text.length) return null
                        when (val e = text[pos++]) {
                            '"', '\\', '/' -> out.append(e)
                            'b' -> out.append('\b')
                            'f' -> out.append('\u000C')
                            'n' -> out.append('\n')
                            'r' -> out.append('\r')
                            't' -> out.append('\t')
                            'u' -> {
                                if (pos + 4 > text.length) return null
                                val hex = text.substring(pos, pos + 4)
                                if (hex.any {
                                        it !in '0'..'9' &&
                                            it !in 'a'..'f' &&
                                            it !in 'A'..'F' }) {
                                    return null
                                }
                                out.append(hex.toInt(16).toChar())
                                pos += 4
                            }
                            else -> return null
                        }
                    }
                    c < ' ' -> return null
                    else -> out.append(c)
                }
            }
            return null
        }

        private fun literal(word: String): Boolean {
            if (!text.startsWith(word, pos)) return false
            pos += word.length
            return true
        }

        private fun numberValue(): Boolean {
            val start = pos
            if (pos < text.length && text[pos] == '-') pos++
            if (pos >= text.length) return false
            if (text[pos] == '0') {
                pos++
            } else if (text[pos] in '1'..'9') {
                while (pos < text.length &&
                    text[pos] in '0'..'9') pos++
            } else {
                return false
            }
            if (pos < text.length && text[pos] == '.') {
                pos++
                if (pos >= text.length ||
                    text[pos] !in '0'..'9') return false
                while (pos < text.length &&
                    text[pos] in '0'..'9') pos++
            }
            if (pos < text.length &&
                (text[pos] == 'e' || text[pos] == 'E')) {
                pos++
                if (pos < text.length &&
                    (text[pos] == '+' || text[pos] == '-')) pos++
                if (pos >= text.length ||
                    text[pos] !in '0'..'9') return false
                while (pos < text.length &&
                    text[pos] in '0'..'9') pos++
            }
            return pos > start
        }
    }

    private fun indexOfBytes(
        haystack: ByteArray,
        needle: ByteArray,
    ): Int {
        if (needle.isEmpty() || haystack.size < needle.size) return -1
        outer@ for (i in 0..haystack.size - needle.size) {
            for (j in needle.indices) {
                if (haystack[i + j] != needle[j]) continue@outer
            }
            return i
        }
        return -1
    }

    /**
     * Decode HTTP chunked framing; null when malformed/truncated.
     * Chunk sizes count bytes, so framing is walked on the raw
     * bytes end to end: advancing by decoded character length
     * would misalign any chunk carrying multi-byte text, and a
     * chunk may even split a multi-byte UTF-8 sequence.
     */
    private fun decodeChunked(bytes: ByteArray): ByteArray? {
        val out = java.io.ByteArrayOutputStream()
        var pos = 0
        while (true) {
            val eol = indexOfBytes(
                bytes.copyOfRange(pos, bytes.size),
                byteArrayOf(13, 10)).let { if (it < 0) -1 else pos + it }
            if (eol < 0) return null
            // Chunk-size line: hex size, optional ";ext" extensions.
            // Signs, spaces inside the size, empty size and values
            // overflowing the remaining bytes are all malformed.
            val sizeLine = String(
                bytes, pos, eol - pos, Charsets.US_ASCII)
            val sizeText = sizeLine.substringBefore(';')
            if (!Regex("[0-9A-Fa-f]+").matches(sizeText)) return null
            if (sizeLine.contains(';') &&
                sizeLine.substringAfter(';').isBlank()) return null
            val size = sizeText.toLongOrNull(16) ?: return null
            if (size > bytes.size) return null
            if (size == 0L) {
                // Trailer section: header lines until the final
                // empty line, then EOF exactly. A missing final
                // CRLF, a malformed trailer line, a framing header
                // smuggled in trailers, or any trailing byte after
                // the terminator rejects the whole response.
                var tPos = eol + 2
                while (true) {
                    if (tPos + 2 > bytes.size) return null
                    if (bytes[tPos] == 13.toByte() &&
                        bytes[tPos + 1] == 10.toByte()) {
                        return if (tPos + 2 == bytes.size) {
                            out.toByteArray()
                        } else {
                            null
                        }
                    }
                    val tEolRel = indexOfBytes(
                        bytes.copyOfRange(tPos, bytes.size),
                        byteArrayOf(13, 10))
                    if (tEolRel < 0) return null
                    val tEol = tPos + tEolRel
                    val trailer = String(
                        bytes, tPos, tEol - tPos, Charsets.US_ASCII)
                    val colon = trailer.indexOf(':')
                    if (colon <= 0 || trailer[0] == ' ' ||
                        trailer[0] == '\t') return null
                    val tName = trailer.substring(0, colon)
                        .lowercase()
                    if (!Regex("[!#\$%&'*+.^_`|~0-9A-Za-z-]+")
                            .matches(tName)) return null
                    if (tName in setOf("content-length",
                            "transfer-encoding", "content-type",
                            "trailer")) return null
                    tPos = tEol + 2
                }
            }
            val start = eol + 2
            val after = start + size.toInt()
            if (after + 2 > bytes.size) return null
            if (bytes[after] != 13.toByte() ||
                bytes[after + 1] != 10.toByte()) return null
            out.write(bytes, start, size.toInt())
            pos = after + 2
            if (pos > bytes.size) return null
        }
    }

    // Round-2 blockers: identity probe wired into both sandboxEnv
    // production paths, streaming capped reads, proxy config file.
    // Round-3: strict HTTP 200 + JSON identity verdict above.
    fun probeOpencodeIdentity(
        port: Int,
        instanceId: String,
        timeoutMs: Int = 400,
    ): Boolean {
        return try {
            java.net.Socket().use { socket ->
                socket.connect(
                    java.net.InetSocketAddress("127.0.0.1", port),
                    timeoutMs)
                socket.soTimeout = timeoutMs
                val req = "GET /global/health HTTP/1.1\r\n" +
                    "Host: 127.0.0.1\r\nConnection: close\r\n\r\n"
                socket.getOutputStream().write(
                    req.toByteArray(Charsets.US_ASCII))
                socket.getOutputStream().flush()
                val buf = ByteArray(IDENTITY_RESPONSE_MAX_BYTES)
                var total = 0
                val input = socket.getInputStream()
                while (total < buf.size) {
                    val n = input.read(buf, total, buf.size - total)
                    if (n < 0) break
                    total += n
                }
                // Cap reached: one more byte means the response is
                // oversize/truncated at the cap and must not be
                // judged on its prefix; exact-cap EOF is fine.
                if (total == buf.size && input.read() >= 0) {
                    return false
                }
                isOpencodeIdentityResponse(
                    buf.copyOf(total), instanceId)
            }
        } catch (_: Exception) {
            false
        }
    }

    fun allocateOpencodePort(
        stateDir: File,
        isFree: (Int) -> Boolean = ::isLoopbackPortFree,
        identityProbe: ((Int, String) -> Boolean)? = null,
        rangeStart: Int = SANDBOX_PORT_RANGE_START,
        rangeEnd: Int = SANDBOX_PORT_RANGE_END,
    ): PortAllocation {
        val file = portFile(stateDir)
        var instanceId: String? = null
        var persistedPort: Int? = null
        try {
            if (file.isFile) {
                val obj = JSONObject(file.readText())
                instanceId = obj.optString("instance_id")
                    .takeIf { it.isNotBlank() }
                persistedPort = obj.optInt("port", -1)
                    .takeIf { it in 1..65535 }
            }
        } catch (_: Exception) {
            // Corrupt port file: reallocate below, never trust it.
        }
        val resolvedInstanceId: String = instanceId
            ?: java.util.UUID.randomUUID().toString()
        fun persist(port: Int) {
            // Persistence failure is a loud P3Error, never swallowed:
            // returning an unpersisted port would drift on the next
            // run and could point env at a stranger. mkdir, write,
            // rename and the copy fallback are all checked, and the
            // persisted file is read back and verified.
            try {
                val parent = file.parentFile
                if (parent != null && !parent.isDirectory) {
                    parent.mkdirs()
                    if (!parent.isDirectory) {
                        throw P3Error(
                            "persist sandbox opencode port failed: " +
                                "cannot create ${parent.path}")
                    }
                }
                val tmp = File(file.path + ".tmp")
                tmp.writeText(JSONObject()
                    .put("port", port)
                    .put("instance_id", resolvedInstanceId)
                    .put("updated_at", System.currentTimeMillis() / 1000)
                    .toString())
                if (!tmp.renameTo(file)) {
                    tmp.copyTo(file, overwrite = true)
                    if (!tmp.delete() && tmp.exists()) {
                        throw P3Error(
                            "persist sandbox opencode port failed: " +
                                "cannot remove ${tmp.path}")
                    }
                }
                val saved = JSONObject(file.readText())
                if (saved.optInt("port", -1) != port ||
                    saved.optString("instance_id") !=
                        resolvedInstanceId) {
                    throw P3Error(
                        "persist sandbox opencode port failed: " +
                            "read-back mismatch in ${file.path}")
                }
            } catch (e: P3Error) {
                throw e
            } catch (e: Exception) {
                throw P3Error(
                    "persist sandbox opencode port failed: " +
                        "${file.path}: ${e.message ?: e.toString()}")
            }
        }
        val candidates = mutableListOf<Int>()
        if (persistedPort != null &&
            persistedPort != RESERVED_CONTAINER_PORT &&
            persistedPort in rangeStart..rangeEnd) {
            candidates.add(persistedPort)
        }
        for (p in rangeStart..rangeEnd) {
            if (p != RESERVED_CONTAINER_PORT && p !in candidates) {
                candidates.add(p)
            }
        }
        for (port in candidates) {
            if (isFree(port)) {
                persist(port)
                return PortAllocation(
                    port, resolvedInstanceId,
                    reusedPersisted = port == persistedPort,
                    identityVerified = false)
            }
            if (port == persistedPort && identityProbe != null &&
                try {
                    identityProbe(port, resolvedInstanceId)
                } catch (_: Exception) {
                    false
                }) {
                return PortAllocation(
                    port, resolvedInstanceId,
                    reusedPersisted = true, identityVerified = true)
            }
        }
        throw P3Error(
            "no free sandbox opencode port in $rangeStart..$rangeEnd " +
                "(reserved container port $RESERVED_CONTAINER_PORT " +
                "never reused)")
    }

    fun sha256(file: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buf = ByteArray(1 shl 20)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                md.update(buf, 0, n)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    private fun requireNonempty(file: File, what: String) {
        if (!file.isFile || file.length() == 0L) {
            throw P3Error("$what missing or zero bytes: ${file.path}")
        }
    }

    fun verifyTarball(path: File, expected: String = OPENCODE_TARBALL_SHA256): String {
        requireNonempty(path, "opencode tarball")
        val actual = sha256(path)
        if (actual != expected) {
            throw P3Error("opencode tarball sha256 mismatch: got $actual want $expected")
        }
        return actual
    }

    private fun verifyShim(path: File, name: String) {
        requireNonempty(path, "shim $name")
        val actual = sha256(path)
        if (actual != SHIM_SHA256[name]) {
            throw P3Error("shim $name sha256 mismatch: got $actual want ${SHIM_SHA256[name]}")
        }
    }

    /** Verify pinned shim hashes; restore corrupt/missing from assets dir. */
    fun installShims(shimDir: File, libDir: File) {
        libDir.mkdirs()
        for (name in SHIM_FILES) {
            val src = File(shimDir, name)
            verifyShim(src, name)
            val dst = File(libDir, name)
            try {
                verifyShim(dst, name)
                continue
            } catch (_: Exception) {
                // missing/corrupt installed copy: restore below
            }
            val tmp = File(dst.path + ".tmp")
            src.inputStream().use { input ->
                tmp.outputStream().use { input.copyTo(it) }
            }
            tmp.setExecutable(true, false)
            verifyShim(tmp, name)
            check(tmp.renameTo(dst)) { "shim restore failed: $name" }
            dst.setExecutable(true, false)
        }
    }

    /**
     * Writable sandbox env for opencode (Bun) inside the App: pin
     * TMPDIR/XDG/HOME under <state>/p3 and seed a minimal config.
     * Returns a new map; the caller's env is not mutated.
     */
    fun sandboxEnv(base: Map<String, String>, stateDir: File): MutableMap<String, String> {
        val env = HashMap(base)
        val p3 = File(stateDir, "p3")
        env["HOME"] = stateDir.path
        env["TMPDIR"] = File(p3, "tmp").path
        env["XDG_CONFIG_HOME"] = File(p3, "xdg/config").path
        env["XDG_DATA_HOME"] = File(p3, "xdg/data").path
        env["XDG_CACHE_HOME"] = File(p3, "xdg/cache").path
        env["XDG_STATE_HOME"] = File(p3, "xdg/state").path
        if (env["LANG"].isNullOrBlank()) env["LANG"] = "C.UTF-8"
        val binDir = File(p3, "bin").path
        val parts = (listOf(binDir, "/system/bin", "/system/xbin") +
            (env["PATH"] ?: "").split(":").filter { it.isNotEmpty() }).distinct()
        env["PATH"] = parts.joinToString(":")
        env["SHELL"] = "/system/bin/sh"
        if (env["OPENCODE_PRINT_LOGS"].isNullOrBlank()) env["OPENCODE_PRINT_LOGS"] = "1"
        // The sandbox process may have no working DNS/outbound route
        // (proxy-VPN TUN + musl/Bun resolver): models.dev fetch then
        // times out inside session/prompt and the whole prompt hangs
        // to the 300s cap (314 real-device). The bundled catalog
        // snapshot is enough; never fetch it or auto-update here.
        if (env["OPENCODE_DISABLE_MODELS_FETCH"].isNullOrBlank()) {
            env["OPENCODE_DISABLE_MODELS_FETCH"] = "1"
        }
        if (env["OPENCODE_DISABLE_AUTOUPDATE"].isNullOrBlank()) {
            env["OPENCODE_DISABLE_AUTOUPDATE"] = "1"
        }
        for (key in listOf("TMPDIR", "XDG_CONFIG_HOME", "XDG_DATA_HOME",
            "XDG_CACHE_HOME", "XDG_STATE_HOME")) {
            File(env[key]!!).mkdirs()
        }
        val cfgDir = File(env["XDG_CONFIG_HOME"], "opencode").apply { mkdirs() }
        val cfg = File(cfgDir, "opencode.json")
        if (!cfg.exists()) cfg.writeText("{}\n")
        // B-route proxy probe: default off (inherited proxy vars are
        // stripped); on only via P3_PROXY_PROBE=1 + loopback
        // P3_PROXY_URL. Unverified on device: do not claim the
        // sandbox opencode/pair channel honours proxy env yet.
        val proxy = applyProxyProbe(env, stateDir)
        if (proxy.enabled || base[PROXY_PROBE_ENV] == "1" ||
            proxyProbeFile(stateDir).isFile) {
            appendDiag(stateDir, "proxy_probe", mapOf(
                "enabled" to proxy.enabled, "reason" to proxy.reason,
                "source" to proxy.source,
                "proxy" to proxyDiagValue(proxy)))
        }
        // App-allocated sandbox port (persisted, never the container
        // port 49374). Exposed for serve/pair commands and the shell
        // (`opencode serve --port $P3_OPENCODE_PORT
        // --hostname 127.0.0.1`); whether opencode reads the env
        // itself is a real-device probe item, not claimed here.
        try {
            val alloc = allocateOpencodePort(
                stateDir, identityProbe = ::probeOpencodeIdentity)
            env["P3_OPENCODE_PORT"] = alloc.port.toString()
            env["P3_OPENCODE_INSTANCE_ID"] = alloc.instanceId
            env["OPENCODE_PORT"] = alloc.port.toString()
        } catch (e: Exception) {
            // Allocation failure blocks startup loudly (P3Error):
            // continuing without an allocated port would silently
            // fall back to defaults and can collide with the
            // container instance on 49374.
            appendDiag(stateDir, "port_alloc_failed", mapOf(
                "error" to (e.message ?: e.toString())))
            throw if (e is P3Error) e else P3Error(
                "sandbox opencode port allocation failed: " +
                    (e.message ?: e.toString()))
        }
        // Sandbox DNS: musl/c-ares read /etc/resolv.conf (absent in
        // the sandbox) and default to 127.0.0.1:53, which an
        // unprivileged App cannot bind (EACCES), so SandboxDns
        // degrades to a high-port forwarder. The consumer is
        // execshim, LD_PRELOADed into the musl opencode process:
        // it rewrites 127.0.0.1:53 UDP to P3_SANDBOX_DNS and reply
        // source ports back to 53. Export the actual endpoint;
        // absence means DNS forwarding is down.
        val resolvConf = SandboxDns.resolvConfFile(stateDir)
        if (resolvConf.isFile) env["P3_RESOLV_CONF"] = resolvConf.path
        if (SandboxDns.isRunning()) {
            env["P3_SANDBOX_DNS"] =
                "127.0.0.1:${SandboxDns.listenPort()}"
            env["P3_SANDBOX_DNS_DEGRADED"] =
                if (SandboxDns.isDegraded()) "1" else "0"
        }
        return env
    }

    /**
     * True when the sandbox opencode has a model provider it can call:
     * injected OPENCODE_CONFIG_CONTENT, a provider block in
     * opencode.json, stored auth.json credentials, or a provider
     * *_API_KEY in env. Empty {} config (315 real device) is NOT
     * configured: session/prompt then hangs to the run timeout with
     * no error frame, so callers must fail fast instead.
     */
    fun providerConfigured(stateDir: File, env: Map<String, String>): Boolean {
        val injected = env["OPENCODE_CONFIG_CONTENT"].orEmpty()
        if (injected.contains("\"provider\"") || injected.contains("\"providers\"")) {
            return true
        }
        if (env.any { (k, v) -> k.endsWith("_API_KEY") && v.isNotBlank() }) return true
        val p3 = File(stateDir, "p3")
        val cfg = File(p3, "xdg/config/opencode/opencode.json")
        try {
            if (cfg.isFile) {
                val obj = JSONObject(cfg.readText())
                val provider = obj.optJSONObject("provider")
                    ?: obj.optJSONObject("providers")
                if (provider != null && provider.length() > 0) return true
            }
        } catch (_: Exception) { }
        val auth = File(p3, "xdg/data/opencode/auth.json")
        try {
            if (auth.isFile && JSONObject(auth.readText()).length() > 0) return true
        } catch (_: Exception) { }
        return false
    }

    /**
     * Env that injects one OpenAI-compatible provider (from the App
     * model page: baseUrl + model + Keystore-held key) into sandbox
     * opencode without writing the key to any file: config content
     * references {env:...}, the key itself rides only in env.
     */
/**
     * True when opencode.json on disk carries a provider block (e.g.
     * hand-written on device). sandboxEnv only seeds {} when the file
     * is absent, so it never overwrites this; but an injected
     * OPENCODE_CONFIG_CONTENT would bypass it at run time.
     */
    fun manualProviderConfig(stateDir: File): Boolean {
        val cfg = File(stateDir, "p3/xdg/config/opencode/opencode.json")
        return try {
            if (!cfg.isFile) false else {
                val obj = JSONObject(cfg.readText())
                val provider = obj.optJSONObject("provider")
                    ?: obj.optJSONObject("providers")
                provider != null && provider.length() > 0
            }
        } catch (_: Exception) { false }
    }

    /**
     * A hand-written provider config wins over injected env config:
     * drop OPENCODE_CONFIG_CONTENT so opencode loads the file as-is.
     * Returns true when the manual config took precedence.
     */
    fun preferManualProviderConfig(
        stateDir: File, env: MutableMap<String, String>,
    ): Boolean {
        if (!manualProviderConfig(stateDir)) return false
        env.remove("OPENCODE_CONFIG_CONTENT")
        return true
    }

    fun opencodeProviderEnv(
        baseUrl: String, model: String, apiKey: String,
    ): Map<String, String> {
        val config = JSONObject()
            .put("provider", JSONObject().put("wherevercode", JSONObject()
                .put("npm", "@ai-sdk/openai-compatible")
                .put("options", JSONObject()
                    .put("baseURL", normalizeProviderBaseUrl(baseUrl))
                    .put("apiKey", "{env:WHEREVERCODE_OPENCODE_API_KEY}"))
                .put("models", JSONObject().put(model, JSONObject()))))
            .put("model", "wherevercode/$model")
        return mapOf(
            "OPENCODE_CONFIG_CONTENT" to config.toString(),
            "WHEREVERCODE_OPENCODE_API_KEY" to apiKey,
        )
    }


    /** Strip a trailing /chat/completions: the SDK appends it itself,
     *  and model-page entries may store the full path (other clients
     *  already tolerate that). Double-appended paths hang the prompt. */
    fun normalizeProviderBaseUrl(baseUrl: String): String {
        var base = baseUrl.trim().trimEnd('/')
        if (base.endsWith("/chat/completions")) {
            base = base.removeSuffix("/chat/completions").trimEnd('/')
        }
        return base
    }

    /**
     * Preflight outcome. A compatibility pass-through (the proxy does
     * not expose /models: HTTP 404/405/401/403) is [UNVERIFIED], never
     * reported as [VERIFIED]: the configured model was not confirmed.
     */
    enum class PreflightStatus { SKIPPED, VERIFIED, UNVERIFIED, FAILED }

    data class PreflightOutcome(
        val status: PreflightStatus,
        val message: String? = null,
    )

    const val PREFLIGHT_TIMEOUT_MS = 5_000
    const val PREFLIGHT_MAX_BODY_BYTES = 256 * 1024

    /**
     * GET [url] under one shared hard deadline: [timeoutMs] total for
     * connect + response headers + body. A slow-drip body cannot
     * stretch past the deadline (319 rework): each read timeout is
     * clamped to the remaining budget and a watchdog disconnects the
     * connection at the deadline, interrupting a blocked
     * connect/read. Throws [P3Error] on timeout or oversize body, or
     * P3Error("HTTP <code>: ...") on a non-2xx response.
     */
    internal fun fetchPreflightBody(
        url: String,
        bearer: String?,
        timeoutMs: Int = PREFLIGHT_TIMEOUT_MS,
    ): String {
        val deadlineMs = System.currentTimeMillis() + timeoutMs
        fun remainingMs(): Long = deadlineMs - System.currentTimeMillis()
        fun timeoutError() =
            P3Error("预检响应超时（${timeoutMs}ms 总截止）")
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.connectTimeout = timeoutMs
        conn.readTimeout = timeoutMs
        if (!bearer.isNullOrBlank()) {
            conn.setRequestProperty("Authorization", "Bearer $bearer")
        }
        val done = java.util.concurrent.atomic.AtomicBoolean(false)
        val timedOut = java.util.concurrent.atomic.AtomicBoolean(false)
        val watchdog = Thread {
            try {
                Thread.sleep(timeoutMs.toLong())
                if (!done.get()) {
                    timedOut.set(true)
                    conn.disconnect()
                }
            } catch (_: InterruptedException) { }
        }.apply {
            isDaemon = true
            name = "provider-preflight-watchdog"
            start()
        }
        try {
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream
                else conn.errorStream
            val body = stream?.use { input ->
                val buf = ByteArray(16 * 1024)
                var total = 0
                val out = java.io.ByteArrayOutputStream()
                while (true) {
                    val remaining = remainingMs()
                    if (remaining <= 0) throw timeoutError()
                    try {
                        conn.readTimeout =
                            remaining.coerceIn(1L, Int.MAX_VALUE.toLong())
                                .toInt()
                    } catch (_: Exception) {
                        // Watchdog disconnect still enforces the cap.
                    }
                    val n = input.read(buf)
                    if (n < 0) break
                    total += n
                    if (total > PREFLIGHT_MAX_BODY_BYTES) {
                        throw P3Error("预检响应过大（>256KB）")
                    }
                    out.write(buf, 0, n)
                }
                out.toString(Charsets.UTF_8.name())
            }.orEmpty()
            if (timedOut.get() || remainingMs() <= 0) throw timeoutError()
            if (code !in 200..299) {
                throw P3Error("HTTP $code: ${body.take(500)}")
            }
            return body
        } catch (e: P3Error) {
            throw e
        } catch (e: Exception) {
            if (timedOut.get() || remainingMs() <= 0) throw timeoutError()
            throw e
        } finally {
            done.set(true)
            watchdog.interrupt()
            conn.disconnect()
        }
    }

    /**
     * Fail-fast preflight for a loopback provider injected via
     * OPENCODE_CONFIG_CONTENT: GET {base}/models under a 5s shared
     * hard deadline and verify the configured model id is actually
     * served. 319: the DevEco proxy path hung session/prompt
     * silently to the 300s cap with zero frames; a dead/mismatched
     * loopback provider must error in seconds with the real reason.
     * Remote providers are not probed (their /models semantics
     * vary). A 200 response whose model list is malformed, missing
     * `data`, empty, or contains only blank ids is a preflight
     * FAILURE (fail-closed), never a silent pass. HTTP
     * 404/405/401/403 stays a compatibility pass-through but is
     * reported [PreflightStatus.UNVERIFIED], not verified. [fetch]
     * is injectable for tests: (url, bearer) -> response body,
     * throwing on transport/HTTP error.
     */
    fun preflightLoopbackProviderOutcome(
        env: Map<String, String>,
        fetch: (String, String?) -> String = { url, bearer ->
            fetchPreflightBody(url, bearer)
        },
    ): PreflightOutcome {
        val injected = env["OPENCODE_CONFIG_CONTENT"].orEmpty()
        if (injected.isBlank()) {
            return PreflightOutcome(PreflightStatus.SKIPPED)
        }
        val config = try {
            JSONObject(injected)
        } catch (_: Exception) {
            return PreflightOutcome(PreflightStatus.SKIPPED)
        }
        val provider = config.optJSONObject("provider")
            ?: return PreflightOutcome(PreflightStatus.SKIPPED)
        var sawLoopback = false
        var unverified: String? = null
        val names = provider.keys()
        while (names.hasNext()) {
            val block = provider.optJSONObject(names.next()) ?: continue
            val base = block.optJSONObject("options")
                ?.optString("baseURL").orEmpty()
            if (base.isBlank()) continue
            val host = try { URL(base).host } catch (_: Exception) { "" }
            if (host != "127.0.0.1" && host != "localhost" && host != "::1") {
                continue
            }
            sawLoopback = true
            val models = block.optJSONObject("models")
            val wanted = config.optString("model")
                .substringAfter('/', "").ifBlank {
                    if (models != null && models.length() > 0) {
                        models.keys().next()
                    } else ""
                }
            val modelsUrl = normalizeProviderBaseUrl(base) + "/models"
            val body = try {
                fetch(modelsUrl, env["WHEREVERCODE_OPENCODE_API_KEY"])
            } catch (e: Exception) {
                val msg = e.message.orEmpty()
                val compatCode = listOf(404, 405, 401, 403)
                    .firstOrNull { msg.contains("HTTP $it") }
                if (compatCode != null) {
                    // Proxy does not expose /models (or gates it):
                    // chat may still work, do not hard-block, but
                    // the model is NOT verified.
                    unverified = "本机模型代理未核验模型：GET $modelsUrl " +
                        "返回 HTTP $compatCode（代理不支持或限制模型列表），" +
                        "兼容放行进入 opencode，配置模型 $wanted 未经核验。"
                    continue
                }
                return PreflightOutcome(
                    PreflightStatus.FAILED,
                    "本机模型代理预检失败：GET $modelsUrl " +
                        "无响应或报错（${e.message}）。请确认本机代理已启动并已登录，" +
                        "再重新发送；本次未进入 opencode prompt 干等。",
                )
            }
            val arr = try {
                JSONObject(body).optJSONArray("data")
            } catch (_: Exception) {
                null
            }
            if (arr == null) {
                return PreflightOutcome(
                    PreflightStatus.FAILED,
                    "本机模型代理预检失败：GET $modelsUrl 返回的模型列表" +
                        "无效（响应不是含 data 数组的 JSON）。请确认本机代理" +
                        "已启动并已登录，再重新发送；本次未进入 opencode " +
                        "prompt 干等。",
                )
            }
            val served = (0 until arr.length()).map {
                arr.optJSONObject(it)?.optString("id").orEmpty().trim()
            }.filter { it.isNotBlank() }
            if (served.isEmpty()) {
                return PreflightOutcome(
                    PreflightStatus.FAILED,
                    "本机模型代理预检失败：GET $modelsUrl 返回的模型列表" +
                        "为空（data 为空或只含空 id），配置模型 $wanted " +
                        "未经代理确认。请确认本机代理已启动并已登录，再重新" +
                        "发送；本次未进入 opencode prompt 干等。",
                )
            }
            if (wanted.isBlank()) {
                unverified = "本机模型代理未核验模型：未配置模型名，" +
                    "代理模型列表 $served 未与配置核对，兼容放行进入 opencode。"
                continue
            }
            if (wanted !in served) {
                return PreflightOutcome(
                    PreflightStatus.FAILED,
                    "本机模型代理预检失败：配置模型 $wanted 不在代理" +
                        "实际提供的模型列表 $served 中。请在模型页改成代理" +
                        "提供的模型名后重新发送；本次未进入 opencode prompt 干等。",
                )
            }
        }
        return when {
            unverified != null -> PreflightOutcome(
                PreflightStatus.UNVERIFIED, unverified)
            sawLoopback -> PreflightOutcome(PreflightStatus.VERIFIED)
            else -> PreflightOutcome(PreflightStatus.SKIPPED)
        }
    }

    /**
     * Compatibility wrapper: null when the preflight passes, is
     * skipped, or passes through unverified (404/405/401/403); else
     * the full error message. Callers that must distinguish
     * "verified" from "unverified pass-through" use
     * [preflightLoopbackProviderOutcome] instead.
     */
    fun preflightLoopbackProvider(
        env: Map<String, String>,
        fetch: (String, String?) -> String = { url, bearer ->
            fetchPreflightBody(url, bearer)
        },
    ): String? {
        val outcome = preflightLoopbackProviderOutcome(env, fetch)
        return if (outcome.status == PreflightStatus.FAILED) {
            outcome.message
        } else {
            null
        }
    }

    /** One model-page entry as opencode injection sees it (never a secret value). */
    data class OpencodeProviderEntry(
        val baseUrl: String?,
        val model: String,
        val authRef: String?,
    )

    /**
     * Internal placeholder sent as the Bearer value for a no-key loopback
     * provider: @ai-sdk/openai-compatible expects an apiKey, the local
     * proxy needs none. It is never user-entered (no fake Key to fill in)
     * and never written into config content, which only holds {env:...}.
     */
    const val LOCAL_NO_KEY_PLACEHOLDER = "wherevercode-local-no-key"

    const val FALLBACK_BASE_URL = "http://127.0.0.1:17128/v2"

    /** Model the loopback DevEco proxy actually serves (/v2/models). */
    const val FALLBACK_MODEL = "DeepSeek-V4.1-Flash-1017"

    /**
     * Huawei DevEco proxy runs in the K70 Termux container on the same
     * loopback; sandbox opencode shares the loopback, so inject it when
     * the model page has no usable entry. If the proxy is down the
     * prompt fails with a real error frame instead of hanging on an
     * empty config.
     */
    fun devEcoFallbackEnv(): Map<String, String> =
        opencodeProviderEnv(FALLBACK_BASE_URL, FALLBACK_MODEL, "deveco-local")

    /**
     * Pick the provider env injected into sandbox opencode.
     *
     * The current entry wins when usable. A keyed entry (authRef whose
     * secret resolves non-blank) behaves exactly as before. A loopback
     * entry with no usable key is usable too: the local proxy needs no
     * Key, so [LOCAL_NO_KEY_PLACEHOLDER] rides in env instead of asking
     * the user to fill in a fake Key. A remote entry with no usable key
     * is never selected. With no current entry, keyed entries keep
     * priority in list order, then no-key loopback entries; otherwise
     * [devEcoFallbackEnv]. [isLocalModelUrl] is supplied by the caller
     * (BrainConfigValidator) so the loopback rule stays in one place.
     */
    fun opencodeEnvForModelEntries(
        current: OpencodeProviderEntry?,
        entries: List<OpencodeProviderEntry>,
        secretForRef: (String) -> String?,
        isLocalModelUrl: (String) -> Boolean,
    ): Map<String, String> {
        val secrets = mutableMapOf<String, String?>()
        fun resolve(
            entry: OpencodeProviderEntry,
            keyedOnly: Boolean,
        ): Map<String, String>? {
            val base = entry.baseUrl?.takeIf { it.isNotBlank() } ?: return null
            val model = entry.model.takeIf { it.isNotBlank() } ?: return null
            val ref = entry.authRef?.takeIf { it.isNotBlank() }
            val key = ref?.let { r ->
                secrets.getOrPut(r) { secretForRef(r) }
            }?.takeIf { it.isNotBlank() }
            if (key != null) return opencodeProviderEnv(base, model, key)
            if (keyedOnly) return null
            return if (isLocalModelUrl(base)) {
                opencodeProviderEnv(base, model, LOCAL_NO_KEY_PLACEHOLDER)
            } else {
                null
            }
        }
        if (current != null) {
            return resolve(current, keyedOnly = false) ?: devEcoFallbackEnv()
        }
        for (entry in entries) resolve(entry, keyedOnly = true)?.let { return it }
        for (entry in entries) resolve(entry, keyedOnly = false)?.let { return it }
        return devEcoFallbackEnv()
    }

    /**
     * Download the pinned tarball with resume, retry and verification.
     *
     * Root cause of the 378 device failure: the old implementation made
     * a single attempt, opened the partial file with a truncating
     * stream (discarding the 94 MB already on disk), never checked the
     * received length against Content-Length, and never retried, so one
     * `ProtocolException: unexpected end of stream` left opencode
     * uninstalled and every restart began from zero.
     *
     * Now: an existing `.tmp` partial is resumed with
     * `Range: bytes=<len>-`; a 206 must carry a Content-Range starting
     * exactly at the partial length; a 200 (server ignored Range)
     * restarts from scratch instead of appending a full body to a
     * partial; a short body is an error, never renamed into place; the
     * pinned SHA-256 is verified before the rename, and a mismatch
     * deletes the corrupt file so the retry starts clean. Transient
     * failures retry with backoff and the partial is kept across
     * attempts and across process restarts for the next resume.
     */
    fun downloadTarball(
        url: String, dest: File, stateDir: File,
        expectedSha256: String = OPENCODE_TARBALL_SHA256,
        maxAttempts: Int = 4,
        retryDelayMs: Long = 1000,
    ): File {
        dest.parentFile?.mkdirs()
        val tmp = File(dest.path + ".tmp")
        // A complete tarball from an earlier run (e.g. extract failed
        // after download) is reused, never re-downloaded.
        if (dest.isFile && dest.length() > 0) {
            if (sha256(dest) == expectedSha256) return dest
            dest.delete()
        }
        if (tmp.isFile && tmp.length() > 0 &&
            sha256(tmp) == expectedSha256) {
            check(tmp.renameTo(dest)) { "download rename failed" }
            return dest
        }
        val attempts = maxAttempts.coerceAtLeast(1)
        var lastError: Exception? = null
        for (attempt in 1..attempts) {
            try {
                downloadOnce(url, tmp, stateDir, attempt)
                val actual = sha256(tmp)
                if (actual != expectedSha256) {
                    tmp.delete()
                    throw P3Error(
                        "opencode tarball sha256 mismatch: got $actual " +
                            "want $expectedSha256 (corrupt file deleted, " +
                            "retry from scratch)")
                }
                check(tmp.renameTo(dest)) { "download rename failed" }
                return dest
            } catch (e: Exception) {
                lastError = e
                appendDiag(stateDir, "download_attempt_failed", mapOf(
                    "attempt" to attempt,
                    "bytes_done" to if (tmp.isFile) tmp.length() else 0L,
                    "error" to (e.message ?: e.toString())))
                if (attempt >= attempts || !isRetryableDownload(e)) break
                if (retryDelayMs > 0) {
                    try {
                        Thread.sleep(
                            retryDelayMs shl (attempt - 1).coerceAtMost(4))
                    } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                        break
                    }
                }
            }
        }
        val failure = P3Error(
            "opencode tarball download failed after $attempts " +
                "attempt(s), partial kept for resume at ${tmp.path} " +
                "(${if (tmp.isFile) tmp.length() else 0} bytes): " +
                (lastError?.message ?: lastError.toString()))
        // Failure stays visible with the resume point, not a stale
        // "downloading" line: UI shows code + bytes kept for resume.
        writeStatus(stateDir, "error", JSONObject()
            .put("error", failure.message ?: failure.toString())
            .put("error_code",
                installErrorCode(lastError?.message ?: ""))
            .put("phase", "downloading")
            .put("retryable",
                lastError?.let { isRetryableDownload(it) } ?: true)
            .put("bytes_done", if (tmp.isFile) tmp.length() else 0L)
            .put("attempt", attempts))
        throw failure
    }

    /** HTTP 4xx (except 408/429) will not heal by retrying. */
    private fun isRetryableDownload(e: Exception): Boolean {
        val code = Regex("download HTTP (\\d+)")
            .find(e.message ?: "")?.groupValues?.get(1)?.toIntOrNull()
            ?: return true
        return code == 408 || code == 429 || code >= 500
    }

    private fun downloadOnce(
        url: String, tmp: File, stateDir: File, attempt: Int,
    ) {
        var offset = if (tmp.isFile) tmp.length() else 0L
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.connectTimeout = 60_000
        conn.readTimeout = 60_000
        conn.instanceFollowRedirects = true
        // Identity encoding: a gzip content-encoding would make
        // Content-Length and Range offsets meaningless.
        conn.setRequestProperty("Accept-Encoding", "identity")
        if (offset > 0) {
            conn.setRequestProperty("Range", "bytes=$offset-")
        }
        try {
            val code = conn.responseCode
            if (code == 416 && offset > 0) {
                // Range unsatisfiable: parse `bytes */<total>`. A
                // partial longer than the body is stale (other
                // version): delete it and fail retryably so the next
                // attempt restarts clean instead of splicing. Equal
                // length lets the caller's SHA-256 check decide.
                val total416 = conn.getHeaderField("Content-Range")
                    ?.let { Regex("bytes \\*/(\\d+)")
                        .matchEntire(it.trim())
                        ?.groupValues?.get(1)?.toLongOrNull() }
                if (total416 != null && offset > total416) {
                    tmp.delete()
                    throw P3Error(
                        "download stale partial: $offset bytes on " +
                            "disk, body is $total416 (deleted, " +
                            "retry from scratch)")
                }
                return
            }
            if (code != 200 && code != 206) {
                throw P3Error("download HTTP $code for $url")
            }
            var total = -1L
            if (code == 206) {
                val range = conn.getHeaderField("Content-Range")
                    ?: throw P3Error("download 206 without Content-Range")
                val match = Regex("bytes (\\d+)-(\\d+)/(\\d+|\\*)")
                    .matchEntire(range.trim())
                    ?: throw P3Error(
                        "download bad Content-Range: $range")
                val start = match.groupValues[1].toLongOrNull()
                    ?: throw P3Error(
                        "download bad Content-Range: $range")
                if (start != offset) {
                    throw P3Error(
                        "download resume offset mismatch: server " +
                            "start $start, partial $offset")
                }
                val end = match.groupValues[2].toLongOrNull()
                    ?: throw P3Error(
                        "download bad Content-Range: $range")
                if (end < start) {
                    throw P3Error(
                        "download bad Content-Range: $range")
                }
                // Only "*" means unknown length. A parsed total is
                // authoritative: zero (or end at/past it) is an
                // invalid range and must not reach the partial file.
                val knownTotal = if (match.groupValues[3] == "*") {
                    null
                } else {
                    match.groupValues[3].toLongOrNull()
                        ?: throw P3Error(
                            "download bad Content-Range: $range")
                }
                if (knownTotal != null &&
                    (knownTotal <= 0 || end >= knownTotal)) {
                    throw P3Error(
                        "download bad Content-Range: $range")
                }
                total = knownTotal ?: -1L
                if (conn.contentLengthLong >= 0 &&
                    conn.contentLengthLong != end - start + 1) {
                    throw P3Error(
                        "download Content-Range length mismatch: " +
                            "$range vs Content-Length " +
                            conn.contentLengthLong)
                }
                if (total < 0 && conn.contentLengthLong >= 0) {
                    total = offset + conn.contentLengthLong
                }
            } else {
                // Server ignored Range: restart from scratch, never
                // append a full body onto an existing partial.
                offset = 0
                total = conn.contentLengthLong
            }
            if (total > OPENCODE_TARBALL_MAX_BYTES) {
                tmp.delete()
                throw P3Error(
                    "download too large: $total bytes " +
                        "(cap $OPENCODE_TARBALL_MAX_BYTES)")
            }
            var done = offset
            writeStatus(stateDir, "downloading", JSONObject()
                .put("bytes_done", done)
                .put("bytes_total", total.coerceAtLeast(0))
                .put("attempt", attempt))
            conn.inputStream.use { input ->
                java.io.FileOutputStream(tmp, offset > 0).use { out ->
                    val buf = ByteArray(1 shl 20)
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                        done += n
                        if (done > OPENCODE_TARBALL_MAX_BYTES) {
                            throw P3Error(
                                "download too large: over " +
                                    "$OPENCODE_TARBALL_MAX_BYTES bytes")
                        }
                        writeStatus(stateDir, "downloading", JSONObject()
                            .put("bytes_done", done)
                            .put("bytes_total", total.coerceAtLeast(0))
                            .put("attempt", attempt))
                    }
                    out.flush()
                    out.fd.sync()
                }
            }
            if (total > 0 && done != total) {
                throw P3Error(
                    "download incomplete: got $done of $total bytes " +
                        "(partial kept for resume)")
            }
            requireNonempty(tmp, "downloaded opencode tarball")
        } finally {
            conn.disconnect()
        }
    }

    /**
     * Extract the single `opencode` member from a .tar.gz; reject
     * anything else. Minimal ustar reader (512-byte headers, octal
     * size, pax/gnu longname tolerated by basename check on regular
     * files only — the pinned release tarball has one member).
     */
    fun extractOpencode(tarball: File, dest: File): File {
        val members = mutableListOf<Pair<String, ByteArray>>()
        GZIPInputStream(tarball.inputStream()).use { gz ->
            val header = ByteArray(512)
            while (true) {
                if (!readFully(gz, header)) break
                if (header.all { it == 0.toByte() }) break
                val name = header.copyOfRange(0, 100)
                    .toString(Charsets.UTF_8).trim('\u0000', ' ')
                val prefix = header.copyOfRange(345, 500)
                    .toString(Charsets.UTF_8).trim('\u0000', ' ')
                val fullName = if (prefix.isNotEmpty()) "$prefix/$name" else name
                val sizeText = header.copyOfRange(124, 136)
                    .toString(Charsets.UTF_8).trim('\u0000', ' ')
                val size = if (sizeText.isEmpty()) 0L else sizeText.toLong(8)
                val type = header[156].toInt().toChar()
                val padded = ((size + 511) / 512) * 512
                if (type == '0' || type == '\u0000') {
                    require(size <= 512L * 1024 * 1024) { "tar member too large: $fullName" }
                    val data = ByteArray(size.toInt())
                    check(readFully(gz, data)) { "truncated tar member: $fullName" }
                    skipFully(gz, padded - size)
                    members.add(fullName to data)
                } else {
                    skipFully(gz, padded)
                }
            }
        }
        val names = members.map { File(it.first).name }
        if (names != listOf("opencode")) {
            throw P3Error("unexpected tarball members: $names")
        }
        dest.parentFile?.mkdirs()
        val tmp = File(dest.path + ".tmp")
        tmp.writeBytes(members[0].second)
        requireNonempty(tmp, "extracted opencode")
        tmp.setExecutable(true, false)
        check(tmp.renameTo(dest)) { "opencode extract rename failed" }
        dest.setExecutable(true, false)
        return dest
    }

    private fun readFully(input: java.io.InputStream, buf: ByteArray): Boolean {
        var got = 0
        while (got < buf.size) {
            val n = input.read(buf, got, buf.size - got)
            if (n < 0) return got == buf.size
            got += n
        }
        return true
    }

    private fun skipFully(input: java.io.InputStream, count: Long) {
        var left = count
        val buf = ByteArray(8192)
        while (left > 0) {
            val n = input.read(buf, 0, minOf(left, buf.size.toLong()).toInt())
            if (n < 0) return
            left -= n
        }
    }

    fun writeWrapper(binDir: File, libDir: File, binary: File): File {
        binDir.mkdirs()
        // Fail loudly instead of ACP "cannot load serve" later:
        // without execshim the loader re-exec is unrewritten.
        requireNonempty(File(libDir, "execshim.so"), "execshim.so")
        requireNonempty(File(libDir, "ld-musl-aarch64.so.1"), "musl loader")
        val wrapper = File(binDir, "opencode")
        val loader = File(libDir, "ld-musl-aarch64.so.1").path
        val p3 = libDir.parentFile.path
        val script = "#!/bin/sh\n" +
            "# SandboxDns endpoint (written on forwarder start): feed\n" +
            "# the execshim DNS redirect even when this wrapper is\n" +
            "# launched outside sandboxEnv. File wins over inherited\n" +
            "# env so a forwarder restart on a new port is picked up.\n" +
            "if [ -f '$p3/etc/sandbox-dns.endpoint' ]; then " +
            "P3_SANDBOX_DNS=\"\$(cat '$p3/etc/sandbox-dns.endpoint')\"; " +
            "export P3_SANDBOX_DNS; fi\n" +
            "# P3 wrapper: musl opencode via bundled loader (K70-verified).\n" +
            "# Pin writable dirs under p3/; LD_PRELOAD=execshim.so rewrites\n" +
            "# opencode's private-server re-exec ([loader, serve] ->\n" +
            "# [loader, opencode, serve]); without it ACP standalone\n" +
            "# exits before readiness (310/311).\n" +
            "TMPDIR='$p3/tmp' XDG_CONFIG_HOME='$p3/xdg/config' " +
            "XDG_DATA_HOME='$p3/xdg/data' XDG_CACHE_HOME='$p3/xdg/cache' " +
            "XDG_STATE_HOME='$p3/xdg/state' " +
            "PATH='$p3/bin:/system/bin:/system/xbin:'\"\$PATH\" " +
            "SHELL=/system/bin/sh " +
            "OPENCODE_PRINT_LOGS=1 OPENCODE_DISABLE_MODELS_FETCH=1 " +
            "OPENCODE_DISABLE_AUTOUPDATE=1 LD_LIBRARY_PATH=${libDir.path} " +
            "OPENCODE_BIN=${binary.path} P3_LOADER=$loader " +
            "P3_EXECSHIM=${libDir.path}/execshim.so " +
            "LD_PRELOAD=${libDir.path}/execshim.so " +
            "exec $loader --argv0 ${binary.path} ${binary.path} \"\$@\"\n"
        wrapper.writeText(script)
        wrapper.setExecutable(true, false)
        return wrapper
    }

    data class ProcResult(
        val exitCode: Int,
        val stdout: String,
        val stderr: String,
        val timedOut: Boolean = false,
        val droppedChars: Long = 0L,
        val killedDescendants: List<Long> = emptyList(),
    )

    /**
     * Run [argv] capturing capped stdout/stderr. On timeout the
     * whole descendant tree is killed (not just the direct child,
     * which left serve/tool grandchildren behind), and the error
     * carries exit/signal, dropped-output and killed-pid evidence.
     * A diag line lands in <HOME>/p3/diag.log when HOME is a state
     * dir; argv is logged by basename + subcommand only, never in
     * full (arguments may carry prompts or secrets).
     */
    fun runCapture(
        argv: List<String>, env: Map<String, String>, cwd: File,
        timeoutSeconds: Long = 30,
        maxOutputChars: Int = PROC_OUTPUT_MAX_CHARS,
    ): ProcResult {
        val stateDir = env["HOME"]?.takeIf { it.isNotBlank() }
            ?.let { File(it) }
        val label = listOfNotNull(
            argv.firstOrNull()?.let { File(it).name },
            argv.getOrNull(1)?.takeIf { !it.startsWith("/") },
        ).joinToString(" ")
        val pidBefore = appPid()
        stateDir?.let {
            appendDiag(it, "proc_start", mapOf(
                "cmd" to label, "app_pid_before" to pidBefore))
        }
        val pb = ProcessBuilder(argv).directory(cwd)
        pb.environment().clear()
        pb.environment().putAll(env)
        val proc = pb.start()
        val out = CappedText(maxOutputChars)
        val err = CappedText(maxOutputChars)
        val tOut = Thread {
            try {
                drainCapped(proc.inputStream, out)
            } catch (_: Exception) { }
        }
        val tErr = Thread {
            try {
                drainCapped(proc.errorStream, err)
            } catch (_: Exception) { }
        }
        tOut.isDaemon = true; tErr.isDaemon = true
        tOut.start(); tErr.start()
        if (!proc.waitFor(timeoutSeconds, TimeUnit.SECONDS)) {
            val killed = killProcessTree(proc)
            proc.waitFor(2, TimeUnit.SECONDS)
            tOut.join(2000); tErr.join(2000)
            val code = try { proc.exitValue() } catch (_: Exception) { -1 }
            stateDir?.let {
                appendDiag(it, "proc_timeout", mapOf(
                    "cmd" to label, "app_pid_before" to pidBefore,
                    "app_pid_after" to appPid(),
                    "exit" to describeExit(code),
                    "killed_descendants" to killed.joinToString(","),
                    "dropped_chars" to
                        (out.droppedChars + err.droppedChars)))
            }
            throw P3Error(
                "command timed out after ${timeoutSeconds}s: $label" +
                    " (${describeExit(code)}, killed descendants " +
                    "${killed.size}: ${killed.joinToString(",")})" +
                    "\nstdout: ${out.text()}\nstderr: ${err.text()}")
        }
        tOut.join(2000); tErr.join(2000)
        val code = proc.exitValue()
        stateDir?.let {
            appendDiag(it, "proc_exit", mapOf(
                "cmd" to label, "app_pid_before" to pidBefore,
                "app_pid_after" to appPid(),
                "exit" to describeExit(code),
                "dropped_chars" to
                    (out.droppedChars + err.droppedChars)))
        }
        return ProcResult(
            code, out.text(), err.text(),
            droppedChars = out.droppedChars + err.droppedChars)
    }

    fun probeVersion(wrapper: File, env: Map<String, String>, cwd: File): String {
        val r = runCapture(listOf(wrapper.path, "--version"), env, cwd, 30)
        val out = (r.stdout + r.stderr).trim()
        if (r.exitCode != 0 || out.isEmpty()) {
            throw P3Error("opencode --version exit ${r.exitCode} output: " +
                out.ifEmpty { "<empty>" })
        }
        return out.lineSequence().first()
    }

    /**
     * Real ACP initialize handshake over stdio JSON-RPC. `available`
     * may only be reported when this succeeds. Returns the initialize
     * result; throws P3Error with full stderr on failure.
     */
    fun probeAcpInitialize(
        wrapper: File, env: Map<String, String>, cwd: File,
        timeoutSeconds: Long = 30,
    ): JSONObject {
        val session = AcpSession(listOf(wrapper.path, "acp"), env, cwd)
        try {
            val result = session.initialize(timeoutSeconds)
            if (!result.has("protocolVersion") || result.isNull("protocolVersion")) {
                throw P3Error("ACP initialize returned no protocolVersion: $result" +
                    "\nstderr: ${session.stderrText()}")
            }
            return result
        } catch (e: P3Error) {
            throw e
        } catch (e: Exception) {
            throw P3Error("ACP initialize failed: ${e.message}\nstderr: ${session.stderrText()}")
        } finally {
            session.close()
        }
    }

    /**
     * Install shim + opencode under <state>/p3; return wrapper path.
     * Idempotent: an existing verified binary is reused; an explicit
     * import always replaces it. Status file carries progress and the
     * full error text, never a stale line.
     */
    fun prepare(
        stateDir: File, shimDir: File, tarball: File? = null,
        download: Boolean = true, probe: Boolean = true,
        env: Map<String, String> = System.getenv(), cwd: File = stateDir,
    ): File {
        // Clear stale ACP evidence from a previous build/install so
        // the UI never shows an old "cannot load serve" as current.
        try { File(stateDir, "p3/acp-probe.log").delete() } catch (_: Exception) { }
        val pidBefore = appPid()
        appendDiag(stateDir, "prepare_start", mapOf(
            "app_pid_before" to pidBefore,
            "import" to (tarball != null), "probe" to probe))
        writeStatus(stateDir, if (tarball != null) "importing" else "preparing")
        try {
            val wrapper = prepareInner(
                stateDir, shimDir, tarball, download, probe, env, cwd)
            appendDiag(stateDir, "prepare_ok", mapOf(
                "app_pid_before" to pidBefore,
                "app_pid_after" to appPid(),
                "status" to readStatus(stateDir).optString("state")))
            return wrapper
        } catch (e: Exception) {
            appendDiag(stateDir, "prepare_error", mapOf(
                "app_pid_before" to pidBefore,
                "app_pid_after" to appPid(),
                "error" to (e.message ?: e.toString())))
            val prev = readStatus(stateDir)
            writeStatus(stateDir, "error", JSONObject()
                .put("error", e.toString())
                .put("error_code",
                    installErrorCode(e.message ?: e.toString()))
                .put("retryable", isRetryableDownload(e))
                .put("bytes_done", prev.optLong("bytes_done", 0))
                .put("bytes_total", prev.optLong("bytes_total", 0)))
            throw e
        }
    }

    private fun prepareInner(
        stateDir: File, shimDir: File, tarball: File?,
        download: Boolean, probe: Boolean,
        env: Map<String, String>, cwd: File,
    ): File {
        val p3 = File(stateDir, "p3")
        val libDir = File(p3, "lib")
        val binDir = File(p3, "bin")
        installShims(shimDir, libDir)
        val binary = File(p3, "opencode")
        if (tarball != null) {
            writeStatus(stateDir, "verifying", JSONObject()
                .put("bytes_done", if (tarball.isFile) tarball.length() else 0))
            verifyTarball(tarball)
            writeStatus(stateDir, "extracting")
            extractOpencode(tarball, binary)
        } else if (!(binary.isFile && binary.length() > 0)) {
            if (!download) throw P3Error("opencode binary absent and download disabled")
            val tmpTar = File(p3, "opencode.tar.gz")
            // Delete the tarball only after a successful extract: on
            // failure it (and any .tmp partial) stays on disk so the
            // next prepare resumes/reuses instead of re-downloading.
            downloadTarball(OPENCODE_URL, tmpTar, stateDir)
            writeStatus(stateDir, "verifying", JSONObject()
                .put("bytes_done", tmpTar.length()))
            verifyTarball(tmpTar)
            writeStatus(stateDir, "extracting")
            extractOpencode(tmpTar, binary)
            tmpTar.delete()
        }
        requireNonempty(binary, "opencode binary")
        val wrapper = writeWrapper(binDir, libDir, binary)
        val runEnv = sandboxEnv(env, stateDir)
        // Probes run opencode too: never with the big state dir as cwd.
        val probeCwd = resolveRunFolder(stateDir, cwd)
        val versionLine = if (probe) probeVersion(wrapper, runEnv, probeCwd) else ""
        val agent = JSONObject()
            .put("agent_id", "opencode")
            .put("display_name", "OpenCode")
            .put("installed", true)
            .put("executable", wrapper.canExecute())
            .put("version_verified", versionLine.isNotEmpty())
            .put("version", versionLine)
            .put("available", false)
            .put("acp_error", "")
        if (probe) {
            val logPath = File(p3, "acp-probe.log")
            agent.put("acp_probe_log", logPath.path)
            try {
                val result = probeAcpInitialize(wrapper, runEnv, probeCwd)
                agent.put("available", true)
                agent.put("acp_protocol_version", result.opt("protocolVersion"))
                logPath.writeText(
                    "time=${java.time.Instant.now()}\ncommand=${wrapper.path} acp\n" +
                        "result=ok\nprotocolVersion=${result.opt("protocolVersion")}\n" +
                        "response=$result\n")
            } catch (e: Exception) {
                agent.put("acp_error", "ACP initialize failed: ${e.message}")
                try {
                    logPath.writeText(
                        "time=${java.time.Instant.now()}\ncommand=${wrapper.path} acp\n" +
                            "result=failed\nerror=${e.message}\n")
                } catch (_: Exception) { }
            }
        }
        writeStatus(stateDir, "ready", JSONObject()
            .put("wrapper", wrapper.path)
            .put("opencode_port",
                runEnv["P3_OPENCODE_PORT"]?.toIntOrNull() ?: JSONObject.NULL)
            .put("opencode_instance_id",
                runEnv["P3_OPENCODE_INSTANCE_ID"] ?: "")
            .put("proxy_probe", proxyProbeDecision(runEnv).reason)
            .put("diag_log", diagPath(stateDir).path)
            .put("binary_bytes", binary.length())
            .put("agents", JSONArray().put(agent))
            .put("error", agent.optString("acp_error", "")))
        return wrapper
    }

    /** Agents for hello: opencode only when installed; available only after ACP probe. */
    fun helloAgents(stateDir: File): JSONArray {
        val status = readStatus(stateDir)
        val agents = status.optJSONArray("agents") ?: return JSONArray()
        val out = JSONArray()
        for (i in 0 until agents.length()) {
            val a = agents.optJSONObject(i) ?: continue
            if (!a.optBoolean("installed")) continue
            out.put(JSONObject()
                .put("agent_id", a.optString("agent_id", "opencode"))
                .put("display_name", a.optString("display_name", "OpenCode"))
                .put("kind", "cli")
                .put("protocol", "acp")
                .put("capabilities", JSONArray().put("dev"))
                .put("folder", workPath(stateDir).path)
                .put("available", a.optBoolean("available"))
                .put("source", "p3-native")
                .put("discovered", true)
                .put("version", a.optString("version", ""))
                .put("acp_error", a.optString("acp_error", "")))
        }
        return out
    }

    fun wrapperIfReady(stateDir: File): File? {
        val status = readStatus(stateDir)
        val agents = status.optJSONArray("agents") ?: return null
        for (i in 0 until agents.length()) {
            val a = agents.optJSONObject(i) ?: continue
            if (a.optString("agent_id") == "opencode" && a.optBoolean("available")) {
                val w = File(status.optString("wrapper", ""))
                if (w.isFile) return w
            }
        }
        return null
    }
}

/**
 * ACP model state from session/new, same shapes as hand_server.py
 * `_acp_model_state`: models.availableModels/currentModelId and
 * model configOptions. Malformed shapes yield no list, never invented.
 */
object AcpSessionModels {
    /** (available (modelId to name), currentModelId) */
    fun parse(payload: JSONObject?): Pair<List<Pair<String, String>>, String?> {
        if (payload == null) return emptyList<Pair<String, String>>() to null
        val models = mutableListOf<Pair<String, String>>()
        var current: String? = null
        fun add(id: String?, name: String?) {
            val mid = id?.trim().orEmpty()
            if (mid.isNotEmpty() && models.none { it.first == mid }) {
                models += mid to (name?.trim()?.takeIf { it.isNotEmpty() } ?: mid)
            }
        }
        val rawModels = payload.optJSONObject("models")
        if (rawModels != null) {
            val available = rawModels.optJSONArray("availableModels")
            if (available != null) {
                for (i in 0 until available.length()) {
                    val item = available.optJSONObject(i)
                    if (item != null) {
                        add(item.optString("modelId").ifBlank { item.optString("id") },
                            item.optString("name"))
                    } else {
                        add(available.optString(i), null)
                    }
                }
            }
            current = rawModels.optString("currentModelId").trim().takeIf { it.isNotEmpty() }
        }
        val options = payload.optJSONArray("configOptions")
        if (options != null) {
            for (i in 0 until options.length()) {
                val opt = options.optJSONObject(i) ?: continue
                if (opt.optString("category") != "model" && opt.optString("id") != "model") continue
                val items = opt.optJSONArray("options")
                if (items != null) {
                    for (j in 0 until items.length()) {
                        val item = items.optJSONObject(j)
                        if (item != null) {
                            add(item.optString("value")
                                .ifBlank { item.optString("modelId") }
                                .ifBlank { item.optString("id") }, item.optString("name"))
                        } else {
                            add(items.optString(j), null)
                        }
                    }
                }
                opt.optString("currentValue").trim().takeIf { it.isNotEmpty() }
                    ?.let { current = it }
            }
        }
        return models to current
    }
}

/**
 * Minimal ACP client: JSON-RPC 2.0 newline-delimited over stdio.
 * Handles session/update notifications, permission requests (first
 * allow option, else cancelled), fs read/write inside the authorized
 * folder, and rejects unknown server requests with -32601 — the same
 * surface the Python acp_client exposed for the P3 agent.
 */
class AcpSession(
    argv: List<String>, env: Map<String, String>, cwd: File,
    private val authorizedFolder: File? = null,
) {
    private val proc: Process
    private val writer: java.io.BufferedWriter
    private val lineReader: TimedLineReader
    private val stderrBuf = StringBuilder()
    private var stderrDroppedChars = 0L
    private var nextId = 1
    @Volatile private var closed = false
    // HOME is the Hand state dir in every production caller
    // (sandboxEnv pins it), so diag evidence lands next to
    // p3-status.json without changing caller signatures.
    private val diagStateDir: File? =
        env["HOME"]?.takeIf { it.isNotBlank() }?.let { File(it) }
    private val label: String = listOfNotNull(
        argv.firstOrNull()?.let { File(it).name },
        argv.getOrNull(1)?.takeIf { !it.startsWith("/") },
    ).joinToString(" ")
    private val appPidBefore: Long = P3Native.appPid()

    init {
        val pb = ProcessBuilder(argv).directory(cwd)
        pb.environment().clear()
        pb.environment().putAll(env)
        proc = pb.start()
        diagStateDir?.let {
            P3Native.appendDiag(it, "acp_start", mapOf(
                "cmd" to label,
                "app_pid_before" to appPidBefore,
                "child_pid" to P3Native.processPid(proc),
                "port" to (env["P3_OPENCODE_PORT"] ?: ""),
                "proxy_probe" to
                    P3Native.proxyProbeDecision(env).reason))
        }
        writer = proc.outputStream.bufferedWriter()
        lineReader = TimedLineReader(proc.inputStream)
        Thread {
            try {
                val reader = InputStreamReader(
                    proc.errorStream, Charsets.UTF_8)
                val chunk = CharArray(8192)
                while (true) {
                    val n = reader.read(chunk)
                    if (n < 0) break
                    synchronized(stderrBuf) {
                        stderrBuf.append(chunk, 0, n)
                        if (stderrBuf.length > 64_000) {
                            val drop = stderrBuf.length - 64_000
                            stderrDroppedChars += drop
                            stderrBuf.delete(0, drop)
                        }
                    }
                }
            } catch (_: Exception) { }
        }.apply { isDaemon = true; name = "acp-stderr"; start() }
    }

    fun stderrText(): String = synchronized(stderrBuf) {
        if (stderrDroppedChars > 0) {
            "[stderr truncated: $stderrDroppedChars chars dropped, " +
                "keeping last 64000]\n" + stderrBuf.toString()
        } else {
            stderrBuf.toString()
        }
    }
    fun isAlive(): Boolean = proc.isAlive

    private fun logExit(event: String, killed: List<Long> = emptyList()) {
        val code = try {
            if (proc.isAlive) null else proc.exitValue()
        } catch (_: Exception) {
            null
        }
        diagStateDir?.let {
            P3Native.appendDiag(it, event, mapOf(
                "cmd" to label,
                "app_pid_before" to appPidBefore,
                "app_pid_after" to P3Native.appPid(),
                "exit" to (code?.let { c -> P3Native.describeExit(c) }
                    ?: "still_running"),
                "killed_descendants" to killed.joinToString(",")))
        }
    }

    /** Kill the ACP child and its serve/tool descendants. */
    fun destroy() {
        val killed = P3Native.killProcessTree(proc)
        proc.waitFor(2, TimeUnit.SECONDS)
        logExit("acp_destroy", killed)
    }

    fun close() {
        if (closed) return
        closed = true
        try { writer.close() } catch (_: Exception) { }
        if (!proc.waitFor(2, TimeUnit.SECONDS)) {
            val killed = P3Native.killProcessTree(proc)
            proc.waitFor(2, TimeUnit.SECONDS)
            logExit("acp_close_killed", killed)
        } else {
            logExit("acp_exit")
        }
    }

    @Synchronized
    private fun send(msg: JSONObject) {
        writer.write(msg.toString())
        writer.write("\n")
        writer.flush()
    }

    fun request(
        method: String, params: JSONObject, timeoutSeconds: Long,
        onUpdate: ((kind: String, text: String) -> Unit)? = null,
        idleTimeoutSeconds: Long = 0,
    ): JSONObject {
        val id = nextId++
        send(JSONObject().put("jsonrpc", "2.0").put("id", id)
            .put("method", method).put("params", params))
        val deadline = System.currentTimeMillis() + timeoutSeconds * 1000
        var lastLineAt = System.currentTimeMillis()
        while (true) {
            val remaining = deadline - System.currentTimeMillis()
            if (remaining <= 0) {
                throw P3Native.P3Error("ACP $method timed out after ${timeoutSeconds}s" +
                    "\nstderr: ${stderrText()}")
            }
            // Idle deadline: a prompt with zero ACP output for this
            // long is hung inside opencode/provider (319 silent hang
            // to the 300s cap); fail with stderr instead of waiting
            // out the whole budget.
            val idleLeft = if (idleTimeoutSeconds > 0) {
                idleTimeoutSeconds * 1000 -
                    (System.currentTimeMillis() - lastLineAt)
            } else Long.MAX_VALUE
            if (idleLeft <= 0) {
                throw P3Native.P3Error(
                    "ACP $method 空闲超时：${idleTimeoutSeconds} 秒无任何输出" +
                    "（opencode/模型代理疑似挂死，已提前终止）" +
                    "\nstderr: ${stderrText()}")
            }
            val line = readLineWithTimeout(minOf(remaining, idleLeft))
                ?: throw P3Native.P3Error(
                    if (idleTimeoutSeconds > 0 &&
                        System.currentTimeMillis() - lastLineAt >=
                            idleTimeoutSeconds * 1000 && proc.isAlive) {
                        "ACP $method 空闲超时：${idleTimeoutSeconds} 秒无任何输出" +
                        "（opencode/模型代理疑似挂死，已提前终止）" +
                        "\nstderr: ${stderrText()}"
                    } else
                    if (proc.isAlive) {
                        // Still running but silent past the deadline:
                        // that is a timeout, not a closed stdout
                        // (314 misreported it and hid the real cause).
                        "ACP $method timed out after ${timeoutSeconds}s" +
                            " (process still running, no output)" +
                            "\nstderr: ${stderrText()}"
                    } else {
                        "ACP stdout closed waiting for $method" +
                            " (${P3Native.describeExit(proc.exitValue())})" +
                            "\nstderr: ${stderrText()}"
                    })
            lastLineAt = System.currentTimeMillis()
            if (line.isBlank()) continue
            val msg = try { JSONObject(line) } catch (_: Exception) { continue }
            if (msg.optInt("id", -1) == id && (msg.has("result") || msg.has("error"))) {
                if (msg.has("error") && !msg.isNull("error")) {
                    val err = msg.optJSONObject("error")
                    throw P3Native.P3Error(
                        "ACP $method error: ${err?.optString("message") ?: msg.opt("error")}" +
                            "\nstderr: ${stderrText()}")
                }
                return msg.optJSONObject("result") ?: JSONObject().put("value", msg.opt("result"))
            }
            when (msg.optString("method")) {
                "session/update" -> {
                    val update = msg.optJSONObject("params")?.optJSONObject("update")
                    val (kind, text) = extractUpdate(update)
                    if (text.isNotEmpty()) {
                        onUpdate?.invoke(kind, text)
                    } else {
                        // tool_call/plan/status updates are liveness
                        // evidence; surface them instead of silence.
                        val what = update?.optString("sessionUpdate")
                            .orEmpty().ifBlank { "update" }
                        onUpdate?.invoke("status", "OpenCode 状态：$what")
                    }
                }
                "session/request_permission" -> {
                    val p = msg.optJSONObject("params") ?: JSONObject()
                    val options = p.optJSONArray("options")
                    var chosen: String? = null
                    if (options != null) {
                        for (i in 0 until options.length()) {
                            val opt = options.optJSONObject(i) ?: continue
                            if (opt.optString("kind").startsWith("allow")) {
                                chosen = opt.optString("optionId")
                                break
                            }
                        }
                    }
                    val outcome = if (chosen != null) {
                        JSONObject().put("outcome", "selected").put("optionId", chosen)
                    } else {
                        JSONObject().put("outcome", "cancelled")
                    }
                    send(JSONObject().put("jsonrpc", "2.0").put("id", msg.opt("id"))
                        .put("result", JSONObject().put("outcome", outcome)))
                }
                "fs/read_text_file", "fs/write_text_file" -> {
                    val p = msg.optJSONObject("params") ?: JSONObject()
                    try {
                        val path = p.optString("path")
                        val root = authorizedFolder?.canonicalFile
                            ?: throw P3Native.P3Error("fs access not authorized")
                        val target = File(path).canonicalFile
                        if (target.path != root.path &&
                            !target.path.startsWith(root.path + File.separator)) {
                            throw P3Native.P3Error("fs path outside authorized workspace")
                        }
                        val result = if (msg.optString("method") == "fs/read_text_file") {
                            JSONObject().put("content", target.readText())
                        } else {
                            target.parentFile?.mkdirs()
                            target.writeText(p.optString("content"))
                            JSONObject()
                        }
                        send(JSONObject().put("jsonrpc", "2.0").put("id", msg.opt("id"))
                            .put("result", result))
                    } catch (e: Exception) {
                        send(JSONObject().put("jsonrpc", "2.0").put("id", msg.opt("id"))
                            .put("error", JSONObject().put("code", -32603)
                                .put("message", e.message ?: "fs error")))
                    }
                }
                else -> {
                    if (msg.has("id") && msg.optString("method").isNotEmpty()) {
                        send(JSONObject().put("jsonrpc", "2.0").put("id", msg.opt("id"))
                            .put("error", JSONObject().put("code", -32601)
                                .put("message", "Method not supported by client: " +
                                    msg.optString("method"))))
                    }
                }
            }
        }
    }

    private fun readLineWithTimeout(timeoutMs: Long): String? =
        lineReader.readLine(timeoutMs) { proc.isAlive }

    /** (kind, text): thought folds into the process line, message is body. */
    private fun extractUpdate(update: JSONObject?): Pair<String, String> {
        if (update == null) return "message" to ""
        val kind = when (update.optString("sessionUpdate")) {
            "agent_message_chunk" -> "message"
            "agent_thought_chunk" -> "thought"
            else -> return "message" to ""
        }
        val content = update.optJSONObject("content") ?: return kind to ""
        val text = if (content.optString("type") == "text") content.optString("text") else ""
        return kind to text
    }

    fun initialize(timeoutSeconds: Long = 30): JSONObject = request(
        "initialize",
        JSONObject()
            .put("protocolVersion", 1)
            .put("clientCapabilities", JSONObject()
                .put("fs", JSONObject().put("readTextFile", true).put("writeTextFile", true))
                .put("terminal", false))
            .put("clientInfo", JSONObject()
                .put("name", "wherevercode-hand").put("version", "1.0.0")),
        timeoutSeconds,
    )

    fun sessionNew(cwd: File, timeoutSeconds: Long = 30): String =
        sessionNewResult(cwd, timeoutSeconds).optString("sessionId")

    /** session/new raw result (sessionId + models state for the picker). */
    fun sessionNewResult(cwd: File, timeoutSeconds: Long = 30): JSONObject {
        val result = request("session/new", JSONObject()
            .put("cwd", cwd.path).put("mcpServers", JSONArray()), timeoutSeconds)
        if (result.optString("sessionId").isEmpty()) {
            throw P3Native.P3Error("ACP session/new returned no sessionId: $result")
        }
        return result
    }

    fun sessionSetModel(sessionId: String, modelId: String, timeoutSeconds: Long = 15) {
        request("session/set_model", JSONObject()
            .put("sessionId", sessionId).put("modelId", modelId), timeoutSeconds)
    }

    fun sessionPrompt(
        sessionId: String, prompt: String, timeoutSeconds: Long,
        onUpdate: ((kind: String, text: String) -> Unit)? = null,
    ): JSONObject {
        val output = StringBuilder()
        val thought = StringBuilder()
        val result = request("session/prompt", JSONObject()
            .put("sessionId", sessionId)
            .put("prompt", JSONArray().put(
                JSONObject().put("type", "text").put("text", prompt))),
            timeoutSeconds, { kind, text ->
            if (kind == "thought") thought.append(text)
            else if (kind == "message") output.append(text)
            onUpdate?.invoke(kind, text)
        }, idleTimeoutSeconds = minOf(600L,
                maxOf(180L, timeoutSeconds / 2)))
        return JSONObject()
            .put("output", output.toString())
            .put("thought", thought.toString())
            .put("stopReason", result.optString("stopReason", "end_turn"))
            .put("result", result)
    }
}


/**
 * Deadline-bound line reader over a child process stdout.
 * BufferedReader.ready()+readLine() blocks forever on a partial line
 * with no newline (316 real device: run hung with zero frames past
 * every timeout). This reader polls available() and never blocks
 * past the deadline; a partial line at deadline is a timeout (null).
 */
class TimedLineReader(private val input: java.io.InputStream) {
    private val buf = StringBuilder()
    fun readLine(timeoutMs: Long, alive: () -> Boolean): String? {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (true) {
            val nl = buf.indexOf("\n")
            if (nl >= 0) {
                val line = buf.substring(0, nl).trimEnd('\r')
                buf.delete(0, nl + 1)
                return line
            }
            val remaining = deadline - System.currentTimeMillis()
            if (remaining <= 0) return null
            val avail = try { input.available() } catch (_: Exception) { 0 }
            if (avail > 0) {
                val chunk = ByteArray(minOf(avail, 8192))
                val n = try { input.read(chunk) } catch (_: Exception) { -1 }
                if (n < 0) {
                    if (buf.isNotEmpty()) {
                        val line = buf.toString(); buf.setLength(0); return line
                    }
                    return null
                }
                buf.append(String(chunk, 0, n, Charsets.UTF_8))
                continue
            }
            if (!alive()) {
                // Process ended: drain once more, else closed.
                val a2 = try { input.available() } catch (_: Exception) { 0 }
                if (a2 <= 0) {
                    if (buf.isNotEmpty()) {
                        val line = buf.toString(); buf.setLength(0); return line
                    }
                    return null
                }
                continue
            }
            Thread.sleep(minOf(20L, remaining))
        }
    }
}
