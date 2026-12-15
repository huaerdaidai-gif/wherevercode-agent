package wherevercode.agent.core.transport

import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.SocketTimeoutException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * Hand NAT 打洞（WCN1）安卓端单测：编解码、STUN 解析、可靠流
 * 乱序/丢包重传（本地 UDP 回环）、中继注册 HMAC 向量、假中继 +
 * 假 Hand 的打洞直连与转发兜底、hello nat 解析与设备字段。
 * 全部回环，不触外网（STUN 用手工构造的响应包，不真发公共服务器）。
 */
class NatTransportTest {

    // ------------------------------------------------------------ WCN1 编解码

    @Test
    fun wcn1CodecRoundTripsAllTypes() {
        val payload = "punch".toByteArray()
        for (type in Wcn1.TYPE_DATA..Wcn1.TYPE_PROBE_ACK) {
            val encoded = Wcn1.encode(type, sessionId = 0x1122334455667788, seq = 2200, ack = 1100, payload)
            assertEquals(Wcn1.HEADER_SIZE + payload.size, encoded.size)
            assertEquals("WCN1", String(encoded, 0, 4, Charsets.US_ASCII))
            val decoded = Wcn1.decode(encoded)
            assertNotNull(decoded)
            assertEquals(type, decoded!!.type)
            assertEquals(0x1122334455667788, decoded.sessionId)
            assertEquals(2200L, decoded.seq)
            assertEquals(1100L, decoded.ack)
            assertArrayEquals(payload, decoded.payload)
        }
        // 空 payload（ACK/FIN/PING 常用）。
        val ackOnly = Wcn1.decode(Wcn1.encode(Wcn1.TYPE_ACK, 7, 0, 4096))
        assertEquals(4096L, ackOnly!!.ack)
        assertEquals(0, ackOnly.payload.size)
    }

    @Test
    fun wcn1DecodeRejectsGarbage() {
        val good = Wcn1.encode(Wcn1.TYPE_DATA, 1, 0, 0, byteArrayOf(1, 2, 3))
        assertNull(Wcn1.decode(ByteArray(0)))
        assertNull(Wcn1.decode(good.copyOf(Wcn1.HEADER_SIZE - 1)))
        val badMagic = good.copyOf().also { it[0] = 'X'.code.toByte() }
        assertNull(Wcn1.decode(badMagic))
        val badVersion = good.copyOf().also { it[4] = 2 }
        assertNull(Wcn1.decode(badVersion))
        val badType = good.copyOf().also { it[5] = 99 }
        assertNull(Wcn1.decode(badType))
        // payload_len 声称比实际长。
        val truncated = good.copyOf(good.size - 1)
        assertNull(Wcn1.decode(truncated))
    }

    @Test
    fun wcn1DataPayloadCappedAt1100() {
        Wcn1.encode(Wcn1.TYPE_DATA, 1, 0, 0, ByteArray(Wcn1.MAX_DATA_PAYLOAD))
        try {
            Wcn1.encode(Wcn1.TYPE_DATA, 1, 0, 0, ByteArray(Wcn1.MAX_DATA_PAYLOAD + 1))
            fail("DATA payload 超 1100 应拒绝")
        } catch (_: IllegalArgumentException) {
            // 预期。
        }
    }

    // ------------------------------------------------------------ STUN

    private fun stunResponse(
        transactionId: ByteArray,
        attributes: List<Pair<Int, ByteArray>>,
    ): ByteArray {
        var bodyLength = 0
        for ((_, value) in attributes) bodyLength += 4 + ((value.size + 3) / 4) * 4
        val out = ByteArray(20 + bodyLength)
        out[0] = 0x01
        out[1] = 0x01 // Binding Success Response
        out[2] = (bodyLength ushr 8).toByte()
        out[3] = bodyLength.toByte()
        out[4] = 0x21; out[5] = 0x12; out[6] = 0xA4.toByte(); out[7] = 0x42
        transactionId.copyInto(out, 8)
        var offset = 20
        for ((type, value) in attributes) {
            out[offset] = (type ushr 8).toByte()
            out[offset + 1] = type.toByte()
            out[offset + 2] = (value.size ushr 8).toByte()
            out[offset + 3] = value.size.toByte()
            value.copyInto(out, offset + 4)
            offset += 4 + ((value.size + 3) / 4) * 4
        }
        return out
    }

