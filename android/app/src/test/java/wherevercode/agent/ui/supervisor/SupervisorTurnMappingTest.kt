package wherevercode.agent.ui.supervisor

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SupervisorTurnMappingTest {
    @Test
    fun `queued is idle while explicit assignment is dispatched`() {
        assertEquals("idle", seat("queued").displayTurnState)
        assertEquals("dispatched", seat("assigned").displayTurnState)
        assertEquals("dispatched", seat("requeued").displayTurnState)
    }

    @Test
    fun `claimed reflects verified step activity and never invents a percentage`() {
        assertEquals("accepted", seat("claimed").displayTurnState)
        assertEquals("running", seat("claimed", "\"current_step\":\"compile\"").displayTurnState)
        assertNull(seat("claimed").verifiedProgressPercent)
        assertNull(seat("claimed", "\"steps_total\":0,\"steps_done\":0").verifiedProgressPercent)
    }

    @Test
    fun `valid step counts alone determine display percentage`() {
        assertEquals(62, seat("claimed", "\"steps_total\":8,\"steps_done\":5").verifiedProgressPercent)
        assertNull(seat("claimed", "\"steps_total\":4,\"steps_done\":5").verifiedProgressPercent)
    }

    private fun seat(status: String, extra: String = ""): SupervisorSeat {
        val task = """{"task_id":"t1","status":"$status"${if (extra.isNotEmpty()) ",$extra" else ""}}"""
        return SupervisorSeatJson.parseSeats(JSONObject("""{"seats":[{"seat_id":"s1","current_task":$task}]}""")).single()
    }
}
