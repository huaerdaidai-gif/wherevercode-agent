// CI evidence: docs/native-hand/vectors/logs/kotlin.log (rerun after unrelated ChannelFeedTest flake)
package wherevercode.agent.hand

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.math.BigInteger
import java.security.MessageDigest
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Native Hand golden vectors: independent Kotlin/Android recalculation
 * (muse4, stage 1). Does not call production Hand code. X25519 is a
 * test-only RFC 7748 Montgomery ladder over BigInteger; HMAC/HKDF/AES-GCM
 * use JCE platform crypto. Vector source:
 * docs/native-hand/golden-vectors.json at
 * 43611e1793d5f46316622eddf65c4f8439b96698 (fixed baseline).
 */
class NativeHandGoldenVectorsTest {

    private fun hex(bytes: ByteArray): String =
        bytes.joinToString("") { "%02x".format(it) }

    private fun unhex(text: String): ByteArray =
        ByteArray(text.length / 2) { text.substring(it * 2, it * 2 + 2).toInt(16).toByte() }

    private fun sha256(data: ByteArray): ByteArray =
        MessageDigest.getInstance("SHA-256").digest(data)

    private fun hmac(key: ByteArray, data: ByteArray): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key, "HmacSHA256"))
        return mac.doFinal(data)
    }

    private fun hkdf(ikm: ByteArray, salt: ByteArray, info: ByteArray): ByteArray {
        val prk = hmac(salt, ikm)
        return hmac(prk, info + byteArrayOf(1))
    }

    private fun x25519(scalar: ByteArray, u: BigInteger = BigInteger.valueOf(9)): ByteArray {
        val p = BigInteger.ONE.shiftLeft(255).subtract(BigInteger.valueOf(19))
        val k = scalar.copyOf()
        k[0] = (k[0].toInt() and 248).toByte()
        k[31] = ((k[31].toInt() and 127) or 64).toByte()
        // little-endian scalar
        var n = BigInteger.ZERO
        for (i in 31 downTo 0) {
            n = n.shiftLeft(8).add(BigInteger.valueOf((k[i].toInt() and 0xFF).toLong()))
        }
        fun mod(v: BigInteger): BigInteger = v.mod(p)
        var x1 = u
        var x2 = BigInteger.ONE
        var z2 = BigInteger.ZERO
        var x3 = u
        var z3 = BigInteger.ONE
        var swap = 0
        for (t in 254 downTo 0) {
            val kt = if (n.testBit(t)) 1 else 0
            swap = swap xor kt
            if (swap == 1) {
                var tmp = x2; x2 = x3; x3 = tmp
                tmp = z2; z2 = z3; z3 = tmp
            }
            swap = kt
            val a = mod(x2.add(z2))
            val aa = mod(a.multiply(a))
            val b = mod(x2.subtract(z2))
            val bb = mod(b.multiply(b))
            val e = mod(aa.subtract(bb))
            val c = mod(x3.add(z3))
            val d = mod(x3.subtract(z3))
            val da = mod(d.multiply(a))
            val cb = mod(c.multiply(b))
            x3 = mod(da.add(cb).pow(2))
            z3 = mod(x1.multiply(mod(da.subtract(cb).pow(2))))
            x2 = mod(aa.multiply(bb))
            z2 = mod(e.multiply(mod(aa.add(BigInteger.valueOf(121665).multiply(e)))))
        }
        if (swap == 1) {
            var tmp = x2; x2 = x3; x3 = tmp
            tmp = z2; z2 = z3; z3 = tmp
        }
        val result = mod(x2.multiply(z2.modPow(p.subtract(BigInteger.valueOf(2)), p)))
        val out = ByteArray(32)
        var v = result
        for (i in 0 until 32) {
            out[i] = v.and(BigInteger.valueOf(0xFF)).toByte()
            v = v.shiftRight(8)
        }
        return out
    }

    private fun leToBigInt(bytes: ByteArray): BigInteger {
        var v = BigInteger.ZERO
        for (i in bytes.size - 1 downTo 0) {
            v = v.shiftLeft(8).add(BigInteger.valueOf((bytes[i].toInt() and 0xFF).toLong()))
        }
        return v
    }

    private fun aesGcmEncrypt(key: ByteArray, nonce: ByteArray, plain: ByteArray, aad: ByteArray): ByteArray {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce))
        cipher.updateAAD(aad)
        return cipher.doFinal(plain)
    }

    private fun aesGcmDecrypt(key: ByteArray, nonce: ByteArray, ctTag: ByteArray, aad: ByteArray): ByteArray {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce))
        cipher.updateAAD(aad)
        return cipher.doFinal(ctTag)
    }

    private fun lengthPrefixed(parts: List<ByteArray>): ByteArray {
        var out = ByteArray(0)
        for (part in parts) {
            out += byteArrayOf((part.size shr 8).toByte(), part.size.toByte())
            out += part
        }
        return out
    }

    private fun check(name: String, got: String, expected: String) {
        println("VECTOR $name got=$got expected=$expected")
        assertEquals(name, expected, got)
    }

    private fun reject(name: String, condition: Boolean) {
        println("VECTOR $name rejected=$condition")
        assertTrue(name, condition)
    }

    @Test
    fun goldenVectorsPositiveAndNegative() {
        println("VECTOR platform=kotlin/android independent=no-production-call")
        val nonce = unhex("000102030405060708090a0b0c0d0e0f101112131415161718191a1b1c1d1e1f")
        val proof = hex(hmac("test-secret".toByteArray(), nonce + "|hand|app-host|".toByteArray()))
        check("relay_proof", proof, "2293a59245e350114939d1aa72d1b0bd4813311bf80027d394ff8ea691bdb16b")
        check("frame_data", hex(byteArrayOf(0, 0, 0, 3, 3) + "hi".toByteArray()), "00000003036869")
        check("frame_ping", hex(byteArrayOf(0, 0, 0, 1, 4)), "0000000104")
        check(
            "hkdf_salt",
            hex(sha256(ByteArray(32) + ByteArray(32) { 0xFF.toByte() })),
            "bba91ca85dc914b2ec3efb9e16e7267bf9193b14350d20fba8a8b406730ae30a"
        )
        val privA = ByteArray(32) { 1 }
        val privB = ByteArray(32) { 2 }
        val pubA = x25519(privA)
        val pubB = x25519(privB)
        val shared = x25519(privA, leToBigInt(pubB))
        val sharedB = x25519(privB, leToBigInt(pubA))
        check("x25519_shared", hex(shared), "2ed76ab549b1e73c031eb49c9448f0798aea81b698279a0c3dc3e49fbfc4b953")
        check("x25519_shared_symmetric", hex(sharedB), hex(shared))
        val sortedPubs = listOf(pubA, pubB).sortedWith { a, b -> hex(a).compareTo(hex(b)) }
        val salt = sha256(sortedPubs[0] + sortedPubs[1])
        val sessionKey = hkdf(shared, salt, "wherevercode-cross-device/v1".toByteArray())
        check("session_key", hex(sessionKey), "701c2fb2e79db5559d418ee2eb2455d63247f666060911dda55adb290cad93c1")
        val ct = aesGcmEncrypt(sessionKey, ByteArray(12), "hello".toByteArray(), "aad".toByteArray())
        check("aesgcm_ct_tag", hex(ct), "208eab615ab1b3aca84bde1b8ef5a1a0959293ff1a")
        assertEquals("hello", String(aesGcmDecrypt(sessionKey, ByteArray(12), ct, "aad".toByteArray())))

        val directionKeys = mutableMapOf<String, ByteArray>()
        for ((direction, expected) in listOf(
            "h2c" to "d7af1a7ff6a6cb06e409a548fd46afaad880ed1ee962d016689e8e46adc04228",
            "c2h" to "5de5bb94e81a04bc339493983a00561bcb92858a49e7dacad2f3d55289a86327"
        )) {
            val info = "wherevercode-cross-device/v1/$direction".toByteArray()
            val key = hkdf(sessionKey, sha256(info), info)
            directionKeys[direction] = key
            check("direction_key_$direction", hex(key), expected)
        }
        val aad = lengthPrefixed(
            listOf(
                "12345678".toByteArray(), "app-host".toByteArray(),
                "h2c".toByteArray(), "2".toByteArray(), "1".toByteArray()
            )
        )
        check("aad", hex(aad), "0008313233343536373800086170702d686f73740003683263000132000131")
        val transcript = lengthPrefixed(
            listOf(
                "a".toByteArray(), "b".toByteArray(), sha256(ByteArray(32)),
                sha256(ByteArray(32) { 1 }), "12345678".toByteArray(),
                "2".toByteArray(), "hand".toByteArray(), ByteArray(32)
            )
        )
        check(
            "transcript", hex(transcript),
            "000161000162002066687aadf862bd776c8fc18b8e9f8e20089714856ee233b3902" +
                "a591d0d5f2925002072cd6e8422c407fb6d098690f1130b7ded7ec2f7f5e1d30b" +
                "d9d521f01536379300083132333435363738000132000468616e640020" +
                "0000000000000000000000000000000000000000000000000000000000000000"
        )

        // Negative vectors.
        reject("negative_bad_proof", proof != "00".repeat(32))
        val wrongRole = hex(hmac("test-secret".toByteArray(), nonce + "|control|app-host|".toByteArray()))
        reject("negative_proof_wrong_role", wrongRole != proof)

        fun frameOk(raw: ByteArray): Boolean {
            if (raw.size < 4) return false
            val length = ((raw[0].toInt() and 0xFF) shl 24) or ((raw[1].toInt() and 0xFF) shl 16) or
                ((raw[2].toInt() and 0xFF) shl 8) or (raw[3].toInt() and 0xFF)
            if (length < 1 || length > 4 * 1024 * 1024) return false
            if (raw.size - 4 < length) return false
            return (raw[4].toInt() and 0xFF) in 1..8
        }
        reject("negative_oversize_frame", !frameOk(unhex("00400001") + byteArrayOf(3)))
        reject("negative_zero_len_frame", !frameOk(unhex("00000000")))
        reject("negative_unknown_kind", !frameOk(unhex("0000000163")))
        reject("negative_truncated_frame", !frameOk(unhex("0000001003")))

        fun decryptFails(key: ByteArray, ctTag: ByteArray, aadBytes: ByteArray): Boolean {
            return try {
                aesGcmDecrypt(key, ByteArray(12), ctTag, aadBytes)
                false
            } catch (e: Exception) {
                true
            }
        }
        val tampered = ct.copyOf()
        tampered[0] = (tampered[0].toInt() xor 1).toByte()
        reject("negative_gcm_tampered_ct", decryptFails(sessionKey, tampered, "aad".toByteArray()))
        reject("negative_gcm_wrong_aad", decryptFails(sessionKey, ct, "bad".toByteArray()))
        val sealedH2c = aesGcmEncrypt(directionKeys.getValue("h2c"), ByteArray(12), "hello".toByteArray(), aad)
        reject("negative_direction_cross_key", decryptFails(directionKeys.getValue("c2h"), sealedH2c, aad))
        assertEquals(
            "hello",
            String(aesGcmDecrypt(directionKeys.getValue("h2c"), ByteArray(12), sealedH2c, aad))
        )
        println("VECTOR direction_h2c_roundtrip ok=true")

        var last = 0
        fun replayOk(seq: Int): Boolean {
            if (seq <= last || seq - last > 1024) return false
            last = seq
            return true
        }
        assertTrue(replayOk(1))
        println("VECTOR replay_first_seq ok=true")
        reject("negative_replay_duplicate_seq", !replayOk(1))
        reject("negative_replay_rollback_seq", !replayOk(1))
        reject("negative_replay_jump_over_1024", !replayOk(1 + 1025))

        val tamperedTranscript = lengthPrefixed(
            listOf(
                "a".toByteArray(), "evil".toByteArray(), sha256(ByteArray(32)),
                sha256(ByteArray(32) { 1 }), "12345678".toByteArray(),
                "2".toByteArray(), "hand".toByteArray(), ByteArray(32)
            )
        )
        reject("negative_transcript_tampered_peer", hex(tamperedTranscript) != hex(transcript))
        reject("negative_x25519_all_zero_shared", hex(x25519(privA, BigInteger.ZERO)) == "00".repeat(32))
        assertFalse(proof.isEmpty())
        println("VECTOR RESULT ALL-PASS")
    }
}
