package wherevercode.agent.core.security

import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * DeviceKeys: X25519 + HKDF + AES-256-GCM envelope (stage 2).
 *
 * Ported from the old project's `cross_device_crypto.py`
 * (blob 347d199a, main fd6b43d2):
 * - X25519 key agreement (RFC 7748) — fixed-limb (16x16-bit) Montgomery
 *   ladder with branchless conditional swaps; no BigInteger (its variable
 *   length arithmetic is not constant-time).
 * - Session key: HKDF-SHA256 over the shared secret, salt = SHA-256 of
 *   the two public keys sorted (order-independent), info =
 *   "wherevercode-cross-device/v1" (kept byte-identical so old devices
 *   derive the same session key).
 * - Payload: AES-256-GCM. NOTE the deliberate difference from the old
 *   code: the old `seal()` was an HMAC-SHA256 keystream + tag (it said
 *   so in its own docstring: "it is NOT AES-GCM"). This port uses real
 *   AES-256-GCM because the stage-2 contract fixes the wire format as
 *   "12-byte random nonce first, 16-byte tag last", which is the GCM
 *   layout; the old HMAC construction must NOT be described as AES-GCM.
 *   Interop note: a session key derived here matches the old derivation,
 *   but a sealed blob from the old HMAC construction cannot be opened
 *   here (and vice versa) — the envelope format changed with the
 *   contract, by design.
 *
 * X25519 implementation choice: pure-Kotlin RFC 7748, NOT BouncyCastle.
 * Reasons: minSdk is 26 and JCA "XDH" needs API 31+; a pure-Kotlin ladder
 * adds no dependency and works identically in JVM unit tests and on the
 * phone. The ladder runs a fixed number of limb operations with
 * branchless swaps and no data-dependent branches on secret bits (the
 * only branches are on public values: the fixed inversion exponent and
 * the final all-zero / low-order rejection). ECDH P-256 is NOT used (it
 * would break interop with old devices).
 *
 * Low-order peer public keys are rejected two ways: an explicit
 * constant-time comparison against the known low-order u-coordinate
 * encodings, and an all-zero shared
 * secret check after the ladder (RFC 7748 section 6.1).
 */
object DeviceKeys {
    const val HKDF_INFO: String = "wherevercode-cross-device/v1"

    data class KeyPair(val publicKey: ByteArray, val privateKey: ByteArray)

    private val BASE_POINT: ByteArray = ByteArray(32).also { it[0] = 9 }

    // p = 2^255 - 19 in 16 little-endian 16-bit limbs.
    private val P_LIMBS: LongArray = LongArray(16) { i ->
        when (i) {
            0 -> 0xFFEDL
            15 -> 0x7FFFL
            else -> 0xFFFFL
        }
    }

    // Low-order u-coordinate encodings rejected up front (0, 1, p-1, p,
    // p+1). Defence in depth only: the authoritative check is the
    // all-zero shared secret rejection in deriveSessionKey, which also
    // catches the remaining order-8 curve/twist points.
    private val LOW_ORDER_U: Array<ByteArray> = arrayOf(
        "0000000000000000000000000000000000000000000000000000000000000000",
        "0100000000000000000000000000000000000000000000000000000000000000",
        "ecffffffffffffffffffffffffffffffffffffffffffffffffffffffffffff7f",
        "edffffffffffffffffffffffffffffffffffffffffffffffffffffffffffff7f",
        "eeffffffffffffffffffffffffffffffffffffffffffffffffffffffffffff7f",
    ).map { hex -> ByteArray(32) { i -> hex.substring(i * 2, i * 2 + 2).toInt(16).toByte() } }.toTypedArray()
    private const val NONCE_BYTES: Int = 12
    private const val TAG_BITS: Int = 128

    fun generateKeyPair(): KeyPair {
        val privateKey = ByteArray(32)
        SecureRandom().nextBytes(privateKey)
        return KeyPair(publicKeyFromPrivate(privateKey), privateKey)
    }

    fun publicKeyFromPrivate(privateKey: ByteArray): ByteArray {
        require(privateKey.size == 32) { "cross_device_crypto_bad_key" }
        return x25519(privateKey, BASE_POINT)
    }