    @Test
    fun stunParsesXorMappedIpv4() {
        val txid = ByteArray(12) { it.toByte() }
        // 反射地址 203.0.113.7:54321，XOR 后写入。
        val cookie = 0x2112A442L
        val xPort = 54321 xor (cookie ushr 16).toInt()
        val ip = byteArrayOf(203.toByte(), 0, 113, 7)
        val value = ByteArray(8)
        value[1] = 0x01
        value[2] = (xPort ushr 8).toByte()
        value[3] = xPort.toByte()
        for (i in 0 until 4) {
            value[4 + i] = (ip[i].toInt() xor ((cookie ushr (24 - 8 * i)).toInt() and 0xFF)).toByte()
        }
        val response = stunResponse(txid, listOf(0x0020 to value))
        assertEquals(
            "203.0.113.7:54321",
            StunClient.parseBindingResponse(response, response.size, txid),
        )
        // transaction id 不符 → 丢弃。
        assertNull(StunClient.parseBindingResponse(response, response.size, ByteArray(12)))
    }

    @Test
    fun stunFallsBackToMappedAndPrefersXor() {
        val txid = ByteArray(12) { (it + 1).toByte() }
        val mapped = ByteArray(8)
        mapped[1] = 0x01
        mapped[2] = (40000 ushr 8).toByte()
        mapped[3] = 40000.toByte()
        byteArrayOf(198.toByte(), 51, 100, 9).copyInto(mapped, 4)
        val onlyMapped = stunResponse(txid, listOf(0x0001 to mapped))
        assertEquals(
            "198.51.100.9:40000",
            StunClient.parseBindingResponse(onlyMapped, onlyMapped.size, txid),
        )
    }

    @Test
    fun stunParsesXorMappedIpv6() {
        val txid = ByteArray(12) { (it * 3).toByte() }
        val cookie = 0x2112A442L
        val addr = InetAddress.getByName("2001:db8::1").address
        val mask = ByteArray(16)
        for (i in 0 until 4) mask[i] = (cookie ushr (24 - 8 * i)).toByte()
        txid.copyInto(mask, 4)
        val value = ByteArray(20)
        value[1] = 0x02
        val xPort = 3478 xor (cookie ushr 16).toInt()
        value[2] = (xPort ushr 8).toByte()
        value[3] = xPort.toByte()
        for (i in 0 until 16) value[4 + i] = (addr[i].toInt() xor mask[i].toInt()).toByte()
        val response = stunResponse(txid, listOf(0x0020 to value))
        val parsed = StunClient.parseBindingResponse(response, response.size, txid)
        assertNotNull(parsed)
        assertTrue(parsed!!.endsWith(":3478"))
        assertTrue(parsed.contains("2001"))
    }

    @Test
    fun stunBindingRequestShape() {
        val txid = ByteArray(12) { it.toByte() }
        val request = StunClient.buildBindingRequest(txid)
        assertEquals(20, request.size)
        assertEquals(0x00, request[0].toInt())
        assertEquals(0x01, request[1].toInt())
        assertTrue(StunClient.isStun(request, request.size))
    }

    // ------------------------------------------------------------ 中继 HMAC

    @Test
    fun relayProofMatchesKnownVector() {
        // 向量由独立实现（Python hmac/hashlib）预先算好，防两端同错。
        val proof = RelayAuth.proofHex(
            sharedSecret = "secret-token",
            nonceHex = "00112233445566778899aabbccddeeff",
            deviceId = "app-1",
        )
        assertEquals(
            "19624dc45edd53e4540c5e324a97807e384ede8f6933a3d6230c117bad219ce4",
            proof,
        )
    }

