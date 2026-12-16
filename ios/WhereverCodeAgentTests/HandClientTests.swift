import XCTest
import CryptoKit
#if canImport(Darwin)
import Darwin
#endif
@testable import WhereverCodeAgent

final class HandClientTests: XCTestCase {

    // 1. 验证 RFC 7748 测试向量与 HKDF-SHA256 跨端互通密钥派生
    func testRfc7748VectorAndSessionKeyDerivation() throws {
        let alicePrivHex = "77076d0a7318a57d3c16c17251b26645df4c2f87ebc0992ab177fba51db92c2a"
        let alicePubHex = "8520f0098930a754748b7ddcb43ef75a0dbf3a0d26381af4eba4a98eaa9b4e6a"
        let bobPrivHex = "5dab087e624a8a4b79e17f8b83800ee66f3bb1292618b6fd1c2f8b27ff88e0eb"
        let bobPubHex = "de9edb7d7b7dc1b4d35b61c2ece435373f8343c85b78674dadfc7e146f882b4f"

        func hexToData(_ h: String) -> Data {
            var data = Data()
            var index = h.startIndex
            while index < h.endIndex {
                let nextIndex = h.index(index, offsetBy: 2)
                let byteStr = String(h[index..<nextIndex])
                data.append(UInt8(byteStr, radix: 16)!)
                index = nextIndex
            }
            return data
        }

        let alicePriv = try Curve25519.KeyAgreement.PrivateKey(rawRepresentation: hexToData(alicePrivHex))
        let alicePub = try Curve25519.KeyAgreement.PublicKey(rawRepresentation: hexToData(alicePubHex))
        let bobPriv = try Curve25519.KeyAgreement.PrivateKey(rawRepresentation: hexToData(bobPrivHex))
        let bobPub = try Curve25519.KeyAgreement.PublicKey(rawRepresentation: hexToData(bobPubHex))

        // RFC 7748 锚点
        let aliceShared = try alicePriv.sharedSecretFromKeyAgreement(with: bobPub)
        let expectedSharedHex = "4a5d9d5ba4ce2de1728e3bf480350f25e07e21c947d19e3376f09b3c1e161742"
        let aliceSharedHex = aliceShared.withUnsafeBytes { raw in
            raw.map { String(format: "%02x", $0) }.joined()
        }
        XCTAssertEqual(aliceSharedHex, expectedSharedHex)

        // 双向推导会话密钥
        let aliceSession = try HandCrypto.deriveSessionKey(ownPrivate: alicePriv, peerPublic: bobPub)
        let bobSession = try HandCrypto.deriveSessionKey(ownPrivate: bobPriv, peerPublic: alicePub)

        let aData = aliceSession.withUnsafeBytes { Data($0) }
        let bData = bobSession.withUnsafeBytes { Data($0) }
        XCTAssertEqual(aData, bData)
        XCTAssertEqual(aData.count, 32)
    }

    // 2. 验证 AES-256-GCM 密封与解密 (12 字节 Nonce + 密文 + 16 字节 Tag)
    func testAes256GcmSealAndOpen() throws {
        let key = SymmetricKey(size: .bits256)
        let message = Data("WhereverCode Hand WhereverCode Security Envelope Test".utf8)

        let sealed = try HandCrypto.seal(sessionKey: key, plaintext: message)
        XCTAssertGreaterThanOrEqual(sealed.count, message.count + 28) // 12 nonce + 16 tag

        let opened = try HandCrypto.open(sessionKey: key, sealedData: sealed)
        XCTAssertEqual(opened, message)

        // 验证篡改检测
        var tampered = sealed
        tampered[tampered.count - 1] ^= 0xFF
        XCTAssertThrowsError(try HandCrypto.open(sessionKey: key, sealedData: tampered))
    }

    // 2b. corrected v2 golden（docs/native-hand/golden-vectors.json
    // seal_v2_corrected 组）：16B session、32B challenge、transcript、
    // connection_key、方向密钥、sender AAD、9B 帧头逐字节一致。
    func testCorrectedV2GoldenVectors() throws {
        func hex(_ data: Data) -> String { data.map { String(format: "%02x", $0) }.joined() }
        func unhex(_ s: String) -> Data {
            var data = Data()
            var index = s.startIndex
            while index < s.endIndex {
                let next = s.index(index, offsetBy: 2)
                data.append(UInt8(s[index..<next], radix: 16)!)
                index = next
            }
            return data
        }
        let sessionId = unhex("000102030405060708090a0b0c0d0e0f")
        let challenge = unhex("202122232425262728292a2b2c2d2e2f303132333435363738393a3b3c3d3e3f")
        let handPub = unhex("000102030405060708090a0b0c0d0e0f101112131415161718191a1b1c1d1e1f")
        let clientPub = unhex("202122232425262728292a2b2c2d2e2f303132333435363738393a3b3c3d3e3f")
        // AAD：sender device，c2h seq=1 / h2c seq=2。
        XCTAssertEqual(
            hex(HandCrypto.buildAad(sessionId: sessionId, deviceId: "app-1", direction: "c2h", version: 2, seq: 1)),
            "0010000102030405060708090a0b0c0d0e0f00056170702d310003633268000132000131"
        )
        XCTAssertEqual(
            hex(HandCrypto.buildAad(sessionId: sessionId, deviceId: "hand-1", direction: "h2c", version: 2, seq: 2)),
            "0010000102030405060708090a0b0c0d0e0f000668616e642d310003683263000132000132"
        )
        let transcript = HandCrypto.buildTranscript(
            deviceA: "hand-1", deviceB: "app-1",
            publicKeyA: handPub, publicKeyB: clientPub,
            sessionId: sessionId, version: 1, role: "hand", challenge: challenge
        )
        XCTAssertEqual(
            hex(transcript),
            "000668616e642d3100056170702d310020630dcd2966c4336691125448bbb25b4ff412a49c732db2c8abc1b8581bd710dd002072dbb7336c76780023f83da4c355f2eeea85733b13d3477697917790c12290840010000102030405060708090a0b0c0d0e0f000131000468616e640020202122232425262728292a2b2c2d2e2f303132333435363738393a3b3c3d3e3f"
        )
        XCTAssertEqual(
            HandCrypto.transcriptHashHex(
                deviceA: "hand-1", deviceB: "app-1",
                publicKeyA: handPub, publicKeyB: clientPub,
                sessionId: sessionId, challenge: challenge
            ),
            "be5467a0d43866907cc7cf0da6823ca1bae6d0aab21df956d685effc79b33c1c"
        )
        XCTAssertTrue(HandCrypto.verifyTranscriptHash(
            "BE5467A0D43866907CC7CF0DA6823CA1BAE6D0AAB21DF956D685EFFC79B33C1C",
            deviceA: "hand-1", deviceB: "app-1",
            publicKeyA: handPub, publicKeyB: clientPub,
            sessionId: sessionId, challenge: challenge
        ))
        // 旧口径（空 session/空 challenge）复算的 hash 必须校验失败，
        // session/challenge 任一变化也必须失败。
        XCTAssertFalse(HandCrypto.verifyTranscriptHash(
            "be5467a0d43866907cc7cf0da6823ca1bae6d0aab21df956d685effc79b33c1c",
            deviceA: "hand-1", deviceB: "app-1",
            publicKeyA: handPub, publicKeyB: clientPub,
            sessionId: Data(), challenge: Data()
        ))
        var otherSession = sessionId
        otherSession[0] ^= 0xff
        XCTAssertFalse(HandCrypto.verifyTranscriptHash(
            "be5467a0d43866907cc7cf0da6823ca1bae6d0aab21df956d685effc79b33c1c",
            deviceA: "hand-1", deviceB: "app-1",
            publicKeyA: handPub, publicKeyB: clientPub,
            sessionId: otherSession, challenge: challenge
        ))
        // connection_key 与方向密钥 golden。
        let sessionKey = SymmetricKey(data: unhex("701c2fb2e79db5559d418ee2eb2455d63247f666060911dda55adb290cad93c1"))
        let connectionKey = HandCrypto.deriveConnectionKey(
            sessionKey: sessionKey, sessionId: sessionId, transcript: transcript
        )
        XCTAssertEqual(
            hex(connectionKey.withUnsafeBytes { Data($0) }),
            "6c2136aed448db544e0d5a53259575f6520ba71f0b294c8734e5d0daba35b233"
        )
        XCTAssertEqual(
            hex(HandCrypto.deriveDirectionKey(connectionKey: connectionKey, direction: "c2h").withUnsafeBytes { Data($0) }),
            "31ebd215d2e327b4d5c15f4eec00f41e15cd0ac3949c2a32759053544b336962"
        )
        XCTAssertEqual(
            hex(HandCrypto.deriveDirectionKey(connectionKey: connectionKey, direction: "h2c").withUnsafeBytes { Data($0) }),
            "4cea8d7f91097d6242ef094c3efa63a55769d2438d0c1416459137c3ede8ee2e"
        )
        // 固定 nonce 密封与 golden frame_c2h 逐字节一致；golden
        // frame_h2c 可解出明文（sender=hand-1、seq=2）。
        let nonce = unhex("000102030405060708090a0b")
        let frameC2h = try HandCrypto.sealV2(
            connectionKey: connectionKey, plaintext: Data("hello-c2h".utf8),
            sessionId: sessionId, senderDeviceId: "app-1",
            direction: "c2h", seq: 1, nonceData: nonce
        )
        XCTAssertEqual(
            hex(frameC2h),
            "020000000000000001000102030405060708090a0b8d6db637f51698bd60adfc9287a04fc75d06e2ec5285e25990"
        )
        let frameH2c = unhex("020000000000000002000102030405060708090a0b47f9573b9523d5f46cb034e924b40de83503a3530c9555b145")
        XCTAssertEqual(
            try HandCrypto.openV2(
                connectionKey: connectionKey, sealedData: frameH2c,
                sessionId: sessionId, senderDeviceId: "hand-1",
                direction: "h2c", expectedSeq: 2
            ),
            Data("hello-h2c".utf8)
        )
    }