    /**
     * X25519 + HKDF-SHA256 -> 32-byte session key. Symmetric: either side
     * derives the same key from (own private, peer public).
     */
    fun deriveSessionKey(ownPrivateKey: ByteArray, peerPublicKey: ByteArray): ByteArray {
        require(ownPrivateKey.size == 32 && peerPublicKey.size == 32) {
            "cross_device_crypto_bad_key"
        }
        require(!isLowOrderU(peerPublicKey)) { "cross_device_crypto_low_order_public_key" }
        val ownPublic = publicKeyFromPrivate(ownPrivateKey)
        val shared = x25519(ownPrivateKey, peerPublicKey)
        var sharedOr = 0
        for (byte in shared) sharedOr = sharedOr or (byte.toInt() and 0xFF)
        require(sharedOr != 0) { "cross_device_crypto_low_order_public_key" }
        val (first, second) = if (compareBytes(ownPublic, peerPublicKey) <= 0) {
            ownPublic to peerPublicKey
        } else {
            peerPublicKey to ownPublic
        }
        val salt = MessageDigest.getInstance("SHA-256").digest(first + second)
        return hkdfSha256(shared, salt, HKDF_INFO.toByteArray(Charsets.UTF_8), 32)
    }

    /**
     * Seal: AES-256-GCM. Output layout (contract): 12-byte random nonce,
     * then ciphertext, then the 16-byte tag last (GCM appends the tag to
     * the cipher output, so nonce + cipherOutput is exactly that layout).
     */
    fun seal(sessionKey: ByteArray, plaintext: ByteArray): ByteArray {
        require(sessionKey.size == 32) { "cross_device_crypto_bad_session_key" }
        val nonce = ByteArray(NONCE_BYTES)
        SecureRandom().nextBytes(nonce)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(sessionKey, "AES"), GCMParameterSpec(TAG_BITS, nonce))
        val sealed = cipher.doFinal(plaintext)
        return nonce + sealed
    }

    /** Open a sealed blob. Any tamper or wrong key throws IllegalArgumentException. */
    fun open(sessionKey: ByteArray, sealed: ByteArray): ByteArray {
        require(sessionKey.size == 32) { "cross_device_crypto_bad_session_key" }
        if (sealed.size < NONCE_BYTES + TAG_BITS / 8) {
            throw IllegalArgumentException("cross_device_crypto_bad_sealed")
        }
        val nonce = sealed.copyOfRange(0, NONCE_BYTES)
        val cipherText = sealed.copyOfRange(NONCE_BYTES, sealed.size)
        return try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(sessionKey, "AES"), GCMParameterSpec(TAG_BITS, nonce))
            cipher.doFinal(cipherText)
        } catch (e: Exception) {
            throw IllegalArgumentException("cross_device_crypto_bad_tag", e)
        }
    }

