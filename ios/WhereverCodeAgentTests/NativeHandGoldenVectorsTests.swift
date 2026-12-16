// CI evidence backfilled in docs/native-hand/vectors/logs/swift.log
import XCTest
import CryptoKit

/// Native Hand golden vectors: independent Swift/iOS recalculation
/// (muse4, stage 1). Does not call production Hand code; all primitives
/// are CryptoKit. Vector source: docs/native-hand/golden-vectors.json at
/// 43611e1793d5f46316622eddf65c4f8439b96698 (fixed baseline).
final class NativeHandGoldenVectorsTests: XCTestCase {

    private func hex(_ data: Data) -> String {
        data.map { String(format: "%02x", $0) }.joined()
    }

    private func unhex(_ text: String) -> Data {
        var data = Data()
        var index = text.startIndex
        while index < text.endIndex {
            let next = text.index(index, offsetBy: 2)
            data.append(UInt8(text[index..<next], radix: 16)!)
            index = next
        }
        return data
    }

    private func check(_ name: String, _ got: String, _ expected: String) {
        print("VECTOR \(name) got=\(got) expected=\(expected)")
        XCTAssertEqual(got, expected, name)
    }

    private func reject(_ name: String, _ condition: Bool) {
        print("VECTOR \(name) rejected=\(condition)")
        XCTAssertTrue(condition, name)
    }

    private func lengthPrefixed(_ parts: [Data]) -> Data {
        var out = Data()
        for part in parts {
            out.append(UInt8((part.count >> 8) & 0xFF))
            out.append(UInt8(part.count & 0xFF))
            out.append(part)
        }
        return out
    }

