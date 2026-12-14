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

    @Test
    fun `reads the confirmed nested turn and device group contract`() {
        val root = JSONObject(
            """{"cards":[{"agent_id":"s1","name":"seat","current_task":{"task_id":"t1","title":"test","state":"claimed","claimed_at":90,"lease_expires_at":200,"last_progress_at":99},"queued_count":0,"stalled":false,"seconds_since_progress":1,"lease_expiring":false,"turn":{"state":"running","stage":"tests","device_id":"d1","device_name":"Hand","steps_total":2,"steps_done":1,"current_step":"test","message":"halfway","last_activity_at":100,"last_report_at":101,"stale":false,"paused":false,"online":true,"healthy":true,"agent_kind":"cli","task_id":"t1","percent":99}}],"device_groups":[{"device_id":"d1","device_name":"Hand","online":true,"healthy":true,"agent_count":2,"active_agent_count":1,"last_report_at":101,"stale":false,"agents":[{"agent_id":"s1","state":"running","stage":"tests","device_id":"d1","device_name":"Hand","steps_total":2,"steps_done":1,"current_step":"test","message":"halfway","last_activity_at":100,"last_report_at":101,"stale":false,"paused":false,"online":true,"healthy":true,"agent_kind":"cli","task_id":"t1"}]}]}""",
        )
        val seat = SupervisorSeatJson.parseSeats(root).single()
        val group = SupervisorSeatJson.parseDeviceGroups(root).single()
        assertEquals("running", seat.displayTurnState)
        assertEquals("d1", seat.deviceId)
        assertEquals("test", seat.currentStep)
        assertEquals("halfway", seat.progressMessage)
        assertEquals(50, seat.verifiedProgressPercent)
        assertEquals(2, group.agentCount)
        assertEquals(1, group.activeAgentCount)
        assertEquals("t1", seat.turnTaskId)
        assertEquals("s1", group.agents.single().id)
        assertEquals(50, kotlin.math.round(100.0 * group.agents.single().stepsDone!! / group.agents.single().stepsTotal!!).toInt())
    }

    @Test
    fun `does not combine uncontracted top level counts with turn fields`() {
        val root = JSONObject(
            """{"cards":[{"agent_id":"s1","steps_total":8,"turn":{"state":"running","stage":"tests","device_id":"d1","steps_done":5,"percent":99,"last_activity_at":120,"current_step":"suite","message":"5 of 8"}}]}""",
        )
        val seat = SupervisorSeatJson.parseSeats(root).single()
        assertEquals("running", seat.displayTurnState)
        assertEquals("tests", seat.displayStage)
        assertEquals("d1", seat.deviceId)
        assertEquals("suite", seat.currentStep)
        assertEquals("5 of 8", seat.progressMessage)
        assertNull(seat.verifiedProgressPercent)
    }

    @Test
    fun `maps wherevercode and local task states to read only round states`() {
        assertEquals("review_ready", seat("submitted").displayTurnState)
        assertEquals("reviewing", seat("review").displayTurnState)
        assertEquals("approved", seat("approved").displayTurnState)
        assertEquals("completed", seat("done").displayTurnState)
        assertEquals("waiting_blocked", seat("blocked").displayTurnState)
        assertEquals("failed", seat("failed").displayTurnState)
        assertEquals("cancelled", seat("cancelled").displayTurnState)
    }

    private fun seat(status: String, extra: String = ""): SupervisorSeat {
        val task = """{"task_id":"t1","state":"$status"}"""
        val turn = if (extra.isEmpty()) "{}" else "{$extra}"
        return SupervisorSeatJson.parseSeats(JSONObject("""{"cards":[{"agent_id":"s1","current_task":$task,"turn":$turn}]}""")).single()
    }
}
