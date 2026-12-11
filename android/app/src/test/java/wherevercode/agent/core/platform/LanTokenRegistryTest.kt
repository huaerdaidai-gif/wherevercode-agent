package wherevercode.agent.core.platform

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 内网成员令牌注册表（频道三层二期）：签发形状、鉴权、撤销即刻
 * 生效、落盘恢复。
 */
class LanTokenRegistryTest {

    @Test
    fun `issue produces a 32 hex token and a lan prefixed id`() {
        val registry = LanTokenRegistry()
        val entry = registry.issue("甲机")
        assertEquals(32, entry.token.length)
        assertTrue(entry.token.all { it in '0'..'9' || it in 'a'..'f' })
        assertTrue(entry.agentId.startsWith("lan-"))
        assertEquals("甲机", entry.agentName)
    }

    @Test
    fun `authenticate round trips and revoke takes effect immediately`() {
        val registry = LanTokenRegistry()
        val entry = registry.issue("乙机")
        assertEquals(entry, registry.authenticate(entry.token))
        assertNull(registry.authenticate(null))
        assertNull(registry.authenticate(""))
        assertNull(registry.authenticate("0".repeat(32)))
        assertTrue(registry.revoke(entry.token))
        assertNull(registry.authenticate(entry.token))
    }

    @Test
    fun `entries survive a reload through the persistence callbacks`() {
        var stored: String? = null
        val first = LanTokenRegistry(load = { stored }, save = { stored = it })
        val entry = first.issue("丙机")
        val second = LanTokenRegistry(load = { stored }, save = { stored = it })
        assertEquals(entry, second.authenticate(entry.token))
        assertEquals(listOf(entry), second.list())
        assertNotNull(stored)
    }

    @Test
    @Test
    fun `token expiry and device fingerprint binding`() {
        var stored: String? = null
        val registry = LanTokenRegistry(load = { stored }, save = { stored = it })
        val entry = registry.issue("丁机")
        assertTrue(entry.expiresAtMs > System.currentTimeMillis())
        // 首次带指纹绑定，异设备拒绝，同设备放行。
        assertNotNull(registry.authenticate(entry.token, "fp-a"))
        assertNull(registry.authenticate(entry.token, "fp-b"))
        assertNotNull(registry.authenticate(entry.token, "fp-a"))
        // 过期令牌拒绝（手工落一枚已过期登记）。
        val expired = LanTokenRegistry(
            load = {
                "{\"entries\":[{\"token\":\"abc\",\"agent_id\":\"lan-x\"," +
                    "\"agent_name\":\"旧\",\"created_at_ms\":1," +
                    "\"expires_at_ms\":2}]}"
            },
            save = {},
        )
        assertNull(expired.authenticate("abc"))
        // 机主令牌临期自动轮换。
        val owner1 = registry.issueOwner()
        assertEquals(owner1, registry.issueOwner())
    }

    @Test
    fun `issued ids never collide across many issues`() {
        val registry = LanTokenRegistry()
        val ids = (1..64).map { registry.issue("成员$it").agentId }
        assertEquals(ids.size, ids.toSet().size)
        val tokens = registry.list().map { it.token }
        assertEquals(tokens.size, tokens.toSet().size)
    }
}
