package wherevercode.agent.core.team

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SupervisionWireParserTest {

    private val wire = """
    {
      "authorized": true,
      "tasks": [{
        "task_id": "t-1", "state": "claimed", "state_label": "执行中",
        "assignee_id": "dev", "assignee_name": "Dev",
        "claimed_by_id": "dev", "claimed_by_name": null,
        "lease_until": 1796050000.0, "verdict": null, "feedback": "请补测试",
        "decision_reason": null, "rework_pending": true,
        "branch": "feat/x", "commit": "abc123", "pr_url": null,
        "version": 3, "created_at": 1796040000.0, "updated_at": 1796045000.0
      }],
      "events": [], "next_after_seq": 42,
      "instances": [{
        "agent_id": "dev", "instance_id": "i-1", "alias": "Mac", "platform": "mac",
        "state": "online", "healthy": 1, "accepting": 1,
        "last_seen": 1796049000.0, "created_at": 1796000000.0, "updated_at": 1796049000.0
      }],
      "claims": [{"channel_id": "chan-1", "state": "claimed", "n": 2}],
      "quotas": [
        {"agent_id": "dev", "quota": "unknown",
         "last_report": {"quota_text": "剩 120 次", "quota_reset_at": null, "reported_at": 1796048000.0}},
        {"agent_id": "rev", "quota": "unknown", "last_report": null}
      ]
    }
    """.trimIndent()

    @Test
    fun `parses owner view task fields with name fallbacks`() {
        val snap = SupervisionWireParser.parse(JSONObject(wire), requestedProject = false)
        val t = snap.tasks.single()
        assertEquals("t-1", t.id)
        assertEquals("执行中", t.stateLabel)
        assertEquals("Dev", t.assignee)
        assertEquals("dev", t.claimedBy)
        assertEquals(1796050000.0, t.leaseUntilSeconds!!, 0.0)
        assertEquals("请补测试", t.feedback)
        assertNull(t.verdict)
        assertTrue(t.reworkPending)
        assertEquals("abc123", t.commit)
        assertEquals(3, t.version)
        assertEquals(42L, snap.nextAfterSeq)
        assertFalse(snap.unauthorized)
    }

    @Test
    fun `instances carry heartbeat only, freshness left to presentation`() {
        val snap = SupervisionWireParser.parse(JSONObject(wire), requestedProject = false)
        val inst = snap.instances.single()
        assertEquals("dev", inst.agentId)
        assertEquals("Mac", inst.alias)
        assertEquals(1796049000.0, inst.lastHeartbeatSeconds, 0.0)
        assertNull(inst.ageSeconds)
        assertNull(inst.fresh)
    }

    @Test
    fun `claims aggregate by channel and quotas prefer self report text`() {
        val snap = SupervisionWireParser.parse(JSONObject(wire), requestedProject = false)
        val claim = snap.claims.single()
        assertEquals("chan-1", claim.agentId)
        assertEquals("claimed", claim.state)
        assertEquals(2, claim.count)
        assertEquals("剩 120 次", snap.quotas[0].quota)
        assertEquals(1796048000.0, snap.quotas[0].lastReportSeconds!!, 0.0)
        assertNull(snap.quotas[1].quota)
    }

    @Test
    fun `unauthorized comes only from the explicit authorized field`() {
        val denied = JSONObject("""{"authorized": false, "tasks": [], "instances": [], "claims": [], "quotas": [], "next_after_seq": 0}""")
        assertTrue(SupervisionWireParser.parse(denied, requestedProject = true).unauthorized)
        // authorized-but-empty must NOT be reported as unauthorized
        val grantedEmpty = JSONObject("""{"authorized": true, "tasks": [], "instances": [], "claims": [], "quotas": [], "next_after_seq": 0}""")
        assertFalse(SupervisionWireParser.parse(grantedEmpty, requestedProject = true).unauthorized)
        // legacy server without the field: never guess unauthorized
        val legacy = JSONObject("""{"tasks": [], "instances": [], "claims": [], "quotas": [], "next_after_seq": 0}""")
        assertFalse(SupervisionWireParser.parse(legacy, requestedProject = true).unauthorized)
    }

    @Test
    fun `missing or mistyped authorized is auth unknown and drops data`() {
        // missing field, but payload carries data: unknown, data dropped
        val missing = JSONObject("""{"tasks": [{"task_id": "t-1", "state": "claimed"}], "instances": [], "claims": [], "quotas": [], "next_after_seq": 0}""")
        val snapMissing = SupervisionWireParser.parse(missing, requestedProject = true)
        assertTrue(snapMissing.authUnknown)
        assertFalse(snapMissing.unauthorized)
        assertTrue(snapMissing.tasks.isEmpty())
        // string instead of boolean, WITH data in all four groups: unknown, all dropped
        val dataGroups = """"tasks": [{"task_id": "t-1", "state": "claimed"}], "instances": [{"agent_id": "a"}], "claims": [{"agent_id": "a", "state": "claimed", "count": 1}], "quotas": [{"agent_id": "a"}]"""
        val snapString = SupervisionWireParser.parse(
            JSONObject("""{"authorized": "false", $dataGroups, "next_after_seq": 0}"""),
            requestedProject = true,
        )
        assertTrue(snapString.authUnknown)
        assertTrue(snapString.tasks.isEmpty() && snapString.instances.isEmpty() &&
            snapString.claims.isEmpty() && snapString.quotas.isEmpty())
        // number instead of boolean, WITH data: unknown, all dropped
        val snapNumber = SupervisionWireParser.parse(
            JSONObject("""{"authorized": 0, $dataGroups, "next_after_seq": 0}"""),
            requestedProject = true,
        )
        assertTrue(snapNumber.authUnknown)
        assertTrue(snapNumber.tasks.isEmpty() && snapNumber.instances.isEmpty() &&
            snapNumber.claims.isEmpty() && snapNumber.quotas.isEmpty())
        // explicit true with data: known, data kept
        val granted = SupervisionWireParser.parse(JSONObject(wire), requestedProject = false)
        assertFalse(granted.authUnknown)
        assertEquals(1, granted.tasks.size)
    }
}
