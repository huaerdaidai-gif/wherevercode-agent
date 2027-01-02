package wherevercode.agent.core.hand

import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import org.json.JSONArray
import org.json.JSONObject
import wherevercode.agent.core.security.DeviceKeys
import wherevercode.agent.rustcore.RustRuntimeRules

/**
 * Native Hand server: Kotlin replacement for the embedded-Python
 * hand_server.py host path (app-host). Same wire protocol, same state
 * files, so existing pairings/grants survive the Python removal:
 *
 *  - TCP 18743, 4-byte BE length frames (max 4 MiB), plaintext hello
 *    (seal_version 2 + 32B challenge, strict; v1 only when explicitly
 *    allowed), health probe, sealed dispatch via SealedCodec.
 *  - Pairing: 6-digit one-time code, 5 min TTL, 5 fails -> 15 min
 *    lock, paired_clients.json APPROVED/PENDING/REVOKED.
 *  - Dispatch: list/read/write/run/authorize_project_folder with the
 *    same task-credential verification (HMAC over canonical payload,
 *    signing key HKDF from session key) and folder authorization.
 *  - run: only registered agents; opencode via P3Native ACP
 *    (initialize -> session/new -> session/prompt, progress frames),
 *    other agents.json commands as plain subprocesses. Control
 *    stop/pause/resume/change_goal with stopped_tasks.json.
 *  - Outbound TCP relay (role=hand): challenge/proof registration,
 *    heartbeat, reconnect backoff, DATA sessions bridged into the
 *    same connection handler.
 *  - WebSocket /events with single-use tickets issued over the
 *    sealed channel; device.info + agent.run.* events.
 *
 * Honest gaps vs the Python host (reported, never faked): GUI device
 * control (screen capture/click) and Hand self-update are not
 * implemented natively; those admin actions return an explicit
 * command_not_allowed error. NAT/mDNS discovery are not ported.
 */
