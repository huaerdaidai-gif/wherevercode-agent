import XCTest
#if canImport(Darwin)
import Darwin
#endif
@testable import WhereverCodeAgent

final class HandNatTransportTests: XCTestCase {

    // MARK: WCN1 编解码

    func testWcn1PacketEncodeDecodeRoundTrip() {
        let packet = Wcn1Packet(
            type: .data, sessionId: 0x0102_0304_0506_0708,
            seq: 1100, ack: 2200, payload: Data("hi".utf8)
        )
        let encoded = packet.encoded()
        XCTAssertEqual(encoded.count, Wcn1Packet.headerSize + 2)
        XCTAssertEqual(Array(encoded.prefix(4)), [0x57, 0x43, 0x4E, 0x31]) // WCN1
        XCTAssertEqual(encoded[4], 1) // version
        XCTAssertEqual(encoded[5], 1) // DATA
        XCTAssertEqual(encoded[6], 0) // flags
        XCTAssertEqual(encoded[7], 0)
        XCTAssertEqual(Array(encoded[8..<16]), [1, 2, 3, 4, 5, 6, 7, 8]) // session BE
        XCTAssertEqual(Wcn1Packet.decode(encoded), packet)
    }

    func testPunchIdLengthUnifiedWithServer() {
        // 三端统一：16 字节 / hex32（Python NAT_PUNCH_ID_BYTES、Android PUNCH_ID_BYTES）。
        XCTAssertEqual(Wcn1Packet.punchIdBytes, 16)
        let punch = Data((0..<Wcn1Packet.punchIdBytes).map { UInt8($0) })
        XCTAssertEqual(punch.hexString.count, 32)
        let probe = Wcn1Packet(type: .probe, sessionId: 0, seq: 0, ack: 0, payload: punch)
        XCTAssertEqual(Wcn1Packet.decode(probe.encoded())?.payload, punch)
        let ack = Wcn1Packet(type: .probeAck, sessionId: 0, seq: 0, ack: 0, payload: punch)
        XCTAssertEqual(Wcn1Packet.decode(ack.encoded())?.payload.count, 16)
    }

    func testWcn1DecodeRejectsInvalid() {
        let good = Wcn1Packet(type: .ack, sessionId: 7, seq: 0, ack: 42).encoded()
        XCTAssertNotNil(Wcn1Packet.decode(good))

        var badMagic = good
        badMagic[0] = 0x00
        XCTAssertNil(Wcn1Packet.decode(badMagic))

        var badVersion = good
        badVersion[4] = 2
        XCTAssertNil(Wcn1Packet.decode(badVersion))

        var badType = good
        badType[5] = 99
        XCTAssertNil(Wcn1Packet.decode(badType))

        XCTAssertNil(Wcn1Packet.decode(Data(good.prefix(10)))) // 截断头

        var truncatedPayload = Wcn1Packet(
            type: .data, sessionId: 7, seq: 0, ack: 0, payload: Data(count: 100)
        ).encoded()
        truncatedPayload.removeLast(50)
        XCTAssertNil(Wcn1Packet.decode(truncatedPayload))
    }

    func testWcn1ChunkingRespectsMaxPayload() {
        let chunks = Wcn1Packet.chunkedPayloads(Data(count: 2500))
        XCTAssertEqual(chunks.map(\.count), [1100, 1100, 300])
        XCTAssertTrue(Wcn1Packet.chunkedPayloads(Data()).isEmpty)
        XCTAssertEqual(Wcn1Packet.chunkedPayloads(Data(count: 1100)).map(\.count), [1100])
    }

    // MARK: 接收重组（乱序/重复/FIN）

