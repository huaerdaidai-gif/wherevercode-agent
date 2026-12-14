package wherevercode.agent.core.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.util.Base64

class PairingPayloadTest {

    private fun b64url(text: String): String =
        Base64.getUrlEncoder().withoutPadding().encodeToString(text.toByteArray(Charsets.UTF_8))

    @Test
    fun `parses wherevercode pair link`() {
        val parsed = PairingPayload.parse(
            "wherevercode://pair?u=${b64url("platform.example.com")}&c=pair_abc123",
        )
        assertEquals("https://platform.example.com", parsed?.baseUrl)
        assertEquals("pair_abc123", parsed?.code)
        assertEquals("platform.example.com", parsed?.host)
    }

    @Test
    fun `parses json payload`() {
        val parsed = PairingPayload.parse(
            """{"base_url":"https://platform.example.com","code":"pair_xyz"}""",
        )
        assertEquals("https://platform.example.com", parsed?.baseUrl)
        assertEquals("pair_xyz", parsed?.code)
    }

    @Test
    fun `lan address in payload uses http`() {
        val parsed = PairingPayload.parse(
            """{"base_url":"192.168.1.7:18744","code":"pair_lan"}""",
        )
        assertEquals("http://192.168.1.7:18744", parsed?.baseUrl)
        assertEquals("192.168.1.7:18744", parsed?.host)
    }

    @Test
    fun `rejects code without v5pair prefix`() {
        assertNull(PairingPayload.parse("""{"base_url":"platform.example.com","code":"other_abc"}"""))
        assertNull(
            PairingPayload.parse("wherevercode://pair?u=${b64url("platform.example.com")}&c=abc"),
        )
    }

    @Test
    fun `rejects invalid host via hostFromAddress`() {
        // 公网 http 被 hostFromAddress 拒绝；带路径/凭证的地址同样拒绝。
        assertNull(PairingPayload.parse("""{"base_url":"http://platform.example.com","code":"pair_a"}"""))
        assertNull(PairingPayload.parse("""{"base_url":"https://platform.example.com/path","code":"pair_a"}"""))
        assertNull(PairingPayload.parse("""{"base_url":"","code":"pair_a"}"""))
    }

    @Test
    fun `rejects garbage and empty input`() {
        assertNull(PairingPayload.parse(""))
        assertNull(PairingPayload.parse("not a pairing link"))
        assertNull(PairingPayload.parse("wherevercode://pair"))
        assertNull(PairingPayload.parse("wherevercode://pair?u=!!!&c=pair_a"))
        assertNull(PairingPayload.parse("{not json"))
    }

    @Test
    fun `redeem url follows lan and public scheme rules`() {
        assertEquals(
            "https://platform.example.com/api/open/v1/pairing/redeem",
            PairingRedeemClient.redeemUrl("https://platform.example.com"),
        )
        assertEquals(
            "http://192.168.1.7:18744/api/open/v1/pairing/redeem",
            PairingRedeemClient.redeemUrl("192.168.1.7:18744"),
        )
    }

    @Test
    fun `human error wording`() {
        assertEquals("配对码无效或已被使用", PairingRedeemClient.humanError(404, null))
        assertEquals("配对码已过期，请重新生成", PairingRedeemClient.humanError(410, null))
        assertEquals("连接失败，请检查网络", PairingRedeemClient.humanError(500, null))
        assertEquals("服务端原因", PairingRedeemClient.humanError(400, "服务端原因"))
    }
}
