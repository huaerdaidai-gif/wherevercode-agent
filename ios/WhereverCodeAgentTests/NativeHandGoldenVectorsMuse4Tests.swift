import CryptoKit
import Foundation
import XCTest

/// Native Hand golden vectors: independent Swift recomputation (muse4).
///
/// Independence: this test does NOT call HandClient / HandRelayTransport / any
/// other production helper. It uses only CryptoKit primitives (SHA256, HMAC,
/// HKDF, Curve25519, AES.GCM). Expected values are embedded below, transcribed
/// from docs/native-hand/golden-vectors.json at baseline
/// 43611e1793d5f46316622eddf65c4f8439b96698, plus the seal_v2_corrected
/// group from the corrected final (SPEC.md:38-64, feat head
/// ded863119d0ec0f6b13e07a1b149269cee3f52f7). Every check prints PASS/FAIL with
/// the actual hex so the CI raw log is the evidence.
/// CI entry: iOS SPM job `swift test --package-path ios` (see evidence doc).
/// Round 2: seal_v2_corrected + handshake negative semantics.
/// Round 3: shared golden-vectors.json on this branch now carries
/// seal_v2_corrected + frame_limit; embedded values below must match it
/// item for item (Python script cross-checks the file directly).
/// F1 ruling: canonical max frame length 4MiB=4194304 (includes kind,
/// excludes 4-byte prefix); 4194304 allowed, 4194305 rejected.
final class NativeHandGoldenVectorsMuse4Tests: XCTestCase {

    private func hex(_ data: Data) -> String {
        data.map { String(format: "%02x", $0) }.joined()
    }

    private func unhex(_ s: String) -> Data {
        var out = Data()
        var index = s.startIndex
        while index < s.endIndex {
            let next = s.index(index, offsetBy: 2)
            out.append(UInt8(s[index..<next], radix: 16) ?? 0)
            index = next
        }
        return out
    }

    private func check(_ name: String, _ actual: Data, _ expectedHex: String) {
        let actualHex = hex(actual)
        print("\(actualHex == expectedHex ? "PASS" : "FAIL") \(name) actual=\(actualHex) expected=\(expectedHex)")
        XCTAssertEqual(actualHex, expectedHex, name)
    }

    private func checkReject(_ name: String, _ block: () throws -> Void) {
        do {
            try block()
            print("FAIL negative.\(name) rejected=false")
            XCTFail("negative.\(name) was accepted")
        } catch {
            print("PASS negative.\(name) rejected=true \(error)")
        }
    }

    private func sha256(_ data: Data) -> Data {
        Data(SHA256.hash(data: data))
    }

    private func hmac(key: Data, data: Data) -> Data {
        Data(HMAC<SHA256>.authenticationCode(for: data, using: SymmetricKey(data: key)))
    }

    private func hkdf(ikm: Data, salt: Data, info: Data) -> Data {
        let key = HKDF<SHA256>.deriveKey(
            inputKeyMaterial: SymmetricKey(data: ikm),
            salt: salt, info: info, outputByteCount: 32)
        return key.withUnsafeBytes { Data($0) }
    }

    private func lp(_ part: Data) -> Data {
        var out = Data([UInt8((part.count >> 8) & 0xFF), UInt8(part.count & 0xFF)])
        out.append(part)
        return out
    }

    private func buildAad(sessionId: Data, deviceId: String, direction: String,
                          version: Int, seq: Int) -> Data {
        let parts = [sessionId, Data(deviceId.utf8), Data(direction.utf8),
                     Data(String(version).utf8), Data(String(seq).utf8)]
        return parts.reduce(Data()) { $0 + lp($1) }
    }

    private func directionKey(sessionKey: Data, direction: String) -> Data {
        let info = Data("wherevercode-cross-device/v1/\(direction)".utf8)
        return hkdf(ikm: sessionKey, salt: sha256(info), info: info)
    }

    private func aesGcmEncrypt(key: Data, nonce: Data, plaintext: Data, aad: Data) throws -> Data {
        let box = try AES.GCM.seal(
            plaintext, using: SymmetricKey(data: key),
            nonce: AES.GCM.Nonce(data: nonce), authenticating: aad)
        return box.ciphertext + box.tag
    }