    func testReceiverOutOfOrderDuplicateAndFin() {
        var receiver = Wcn1Receiver()
        let first = Data(repeating: 0x41, count: 1100)
        let second = Data(repeating: 0x42, count: 1100)

        // 先到第二包：累计 ACK 仍为 0
        var ack = receiver.ingest(Wcn1Packet(type: .data, sessionId: 1, seq: 1100, payload: second))
        XCTAssertEqual(ack, 0)
        XCTAssertTrue(receiver.streamBuffer.isEmpty)

        // 第一包到达：两包连续，ACK 跳到 2200
        ack = receiver.ingest(Wcn1Packet(type: .data, sessionId: 1, seq: 0, payload: first))
        XCTAssertEqual(ack, 2200)
        XCTAssertEqual(receiver.streamBuffer, first + second)

        // 重复包不改变 ACK 与缓冲
        ack = receiver.ingest(Wcn1Packet(type: .data, sessionId: 1, seq: 0, payload: first))
        XCTAssertEqual(ack, 2200)
        XCTAssertEqual(receiver.streamBuffer.count, 2200)

        XCTAssertFalse(receiver.isEOF)
        _ = receiver.ingest(Wcn1Packet(type: .fin, sessionId: 1, seq: 2200))
        XCTAssertTrue(receiver.isEOF)
    }

    func testReceiverPartialOverlapTrimmed() {
        var receiver = Wcn1Receiver()
        _ = receiver.ingest(Wcn1Packet(type: .data, sessionId: 1, seq: 0, payload: Data("hello".utf8)))
        // seq=3 与已收区重叠 2 字节，只应拼上 "world" 的后段
        let ack = receiver.ingest(Wcn1Packet(type: .data, sessionId: 1, seq: 3, payload: Data("loworld".utf8)))
        XCTAssertEqual(ack, 10)
        XCTAssertEqual(String(data: receiver.streamBuffer, encoding: .utf8), "helloworld")
    }

    // MARK: STUN 解析

    private func stunResponse(
        transactionId: Data,
        attributes: [(type: UInt16, value: [UInt8])]
    ) -> Data {
        var body = Data()
        for attr in attributes {
            body.appendBE(attr.type)
            body.appendBE(UInt16(attr.value.count))
            body.append(contentsOf: attr.value)
            while body.count % 4 != 0 { body.append(0) }
        }
        var out = Data()
        out.appendBE(UInt16(0x0101))
        out.appendBE(UInt16(body.count))
        out.appendBE(HandStun.magicCookie)
        out.append(transactionId)
        out.append(body)
        return out
    }

    private func addressAttributeValue(port: UInt16, addr: UInt32) -> [UInt8] {
        var value: [UInt8] = [0, 0x01]
        value.append(UInt8(port >> 8)); value.append(UInt8(port & 0xff))
        value.append(UInt8((addr >> 24) & 0xff)); value.append(UInt8((addr >> 16) & 0xff))
        value.append(UInt8((addr >> 8) & 0xff)); value.append(UInt8(addr & 0xff))
        return value
    }

    func testStunBindingRequestHeader() {
        let txn = Data((0..<12).map { UInt8($0) })
        let request = HandStun.bindingRequest(transactionId: txn)
        XCTAssertEqual(request.count, 20)
        XCTAssertEqual(Array(request[0..<2]), [0x00, 0x01])
        XCTAssertEqual(Array(request[4..<8]), [0x21, 0x12, 0xA4, 0x42])
        XCTAssertEqual(Data(request[8..<20]), txn)
    }

    func testStunParseXorMappedPreferredOverMapped() {
        let txn = Data((0..<12).map { UInt8($0) })
        let realPort: UInt16 = 54321
        let realAddr: UInt32 = 0xCB00_7107 // 203.0.113.7
        let xorPort = realPort ^ UInt16(HandStun.magicCookie >> 16)
        let xorAddr = realAddr ^ HandStun.magicCookie
        let response = stunResponse(transactionId: txn, attributes: [
            (type: 0x0001, value: addressAttributeValue(port: 1111, addr: 0x0A00_0001)),
            (type: 0x0020, value: addressAttributeValue(port: xorPort, addr: xorAddr)),
        ])
        let endpoint = HandStun.parseBindingResponse(response, transactionId: txn)
        XCTAssertEqual(endpoint, HandNatEndpoint(host: "203.0.113.7", port: 54321))
    }