fun deriveDirectionKey(sessionKey: ByteArray, direction: String): ByteArray {
        require(direction == "h2c" || direction == "c2h") { "bad_direction" }
        val info = (HKDF_INFO + "/" + direction).toByteArray(Charsets.UTF_8)
        val salt = MessageDigest.getInstance("SHA-256").digest(info)
        return hkdfSha256(sessionKey, salt, info, 32)
    }

    /**
     * Connection key (corrected seal v2): HKDF-SHA256, ikm=session key,
     * salt=SHA256(session_id | transcript),
     * info="wherevercode-hand-connection/v2". Per-connection isolation:
     * reconnecting with a new session/transcript yields a new key.
     */
    fun deriveConnectionKey(
        sessionKey: ByteArray,
        sessionId: ByteArray,
        transcript: ByteArray,
    ): ByteArray {
        val salt = MessageDigest.getInstance("SHA-256").digest(sessionId + transcript)
        return hkdfSha256(
            sessionKey, salt,
            "wherevercode-hand-connection/v2".toByteArray(Charsets.UTF_8), 32,
        )
    }

    /** Direction key from connection key: info ".../v2/c2h" or ".../v2/h2c", salt=SHA256(info). */
    fun deriveHandDirectionKey(connectionKey: ByteArray, direction: String): ByteArray {
        require(direction == "h2c" || direction == "c2h") { "bad_direction" }
        val info = ("wherevercode-hand-connection/v2/" + direction)
            .toByteArray(Charsets.UTF_8)
        val salt = MessageDigest.getInstance("SHA-256").digest(info)
        return hkdfSha256(connectionKey, salt, info, 32)
    }

    fun sealWithDirectionKey(
        directionKey: ByteArray,
        plaintext: ByteArray,
        aad: ByteArray,
    ): ByteArray {
        val nonce = ByteArray(NONCE_BYTES)
        SecureRandom().nextBytes(nonce)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(
            Cipher.ENCRYPT_MODE, SecretKeySpec(directionKey, "AES"),
            GCMParameterSpec(TAG_BITS, nonce),
        )
        cipher.updateAAD(aad)
        return nonce + cipher.doFinal(plaintext)
    }

    fun openWithDirectionKey(
        directionKey: ByteArray,
        sealed: ByteArray,
        aad: ByteArray,
    ): ByteArray {
        if (sealed.size < NONCE_BYTES + TAG_BITS / 8) {
            throw IllegalArgumentException("cross_device_crypto_bad_sealed")
        }
        val nonce = sealed.copyOfRange(0, NONCE_BYTES)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(
            Cipher.DECRYPT_MODE, SecretKeySpec(directionKey, "AES"),
            GCMParameterSpec(TAG_BITS, nonce),
        )
        cipher.updateAAD(aad)
        return cipher.doFinal(sealed.copyOfRange(NONCE_BYTES, sealed.size))
    }

    fun buildAad(sessionId: ByteArray, deviceId: String, direction: String, version: Int, seq: Long): ByteArray {
        val parts = listOf(sessionId, deviceId.toByteArray(Charsets.UTF_8), direction.toByteArray(Charsets.UTF_8),
            version.toString().toByteArray(Charsets.UTF_8), seq.toString().toByteArray(Charsets.UTF_8))
        var out = ByteArray(0)
        for (part in parts) {
            out += byteArrayOf((part.size shr 8).toByte(), part.size.toByte()) + part
        }
        return out
    }

    fun sealV2(sessionKey: ByteArray, plaintext: ByteArray, aad: ByteArray, direction: String): ByteArray {
        val nonce = ByteArray(NONCE_BYTES)
        SecureRandom().nextBytes(nonce)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(deriveDirectionKey(sessionKey, direction), "AES"), GCMParameterSpec(TAG_BITS, nonce))
        cipher.updateAAD(aad)
        return nonce + cipher.doFinal(plaintext)
    }

    fun openV2(sessionKey: ByteArray, sealed: ByteArray, aad: ByteArray, direction: String): ByteArray {
        if (sealed.size < NONCE_BYTES + TAG_BITS / 8) throw IllegalArgumentException("cross_device_crypto_bad_sealed")
        val nonce = sealed.copyOfRange(0, NONCE_BYTES)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(deriveDirectionKey(sessionKey, direction), "AES"), GCMParameterSpec(TAG_BITS, nonce))
        cipher.updateAAD(aad)
        return cipher.doFinal(sealed.copyOfRange(NONCE_BYTES, sealed.size))
    }

    /** HKDF-SHA256 (RFC 5869): extract + expand. */
    fun hkdfSha256(ikm: ByteArray, salt: ByteArray, info: ByteArray, length: Int): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(salt, "HmacSHA256"))
        val prk = mac.doFinal(ikm)
        var out = ByteArray(0)
        var counter = 1
        var previous = ByteArray(0)
        while (out.size < length) {
            mac.init(SecretKeySpec(prk, "HmacSHA256"))
            mac.update(previous)
            mac.update(info)
            mac.update(byteArrayOf(counter.toByte()))
            previous = mac.doFinal()
            out += previous
            counter++
        }
        return out.copyOfRange(0, length)
    }

    private fun compareBytes(a: ByteArray, b: ByteArray): Int {
        val len = minOf(a.size, b.size)
        for (i in 0 until len) {
            val diff = (a[i].toInt() and 0xFF) - (b[i].toInt() and 0xFF)
            if (diff != 0) return diff
        }
        return a.size - b.size
    }

    private fun isLowOrderU(u: ByteArray): Boolean {
        var matched = 0
        for (candidate in LOW_ORDER_U) {
            var diff = 0
            for (i in 0 until 32) {
                diff = diff or ((u[i].toInt() xor candidate[i].toInt()) and 0xFF)
            }
            // diff == 0 -> match; fold without branching on which candidate.
            matched = matched or (1 - minOf(diff, 1))
        }
        return matched != 0
    }

    // ---- Fixed-limb field arithmetic mod 2^255 - 19 (16 x 16-bit limbs) ----
    // Every operation runs a fixed number of limb steps. Limbs are Long so
    // products of two 16-bit limbs and their 16-term sums cannot overflow.

    private fun feNormalize(t: LongArray): LongArray {
        val work = LongArray(32)
        t.copyInto(work, 0, 0, minOf(t.size, 32))
        repeat(4) {
            // Fold limbs >= 16: 2^256 = 38 (mod p).
            for (i in 31 downTo 16) {
                work[i - 16] += work[i] * 38L
                work[i] = 0L
            }
            var carry = 0L
            for (i in 0 until 16) {
                val v = work[i] + carry
                work[i] = v and 0xFFFFL
                carry = v ushr 16
            }
            work[0] += carry * 38L
        }
        return work.copyOfRange(0, 16)
    }

    private fun feAdd(a: LongArray, b: LongArray): LongArray =
        feNormalize(LongArray(16) { a[it] + b[it] })

    private fun feSub(a: LongArray, b: LongArray): LongArray =
        feNormalize(LongArray(16) { a[it] + 2L * P_LIMBS[it] - b[it] })

    private fun feMul(a: LongArray, b: LongArray): LongArray {
        val t = LongArray(32)
        for (i in 0 until 16) {
            for (j in 0 until 16) {
                t[i + j] += a[i] * b[j]
            }
        }
        return feNormalize(t)
    }

    private fun feMulSmall(a: LongArray, m: Long): LongArray =
        feNormalize(LongArray(16) { a[it] * m })

    private fun feDecode(data: ByteArray): LongArray {
        val out = LongArray(16)
        for (i in 0 until 16) {
            var v = (data[2 * i].toInt() and 0xFF) or ((data[2 * i + 1].toInt() and 0xFF) shl 8)
            if (i == 15) v = v and 0x7FFF
            out[i] = v.toLong()
        }
        return out
    }

    private fun feEncode(aIn: LongArray): ByteArray {
        var a = feNormalize(aIn)
        // Branchless conditional subtract p, twice (a < 2^256 < 3p).
        repeat(2) {
            val diff = LongArray(16)
            var borrow = 0L
            for (i in 0 until 16) {
                var v = a[i] - P_LIMBS[i] - borrow
                // borrow = 1 iff v < 0, computed branchlessly.
                borrow = (v shr 63) and 1L
                v += borrow shl 16
                diff[i] = v
            }
            val mask = borrow - 1L // borrow=0 -> -1 (take diff); borrow=1 -> 0 (keep a)
            a = LongArray(16) { (diff[it] and mask) or (a[it] and mask.inv()) }
        }
        val out = ByteArray(32)
        for (i in 0 until 16) {
            out[2 * i] = (a[i] and 0xFFL).toByte()
            out[2 * i + 1] = ((a[i] ushr 8) and 0xFFL).toByte()
        }
        return out
    }

    private fun feInvert(a: LongArray): LongArray {
        // a^(p-2); exponent is public, so branching on its bits is fine.
        var result = LongArray(16).also { it[0] = 1L }
        // p - 2 = 2^255 - 21: bits 254..5 set, low bits 01011 pattern.
        for (bit in 254 downTo 0) {
            result = feMul(result, result)
            val exponentBit = when {
                bit >= 5 -> 1
                bit == 4 -> 0
                bit == 3 -> 1
                bit == 2 -> 0
                bit == 1 -> 1
                else -> 1
            }
            if (exponentBit == 1) result = feMul(result, a)
        }
        return result
    }

    private fun feCswap(swap: Int, a: LongArray, b: LongArray) {
        val mask = (-swap).toLong()
        for (i in 0 until 16) {
            val diff = mask and (a[i] xor b[i])
            a[i] = a[i] xor diff
            b[i] = b[i] xor diff
        }
    }

    /** Montgomery ladder, RFC 7748. Returns the 32-byte shared u-coordinate. */
    private fun x25519(privateKey: ByteArray, pointBytes: ByteArray): ByteArray {
        val scalar = privateKey.copyOf()
        scalar[0] = (scalar[0].toInt() and 248).toByte()
        scalar[31] = (scalar[31].toInt() and 127).toByte()
        scalar[31] = (scalar[31].toInt() or 64).toByte()
        val x1 = feDecode(pointBytes)
        var x2 = LongArray(16).also { it[0] = 1L }
        var z2 = LongArray(16)
        var x3 = x1.copyOf()
        var z3 = LongArray(16).also { it[0] = 1L }
        var swap = 0
        for (bit in 254 downTo 0) {
            val k = (scalar[bit / 8].toInt() ushr (bit % 8)) and 1
            swap = swap xor k
            feCswap(swap, x2, x3)
            feCswap(swap, z2, z3)
            swap = k
            val a = feAdd(x2, z2)
            val aa = feMul(a, a)
            val b = feSub(x2, z2)
            val bb = feMul(b, b)
            val e = feSub(aa, bb)
            val c = feAdd(x3, z3)
            val d = feSub(x3, z3)
            val da = feMul(d, a)
            val cb = feMul(c, b)
            val daPlusCb = feAdd(da, cb)
            val daMinusCb = feSub(da, cb)
            x3 = feMul(daPlusCb, daPlusCb)
            z3 = feMul(x1, feMul(daMinusCb, daMinusCb))
            x2 = feMul(aa, bb)
            z2 = feMul(e, feAdd(aa, feMulSmall(e, 121665L)))
        }
        feCswap(swap, x2, x3)
        feCswap(swap, z2, z3)
        return feEncode(feMul(x2, feInvert(z2)))
    }
}