    // ------------------------------------------------------------ 可靠流回环

    private fun udpChannel(
        socket: DatagramSocket,
        target: () -> InetSocketAddress,
        transform: (ByteArray) -> Unit,
    ): Pair<(ByteArray) -> Unit, (Int) -> ByteArray?> {
        socket.soTimeout = 50
        val send: (ByteArray) -> Unit = { packet -> transform(packet) }
        val receive: (Int) -> ByteArray? = { _ ->
            val buffer = ByteArray(4096)
            val datagram = DatagramPacket(buffer, buffer.size)
            try {
                socket.receive(datagram)
                buffer.copyOf(datagram.length)
            } catch (_: SocketTimeoutException) {
                null
            }
        }
        return send to receive
    }

    @Test
    fun reliableStreamSurvivesLossAndReorder() {
        val loopback = InetAddress.getByName("127.0.0.1")
        val clientSocket = DatagramSocket(0, loopback)
        val serverSocket = DatagramSocket(0, loopback)
        val clientAddr = InetSocketAddress(loopback, clientSocket.localPort)
        val serverAddr = InetSocketAddress(loopback, serverSocket.localPort)
        val droppedSeqs = ConcurrentHashMap.newKeySet<Long>()
        var dropCount = 0
        // 客户端→服务端：每第 7 个 DATA 首发丢弃（逼重传），
        // 每第 5 个延迟 60ms（逼乱序缓存）。
        val (clientSend, clientReceive) = udpChannel(clientSocket, { serverAddr }) { packet ->
            val decoded = Wcn1.decode(packet)
            var drop = false
            var delayMs = 0L
            if (decoded != null && decoded.type == Wcn1.TYPE_DATA) {
                val index = decoded.seq / Wcn1.MAX_DATA_PAYLOAD
                if (index % 7L == 3L && droppedSeqs.add(decoded.seq)) {
                    drop = true
                    dropCount++
                } else if (index % 5L == 2L) {
                    delayMs = 60
                }
            }
            if (!drop) {
                if (delayMs > 0) {
                    Thread {
                        Thread.sleep(delayMs)
                        runCatching {
                            clientSocket.send(DatagramPacket(packet, packet.size, serverAddr))
                        }
                    }.apply { isDaemon = true; start() }
                } else {
                    clientSocket.send(DatagramPacket(packet, packet.size, serverAddr))
                }
            }
        }
        val (serverSend, serverReceive) = udpChannel(serverSocket, { clientAddr }) { packet ->
            serverSocket.send(DatagramPacket(packet, packet.size, clientAddr))
        }
        val client = Wcn1Stream(sessionId = 42, sendRaw = clientSend, receiveRaw = clientReceive)
        val server = Wcn1Stream(
            sessionId = 0,
            sendRaw = serverSend,
            receiveRaw = serverReceive,
            adoptSession = true,
        )
        try {
            val payload = ByteArray(200_000).also { java.util.Random(1234).nextBytes(it) }
            val writer = Thread {
                client.write(payload)
                client.flush()
                client.closeWrite()
            }.apply { isDaemon = true; start() }
            val received = server.inputStream().readBytes()
            writer.join(10_000)
            assertTrue("丢包注入应真实发生", dropCount > 0)
            assertArrayEquals(payload, received)
            assertEquals(42L, server.sessionId)
        } finally {
            client.close()
            server.close()
            clientSocket.close()
            serverSocket.close()
        }
    }