    func testStunParseMappedOnlyAndTxnMismatch() {
        let txn = Data((0..<12).map { UInt8($0) })
        let response = stunResponse(transactionId: txn, attributes: [
            (type: 0x0001, value: addressAttributeValue(port: 40000, addr: 0xC000_0201)), // 192.0.2.1
        ])
        XCTAssertEqual(
            HandStun.parseBindingResponse(response, transactionId: txn),
            HandNatEndpoint(host: "192.0.2.1", port: 40000)
        )
        let wrongTxn = Data(repeating: 0xFF, count: 12)
        XCTAssertNil(HandStun.parseBindingResponse(response, transactionId: wrongTxn))
        XCTAssertNil(HandStun.parseBindingResponse(Data(count: 10), transactionId: txn))
    }

    // MARK: 中继信令原语

    func testRelayRegisterProofVector() {
        // HMAC-SHA256("relay-secret", nonce_bytes + "iphone-test") 预计算向量
        let proof = HandNatRelaySignal.registerProof(
            sharedSecret: "relay-secret",
            nonceHex: "00112233445566778899aabbccddeeff",
            deviceId: "iphone-test"
        )
        XCTAssertEqual(proof, "d1fea58d92b7e2e94dea96443178f26844fab012094b60f9e2eb9645c73548f9")
        XCTAssertNil(HandNatRelaySignal.registerProof(
            sharedSecret: "relay-secret", nonceHex: "not-hex", deviceId: "iphone-test"
        ))
    }

    func testRelayForwardWrapUnwrap() {
        let raw = Wcn1Packet(type: .data, sessionId: 9, seq: 0, payload: Data("x".utf8)).encoded()
        let wrapped = HandNatRelaySignal.wrapForward(from: "iphone-1", to: "mac-1", raw: raw)
        XCTAssertNotNil(wrapped)
        let unwrapped = HandNatRelaySignal.unwrapForward(wrapped!)
        XCTAssertEqual(unwrapped?.from, "iphone-1")
        XCTAssertEqual(unwrapped?.to, "mac-1")
        XCTAssertEqual(unwrapped?.raw, raw)
        XCTAssertNil(HandNatRelaySignal.unwrapForward(raw))
        XCTAssertNil(HandNatRelaySignal.unwrapForward(Data("{\"type\":\"registered\"}".utf8)))
    }

    // MARK: 端点与 nat 字段解析

    func testEndpointParse() {
        XCTAssertEqual(HandNatEndpoint.parse("203.0.113.7:40000"), HandNatEndpoint(host: "203.0.113.7", port: 40000))
        XCTAssertEqual(HandNatEndpoint.parse(" relay.example.com:3478 "), HandNatEndpoint(host: "relay.example.com", port: 3478))
        XCTAssertNil(HandNatEndpoint.parse("203.0.113.7"))
        XCTAssertNil(HandNatEndpoint.parse("203.0.113.7:0"))
        XCTAssertNil(HandNatEndpoint.parse("203.0.113.7:70000"))
        XCTAssertNil(HandNatEndpoint.parse(":40000"))
        XCTAssertNil(HandNatEndpoint.parse("[::1]:40000")) // IPv6 暂不支持，如实拒绝
    }

    func testNatInfoParseVariants() {
        let info = HandNatInfo.parse([
            "udp_port": 18744,
            "reflexive": "203.0.113.7:40000",
            "candidates": ["203.0.113.7:40000", "bad", "192.168.1.5:18744"],
            "relay": "relay.example.com:3478",
        ] as [String: Any])
        XCTAssertEqual(info?.udpPort, 18744)
        XCTAssertEqual(info?.candidates, ["203.0.113.7:40000", "192.168.1.5:18744"])
        XCTAssertEqual(info?.relayEndpoint, HandNatEndpoint(host: "relay.example.com", port: 3478))
        XCTAssertEqual(
            info?.directCandidates(hostHint: "192.168.1.5").map(\.description),
            ["203.0.113.7:40000", "192.168.1.5:18744"]
        )

        let boolRelay = HandNatInfo.parse(["udp_port": 18744, "relay": true] as [String: Any])
        XCTAssertEqual(boolRelay?.relayDeclared, true)
        XCTAssertNil(boolRelay?.relayEndpoint)

        let dictRelay = HandNatInfo.parse([
            "relay": ["host": "relay.example.com", "port": 3478],
        ] as [String: Any])
        XCTAssertEqual(dictRelay?.relayEndpoint, HandNatEndpoint(host: "relay.example.com", port: 3478))

        XCTAssertNil(HandNatInfo.parse(nil))
        XCTAssertNil(HandNatInfo.parse(["unrelated": 1] as [String: Any]))
    }