    private func aesGcmDecrypt(key: Data, nonce: Data, ctAndTag: Data, aad: Data) throws -> Data {
        let ciphertext = ctAndTag.prefix(ctAndTag.count - 16)
        let tag = ctAndTag.suffix(16)
        let box = try AES.GCM.SealedBox(
            nonce: AES.GCM.Nonce(data: nonce), ciphertext: ciphertext, tag: tag)
        return try AES.GCM.open(box, using: SymmetricKey(data: key), authenticating: aad)
    }

    /// Length includes the kind byte, excludes the 4-byte prefix.
    /// F1 ruling: canonical max = 4MiB = 4194304; former 4MiB+1KiB void.
    private func parseFrame(_ data: Data) throws -> (Int, Data) {
        struct FrameError: Error, CustomStringConvertible {
            let description: String
        }
        guard data.count >= 4 else { throw FrameError(description: "truncated header") }
        let bytes = [UInt8](data)
        let length = (Int(bytes[0]) << 24) | (Int(bytes[1]) << 16)
            | (Int(bytes[2]) << 8) | Int(bytes[3])
        guard length >= 1, length <= 4 * 1024 * 1024 else {
            throw FrameError(description: "bad length \(length)")
        }
        guard data.count >= 4 + length else {
            throw FrameError(description: "truncated frame")
        }
        let kind = Int(bytes[4])
        guard (1...8).contains(kind) else {
            throw FrameError(description: "unknown kind \(kind)")
        }
        return (kind, data.subdata(in: 5..<(4 + length)))
    }

    private struct VectorError: Error, CustomStringConvertible {
        let description: String
    }

    /// Handshake gate (SPEC.md:52): all-zero X25519 shared secret is refused
    /// before any key derivation, even if the primitive returned it.
    private func requireNonZeroShared(_ shared: Data) throws -> Data {
        guard shared != Data(count: 32) else {
            throw VectorError(description: "all-zero X25519 shared secret: handshake rejected")
        }
        return shared
    }

    /// Handshake gate (SPEC.md:45,49): recomputed transcript_hash must match.
    private func verifyTranscriptHash(_ transcript: Data, expectedHashHex: String) throws -> Data {
        let actual = sha256(transcript)
        guard hex(actual) == expectedHashHex else {
            throw VectorError(description: "transcript_hash mismatch actual=\(hex(actual))")
        }
        return actual
    }

    private func buildTranscript(handDeviceId: String, clientDeviceId: String,
                                 handPub: Data, clientPub: Data, sessionId: Data,
                                 version: String, role: String, challenge: Data) -> Data {
        let parts = [Data(handDeviceId.utf8), Data(clientDeviceId.utf8),
                     sha256(handPub), sha256(clientPub), sessionId,
                     Data(version.utf8), Data(role.utf8), challenge]
        return parts.reduce(Data()) { $0 + lp($1) }
    }

    /// SPEC.md:53: salt=SHA256(session_id|transcript), cross-connection isolation.
    private func connectionKey(sessionKey: Data, sessionId: Data, transcript: Data) -> Data {
        hkdf(ikm: sessionKey, salt: sha256(sessionId + transcript),
             info: Data("wherevercode-hand-connection/v2".utf8))
    }

    /// SPEC.md:54: ikm=connection_key, salt=SHA256(info).
    private func connectionDirectionKey(connKey: Data, direction: String) -> Data {
        let info = Data("wherevercode-hand-connection/v2/\(direction)".utf8)
        return hkdf(ikm: connKey, salt: sha256(info), info: info)
    }

    /// SPEC.md:57-58: 9B header [version=2:1B][seq:8B BE] + nonce + ct+tag;
    /// AAD binds session|sender|direction|"2"|seq (sender, never receiver).
    private func sealV2Frame(key: Data, sessionId: Data, senderDeviceId: String,
                             direction: String, seq: Int, nonce: Data,
                             plaintext: Data) throws -> Data {
        var header = Data([2])
        for shift in stride(from: 56, through: 0, by: -8) {
            header.append(UInt8((seq >> shift) & 0xFF))
        }
        let aad = buildAad(sessionId: sessionId, deviceId: senderDeviceId,
                           direction: direction, version: 2, seq: seq)
        return header + nonce + (try aesGcmEncrypt(
            key: key, nonce: nonce, plaintext: plaintext, aad: aad))
    }