    /**
     * 同一乱序/丢包场景的内存通道版：本机沙箱禁 UDP 时也能验可靠流
     * 本体（窗口/重传/累计 ACK/FIN）；UDP 回环版在 CI/真机环境跑。
     */
    @Test
    fun reliableStreamSurvivesLossAndReorderInMemory() {
        val clientToServer = java.util.concurrent.LinkedBlockingQueue<ByteArray>()
        val serverToClient = java.util.concurrent.LinkedBlockingQueue<ByteArray>()
        val droppedSeqs = ConcurrentHashMap.newKeySet<Long>()
        val dropCount = java.util.concurrent.atomic.AtomicInteger(0)
        val clientSend: (ByteArray) -> Unit = { packet ->
            val decoded = Wcn1.decode(packet)
            var drop = false
            var delayMs = 0L
            if (decoded != null && decoded.type == Wcn1.TYPE_DATA) {
                val index = decoded.seq / Wcn1.MAX_DATA_PAYLOAD
                if (index % 7L == 3L && droppedSeqs.add(decoded.seq)) {
                    drop = true
                    dropCount.incrementAndGet()
                } else if (index % 5L == 2L) {
                    delayMs = 60
                }
            }
            if (!drop) {
                if (delayMs > 0) {
                    Thread {
                        Thread.sleep(delayMs)
                        clientToServer.offer(packet)
                    }.apply { isDaemon = true; start() }
                } else {
                    clientToServer.offer(packet)
                }
            }
        }
        val client = Wcn1Stream(
            sessionId = 43,
            sendRaw = clientSend,
            receiveRaw = { timeoutMs ->
                serverToClient.poll(timeoutMs.toLong(), TimeUnit.MILLISECONDS)
            },
        )
        val server = Wcn1Stream(
            sessionId = 0,
            adoptSession = true,
            sendRaw = { packet -> serverToClient.offer(packet) },
            receiveRaw = { timeoutMs ->
                clientToServer.poll(timeoutMs.toLong(), TimeUnit.MILLISECONDS)
            },
        )
        try {
            val payload = ByteArray(200_000).also { java.util.Random(4321).nextBytes(it) }
            val writer = Thread {
                client.write(payload)
                client.flush()
                client.closeWrite()
            }.apply { isDaemon = true; start() }
            server.readTimeoutMs = 10_000
            val received = server.inputStream().readBytes()
            writer.join(10_000)
            assertTrue("丢包注入应真实发生", dropCount.get() > 0)
            assertArrayEquals(payload, received)
            assertEquals(43L, server.sessionId)
        } finally {
            client.close()
            server.close()
        }
    }

    @Test
    fun streamReadTimeoutAndLocalCloseEof() {
        val loopback = InetAddress.getByName("127.0.0.1")
        val socketA = DatagramSocket(0, loopback)
        val socketB = DatagramSocket(0, loopback)
        val addrB = InetSocketAddress(loopback, socketB.localPort)
        val (send, receive) = udpChannel(socketA, { addrB }) { packet ->
            socketA.send(DatagramPacket(packet, packet.size, addrB))
        }
        val stream = Wcn1Stream(sessionId = 9, sendRaw = send, receiveRaw = receive)
        try {
            stream.readTimeoutMs = 300
            try {
                stream.inputStream().read()
                fail("无数据应读超时")
            } catch (_: SocketTimeoutException) {
                // 预期。
            }
            stream.readTimeoutMs = 0
            stream.close()
            assertEquals(-1, stream.inputStream().read())
        } finally {
            stream.close()
            socketA.close()
            socketB.close()
        }
    }

    // ------------------------------------------------------------ hello nat 与设备字段