    // MARK: 回环可靠流（真实 UDP 套接字，分片/ACK/重组）

    func testLoopbackReliableStreamLargeFrame() throws {
        #if canImport(Darwin)
        func boundUdpSocket() throws -> (fd: Int32, port: Int) {
            let fd = Darwin.socket(AF_INET, SOCK_DGRAM, IPPROTO_UDP)
            XCTAssertGreaterThanOrEqual(fd, 0)
            var addr = sockaddr_in()
            addr.sin_len = UInt8(MemoryLayout<sockaddr_in>.size)
            addr.sin_family = sa_family_t(AF_INET)
            addr.sin_port = 0
            addr.sin_addr = in_addr(s_addr: inet_addr("127.0.0.1"))
            let bindResult = withUnsafePointer(to: &addr) { ptr in
                ptr.withMemoryRebound(to: sockaddr.self, capacity: 1) {
                    Darwin.bind(fd, $0, socklen_t(MemoryLayout<sockaddr_in>.size))
                }
            }
            XCTAssertEqual(bindResult, 0)
            var bound = sockaddr_in()
            var len = socklen_t(MemoryLayout<sockaddr_in>.size)
            let nameResult = withUnsafeMutablePointer(to: &bound) { ptr in
                ptr.withMemoryRebound(to: sockaddr.self, capacity: 1) {
                    getsockname(fd, $0, &len)
                }
            }
            XCTAssertEqual(nameResult, 0)
            return (fd, Int(UInt16(bigEndian: bound.sin_port)))
        }

        let a = try boundUdpSocket()
        let b = try boundUdpSocket()
        defer { Darwin.close(a.fd); Darwin.close(b.fd) }
        let sessionId: UInt64 = 0x1122_3344_5566_7788
        let streamA = HandNatStream(
            socket: HandUdpSocket(existingFd: a.fd),
            mode: .direct(peer: HandNatEndpoint(host: "127.0.0.1", port: b.port)),
            sessionId: sessionId
        )
        let streamB = HandNatStream(
            socket: HandUdpSocket(existingFd: b.fd),
            mode: .direct(peer: HandNatEndpoint(host: "127.0.0.1", port: a.port)),
            sessionId: sessionId
        )
        streamA.setReadTimeout(5)
        streamB.setReadTimeout(5)
        streamA.writeTimeoutSeconds = 5
        streamB.writeTimeoutSeconds = 5

        // 5000 字节帧跨多个 1100 字节 DATA 包
        let bigPayload = Data((0..<5000).map { UInt8($0 % 251) })
        let replyPayload = Data("pong-reply".utf8)
        let done = expectation(description: "peer echo")
        var receivedByB: Data?
        var peerError: Error?
        DispatchQueue.global().async {
            do {
                receivedByB = try streamB.readFrame()
                try streamB.writeFrame(replyPayload)
            } catch {
                peerError = error
            }
            done.fulfill()
        }
        try streamA.writeFrame(bigPayload)
        let reply = try streamA.readFrame()
        wait(for: [done], timeout: 10)
        XCTAssertNil(peerError)
        XCTAssertEqual(receivedByB, bigPayload)
        XCTAssertEqual(reply, replyPayload)
        streamA.close()
        streamB.close()
        #endif
    }
}
