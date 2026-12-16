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
 * baseline 43611e1793d5f46316622eddf65c4f8439b96698, plus the
 * seal_v2_corrected group from the corrected final (SPEC.md:38-64, feat
 * head ded863119d0ec0f6b13e07a1b149269cee3f52f7). Every check prints
 * PASS/FAIL with the actual hex so the CI raw log is the evidence.
 * Round 2: seal_v2_corrected + handshake negative semantics.
 * Round 3: shared golden-vectors.json on this branch now carries
 * seal_v2_corrected + frame_limit; embedded values below must match it
 * item for item (Python script cross-checks the file directly).
 * F1 ruling: canonical max frame length 4MiB=4194304 (includes kind,
 * excludes 4-byte prefix); 4194304 allowed, 4194305 rejected.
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
            x2 = x3
            z2 = z3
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

    // Length includes the kind byte, excludes the 4-byte prefix.
    // F1 ruling: canonical max = 4MiB = 4194304; former 4MiB+1KiB void.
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

    // Handshake gate (SPEC.md:52): all-zero X25519 shared secret is refused
    // before any key derivation, even if the primitive returned it.
    private fun requireNonZeroShared(shared: ByteArray): ByteArray {
        require(!shared.all { it == 0.toByte() }) {
            "all-zero X25519 shared secret: handshake rejected"
        }
        return shared
    }

    // Handshake gate (SPEC.md:45,49): recomputed transcript_hash must match.
    private fun verifyTranscriptHash(transcript: ByteArray, expectedHashHex: String): ByteArray {
        val actual = sha256(transcript)
        require(actual.hex() == expectedHashHex) {
            "transcript_hash mismatch actual=${actual.hex()}"
        }
        return actual
    }

    private fun buildTranscript(
        handDeviceId: String, clientDeviceId: String,
        handPub: ByteArray, clientPub: ByteArray, sessionId: ByteArray,
        version: String, role: String, challenge: ByteArray
    ): ByteArray {
        val parts = listOf(
            handDeviceId.toByteArray(Charsets.UTF_8),
            clientDeviceId.toByteArray(Charsets.UTF_8),
            sha256(handPub), sha256(clientPub), sessionId,
            version.toByteArray(Charsets.UTF_8),
            role.toByteArray(Charsets.UTF_8), challenge
        )
        var out = ByteArray(0)
        for (part in parts) out += lp(part)
        return out
    }

    // SPEC.md:53: salt=SHA256(session_id|transcript), cross-connection isolation.
    private fun connectionKey(
        sessionKey: ByteArray, sessionId: ByteArray, transcript: ByteArray
    ): ByteArray = hkdf(
        sessionKey, sha256(sessionId + transcript),
        "wherevercode-hand-connection/v2".toByteArray(Charsets.UTF_8)
    )

    // SPEC.md:54: ikm=connection_key, salt=SHA256(info).
    private fun connectionDirectionKey(connKey: ByteArray, direction: String): ByteArray {
        val info = "wherevercode-hand-connection/v2/$direction".toByteArray(Charsets.UTF_8)
        return hkdf(connKey, sha256(info), info)
    }

    // SPEC.md:57-58: 9B header [version=2:1B][seq:8B BE] + nonce + ct+tag;
    // AAD binds session|sender|direction|"2"|seq (sender, never receiver).
    private fun sealV2Frame(
        key: ByteArray, sessionId: ByteArray, senderDeviceId: String,
        direction: String, seq: Long, nonce: ByteArray, plaintext: ByteArray
    ): ByteArray {
        val header = byteArrayOf(2) + ByteArray(8) { ((seq shr (56 - it * 8)) and 0xFF).toByte() }
        val aad = buildAad(sessionId, senderDeviceId, direction, 2, seq)
        return header + nonce + aesGcmEncrypt(key, nonce, plaintext, aad)
    }

    // version!=2 rejected outright, no v1 fallback (SPEC.md:46,57);
    // header seq must match expected/envelope seq; AAD uses sender device_id.
    private fun openV2Frame(
        frame: ByteArray, key: ByteArray, sessionId: ByteArray,
        senderDeviceId: String, direction: String, expectedSeq: Long
    ): Pair<Long, ByteArray> {
        require(frame.size >= 9 + 12 + 16) { "truncated v2 frame" }
        require(frame[0].toInt() == 2) {
            "unsupported seal version ${frame[0]}: rejected, no v1 fallback"
        }
        var seq = 0L
        for (i in 1..8) seq = (seq shl 8) or (frame[i].toLong() and 0xFF)
        require(seq == expectedSeq) { "header seq $seq != expected seq $expectedSeq" }
        val nonce = frame.copyOfRange(9, 21)
        val blob = frame.copyOfRange(21, frame.size)
        val aad = buildAad(sessionId, senderDeviceId, direction, 2, seq)
        return seq to aesGcmDecrypt(key, nonce, blob, aad)
    }

    // SPEC.md:43-46: v2 hello must carry a 32B challenge; missing/short
    // challenge or unknown version rejects, never a silent v1 downgrade.
    private fun validateV2Hello(sealVersion: Int, challenge: ByteArray?) {
        require(sealVersion == 2) { "seal_version $sealVersion != 2: rejected, no v1 downgrade" }
        require(challenge != null && challenge.size == 32) {
            "v2 hello without 32B challenge: rejected, no v1 downgrade"
        }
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
        // F1 boundary: 4194304 allowed (kind included, prefix excluded).
        val maxFrame = ByteArray(4 + 4194304)
        maxFrame[1] = 0x40 // length 0x00400000 = 4194304
        maxFrame[4] = 3 // kind=DATA
        val (maxKind, maxBody) = parseFrame(maxFrame)
        println(
            "PASS frame_limit.allowed_4194304 kind=$maxKind body_len=${maxBody.size} " +
                "(length includes kind, excludes 4-byte prefix)"
        )
        assertEquals(3, maxKind)
        assertEquals(4194304 - 1, maxBody.size)
        println(
            "PASS frame_limit.rejected_4194305 length=0x00400001=4194305 > " +
                "canonical MAX_FRAME_BYTES=4194304 (rejected above; F1 ruling, " +
                "former 4MiB+1KiB limit void)"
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

        // Transcript tamper: recompute transcript_hash and run the handshake
        // gate; a tampered field must fail hash verification, not merely
        // produce different bytes.
        val goodHash = sha256(transcript).hex()
        println("PASS transcript_hash_verify actual=${verifyTranscriptHash(transcript, goodHash).hex()}")
        val tamperedTranscript = buildTranscript(
            "a", "b", ByteArray(32), ByteArray(32) { 1 },
            "12345678".toByteArray(Charsets.UTF_8), "2", "control", ByteArray(32)
        )
        println("INFO transcript tampered_hash=${sha256(tamperedTranscript).hex()} expected_hash=$goodHash")
        checkReject("transcript_tampered_role_handshake") {
            verifyTranscriptHash(tamperedTranscript, goodHash)
        }

        // All-zero peer pub: the ladder returns an all-zero shared secret
        // WITHOUT throwing; the handshake gate must refuse it before
        // derivation (returning zero alone is not a rejection).
        val zeroShared = x25519(privA, ByteArray(32))
        println("INFO x25519 all-zero peer: primitive returned shared=${zeroShared.hex()} (no throw)")
        checkReject("x25519_all_zero_peer_pub_handshake") { requireNonZeroShared(zeroShared) }
        println("PASS x25519_nonzero_shared_accepted actual=${requireNonZeroShared(sharedAb).hex()}")

        // Replay: INDEPENDENT MODEL ONLY. This state machine is written in
        // this test and does not call any production replay guard; it
        // evaluates the SPEC.md:60 rule, it is not evidence that the real
        // implementation rejects.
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
        println("INFO model.replay seq 1,1,0,5000 -> $seqResults (independent model, not production guard)")
        println("PASS model.replay_duplicate_rollback_jump results=$seqResults")
        assertEquals(listOf(true, false, false, false), seqResults)

        // ---- seal_v2_corrected (SPEC.md:38-64) ----
        println("INFO seal_v2_corrected SPEC.md:38-64 session=16B server-random frame=9B-header aad=sender")
        val sid = unhex("000102030405060708090a0b0c0d0e0f")
        val challenge = unhex("202122232425262728292a2b2c2d2e2f303132333435363738393a3b3c3d3e3f")
        validateV2Hello(2, challenge)
        println("PASS seal_v2_corrected.hello_challenge_32B accepted=true")
        val cTranscript = buildTranscript(
            "hand-1", "app-1",
            unhex("000102030405060708090a0b0c0d0e0f101112131415161718191a1b1c1d1e1f"),
            unhex("202122232425262728292a2b2c2d2e2f303132333435363738393a3b3c3d3e3f"),
            sid, "1", "hand", challenge
        )
        check(
            "seal_v2_corrected.transcript", cTranscript,
            "000668616e642d3100056170702d310020630dcd2966c4336691125448bbb25b4" +
                "ff412a49c732db2c8abc1b8581bd710dd002072dbb7336c76780023f83da4c355" +
                "f2eeea85733b13d3477697917790c12290840010000102030405060708090a0b" +
                "0c0d0e0f000131000468616e640020202122232425262728292a2b2c2d2e2f30" +
                "3132333435363738393a3b3c3d3e3f"
        )
        check(
            "seal_v2_corrected.transcript_hash",
            verifyTranscriptHash(
                cTranscript,
                "be5467a0d43866907cc7cf0da6823ca1bae6d0aab21df956d685effc79b33c1c"
            ),
            "be5467a0d43866907cc7cf0da6823ca1bae6d0aab21df956d685effc79b33c1c"
        )
        val connKey = connectionKey(sessionKey, sid, cTranscript)
        check(
            "seal_v2_corrected.connection_key", connKey,
            "6c2136aed448db544e0d5a53259575f6520ba71f0b294c8734e5d0daba35b233"
        )
        val cC2h = connectionDirectionKey(connKey, "c2h")
        val cH2c = connectionDirectionKey(connKey, "h2c")
        check(
            "seal_v2_corrected.direction_keys.c2h", cC2h,
            "31ebd215d2e327b4d5c15f4eec00f41e15cd0ac3949c2a32759053544b336962"
        )
        check(
            "seal_v2_corrected.direction_keys.h2c", cH2c,
            "4cea8d7f91097d6242ef094c3efa63a55769d2438d0c1416459137c3ede8ee2e"
        )
        check(
            "seal_v2_corrected.aad_c2h", buildAad(sid, "app-1", "c2h", 2, 1),
            "0010000102030405060708090a0b0c0d0e0f00056170702d310003633268000132000131"
        )
        check(
            "seal_v2_corrected.aad_h2c", buildAad(sid, "hand-1", "h2c", 2, 2),
            "0010000102030405060708090a0b0c0d0e0f000668616e642d310003683263000132000132"
        )
        val nonceV2 = unhex("000102030405060708090a0b")
        val frameC2h = sealV2Frame(
            cC2h, sid, "app-1", "c2h", 1, nonceV2,
            "hello-c2h".toByteArray(Charsets.UTF_8)
        )
        val frameH2c = sealV2Frame(
            cH2c, sid, "hand-1", "h2c", 2, nonceV2,
            "hello-h2c".toByteArray(Charsets.UTF_8)
        )
        check(
            "seal_v2_corrected.frame_c2h", frameC2h,
            "020000000000000001000102030405060708090a0b8d6db637f51698bd60adfc9287a04fc75d06e2ec5285e25990"
        )
        check(
            "seal_v2_corrected.frame_h2c", frameH2c,
            "020000000000000002000102030405060708090a0b47f9573b9523d5f46cb034e924b40de83503a3530c9555b145"
        )
        val openedC = openV2Frame(frameC2h, cC2h, sid, "app-1", "c2h", 1)
        val openedH = openV2Frame(frameH2c, cH2c, sid, "hand-1", "h2c", 2)
        println("PASS seal_v2_corrected.open_c2h seq=${openedC.first} plaintext=${String(openedC.second, Charsets.UTF_8)}")
        println("PASS seal_v2_corrected.open_h2c seq=${openedH.first} plaintext=${String(openedH.second, Charsets.UTF_8)}")
        assertEquals("hello-c2h", String(openedC.second, Charsets.UTF_8))
        assertEquals("hello-h2c", String(openedH.second, Charsets.UTF_8))

        // negative 1: version byte != 2 -> reject, no v1 fallback
        for (badVersion in listOf(1, 3)) {
            val bad = frameC2h.copyOf()
            bad[0] = badVersion.toByte()
            checkReject("seal_v2_corrected.version_${badVersion}_no_v1_fallback") {
                openV2Frame(bad, cC2h, sid, "app-1", "c2h", 1)
            }
        }
        // negative 2: header seq != expected/envelope seq -> reject
        checkReject("seal_v2_corrected.header_seq_mismatch") {
            openV2Frame(frameC2h, cC2h, sid, "app-1", "c2h", 2)
        }
        val seqTampered = frameC2h.copyOf()
        seqTampered[8] = 9
        checkReject("seal_v2_corrected.header_seq_tampered_aad") {
            openV2Frame(seqTampered, cC2h, sid, "app-1", "c2h", 9)
        }
        // negative 3: AAD device = receiver instead of sender -> AEAD fail
        checkReject("seal_v2_corrected.aad_receiver_device") {
            openV2Frame(frameC2h, cC2h, sid, "hand-1", "c2h", 1)
        }
        checkReject("seal_v2_corrected.aad_receiver_device_h2c") {
            openV2Frame(frameH2c, cH2c, sid, "app-1", "h2c", 2)
        }
        // negative 4: same frame under a different session_id/transcript
        val sid2 = sid.copyOf()
        sid2[0] = (sid2[0].toInt() xor 1).toByte()
        val transcript2 = buildTranscript(
            "hand-1", "app-1",
            unhex("000102030405060708090a0b0c0d0e0f101112131415161718191a1b1c1d1e1f"),
            unhex("202122232425262728292a2b2c2d2e2f303132333435363738393a3b3c3d3e3f"),
            sid2, "1", "hand", challenge
        )
        val conn2 = connectionKey(sessionKey, sid2, transcript2)
        println(
            "INFO seal_v2_corrected.cross_connection conn_key=${connKey.hex()} " +
                "conn_key_new=${conn2.hex()} differ=${connKey.hex() != conn2.hex()}"
        )
        assertTrue(connKey.hex() != conn2.hex())
        checkReject("seal_v2_corrected.old_frame_new_session") {
            openV2Frame(frameC2h, connectionDirectionKey(conn2, "c2h"), sid2, "app-1", "c2h", 1)
        }
        // negative 5: replayed seq <= last seen (independent model guard;
        // AEAD verified above, side-effect counter proves pre-side-effect)
        val seenSeq = mutableMapOf<String, Long>()
        val sideEffects = mutableListOf<Long>()
        fun modelAccept(seq: Long) {
            val last = seenSeq["c2h"] ?: 0L
            require(seq > last) { "replayed seq $seq <= last $last" }
            seenSeq["c2h"] = seq
            sideEffects.add(seq)
        }
        modelAccept(openedC.first)
        checkReject("seal_v2_corrected.model_replay_duplicate_seq") { modelAccept(1) }
        checkReject("seal_v2_corrected.model_replay_rollback_seq") { modelAccept(0) }
        println("INFO seal_v2_corrected.model_replay side_effects=$sideEffects (model guard, not production)")
        assertEquals(listOf(1L), sideEffects)
        // negative 6: v2 hello without 32B challenge -> reject, no downgrade
        checkReject("seal_v2_corrected.hello_missing_challenge") { validateV2Hello(2, null) }
        checkReject("seal_v2_corrected.hello_short_challenge") {
            validateV2Hello(2, challenge.copyOfRange(0, 16))
        }
        checkReject("seal_v2_corrected.hello_unknown_version") { validateV2Hello(3, challenge) }
        // transcript tamper under corrected inputs: hash gate rejects
        val tamperedC = buildTranscript(
            "hand-1", "app-1",
            unhex("000102030405060708090a0b0c0d0e0f101112131415161718191a1b1c1d1e1f"),
            unhex("202122232425262728292a2b2c2d2e2f303132333435363738393a3b3c3d3e3f"),
            sid, "1", "control", challenge
        )
        checkReject("seal_v2_corrected.transcript_tampered_handshake") {
            verifyTranscriptHash(
                tamperedC,
                "be5467a0d43866907cc7cf0da6823ca1bae6d0aab21df956d685effc79b33c1c"
            )
        }

        println("RESULT ALL PASS")
    }
}