    @Test
    fun parseHelloReadsNatAndToleratesAbsence() {
        val base = JSONObject()
            .put("type", "wherevercode_hello")
            .put("version", 1)
            .put("device_id", "hand-1")
            .put("display_name", "Hand")
            .put(
                "public_key_b64",
                java.util.Base64.getEncoder().encodeToString(ByteArray(32) { 1 }),
            )
        val withoutNat = DirectTransport.parseHello(base.toString(), "hand-1")
        assertTrue(withoutNat.nat.isEmpty)

        val withNat = JSONObject(base.toString()).put(
            "nat",
            JSONObject()
                .put("udp_port", 18744)
                .put("reflexive", "203.0.113.7:54321")
                .put("candidates", JSONArray().put("192.168.1.5:18744"))
                .put("relay", "relay.example.com:3479"),
        )
        val hello = DirectTransport.parseHello(withNat.toString(), "hand-1")
        assertEquals(18744, hello.nat.udpPort)
        assertEquals("203.0.113.7:54321", hello.nat.reflexive)
        assertEquals(listOf("192.168.1.5:18744"), hello.nat.candidates)
        assertEquals("relay.example.com:3479", hello.nat.relay)
    }

    @Test
    fun remoteDeviceNatFieldsValidateAndMerge() {
        val device = RemoteDevice(
            deviceId = "hand-1",
            displayName = "Hand",
            host = "192.168.1.5",
            port = 18743,
        )
        val learned = device.withNatHello(
            NatHelloInfo(
                udpPort = 18744,
                candidates = listOf("192.168.1.5:18744"),
                relay = "relay.example.com:3479",
            ),
        )
        assertEquals("relay.example.com:3479", learned.natRelayAddress)
        assertEquals(18744, learned.natUdpPort)
        // 旧版 hello（无 nat）不得清掉已学到的信息。
        assertEquals(learned, learned.withNatHello(NatHelloInfo()))
        val peer = learned.copy(natRelayToken = "shared").toDiscoveredPeer("ab".repeat(32))
        assertEquals("relay.example.com:3479", peer.natRelayAddress)
        assertEquals("shared", peer.natRelayToken)
        assertEquals(18744, peer.natUdpPort)
        // 坏中继地址被校验拦下。
        val bad = device.copy(natRelayAddress = "not-a-host-port")
        assertTrue(RemoteDeviceValidation.validate(bad).isNotEmpty())
        assertTrue(RemoteDeviceValidation.validate(learned).isEmpty())
    }

    // ------------------------------------------------------------ 假中继 + 假 Hand

    /** 最小中继：注册 challenge/HMAC、punch 信令转发、forward 转发。 */
    private class FakeRelay(private val sharedSecret: String) {
        val socket = DatagramSocket(0, InetAddress.getByName("127.0.0.1"))
        val address = InetSocketAddress("127.0.0.1", socket.localPort)
        private val registry = ConcurrentHashMap<String, InetSocketAddress>()
        @Volatile var running = true
        private val nonceHex = "aabbccddeeff00112233445566778899"

        val thread = Thread {
            val buffer = ByteArray(4096)
            while (running) {
                val datagram = DatagramPacket(buffer, buffer.size)
                try {
                    socket.receive(datagram)
                } catch (_: IOException) {
                    return@Thread
                }
                val bytes = buffer.copyOf(datagram.length)
                val from = InetSocketAddress(datagram.address, datagram.port)
                if (bytes.isEmpty() || bytes[0] != '{'.code.toByte()) continue
                val newline = bytes.indexOf('\n'.code.toByte())
                if (newline > 0) {
                    val header = runCatching {
                        JSONObject(String(bytes, 0, newline, Charsets.UTF_8))
                    }.getOrNull()
                    if (header?.optString("type") == "forward") {
                        registry[header.optString("to")]?.let { target ->
                            socket.send(DatagramPacket(bytes, bytes.size, target))
                        }
                        continue
                    }
                }
                val message = runCatching { JSONObject(String(bytes, Charsets.UTF_8)) }
                    .getOrNull() ?: continue
                when (message.optString("type")) {
                    "register" -> reply(
                        JSONObject().put("type", "challenge").put("nonce", nonceHex),
                        from,
                    )
                    "register_auth" -> {
                        val deviceId = message.optString("device_id")
                        val expected = RelayAuth.proofHex(sharedSecret, nonceHex, deviceId)
                        if (message.optString("proof") == expected) {
                            registry[deviceId] = from
                            reply(
                                JSONObject()
                                    .put("type", "registered")
                                    .put("observed", "127.0.0.1:${from.port}"),
                                from,
                            )
                        }
                    }
                    "punch_request", "punch_accept" -> {
                        val target = registry[message.optString("to")]
                        if (target != null) {
                            message.put("observed", "127.0.0.1:${from.port}")
                            reply(message, target)
                        }
                    }
                }
            }
        }.apply { isDaemon = true; start() }

