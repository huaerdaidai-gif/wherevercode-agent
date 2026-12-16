package wherevercode.agent.core.security

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class DeviceKeysTest {

    @Test
    fun `deriveSessionKey is symmetric between two devices`() {
        val a = DeviceKeys.generateKeyPair()
        val b = DeviceKeys.generateKeyPair()
        val keyAB = DeviceKeys.deriveSessionKey(a.privateKey, b.publicKey)
        val keyBA = DeviceKeys.deriveSessionKey(b.privateKey, a.publicKey)
        assertEquals(32, keyAB.size)
        assertArrayEquals(keyAB, keyBA)
    }

    @Test
    fun `different peers derive different session keys`() {
        val a = DeviceKeys.generateKeyPair()
        val b = DeviceKeys.generateKeyPair()
        val c = DeviceKeys.generateKeyPair()
        val keyAB = DeviceKeys.deriveSessionKey(a.privateKey, b.publicKey)
        val keyAC = DeviceKeys.deriveSessionKey(a.privateKey, c.publicKey)
        assertTrue(!keyAB.contentEquals(keyAC))
    }

    @Test
    fun `seal and open round-trip`() {
        val a = DeviceKeys.generateKeyPair()
        val b = DeviceKeys.generateKeyPair()
        val sessionKey = DeviceKeys.deriveSessionKey(a.privateKey, b.publicKey)
        val plaintext = "hello cross-device".toByteArray(Charsets.UTF_8)
        val sealed = DeviceKeys.seal(sessionKey, plaintext)
        // Layout (contract): 12-byte nonce first, 16-byte tag last.
        assertTrue(sealed.size == plaintext.size + 12 + 16)
        assertArrayEquals(plaintext, DeviceKeys.open(sessionKey, sealed))
    }

    @Test
    fun `open with the wrong key fails`() {
        val a = DeviceKeys.generateKeyPair()
        val b = DeviceKeys.generateKeyPair()
        val c = DeviceKeys.generateKeyPair()
        val sessionKey = DeviceKeys.deriveSessionKey(a.privateKey, b.publicKey)
        val wrongKey = DeviceKeys.deriveSessionKey(a.privateKey, c.publicKey)
        val sealed = DeviceKeys.seal(sessionKey, "secret".toByteArray(Charsets.UTF_8))
        assertThrows(IllegalArgumentException::class.java) {
            DeviceKeys.open(wrongKey, sealed)
        }
    }

    @Test
    fun `open with tampered ciphertext fails`() {
        val a = DeviceKeys.generateKeyPair()
        val b = DeviceKeys.generateKeyPair()
        val sessionKey = DeviceKeys.deriveSessionKey(a.privateKey, b.publicKey)
        val sealed = DeviceKeys.seal(sessionKey, "secret".toByteArray(Charsets.UTF_8))
        val tampered = sealed.copyOf()
        tampered[tampered.size - 1] = (tampered[tampered.size - 1].toInt() xor 0x01).toByte()
        assertThrows(IllegalArgumentException::class.java) {
            DeviceKeys.open(sessionKey, tampered)
        }
    }

    @Test
    fun `hkdf info string is the cross-device v1 string`() {
        assertEquals("wherevercode-cross-device/v1", DeviceKeys.HKDF_INFO)
    }

    private fun hexBytes(hex: String): ByteArray =
        ByteArray(hex.length / 2) { i -> hex.substring(i * 2, i * 2 + 2).toInt(16).toByte() }

    @Test
    fun `x25519 matches RFC 7748 Alice vector`() {
        // RFC 7748 section 6.1: Alice private -> Alice public.
        val alicePrivate = hexBytes("77076d0a7318a57d3c16c17251b26645df4c2f87ebc0992ab177fba51db92c2a")
        val alicePublic = hexBytes("8520f0098930a754748b7ddcb43ef75a0dbf3a0d26381af4eba4a98eaa9b4e6a")
        assertArrayEquals(alicePublic, DeviceKeys.publicKeyFromPrivate(alicePrivate))
    }

    @Test
    fun `deriveSessionKey rejects low-order peer public keys`() {
        val own = DeviceKeys.generateKeyPair()
        val lowOrder = listOf(
            "0000000000000000000000000000000000000000000000000000000000000000",
            "0100000000000000000000000000000000000000000000000000000000000000",
            "ecffffffffffffffffffffffffffffffffffffffffffffffffffffffffffff7f",
            "edffffffffffffffffffffffffffffffffffffffffffffffffffffffffffff7f",
            "eeffffffffffffffffffffffffffffffffffffffffffffffffffffffffffff7f",
        )
        for (hex in lowOrder) {
            assertThrows(IllegalArgumentException::class.java) {
                DeviceKeys.deriveSessionKey(own.privateKey, hexBytes(hex))
            }
        }
    }
}
