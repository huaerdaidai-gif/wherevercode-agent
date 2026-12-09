package wherevercode.agent.core.agent

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SeatPoolRepositoryTest {

    private data class Call(val name: String, val arguments: JSONObject)

    @Test
    fun `join arguments contain only labels capabilities and quota preference`() {
        var captured: Call? = null
        val repo = SeatPoolRepository { name, args ->
            captured = Call(name, args)
            JSONObject().apply {
                put("member_id", "m1")
                put("agent_id", "agent-1")
                put("alias", "工作台")
                put("provider", "通用标签")
                put("capabilities", JSONArray(listOf("work")))
                put("status", "active")
                put("quota_limit", 80)
                put("used_quota", 3)
                put("remaining_quota", 77)
            }
        }

        repo.joinPool("日常工作", "工作台", "通用标签", listOf("work"), 80)
        val call = captured ?: throw AssertionError("未发起平台调用")
        assertEquals("seat_pool_join", call.name)
        assertEquals("日常工作", call.arguments.getString("pool_label"))
        assertEquals("工作台", call.arguments.getString("alias"))
        assertEquals("通用标签", call.arguments.getString("provider"))
        assertEquals(JSONArray(listOf("work")).toString(), call.arguments.getJSONArray("capabilities").toString())
        assertEquals(80, call.arguments.getInt("quota_limit"))
        assertFalse(call.arguments.has("token"))
        assertFalse(call.arguments.has("endpoint"))
        assertFalse(call.arguments.has("host"))
        assertFalse(call.arguments.has("url"))
        assertFalse(call.arguments.has("ip"))
    }

    @Test
    fun `rejects address secret and ip in self service label`() {
        var called = false
        val repo = SeatPoolRepository { _, _ ->
            called = true
            JSONObject()
        }
        listOf("https://example.test", "192.0.2.10", "token-value", "secret-value", "api_key=abc").forEach { bad ->
            called = false
            try {
                repo.joinPool(bad, "alias", "通用标签", listOf("work"), 100)
                throw AssertionError("应拒绝非法号池标签：$bad")
            } catch (_: IllegalArgumentException) {
                assertFalse("非法号池标签不应调用平台：$bad", called)
            }
        }

        listOf("https://example.test", "192.0.2.10", "secret-value", "api_key=abc").forEach { bad ->
            called = false
            try {
                repo.joinPool("pool", "alias", bad, listOf("work"), 100)
                throw AssertionError("应拒绝非法服务标签：$bad")
            } catch (_: IllegalArgumentException) {
                assertFalse("非法服务标签不应调用平台：$bad", called)
            }
        }

        listOf<(String) -> Unit>(
            { repo.listMembers(it) },
            { repo.setMemberEnabled(it, "member-1", true) },
            { repo.removeMember(it, "member-1") },
        ).forEach { operation ->
            listOf("https://example.test", "192.0.2.10", "token-value", "secret-value", "api_key=abc").forEach { bad ->
                called = false
                try {
                    operation(bad)
                    throw AssertionError("操作不应接受非法号池标签：$bad")
                } catch (_: IllegalArgumentException) {
                    assertFalse("非法号池标签不应调用平台：$bad", called)
                }
            }
        }
    }

    @Test
    fun `parses groups members quota and status`() {
        val member = JSONObject().apply {
            put("member_id", "m1")
            put("pool_id", "p1")
            put("agent_id", "agent-1")
            put("alias", "工作台")
            put("provider", "通用标签")
            put("capabilities", JSONArray(listOf("work", "review")))
            put("ordinal", 2)
            put("status", "exhausted")
            put("quota_limit", 100)
            put("used_quota", 100)
            put("remaining_quota", 0)
            put("quota_reset_at", "2026-12-10 09:00")
            put("cooldown_until", "")
            put("last_error", "额度耗尽")
            put("selected_count", 5)
            put("last_selected_at", "2026-12-09 10:00")
        }
        val group = JSONObject().apply {
            put("pool_id", "p1")
            put("label", "日常工作")
            put("name", "日常工作组")
            put("strategy", "ordinal")
            put("status", "active")
            put("members", JSONArray(listOf(member)))
        }
        val repo = SeatPoolRepository { _, _ -> JSONObject().put("groups", JSONArray(listOf(group))) }
        val groups = repo.listGroups()
        assertEquals(1, groups.size)
        assertEquals("日常工作", groups.first().label)
        assertEquals(1, groups.first().members.size)
        val parsed = groups.first().members.first()
        assertEquals("工作台", parsed.alias)
        assertEquals(listOf("work", "review"), parsed.capabilities)
        assertEquals(100, parsed.quotaLimit)
        assertEquals(100, parsed.usedQuota)
        assertEquals(0, parsed.remainingQuota)
        assertEquals(SeatPoolMember.STATUS_EXHAUSTED, parsed.status)
    }

    @Test
    fun `toggle and remove call expected member management tools`() {
        val calls = mutableListOf<Call>()
        val repo = SeatPoolRepository { name, args ->
            calls += Call(name, args)
            JSONObject()
        }
        repo.setMemberEnabled("日常工作", "m1", true)
        repo.removeMember("日常工作", "m1")

        assertEquals("seat_pool_member_set_enabled", calls[0].name)
        assertEquals("m1", calls[0].arguments.getString("member_id"))
        assertTrue(calls[0].arguments.getBoolean("enabled"))
        assertEquals("seat_pool_member_remove", calls[1].name)
        assertEquals("m1", calls[1].arguments.getString("member_id"))
    }
}