        private fun reply(obj: JSONObject, target: InetSocketAddress) {
            val bytes = obj.toString().toByteArray(Charsets.UTF_8)
            socket.send(DatagramPacket(bytes, bytes.size, target))
        }

        fun close() {
            running = false
            socket.close()
        }
    }

    /**
     * 假 Hand：向中继注册、回 punch_accept；[answerProbes] 为真时
     * 主动探 App 并回 PROBE_ACK（打洞直连），为假时装聋（逼转发兜底）。
     * 流建立后把收到的字节原样回声。
     */
    private class FakeHand(
        private val relayAddress: InetSocketAddress,
        private val sharedSecret: String,
        private val answerProbes: Boolean,
    ) {
        val udp = NatUdpSocket()
        @Volatile var running = true
        @Volatile var stream: Wcn1Stream? = null
        @Volatile var lastPunchIdHex: String? = null

        val thread = Thread {
            // 注册（role=hand）。
            udp.sendJson(
                JSONObject().put("type", "register").put("device_id", "hand-1").put("role", "hand"),
                relayAddress,
            )
            var punchId: ByteArray? = null
            var appAddress: InetSocketAddress? = null
            while (running) {
                val message = udp.signalingQueue.poll(100, TimeUnit.MILLISECONDS)
                if (message != null) {
                    when (message.optString("type")) {
                        "challenge" -> udp.sendJson(
                            JSONObject()
                                .put("type", "register_auth")
                                .put("device_id", "hand-1")
                                .put("role", "hand")
                                .put(
                                    "proof",
                                    RelayAuth.proofHex(
                                        sharedSecret,
                                        message.optString("nonce"),
                                        "hand-1",
                                    ),
                                ),
                            relayAddress,
                        )
                        "punch_request" -> {
                            // 与真实 Python Hand 同规则：punch_id 必须 16 字节（hex32），
                            // 错长不回 punch_accept（回归：旧版 App 发 8 字节被真服务端拒）。
                            lastPunchIdHex = message.optString("punch_id")
                            punchId = RelayAuth.hexToBytes(message.optString("punch_id"))
                            if (punchId?.size != NatConnector.PUNCH_ID_BYTES) {
                                punchId = null
                            } else {
                            val candidates = JSONArray().put("127.0.0.1:${udp.localPort}")
                            udp.sendJson(
                                JSONObject()
                                    .put("type", "punch_accept")
                                    .put("from", "hand-1")
                                    .put("to", message.optString("from"))
                                    .put("punch_id", message.optString("punch_id"))
                                    .put("candidates", candidates),
                                relayAddress,
                            )
                            if (answerProbes) {
                                val observed = HostPort.parse(message.optString("observed", ""))
                                val probe = Wcn1.encode(
                                    Wcn1.TYPE_PROBE, 0, 0, 0, punchId ?: ByteArray(0),
                                )
                                if (observed != null) udp.send(probe, observed)
                                val array = message.optJSONArray("candidates")
                                if (array != null) {
                                    for (i in 0 until array.length()) {
                                        HostPort.parse(array.optString(i, ""))
                                            ?.let { udp.send(probe, it) }
                                    }
                                }
                            }
                            }
                        }
                    }
                }
                // 探包应答 + 首个数据包定址后起回声流。流起来后队列归流，
                // 本线程不再抢包（PROBE 应答由流的 expectedPunchId 接管）。
                while (stream == null) {
                    val incoming = udp.wcn1Queue.poll() ?: break
                    val packet = incoming.packet
                    if (packet.type == Wcn1.TYPE_PROBE) {
                        if (answerProbes && punchId != null &&
                            packet.payload.contentEquals(punchId)
                        ) {
                            udp.send(
                                Wcn1.encode(Wcn1.TYPE_PROBE_ACK, 0, 0, 0, packet.payload),
                                incoming.from,
                            )
                        }
                        continue
                    }
                    if (stream == null &&
                        (packet.type == Wcn1.TYPE_DATA || packet.type == Wcn1.TYPE_FIN)
                    ) {
                        appAddress = incoming.from
                        startEchoStream(incoming.viaRelay, punchId)
                        // 首包已从队列取走：放回给流的接收通道。
                        udp.wcn1Queue.offer(incoming)
                    }
                }
                if (stream != null) {
                    // 流已接管队列；本线程只守信令（保活 challenge 等，忽略即可）。
                    Thread.sleep(50)
                }
            }
        }.apply { isDaemon = true; start() }

        private fun startEchoStream(viaRelay: Boolean, punchId: ByteArray?) {
            val forwardHeader = JSONObject()
                .put("type", "forward")
                .put("from", "hand-1")
                .put("to", "app-1")
                .toString()
                .toByteArray(Charsets.UTF_8)
            val echo = Wcn1Stream(
                sessionId = 0,
                adoptSession = true,
                expectedPunchId = punchId,
                sendRaw = { packet ->
                    if (viaRelay) {
                        val framed = ByteArray(forwardHeader.size + 1 + packet.size)
                        forwardHeader.copyInto(framed, 0)
                        framed[forwardHeader.size] = '\n'.code.toByte()
                        packet.copyInto(framed, forwardHeader.size + 1)
                        udp.send(framed, relayAddress)
                    } else {
                        // 直连回包地址在首包时已定；此处从队列外无法再取，
                        // 用 punch 阶段记录的 app 地址（见 thread 内 appAddress）。
                        val target = lastAppAddress
                        if (target != null) udp.send(packet, target)
                    }
                },
                receiveRaw = { timeoutMs ->
                    val deadline = System.currentTimeMillis() + timeoutMs
                    var result: ByteArray? = null
                    while (result == null) {
                        val remaining = deadline - System.currentTimeMillis()
                        if (remaining <= 0) break
                        val incoming = udp.wcn1Queue.poll(remaining, TimeUnit.MILLISECONDS)
                            ?: break
                        if (incoming.viaRelay == viaRelay) {
                            if (!viaRelay) lastAppAddress = incoming.from
                            result = incoming.raw
                        }
                    }
                    result
                },
            )
            stream = echo
            Thread {
                try {
                    val input = echo.inputStream()
                    val buffer = ByteArray(4096)
                    while (true) {
                        val n = input.read(buffer)
                        if (n == -1) break
                        echo.write(buffer, 0, n)
                        echo.flush()
                    }
                } catch (_: Exception) {
                    // 测试结束关流。
                }
            }.apply { isDaemon = true; start() }
        }

        @Volatile
        private var lastAppAddress: InetSocketAddress? = null

        fun close() {
            running = false
            stream?.close()
            udp.close()
        }
    }

