package wherevercode.agent.core.hand

import java.io.File
import java.net.Socket
import java.nio.file.Files
import java.security.MessageDigest
import java.util.Base64
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import wherevercode.agent.core.security.DeviceKeys

class NativeHandServerTest {

    private fun tempDir(): File = Files.createTempDirectory("native-hand").toFile()

    private class Client(
        val socket: Socket, val codec: SealedCodec,
        val helloReply: JSONObject, val sessionKey: ByteArray,
    ) {
        fun call(envelope: JSONObject): JSONObject {
            val sealed = codec.seal(envelope.toString().toByteArray(Charsets.UTF_8), 1)
            NativeHandServer.writeFrame(socket.outputStream, sealed)
            val reply = NativeHandServer.readFrame(socket.inputStream)
                ?: error("no reply frame")
            val opened = codec.open(reply)
            return JSONObject(String(opened.plaintext, Charsets.UTF_8))
        }
    }

    private fun connect(
        port: Int, clientId: String,
        kp: DeviceKeys.KeyPair,
    ): Client {
        val socket = Socket("127.0.0.1", port)
        socket.soTimeout = 10_000
        val challenge = ByteArray(32) { 9 }
        val hello = JSONObject()
            .put("type", "wherevercode_hello").put("version", 1)
            .put("device_id", clientId)
            .put("public_key_b64", Base64.getEncoder().encodeToString(kp.publicKey))
            .put("seal_version", 2)
            .put("challenge_b64", Base64.getEncoder().encodeToString(challenge))
        NativeHandServer.writeFrame(socket.outputStream,
            hello.toString().toByteArray(Charsets.UTF_8))
        val replyRaw = NativeHandServer.readFrame(socket.inputStream)
            ?: error("no hello reply")
        val reply = JSONObject(String(replyRaw, Charsets.UTF_8))
        assertEquals(2, reply.optInt("seal_version"))
        val handPub = Base64.getDecoder().decode(reply.optString("public_key_b64"))
        val sessionId = Base64.getDecoder().decode(reply.optString("session_id_b64"))
        assertEquals(16, sessionId.size)
        val transcript = SealedCodec.transcript(
            reply.optString("device_id"), clientId, handPub, kp.publicKey,
            sessionId, 1, "hand", challenge)
        val hash = MessageDigest.getInstance("SHA-256").digest(transcript)
            .joinToString("") { "%02x".format(it) }
        assertEquals(reply.optString("transcript_hash"), hash)
        val sessionKey = DeviceKeys.deriveSessionKey(kp.privateKey, handPub)
        val codec = SealedCodec(sessionKey, sessionId, transcript,
            clientId, reply.optString("device_id"), "c2h", "h2c")
        return Client(socket, codec, reply, sessionKey)
    }