class NativeHandServer(
    private val stateDir: File,
    val deviceId: String = "app-host",
    private val displayName: String = "App Host",
    val port: Int = DEFAULT_PORT,
    private val allowV1: Boolean = true,
    private val onRelayConfig: ((String, String) -> Unit)? = null,
    private val opencodeEnvProvider: (() -> Map<String, String>)? = null,
    private val screenHandler: ((String, JSONObject) -> JSONObject)? = null,
) {
    private val lock = Any()
    private val random = SecureRandom()
    private val startedAt = System.currentTimeMillis()
    @Volatile private var serverSocket: ServerSocket? = null
    @Volatile private var running = false
    @Volatile private var frameRecvRunning = false
    private var relay: RelayBridge? = null
    @Volatile var relayAddress: String = ""
        private set
    @Volatile private var relaySecret: String = ""
    @Volatile private var relayConfigError: String = ""

    private val privateKey: ByteArray
    val publicKey: ByteArray

    private val processes = ConcurrentHashMap<String, Process>()
    private val acpSessions = ConcurrentHashMap<String, AcpSession>()
    private val taskMeta = ConcurrentHashMap<String, JSONObject>()
    private val revokedTasks: MutableSet<String> =
        ConcurrentHashMap.newKeySet<String>().apply {
            addAll(loadJsonArray("stopped_tasks.json").let { arr ->
                (0 until arr.length()).mapNotNull { arr.optString(it).ifEmpty { null } }
            })
        }
    private val wsTokens = ConcurrentHashMap<String, Pair<String, Long>>()
    private val wsSubscribers = ConcurrentHashMap.newKeySet<WsSubscriber>()

    init {
        stateDir.mkdirs()
        val keyFile = File(stateDir, "server_key.json")
        var priv: ByteArray? = null
        var pub: ByteArray? = null
        try {
            val data = JSONObject(keyFile.readText())
            val p = Base64.getDecoder().decode(data.getString("private_key_b64"))
            val u = Base64.getDecoder().decode(data.getString("public_key_b64"))
            if (p.size == 32 && u.size == 32) { priv = p; pub = u }
        } catch (_: Exception) { }
        if (priv == null || pub == null) {
            val kp = DeviceKeys.generateKeyPair()
            priv = kp.privateKey; pub = kp.publicKey
            val tmp = File(keyFile.path + ".tmp")
            tmp.writeText(JSONObject()
                .put("private_key_b64", b64(priv))
                .put("public_key_b64", b64(pub)).toString())
            check(tmp.renameTo(keyFile)) { "server key rename failed" }
        }
        privateKey = priv; publicKey = pub
    }

    fun fingerprint(): String =
        MessageDigest.getInstance("SHA-256").digest(publicKey)
            .joinToString("") { "%02x".format(it) }

    fun isRunning(): Boolean = running
    fun relayRegistered(): Boolean = relay?.registered == true
    fun relayHasSecret(): Boolean = relaySecret.isNotBlank()
    fun relayLastError(): String = relay?.lastError ?: relayConfigError

    fun start() {
        if (running) return
        val ss = ServerSocket()
        ss.reuseAddress = true
        ss.bind(InetSocketAddress(port))
        serverSocket = ss
        running = true
        Thread {
            while (running) {
                val conn = try { ss.accept() } catch (_: Exception) { break }
                Thread { handleSocket(conn) }.apply {
                    isDaemon = true; name = "native-hand-conn"; start()
                }
            }
        }.apply { isDaemon = true; name = "native-hand-accept"; start() }
        // Shadow Rust TCP frame listener beside the legacy server:
        // loopback-only bind (ephemeral port) + recv loop with a
        // short timeout so the runtime lock is never held long.
        // Legacy accept loop above stays authoritative; no bind
        // verdict (runtime uninitialised) means no shadow listener.
        val bound = RustRuntimeRules.tcpBind("127.0.0.1:0", 256)
        if (bound != null) {
            frameRecvRunning = true
            Thread {
                while (running && frameRecvRunning) {
                    val frame = RustRuntimeRules.tcpRecv(25L)
                    if (frame == null) {
                        try { Thread.sleep(25L) } catch (_: Exception) { }
                    }
                }
            }.apply { isDaemon = true; name = "rust-frame-recv"; start() }
        }
    }

    fun stop() {
        frameRecvRunning = false
        running = false
        relay?.close(); relay = null
        try { serverSocket?.close() } catch (_: Exception) { }
        serverSocket = null
        processes.values.forEach { it.destroyForcibly() }
        acpSessions.values.forEach { it.destroy() }
    }

    /** Re-point the outbound relay without restarting the listener. */
    @Synchronized
    fun setRelay(address: String, secret: String) {
        relay?.close(); relay = null
        relayAddress = address; relaySecret = secret
        relayConfigError = when {
            address.isBlank() -> ""
            secret.isBlank() ->
                "relay secret missing: auto-config has not supplied a token yet"
            else -> ""
        }
        if (address.isNotBlank() && secret.isNotBlank()) {
            relay = RelayBridge(address, secret, deviceId,
                handler = { input, output, label ->
                    handleConnection(input, output, label)
                },
                audit = { event, error ->
                    audit(JSONObject().put("event", event)
                        .put("error", error.take(300)))
                }).also { it.start() }
        }
    }

    // -- state files ----------------------------------------------------

    private fun loadJson(name: String): JSONObject = try {
        JSONObject(File(stateDir, name).readText())
    } catch (_: Exception) { JSONObject() }

    private fun loadJsonArray(name: String): JSONArray = try {
        JSONArray(File(stateDir, name).readText())
    } catch (_: Exception) { JSONArray() }

    private fun saveJson(name: String, data: Any) {
        val tmp = File(stateDir, "$name.tmp")
        tmp.writeText(data.toString())
        check(tmp.renameTo(File(stateDir, name))) { "state rename failed: $name" }
    }

    private fun audit(event: JSONObject) {
        try {
            synchronized(lock) {
                File(stateDir, "audit.jsonl").appendText(
                    event.put("ts", System.currentTimeMillis() / 1000).toString() + "\n")
            }
        } catch (_: Exception) { }
    }

    // -- pairing --------------------------------------------------------

    fun rotatePairCode(): String {
        val code = "%06d".format(random.nextInt(1_000_000))
        val now = System.currentTimeMillis() / 1000
        synchronized(lock) {
            saveJson("pair_code.json", JSONObject()
                .put("code", code).put("created_at", now)
                .put("expires_at", now + PAIR_CODE_TTL_SECONDS)
                .put("consumed", false).put("revoked", false))
        }
        audit(JSONObject().put("event", "pair_code_rotated"))
        return code
    }

    fun pairCodeInfo(): JSONObject {
        val now = System.currentTimeMillis() / 1000
        val data = loadJson("pair_code.json")
        if (!data.has("expires_at") || !data.has("created_at")) {
            return JSONObject().put("status", "NONE").put("code", "")
                .put("remaining_seconds", 0)
        }
        val code = data.optString("code")
        return when {
            data.optBoolean("revoked") -> JSONObject().put("status", "REVOKED")
                .put("code", code).put("remaining_seconds", 0)
            data.optBoolean("consumed") -> JSONObject().put("status", "CONSUMED")
                .put("code", code).put("remaining_seconds", 0)
            data.optLong("expires_at") <= now -> JSONObject().put("status", "EXPIRED")
                .put("code", code).put("remaining_seconds", 0)
            else -> JSONObject().put("status", "ACTIVE").put("code", code)
                .put("remaining_seconds", data.optLong("expires_at") - now)
        }
    }

    fun getOrCreatePairCode(): String {
        val info = pairCodeInfo()
        return if (info.optString("status") == "ACTIVE") info.optString("code")
        else rotatePairCode()
    }

    /** Returns (ok, errorCode, messageZh). Same rules as Python. */
    fun checkPairCode(code: String, clientId: String): Triple<Boolean, String, String> {
        val now = System.currentTimeMillis() / 1000
        synchronized(lock) {
            val attempts = loadJson("pair_attempts.json")
            val entry = attempts.optJSONObject(clientId) ?: JSONObject()
            val lockedUntil = entry.optLong("locked_until", 0)
            if (lockedUntil > now) {
                return Triple(false, ERR_PAIR_CODE_LOCKED,
                    "配对尝试次数过多，设备已被临时锁定（剩余锁定时间 ${lockedUntil - now} 秒）")
            }
            val data = loadJson("pair_code.json")
            if (!data.has("expires_at") || data.optString("code").isEmpty()) {
                return Triple(false, ERR_PAIR_CODE_EXPIRED, "目标机当前无有效配对码")
            }
            if (data.optBoolean("revoked")) {
                return Triple(false, ERR_PAIR_CODE_EXPIRED, "配对码已被手动撤销作废")
            }
            if (data.optBoolean("consumed")) {
                return Triple(false, ERR_PAIR_CODE_CONSUMED,
                    "该配对码已被其他设备配对使用并作废（一次性安全配对码）")
            }
            if (now > data.optLong("expires_at")) {
                return Triple(false, ERR_PAIR_CODE_EXPIRED, "配对码已过期（超过 5 分钟有效时间）")
            }
            val expected = data.optString("code").trim()
            if (MessageDigest.isEqual(code.trim().toByteArray(), expected.toByteArray())) {
                data.put("consumed", true).put("consumed_at", now)
                    .put("consumed_by", clientId)
                saveJson("pair_code.json", data)
                attempts.remove(clientId)
                saveJson("pair_attempts.json", attempts)
                return Triple(true, "", "")
            }
            val fails = entry.optInt("fails", 0) + 1
            val newEntry = JSONObject().put("fails", fails)
                .put("last_failed_at", now).put("locked_until", 0)
            if (fails >= PAIR_CODE_MAX_FAILS) {
                newEntry.put("locked_until", now + PAIR_CODE_LOCK_SECONDS)
                attempts.put(clientId, newEntry)
                saveJson("pair_attempts.json", attempts)
                return Triple(false, ERR_PAIR_CODE_LOCKED,
                    "配对码连续输错 $fails 次，已锁定 15 分钟")
            }
            attempts.put(clientId, newEntry)
            saveJson("pair_attempts.json", attempts)
            return Triple(false, ERR_PAIR_CODE_WRONG,
                "配对码不对（已错误 $fails 次，剩余尝试次数：${PAIR_CODE_MAX_FAILS - fails} 次）")
        }
    }

    private fun noteClientHello(clientId: String, pubB64: String): String {
        synchronized(lock) {
            val clients = loadJson("paired_clients.json")
            val entry = clients.optJSONObject(clientId)
            if (entry == null) {
                clients.put(clientId, JSONObject()
                    .put("public_key_b64", pubB64).put("status", "PENDING")
                    .put("added_at", System.currentTimeMillis() / 1000))
                saveJson("paired_clients.json", clients)
                return "PENDING"
            }
            if (entry.optString("public_key_b64") != pubB64) return "KEY_MISMATCH"
            return entry.optString("status", "PENDING")
        }
    }

    fun clientStatus(clientId: String): String? =
        loadJson("paired_clients.json").optJSONObject(clientId)?.optString("status")

    private fun approveClient(clientId: String, pubB64: String) {
        synchronized(lock) {
            val clients = loadJson("paired_clients.json")
            val entry = clients.optJSONObject(clientId) ?: JSONObject()
                .put("public_key_b64", pubB64)
                .put("added_at", System.currentTimeMillis() / 1000)
            entry.put("status", "APPROVED")
                .put("approved_at", System.currentTimeMillis() / 1000)
            clients.put(clientId, entry)
            saveJson("paired_clients.json", clients)
        }
    }

    // -- agents / authorization ------------------------------------------

    fun agents(): JSONArray {
        val out = P3Native.helloAgents(stateDir)
        val seen = (0 until out.length()).map {
            out.optJSONObject(it)?.optString("agent_id") ?: ""
        }.toMutableSet()
        val raw = loadJson("agents.json")
        val keys = raw.keys()
        while (keys.hasNext()) {
            val agentId = keys.next()
            if (agentId in seen) continue
            val cfg = raw.optJSONObject(agentId) ?: continue
            val command = cfg.optJSONArray("command")
            val exe = command?.optString(0) ?: ""
            val available = exe.isNotEmpty() && File(exe).exists()
            out.put(JSONObject()
                .put("agent_id", agentId)
                .put("display_name", cfg.optString("display_name", agentId))
                .put("kind", cfg.optString("kind", "agent"))
                .put("capabilities", cfg.optJSONArray("capabilities") ?: JSONArray())
                .put("folder", cfg.optString("folder", ""))
                .put("available", available)
                .put("source", "agents-json")
                .put("discovered", available))
        }
        return out
    }

    private fun agentCommand(agentId: String): List<String>? {
        if (agentId == "opencode") {
            val wrapper = P3Native.wrapperIfReady(stateDir) ?: return null
            return listOf(wrapper.path, "acp")
        }
        val cfg = loadJson("agents.json").optJSONObject(agentId) ?: return null
        val command = cfg.optJSONArray("command") ?: return null
        val argv = (0 until command.length()).map { command.optString(it) }
        return argv.ifEmpty { null }
    }

    fun authorizedFolders(agentId: String, clientId: String?): List<String> {
        val folders = mutableListOf<String>()
        val auth = loadJson("auth.json")
        fun addEntry(entry: Any?) {
            when (entry) {
                is JSONArray -> for (i in 0 until entry.length()) folders.add(entry.optString(i))
                is JSONObject -> {
                    entry.optJSONArray("folders")?.let { a ->
                        for (i in 0 until a.length()) folders.add(a.optString(i))
                    }
                    entry.optJSONArray("authorized_project_folders")?.let { a ->
                        for (i in 0 until a.length()) folders.add(a.optString(i))
                    }
                }
            }
        }
        addEntry(auth.opt(agentId)); addEntry(auth.opt("*"))
        // Default opencode folder: only the small work dir (where
        // default runs actually execute, see
        // P3Native.resolveRunFolder) is an authorized root. The
        // state dir itself must NEVER be a recursive authorized
        // root: it also holds the p3 binary, xdg, tmp and config
        // trees. Credentials issued for exactly the state dir stay
        // valid via the exact-match compat in dispatch /
        // verifyCredential, with the operation root mapped to the
        // work dir. Creating it here keeps the isDirectory filter
        // below from dropping it.
        if (agentId == "opencode") {
            folders.add(P3Native.workDir(stateDir).path)
        }
        loadJson("agents.json").optJSONObject(agentId)?.optString("folder")
            ?.takeIf { it.isNotEmpty() }?.let { folders.add(it) }
        if (clientId != null) {
            val grants = loadJson("project_grants.json")
            for (owner in listOf(clientId, "*")) {
                val byAgent = grants.optJSONObject(owner) ?: continue
                for (key in listOf(agentId, "*")) {
                    byAgent.optJSONArray(key)?.let { a ->
                        for (i in 0 until a.length()) folders.add(a.optString(i))
                    }
                }
            }
        }
        val stateCanon = stateDir.canonicalPath
        return folders.filter { it.isNotEmpty() }
            .map { canonicalFolder(it) }
            .filter { it != "/" && File(it).isDirectory }
            // Even if auth.json / agents.json / project grants name
            // the state dir (or an ancestor of it) for opencode, it
            // must not become a recursive grant over the whole
            // hand-host tree. Explicit project folders elsewhere,
            // and the work dir itself, are preserved.
            .filter {
                agentId != "opencode" || run {
                    val canon = File(it).canonicalPath
                    canon != stateCanon &&
                        !stateCanon.startsWith(canon + File.separator)
                }
            }
            .distinct()
    }

    // -- connection handling ----------------------------------------------

    private fun handleSocket(conn: Socket) {
        try {
            conn.soTimeout = 30_000
            handleConnection(conn.inputStream, conn.outputStream,
                conn.remoteSocketAddress?.toString() ?: "?") { conn.soTimeout = it }
        } catch (e: Exception) {
            audit(JSONObject().put("event", "connection_error")
                .put("error", e.toString().take(200)))
        } finally {
            try { conn.close() } catch (_: Exception) { }
        }
    }

    /**
     * One connection: optional WS upgrade (GET), else hello frame +
     * one sealed request frame, exactly like the Python host.
     * [setTimeoutMs] adjusts the socket read timeout when available.
     */
    fun handleConnection(
        input: InputStream, output: OutputStream, label: String,
        setTimeoutMs: (Int) -> Unit = {},
    ) {
        val prefix = readExact(input, 4) ?: return
        if (prefix[0] == 'G'.code.toByte() && prefix[1] == 'E'.code.toByte() &&
            prefix[2] == 'T'.code.toByte()) {
            handleWebSocket(input, output, prefix)
            return
        }
        val helloRaw = readFrameWithPrefix(input, prefix) ?: return
        val hello = try { JSONObject(String(helloRaw, Charsets.UTF_8)) }
            catch (_: Exception) { return }
        if (hello.optString("type") == "wherevercode_health" &&
            hello.optInt("version", -1) == VERSION) {
            writeFrame(output, JSONObject()
                .put("type", "wherevercode_health_ok").put("version", VERSION)
                .put("device_id", deviceId).put("pid", androidPid())
                .put("fingerprint", fingerprint())
                .put("uptime_seconds",
                    (System.currentTimeMillis() - startedAt) / 1000.0)
                .put("agents_count", agents().length())
                .toString().toByteArray(Charsets.UTF_8))
            return
        }
        if (hello.optString("type") != "wherevercode_hello" ||
            hello.optInt("version", -1) != VERSION) return
        val clientId = hello.optString("device_id")
        val clientPubB64 = hello.optString("public_key_b64")
        if (clientId.isEmpty() || clientPubB64.isEmpty()) return
        val clientPub = try { Base64.getDecoder().decode(clientPubB64) }
            catch (_: Exception) { return }
        if (clientPub.size != 32) return
        val status = noteClientHello(clientId, clientPubB64)

        // seal_version strict: missing = v1 legacy, integer 1/2 only.
        val sealVersion: Int = when {
            !hello.has("seal_version") -> 1
            hello.opt("seal_version") is Int && hello.optInt("seal_version") in 1..2 ->
                hello.optInt("seal_version")
            else -> return
        }
        val challenge = try {
            Base64.getDecoder().decode(hello.optString("challenge_b64", ""))
        } catch (_: Exception) { ByteArray(0) }
        if (sealVersion == 2 && challenge.size != 32) return
        if (sealVersion == 1 && !allowV1) return
        val sessionId = ByteArray(16).also { random.nextBytes(it) }
        val transcript = SealedCodec.transcript(
            deviceId, clientId, publicKey, clientPub, sessionId, VERSION, "hand",
            if (challenge.size == 32) challenge else ByteArray(0))
        val reply = JSONObject()
            .put("type", "wherevercode_hello").put("version", VERSION)
            .put("device_id", deviceId).put("display_name", displayName)
            .put("public_key_b64", b64(publicKey))
            .put("agents", agents())
            .put("provider_probes", JSONArray())
            .put("client_status", status)
            .put("hand_version", "native-1")
            .put("update_supported", false)
            .put("seal_version", sealVersion)
            .put("session_id_b64", b64(sessionId))
            .put("transcript_hash", MessageDigest.getInstance("SHA-256")
                .digest(transcript).joinToString("") { "%02x".format(it) })
            .put("extensions", JSONObject())
            .put("device_control", JSONObject()
                .put("gui_available", false)
                .put("note", "原生 Hand 主机：无 GUI 设备控制"))
            .put("nat", JSONObject().put("udp_port", port)
                .put("reflexive", "").put("candidates", JSONArray()).put("relay", ""))
        writeFrame(output, reply.toString().toByteArray(Charsets.UTF_8))
        audit(JSONObject().put("event", "hello").put("client", clientId)
            .put("status", status))

        val sessionKey = try {
            DeviceKeys.deriveSessionKey(privateKey, clientPub)
        } catch (_: Exception) { return }
        val channel = Channel(output, sessionKey, sessionId, transcript,
            sealVersion, clientId)
        if (status != "APPROVED") {
            handlePendingPairing(input, channel, clientId, clientPubB64, status, setTimeoutMs)
            return
        }
        setTimeoutMs((DEFAULT_TIMEOUT_SECONDS + 60) * 1000)
        val sealed = readFrame(input) ?: return
        val envelope = channel.open(sealed) ?: return
        if (sealVersion == 2 && envelope.has("seq") && envelope.optLong("seq", 1) != 1L) return
        when (envelope.optString("type")) {
            "cross_device_pair_confirm" -> {
                if (envelope.optInt("version", -1) != VERSION) return
                val code = envelope.optString("code").trim()
                if (code.isNotEmpty()) {
                    val (ok, errCode, reason) = checkPairCode(code, clientId)
                    if (!ok && errCode == ERR_PAIR_CODE_LOCKED) {
                        channel.error(envelope, 1, errCode, reason); return
                    }
                }
                channel.send(envelope, "cross_device_pair_approved",
                    JSONObject().put("device_id", deviceId), 1)
            }
            "wherevercode_ws_token" -> {
                if (envelope.optInt("version", -1) != VERSION) return
                if (clientStatus(clientId) == "REVOKED") return
                val token = ByteArray(32).also { random.nextBytes(it) }
                    .joinToString("") { "%02x".format(it) }
                val now = System.currentTimeMillis()
                wsTokens.entries.removeIf { it.value.second <= now }
                wsTokens[token] = clientId to (now + WS_TOKEN_TTL_SECONDS * 1000)
                channel.send(envelope, "wherevercode_ws_token_reply",
                    JSONObject().put("token", token)
                        .put("expires_in", WS_TOKEN_TTL_SECONDS),
                    envelope.optLong("seq", 1) + 1)
            }
            "wherevercode_device_admin" -> {
                if (envelope.optInt("version", -1) != VERSION) return
                handleDeviceAdmin(channel, clientId, envelope)
            }
            else -> dispatch(channel, sessionKey, clientId, envelope)
        }
    }

    private fun handlePendingPairing(
        input: InputStream, channel: Channel, clientId: String,
        clientPubB64: String, status: String, setTimeoutMs: (Int) -> Unit,
    ) {
        if (status == "KEY_MISMATCH") {
            try {
                channel.send(JSONObject(), "cross_device_error", JSONObject()
                    .put("code", "key_mismatch")
                    .put("message", "设备身份公钥与已记录公钥不一致"), 1)
            } catch (_: Exception) { }
            return
        }
        setTimeoutMs(15_000)
        val sealed = readFrame(input) ?: return
        val envelope = channel.open(sealed) ?: return
        if (envelope.optString("type") != "cross_device_pair_confirm" ||
            envelope.optInt("version", -1) != VERSION) {
            val (code, msg) = if (status == "REVOKED") {
                ERR_DEVICE_REVOKED to "本设备在目标机上的访问权限已被撤销"
            } else {
                ERR_NOT_AUTHORIZED to "远端尚未批准此手机：请先完成配对（核对指纹 + 输入 5 分钟配对码）"
            }
            try { channel.error(envelope, 1, code, msg) } catch (_: Exception) { }
            return
        }
        val (ok, errCode, reason) = checkPairCode(envelope.optString("code"), clientId)
        if (ok) {
            approveClient(clientId, clientPubB64)
            audit(JSONObject().put("event", "pair_approved").put("client", clientId))
            try {
                channel.send(envelope, "cross_device_pair_approved",
                    JSONObject().put("device_id", deviceId), 1)
            } catch (_: Exception) { }
        } else {
            try { channel.error(envelope, 1, errCode, reason) } catch (_: Exception) { }
        }
    }

    private fun handleDeviceAdmin(channel: Channel, clientId: String, envelope: JSONObject) {
        val seq = envelope.optLong("seq", 1)
        val action = envelope.optString("action")
        if (action !in listOf("unpair", "revoke") &&
            clientStatus(clientId) == "REVOKED") {
            channel.error(envelope, seq + 1, ERR_DEVICE_REVOKED, "设备配对已被撤销")
            return
        }
        when (action) {
            "unpair", "revoke" -> {
                if (!envelope.optBoolean("confirmed")) {
                    channel.error(envelope, seq + 1, ERR_COMMAND_NOT_ALLOWED,
                        "取消配对需要确认（confirmed 缺失）"); return
                }
                synchronized(lock) {
                    val clients = loadJson("paired_clients.json")
                    clients.optJSONObject(clientId)?.let {
                        it.put("status", "REVOKED")
                            .put("revoked_at", System.currentTimeMillis() / 1000)
                        clients.put(clientId, it)
                        saveJson("paired_clients.json", clients)
                    }
                }
                channel.send(envelope, "wherevercode_device_admin_reply",
                    JSONObject().put("unpaired", true).put("status", "REVOKED"), seq + 1)
            }
            "rotate_pair_code" -> {
                if (!envelope.optBoolean("confirmed")) {
                    channel.error(envelope, seq + 1, ERR_COMMAND_NOT_ALLOWED,
                        "远程刷新配对码需要用户确认（confirmed 缺失）"); return
                }
                channel.send(envelope, "wherevercode_device_admin_reply",
                    JSONObject().put("rotated", true)
                        .put("pair_code", rotatePairCode())
                        .put("expires_in", PAIR_CODE_TTL_SECONDS), seq + 1)
            }
            "set_relay_config" -> {
                // Approved paired client pushes relay address+token over
                // the sealed admin channel (auto-config: user never
                // types a token). Persist via callback, apply live.
                if (!envelope.optBoolean("confirmed")) {
                    channel.error(envelope, seq + 1, ERR_COMMAND_NOT_ALLOWED,
                        "下发中继配置需要确认（confirmed 缺失）"); return
                }
                val args = envelope.optJSONObject("args") ?: JSONObject()
                val addr = args.optString("tcp_relay_address").trim()
                val secret = args.optString("tcp_relay_token").trim()
                if (addr.isBlank() || secret.isBlank()) {
                    channel.error(envelope, seq + 1, ERR_COMMAND_NOT_ALLOWED,
                        "中继地址与令牌都不能为空"); return
                }
                setRelay(addr, secret)
                try { onRelayConfig?.invoke(addr, secret) } catch (_: Exception) { }
                audit(JSONObject().put("event", "set_relay_config")
                    .put("client", clientId).put("relay", addr))
                channel.send(envelope, "wherevercode_device_admin_reply",
                    JSONObject().put("relay_config_set", true)
                        .put("tcp_relay_address", addr)
                        .put("relay_registered", relayRegistered()), seq + 1)
            }
            "device_status", "device_capabilities" -> {
                val args = JSONObject()
                    .put("device_id", deviceId)
                    .put("display_name", displayName)
                    .put("hand_version", "native-1")
                    .put("agents_count", agents().length())
                    .put("gui_available", try {
                        screenHandler?.invoke("screen_status", JSONObject())
                            ?.optBoolean("connected") == true
                    } catch (_: Exception) { false })
                    .put("uptime_seconds",
                        (System.currentTimeMillis() - startedAt) / 1000)
                if (relayAddress.isNotBlank()) {
                    args.put("tcp_relay_address", relayAddress)
                    args.put("tcp_relay_token", relaySecret)
                }
                channel.send(envelope, "wherevercode_device_admin_reply", args, seq + 1)
            }
            else -> if (action.startsWith("screen_")) {
                // Screen leg: APPROVED paired clients only (revocation
                // is enforced locally here, not by seat self-claim).
                if (clientStatus(clientId) != "APPROVED") {
                    channel.error(envelope, seq + 1, ERR_NOT_AUTHORIZED,
                        "屏幕腿只接受已批准配对客户端"); return
                }
                val handler = screenHandler
                if (handler == null) {
                    channel.error(envelope, seq + 1, ERR_COMMAND_NOT_ALLOWED,
                        "原生 Hand 未接屏幕腿"); return
                }
                val args = envelope.optJSONObject("args") ?: JSONObject()
                val result = try { handler(action, args) } catch (e: Exception) {
                    JSONObject().put("error", "screen_failed")
                        .put("message", "屏幕腿执行失败：${e.message}")
                }
                audit(JSONObject().put("event", "screen").put("action", action)
                    .put("client", clientId)
                    .put("outcome", result.optString("outcome", result.optString("error", "ok"))))
                if (result.has("error")) {
                    channel.error(envelope, seq + 1, result.optString("error"),
                        result.optString("message"))
                } else {
                    channel.send(envelope, "wherevercode_device_admin_reply", result, seq + 1)
                }
            } else if (action == "update_hand") channel.error(envelope, seq + 1, ERR_COMMAND_NOT_ALLOWED,
                "原生 Hand 随 App 更新，不支持远程自更新")
            else channel.error(envelope, seq + 1, ERR_COMMAND_NOT_ALLOWED,
                "不支持的管理操作：$action")
        }
    }

    // -- dispatch ---------------------------------------------------------

    private fun dispatch(
        channel: Channel, sessionKey: ByteArray, clientId: String,
        envelope: JSONObject,
    ) {
        val seq = envelope.optLong("seq", 1)
        val taskId = envelope.optString("task_id")
        val agentId = envelope.optString("agent_id")
        val folder = envelope.optString("folder")
        val action = envelope.optString("action")
        val args = envelope.optJSONObject("args") ?: JSONObject()
        fun err(code: String, msg: String) = channel.error(envelope, seq + 1, code, msg)
        if (envelope.optString("type") != "cross_device_tool_call" ||
            envelope.optInt("version", -1) != VERSION) {
            err(ERR_COMMAND_NOT_ALLOWED, "不支持的信封类型：${envelope.optString("type")}"); return
        }
        if (action !in listOf("list", "read", "write", "run",
                "authorize_project_folder", "get_artifact")) {
            err(ERR_COMMAND_NOT_ALLOWED, "不支持的操作：$action"); return
        }
        if (taskId.isEmpty() || agentId.isEmpty() || folder.isEmpty()) {
            err(ERR_INVALID_CREDENTIAL, "信封缺少 task_id / agent_id / folder"); return
        }
        if (envelope.optString("target_device_id") != deviceId) {
            err(ERR_WRONG_TARGET, "连接凭证不属于本设备，请重新选择设备。"); return
        }
        if (action == "run" && agentCommand(agentId) == null &&
            !isControlCall(action, args)) {
            err(ERR_AGENT_NOT_FOUND, "该设备上没有这个 Agent（$agentId）"); return
        }
        val cred = parseWireCredential(args.optString("credential"))
        if (cred == null) {
            err(ERR_INVALID_CREDENTIAL, "任务连接凭证无效，请重新下达任务。"); return
        }
        if (cred.optString("source_device_id") != clientId ||
            envelope.optString("source_device_id") != clientId ||
            cred.optString("agent_id") != agentId) {
            err(ERR_WRONG_TASK, "连接凭证不属于此设备。"); return
        }
        val authorized = authorizedFolders(agentId, clientId)
        val signingKey = deriveSigningKey(sessionKey)
        val verifyErr = verifyCredential(
            cred, signingKey, taskId, deviceId, folder, agentId,
            authorized,
            if (isStopCall(action, args)) emptySet() else revokedTasks,
            exactFolderCompat = if (agentId == "opencode") {
                stateDir.path
            } else {
                null
            })
        if (verifyErr != null) {
            err(verifyErr, credentialErrorMessage(verifyErr)); return
        }
        if (!File(folder).isAbsolute ||
            File(folder).canonicalPath != File(cred.optString("folder")).canonicalPath) {
            err(ERR_WRONG_FOLDER, credentialErrorMessage(ERR_WRONG_FOLDER)); return
        }
        // Legacy default credential (folder exactly the state dir):
        // compat passes the credential check above, but the state
        // dir is not a recursive authorized root. Every file
        // operation below runs under operationRoot, which maps
        // the default folder to the small work dir; an explicitly
        // authorized project folder is preserved as-is.
        val legacyDefault = isLegacyDefaultFolder(agentId, folder, stateDir)
        if (!legacyDefault && !isFolderAuthorized(folder, authorized)) {
            err(ERR_WRONG_FOLDER, credentialErrorMessage(ERR_WRONG_FOLDER)); return
        }
        val opRoot = try {
            operationRoot(agentId, folder, stateDir)
        } catch (e: Exception) {
            err(ERR_PATH_NOT_ALLOWED,
                "opencode 工作目录不可用：${e.message}"); return
        }
        if (!isFolderAuthorized(opRoot.path, authorized)) {
            err(ERR_WRONG_FOLDER, credentialErrorMessage(ERR_WRONG_FOLDER)); return
        }
        audit(JSONObject().put("event", "call").put("task", taskId)
            .put("agent", agentId).put("action", action).put("client", clientId))
        if (!isStopCall(action, args) && clientStatus(clientId) == "REVOKED") {
            err(ERR_DEVICE_REVOKED, "设备配对已被撤销，命令未执行。"); return
        }
        when (action) {
            "authorize_project_folder" -> {
                val requested = args.optString("folder")
                val canon = File(requested).canonicalFile
                if (!File(requested).isAbsolute || canon.path == "/" || !canon.isDirectory) {
                    err(ERR_PATH_NOT_ALLOWED, "项目文件夹必须是已存在的绝对路径"); return
                }
                if (agentId == "opencode" &&
                    (canon.path == stateDir.canonicalPath ||
                        stateDir.canonicalPath.startsWith(
                            canon.path + File.separator))) {
                    err(ERR_PATH_NOT_ALLOWED,
                        "opencode 默认状态目录不可授权为项目文件夹"); return
                }
                var already = false
                synchronized(lock) {
                    val grants = loadJson("project_grants.json")
                    val byAgent = grants.optJSONObject(clientId) ?: JSONObject()
                    val folders = byAgent.optJSONArray(agentId) ?: JSONArray()
                    already = (0 until folders.length()).any {
                        folders.optString(it) == canon.path
                    }
                    if (!already) {
                        folders.put(canon.path)
                        byAgent.put(agentId, folders)
                        grants.put(clientId, byAgent)
                        saveJson("project_grants.json", grants)
                    }
                }
                channel.send(envelope, "cross_device_result", JSONObject().put(
                    "output", JSONObject().put("authorized", true)
                        .put("agent_id", agentId).put("requested_folder", requested)
                        .put("folder", canon.path).put("already", already).toString()),
                    seq + 1)
            }
            "get_artifact" -> err("artifact_invalid", "原生 Hand 无工件记录")
            "list" -> {
                val target = resolvePath(opRoot.path, args.optString("path"))
                if (target == null || !target.isDirectory) {
                    err(ERR_PATH_NOT_ALLOWED, "不允许的路径：该路径不在授权文件夹内。"); return
                }
                val out = JSONArray()
                target.listFiles()?.sortedBy { it.name }?.forEach {
                    out.put(JSONObject().put("name", it.name).put("is_dir", it.isDirectory))
                }
                channel.send(envelope, "cross_device_result",
                    JSONObject().put("output", out.toString()), seq + 1)
            }
            "read" -> {
                val rel = args.optString("path")
                if (rel.isEmpty()) { err(ERR_PATH_NOT_ALLOWED, "读取需要指定 path。"); return }
                val target = resolvePath(opRoot.path, rel)
                if (target == null || !target.isFile) {
                    err(ERR_PATH_NOT_ALLOWED, "不允许的路径：该路径不在授权文件夹内。"); return
                }
                if (target.length() > MAX_TEXT_BYTES) {
                    err(ERR_PATH_NOT_ALLOWED, "文件太大（${target.length()} 字节）"); return
                }
                try {
                    channel.send(envelope, "cross_device_result",
                        JSONObject().put("output", target.readText(Charsets.UTF_8)), seq + 1)
                } catch (e: Exception) {
                    err(ERR_PATH_NOT_ALLOWED, "无法读取文件：${e.message}")
                }
            }
            "write" -> {
                val rel = args.optString("path")
                if (rel.isEmpty()) { err(ERR_PATH_NOT_ALLOWED, "写入需要指定 path。"); return }
                val content = args.optString("content")
                val bytes = if (args.optString("encoding") == "base64") {
                    try { Base64.getDecoder().decode(content) }
                    catch (e: Exception) {
                        err(ERR_PATH_NOT_ALLOWED, "Base64 解码失败：${e.message}"); return
                    }
                } else content.toByteArray(Charsets.UTF_8)
                if (bytes.size > MAX_TEXT_BYTES) {
                    err(ERR_PATH_NOT_ALLOWED, "内容太大（上限 $MAX_TEXT_BYTES 字节）"); return
                }
                val target = resolvePath(opRoot.path, rel)
                if (target == null) {
                    err(ERR_PATH_NOT_ALLOWED, "不允许的路径：该路径不在授权文件夹内。"); return
                }
                try {
                    target.parentFile?.mkdirs()
                    target.writeBytes(bytes)
                    channel.send(envelope, "cross_device_result",
                        JSONObject().put("output", "已写入 $rel"), seq + 1)
                } catch (e: Exception) {
                    err(ERR_PATH_NOT_ALLOWED, "无法写入文件：${e.message}")
                }
            }
            "run" -> doRun(channel, envelope, seq, taskId, agentId, folder, args, clientId)
        }
    }

    private fun doRun(
        channel: Channel, envelope: JSONObject, seq: Long, taskId: String,
        agentId: String, folder: String, args: JSONObject, clientId: String,
    ) {
        val argv = try {
            val arr = JSONArray(args.optString("argv", "[]"))
            (0 until arr.length()).map { arr.optString(it) }
        } catch (_: Exception) { emptyList() }
        if (argv.isEmpty() || argv.any { it.isEmpty() }) {
            channel.error(envelope, seq + 1, ERR_COMMAND_NOT_ALLOWED,
                "argv 格式不对：应为非空字符串数组。"); return
        }
        val timeoutS = (args.optString("timeout").toDoubleOrNull()
            ?: DEFAULT_TIMEOUT_SECONDS.toDouble()).coerceIn(1.0, 3600.0)
        if (argv[0] == "__control__") {
            doControl(channel, envelope, seq, taskId, argv); return
        }
        if (argv[0] != "agent" || argv.size < 3) {
            channel.error(envelope, seq + 1, ERR_COMMAND_NOT_ALLOWED,
                "不允许的命令：请使用 agent <id> <prompt>。"); return
        }
        if (argv[1] != agentId) {
            channel.error(envelope, seq + 1, ERR_WRONG_TASK,
                "连接凭证不属于本任务，请重新下达任务。"); return
        }
        val command = agentCommand(agentId)
        if (command == null || !File(command[0]).exists()) {
            channel.error(envelope, seq + 1, ERR_AGENT_NOT_FOUND,
                "Agent 入口不存在（$agentId）"); return
        }
        if (taskId in revokedTasks) {
            channel.error(envelope, seq + 1, ERR_REVOKED_CREDENTIAL, "任务已停止。"); return
        }
        if (processes.containsKey(taskId) || acpSessions.containsKey(taskId)) {
            channel.error(envelope, seq + 1, "task_in_flight",
                "该任务已有执行正在进行。"); return
        }
        val prompt = argv[2]
        var nextSeq = seq + 1
        publishEvent(clientId, "agent.run.started", JSONObject()
            .put("task_id", taskId).put("agent_id", agentId).put("folder", folder))
        val progressLock = Any()
        fun progress(message: String, kind: String = "message") {
            publishEvent(clientId, "agent.run.progress", JSONObject()
                .put("task_id", taskId).put("agent_id", agentId)
                .put("message", message.takeLast(1000)).put("kind", kind))
            synchronized(progressLock) {
                try {
                    channel.send(envelope, "cross_device_progress",
                        JSONObject().put("message", message.takeLast(1000))
                            .put("kind", kind), nextSeq++)
                } catch (e: Exception) {
                    // Never swallow frame loss silently (319: heartbeat
                    // frames vanished with no evidence anywhere).
                    audit(JSONObject().put("event", "progress_send_failed")
                        .put("task", taskId).put("error", e.toString().take(300)))
                }
            }
        }
        // Heartbeat progress while a run is silent: 315 relay dispatch
        // sent no frame for 360s (prompt hung, client gave up first).
        // A progress frame every 15s proves liveness on the wire; the
        // overall deadline below guarantees a terminal error frame.
        // Immediate wire proof the run was accepted (316: zero frames
        // for minutes made a hang indistinguishable from a dead relay).
        progress("任务已受理，正在启动 Agent", kind = "status")
        val runStartedAt = System.currentTimeMillis()
        val runDone = java.util.concurrent.atomic.AtomicBoolean(false)
        val heartbeat = Thread {
            while (!runDone.get()) {
                try {
                    Thread.sleep(15_000)
                    if (!runDone.get()) {
                        val elapsed = (System.currentTimeMillis() - runStartedAt) / 1000
                        progress("Agent 仍在执行（已 ${elapsed} 秒，上限 ${timeoutS.toInt()} 秒）", kind = "status")
                    }
                } catch (_: InterruptedException) {
                    break
                } catch (e: Exception) {
                    audit(JSONObject().put("event", "heartbeat_failed")
                        .put("task", taskId).put("error", e.toString().take(300)))
                }
            }
        }.apply { isDaemon = true; name = "native-hand-run-heartbeat"; start() }
        var thought = ""
        var acpModelsJson: String? = null
        var acpCurrentModel: String? = null
        try {
            val output: String = if (agentId == "opencode") {
                val env = P3Native.sandboxEnv(System.getenv(), stateDir)
                try {
                    opencodeEnvProvider?.invoke()?.let { env.putAll(it) }
                } catch (_: Exception) { }
                // Hand-written opencode.json provider config must
                // not be bypassed by injected config content.
                P3Native.preferManualProviderConfig(stateDir, env)
                val preflight =
                    P3Native.preflightLoopbackProviderOutcome(env)
                if (preflight.status ==
                    P3Native.PreflightStatus.FAILED) {
                    throw P3Native.P3Error(preflight.message.orEmpty())
                }
                if (preflight.status ==
                    P3Native.PreflightStatus.UNVERIFIED) {
                    // Compatibility pass-through, explicitly not
                    // verified: audit + status frame say so.
                    audit(JSONObject()
                        .put("event", "provider_preflight_unverified")
                        .put("task", taskId)
                        .put("message",
                            preflight.message.orEmpty().take(500)))
                    progress(preflight.message.orEmpty(), kind = "status")
                }
                if (!P3Native.providerConfigured(stateDir, env)) {
                    throw P3Native.P3Error(
                        "opencode 未配置模型服务商：沙盒配置为空且 App 模型页" +
                        "没有可注入的服务商（地址+模型+Key）。请先在模型页" +
                        "添加并设为当前模型，再重新派发。")
                }
                // Default folder (state dir) executes in the small
                // work dir; an explicitly authorized project folder
                // is preserved. Process cwd, authorized folder and
                // session/new cwd all use this one resolved folder.
                val runFolder = P3Native.resolveRunFolder(stateDir, File(folder))
                val session = AcpSession(command, env, runFolder, runFolder)
                acpSessions[taskId] = session
                try {
                    // timeoutS is the OVERALL budget (initialize +
                    // session/new + prompt), not per-step: 315 client
                    // waited 360s while the server default was 600s.
                    fun remaining(): Long {
                        // Reserve 5s so the terminal frame beats the
                        // client's own timeout instead of racing it.
                        val left = timeoutS.toLong() - 5 -
                            (System.currentTimeMillis() - runStartedAt) / 1000
                        if (left <= 0) throw P3Native.P3Error(
                            "Agent 执行超时（${timeoutS.toInt()} 秒）" +
                            "\nstderr: ${session.stderrText()}")
                        return left
                    }
                    session.initialize(minOf(30L, remaining()))
                    val sessionResult = session.sessionNewResult(
                        runFolder, minOf(30L, remaining()))
                    val sessionId = sessionResult.optString("sessionId")
                    val (models, currentModel) = AcpSessionModels.parse(sessionResult)
                    acpModelsJson = org.json.JSONArray().apply {
                        models.forEach { (id, name) ->
                            put(JSONObject().put("modelId", id).put("name", name))
                        }
                    }.toString()
                    acpCurrentModel = currentModel
                    val requestedModel = args.optString("model_id").trim()
                    if (requestedModel.isNotEmpty() && requestedModel != currentModel) {
                        session.sessionSetModel(
                            sessionId, requestedModel, minOf(15L, remaining()))
                        acpCurrentModel = requestedModel
                    }
                    val result = session.sessionPrompt(
                        sessionId, prompt, remaining()) { kind, chunk ->
                        progress(chunk, kind)
                    }
                    thought = result.optString("thought")
                    result.optString("output")
                } finally {
                    acpSessions.remove(taskId)
                    session.close()
                }
            } else {
                val pb = ProcessBuilder(command + prompt).directory(File(folder))
                pb.environment().putAll(P3Native.sandboxEnv(System.getenv(), stateDir))
                pb.redirectErrorStream(true)
                val proc = pb.start()
                processes[taskId] = proc
                val out = StringBuilder()
                val reader = Thread {
                    try {
                        proc.inputStream.bufferedReader().forEachLine { line ->
                            synchronized(out) { out.append(line).append('\n') }
                            progress(line)
                        }
                    } catch (_: Exception) { }
                }.apply { isDaemon = true; start() }
                val finished = proc.waitFor(timeoutS.toLong(), TimeUnit.SECONDS)
                if (!finished) {
                    proc.destroyForcibly()
                    throw P3Native.P3Error("Agent 执行超时（${timeoutS.toInt()} 秒）")
                }
                reader.join(2000)
                if (proc.exitValue() != 0) {
                    throw P3Native.P3Error(
                        "Agent 执行失败（退出码 ${proc.exitValue()}）：\n" +
                            out.toString().takeLast(2000))
                }
                out.toString()
            }
            publishEvent(clientId, "agent.run.finished", JSONObject()
                .put("task_id", taskId).put("agent_id", agentId)
                .put("status", "ok").put("detail", "执行完成。"))
            runDone.set(true)
            heartbeat.interrupt()
            synchronized(progressLock) {
                val resultArgs = JSONObject()
                    .put("output", output.takeLast(MAX_OUTPUT_CHARS))
                    .put("thought", thought.takeLast(MAX_OUTPUT_CHARS))
                if (acpModelsJson != null) resultArgs.put("acp_models_json", acpModelsJson)
                if (!acpCurrentModel.isNullOrBlank()) {
                    resultArgs.put("acp_current_model", acpCurrentModel)
                }
                channel.send(envelope, "cross_device_result", resultArgs, nextSeq)
            }
        } catch (e: Exception) {
            publishEvent(clientId, "agent.run.finished", JSONObject()
                .put("task_id", taskId).put("agent_id", agentId)
                .put("status", "error").put("detail", e.message?.take(200) ?: ""))
            val code = when {
                taskId in revokedTasks -> ERR_REMOTE_CONTROLLED_STOP
                e.message?.contains("未配置模型服务商") == true ->
                    "provider_not_configured"
                e.message?.contains("超时") == true ||
                    e.message?.contains("timed out") == true -> ERR_AGENT_TIMEOUT
                else -> ERR_EXECUTION_FAILED
            }
            runDone.set(true)
            heartbeat.interrupt()
            synchronized(progressLock) {
                try {
                    channel.error(envelope, nextSeq, code, e.message ?: "执行失败")
                } catch (_: Exception) { }
            }
        } finally {
            runDone.set(true)
            heartbeat.interrupt()
            processes.remove(taskId)
        }
    }

    private fun doControl(
        channel: Channel, envelope: JSONObject, seq: Long,
        taskId: String, argv: List<String>,
    ) {
        if (argv.size < 3) {
            channel.error(envelope, seq + 1, ERR_COMMAND_NOT_ALLOWED,
                "控制指令格式不对：需要操作与 operationId。"); return
        }
        val action = argv[1]
        if (action !in listOf("pause", "resume", "stop", "change_goal")) {
            channel.error(envelope, seq + 1, ERR_COMMAND_NOT_ALLOWED,
                "不支持的控制操作：$action。"); return
        }
        var confirmed = true
        var message = ""
        val proc = processes[taskId]
        val acp = acpSessions[taskId]
        val running = (proc?.isAlive == true) || (acp?.isAlive() == true)
        when (action) {
            "stop", "change_goal" -> {
                revokedTasks.add(taskId)
                synchronized(lock) {
                    saveJson("stopped_tasks.json",
                        JSONArray(revokedTasks.sorted()))
                }
                proc?.destroyForcibly(); acp?.destroy()
                message = if (running) "远端执行已停止。" else "任务未在运行，无需停止。"
                if (action == "change_goal") {
                    val meta = taskMeta.getOrPut(taskId) { JSONObject() }
                    val gv = meta.optInt("goal_version", 1) + 1
                    meta.put("goal_version", gv)
                    message = "目标已更新（goal_version=$gv），旧执行已停止，请按新目标重新派发。"
                }
            }
            "pause", "resume" -> {
                // No SIGSTOP/SIGCONT from the App sandbox without root;
                // report honestly instead of faking confirmation.
                confirmed = !running
                message = if (running) {
                    "原生 Hand 无法暂停/继续本机进程（无信号权限），请用 stop 终止后重新派发。"
                } else "任务未在运行，无需${if (action == "pause") "暂停" else "继续"}。"
            }
        }
        channel.send(envelope, "cross_device_result", JSONObject().put(
            "output", JSONObject().put("control", action)
                .put("confirmed", confirmed).put("message", message).toString()),
            seq + 1)
    }

    // -- WebSocket ---------------------------------------------------------

    private class WsSubscriber(val clientId: String) {
        val queue = LinkedBlockingQueue<ByteArray>(100)
        fun offer(payload: ByteArray) {
            if (!queue.offer(payload)) {
                queue.poll(); queue.offer(payload)
            }
        }
    }

    fun publishEvent(clientId: String, event: String, data: JSONObject) {
        val payload = JSONObject().put("v", 1).put("type", "event")
            .put("event", event).put("ts", System.currentTimeMillis() / 1000)
            .put("device_id", deviceId).put("data", data)
            .toString().toByteArray(Charsets.UTF_8)
        wsSubscribers.filter { it.clientId == clientId }.forEach { it.offer(payload) }
    }

    private fun handleWebSocket(input: InputStream, output: OutputStream, prefix: ByteArray) {
        var buf = prefix
        val deadline = System.currentTimeMillis() + 10_000
        while (!String(buf, Charsets.ISO_8859_1).contains("\r\n\r\n")) {
            if (buf.size > 8192 || System.currentTimeMillis() > deadline) return
            val chunk = ByteArray(4096)
            val n = input.read(chunk)
            if (n < 0) return
            buf += chunk.copyOf(n)
        }
        val head = String(buf, Charsets.ISO_8859_1).substringBefore("\r\n\r\n")
        val lines = head.split("\r\n")
        val parts = lines.firstOrNull()?.split(" ") ?: return
        if (parts.size < 2 || parts[0] != "GET") return
        val target = parts[1]
        val headers = lines.drop(1).mapNotNull {
            val idx = it.indexOf(':')
            if (idx < 0) null else it.substring(0, idx).trim().lowercase() to
                it.substring(idx + 1).trim()
        }.toMap()
        fun httpError(status: Int, reason: String) {
            val body = reason.toByteArray()
            output.write(("HTTP/1.1 $status $reason\r\nContent-Type: text/plain\r\n" +
                "Content-Length: ${body.size}\r\nConnection: close\r\n\r\n")
                .toByteArray(Charsets.US_ASCII) + body)
            output.flush()
        }
        val path = target.substringBefore('?')
        if (path != "/events") { httpError(400, "Bad Request"); return }
        if (headers["upgrade"]?.lowercase() != "websocket" ||
            headers["sec-websocket-version"] != "13" ||
            headers["sec-websocket-key"].isNullOrEmpty()) {
            httpError(400, "Bad Request"); return
        }
        val token = target.substringAfter("token=", "").substringBefore('&')
        val rec = wsTokens.remove(token)
        if (rec == null || rec.second <= System.currentTimeMillis() ||
            clientStatus(rec.first) != "APPROVED") {
            httpError(403, "Forbidden"); return
        }
        val accept = Base64.getEncoder().encodeToString(
            MessageDigest.getInstance("SHA-1").digest(
                (headers["sec-websocket-key"] + WS_MAGIC).toByteArray(Charsets.US_ASCII)))
        output.write(("HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\n" +
            "Connection: Upgrade\r\nSec-WebSocket-Accept: $accept\r\n\r\n")
            .toByteArray(Charsets.US_ASCII))
        output.flush()
        val sub = WsSubscriber(rec.first)
        wsSubscribers.add(sub)
        try {
            val now = System.currentTimeMillis() / 1000
            wsSend(output, JSONObject().put("v", 1).put("type", "event")
                .put("event", "device.info").put("ts", now).put("device_id", deviceId)
                .put("data", JSONObject().put("device_id", deviceId)
                    .put("display_name", displayName)
                    .put("agents", agents()).put("server_time", now))
                .toString().toByteArray(Charsets.UTF_8), 0x1)
            var lastSend = System.currentTimeMillis()
            while (clientStatus(sub.clientId) == "APPROVED") {
                val payload = sub.queue.poll(500, TimeUnit.MILLISECONDS)
                if (payload != null) {
                    wsSend(output, payload, 0x1)
                    lastSend = System.currentTimeMillis()
                } else if (System.currentTimeMillis() - lastSend >= 30_000) {
                    wsSend(output, ByteArray(0), 0x9)
                    lastSend = System.currentTimeMillis()
                }
            }
        } catch (_: Exception) {
        } finally {
            wsSubscribers.remove(sub)
        }
    }

    private fun wsSend(output: OutputStream, payload: ByteArray, opcode: Int) {
        val header = mutableListOf<Byte>((0x80 or opcode).toByte())
        when {
            payload.size < 126 -> header.add(payload.size.toByte())
            payload.size < 65536 -> {
                header.add(126.toByte())
                header.add((payload.size shr 8).toByte())
                header.add(payload.size.toByte())
            }
            else -> {
                header.add(127.toByte())
                for (i in 7 downTo 0) header.add((payload.size.toLong() shr (8 * i)).toByte())
            }
        }
        synchronized(output) {
            output.write(header.toByteArray() + payload)
            output.flush()
        }
    }

    // -- channel / framing ---------------------------------------------------

    private inner class Channel(
        private val output: OutputStream,
        private val sessionKey: ByteArray,
        sessionId: ByteArray, transcript: ByteArray,
        private val sealVersion: Int, clientId: String,
    ) {
        private val codec: SealedCodec? = if (sealVersion == 2) {
            SealedCodec(sessionKey, sessionId, transcript,
                outboundDeviceId = deviceId, inboundDeviceId = clientId,
                outboundDirection = "h2c", inboundDirection = "c2h")
        } else null

        fun open(sealed: ByteArray): JSONObject? {
            return try {
                val plaintext = if (codec != null) {
                    val opened = codec.open(sealed)
                    if (opened.seq != 1L) return null
                    opened.plaintext
                } else {
                    DeviceKeys.open(sessionKey, sealed)
                }
                JSONObject(String(plaintext, Charsets.UTF_8))
            } catch (_: Exception) { null }
        }

        fun send(envelope: JSONObject, type: String, args: JSONObject, seq: Long) {
            val resp = JSONObject()
                .put("type", type).put("version", VERSION).put("seq", seq)
                .put("task_id", envelope.optString("task_id"))
                .put("agent_id", envelope.optString("agent_id"))
                .put("source_device_id", envelope.optString("target_device_id"))
                .put("target_device_id", envelope.optString("source_device_id"))
                .put("folder", envelope.optString("folder"))
                .put("action", envelope.optString("action"))
                .put("args", args)
                .put("seal_version", sealVersion)
            val payload = resp.toString().toByteArray(Charsets.UTF_8)
            val sealed = codec?.seal(payload, seq)
                ?: DeviceKeys.seal(sessionKey, payload)
            writeFrame(output, sealed)
        }

        fun error(envelope: JSONObject, seq: Long, code: String, message: String) {
            send(envelope, "cross_device_error",
                JSONObject().put("code", code).put("message", message), seq)
        }
    }

    companion object {
        const val VERSION = 1
        const val DEFAULT_PORT = 18743
        const val MAX_FRAME_BYTES = 4 * 1024 * 1024
        const val MAX_TEXT_BYTES = 2 * 1024 * 1024
        const val MAX_OUTPUT_CHARS = 20000
        const val DEFAULT_TIMEOUT_SECONDS = 600
        const val PAIR_CODE_TTL_SECONDS = 300
        const val PAIR_CODE_MAX_FAILS = 5
        const val PAIR_CODE_LOCK_SECONDS = 900
        const val WS_TOKEN_TTL_SECONDS = 120
        private const val WS_MAGIC = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"
        const val ERR_NOT_AUTHORIZED = "cross_device_not_authorized"
        const val ERR_INVALID_CREDENTIAL = "invalid_credential"
        const val ERR_EXPIRED_CREDENTIAL = "expired_credential"
        const val ERR_REVOKED_CREDENTIAL = "revoked_credential"
        const val ERR_WRONG_TASK = "wrong_task"
        const val ERR_WRONG_TARGET = "wrong_target"
        const val ERR_WRONG_FOLDER = "wrong_folder"
        const val ERR_COMMAND_NOT_ALLOWED = "command_not_allowed"
        const val ERR_PATH_NOT_ALLOWED = "path_not_allowed"
        const val ERR_STALE_GOAL_VERSION = "stale_goal_version"
        const val ERR_STALE_EPOCH = "stale_epoch"
        const val ERR_AGENT_NOT_FOUND = "agent_not_found"
        const val ERR_EXECUTION_FAILED = "execution_failed"
        const val ERR_DEVICE_REVOKED = "device_revoked"
        const val ERR_REMOTE_CONTROLLED_STOP = "remote_controlled_stop"
        const val ERR_AGENT_TIMEOUT = "agent_timeout"
        const val ERR_PAIR_CODE_WRONG = "pair_code_wrong"
        const val ERR_PAIR_CODE_EXPIRED = "pair_code_expired"
        const val ERR_PAIR_CODE_CONSUMED = "pair_code_consumed"
        const val ERR_PAIR_CODE_LOCKED = "pair_code_locked"

        fun b64(data: ByteArray): String = Base64.getEncoder().encodeToString(data)

        fun androidPid(): Int = try {
            android.os.Process.myPid()
        } catch (_: Throwable) { 0 }

        fun canonicalFolder(folder: String): String {
            val parts = mutableListOf<String>()
            for (part in folder.replace("\\", "/").split("/")) {
                when (part) {
                    "", "." -> Unit
                    ".." -> if (parts.isNotEmpty()) parts.removeAt(parts.lastIndex)
                    else -> parts.add(part)
                }
            }
            return (if (folder.startsWith("/")) "/" else "") + parts.joinToString("/")
        }

        fun deriveSigningKey(sessionKey: ByteArray): ByteArray {
            val info = "wherevercode-credential-signing/v1".toByteArray(Charsets.UTF_8)
            val salt = MessageDigest.getInstance("SHA-256").digest(info)
            return DeviceKeys.hkdfSha256(sessionKey, salt, info, 32)
        }

        fun parseWireCredential(wire: String): JSONObject? {
            if (wire.isEmpty()) return null
            return try {
                val obj = JSONObject(String(
                    Base64.getUrlDecoder().decode(wire), Charsets.UTF_8))
                if (obj.optInt("v", -1) != 2) return null
                val sig = Base64.getDecoder().decode(obj.optString("sig_b64"))
                if (sig.isEmpty()) return null
                if (obj.optString("task_id").isEmpty() ||
                    obj.optString("jti").isEmpty() ||
                    obj.optString("target_device_id").isEmpty() ||
                    obj.optString("folder").isEmpty() ||
                    obj.optLong("exp", 0) <= 0) return null
                obj
            } catch (_: Exception) { null }
        }

        fun canonicalPayload(cred: JSONObject): ByteArray {
            val scope = cred.optJSONObject("scope") ?: JSONObject()
            val fields = listOf(
                cred.optString("user_id"), cred.optString("task_id"),
                cred.optString("attempt"), cred.optString("source_device_id"),
                cred.optString("target_device_id"), cred.optString("agent_id"),
                cred.optString("folder"), cred.optLong("iat", 0).toString(),
                cred.optLong("exp", 0).toString(), cred.optString("jti"),
                scope.optString("agent_id"), scope.optString("folder"),
                cred.optLong("epoch", 1).toString(),
                cred.optLong("goal_version", 1).toString(),
            )
            return fields.joinToString("|").toByteArray(Charsets.UTF_8)
        }

        fun verifyCredential(
            cred: JSONObject, signingKey: ByteArray, expectedTaskId: String,
            expectedTarget: String, expectedFolder: String, expectedAgent: String,
            authorizedFolders: List<String>, revokedTasks: Set<String>,
            nowSeconds: Long = System.currentTimeMillis() / 1000,
            exactFolderCompat: String? = null,
        ): String? {
            val macKey = MessageDigest.getInstance("SHA-256").digest(signingKey)
            val mac = Mac.getInstance("HmacSHA256")
            mac.init(SecretKeySpec(macKey, "HmacSHA256"))
            val expectedSig = mac.doFinal(canonicalPayload(cred))
            val sig = try {
                Base64.getDecoder().decode(cred.optString("sig_b64"))
            } catch (_: Exception) { return ERR_INVALID_CREDENTIAL }
            if (!MessageDigest.isEqual(expectedSig, sig)) return ERR_INVALID_CREDENTIAL
            if (cred.optLong("exp") <= nowSeconds) return ERR_EXPIRED_CREDENTIAL
            if (cred.optString("task_id") in revokedTasks) return ERR_REVOKED_CREDENTIAL
            if (cred.optString("task_id") != expectedTaskId) return ERR_WRONG_TASK
            if (cred.optString("target_device_id") != expectedTarget) return ERR_WRONG_TARGET
            if (canonicalFolder(cred.optString("folder")) != canonicalFolder(expectedFolder)) {
                return ERR_WRONG_FOLDER
            }
            // Exact-match compat only (legacy opencode default
            // credential for the state dir): passes the credential
            // check without making that folder a recursive grant.
            // The caller maps the operation root to the work dir.
            val exactCompat = exactFolderCompat != null &&
                expectedAgent == "opencode" &&
                File(expectedFolder).canonicalPath ==
                    File(exactFolderCompat).canonicalPath
            if (!exactCompat &&
                !isFolderAuthorized(expectedFolder, authorizedFolders)) {
                return ERR_WRONG_FOLDER
            }
            val credAgent = cred.optString("agent_id")
            if (credAgent.isNotEmpty() && credAgent != expectedAgent) return ERR_WRONG_TASK
            return null
        }

        /** Legacy opencode default: credential folder is exactly
         * the state dir. Compat for the credential check only;
         * never a recursive authorization over the state tree. */
        fun isLegacyDefaultFolder(
            agentId: String, folder: String, stateDir: File,
        ): Boolean = agentId == "opencode" && folder.isNotEmpty() &&
            File(folder).canonicalPath == stateDir.canonicalPath

        /** Root list/read/write/run actually operate under: the
         * opencode default folder maps to the small work dir, an
         * explicitly authorized project folder is preserved. */
        fun operationRoot(
            agentId: String, folder: String, stateDir: File,
        ): File = if (agentId == "opencode") {
            P3Native.resolveRunFolder(stateDir, File(folder))
        } else {
            File(folder)
        }

        fun isFolderAuthorized(folder: String, authorized: List<String>): Boolean {
            if (folder.isEmpty()) return false
            val target = File(folder).canonicalFile
            if (target.path == "/" || !target.isDirectory) return false
            return authorized.any { grant ->
                if (grant.isEmpty()) false
                else {
                    val base = File(grant).canonicalFile
                    base.path != "/" && base.isDirectory &&
                        (target.path == base.path ||
                            target.path.startsWith(base.path + File.separator))
                }
            }
        }

        fun credentialErrorMessage(code: String): String = when (code) {
            ERR_INVALID_CREDENTIAL -> "任务连接凭证无效，请重新下达任务。"
            ERR_EXPIRED_CREDENTIAL -> "任务连接已过期，请重新下达任务。"
            ERR_REVOKED_CREDENTIAL -> "凭证已被收回：任务已结束或设备授权已被收回。"
            ERR_WRONG_TASK -> "连接凭证不属于本任务，请重新下达任务。"
            ERR_WRONG_TARGET -> "连接凭证不属于本设备，请重新选择设备。"
            ERR_WRONG_FOLDER -> "连接凭证不允许访问该项目文件夹。"
            ERR_STALE_GOAL_VERSION -> "凭证已过期（目标已变更）：任务目标已更新，请重新发起任务"
            ERR_STALE_EPOCH -> "凭证已过期（授权已变更）：授权版本已更新，请重新发起任务"
            else -> "跨设备调用失败：请稍后重试。"
        }

        fun resolvePath(folder: String, rel: String): File? {
            if (File(rel).isAbsolute) return null
            if (rel.split("/").contains("..")) return null
            val base = File(folder).canonicalFile
            val target = File(base, rel).canonicalFile
            if (target.path != base.path &&
                !target.path.startsWith(base.path + File.separator)) return null
            return target
        }

        fun isControlCall(action: String, args: JSONObject): Boolean {
            if (action != "run") return false
            return try {
                val arr = JSONArray(args.optString("argv", "[]"))
                arr.length() >= 1 && arr.optString(0) == "__control__"
            } catch (_: Exception) { false }
        }

        fun isStopCall(action: String, args: JSONObject): Boolean {
            if (action != "run") return false
            return try {
                val arr = JSONArray(args.optString("argv", "[]"))
                arr.length() >= 2 && arr.optString(0) == "__control__" &&
                    arr.optString(1) == "stop"
            } catch (_: Exception) { false }
        }

        fun readExact(input: InputStream, n: Int): ByteArray? {
            val buf = ByteArray(n)
            var got = 0
            while (got < n) {
                val r = try { input.read(buf, got, n - got) }
                    catch (_: Exception) { return null }
                if (r < 0) return null
                got += r
            }
            return buf
        }

        fun readFrame(input: InputStream): ByteArray? {
            val header = readExact(input, 4) ?: return null
            return readFrameBody(input, header, ByteArray(0))
        }

        fun readFrameWithPrefix(input: InputStream, prefix: ByteArray): ByteArray? {
            var header = prefix
            while (header.size < 4) {
                val more = readExact(input, 4 - header.size) ?: return null
                header += more
            }
            return readFrameBody(input, header.copyOfRange(0, 4),
                header.copyOfRange(4, header.size))
        }

        private fun readFrameBody(
            input: InputStream, header: ByteArray, already: ByteArray,
        ): ByteArray? {
            val length = ((header[0].toInt() and 0xff) shl 24) or
                ((header[1].toInt() and 0xff) shl 16) or
                ((header[2].toInt() and 0xff) shl 8) or
                (header[3].toInt() and 0xff)
            if (length <= 0 || length > MAX_FRAME_BYTES) return null
            if (already.size >= length) return already.copyOf(length)
            val rest = readExact(input, length - already.size) ?: return null
            return already + rest
        }

        fun writeFrame(output: OutputStream, payload: ByteArray) {
            require(payload.size <= MAX_FRAME_BYTES) { "frame too large" }
            val header = byteArrayOf(
                (payload.size ushr 24).toByte(), (payload.size ushr 16).toByte(),
                (payload.size ushr 8).toByte(), payload.size.toByte())
            synchronized(output) {
                output.write(header + payload)
                output.flush()
            }
        }
    }
}