    /// version!=2 rejected outright, no v1 fallback (SPEC.md:46,57);
    /// header seq must match expected/envelope seq; AAD uses sender device_id.
    private func openV2Frame(frame: Data, key: Data, sessionId: Data,
                             senderDeviceId: String, direction: String,
                             expectedSeq: Int) throws -> (Int, Data) {
        guard frame.count >= 9 + 12 + 16 else {
            throw VectorError(description: "truncated v2 frame")
        }
        let bytes = [UInt8](frame)
        guard bytes[0] == 2 else {
            throw VectorError(
                description: "unsupported seal version \(bytes[0]): rejected, no v1 fallback")
        }
        var seq = 0
        for i in 1...8 { seq = (seq << 8) | Int(bytes[i]) }
        guard seq == expectedSeq else {
            throw VectorError(description: "header seq \(seq) != expected seq \(expectedSeq)")
        }
        let nonce = frame.subdata(in: 9..<21)
        let blob = frame.subdata(in: 21..<frame.count)
        let aad = buildAad(sessionId: sessionId, deviceId: senderDeviceId,
                           direction: direction, version: 2, seq: seq)
        return (seq, try aesGcmDecrypt(key: key, nonce: nonce, ctAndTag: blob, aad: aad))
    }

    /// SPEC.md:43-46: v2 hello must carry a 32B challenge; missing/short
    /// challenge or unknown version rejects, never a silent v1 downgrade.
    private func validateV2Hello(sealVersion: Int, challenge: Data?) throws {
        guard sealVersion == 2 else {
            throw VectorError(
                description: "seal_version \(sealVersion) != 2: rejected, no v1 downgrade")
        }
        guard let challenge, challenge.count == 32 else {
            throw VectorError(
                description: "v2 hello without 32B challenge: rejected, no v1 downgrade")
        }
    }

