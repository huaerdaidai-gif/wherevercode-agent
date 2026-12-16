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
}