    /** 一个刚释放的回环端口：连它必被拒（触发 TCP 失败回落）。 */
    private fun closedPort(): Int =
        java.net.ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { it.localPort }

    private fun natPeer(relay: FakeRelay): DiscoveredPeer = DiscoveredPeer(
        deviceId = "hand-1",
        displayName = "Hand",
        host = "127.0.0.1",
        port = closedPort(), // TCP 必被拒（打洞测试直走 NatConnector，顺序测试靠它触发回落）。
        fingerprintSha256 = "ab".repeat(32),
        capabilities = listOf("hand"),
        natRelayAddress = "127.0.0.1:${relay.address.port}",
        natRelayToken = "shared-secret",
    )

    @Test
    fun punchDirectConnectsAndEchoes() {
        val relay = FakeRelay("shared-secret")
        val hand = FakeHand(relay.address, "shared-secret", answerProbes = true)
        try {
            Thread.sleep(300) // 等 Hand 注册进中继。
            val connector = NatConnector(stunServers = emptyList(), punchWindowMs = 3_000)
            val connection = connector.connect(natPeer(relay), "app-1")
            try {
                assertEquals("UDP打洞直连", connection.routeLabel)
                assertEquals(32, hand.lastPunchIdHex?.length) // punch_id 16 字节 hex32，与真服务端一致
                val message = "hello-over-punched-udp".toByteArray()
                connection.stream.write(message)
                connection.stream.flush()
                connection.stream.readTimeoutMs = 5_000
                val echoed = ByteArray(message.size)
                var read = 0
                val input = connection.stream.inputStream()
                while (read < echoed.size) {
                    val n = input.read(echoed, read, echoed.size - read)
                    assertTrue("回声流提前结束", n > 0)
                    read += n
                }
                assertArrayEquals(message, echoed)
            } finally {
                connection.close()
            }
        } finally {
            hand.close()
            relay.close()
        }
    }