    private fun credential(
        sessionKey: ByteArray, taskId: String, clientId: String,
        agentId: String, folder: String,
    ): String {
        val cred = JSONObject()
            .put("v", 2).put("user_id", "u1").put("task_id", taskId)
            .put("attempt", "a1").put("source_device_id", clientId)
            .put("target_device_id", "app-host").put("agent_id", agentId)
            .put("folder", folder)
            .put("iat", System.currentTimeMillis() / 1000)
            .put("exp", System.currentTimeMillis() / 1000 + 3600)
            .put("jti", "jti-$taskId")
            .put("scope", JSONObject().put("agent_id", agentId).put("folder", folder))
            .put("epoch", 1).put("goal_version", 1)
        val signingKey = NativeHandServer.deriveSigningKey(sessionKey)
        val macKey = MessageDigest.getInstance("SHA-256").digest(signingKey)
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(macKey, "HmacSHA256"))
        val sig = mac.doFinal(NativeHandServer.canonicalPayload(cred))
        cred.put("sig_b64", Base64.getEncoder().encodeToString(sig))
        return Base64.getUrlEncoder().withoutPadding()
            .encodeToString(cred.toString().toByteArray(Charsets.UTF_8))
    }

    @Test
    fun `health hello pairing and sealed list dispatch`() {
        val state = tempDir()
        val workspace = tempDir()
        File(workspace, "hello.txt").writeText("hi")
        val server = NativeHandServer(state, port = 0)
        // port 0 not supported by bind helper; use a free port instead
        server.stop()
        val freePort = java.net.ServerSocket(0).use { it.localPort }
        val srv = NativeHandServer(state, port = freePort)
        srv.start()
        try {
            // health
            Socket("127.0.0.1", freePort).use { s ->
                s.soTimeout = 5000
                NativeHandServer.writeFrame(s.outputStream, JSONObject()
                    .put("type", "wherevercode_health").put("version", 1)
                    .toString().toByteArray(Charsets.UTF_8))
                val reply = JSONObject(String(
                    NativeHandServer.readFrame(s.inputStream)!!, Charsets.UTF_8))
                assertEquals("wherevercode_health_ok", reply.optString("type"))
                assertEquals("app-host", reply.optString("device_id"))
            }
            val kp = DeviceKeys.generateKeyPair()
            // pending -> pair confirm with code
            val code = srv.rotatePairCode()
            val c1 = connect(freePort, "phone-1", kp)
            assertEquals("PENDING", c1.helloReply.optString("client_status"))
            val pairReply = c1.call(JSONObject()
                .put("type", "cross_device_pair_confirm").put("version", 1)
                .put("code", code).put("seq", 1))
            assertEquals("cross_device_pair_approved", pairReply.optString("type"))
            c1.socket.close()
            assertEquals("APPROVED", srv.clientStatus("phone-1"))

            // authorize folder + list via sealed dispatch
            val c2 = connect(freePort, "phone-1", kp)
            assertEquals("APPROVED", c2.helloReply.optString("client_status"))
            val cred = credential(c2.sessionKey, "task-1", "phone-1",
                "opencode", workspace.path)
            // opencode not installed: authorize still needs folder auth;
            // grant via project_grants directly then list
            File(state, "project_grants.json").writeText(JSONObject()
                .put("phone-1", JSONObject().put("opencode",
                    JSONArray().put(workspace.path))).toString())
            val listReply = c2.call(JSONObject()
                .put("type", "cross_device_tool_call").put("version", 1)
                .put("seq", 1).put("task_id", "task-1")
                .put("agent_id", "opencode")
                .put("source_device_id", "phone-1")
                .put("target_device_id", "app-host")
                .put("folder", workspace.path).put("action", "list")
                .put("args", JSONObject().put("path", "")
                    .put("credential", cred)))
            assertEquals("cross_device_result", listReply.optString("type"))
            val output = listReply.optJSONObject("args")!!.optString("output")
            assertTrue(output.contains("hello.txt"))
            c2.socket.close()

            // wrong credential rejected
            val c3 = connect(freePort, "phone-1", kp)
            val badReply = c3.call(JSONObject()
                .put("type", "cross_device_tool_call").put("version", 1)
                .put("seq", 1).put("task_id", "task-2")
                .put("agent_id", "opencode")
                .put("source_device_id", "phone-1")
                .put("target_device_id", "app-host")
                .put("folder", workspace.path).put("action", "list")
                .put("args", JSONObject().put("path", "")
                    .put("credential", "bogus")))
            assertEquals("cross_device_error", badReply.optString("type"))
            c3.socket.close()
        } finally {
            srv.stop()
        }
    }


    @Test
    fun `opencode authorized folders never grant the state tree`() {
        val state = tempDir()
        // Even if config files name the state dir for opencode, it
        // must not become a recursive authorized root.
        File(state, "agents.json").writeText(JSONObject()
            .put("opencode", JSONObject().put("folder", state.path))
            .toString())
        File(state, "auth.json").writeText(JSONObject()
            .put("opencode", JSONArray().put(state.path)
                .put(state.parentFile.path)).toString())
        for (sub in listOf("p3/opencode", "p3/xdg", "p3/tmp")) {
            File(state, sub).mkdirs()
        }
        val srv = NativeHandServer(state, port = 0)
        val authorized = srv.authorizedFolders("opencode", null)
        val work = P3Native.workPath(state)
        assertTrue(work.isDirectory)
        assertTrue(authorized.contains(work.canonicalPath))
        assertTrue(!authorized.contains(state.canonicalPath))
        assertTrue(!NativeHandServer.isFolderAuthorized(
            state.path, authorized))
        assertTrue(NativeHandServer.isFolderAuthorized(
            work.path, authorized))
        // Nothing else under the state tree is authorized.
        for (sub in listOf("p3", "p3/opencode", "p3/xdg", "p3/tmp")) {
            assertTrue(!NativeHandServer.isFolderAuthorized(
                File(state, sub).path, authorized))
        }
        // Legacy default is exact-match compat only, and the
        // operation root maps it to the work dir; explicit folders
        // (and other agents) are preserved as-is.
        assertTrue(NativeHandServer.isLegacyDefaultFolder(
            "opencode", state.path, state))
        assertTrue(!NativeHandServer.isLegacyDefaultFolder(
            "opencode", work.path, state))
        assertTrue(!NativeHandServer.isLegacyDefaultFolder(
            "other", state.path, state))
        assertEquals(work.canonicalPath, NativeHandServer
            .operationRoot("opencode", state.path, state).canonicalPath)
        val outside = tempDir()
        assertEquals(outside.canonicalPath, NativeHandServer
            .operationRoot("opencode", outside.path, state).canonicalPath)
        assertEquals(state.canonicalPath, NativeHandServer
            .operationRoot("other", state.path, state).canonicalPath)
        // An unrelated folder gains nothing from the mapping.
        assertTrue(!NativeHandServer.isFolderAuthorized(
            outside.path, authorized))
        srv.stop()
    }

    @Test
    fun `legacy state-dir credential operates only inside work dir`() {
        val state = tempDir()
        for (sub in listOf("p3/opencode", "p3/xdg", "p3/tmp")) {
            File(state, sub).mkdirs()
        }
        File(state, "p3/opencode/secret.txt").writeText("binary-tree")
        File(state, "p3/xdg/config.txt").writeText("xdg-tree")
        File(state, "opencode.json").writeText("{}")
        val work = P3Native.workDir(state)
        File(work, "note.txt").writeText("work-note")
        val freePort = java.net.ServerSocket(0).use { it.localPort }
        val srv = NativeHandServer(state, port = freePort)
        srv.start()
        try {
            val kp = DeviceKeys.generateKeyPair()
            val code = srv.rotatePairCode()
            val c1 = connect(freePort, "phone-1", kp)
            val pairReply = c1.call(JSONObject()
                .put("type", "cross_device_pair_confirm").put("version", 1)
                .put("code", code).put("seq", 1))
            assertEquals("cross_device_pair_approved",
                pairReply.optString("type"))
            c1.socket.close()

            fun dispatch(taskId: String, folder: String, action: String,
                         path: String, content: String? = null): JSONObject {
                val c = connect(freePort, "phone-1", kp)
                val cred = credential(c.sessionKey, taskId, "phone-1",
                    "opencode", folder)
                val args = JSONObject().put("path", path)
                    .put("credential", cred)
                if (content != null) args.put("content", content)
                val reply = c.call(JSONObject()
                    .put("type", "cross_device_tool_call").put("version", 1)
                    .put("seq", 1).put("task_id", taskId)
                    .put("agent_id", "opencode")
                    .put("source_device_id", "phone-1")
                    .put("target_device_id", "app-host")
                    .put("folder", folder).put("action", action)
                    .put("args", args))
                c.socket.close()
                return reply
            }

            // Old credential for exactly the state dir is not
            // rejected, but list/read see only the work dir.
            val list = dispatch("task-legacy", state.path, "list", "")
            assertEquals("cross_device_result", list.optString("type"))
            val listed = list.optJSONObject("args")!!.optString("output")
            assertTrue(listed.contains("note.txt"))
            assertTrue(!listed.contains("opencode.json"))
            assertTrue(!listed.contains("\"p3\""))
            val read = dispatch("task-legacy", state.path, "read",
                "note.txt")
            assertEquals("work-note",
                read.optJSONObject("args")!!.optString("output"))
            for (escape in listOf("p3/opencode/secret.txt",
                    "p3/xdg/config.txt", "../opencode/secret.txt",
                    "opencode.json")) {
                val denied = dispatch("task-legacy", state.path,
                    "read", escape)
                assertEquals("cross_device_error",
                    denied.optString("type"))
            }
            // Writes land in the work dir, never in the state tree.
            val write = dispatch("task-legacy", state.path, "write",
                "hello2.txt", "hi2")
            assertEquals("cross_device_result", write.optString("type"))
            assertEquals("hi2", File(work, "hello2.txt").readText())
            assertTrue(!File(state, "hello2.txt").exists())

            // Explicitly authorized project folder is preserved.
            val project = tempDir()
            File(project, "proj.txt").writeText("proj")
            File(state, "project_grants.json").writeText(JSONObject()
                .put("phone-1", JSONObject().put("opencode",
                    JSONArray().put(project.path))).toString())
            val projList = dispatch("task-proj", project.path,
                "list", "")
            assertEquals("cross_device_result",
                projList.optString("type"))
            assertTrue(projList.optJSONObject("args")!!
                .optString("output").contains("proj.txt"))

            // Unauthorized sibling folder is still rejected.
            val outside = tempDir()
            File(outside, "nope.txt").writeText("nope")
            val denied = dispatch("task-out", outside.path, "list", "")
            assertEquals("cross_device_error", denied.optString("type"))
        } finally {
            srv.stop()
        }
    }

    @Test
    fun `relay empty secret does not register and reports missing secret`() {
        val srv = NativeHandServer(tempDir(), port = 0)
        srv.setRelay("127.0.0.1:18744", "")
        assertEquals(false, srv.relayRegistered())
        assertTrue(srv.relayLastError().contains("relay secret missing"))
        srv.stop()
    }

    @Test
    fun `set relay config admin applies live and persists via callback`() {
        val state = tempDir()
        var persisted: Pair<String, String>? = null
        val freePort = java.net.ServerSocket(0).use { it.localPort }
        val srv = NativeHandServer(state, port = freePort,
            onRelayConfig = { addr, secret -> persisted = addr to secret })
        srv.start()
        try {
            srv.setRelay("192.0.2.5:18744", "")
            assertEquals(false, srv.relayHasSecret())
            val kp = DeviceKeys.generateKeyPair()
            val code = srv.rotatePairCode()
            val c1 = connect(freePort, "phone-1", kp)
            c1.call(JSONObject().put("type", "cross_device_pair_confirm")
                .put("version", 1).put("code", code).put("seq", 1))
            c1.socket.close()
            val c2 = connect(freePort, "phone-1", kp)
            val reply = c2.call(JSONObject()
                .put("type", "wherevercode_device_admin").put("version", 1)
                .put("seq", 1).put("action", "set_relay_config")
                .put("confirmed", true)
                .put("args", JSONObject()
                    .put("tcp_relay_address", "127.0.0.1:1")
                    .put("tcp_relay_token", "test-secret")))
            assertEquals("wherevercode_device_admin_reply", reply.optString("type"))
            assertEquals(true, reply.optJSONObject("args")!!.optBoolean("relay_config_set"))
            assertEquals("127.0.0.1:1", srv.relayAddress)
            assertEquals(true, srv.relayHasSecret())
            assertEquals("127.0.0.1:1" to "test-secret", persisted)
            c2.socket.close()
        } finally {
            srv.stop()
        }
    }

    @Test
    fun `pair code wrong attempts lock`() {
        val srv = NativeHandServer(tempDir(), port = 0)
        srv.rotatePairCode()
        repeat(4) {
            val (ok, code, _) = srv.checkPairCode("000000", "phone-x")
            assertEquals(false, ok)
            assertEquals(NativeHandServer.ERR_PAIR_CODE_WRONG, code)
        }
        val (ok5, code5, _) = srv.checkPairCode("000000", "phone-x")
        assertEquals(false, ok5)
        assertEquals(NativeHandServer.ERR_PAIR_CODE_LOCKED, code5)
    }

    @Test
    fun `run fake agents json command`() {
        val state = tempDir()
        val workspace = tempDir()
        val script = File(state, "fake-agent.sh")
        script.writeText("#!/bin/sh\necho \"fake-output: \$1\"\n")
        script.setExecutable(true)
        File(state, "agents.json").writeText(JSONObject().put("fake",
            JSONObject().put("display_name", "Fake")
                .put("command", JSONArray().put(script.path))
                .put("folder", workspace.path)).toString())
        val freePort = java.net.ServerSocket(0).use { it.localPort }
        val srv = NativeHandServer(state, port = freePort)
        srv.start()
        try {
            val kp = DeviceKeys.generateKeyPair()
            val code = srv.rotatePairCode()
            val c1 = connect(freePort, "phone-1", kp)
            c1.call(JSONObject().put("type", "cross_device_pair_confirm")
                .put("version", 1).put("code", code).put("seq", 1))
            c1.socket.close()
            val c2 = connect(freePort, "phone-1", kp)
            // hello lists fake agent
            val agents = c2.helloReply.optJSONArray("agents")!!
            assertTrue((0 until agents.length()).any {
                agents.optJSONObject(it)?.optString("agent_id") == "fake"
            })
            val cred = credential(c2.sessionKey, "task-run", "phone-1",
                "fake", workspace.path)
            val reply = c2.call(JSONObject()
                .put("type", "cross_device_tool_call").put("version", 1)
                .put("seq", 1).put("task_id", "task-run")
                .put("agent_id", "fake").put("source_device_id", "phone-1")
                .put("target_device_id", "app-host")
                .put("folder", workspace.path).put("action", "run")
                .put("args", JSONObject()
                    .put("argv", JSONArray().put("agent").put("fake")
                        .put("do it").toString())
                    .put("credential", cred)))
            // progress frames may precede result; call() reads one frame,
            // so drain until result/error
            var current = reply
            var guard = 0
            while (current.optString("type") == "cross_device_progress" && guard++ < 20) {
                val frame = NativeHandServer.readFrame(c2.socket.inputStream)!!
                current = JSONObject(String(
                    c2.codec.open(frame).plaintext, Charsets.UTF_8))
            }
            assertEquals("cross_device_result", current.optString("type"))
            assertTrue(current.optJSONObject("args")!!.optString("output")
                .contains("fake-output: do it"))
            c2.socket.close()
        } finally {
            srv.stop()
        }
    }

    /**
     * Fake relay server end-to-end: registration (challenge/proof),
     * then health -> hello -> pair -> device_status over DATA frames
     * tagged with the relay's 8-byte session id, exactly like
     * server/relay_server.py. Regression for 314: RelayBridge sliced
     * a 16-byte session id, eating 8 payload bytes, so every relay
     * session died silently with no reply frame.
     */
    @Test
    fun `relay bridge end to end health hello pairing device status`() {
        val state = tempDir()
        val freePort = java.net.ServerSocket(0).use { it.localPort }
        val srv = NativeHandServer(state, port = freePort)
        srv.start()
        val relayServer = java.net.ServerSocket(0)
        try {
            val secret = "relay-test-secret"
            srv.setRelay("127.0.0.1:${relayServer.localPort}", secret)
            val hand = relayServer.accept()
            hand.soTimeout = 10_000
            fun readRelayFrame(): RelayClient.Frame {
                val header = NativeHandServer.readExact(hand.inputStream, 4)!!
                val len = RelayClient.decodeLength(header)
                val rest = NativeHandServer.readExact(hand.inputStream, len)!!
                return RelayClient.decodeFrame(header + rest)
            }
            fun writeRelayFrame(kind: Int, body: ByteArray) {
                hand.outputStream.write(RelayClient.encodeFrame(kind, body))
                hand.outputStream.flush()
            }
            val register = readRelayFrame()
            assertEquals(RelayClient.KIND_REGISTER, register.kind)
            assertEquals("hand",
                JSONObject(String(register.body, Charsets.UTF_8)).optString("role"))
            val nonce = ByteArray(32) { 7 }
            writeRelayFrame(RelayClient.KIND_CHALLENGE, nonce)
            val proof = readRelayFrame()
            assertEquals(RelayClient.KIND_PROOF, proof.kind)
            assertTrue(RelayClient.verifyProof(
                secret.toByteArray(Charsets.UTF_8), nonce,
                "hand", "app-host", "",
                String(proof.body, Charsets.UTF_8)))
            writeRelayFrame(RelayClient.KIND_REGISTERED,
                JSONObject().put("type", "registered").toString()
                    .toByteArray(Charsets.UTF_8))
            val deadline = System.currentTimeMillis() + 5000
            while (!srv.relayRegistered() &&
                System.currentTimeMillis() < deadline) Thread.sleep(20)
            assertTrue("relay bridge registered", srv.relayRegistered())
            assertEquals(8, RelayClient.SESSION_ID_BYTES)

            var sessionSeq = 0
            fun controlSend(session: ByteArray, payload: ByteArray) =
                writeRelayFrame(RelayClient.KIND_DATA, session + payload)
            fun controlRecv(session: ByteArray): ByteArray {
                while (true) {
                    val frame = readRelayFrame()
                    if (frame.kind == RelayClient.KIND_PING) {
                        writeRelayFrame(RelayClient.KIND_PONG, ByteArray(0))
                        continue
                    }
                    assertEquals(RelayClient.KIND_DATA, frame.kind)
                    val prefix = frame.body.copyOfRange(
                        0, RelayClient.SESSION_ID_BYTES)
                    assertTrue("reply carries the 8-byte session id",
                        prefix.contentEquals(session))
                    return frame.body.copyOfRange(
                        RelayClient.SESSION_ID_BYTES, frame.body.size)
                }
            }
            fun newSession(): ByteArray =
                ByteArray(RelayClient.SESSION_ID_BYTES) { (sessionSeq + 1).toByte() }
                    .also { sessionSeq++ }

            // health over relay
            val healthSession = newSession()
            controlSend(healthSession, JSONObject()
                .put("type", "wherevercode_health").put("version", 1)
                .toString().toByteArray(Charsets.UTF_8))
            val health = JSONObject(String(
                controlRecv(healthSession), Charsets.UTF_8))
            assertEquals("wherevercode_health_ok", health.optString("type"))

            // hello + pair confirm over one relay session
            val kp = DeviceKeys.generateKeyPair()
            val challenge = ByteArray(32) { 9 }
            fun relayHello(session: ByteArray): Pair<JSONObject, SealedCodec> {
                val hello = JSONObject()
                    .put("type", "wherevercode_hello").put("version", 1)
                    .put("device_id", "phone-relay")
                    .put("public_key_b64",
                        Base64.getEncoder().encodeToString(kp.publicKey))
                    .put("seal_version", 2)
                    .put("challenge_b64",
                        Base64.getEncoder().encodeToString(challenge))
                controlSend(session, hello.toString().toByteArray(Charsets.UTF_8))
                val reply = JSONObject(String(
                    controlRecv(session), Charsets.UTF_8))
                val handPub = Base64.getDecoder()
                    .decode(reply.optString("public_key_b64"))
                val sealedSessionId = Base64.getDecoder()
                    .decode(reply.optString("session_id_b64"))
                val transcript = SealedCodec.transcript(
                    reply.optString("device_id"), "phone-relay", handPub,
                    kp.publicKey, sealedSessionId, 1, "hand", challenge)
                val sessionKey = DeviceKeys.deriveSessionKey(kp.privateKey, handPub)
                val codec = SealedCodec(sessionKey, sealedSessionId, transcript,
                    "phone-relay", reply.optString("device_id"), "c2h", "h2c")
                return reply to codec
            }
            fun relayCall(session: ByteArray, codec: SealedCodec,
                          envelope: JSONObject): JSONObject {
                controlSend(session, codec.seal(
                    envelope.toString().toByteArray(Charsets.UTF_8), 1))
                val opened = codec.open(controlRecv(session))
                return JSONObject(String(opened.plaintext, Charsets.UTF_8))
            }

            val code = srv.rotatePairCode()
            val pairSession = newSession()
            val (hello1, codec1) = relayHello(pairSession)
            assertEquals("PENDING", hello1.optString("client_status"))
            val pairReply = relayCall(pairSession, codec1, JSONObject()
                .put("type", "cross_device_pair_confirm").put("version", 1)
                .put("code", code).put("seq", 1))
            assertEquals("cross_device_pair_approved",
                pairReply.optString("type"))

            // device_status over a fresh relay session
            val statusSession = newSession()
            val (hello2, codec2) = relayHello(statusSession)
            assertEquals("APPROVED", hello2.optString("client_status"))
            val status = relayCall(statusSession, codec2, JSONObject()
                .put("type", "wherevercode_device_admin").put("version", 1)
                .put("seq", 1).put("action", "device_status"))
            assertEquals("wherevercode_device_admin_reply",
                status.optString("type"))
            assertEquals("app-host",
                status.optJSONObject("args")!!.optString("device_id"))
            hand.close()
        } finally {
            relayServer.close()
            srv.stop()
        }
    }
}
