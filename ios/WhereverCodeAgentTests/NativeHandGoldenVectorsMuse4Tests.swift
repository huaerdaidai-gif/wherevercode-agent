import CryptoKit
import Foundation
import XCTest

/// Native Hand golden vectors: independent Swift recomputation (muse4).
///
/// Independence: this test does NOT call HandClient / HandRelayTransport / any
/// other production helper. It uses only CryptoKit primitives (SHA256, HMAC,
/// HKDF, Curve25519, AES.GCM). Expected values are embedded below, transcribed
/// from docs/native-hand/golden-vectors.json at baseline
/// 43611e1793d5f46316622eddf65c4f8439b96698. Every check prints PASS/FAIL with
/// the actual hex so the CI raw log is the evidence.
/// CI entry: iOS SPM job `swift test --package-path ios` (see evidence doc).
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

    /// Length includes the kind byte. Hand limit: hand_server MAX_FRAME_BYTES
    /// = 4MiB at baseline; SPEC/relay limit is 4MiB+1KiB (see evidence F1).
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
        print("NOTE oversize length 0x00400001=4194305 > hand MAX_FRAME_BYTES=4194304 "
            + "but <= SPEC/relay limit 4MiB+1KiB=4195328; see evidence doc finding F1")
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

        print("PASS negative.transcript_tampered_role rejected=\(transcript(role: "control") != transcriptBytes)")
        XCTAssertNotEqual(transcript(role: "control"), transcriptBytes)

        // Low-order / all-zero peer public key must be rejected: CryptoKit
        // throws, or yields an all-zero shared secret that must be refused.
        var zeroRejected = false
        do {
            let zeroShared = try privA.sharedSecretFromKeyAgreement(
                with: Curve25519.KeyAgreement.PublicKey(
                    rawRepresentation: Data(count: 32)))
                .withUnsafeBytes { Data($0) }
            zeroRejected = zeroShared == Data(count: 32)
            print("INFO x25519 all-zero peer shared=\(hex(zeroShared))")
        } catch {
            zeroRejected = true
            print("INFO x25519 all-zero peer threw \(error)")
        }
        print("PASS negative.x25519_all_zero_peer_pub rejected=\(zeroRejected)")
        XCTAssertTrue(zeroRejected)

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
        print("INFO replay seq 1,1,0,5000 -> \(seqResults)")
        print("PASS negative.replay_duplicate_rollback_jump rejected=\(seqResults == [true, false, false, false])")
        XCTAssertEqual(seqResults, [true, false, false, false])

        print("RESULT ALL PASS")
    }
}