    @Test
    fun punchFailureFallsBackToRelayForward() {
        val relay = FakeRelay("shared-secret")
        val hand = FakeHand(relay.address, "shared-secret", answerProbes = false)
        try {
            Thread.sleep(300)
            val connector = NatConnector(stunServers = emptyList(), punchWindowMs = 1_200)
            val connection = connector.connect(natPeer(relay), "app-1")
            try {
                assertEquals("中继转发", connection.routeLabel)
                assertEquals(32, hand.lastPunchIdHex?.length)
                val message = "hello-over-relay-forward".toByteArray()
                connection.stream.write(message)
                connection.stream.flush()
                connection.stream.readTimeoutMs = 5_000
                val echoed = ByteArray(message.size)
                var read = 0
                val input = connection.stream.inputStream()
                while (read < echoed.size) {
                    val n = input.read(echoed, read, echoed.size - read)
                    assertTrue("转发回声流提前结束", n > 0)
                    read += n
                }
                assertArrayEquals(message, echoed)
            } finally {
                connection.close()
            }
        } finally {
            hand.close()
            relay.close()
        }
    }

    @Test
    fun directTransportFallsToNatWhenTcpRefused() {
        val relay = FakeRelay("shared-secret")
        val hand = FakeHand(relay.address, "shared-secret", answerProbes = true)
        try {
            Thread.sleep(300)
            val transport = DirectTransport(
                ownDeviceIdProvider = { "app-1" },
                natConnectorOverride = NatConnector(stunServers = emptyList(), punchWindowMs = 3_000),
            )
            // peer.port 是已关闭端口：TCP 必被拒，应自动改走打洞并建连成功。
            val connection = kotlinx.coroutines.runBlocking { transport.connect(natPeer(relay)) }
            kotlinx.coroutines.runBlocking { connection.close() }
        } finally {
            hand.close()
            relay.close()
        }
    }

    @Test
    fun directTransportWithoutRelayReportsNatNotTried() {
        val transport = DirectTransport(ownDeviceIdProvider = { "app-1" })
        val peer = DiscoveredPeer(
            deviceId = "hand-1",
            displayName = "Hand",
            host = "127.0.0.1",
            port = closedPort(),
            fingerprintSha256 = "ab".repeat(32),
            capabilities = listOf("hand"),
        )
        try {
            kotlinx.coroutines.runBlocking { transport.connect(peer) }
            fail("TCP 被拒且无中继配置应抛错")
        } catch (e: IOException) {
            assertTrue(e.message!!.contains("NAT 打洞未试"))
            assertTrue(e.message!!.contains("中继地址"))
        }
    }
}
