package wherevercode.agent.core.hand

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.math.BigInteger
import java.security.MessageDigest
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Native Hand golden vectors: independent Kotlin recomputation (muse4).
 *
 * Independence: this test does NOT call DeviceKeys / RelayClient / any other
 * production helper. It uses only JCA primitives (MessageDigest, Mac, Cipher)
 * plus an RFC 7748 X25519 ladder written in this file. Expected values are
 * embedded below, transcribed from docs/native-hand/golden-vectors.json at
 * baseline 43611e1793d5f46316622eddf65c4f8439b96698. Every check prints
 * PASS/FAIL with the actual hex so the CI raw log is the evidence.
 */
class NativeHandGoldenVectorsMuse4Test {

    private fun ByteArray.hex(): String = joinToString("") { "%02x".format(it) }

    private fun unhex(s: String): ByteArray =
        ByteArray(s.length / 2) { s.substring(it * 2, it * 2 + 2).toInt(16).toByte() }

    private fun check(name: String, actual: ByteArray, expectedHex: String) {
        val actualHex = actual.hex()
        println("${if (actualHex == expectedHex) "PASS" else "FAIL"} $name actual=$actualHex expected=$expectedHex")
        assertEquals(name, expectedHex, actualHex)
    }

    private fun checkReject(name: String, block: () -> Unit) {
        try {
            block()
            println("FAIL negative.$name rejected=false")
            fail("negative.$name was accepted")
        } catch (e: Exception) {
            println("PASS negative.$name rejected=true ${e.javaClass.simpleName}: ${e.message}")
        }
    }

    private fun sha256(data: ByteArray): ByteArray =
        MessageDigest.getInstance("SHA-256").digest(data)