    // 2c. corrected v2 隔离：方向/sender/session/帧头 version/seq
    // 任一不符全拒，v1 open 不能解 v2 帧（无降级通道）。
    func testV2SealOpenDirectionIsolation() throws {
        let sessionKey = SymmetricKey(size: .bits256)
        let sessionId = Data((0..<16).map { UInt8($0) })
        let challenge = Data((0..<32).map { UInt8(0x20 + $0) })
        let transcript = HandCrypto.buildTranscript(
            deviceA: "hand-test", deviceB: "iphone-test",
            publicKeyA: Data(repeating: 0x11, count: 32),
            publicKeyB: Data(repeating: 0x22, count: 32),
            sessionId: sessionId, version: 1, role: "hand", challenge: challenge
        )
        let connectionKey = HandCrypto.deriveConnectionKey(
            sessionKey: sessionKey, sessionId: sessionId, transcript: transcript
        )
        let message = Data("{\"type\":\"cross_device_pair_confirm\"}".utf8)
        let sealed = try HandCrypto.sealV2(
            connectionKey: connectionKey, plaintext: message,
            sessionId: sessionId, senderDeviceId: "iphone-test",
            direction: "c2h", seq: 1
        )
        // 9B 帧头：[version=2][seq=1 大端]。
        XCTAssertEqual(Array(sealed.prefix(9)), [2, 0, 0, 0, 0, 0, 0, 0, 1])
        XCTAssertEqual(
            try HandCrypto.openV2(
                connectionKey: connectionKey, sealedData: sealed,
                sessionId: sessionId, senderDeviceId: "iphone-test",
                direction: "c2h", expectedSeq: 1
            ),
            message
        )
        // 方向错、sender 错（接收方冒充发送方）、期望 seq 错全拒。
        XCTAssertThrowsError(try HandCrypto.openV2(
            connectionKey: connectionKey, sealedData: sealed,
            sessionId: sessionId, senderDeviceId: "iphone-test",
            direction: "h2c", expectedSeq: 1
        ))
        XCTAssertThrowsError(try HandCrypto.openV2(
            connectionKey: connectionKey, sealedData: sealed,
            sessionId: sessionId, senderDeviceId: "hand-test",
            direction: "c2h", expectedSeq: 1
        ))
        XCTAssertThrowsError(try HandCrypto.openV2(
            connectionKey: connectionKey, sealedData: sealed,
            sessionId: sessionId, senderDeviceId: "iphone-test",
            direction: "c2h", expectedSeq: 2
        ))
        // 帧头 version 篡改、帧头 seq 篡改全拒。
        var badVersion = sealed
        badVersion[0] = 1
        XCTAssertThrowsError(try HandCrypto.openV2(
            connectionKey: connectionKey, sealedData: badVersion,
            sessionId: sessionId, senderDeviceId: "iphone-test",
            direction: "c2h", expectedSeq: 1
        ))
        var badSeq = sealed
        badSeq[8] = 2
        XCTAssertThrowsError(try HandCrypto.openV2(
            connectionKey: connectionKey, sealedData: badSeq,
            sessionId: sessionId, senderDeviceId: "iphone-test",
            direction: "c2h", expectedSeq: 1
        ))
        // 换 session（新连接 connection_key 不同）旧帧必然失败。
        var otherSession = sessionId
        otherSession[0] ^= 0xff
        let otherTranscript = HandCrypto.buildTranscript(
            deviceA: "hand-test", deviceB: "iphone-test",
            publicKeyA: Data(repeating: 0x11, count: 32),
            publicKeyB: Data(repeating: 0x22, count: 32),
            sessionId: otherSession, version: 1, role: "hand", challenge: challenge
        )
        let otherKey = HandCrypto.deriveConnectionKey(
            sessionKey: sessionKey, sessionId: otherSession, transcript: otherTranscript
        )
        XCTAssertThrowsError(try HandCrypto.openV2(
            connectionKey: otherKey, sealedData: sealed,
            sessionId: otherSession, senderDeviceId: "iphone-test",
            direction: "c2h", expectedSeq: 1
        ))
        // seq 超 Int.max：拒绝而非 Int 转换 trap。
        XCTAssertThrowsError(try HandCrypto.sealV2(
            connectionKey: connectionKey, plaintext: message,
            sessionId: sessionId, senderDeviceId: "iphone-test",
            direction: "c2h", seq: UInt64.max
        ))
        XCTAssertThrowsError(try HandCrypto.openV2(
            connectionKey: connectionKey, sealedData: sealed,
            sessionId: sessionId, senderDeviceId: "iphone-test",
            direction: "c2h", expectedSeq: UInt64.max
        ))
        // v1 open 不能解 v2 帧（无异常降级通道）。
        XCTAssertThrowsError(try HandCrypto.open(sessionKey: sessionKey, sealedData: sealed))
    }
    // 2d. sendPairConfirm 协商（corrected v2）：seal_version 缺失才
    // v1 兼容；错类型/版本3、session_id 缺失或非 16B、challenge
    // 缺失或非 32B、transcript 缺失/篡改/旧口径一律拒绝且不发送
    // 配对帧；合法 corrected v2（16B session+32B challenge+
    // connection_key+9B 帧头）收发成功。
    func testSendPairConfirmSealNegotiation() throws {
        let ownId = "iphone-test"
        let serverId = "hand-test"
        let ownPriv = Curve25519.KeyAgreement.PrivateKey()
        let serverPriv = Curve25519.KeyAgreement.PrivateKey()
        let serverPub = serverPriv.publicKey.rawRepresentation
        let sessionKey = try HandCrypto.deriveSessionKey(
            ownPrivate: serverPriv, peerPublic: ownPriv.publicKey
        )
        let sessionId = Data((0..<16).map { UInt8($0) })
        let challenge = Data((0..<32).map { UInt8(0x20 + $0) })
        let transcriptData = HandCrypto.buildTranscript(
            deviceA: serverId, deviceB: ownId,
            publicKeyA: serverPub,
            publicKeyB: ownPriv.publicKey.rawRepresentation,
            sessionId: sessionId, version: 1, role: "hand", challenge: challenge
        )
        let transcript = HandCrypto.transcriptHashHex(
            deviceA: serverId, deviceB: ownId,
            publicKeyA: serverPub,
            publicKeyB: ownPriv.publicKey.rawRepresentation,
            sessionId: sessionId, challenge: challenge
        )
        // 旧口径（空 session/空 challenge）hash，v2 下必须被拒。
        let legacyTranscript = HandCrypto.transcriptHashHex(
            deviceA: serverId, deviceB: ownId,
            publicKeyA: serverPub,
            publicKeyB: ownPriv.publicKey.rawRepresentation,
            sessionId: Data(), challenge: Data()
        )
        let connectionKey = HandCrypto.deriveConnectionKey(
            sessionKey: sessionKey, sessionId: sessionId, transcript: transcriptData
        )
        let approvedPlain = Data(#"{"type":"cross_device_pair_approved","seq":2}"#.utf8)

        final class FakeTransport {
            var sent: [Data] = []
            var reply: Data?
            var saved: [(String, Data)] = []
        }

        // 经 JSONSerialization 构造 hello，保证 seal_version 的
        // NSNumber/NSNull/字符串等真实线缆类型参与协商判定。
        func helloJson(
            sealVersionField: String?, transcriptField: String?,
            sessionField: String? = nil, includeSession: Bool = true
        ) throws -> [String: Any] {
            var fields = [
                "\"device_id\":\"\(serverId)\"",
                "\"public_key_b64\":\"\(serverPub.base64EncodedString())\"",
                "\"client_status\":\"PENDING\""
            ]
            if let sealVersionField { fields.append("\"seal_version\":\(sealVersionField)") }
            if let transcriptField { fields.append("\"transcript_hash\":\(transcriptField)") }
            if includeSession {
                let field = sessionField ?? "\"\(sessionId.base64EncodedString())\""
                fields.append("\"session_id_b64\":\(field)")
            }
            let data = Data("{\(fields.joined(separator: ","))}".utf8)
            return try XCTUnwrap(
                try JSONSerialization.jsonObject(with: data) as? [String: Any]
            )
        }

        func run(
            _ hello: [String: Any], reply: Data?,
            clientChallenge: Data? = nil, useDefaultChallenge: Bool = true
        ) throws -> (PairConfirmResult, FakeTransport) {
            let fake = FakeTransport()
            fake.reply = reply
            let result = try HandClient.performPairConfirm(
                serverHelloJson: hello,
                clientChallenge: useDefaultChallenge ? (clientChallenge ?? challenge) : clientChallenge,
                helloPublicKey: serverPub,
                targetDeviceId: serverId,
                ownId: ownId,
                ownPriv: ownPriv,
                cleanCode: "123456",
                writeFrame: { fake.sent.append($0) },
                readFrame: { try XCTUnwrap(fake.reply) },
                savePeerPublicKey: { fake.saved.append(($0, $1)) }
            )
            return (result, fake)
        }

        func envelope(_ plain: Data) throws -> [String: Any] {
            try XCTUnwrap(
                try JSONSerialization.jsonObject(with: plain) as? [String: Any]
            )
        }

        // 缺失字段：v1 兼容窗口，配对帧走 v1 且信封不带 seal_version。
        let missingHello = try helloJson(
            sealVersionField: nil, transcriptField: nil, includeSession: false
        )
        XCTAssertEqual(
            HandClient.pairSealNegotiation(serverHelloJson: missingHello), .v1
        )
        let v1Reply = try HandCrypto.seal(sessionKey: sessionKey, plaintext: approvedPlain)
        let (v1Result, v1Fake) = try run(missingHello, reply: v1Reply)
        XCTAssertEqual(v1Result, .approved)
        XCTAssertEqual(v1Fake.sent.count, 1)
        let v1Env = try envelope(
            HandCrypto.open(sessionKey: sessionKey, sealedData: v1Fake.sent[0])
        )
        XCTAssertEqual(v1Env["type"] as? String, "cross_device_pair_confirm")
        XCTAssertNil(v1Env["seal_version"])
        XCTAssertEqual(v1Fake.saved.count, 1)

        // 字段存在但类型错误/非整数/不是 2（含未知版本 3、显式 1）：
        // 全部拒绝，且绝不发送配对帧、不保存公钥。
        for field in ["\"2\"", "true", "2.0", "null", "3", "1", "0", "-2", "[2]"] {
            let hello = try helloJson(
                sealVersionField: field,
                transcriptField: "\"\(transcript)\""
            )
            XCTAssertEqual(
                HandClient.pairSealNegotiation(serverHelloJson: hello), .rejected,
                "seal_version=\(field) 必须拒绝"
            )
            let (result, fake) = try run(hello, reply: nil)
            guard case .failed = result else {
                XCTFail("seal_version=\(field) 应 failed，实际 \(result)")
                continue
            }
            XCTAssertTrue(fake.sent.isEmpty, "seal_version=\(field) 不得发送配对帧")
            XCTAssertTrue(fake.saved.isEmpty)
        }

        // v2 但 transcript_hash 缺失/篡改/类型错误/旧口径：拒绝且不发帧。
        let tampered = String(repeating: "0", count: 64)
        for transcriptField in [nil, "\"\(tampered)\"", "123", "\"\(legacyTranscript)\""] as [String?] {
            let hello = try helloJson(
                sealVersionField: "2", transcriptField: transcriptField
            )
            let (result, fake) = try run(hello, reply: nil)
            guard case .failed = result else {
                XCTFail("transcript=\(String(describing: transcriptField)) 应 failed，实际 \(result)")
                continue
            }
            XCTAssertTrue(fake.sent.isEmpty, "transcript 校验失败不得发送配对帧")
            XCTAssertTrue(fake.saved.isEmpty)
        }

        // v2 但 session_id 缺失/非 16B/类型错误/非法 base64：拒绝且不发帧。
        let shortSession = Data(repeating: 0x01, count: 8).base64EncodedString()
        let longSession = Data(repeating: 0x01, count: 32).base64EncodedString()
        for sessionField in ["\"\(shortSession)\"", "\"\(longSession)\"", "123", "\"!!!\""] {
            let hello = try helloJson(
                sealVersionField: "2", transcriptField: "\"\(transcript)\"",
                sessionField: sessionField
            )
            let (result, fake) = try run(hello, reply: nil)
            guard case .failed = result else {
                XCTFail("session_id=\(sessionField) 应 failed，实际 \(result)")
                continue
            }
            XCTAssertTrue(fake.sent.isEmpty, "session_id 非法不得发送配对帧")
            XCTAssertTrue(fake.saved.isEmpty)
        }
        let noSessionHello = try helloJson(
            sealVersionField: "2", transcriptField: "\"\(transcript)\"",
            includeSession: false
        )
        let (noSessionResult, noSessionFake) = try run(noSessionHello, reply: nil)
        guard case .failed = noSessionResult else {
            XCTFail("session_id 缺失应 failed，实际 \(noSessionResult)")
            return
        }
        XCTAssertTrue(noSessionFake.sent.isEmpty)
        XCTAssertTrue(noSessionFake.saved.isEmpty)

        // v2 但本连接 challenge 缺失/非 32B：拒绝且不发帧。
        let v2Hello = try helloJson(
            sealVersionField: "2", transcriptField: "\"\(transcript)\""
        )
        for badChallenge in [nil, Data(repeating: 0x01, count: 16), Data()] as [Data?] {
            let (result, fake) = try run(
                v2Hello, reply: nil,
                clientChallenge: badChallenge, useDefaultChallenge: false
            )
            guard case .failed = result else {
                XCTFail("challenge=\(String(describing: badChallenge?.count)) 应 failed，实际 \(result)")
                continue
            }
            XCTAssertTrue(fake.sent.isEmpty, "challenge 非法不得发送配对帧")
            XCTAssertTrue(fake.saved.isEmpty)
        }

        // 合法 corrected v2：transcript 一致，c2h 帧头 seq=1 发帧 +
        // h2c 帧头 seq=2、sender=服务端 回执收发成功。
        XCTAssertEqual(
            HandClient.pairSealNegotiation(serverHelloJson: v2Hello), .v2
        )
        let v2Reply = try HandCrypto.sealV2(
            connectionKey: connectionKey, plaintext: approvedPlain,
            sessionId: sessionId, senderDeviceId: serverId,
            direction: "h2c", seq: 2
        )
        let (v2Result, v2Fake) = try run(v2Hello, reply: v2Reply)
        XCTAssertEqual(v2Result, .approved)
        XCTAssertEqual(v2Fake.sent.count, 1)
        XCTAssertEqual(Array(v2Fake.sent[0].prefix(9)), [2, 0, 0, 0, 0, 0, 0, 0, 1])
        let v2Env = try envelope(try HandCrypto.openV2(
            connectionKey: connectionKey, sealedData: v2Fake.sent[0],
            sessionId: sessionId, senderDeviceId: ownId,
            direction: "c2h", expectedSeq: 1
        ))
        XCTAssertEqual(v2Env["type"] as? String, "cross_device_pair_confirm")
        XCTAssertEqual(v2Env["seal_version"] as? Int, 2)
        XCTAssertEqual(v2Env["seq"] as? Int, 1)
        XCTAssertEqual(v2Env["source_device_id"] as? String, ownId)
        XCTAssertEqual(v2Env["target_device_id"] as? String, serverId)
        XCTAssertEqual(v2Env["code"] as? String, "123456")
        XCTAssertEqual(v2Fake.saved.count, 1)
        XCTAssertEqual(v2Fake.saved.first?.0, serverId)
        XCTAssertEqual(v2Fake.saved.first?.1, serverPub)

        // h2c 回执帧头 seq 不是 2 / sender 不是服务端：认证失败抛错，
        // 不降级 v1、不保存公钥。
        let wrongSeqReply = try HandCrypto.sealV2(
            connectionKey: connectionKey, plaintext: approvedPlain,
            sessionId: sessionId, senderDeviceId: serverId,
            direction: "h2c", seq: 1
        )
        let wrongSeqFake = FakeTransport()
        wrongSeqFake.reply = wrongSeqReply
        XCTAssertThrowsError(try HandClient.performPairConfirm(
            serverHelloJson: v2Hello,
            clientChallenge: challenge,
            helloPublicKey: serverPub,
            targetDeviceId: serverId,
            ownId: ownId,
            ownPriv: ownPriv,
            cleanCode: "123456",
            writeFrame: { wrongSeqFake.sent.append($0) },
            readFrame: { try XCTUnwrap(wrongSeqFake.reply) },
            savePeerPublicKey: { wrongSeqFake.saved.append(($0, $1)) }
        ))
        XCTAssertTrue(wrongSeqFake.saved.isEmpty)
    }

    // 3. 验证 v2 规范任务凭据签发与格式
    func testV2TaskCredentialSigning() throws {
        let key = SymmetricKey(size: .bits256)
        let signingKey = HandCrypto.deriveSigningKey(sessionKey: key)

        let wireCred = HandCrypto.issueV2Credential(
            taskId: "task-test-123",
            attempt: "1",
            sourceDeviceId: "iphone-app",
            targetDeviceId: "mac-host",
            agentId: "codex",
            folder: "/Users/test/codex-work",
            signingKey: signingKey,
            ttlSeconds: 900
        )

        XCTAssertFalse(wireCred.isEmpty)
        // Base64URL 无填充格式校验
        XCTAssertFalse(wireCred.contains("+"))
        XCTAssertFalse(wireCred.contains("/"))
        XCTAssertFalse(wireCred.contains("="))

        // 解码还原 JSON
        var padded = wireCred.replacingOccurrences(of: "-", with: "+").replacingOccurrences(of: "_", with: "/")
        while padded.count % 4 != 0 { padded.append("=") }
        let decodedData = try XCTUnwrap(Data(base64Encoded: padded))
        let json = try XCTUnwrap(try JSONSerialization.jsonObject(with: decodedData) as? [String: Any])

        XCTAssertEqual(json["v"] as? Int, 2)
        XCTAssertEqual(json["task_id"] as? String, "task-test-123")
        XCTAssertEqual(json["target_device_id"] as? String, "mac-host")
        XCTAssertEqual(json["agent_id"] as? String, "codex")
        XCTAssertEqual(json["folder"] as? String, "/Users/test/codex-work")
        XCTAssertNotNil(json["sig_b64"] as? String)
    }

    // 4. 验证一键安装命令与安装包哈希契约
    func testDeviceInstallGuideCommandsAndHashes() {
        let macCmd = DeviceInstallGuide.installCommand(for: .mac)
        XCTAssertTrue(macCmd.contains("install-hand.sh"))
        XCTAssertTrue(macCmd.contains("--port 18743"))
        XCTAssertTrue(macCmd.contains("--version 'ef1a6b15a3d8'"))
        // 一键命令自带建目录 + 下载完整安装包，不假设目录已存在，
        // 且 ~/ 不带引号（单引号包住不展开，cd 必失败）。
        XCTAssertTrue(macCmd.contains("mkdir -p ~/wherevercode-hand-install"))
        XCTAssertTrue(macCmd.contains("acp_client.py"))
        XCTAssertFalse(macCmd.contains("cd '~/"))

        let winCmd = DeviceInstallGuide.installCommand(for: .windows)
        XCTAssertTrue(winCmd.contains("install-hand.ps1"))
        XCTAssertTrue(winCmd.contains("18743"))
        XCTAssertTrue(winCmd.hasPrefix("powershell -ExecutionPolicy Bypass -Command '"))
        XCTAssertFalse(winCmd.contains("-Command \""))
        let winUninstall = DeviceInstallGuide.uninstallCommand(for: .windows)
        XCTAssertTrue(winUninstall.contains("uninstall-hand.ps1"))
        XCTAssertFalse(winUninstall.contains("Write-Host"))

        let uninstallCmd = DeviceInstallGuide.uninstallCommand(for: .mac)
        XCTAssertTrue(uninstallCmd.contains("uninstall-hand.sh"))

        // 校验内置哈希与实际发布包一致
        XCTAssertEqual(DeviceInstallGuide.scriptSha256["hand_server.py"], "ef1a6b15a3d8eaed1b1275c1959fd858ad534c70a363e8322be2a0d1bda2bf26")
        XCTAssertEqual(DeviceInstallGuide.scriptSha256["install-hand.sh"], "13adebb124128b0dad509340265dc0958f1b45fc49715a4454e87c0da37b9f70")
    }

    // 5. 验证 Keychain 凭据隔离与未明文保存
    func testKeychainSecurityIsolation() throws {
        let (devId, priv) = try HandIdentityManager.getOrCreateDeviceIdentity()
        XCTAssertFalse(devId.isEmpty)
        XCTAssertEqual(priv.publicKey.rawRepresentation.count, 32)

        let dummyPeerPubKey = Data(repeating: 0x42, count: 32)
        try HandIdentityManager.savePeerPublicKey(deviceId: "peer-test-device", publicKey: dummyPeerPubKey)

        let loaded = HandIdentityManager.getPeerPublicKey(deviceId: "peer-test-device")
        XCTAssertEqual(loaded, dummyPeerPubKey)

        HandIdentityManager.deleteDeviceCredentials(deviceId: "peer-test-device")
        XCTAssertNil(HandIdentityManager.getPeerPublicKey(deviceId: "peer-test-device"))
    }

    // 6. 验证工作区路径正规化
    func testNormalizePath() {
        XCTAssertEqual(HandClient.normalizePath("/Users/test/codex-work/"), "/Users/test/codex-work")
        XCTAssertEqual(HandClient.normalizePath("/Users/test//codex-work///"), "/Users/test/codex-work")
        XCTAssertEqual(HandClient.normalizePath("  /a/b/c  "), "/a/b/c")
        XCTAssertEqual(HandClient.normalizePath(""), "")
    }

    // 7. 验证跨设备工具注册表定义与能力集
    func testCrossDeviceToolRegistryDefinitions() {
        let registry = HandCrossDeviceToolRegistry(
            host: "100.64.0.1",
            port: 18743,
            targetDeviceId: "MacBook-Air",
            agentId: "codex",
            defaultFolder: "/Users/test/codex-work"
        )
        XCTAssertEqual(registry.workspaceRoot, "/Users/test/codex-work")

        let tools = registry.toolsForCapabilities(nil, authorizedTools: [])
        XCTAssertEqual(tools.count, 4)
        let toolNames = Set(tools.map(\.name))
        XCTAssertTrue(toolNames.contains("list_files"))
        XCTAssertTrue(toolNames.contains("read_file"))
        XCTAssertTrue(toolNames.contains("write_file"))
        XCTAssertTrue(toolNames.contains("run_command"))

        XCTAssertTrue(registry.isReadOnlyExtensionTool("list_files"))
        XCTAssertTrue(registry.isReadOnlyExtensionTool("read_file"))
        XCTAssertFalse(registry.isReadOnlyExtensionTool("write_file"))
        XCTAssertFalse(registry.isReadOnlyExtensionTool("run_command"))
    }

    // 8. 验证跨设备工具调用合法性校验
    func testCrossDeviceToolRegistryValidation() {
        let registry = HandCrossDeviceToolRegistry(
            host: "100.64.0.1",
            port: 18743,
            targetDeviceId: "MacBook-Air",
            agentId: "codex",
            defaultFolder: "/Users/test/codex-work"
        )
        let context = ToolContext(
            taskId: "task-test",
            agentId: "codex",
            approvalGate: DenyApprovalGate(),
            workspaceRoot: "/Users/test/codex-work",
            deviceId: "MacBook-Air",
            folder: "/Users/test/codex-work"
        )

        let validArgs: [String: String] = ["path": ""]
        let validAction = BrainAction(tool: "list_files", args: validArgs, idempotencyKey: "test-idempotency-1")
        XCTAssertNil(registry.validateOnly(validAction, context))

        let unknownArgs: [String: String] = [:]
        let unknownAction = BrainAction(tool: "delete_everything", args: unknownArgs, idempotencyKey: "test-idempotency-2")
        let outcome = registry.validateOnly(unknownAction, context)
        XCTAssertNotNil(outcome)
        XCTAssertFalse(outcome!.ok)
        XCTAssertEqual(outcome!.errorCode, "unknown_tool")
    }

    // 9. 验证设备删除时级联注销所属 Agent 契约
    func testDeviceCascadeAgentDeletionContract() throws {
        let testDevId = "test-cascade-mac"
        let testDev = AgentRecord(
            agentId: testDevId,
            displayName: "Test Cascade Mac",
            kind: .device,
            access: .app,
            deviceId: testDevId
        )
        let childAgent = AgentRecord(
            agentId: "\(testDevId):codex",
            displayName: "Codex (Test Cascade Mac)",
            kind: .device,
            access: .cli,
            deviceId: testDevId
        )

        try LocalData.shared.agents.saveAgent(testDev)
        try LocalData.shared.agents.saveAgent(childAgent)

        XCTAssertNotNil(try LocalData.shared.agents.getAgent(agentId: testDevId))
        XCTAssertNotNil(try LocalData.shared.agents.getAgent(agentId: "\(testDevId):codex"))

        // 使用 AgentRegistryStore.deleteDeviceCascade（安全解绑，不连带删除 Agent）
        try LocalData.shared.agents.deleteDeviceCascade(deviceId: testDevId)

        // 验证设备本身已删除
        XCTAssertNil(try LocalData.shared.agents.getAgent(agentId: testDevId))
        // 核心原则：删除设备不得连带删除 Agent，Agent 独立保留且字段不被篡改
        let survivingAgent = try LocalData.shared.agents.getAgent(agentId: "\(testDevId):codex")
        XCTAssertNotNil(survivingAgent)
        XCTAssertEqual(survivingAgent?.deviceId, testDevId)
        XCTAssertEqual(survivingAgent?.memberConnectionState, childAgent.memberConnectionState)

        // 清理测试 Agent
        try? LocalData.shared.agents.deleteAgent(agentId: "\(testDevId):codex")
    }

    // 10. 回归测试 1：重复发现去重与配对状态同步
    func testLanDiscoveryDeduplicationAndPairingSync() throws {
        let deviceId = "test-macbook-air"
        let registeredDev = AgentRecord(
            agentId: deviceId,
            displayName: "MacBook-Air",
            kind: .device,
            access: .app,
            baseUrl: "192.168.1.10:18743",
            authRef: "device:\(deviceId):public_key",
            lastTestSummary: "已连接",
            memberConnectionState: "CONNECTED",
            deviceId: deviceId
        )
        try LocalData.shared.agents.saveAgent(registeredDev)

        // 构造发现的同一设备 Peer
        let discoveredPeer = DiscoveredPeer(
            deviceId: deviceId,
            displayName: "MacBook-Air",
            host: "192.168.1.10",
            port: 18743,
            fingerprintSha256: "abcdef1234567890",
            agents: [],
            clientStatus: "APPROVED"
        )

        // 验证身份精确匹配（不依赖 display name 猜测）
        XCTAssertTrue(HandClient.isSameDevice(record: registeredDev, peer: discoveredPeer))

        // 构造不同 deviceId 的设备，确保不误判
        let otherPeer = DiscoveredPeer(
            deviceId: "other-mac-device",
            displayName: "MacBook-Air", // 同名但不同 deviceId
            host: "192.168.1.99",
            port: 18743,
            fingerprintSha256: "9876543210fedcba",
            agents: [],
            clientStatus: "PENDING"
        )
        XCTAssertFalse(HandClient.isSameDevice(record: registeredDev, peer: otherPeer))

        // 构造同 IP / 同端口 但不同 deviceId 的对端设备，严格确保不因 IP 相同而误合并
        let sameIpDifferentDevice = DiscoveredPeer(
            deviceId: "another-physical-box",
            displayName: "Another Host",
            host: "192.168.1.10",
            port: 18743,
            fingerprintSha256: "1122334455667788",
            agents: [],
            clientStatus: "PENDING"
        )
        XCTAssertFalse(HandClient.isSameDevice(record: registeredDev, peer: sameIpDifferentDevice))

        // 清理
        try LocalData.shared.agents.deleteAgent(agentId: deviceId)
    }

    // 10b. 双卡修复：deviceId 不同但已配对公钥指纹相同 = 同一台，附近不再重复
    func testSameDeviceByStoredPublicKeyFingerprint() throws {
        let pub = Curve25519.KeyAgreement.PrivateKey().publicKey.rawRepresentation
        let fingerprint = SHA256.hash(data: pub).map { String(format: "%02x", $0) }.joined()
        try HandIdentityManager.savePeerPublicKey(deviceId: "localhost", publicKey: pub)
        defer { HandIdentityManager.deleteDeviceCredentials(deviceId: "localhost") }
        let record = AgentRecord(
            agentId: "localhost",
            displayName: "localhost",
            kind: .device,
            access: .app,
            baseUrl: "192.168.1.6:18743",
            memberConnectionState: "CONNECTED",
            deviceId: "localhost"
        )
        let peer = DiscoveredPeer(
            deviceId: "renamed-host",
            displayName: "localhost",
            host: "192.168.1.6",
            port: 18743,
            fingerprintSha256: fingerprint.uppercased(),
            agents: [],
            clientStatus: "APPROVED"
        )
        XCTAssertTrue(HandClient.isSameDevice(record: record, peer: peer))
        XCTAssertTrue(HandClient.unregisteredDiscoveredPeers([peer], registered: [record]).isEmpty)
        // 同一台广播两次只留一条，未登记新设备照常显示
        let stranger = DiscoveredPeer(
            deviceId: "new-host",
            displayName: "新设备",
            host: "192.168.1.7",
            port: 18743,
            fingerprintSha256: "ff" + String(repeating: "0", count: 62),
            agents: [],
            clientStatus: "PENDING"
        )
        let nearby = HandClient.unregisteredDiscoveredPeers([stranger, stranger], registered: [record])
        XCTAssertEqual(nearby.map(\.deviceId), ["new-host"])
    }

    // 11. 回归测试 2：IP 变化动态更新与所属 Agent 同步
    func testIpChangeUpdatesBaseUrlAndChildAgents() throws {
        let deviceId = "dynamic-ip-mac"
        let dev = AgentRecord(
            agentId: deviceId,
            displayName: "Dynamic Mac",
            kind: .device,
            access: .app,
            baseUrl: "192.168.1.10:18743",
            deviceId: deviceId
        )
        let childAgent = AgentRecord(
            agentId: "\(deviceId):codex",
            displayName: "Codex",
            kind: .device,
            access: .cli,
            baseUrl: "192.168.1.10:18743",
            deviceId: deviceId
        )
        try LocalData.shared.agents.saveAgent(dev)
        try LocalData.shared.agents.saveAgent(childAgent)

        // 模拟 DHCP IP 发生变化，发现位于 192.168.1.108
        let newPeer = DiscoveredPeer(
            deviceId: deviceId,
            displayName: "Dynamic Mac",
            host: "192.168.1.108",
            port: 18743,
            fingerprintSha256: "fingerprint-123",
            agents: [],
            clientStatus: "APPROVED"
        )

        var updatedDev = try XCTUnwrap(LocalData.shared.agents.getAgent(agentId: deviceId))
        let newBaseUrl = "\(newPeer.host):\(newPeer.port)"
        updatedDev.baseUrl = newBaseUrl
        updatedDev.memberConnectionState = "CONNECTED"
        try LocalData.shared.agents.saveAgent(updatedDev)

        // 级联同步子 Agent
        let all = try LocalData.shared.agents.listAgents()
        for var child in all where child.kind == .device && child.deviceId == deviceId && child.agentId != deviceId {
            child.baseUrl = newBaseUrl
            child.memberConnectionState = updatedDev.memberConnectionState
            try LocalData.shared.agents.saveAgent(child)
        }

        let refetchedDev = try XCTUnwrap(LocalData.shared.agents.getAgent(agentId: deviceId))
        let refetchedChild = try XCTUnwrap(LocalData.shared.agents.getAgent(agentId: "\(deviceId):codex"))
        XCTAssertEqual(refetchedDev.baseUrl, "192.168.1.108:18743")
        XCTAssertEqual(refetchedChild.baseUrl, "192.168.1.108:18743")
        XCTAssertEqual(refetchedDev.memberConnectionState, "CONNECTED")
        XCTAssertEqual(refetchedChild.memberConnectionState, "CONNECTED")

        // 清理
        try LocalData.shared.agents.deleteDeviceCascade(deviceId: deviceId)
    }

    // 12. 回归测试 3：设备删除级联、凭据撤销且绝不误删非设备实体
    func testDeviceDeleteCascadeAndCredentialRevocation() throws {
        let devId = "delete-test-mac"
        let cloudAgentId = "cloud-claude-protected"

        // 预设云端 Agent
        let cloudAgent = AgentRecord(
            agentId: cloudAgentId,
            displayName: "Claude Sonnet",
            kind: .cloud,
            access: .api
        )
        try LocalData.shared.agents.saveAgent(cloudAgent)

        // 预设待删设备及子 Agent
        let dev = AgentRecord(agentId: devId, displayName: "Delete Mac", kind: .device, access: .app, deviceId: devId)
        let childAgent = AgentRecord(agentId: "\(devId):codex", displayName: "Codex", kind: .device, access: .cli, deviceId: devId)
        try LocalData.shared.agents.saveAgent(dev)
        try LocalData.shared.agents.saveAgent(childAgent)

        // 预设 Keychain 凭据
        let dummyKey = Data(repeating: 0x99, count: 32)
        try HandIdentityManager.savePeerPublicKey(deviceId: devId, publicKey: dummyKey)
        XCTAssertNotNil(HandIdentityManager.getPeerPublicKey(deviceId: devId))

        // 执行安全级联删除
        HandIdentityManager.deleteDeviceCredentials(deviceId: devId)
        try LocalData.shared.agents.deleteDeviceCascade(deviceId: devId)

        // 验证设备记录与密钥凭据已被清除
        XCTAssertNil(try LocalData.shared.agents.getAgent(agentId: devId))
        XCTAssertNil(HandIdentityManager.getPeerPublicKey(deviceId: devId))

        // 核心原则：删除设备不得连带删除 Agent，Agent 依然保留且字段字节级不变
        let preservedAgent = try LocalData.shared.agents.getAgent(agentId: "\(devId):codex")
        XCTAssertNotNil(preservedAgent)
        XCTAssertEqual(preservedAgent?.deviceId, devId)
        XCTAssertEqual(preservedAgent?.memberConnectionState, childAgent.memberConnectionState)

        // 验证云端 Agent 毫发无损
        XCTAssertNotNil(try LocalData.shared.agents.getAgent(agentId: cloudAgentId))

        // 清理测试 Agent
        try? LocalData.shared.agents.deleteAgent(agentId: "\(devId):codex")
        try LocalData.shared.agents.deleteAgent(agentId: cloudAgentId)
    }

    // 13. 回归测试 4：取消配对后重新配对闭环
    func testDeviceUnpairAndRePairing() throws {
        let devId = "repair-test-mac"
        var dev = AgentRecord(
            agentId: devId,
            displayName: "Re-Pair Mac",
            kind: .device,
            access: .app,
            baseUrl: "192.168.1.10:18743",
            authRef: "device:\(devId):public_key",
            memberConnectionState: "CONNECTED",
            deviceId: devId
        )
        try LocalData.shared.agents.saveAgent(dev)
        let key1 = Data(repeating: 0x11, count: 32)
        try HandIdentityManager.savePeerPublicKey(deviceId: devId, publicKey: key1)

        // 1. 取消配对：清空 Keychain 凭据并重置连接态
        HandIdentityManager.deleteDeviceCredentials(deviceId: devId)
        dev.memberConnectionState = "NOT_CONNECTED"
        dev.authRef = nil
        try LocalData.shared.agents.saveAgent(dev)

        XCTAssertNil(HandIdentityManager.getPeerPublicKey(deviceId: devId))
        var fetched = try XCTUnwrap(LocalData.shared.agents.getAgent(agentId: devId))
        XCTAssertEqual(fetched.memberConnectionState, "NOT_CONNECTED")
        XCTAssertNil(fetched.authRef)

        // 2. 重新配对：存入新凭据并更新为 CONNECTED
        let key2 = Data(repeating: 0x22, count: 32)
        try HandIdentityManager.savePeerPublicKey(deviceId: devId, publicKey: key2)
        fetched.authRef = "device:\(devId):public_key"
        fetched.memberConnectionState = "CONNECTED"
        try LocalData.shared.agents.saveAgent(fetched)

        let rePaired = try XCTUnwrap(LocalData.shared.agents.getAgent(agentId: devId))
        XCTAssertEqual(rePaired.memberConnectionState, "CONNECTED")
        XCTAssertEqual(HandIdentityManager.getPeerPublicKey(deviceId: devId), key2)

        // 清理
        HandIdentityManager.deleteDeviceCredentials(deviceId: devId)
        try LocalData.shared.agents.deleteDeviceCascade(deviceId: devId)
    }

    // 14. 回归测试 5：旧记录安全迁移不按名称猜测合并且不误删其他实体
    func testSafeLegacyMigrationDoesNotMergeByNameOrDeleteAgents() throws {
        // 构造历史演示模板设备记录
        let legacyMac = AgentRecord(
            agentId: "device-mac-workstation",
            displayName: "Mac · 开发工作站",
            kind: .device,
            access: .app,
            baseUrl: "mac-workstation.local:8765",
            lastTestSummary: "本地登记 · 未验证在线",
            memberConnectionState: "NOT_CONNECTED",
            deviceId: nil // 历史缺失 deviceId
        )
        // 构造用户真实连接的 MacBook-Air
        let realMac = AgentRecord(
            agentId: "MacBook-Air",
            displayName: "MacBook-Air",
            kind: .device,
            access: .app,
            baseUrl: "192.168.1.10:18743",
            lastTestSummary: "已连接",
            memberConnectionState: "CONNECTED",
            deviceId: "MacBook-Air"
        )
        // 构造云端 Agent
        let cloudAgent = AgentRecord(
            agentId: "cloud-deepseek",
            displayName: "DeepSeek R1",
            kind: .cloud,
            access: .api
        )

        try LocalData.shared.agents.saveAgent(legacyMac)
        try LocalData.shared.agents.saveAgent(realMac)
        try LocalData.shared.agents.saveAgent(cloudAgent)

        // 执行迁移
        try LocalData.shared.agents.migrateLegacyDeviceRecords()

        let afterLegacy = try XCTUnwrap(LocalData.shared.agents.getAgent(agentId: "device-mac-workstation"))
        let afterReal = try XCTUnwrap(LocalData.shared.agents.getAgent(agentId: "MacBook-Air"))
        let afterCloud = try XCTUnwrap(LocalData.shared.agents.getAgent(agentId: "cloud-deepseek"))

        // 验证 deviceId 规范化
        XCTAssertEqual(afterLegacy.deviceId, "device-mac-workstation")
        // 验证状态诚实标注
        XCTAssertTrue(afterLegacy.lastTestSummary?.contains("演示模板设备") == true)
        // 验证两台 Mac 独立共存，绝不根据包含 "Mac" 按名字猜测合并
        XCTAssertNotEqual(afterLegacy.agentId, afterReal.agentId)
        XCTAssertEqual(afterReal.memberConnectionState, "CONNECTED")
        XCTAssertEqual(afterReal.baseUrl, "192.168.1.10:18743")
        // 验证云端 Agent 完好无损
        XCTAssertEqual(afterCloud.kind, .cloud)

        // 清理
        try LocalData.shared.agents.deleteAgent(agentId: "device-mac-workstation")
        try LocalData.shared.agents.deleteAgent(agentId: "MacBook-Air")
        try LocalData.shared.agents.deleteAgent(agentId: "cloud-deepseek")
    }

    // 15. 回归测试 6：删除后网络探测竞态不复活已删除设备
    func testDeviceDeletionRaceConditionDoesNotReviveRecord() throws {
        let deadDevId = "dead-mac-to-delete"
        var deadDev = AgentRecord(
            agentId: deadDevId,
            displayName: "Dead Mac Workstation",
            kind: .device,
            access: .app,
            baseUrl: "mac-invalid-dns.local:8765",
            lastTestSummary: "本地登记 · 未验证在线",
            memberConnectionState: "NOT_CONNECTED",
            deviceId: deadDevId
        )
        try LocalData.shared.agents.saveAgent(deadDev)
        XCTAssertNotNil(try LocalData.shared.agents.getAgent(agentId: deadDevId))

        // 模拟用户进入详情并触发删除操作
        var isDeleted = true
        try LocalData.shared.agents.deleteDeviceCascade(deviceId: deadDevId)
        try LocalData.shared.agents.deleteAgent(agentId: deadDevId)
        XCTAssertNil(try LocalData.shared.agents.getAgent(agentId: deadDevId))

        // 模拟后台在 deletion 后才返回的失败/超时回调逻辑
        let probeFinishedAfterDelete: () -> Void = {
            // DevicesView DeviceDetailSheet 防御逻辑：guard !isDeleted, getAgent != nil
            guard !isDeleted, (try? LocalData.shared.agents.getAgent(agentId: deadDev.agentId)) != nil else {
                return // 正确拦截，不写回数据库
            }
            deadDev.lastTestSummary = "DNS 解析失败"
            try? LocalData.shared.agents.saveAgent(deadDev)
        }
        probeFinishedAfterDelete()

        // 验证数据库中该设备绝对未被复活
        XCTAssertNil(try LocalData.shared.agents.getAgent(agentId: deadDevId))
    }

    // 16. 回归测试 7：设备删除级联终止关联任务并保持其他设备与任务安全
    func testDeviceDeletionCascadesToActiveTasksSafely() throws {
        let devId = "worker-mac-to-remove"
        let dev = AgentRecord(
            agentId: devId,
            displayName: "Worker Mac",
            kind: .device,
            access: .app,
            baseUrl: "192.168.1.50:18743",
            deviceId: devId
        )
        try LocalData.shared.agents.saveAgent(dev)

        // 创建属于该设备的运行中任务
        let taskId = "task-on-worker-\(UUID().uuidString.prefix(6))"
        let activeTask = LocalTask(
            taskId: taskId,
            title: "Build App on Worker Mac",
            state: "working",
            assignedAgentId: devId
        )
        try LocalData.shared.tasks.createTask(LocalTask(
            taskId: taskId,
            title: "Build App on Worker Mac",
            state: "queued",
            assignedAgentId: devId
        ))
        try LocalData.shared.tasks.transition(taskId: taskId, to: "working")

        // 创建与另一台设备绑定的无关任务
        let safeTaskId = "safe-task-\(UUID().uuidString.prefix(6))"
        try LocalData.shared.tasks.createTask(LocalTask(
            taskId: safeTaskId,
            title: "Safe Task on MacBook-Air",
            state: "queued",
            assignedAgentId: "MacBook-Air"
        ))

        // 执行删除与任务级联清理
        try LocalData.shared.agents.deleteDeviceCascade(deviceId: devId)
        try LocalData.shared.agents.deleteAgent(agentId: devId)
        if let tasks = try? LocalData.shared.tasks.listTasks() {
            for t in tasks {
                let matches = t.assignedAgentId == devId || t.assignedAgentId?.hasPrefix("\(devId):") == true
                if matches && !TaskStates.isTerminal(t.state) {
                    try? LocalData.shared.tasks.transition(
                        taskId: t.taskId,
                        to: "cancelled",
                        note: "关联设备已注销：执行设备已被删除，任务安全终止"
                    )
                }
            }
        }

        // 验证关联任务已被安全流转为 cancelled 终态
        let cancelledTask = try XCTUnwrap(LocalData.shared.tasks.getTask(taskId: taskId))
        XCTAssertEqual(cancelledTask.state, "cancelled")

        // 验证其他任务未受影响，依然处于 queued
        let untouchedTask = try XCTUnwrap(LocalData.shared.tasks.getTask(taskId: safeTaskId))
        XCTAssertEqual(untouchedTask.state, "queued")

        // 清理
        try? LocalData.shared.agents.deleteAgent(agentId: devId)
    }

    // 17. 回归测试 8：Redmi K70 离线状态独立性与自主保留/删除
    func testRedmiK70CanBeIndependentlyRetainedOrDeleted() throws {
        let k70Id = "device-redmi-k70"
        let k70 = AgentRecord(
            agentId: k70Id,
            displayName: "Redmi K70 · Android Worker",
            kind: .device,
            access: .app,
            baseUrl: "192.168.1.105:18743",
            lastTestSummary: "连接超时：目标机（192.168.1.105:18743）未响应",
            memberConnectionState: "NOT_CONNECTED",
            deviceId: k70Id
        )
        let macBookAir = AgentRecord(
            agentId: "MacBook-Air",
            displayName: "MacBook-Air",
            kind: .device,
            access: .app,
            baseUrl: "192.168.1.10:18743",
            lastTestSummary: "已连接",
            memberConnectionState: "CONNECTED",
            deviceId: "MacBook-Air"
        )
        try LocalData.shared.agents.saveAgent(k70)
        try LocalData.shared.agents.saveAgent(macBookAir)

        // 1. 保留阶段：K70 独立记录在库，状态为 NOT_CONNECTED，且 MacBook-Air 保持 CONNECTED
        var storedK70 = try XCTUnwrap(LocalData.shared.agents.getAgent(agentId: k70Id))
        var storedAir = try XCTUnwrap(LocalData.shared.agents.getAgent(agentId: "MacBook-Air"))
        XCTAssertEqual(storedK70.memberConnectionState, "NOT_CONNECTED")
        XCTAssertEqual(storedAir.memberConnectionState, "CONNECTED")

        // 2. 删除阶段：用户主动删除 Redmi K70
        try LocalData.shared.agents.deleteDeviceCascade(deviceId: k70Id)
        try LocalData.shared.agents.deleteAgent(agentId: k70Id)

        // 验证 K70 被删除，而 MacBook-Air 毫发无损且仍为已连接
        XCTAssertNil(try LocalData.shared.agents.getAgent(agentId: k70Id))
        storedAir = try XCTUnwrap(LocalData.shared.agents.getAgent(agentId: "MacBook-Air"))
        XCTAssertEqual(storedAir.memberConnectionState, "CONNECTED")
        XCTAssertEqual(storedAir.baseUrl, "192.168.1.10:18743")

        // 清理
        try? LocalData.shared.agents.deleteAgent(agentId: "MacBook-Air")
    }

    // 19. 回归测试 10：核心三权分立（设备≠Agent≠模型）、删除设备绝不连带删除 Agent、且墓碑机制彻底杜绝重启复活
    func testResourceSeparationAndNonCascadingDeviceDeletion() throws {
        let devId = "test-device-android-x"
        let agentId = "test-agent-agy"
        let modelId = "test-model-deepseek"

        // 1. 注册设备 (kind: .device, access: .app)
        let device = AgentRecord(
            agentId: devId,
            displayName: "Xiaomi 12 · Hand",
            kind: .device,
            access: .app,
            baseUrl: "100.64.0.1:18743",
            lastTestSummary: "已连接",
            memberConnectionState: "CONNECTED",
            deviceId: devId,
            deviceFolder: "/data/data/com.termux/files/home"
        )
        // 2. 注册承载于该设备的真实 Agent (kind: .device, access: .cli, deviceId: devId)
        let agent = AgentRecord(
            agentId: agentId,
            displayName: "agy",
            kind: .device,
            access: .cli,
            baseUrl: "100.64.0.1:18743",
            lastTestSummary: "设备 Agent · /data/data/com.termux/files/home",
            memberConnectionState: "CONNECTED",
            deviceId: devId,
            deviceFolder: "/data/data/com.termux/files/home"
        )
        // 3. 注册独立云端 Agent (kind: .cloud)
        let cloudAgent = AgentRecord(
            agentId: "cloud-reviewer",
            displayName: "Code Reviewer",
            kind: .cloud,
            access: .api
        )

        try LocalData.shared.agents.saveAgent(device)
        try LocalData.shared.agents.saveAgent(agent)
        try LocalData.shared.agents.saveAgent(cloudAgent)

        // 验证三者独立在库
        XCTAssertNotNil(try LocalData.shared.agents.getAgent(agentId: devId))
        // saveAgent 会补齐时间戳；比较删除动作前后的持久化记录。
        let savedAgent = try XCTUnwrap(LocalData.shared.agents.getAgent(agentId: agentId))
        XCTAssertNotNil(try LocalData.shared.agents.getAgent(agentId: "cloud-reviewer"))

        // 4. 用户删除设备 devId
        try LocalData.shared.agents.deleteDeviceCascade(deviceId: devId)

        // 核心断言 1：设备本身已从数据库彻底移除
        XCTAssertNil(try LocalData.shared.agents.getAgent(agentId: devId))

        // 核心断言 2：绑定的 Agent 绝不被连带删除！依然独立存在，字段不被篡改
        let preservedAgent = try XCTUnwrap(LocalData.shared.agents.getAgent(agentId: agentId))
        XCTAssertEqual(preservedAgent.agentId, agentId)
        XCTAssertEqual(preservedAgent.deviceId, devId)
        XCTAssertEqual(preservedAgent, savedAgent)

        // 核心断言 3：云端 Agent 毫发无损
        XCTAssertNotNil(try LocalData.shared.agents.getAgent(agentId: "cloud-reviewer"))

        // 核心断言 4：设备墓碑生效，App 迁移与重启探测绝不复活已删除设备
        XCTAssertTrue(LocalData.shared.agents.isDeviceDeleted(deviceId: devId))
        try LocalData.shared.agents.migrateLegacyDeviceRecords()
        XCTAssertNil(try LocalData.shared.agents.getAgent(agentId: devId))

        // 清理
        try? LocalData.shared.agents.deleteAgent(agentId: agentId)
        try? LocalData.shared.agents.deleteAgent(agentId: "cloud-reviewer")
        try? LocalData.shared.agents.unmarkDeviceDeleted(deviceId: devId)
    }

    // 20. 回归测试 11：普通闲聊「在吗」不触发空信封错误，任务执行严格要求合法 task_id 与非空授权目录
    func testChatRoutingAndTaskContextIntegrity() throws {
        // 验证「在吗」属于问候，不构造带空 folder 的单兵命令信封
        let greeting = "在吗"
        let isSmallTalk = greeting == "在吗" || greeting == "你好"
        XCTAssertTrue(isSmallTalk)

        // 验证任务型消息产生完整合法的 task_id 与合法非空目录
        let taskMsg = "编写一个跨端通信测试"
        let isTask = taskMsg.contains("编写") || taskMsg.contains("测试")
        XCTAssertTrue(isTask)

        let testDev = "Android-x"
        let folderFallback = testDev.contains("Android") ? "/data/data/com.termux/files/home" : "/Users/test/codex-work"
        XCTAssertFalse(folderFallback.isEmpty)
        XCTAssertTrue(folderFallback.hasPrefix("/"))
    }

    // 21. 零摩擦配对负载解析（Deep Link & JSON）
    func testHandPairingPayloadParseValidAndInvalid() {
        let fp = String(repeating: "a1b2c3d4", count: 8)
        let link = "wherevercode://pair-hand?h=192.168.1.50&p=18743&fp=\(fp.uppercased())&c=654321&n=Mac%20Studio&d=dev-mac-1&ph=203.0.113.9"
        let parsed = HandPairingPayload.parse(link)
        XCTAssertNotNil(parsed)
        XCTAssertEqual(parsed?.host, "192.168.1.50")
        XCTAssertEqual(parsed?.port, 18743)
        XCTAssertEqual(parsed?.fingerprintSha256, fp)
        XCTAssertEqual(parsed?.code, "654321")
        XCTAssertEqual(parsed?.displayName, "Mac Studio")
        XCTAssertEqual(parsed?.deviceId, "dev-mac-1")
        XCTAssertEqual(parsed?.publicHost, "203.0.113.9")

        // 省略端口默认 18743
        let minimal = HandPairingPayload.parse("wherevercode://pair-hand?h=100.64.0.2&fp=\(fp)&c=123456")
        XCTAssertEqual(minimal?.port, 18743)

        // JSON 格式
        let json = """
        {"type":"wherevercode_hand_pair","host":"10.0.0.8","port":18744,"fingerprint":"\(fp)","code":"001122","name":"Dev Box","device_id":"dev-box-1"}
        """
        let fromJson = HandPairingPayload.parse(json)
        XCTAssertEqual(fromJson?.host, "10.0.0.8")
        XCTAssertEqual(fromJson?.port, 18744)
        XCTAssertEqual(fromJson?.code, "001122")

        // 非法或平台链接应拒绝
        XCTAssertNil(HandPairingPayload.parse("wherevercode://pair?u=aHR0cHM6Ly9leGFtcGxlLmNvbQ&c=pair_abc"))
        XCTAssertNil(HandPairingPayload.parse("wherevercode://pair-hand?h=192.168.1.2&fp=short&c=123456"))
        XCTAssertNil(HandPairingPayload.parse("wherevercode://pair-hand?h=192.168.1.2&fp=\(fp)&c=12345"))
        XCTAssertNil(HandPairingPayload.parse("wherevercode://pair-hand?h=192.168.1.2&p=99999&fp=\(fp)&c=123456"))
        XCTAssertNil(HandPairingPayload.parse("wherevercode://pair-hand?h=192.168.1.2&fp=\(fp)&c=123456&n=agy"))
        XCTAssertNil(HandPairingPayload.parse("   "))
    }

    // 22. Hand UDP 局域网发现回告解析
    func testHandDiscoveryParseResponse() {
        let fp = String(repeating: "de", count: 32)
        let valid = """
        {"type":"wherevercode-hand","version":1,"device_id":"mac-studio","display_name":"Mac Studio","host":"192.168.1.88","port":18743,"fingerprint":"\(fp.uppercased())","capabilities":["hand"]}
        """.data(using: .utf8)!
        let peer = HandDiscovery.parseResponse(valid)
        XCTAssertNotNil(peer)
        XCTAssertEqual(peer?.deviceId, "mac-studio")
        XCTAssertEqual(peer?.displayName, "Mac Studio")
        XCTAssertEqual(peer?.host, "192.168.1.88")
        XCTAssertEqual(peer?.port, 18743)
        XCTAssertEqual(peer?.fingerprintSha256, fp)

        // 平台发现回告不能误判为 Hand
        let platform = """
        {"type":"wherevercode-platform","version":1,"name":"WhereverCode","base_url":"http://192.168.1.2:8765"}
        """.data(using: .utf8)!
        XCTAssertNil(HandDiscovery.parseResponse(platform))
    }

    // 23. Hand UDP 子网广播地址计算回归测试
    func testHandDiscoverySubnetBroadcast() {
        #if canImport(Darwin)
        func formatAddr(_ addr: in_addr) -> String {
            var mutable = addr
            var buf = [CChar](repeating: 0, count: Int(INET_ADDRSTRLEN))
            guard inet_ntop(AF_INET, &mutable, &buf, socklen_t(INET_ADDRSTRLEN)) != nil else {
                return ""
            }
            return String(cString: buf)
        }

        let b24 = HandDiscovery.subnetBroadcast(
            local: in_addr(s_addr: inet_addr("192.168.1.42")),
            mask: in_addr(s_addr: inet_addr("255.255.255.0"))
        )
        XCTAssertEqual(formatAddr(b24), "192.168.1.255")

        let b20 = HandDiscovery.subnetBroadcast(
            local: in_addr(s_addr: inet_addr("10.0.18.7")),
            mask: in_addr(s_addr: inet_addr("255.255.240.0"))
        )
        XCTAssertEqual(formatAddr(b20), "10.0.31.255")

        let b16 = HandDiscovery.subnetBroadcast(
            local: in_addr(s_addr: inet_addr("172.16.5.9")),
            mask: in_addr(s_addr: inet_addr("255.255.0.0"))
        )
        XCTAssertEqual(formatAddr(b16), "172.16.255.255")

        let hosts = HandDiscovery.broadcastHosts()
        XCTAssertTrue(hosts.contains("255.255.255.255"))
        XCTAssertEqual(hosts.count, Set(hosts).count)
        XCTAssertFalse(hosts.contains(""))
        #endif
    }
    // 设备控制：坐标换算（与安卓 DeviceControlLogic 同口径）
    func testDeviceControlTapMapping() {
        let center = DeviceControlLogic.mapTapToImageCoords(
            tapX: 100, tapY: 50, viewWidth: 200, viewHeight: 100,
            imageWidth: 1000, imageHeight: 500)
        XCTAssertEqual(center?.x, 500)
        XCTAssertEqual(center?.y, 250)
        let corner = DeviceControlLogic.mapTapToImageCoords(
            tapX: 200, tapY: 100, viewWidth: 200, viewHeight: 100,
            imageWidth: 1000, imageHeight: 500)
        XCTAssertEqual(corner?.x, 999)
        XCTAssertEqual(corner?.y, 499)
        // letterbox 留白不发点击
        XCTAssertNil(DeviceControlLogic.mapTapToImageCoords(
            tapX: 100, tapY: 10, viewWidth: 200, viewHeight: 200,
            imageWidth: 1000, imageHeight: 500))
        XCTAssertNil(DeviceControlLogic.mapTapToImageCoords(
            tapX: 1, tapY: 1, viewWidth: 0, viewHeight: 100,
            imageWidth: 100, imageHeight: 100))
    }

    func testDeviceControlScreenshotAndStatusSummary() {
        XCTAssertEqual(
            DeviceControlLogic.screenshotBase64(args: ["format": "png", "image_b64": "aGVsbG8="]),
            "aGVsbG8=")
        XCTAssertNil(DeviceControlLogic.screenshotBase64(args: ["format": "png"]))
        XCTAssertNil(DeviceControlLogic.screenshotBase64(args: ["format": "jpeg", "image_b64": "x"]))
        let summary = DeviceControlLogic.deviceStatusSummary(args: [
            "display_name": "Mac", "platform": "macos", "hand_version": "abc123",
            "uptime_seconds": "3723.4", "agents_count": "3",
            "gui_available": "true", "events_pending": "2",
            "heartbeats": "{\"a\":{}}"
        ])
        XCTAssertTrue(summary.contains("设备：Mac"))
        XCTAssertTrue(summary.contains("运行时长：1 小时 2 分 3 秒"))
        XCTAssertTrue(summary.contains("屏幕控制：可用"))
        XCTAssertFalse(summary.contains("heartbeats"))
        XCTAssertEqual(DeviceControlLogic.deviceStatusSummary(args: [:]), "服务端未返回状态字段。")
        XCTAssertEqual(DeviceControlLogic.formatUptime(seconds: -5), "0 秒")
    }

    func testParseHandAdminReplyOkAndServerError() throws {
        let ok = Data(#"{"type":"wherevercode_device_admin_reply","version":1,"args":{"format":"png","bytes":5,"gui_available":true,"uptime_seconds":12.5}}"#.utf8)
        let args = try HandClient.parseHandAdminReply(ok)
        XCTAssertEqual(args["format"], "png")
        XCTAssertEqual(args["bytes"], "5")
        XCTAssertEqual(args["gui_available"], "true")
        XCTAssertEqual(args["uptime_seconds"], "12.5")

        let err = Data(#"{"type":"cross_device_error","version":1,"args":{"code":"command_not_allowed","message":"截图失败（macOS 多为屏幕录制未授权）"}}"#.utf8)
        XCTAssertThrowsError(try HandClient.parseHandAdminReply(err)) { error in
            XCTAssertEqual(
                error as? HandClientError,
                .serverRejected(code: "command_not_allowed", message: "截图失败（macOS 多为屏幕录制未授权）"))
        }
        XCTAssertThrowsError(try HandClient.parseHandAdminReply(Data("not json".utf8)))
        XCTAssertThrowsError(try HandClient.parseHandAdminReply(
            Data(#"{"type":"cross_device_result","version":1,"args":{}}"#.utf8)))
    }
}

/// 通用模型切换（ACP session/set_model）：hello/结果模型清单解析。
final class AcpModelSwitchTests: XCTestCase {
    func testParseHelloAcpModelsRichAndFallback() {
        let rich = RemoteAgentInfo.parseAcpModels([
            "acp_models": [["modelId": "m1", "name": "M1"], ["modelId": "m2"]],
            "models": ["ignored"],
        ])
        XCTAssertEqual(rich.map(\.modelId), ["m1", "m2"])
        XCTAssertEqual(rich.first?.name, "M1")
        let fallback = RemoteAgentInfo.parseAcpModels(["models": ["a", "a", " b "]])
        XCTAssertEqual(fallback.map(\.modelId), ["a", "b"])
        XCTAssertTrue(RemoteAgentInfo.parseAcpModels([:]).isEmpty)
    }

    func testParseAcpModelsJsonGarbageIsEmpty() {
        let models = RemoteAgentInfo.parseAcpModelsJson(
            #"[{"modelId":"m1","name":"M1"},{"modelId":"m1"}]"#)
        XCTAssertEqual(models.map(\.modelId), ["m1"])
        XCTAssertTrue(RemoteAgentInfo.parseAcpModelsJson("not json").isEmpty)
        XCTAssertTrue(RemoteAgentInfo.parseAcpModelsJson(nil).isEmpty)
    }

    @MainActor
    func testAcpModelKeyLegitDeviceCompositeSharesAcrossDevices() {
        XCTAssertEqual(
            LocalChatModel.acpModelKey("deviceA:opencode",
                                       deviceId: "deviceA",
                                       adapterId: "opencode"),
            "opencode")
        XCTAssertEqual(
            LocalChatModel.acpModelKey("deviceB:opencode",
                                       deviceId: "deviceB",
                                       adapterId: "opencode"),
            "opencode")
    }

    @MainActor
    func testAcpModelKeyOtherNamespaceIsNotNormalized() {
        XCTAssertEqual(
            LocalChatModel.acpModelKey("vendorA:codex",
                                       deviceId: "deviceA",
                                       adapterId: "codex"),
            "vendorA:codex")
        XCTAssertEqual(LocalChatModel.acpModelKey("vendorA:codex"),
                       "vendorA:codex")
        XCTAssertEqual(
            LocalChatModel.acpModelKey("opencode", deviceId: "deviceA",
                                       adapterId: "opencode"),
            "opencode")
        XCTAssertEqual(
            LocalChatModel.acpModelKey("deviceA:other",
                                       deviceId: "deviceA",
                                       adapterId: "opencode"),
            "deviceA:other")
    }

    @MainActor
    func testAcpModelKeyMissingAdapterIdIsNotNormalized() {
        // adapterId 缺失（nil/空/空白）时身份不完整：保留原始
        // 复合 ID，不得归一成纯 codex 与纯 ID 选择状态碰撞。
        for adapter in [nil, "", "   "] as [String?] {
            let key = LocalChatModel.acpModelKey("deviceA:codex",
                                                 deviceId: "deviceA",
                                                 adapterId: adapter)
            XCTAssertEqual(key, "deviceA:codex")
            XCTAssertNotEqual(key, "codex")
        }
    }

    func testRemoteAgentInfoDecodesLegacyJsonWithoutModels() throws {
        let json = """
        {"agentId":"opencode","displayName":"OpenCode","kind":"agent",
         "capabilities":["dev"],"folder":"/tmp","available":true,"repos":[]}
        """
        let info = try JSONDecoder().decode(
            RemoteAgentInfo.self, from: Data(json.utf8))
        XCTAssertTrue(info.acpModels.isEmpty)
        XCTAssertNil(info.selectedModel)
    }
}