/**
 * Queue-backed byte stream pair for relay sessions. Piped streams
 * die silently when the creating/reader thread state changes
 * ("Read end dead"); a blocking queue has no thread affinity and
 * close() is an explicit EOF sentinel.
 */
internal class QueueInputStream(
    private val queue: LinkedBlockingQueue<ByteArray>,
) : InputStream() {
    private var current: ByteArray = ByteArray(0)
    private var pos = 0
    private var eof = false

    override fun read(): Int {
        val one = ByteArray(1)
        val n = read(one, 0, 1)
        return if (n < 0) -1 else one[0].toInt() and 0xff
    }

    override fun read(buf: ByteArray, off: Int, len: Int): Int {
        if (len == 0) return 0
        while (pos >= current.size) {
            if (eof) return -1
            current = queue.take()
            pos = 0
            if (current.isEmpty()) { eof = true; return -1 }
        }
        val n = minOf(len, current.size - pos)
        current.copyInto(buf, off, pos, pos + n)
        pos += n
        return n
    }
}

internal class QueueOutputStream(
    private val queue: LinkedBlockingQueue<ByteArray>,
) : OutputStream() {
    @Volatile private var closed = false

    override fun write(b: Int) = write(byteArrayOf(b.toByte()), 0, 1)

    override fun write(buf: ByteArray, off: Int, len: Int) {
        if (closed) throw java.io.IOException("relay session stream closed")
        if (len > 0) queue.put(buf.copyOfRange(off, off + len))
    }

    override fun close() {
        if (!closed) {
            closed = true
            queue.put(ByteArray(0))
        }
    }
}