    private fun hmac(key: ByteArray, data: ByteArray): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key, "HmacSHA256"))
        return mac.doFinal(data)
    }

    private fun hkdf(ikm: ByteArray, salt: ByteArray, info: ByteArray): ByteArray {
        val prk = hmac(salt, ikm)
        var out = ByteArray(0)
        var previous = ByteArray(0)
        var counter = 1
        while (out.size < 32) {
            previous = hmac(prk, previous + info + byteArrayOf(counter.toByte()))
            out += previous
            counter++
        }
        return out.copyOfRange(0, 32)
    }

    // RFC 7748 X25519 ladder, written for this test only.
    private fun x25519(privateKey: ByteArray, uCoordinate: ByteArray): ByteArray {
        val p = BigInteger.ONE.shiftLeft(255).subtract(BigInteger.valueOf(19))
        val a24 = BigInteger.valueOf(121665)
        val clamped = privateKey.copyOf()
        clamped[0] = (clamped[0].toInt() and 248).toByte()
        clamped[31] = (clamped[31].toInt() and 127).toByte()
        clamped[31] = (clamped[31].toInt() or 64).toByte()
        val n = BigInteger(1, clamped.reversedArray())
        val x1 = BigInteger(1, uCoordinate.reversedArray()).mod(p)
        var x2 = BigInteger.ONE
        var z2 = BigInteger.ZERO
        var x3 = x1
        var z3 = BigInteger.ONE
        var swap = 0
        fun mod(v: BigInteger): BigInteger = v.mod(p)
        for (t in 254 downTo 0) {
            val kt = if (n.testBit(t)) 1 else 0
            swap = swap xor kt
            if (swap == 1) {
                val tx = x2; x2 = x3; x3 = tx
                val tz = z2; z2 = z3; z3 = tz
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
            x3 = mod(da.add(cb).multiply(da.add(cb)))
            z3 = mod(x1.multiply(mod(da.subtract(cb).multiply(da.subtract(cb)))))
            x2 = mod(aa.multiply(bb))
            z2 = mod(e.multiply(mod(aa.add(mod(a24.multiply(e))))))
        }
        if (swap == 1) {
            val tx = x2; x2 = x3; x3 = tx
            val tz = z2; z2 = z3; z3 = tz
        }
        val result = mod(x2.multiply(z2.modPow(p.subtract(BigInteger.valueOf(2)), p)))
        val bytes = result.toByteArray()
        val out = ByteArray(32)
        for (i in bytes.indices) {
            val src = bytes[bytes.size - 1 - i]
            if (i < 32) out[i] = src
        }
        return out
    }

    private fun lp(part: ByteArray): ByteArray =
        byteArrayOf((part.size shr 8).toByte(), part.size.toByte()) + part

    private fun buildAad(
        sessionId: ByteArray, deviceId: String, direction: String,
        version: Int, seq: Long
    ): ByteArray {
        val parts = listOf(
            sessionId, deviceId.toByteArray(Charsets.UTF_8),
            direction.toByteArray(Charsets.UTF_8),
            version.toString().toByteArray(Charsets.UTF_8),
            seq.toString().toByteArray(Charsets.UTF_8)
        )
        var out = ByteArray(0)
        for (part in parts) out += lp(part)
        return out
    }

    private fun directionKey(sessionKey: ByteArray, direction: String): ByteArray {
        val info = ("wherevercode-cross-device/v1/$direction").toByteArray(Charsets.UTF_8)
        return hkdf(sessionKey, sha256(info), info)
    }

    private fun aesGcmEncrypt(
        key: ByteArray, nonce: ByteArray, plaintext: ByteArray, aad: ByteArray
    ): ByteArray {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce))
        cipher.updateAAD(aad)
        return cipher.doFinal(plaintext)
    }

    private fun aesGcmDecrypt(
        key: ByteArray, nonce: ByteArray, ctAndTag: ByteArray, aad: ByteArray
    ): ByteArray {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce))
        cipher.updateAAD(aad)
        return cipher.doFinal(ctAndTag)
    }

    // Length includes the kind byte. Hand limit: hand_server MAX_FRAME_BYTES
    // = 4MiB at baseline; SPEC/relay limit is 4MiB+1KiB (see evidence F1).
    private fun parseFrame(data: ByteArray): Pair<Int, ByteArray> {
        require(data.size >= 4) { "truncated header" }
        val length = ((data[0].toInt() and 0xFF) shl 24) or
            ((data[1].toInt() and 0xFF) shl 16) or
            ((data[2].toInt() and 0xFF) shl 8) or (data[3].toInt() and 0xFF)
        require(length in 1..(4 * 1024 * 1024)) { "bad length $length" }
        require(data.size >= 4 + length) { "truncated frame" }
        val kind = data[4].toInt() and 0xFF
        require(kind in 1..8) { "unknown kind $kind" }
        return kind to data.copyOfRange(5, 4 + length)
    }

    @Test
    fun `native hand golden vectors independent recomputation`() {
        println("kotlin vectors muse4 baseline=43611e1793d5f46316622eddf65c4f8439b96698")

        // relay proof: HMAC-SHA256(secret, nonce | "|" role "|" device "|" target)
        val nonce = ByteArray(32) { it.toByte() }
        val proof = hmac(
            "test-secret".toByteArray(Charsets.UTF_8),
            nonce + "|hand|app-host|".toByteArray(Charsets.UTF_8)
        )
        check(
            "relay_proof", proof,
            "2293a59245e350114939d1aa72d1b0bd4813311bf80027d394ff8ea691bdb16b"
        )

        check(
            "frame_data",
            byteArrayOf(0, 0, 0, 3, 3) + "hi".toByteArray(Charsets.UTF_8),
            "00000003036869"
        )
        check("frame_ping", byteArrayOf(0, 0, 0, 1, 4), "0000000104")
        val parsed = parseFrame(unhex("00000003036869"))
        println("PASS parse_frame_data kind=${parsed.first} body=${String(parsed.second, Charsets.UTF_8)}")
        assertEquals(3, parsed.first)
        assertEquals("hi", String(parsed.second, Charsets.UTF_8))

        // hkdf salt example: SHA-256(sorted(0*32, 0xff*32))
        check(
            "hkdf_salt", sha256(ByteArray(32) + ByteArray(32) { 0xFF.toByte() }),
            "bba91ca85dc914b2ec3efb9e16e7267bf9193b14350d20fba8a8b406730ae30a"
        )

        // x25519 + session key
        val privA = ByteArray(32) { 1 }
        val privB = ByteArray(32) { 2 }
        val basePoint = ByteArray(32).also { it[0] = 9 }
        val pubA = x25519(privA, basePoint)
        val pubB = x25519(privB, basePoint)
        println("INFO pub_a=${pubA.hex()} pub_b=${pubB.hex()}")
        val sharedAb = x25519(privA, pubB)
        val sharedBa = x25519(privB, pubA)
        check(
            "x25519.shared_ab", sharedAb,
            "2ed76ab549b1e73c031eb49c9448f0798aea81b698279a0c3dc3e49fbfc4b953"
        )
        check(
            "x25519.shared_ba", sharedBa,
            "2ed76ab549b1e73c031eb49c9448f0798aea81b698279a0c3dc3e49fbfc4b953"
        )
        val sortedPubs = listOf(pubA, pubB).sortedWith { a, b ->
            var cmp = 0
            for (i in a.indices) {
                cmp = (a[i].toInt() and 0xFF) - (b[i].toInt() and 0xFF)
                if (cmp != 0) break
            }
            cmp
        }
        val sessionKey = hkdf(
            sharedAb, sha256(sortedPubs[0] + sortedPubs[1]),
            "wherevercode-cross-device/v1".toByteArray(Charsets.UTF_8)
        )
        check(
            "session_key", sessionKey,
            "701c2fb2e79db5559d418ee2eb2455d63247f666060911dda55adb290cad93c1"
        )

        // aes-gcm vector
        val ct = aesGcmEncrypt(
            sessionKey, ByteArray(12),
            "hello".toByteArray(Charsets.UTF_8), "aad".toByteArray(Charsets.UTF_8)
        )
        check(
            "aesgcm.ct_and_tag", ct,
            "208eab615ab1b3aca84bde1b8ef5a1a0959293ff1a"
        )
        val pt = aesGcmDecrypt(sessionKey, ByteArray(12), ct, "aad".toByteArray(Charsets.UTF_8))
        println("PASS aesgcm.decrypt plaintext=${String(pt, Charsets.UTF_8)}")
        assertEquals("hello", String(pt, Charsets.UTF_8))

        // direction keys / aad / transcript
        val h2c = directionKey(sessionKey, "h2c")
        val c2h = directionKey(sessionKey, "c2h")
        check(
            "direction_keys.h2c", h2c,
            "d7af1a7ff6a6cb06e409a548fd46afaad880ed1ee962d016689e8e46adc04228"
        )
        check(
            "direction_keys.c2h", c2h,
            "5de5bb94e81a04bc339493983a00561bcb92858a49e7dacad2f3d55289a86327"
        )
        val aad = buildAad("12345678".toByteArray(Charsets.UTF_8), "app-host", "h2c", 2, 1)
        check(
            "aad", aad,
            "0008313233343536373800086170702d686f73740003683263000132000131"
        )
        val transcriptParts = listOf(
            "a".toByteArray(Charsets.UTF_8), "b".toByteArray(Charsets.UTF_8),
            sha256(ByteArray(32)), sha256(ByteArray(32) { 1 }),
            "12345678".toByteArray(Charsets.UTF_8),
            "2".toByteArray(Charsets.UTF_8), "hand".toByteArray(Charsets.UTF_8),
            ByteArray(32)
        )
        var transcript = ByteArray(0)
        for (part in transcriptParts) transcript += lp(part)
        check(
            "transcript", transcript,
            "000161000162002066687aadf862bd776c8fc18b8e9f8e20089714856ee233b3902" +
                "a591d0d5f2925002072cd6e8422c407fb6d098690f1130b7ded7ec2f7f5e1d30bd9d" +
                "521f01536379300083132333435363738000132000468616e640020" +
                "0000000000000000000000000000000000000000000000000000000000000000"
        )

        // ---- negatives ----
        val badProof = ByteArray(32)
        println("PASS negative.bad_proof rejected=${!MessageDigest.isEqual(proof, badProof)}")
        assertTrue(!MessageDigest.isEqual(proof, badProof))
        val wrongSecretProof = hmac(
            "wrong-secret".toByteArray(Charsets.UTF_8),
            nonce + "|hand|app-host|".toByteArray(Charsets.UTF_8)
        )
        println("PASS negative.proof_wrong_secret rejected=${!MessageDigest.isEqual(proof, wrongSecretProof)}")
        assertTrue(!MessageDigest.isEqual(proof, wrongSecretProof))

        checkReject("oversize") { parseFrame(unhex("0040000103")) }
        println(
            "NOTE oversize length 0x00400001=4194305 > hand MAX_FRAME_BYTES=4194304 " +
                "but <= SPEC/relay limit 4MiB+1KiB=4195328; see evidence doc finding F1"
        )
        checkReject("zero_len") { parseFrame(unhex("00000000")) }
        checkReject("unknown_kind") { parseFrame(unhex("0000000163")) }
        checkReject("truncated") { parseFrame(unhex("0000001003")) }

        val tamperedTag = ct.copyOf()
        tamperedTag[tamperedTag.size - 1] =
            (tamperedTag[tamperedTag.size - 1].toInt() xor 1).toByte()
        checkReject("aesgcm_tampered_tag") {
            aesGcmDecrypt(sessionKey, ByteArray(12), tamperedTag, "aad".toByteArray(Charsets.UTF_8))
        }
        checkReject("aesgcm_wrong_aad") {
            aesGcmDecrypt(sessionKey, ByteArray(12), ct, "aae".toByteArray(Charsets.UTF_8))
        }
        checkReject("aesgcm_wrong_key") {
            aesGcmDecrypt(c2h, ByteArray(12), ct, "aad".toByteArray(Charsets.UTF_8))
        }

        val sealed = aesGcmEncrypt(h2c, ByteArray(12), "hello".toByteArray(Charsets.UTF_8), aad)
        val roundTrip = aesGcmDecrypt(h2c, ByteArray(12), sealed, aad)
        println("PASS direction.h2c_roundtrip plaintext=${String(roundTrip, Charsets.UTF_8)}")
        assertEquals("hello", String(roundTrip, Charsets.UTF_8))
        checkReject("direction_key_swap_c2h_opens_h2c") {
            aesGcmDecrypt(c2h, ByteArray(12), sealed, aad)
        }
        checkReject("direction_aad_swap") {
            aesGcmDecrypt(
                h2c, ByteArray(12), sealed,
                buildAad("12345678".toByteArray(Charsets.UTF_8), "app-host", "c2h", 2, 1)
            )
        }
        checkReject("aad_version_downgrade_v1") {
            aesGcmDecrypt(
                h2c, ByteArray(12), sealed,
                buildAad("12345678".toByteArray(Charsets.UTF_8), "app-host", "h2c", 1, 1)
            )
        }
        checkReject("aad_old_session") {
            aesGcmDecrypt(
                h2c, ByteArray(12), sealed,
                buildAad("87654321".toByteArray(Charsets.UTF_8), "app-host", "h2c", 2, 1)
            )
        }
        checkReject("aad_wrong_seq") {
            aesGcmDecrypt(
                h2c, ByteArray(12), sealed,
                buildAad("12345678".toByteArray(Charsets.UTF_8), "app-host", "h2c", 2, 2)
            )
        }

        val tamperedTranscriptParts = listOf(
            "a".toByteArray(Charsets.UTF_8), "b".toByteArray(Charsets.UTF_8),
            sha256(ByteArray(32)), sha256(ByteArray(32) { 1 }),
            "12345678".toByteArray(Charsets.UTF_8),
            "2".toByteArray(Charsets.UTF_8), "control".toByteArray(Charsets.UTF_8),
            ByteArray(32)
        )
        var tamperedTranscript = ByteArray(0)
        for (part in tamperedTranscriptParts) tamperedTranscript += lp(part)
        println(
            "PASS negative.transcript_tampered_role rejected=" +
                "${tamperedTranscript.hex() != transcript.hex()}"
        )
        assertTrue(tamperedTranscript.hex() != transcript.hex())

        val zeroShared = x25519(privA, ByteArray(32))
        println("PASS negative.x25519_all_zero_peer_pub rejected=${zeroShared.all { it == 0.toByte() }} shared=${zeroShared.hex()}")
        assertTrue(zeroShared.all { it == 0.toByte() })

        val lastSeq = mutableMapOf<String, Long>()
        fun replayOk(session: String, direction: String, seq: Long): Boolean {
            val key = "$session/$direction"
            val last = lastSeq[key] ?: 0L
            if (seq <= last || seq - last > 1024) return false
            lastSeq[key] = seq
            return true
        }
        val seqResults = listOf(
            replayOk("12345678", "h2c", 1), replayOk("12345678", "h2c", 1),
            replayOk("12345678", "h2c", 0), replayOk("12345678", "h2c", 5000)
        )
        println("INFO replay seq 1,1,0,5000 -> $seqResults")
        println("PASS negative.replay_duplicate_rollback_jump rejected=${seqResults == listOf(true, false, false, false)}")
        assertEquals(listOf(true, false, false, false), seqResults)

        println("RESULT ALL PASS")
    }
}