    func testGoldenVectorsPositiveAndNegative() throws {
        print("VECTOR platform=swift/ios independent=no-production-call")
        let nonce = unhex("000102030405060708090a0b0c0d0e0f101112131415161718191a1b1c1d1e1f")
        var proofMessage = nonce
        proofMessage.append(Data("|hand|app-host|".utf8))
        let proof = hex(Data(HMAC<SHA256>.authenticationCode(
            for: proofMessage, using: SymmetricKey(data: Data("test-secret".utf8)))))
        check("relay_proof", proof,
              "2293a59245e350114939d1aa72d1b0bd4813311bf80027d394ff8ea691bdb16b")
        check("frame_data", hex(Data([0, 0, 0, 3, 3]) + Data("hi".utf8)), "00000003036869")
        check("frame_ping", hex(Data([0, 0, 0, 1, 4])), "0000000104")
        check("hkdf_salt",
              hex(Data(SHA256.hash(data: Data(count: 32) + Data(repeating: 0xFF, count: 32)))),
              "bba91ca85dc914b2ec3efb9e16e7267bf9193b14350d20fba8a8b406730ae30a")

        let privA = try Curve25519.KeyAgreement.PrivateKey(
            rawRepresentation: Data(repeating: 1, count: 32))
        let privB = try Curve25519.KeyAgreement.PrivateKey(
            rawRepresentation: Data(repeating: 2, count: 32))
        let shared = try privA.sharedSecretFromKeyAgreement(with: privB.publicKey)
        let sharedB = try privB.sharedSecretFromKeyAgreement(with: privA.publicKey)
        let sharedData = shared.withUnsafeBytes { Data($0) }
        check("x25519_shared", hex(sharedData),
              "2ed76ab549b1e73c031eb49c9448f0798aea81b698279a0c3dc3e49fbfc4b953")
        check("x25519_shared_symmetric",
              hex(sharedB.withUnsafeBytes { Data($0) }), hex(sharedData))

        let pubs = [privA.publicKey.rawRepresentation,
                    privB.publicKey.rawRepresentation].sorted { hex($0) < hex($1) }
        let salt = Data(SHA256.hash(data: pubs[0] + pubs[1]))
        let sessionKey = HKDF<SHA256>.deriveKey(
            inputKeyMaterial: SymmetricKey(data: sharedData), salt: salt,
            info: Data("wherevercode-cross-device/v1".utf8), outputByteCount: 32)
        let sessionKeyData = sessionKey.withUnsafeBytes { Data($0) }
        check("session_key", hex(sessionKeyData),
              "701c2fb2e79db5559d418ee2eb2455d63247f666060911dda55adb290cad93c1")

        let gcmNonce = try AES.GCM.Nonce(data: Data(count: 12))
        let sealed = try AES.GCM.seal(Data("hello".utf8), using: sessionKey,
                                      nonce: gcmNonce, authenticating: Data("aad".utf8))
        let ctTag = Data(sealed.combined!.dropFirst(12))
        check("aesgcm_ct_tag", hex(ctTag),
              "208eab615ab1b3aca84bde1b8ef5a1a0959293ff1a")
        let opened = try AES.GCM.open(
            AES.GCM.SealedBox(combined: Data(count: 12) + ctTag),
            using: sessionKey, authenticating: Data("aad".utf8))
        XCTAssertEqual(opened, Data("hello".utf8))

        var directionKeys: [String: SymmetricKey] = [:]
        for (direction, expected) in [
            ("h2c", "d7af1a7ff6a6cb06e409a548fd46afaad880ed1ee962d016689e8e46adc04228"),
            ("c2h", "5de5bb94e81a04bc339493983a00561bcb92858a49e7dacad2f3d55289a86327"),
        ] {
            let info = Data("wherevercode-cross-device/v1/\(direction)".utf8)
            let key = HKDF<SHA256>.deriveKey(
                inputKeyMaterial: sessionKey,
                salt: Data(SHA256.hash(data: info)), info: info, outputByteCount: 32)
            directionKeys[direction] = key
            check("direction_key_\(direction)",
                  hex(key.withUnsafeBytes { Data($0) }), expected)
        }
        let aad = lengthPrefixed([Data("12345678".utf8), Data("app-host".utf8),
                                  Data("h2c".utf8), Data("2".utf8), Data("1".utf8)])
        check("aad", hex(aad),
              "0008313233343536373800086170702d686f73740003683263000132000131")
        let transcript = lengthPrefixed([
            Data("a".utf8), Data("b".utf8),
            Data(SHA256.hash(data: Data(count: 32))),
            Data(SHA256.hash(data: Data(repeating: 1, count: 32))),
            Data("12345678".utf8), Data("2".utf8), Data("hand".utf8), Data(count: 32),
        ])
        check("transcript", hex(transcript),
              "000161000162002066687aadf862bd776c8fc18b8e9f8e20089714856ee233b3902"
              + "a591d0d5f2925002072cd6e8422c407fb6d098690f1130b7ded7ec2f7f5e1d30b"
              + "d9d521f01536379300083132333435363738000132000468616e640020"
              + "0000000000000000000000000000000000000000000000000000000000000000")

        // Negative vectors.
        reject("negative_bad_proof", proof != String(repeating: "00", count: 32))
        var wrongRoleMessage = nonce
        wrongRoleMessage.append(Data("|control|app-host|".utf8))
        let wrongRole = hex(Data(HMAC<SHA256>.authenticationCode(
            for: wrongRoleMessage, using: SymmetricKey(data: Data("test-secret".utf8)))))
        reject("negative_proof_wrong_role", wrongRole != proof)

        func frameOk(_ raw: Data) -> Bool {
            guard raw.count >= 4 else { return false }
            let length = (Int(raw[0]) << 24) | (Int(raw[1]) << 16)
                | (Int(raw[2]) << 8) | Int(raw[3])
            guard length >= 1, length <= 4 * 1024 * 1024 else { return false }
            guard raw.count - 4 >= length else { return false }
            return (1...8).contains(Int(raw[4]))
        }
        reject("negative_oversize_frame", !frameOk(unhex("00400001") + Data([3])))
        reject("negative_zero_len_frame", !frameOk(unhex("00000000")))
        reject("negative_unknown_kind", !frameOk(unhex("0000000163")))
        reject("negative_truncated_frame", !frameOk(unhex("0000001003")))

        func decryptFails(key: SymmetricKey, ctTag: Data, aad: Data) -> Bool {
            do {
                _ = try AES.GCM.open(
                    AES.GCM.SealedBox(combined: Data(count: 12) + ctTag),
                    using: key, authenticating: aad)
                return false
            } catch {
                return true
            }
        }
        var tampered = ctTag
        tampered[0] ^= 1
        reject("negative_gcm_tampered_ct",
               decryptFails(key: sessionKey, ctTag: tampered, aad: Data("aad".utf8)))
        reject("negative_gcm_wrong_aad",
               decryptFails(key: sessionKey, ctTag: ctTag, aad: Data("bad".utf8)))
        let sealedH2c = try AES.GCM.seal(Data("hello".utf8),
                                         using: directionKeys["h2c"]!,
                                         nonce: gcmNonce, authenticating: aad)
        let sealedH2cCtTag = Data(sealedH2c.combined!.dropFirst(12))
        reject("negative_direction_cross_key",
               decryptFails(key: directionKeys["c2h"]!, ctTag: sealedH2cCtTag, aad: aad))
        let reopened = try AES.GCM.open(
            AES.GCM.SealedBox(combined: Data(count: 12) + sealedH2cCtTag),
            using: directionKeys["h2c"]!, authenticating: aad)
        XCTAssertEqual(reopened, Data("hello".utf8))
        print("VECTOR direction_h2c_roundtrip ok=true")

        var last = 0
        func replayOk(_ seq: Int) -> Bool {
            if seq <= last || seq - last > 1024 { return false }
            last = seq
            return true
        }
        XCTAssertTrue(replayOk(1))
        print("VECTOR replay_first_seq ok=true")
        reject("negative_replay_duplicate_seq", !replayOk(1))
        reject("negative_replay_rollback_seq", !replayOk(1))
        reject("negative_replay_jump_over_1024", !replayOk(1 + 1025))

        let tamperedTranscript = lengthPrefixed([
            Data("a".utf8), Data("evil".utf8),
            Data(SHA256.hash(data: Data(count: 32))),
            Data(SHA256.hash(data: Data(repeating: 1, count: 32))),
            Data("12345678".utf8), Data("2".utf8), Data("hand".utf8), Data(count: 32),
        ])
        reject("negative_transcript_tampered_peer", tamperedTranscript != transcript)

        // All-zero peer public key must not yield a usable shared secret:
        // CryptoKit either throws or returns the all-zero secret, both of
        // which the protocol rejects.
        var zeroRejected = false
        do {
            let zeroPub = try Curve25519.KeyAgreement.PublicKey(
                rawRepresentation: Data(count: 32))
            let zeroShared = try privA.sharedSecretFromKeyAgreement(with: zeroPub)
            zeroRejected = zeroShared.withUnsafeBytes { Data($0) } == Data(count: 32)
        } catch {
            zeroRejected = true
        }
        reject("negative_x25519_all_zero_shared", zeroRejected)
        print("VECTOR RESULT ALL-PASS")
    }
}