/**
 * Outbound TCP relay bridge (role=hand): register with challenge/proof,
 * heartbeat, reconnect with backoff; each control session (8-byte id
 * prefix on DATA bodies, RelayClient.SESSION_ID_BYTES — matching
 * server/relay_server.py) is bridged into the Hand connection handler
 * over queue streams, framing payloads exactly like a direct TCP
 * connection. Session errors are audited, never silently swallowed:
 * the 314 failure (16-byte slice eating payload) was invisible
 * precisely because every exception here was caught and dropped.
 */
class RelayBridge(
    private val address: String,
    private val secret: String,
    private val deviceId: String,
    private val handler: (InputStream, OutputStream, String) -> Unit,
    private val audit: (String, String) -> Unit = { _, _ -> },
) {
    @Volatile var registered: Boolean = false
        private set
    @Volatile var lastError: String = ""
        private set
    @Volatile private var stopped = false
    @Volatile private var socket: Socket? = null
    private val sendLock = Any()
    private val sessions = ConcurrentHashMap<String, QueueOutputStream>()

    fun start() {
        Thread { runLoop() }.apply { isDaemon = true; name = "native-relay"; start() }
    }

    fun close() {
        stopped = true
        registered = false
        try { socket?.close() } catch (_: Exception) { }
        sessions.values.forEach { try { it.close() } catch (_: Exception) { } }
        sessions.clear()
    }

    private fun runLoop() {
        var attempt = 0
        val backoff = longArrayOf(1, 2, 4, 8, 16, 30)
        while (!stopped) {
            try {
                connectOnce()
                attempt = 0
                val conn = socket ?: continue
                val lastPong = java.util.concurrent.atomic.AtomicLong(
                    System.currentTimeMillis())
                val heartbeat = Thread {
                    while (!stopped && registered) {
                        Thread.sleep(RelayClient.HEARTBEAT_INTERVAL_SECONDS * 1000)
                        if (RelayClient.heartbeatTimedOut(
                                lastPong.get() / 1000,
                                System.currentTimeMillis() / 1000)) {
                            try { conn.close() } catch (_: Exception) { }
                            break
                        }
                        try {
                            synchronized(sendLock) {
                                conn.outputStream.write(
                                    RelayClient.encodeFrame(RelayClient.KIND_PING, ByteArray(0)))
                                conn.outputStream.flush()
                            }
                        } catch (_: Exception) { break }
                    }
                }.apply { isDaemon = true; name = "native-relay-heartbeat"; start() }
                val input = conn.inputStream
                while (!stopped) {
                    val frame = readRelayFrame(input) ?: break
                    when (frame.first) {
                        RelayClient.KIND_DATA -> {
                            if (frame.second.size >= RelayClient.SESSION_ID_BYTES) {
                                val sessionId = frame.second.copyOfRange(
                                    0, RelayClient.SESSION_ID_BYTES)
                                onData(sessionId, frame.second.copyOfRange(
                                    RelayClient.SESSION_ID_BYTES, frame.second.size))
                            } else {
                                audit("relay_data_short",
                                    "DATA body ${frame.second.size}B shorter than session id")
                            }
                        }
                        RelayClient.KIND_PONG ->
                            lastPong.set(System.currentTimeMillis())
                        RelayClient.KIND_PING -> synchronized(sendLock) {
                            conn.outputStream.write(
                                RelayClient.encodeFrame(RelayClient.KIND_PONG, ByteArray(0)))
                            conn.outputStream.flush()
                        }
                        RelayClient.KIND_ERROR -> {
                            lastError = String(frame.second, Charsets.UTF_8)
                            audit("relay_error_frame", lastError)
                        }
                    }
                }
                heartbeat.interrupt()
            } catch (e: Exception) {
                lastError = e.message ?: e.toString()
                if (!stopped) audit("relay_loop_error", lastError)
            } finally {
                registered = false
                sessions.values.forEach { try { it.close() } catch (_: Exception) { } }
                sessions.clear()
                try { socket?.close() } catch (_: Exception) { }
                socket = null
            }
            if (stopped) break
            val delay = backoff[minOf(attempt, backoff.size - 1)]
            attempt++
            try { Thread.sleep(delay * 1000) } catch (_: InterruptedException) { break }
        }
    }

    private fun connectOnce() {
        val idx = address.lastIndexOf(':')
        require(idx > 0) { "中继地址不合法（$address）：应为 host:port" }
        val host = address.substring(0, idx)
        val port = address.substring(idx + 1).toInt()
        val conn = Socket()
        conn.connect(InetSocketAddress(host, port), 10_000)
        conn.soTimeout = 95_000
        socket = conn
        val out = conn.outputStream
        val reg = JSONObject().put("role", "hand").put("device_id", deviceId)
            .put("target_device_id", "")
        out.write(RelayClient.encodeFrame(RelayClient.KIND_REGISTER,
            reg.toString().toByteArray(Charsets.UTF_8)))
        out.flush()
        var frame = readRelayFrame(conn.inputStream)
            ?: throw java.io.IOException("relay connection closed")
        if (frame.first == RelayClient.KIND_CHALLENGE) {
            val proof = RelayClient.proof(secret.toByteArray(Charsets.UTF_8),
                frame.second, "hand", deviceId, "")
            out.write(RelayClient.encodeFrame(RelayClient.KIND_PROOF,
                proof.toByteArray(Charsets.UTF_8)))
            out.flush()
            frame = readRelayFrame(conn.inputStream)
                ?: throw java.io.IOException("relay connection closed")
        }
        if (frame.first == RelayClient.KIND_ERROR) {
            throw java.io.IOException(
                "relay error: ${String(frame.second, Charsets.UTF_8)}")
        }
        if (frame.first != RelayClient.KIND_REGISTERED) {
            throw java.io.IOException("relay register failed kind=${frame.first}")
        }
        registered = true
        lastError = ""
    }

    private fun onData(sessionId: ByteArray, body: ByteArray) {
        val key = sessionId.joinToString("") { "%02x".format(it) }
        val toHand = sessions.computeIfAbsent(key) {
            val inbound = LinkedBlockingQueue<ByteArray>()
            val outbound = LinkedBlockingQueue<ByteArray>()
            val handInput = QueueInputStream(inbound)
            val handOutput = QueueOutputStream(outbound)
            val replyInput = QueueInputStream(outbound)
            Thread {
                try { handler(handInput, handOutput, "tcp-relay") }
                catch (e: Exception) {
                    audit("relay_session_handler_error", e.toString())
                } finally {
                    sessions.remove(key)
                    try { handOutput.close() } catch (_: Exception) { }
                }
            }.apply { isDaemon = true; name = "native-relay-hand"; start() }
            Thread {
                try {
                    while (true) {
                        val payload = NativeHandServer.readFrame(replyInput) ?: break
                        val conn = socket ?: break
                        synchronized(sendLock) {
                            conn.outputStream.write(RelayClient.encodeFrame(
                                RelayClient.KIND_DATA, sessionId + payload))
                            conn.outputStream.flush()
                        }
                    }
                } catch (e: Exception) {
                    audit("relay_session_reply_error", e.toString())
                }
            }.apply { isDaemon = true; name = "native-relay-reply"; start() }
            QueueOutputStream(inbound)
        }
        try {
            NativeHandServer.writeFrame(toHand, body)
        } catch (e: Exception) {
            audit("relay_session_write_error", e.toString())
            sessions.remove(key)
            try { toHand.close() } catch (_: Exception) { }
        }
    }

    private fun readRelayFrame(input: InputStream): Pair<Int, ByteArray>? {
        val header = NativeHandServer.readExact(input, 4) ?: return null
        val len = try { RelayClient.decodeLength(header) }
            catch (e: Exception) {
                audit("relay_frame_bad_length", e.toString())
                return null
            }
        val rest = NativeHandServer.readExact(input, len) ?: return null
        val frame = try { RelayClient.decodeFrame(header + rest) }
            catch (e: Exception) {
                audit("relay_frame_bad", e.toString())
                return null
            }
        return frame.kind to frame.body
    }
}
