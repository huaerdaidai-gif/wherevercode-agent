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

    @Test
    fun `by-task list shows claimed reviewing queued deduped without current task`() {
        val root = JSONObject(
            """{"cards":[{"agent_id":"s1","current_task":null,"tasks":[
            {"task_id":"c1","title":"在办","state":"claimed","assignee_id":"s0","assignee":"exec1","display_assignee_id":"s1","round":3,"updated_minutes_ago":11,"stalled":true,"stalled_minutes":11},
            {"task_id":"r1","title":"待审","state":"reviewing","assignee_id":"s1","round":2,"updated_minutes_ago":7,"stalled":false,"stalled_minutes":0},
            {"task_id":"q1","title":"排队","state":"queued","assignee_id":"s1","round":1,"updated_minutes_ago":2,"stalled":false,"stalled_minutes":0},
            {"task_id":"c1","title":"重复","state":"claimed","round":3}]}]}""",
        )
        val tasks = SupervisorSeatJson.parseSeats(root).single().tasks
        assertEquals(listOf("c1", "r1", "q1"), tasks.map { it.id })
        assertEquals(3, tasks[0].round)
        assertEquals(true, tasks[0].taskStalled)
        assertEquals(11, tasks[0].taskStalledMinutes)
        assertEquals("exec1", tasks[0].assigneeName)
        assertEquals("s1", tasks[0].assigneeId)
        assertEquals("claimed · exec1 · round 3 · 11 分钟前更新 · 停摆 11 分钟", tasks[0].supervisionLine())
    }

    private fun seat(status: String, extra: String = ""): SupervisorSeat {
        val task = """{"task_id":"t1","state":"$status"}"""
        val turn = if (extra.isEmpty()) "{}" else "{$extra}"
        return SupervisorSeatJson.parseSeats(JSONObject("""{"cards":[{"agent_id":"s1","current_task":$task,"turn":$turn}]}""")).single()
    }
}