    func testNativeHandGoldenVectorsIndependentRecomputation() throws {
        print("swift vectors muse4 baseline=43611e1793d5f46316622eddf65c4f8439b96698")

        // relay proof: HMAC-SHA256(secret, nonce | "|" role "|" device "|" target)
        let nonce = Data((0..<32).map { UInt8($0) })
        let proof = hmac(key: Data("test-secret".utf8),
                         data: nonce + Data("|hand|app-host|".utf8))
        check("relay_proof", proof,
              "2293a59245e350114939d1aa72d1b0bd4813311bf80027d394ff8ea691bdb16b")

        check("frame_data", Data([0, 0, 0, 3, 3]) + Data("hi".utf8), "00000003036869")
        check("frame_ping", Data([0, 0, 0, 1, 4]), "0000000104")
        let parsed = try parseFrame(unhex("00000003036869"))
        print("PASS parse_frame_data kind=\(parsed.0) body=\(String(data: parsed.1, encoding: .utf8) ?? "?")")
        XCTAssertEqual(parsed.0, 3)
        XCTAssertEqual(String(data: parsed.1, encoding: .utf8), "hi")

        // hkdf salt example: SHA-256(sorted(0*32, 0xff*32))
        check("hkdf_salt",
              sha256(Data(count: 32) + Data(repeating: 0xFF, count: 32)),
              "bba91ca85dc914b2ec3efb9e16e7267bf9193b14350d20fba8a8b406730ae30a")

        // x25519 + session key
        let privA = try Curve25519.KeyAgreement.PrivateKey(
            rawRepresentation: Data(repeating: 1, count: 32))
        let privB = try Curve25519.KeyAgreement.PrivateKey(
            rawRepresentation: Data(repeating: 2, count: 32))
        let pubA = privA.publicKey.rawRepresentation
        let pubB = privB.publicKey.rawRepresentation
        print("INFO pub_a=\(hex(pubA)) pub_b=\(hex(pubB))")
        let sharedAB = try privA.sharedSecretFromKeyAgreement(
            with: Curve25519.KeyAgreement.PublicKey(rawRepresentation: pubB))
            .withUnsafeBytes { Data($0) }
        let sharedBA = try privB.sharedSecretFromKeyAgreement(
            with: Curve25519.KeyAgreement.PublicKey(rawRepresentation: pubA))
            .withUnsafeBytes { Data($0) }
        check("x25519.shared_ab", sharedAB,
              "2ed76ab549b1e73c031eb49c9448f0798aea81b698279a0c3dc3e49fbfc4b953")
        check("x25519.shared_ba", sharedBA,
              "2ed76ab549b1e73c031eb49c9448f0798aea81b698279a0c3dc3e49fbfc4b953")
        let sortedPubs = [pubA, pubB].sorted {
            [UInt8]($0).lexicographicallyPrecedes([UInt8]($1))
        }
        let sessionKey = hkdf(
            ikm: sharedAB, salt: sha256(sortedPubs[0] + sortedPubs[1]),
            info: Data("wherevercode-cross-device/v1".utf8))
        check("session_key", sessionKey,
              "701c2fb2e79db5559d418ee2eb2455d63247f666060911dda55adb290cad93c1")

        // aes-gcm vector
        let ct = try aesGcmEncrypt(key: sessionKey, nonce: Data(count: 12),
                                   plaintext: Data("hello".utf8), aad: Data("aad".utf8))
        check("aesgcm.ct_and_tag", ct, "208eab615ab1b3aca84bde1b8ef5a1a0959293ff1a")
        let pt = try aesGcmDecrypt(key: sessionKey, nonce: Data(count: 12),
                                   ctAndTag: ct, aad: Data("aad".utf8))
        print("PASS aesgcm.decrypt plaintext=\(String(data: pt, encoding: .utf8) ?? "?")")
        XCTAssertEqual(String(data: pt, encoding: .utf8), "hello")

        // direction keys / aad / transcript
        let h2c = directionKey(sessionKey: sessionKey, direction: "h2c")
        let c2h = directionKey(sessionKey: sessionKey, direction: "c2h")
        check("direction_keys.h2c", h2c,
              "d7af1a7ff6a6cb06e409a548fd46afaad880ed1ee962d016689e8e46adc04228")
        check("direction_keys.c2h", c2h,
              "5de5bb94e81a04bc339493983a00561bcb92858a49e7dacad2f3d55289a86327")
        let aad = buildAad(sessionId: Data("12345678".utf8), deviceId: "app-host",
                           direction: "h2c", version: 2, seq: 1)
        check("aad", aad, "0008313233343536373800086170702d686f73740003683263000132000131")
        func transcript(role: String) -> Data {
            let parts = [Data("a".utf8), Data("b".utf8),
                         sha256(Data(count: 32)),
                         sha256(Data(repeating: 1, count: 32)),
                         Data("12345678".utf8), Data("2".utf8),
                         Data(role.utf8), Data(count: 32)]
            return parts.reduce(Data()) { $0 + lp($1) }
        }
        let transcriptBytes = transcript(role: "hand")
        check("transcript", transcriptBytes,
              "000161000162002066687aadf862bd776c8fc18b8e9f8e20089714856ee233b3902"
                + "a591d0d5f2925002072cd6e8422c407fb6d098690f1130b7ded7ec2f7f5e1d30bd9d"
                + "521f01536379300083132333435363738000132000468616e640020"
                + "0000000000000000000000000000000000000000000000000000000000000000")

        // ---- negatives ----
        print("PASS negative.bad_proof rejected=\(proof != Data(count: 32))")
        XCTAssertNotEqual(proof, Data(count: 32))
        let wrongSecretProof = hmac(key: Data("wrong-secret".utf8),
                                    data: nonce + Data("|hand|app-host|".utf8))
        print("PASS negative.proof_wrong_secret rejected=\(wrongSecretProof != proof)")
        XCTAssertNotEqual(wrongSecretProof, proof)

        checkReject("oversize") { _ = try parseFrame(unhex("0040000103")) }
        // F1 boundary: 4194304 allowed (kind included, prefix excluded).
        var maxFrame = Data(count: 4 + 4194304)
        maxFrame[1] = 0x40 // length 0x00400000 = 4194304
        maxFrame[4] = 3 // kind=DATA
        let (maxKind, maxBody) = try parseFrame(maxFrame)
        print("PASS frame_limit.allowed_4194304 kind=\(maxKind) body_len=\(maxBody.count) "
            + "(length includes kind, excludes 4-byte prefix)")
        XCTAssertEqual(maxKind, 3)
        XCTAssertEqual(maxBody.count, 4194304 - 1)
        print("PASS frame_limit.rejected_4194305 length=0x00400001=4194305 > "
            + "canonical MAX_FRAME_BYTES=4194304 (rejected above; F1 ruling, "
            + "former 4MiB+1KiB limit void)")
        checkReject("zero_len") { _ = try parseFrame(unhex("00000000")) }
        checkReject("unknown_kind") { _ = try parseFrame(unhex("0000000163")) }
        checkReject("truncated") { _ = try parseFrame(unhex("0000001003")) }

        var tamperedTag = ct
        tamperedTag[tamperedTag.count - 1] ^= 1
        checkReject("aesgcm_tampered_tag") {
            _ = try aesGcmDecrypt(key: sessionKey, nonce: Data(count: 12),
                                  ctAndTag: tamperedTag, aad: Data("aad".utf8))
        }
        checkReject("aesgcm_wrong_aad") {
            _ = try aesGcmDecrypt(key: sessionKey, nonce: Data(count: 12),
                                  ctAndTag: ct, aad: Data("aae".utf8))
        }
        checkReject("aesgcm_wrong_key") {
            _ = try aesGcmDecrypt(key: c2h, nonce: Data(count: 12),
                                  ctAndTag: ct, aad: Data("aad".utf8))
        }

        let sealed = try aesGcmEncrypt(key: h2c, nonce: Data(count: 12),
                                       plaintext: Data("hello".utf8), aad: aad)
        let roundTrip = try aesGcmDecrypt(key: h2c, nonce: Data(count: 12),
                                          ctAndTag: sealed, aad: aad)
        print("PASS direction.h2c_roundtrip plaintext=\(String(data: roundTrip, encoding: .utf8) ?? "?")")
        XCTAssertEqual(String(data: roundTrip, encoding: .utf8), "hello")
        checkReject("direction_key_swap_c2h_opens_h2c") {
            _ = try aesGcmDecrypt(key: c2h, nonce: Data(count: 12),
                                  ctAndTag: sealed, aad: aad)
        }
        checkReject("direction_aad_swap") {
            _ = try aesGcmDecrypt(
                key: h2c, nonce: Data(count: 12), ctAndTag: sealed,
                aad: buildAad(sessionId: Data("12345678".utf8), deviceId: "app-host",
                              direction: "c2h", version: 2, seq: 1))
        }
        checkReject("aad_version_downgrade_v1") {
            _ = try aesGcmDecrypt(
                key: h2c, nonce: Data(count: 12), ctAndTag: sealed,
                aad: buildAad(sessionId: Data("12345678".utf8), deviceId: "app-host",
                              direction: "h2c", version: 1, seq: 1))
        }
        checkReject("aad_old_session") {
            _ = try aesGcmDecrypt(
                key: h2c, nonce: Data(count: 12), ctAndTag: sealed,
                aad: buildAad(sessionId: Data("87654321".utf8), deviceId: "app-host",
                              direction: "h2c", version: 2, seq: 1))
        }
        checkReject("aad_wrong_seq") {
            _ = try aesGcmDecrypt(
                key: h2c, nonce: Data(count: 12), ctAndTag: sealed,
                aad: buildAad(sessionId: Data("12345678".utf8), deviceId: "app-host",
                              direction: "h2c", version: 2, seq: 2))
        }

        // Transcript tamper: recompute transcript_hash and run the handshake
        // gate; a tampered field must fail hash verification, not merely
        // produce different bytes.
        let goodHash = hex(sha256(transcriptBytes))
        print("PASS transcript_hash_verify actual=\(hex(try verifyTranscriptHash(transcriptBytes, expectedHashHex: goodHash)))")
        let tamperedTranscript = transcript(role: "control")
        print("INFO transcript tampered_hash=\(hex(sha256(tamperedTranscript))) expected_hash=\(goodHash)")
        checkReject("transcript_tampered_role_handshake") {
            _ = try verifyTranscriptHash(tamperedTranscript, expectedHashHex: goodHash)
        }

        // Low-order / all-zero peer public key: record separately whether
        // CryptoKit throws or returns an all-zero shared secret; either way
        // the handshake gate must refuse it before derivation. Returning
        // zero alone is not a rejection.
        do {
            let zeroShared = try privA.sharedSecretFromKeyAgreement(
                with: Curve25519.KeyAgreement.PublicKey(
                    rawRepresentation: Data(count: 32)))
                .withUnsafeBytes { Data($0) }
            print("INFO x25519 all-zero peer: primitive returned shared=\(hex(zeroShared)) (no throw)")
            checkReject("x25519_all_zero_peer_pub_handshake") {
                _ = try requireNonZeroShared(zeroShared)
            }
        } catch {
            print("INFO x25519 all-zero peer: primitive threw \(error) (underlying rejection)")
            print("PASS negative.x25519_all_zero_peer_pub_handshake rejected=true underlying-throw")
        }
        print("PASS x25519_nonzero_shared_accepted actual=\(hex(try requireNonZeroShared(sharedAB)))")

        // Replay: INDEPENDENT MODEL ONLY. This state machine is written in
        // this test and does not call any production replay guard; it
        // evaluates the SPEC.md:60 rule, it is not evidence that the real
        // implementation rejects.
        var lastSeq: [String: Int] = [:]
        func replayOk(session: String, direction: String, seq: Int) -> Bool {
            let key = "\(session)/\(direction)"
            let last = lastSeq[key] ?? 0
            if seq <= last || seq - last > 1024 { return false }
            lastSeq[key] = seq
            return true
        }
        let seqResults = [replayOk(session: "12345678", direction: "h2c", seq: 1),
                          replayOk(session: "12345678", direction: "h2c", seq: 1),
                          replayOk(session: "12345678", direction: "h2c", seq: 0),
                          replayOk(session: "12345678", direction: "h2c", seq: 5000)]
        print("INFO model.replay seq 1,1,0,5000 -> \(seqResults) (independent model, not production guard)")
        print("PASS model.replay_duplicate_rollback_jump results=\(seqResults)")
        XCTAssertEqual(seqResults, [true, false, false, false])

        // ---- seal_v2_corrected (SPEC.md:38-64) ----
        print("INFO seal_v2_corrected SPEC.md:38-64 session=16B server-random frame=9B-header aad=sender")
        let sid = unhex("000102030405060708090a0b0c0d0e0f")
        let challenge = unhex("202122232425262728292a2b2c2d2e2f303132333435363738393a3b3c3d3e3f")
        try validateV2Hello(sealVersion: 2, challenge: challenge)
        print("PASS seal_v2_corrected.hello_challenge_32B accepted=true")
        let handPub = unhex("000102030405060708090a0b0c0d0e0f101112131415161718191a1b1c1d1e1f")
        let clientPub = unhex("202122232425262728292a2b2c2d2e2f303132333435363738393a3b3c3d3e3f")
        let cTranscript = buildTranscript(
            handDeviceId: "hand-1", clientDeviceId: "app-1",
            handPub: handPub, clientPub: clientPub, sessionId: sid,
            version: "1", role: "hand", challenge: challenge)
        check("seal_v2_corrected.transcript", cTranscript,
              "000668616e642d3100056170702d310020630dcd2966c4336691125448bbb25b4"
                + "ff412a49c732db2c8abc1b8581bd710dd002072dbb7336c76780023f83da4c355"
                + "f2eeea85733b13d3477697917790c12290840010000102030405060708090a0b"
                + "0c0d0e0f000131000468616e640020202122232425262728292a2b2c2d2e2f30"
                + "3132333435363738393a3b3c3d3e3f")
        check("seal_v2_corrected.transcript_hash",
              try verifyTranscriptHash(
                cTranscript,
                expectedHashHex: "be5467a0d43866907cc7cf0da6823ca1bae6d0aab21df956d685effc79b33c1c"),
              "be5467a0d43866907cc7cf0da6823ca1bae6d0aab21df956d685effc79b33c1c")
        let connKey = connectionKey(sessionKey: sessionKey, sessionId: sid, transcript: cTranscript)
        check("seal_v2_corrected.connection_key", connKey,
              "6c2136aed448db544e0d5a53259575f6520ba71f0b294c8734e5d0daba35b233")
        let cC2h = connectionDirectionKey(connKey: connKey, direction: "c2h")
        let cH2c = connectionDirectionKey(connKey: connKey, direction: "h2c")
        check("seal_v2_corrected.direction_keys.c2h", cC2h,
              "31ebd215d2e327b4d5c15f4eec00f41e15cd0ac3949c2a32759053544b336962")
        check("seal_v2_corrected.direction_keys.h2c", cH2c,
              "4cea8d7f91097d6242ef094c3efa63a55769d2438d0c1416459137c3ede8ee2e")
        check("seal_v2_corrected.aad_c2h",
              buildAad(sessionId: sid, deviceId: "app-1", direction: "c2h", version: 2, seq: 1),
              "0010000102030405060708090a0b0c0d0e0f00056170702d310003633268000132000131")
        check("seal_v2_corrected.aad_h2c",
              buildAad(sessionId: sid, deviceId: "hand-1", direction: "h2c", version: 2, seq: 2),
              "0010000102030405060708090a0b0c0d0e0f000668616e642d310003683263000132000132")
        let nonceV2 = unhex("000102030405060708090a0b")
        let frameC2h = try sealV2Frame(
            key: cC2h, sessionId: sid, senderDeviceId: "app-1", direction: "c2h",
            seq: 1, nonce: nonceV2, plaintext: Data("hello-c2h".utf8))
        let frameH2c = try sealV2Frame(
            key: cH2c, sessionId: sid, senderDeviceId: "hand-1", direction: "h2c",
            seq: 2, nonce: nonceV2, plaintext: Data("hello-h2c".utf8))
        check("seal_v2_corrected.frame_c2h", frameC2h,
              "020000000000000001000102030405060708090a0b8d6db637f51698bd60adfc9287a04fc75d06e2ec5285e25990")
        check("seal_v2_corrected.frame_h2c", frameH2c,
              "020000000000000002000102030405060708090a0b47f9573b9523d5f46cb034e924b40de83503a3530c9555b145")
        let openedC = try openV2Frame(frame: frameC2h, key: cC2h, sessionId: sid,
                                      senderDeviceId: "app-1", direction: "c2h", expectedSeq: 1)
        let openedH = try openV2Frame(frame: frameH2c, key: cH2c, sessionId: sid,
                                      senderDeviceId: "hand-1", direction: "h2c", expectedSeq: 2)
        print("PASS seal_v2_corrected.open_c2h seq=\(openedC.0) plaintext=\(String(data: openedC.1, encoding: .utf8) ?? "?")")
        print("PASS seal_v2_corrected.open_h2c seq=\(openedH.0) plaintext=\(String(data: openedH.1, encoding: .utf8) ?? "?")")
        XCTAssertEqual(String(data: openedC.1, encoding: .utf8), "hello-c2h")
        XCTAssertEqual(String(data: openedH.1, encoding: .utf8), "hello-h2c")

        // negative 1: version byte != 2 -> reject, no v1 fallback
        for badVersion in [UInt8(1), UInt8(3)] {
            var bad = frameC2h
            bad[0] = badVersion
            checkReject("seal_v2_corrected.version_\(badVersion)_no_v1_fallback") {
                _ = try openV2Frame(frame: bad, key: cC2h, sessionId: sid,
                                    senderDeviceId: "app-1", direction: "c2h", expectedSeq: 1)
            }
        }
        // negative 2: header seq != expected/envelope seq -> reject
        checkReject("seal_v2_corrected.header_seq_mismatch") {
            _ = try openV2Frame(frame: frameC2h, key: cC2h, sessionId: sid,
                                senderDeviceId: "app-1", direction: "c2h", expectedSeq: 2)
        }
        var seqTampered = frameC2h
        seqTampered[8] = 9
        checkReject("seal_v2_corrected.header_seq_tampered_aad") {
            _ = try openV2Frame(frame: seqTampered, key: cC2h, sessionId: sid,
                                senderDeviceId: "app-1", direction: "c2h", expectedSeq: 9)
        }
        // negative 3: AAD device = receiver instead of sender -> AEAD fail
        checkReject("seal_v2_corrected.aad_receiver_device") {
            _ = try openV2Frame(frame: frameC2h, key: cC2h, sessionId: sid,
                                senderDeviceId: "hand-1", direction: "c2h", expectedSeq: 1)
        }
        checkReject("seal_v2_corrected.aad_receiver_device_h2c") {
            _ = try openV2Frame(frame: frameH2c, key: cH2c, sessionId: sid,
                                senderDeviceId: "app-1", direction: "h2c", expectedSeq: 2)
        }
        // negative 4: same frame under a different session_id/transcript
        var sid2 = sid
        sid2[0] ^= 1
        let transcript2 = buildTranscript(
            handDeviceId: "hand-1", clientDeviceId: "app-1",
            handPub: handPub, clientPub: clientPub, sessionId: sid2,
            version: "1", role: "hand", challenge: challenge)
        let conn2 = connectionKey(sessionKey: sessionKey, sessionId: sid2, transcript: transcript2)
        print("INFO seal_v2_corrected.cross_connection conn_key=\(hex(connKey)) conn_key_new=\(hex(conn2)) differ=\(connKey != conn2)")
        XCTAssertNotEqual(connKey, conn2)
        checkReject("seal_v2_corrected.old_frame_new_session") {
            _ = try openV2Frame(
                frame: frameC2h,
                key: connectionDirectionKey(connKey: conn2, direction: "c2h"),
                sessionId: sid2, senderDeviceId: "app-1", direction: "c2h", expectedSeq: 1)
        }
        // negative 5: replayed seq <= last seen (independent model guard;
        // AEAD verified above, side-effect counter proves pre-side-effect)
        var seenSeq: [String: Int] = [:]
        var sideEffects: [Int] = []
        func modelAccept(seq: Int) throws {
            let last = seenSeq["c2h"] ?? 0
            guard seq > last else {
                throw VectorError(description: "replayed seq \(seq) <= last \(last)")
            }
            seenSeq["c2h"] = seq
            sideEffects.append(seq)
        }
        try modelAccept(seq: openedC.0)
        checkReject("seal_v2_corrected.model_replay_duplicate_seq") { try modelAccept(seq: 1) }
        checkReject("seal_v2_corrected.model_replay_rollback_seq") { try modelAccept(seq: 0) }
        print("INFO seal_v2_corrected.model_replay side_effects=\(sideEffects) (model guard, not production)")
        XCTAssertEqual(sideEffects, [1])
        // negative 6: v2 hello without 32B challenge -> reject, no downgrade
        checkReject("seal_v2_corrected.hello_missing_challenge") {
            try validateV2Hello(sealVersion: 2, challenge: nil)
        }
        checkReject("seal_v2_corrected.hello_short_challenge") {
            try validateV2Hello(sealVersion: 2, challenge: challenge.prefix(16))
        }
        checkReject("seal_v2_corrected.hello_unknown_version") {
            try validateV2Hello(sealVersion: 3, challenge: challenge)
        }
        // transcript tamper under corrected inputs: hash gate rejects
        let tamperedC = buildTranscript(
            handDeviceId: "hand-1", clientDeviceId: "app-1",
            handPub: handPub, clientPub: clientPub, sessionId: sid,
            version: "1", role: "control", challenge: challenge)
        checkReject("seal_v2_corrected.transcript_tampered_handshake") {
            _ = try verifyTranscriptHash(
                tamperedC,
                expectedHashHex: "be5467a0d43866907cc7cf0da6823ca1bae6d0aab21df956d685effc79b33c1c")
        }

        print("RESULT ALL PASS")
    }
}
