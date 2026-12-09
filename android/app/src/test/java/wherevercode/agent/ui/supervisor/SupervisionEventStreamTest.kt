package wherevercode.agent.ui.supervisor

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class SupervisionEventStreamTest {

    @Test
    fun buildStreamUrlDerivesEventsEndpointAndQueryParams() {
        assertEquals(
            "https://platform.example.com/api/open/v1/supervision/events",
            SupervisionEventStreamClient.buildStreamUrl("https://platform.example.com/api/open/v1/mcp"),
        )
        assertEquals(
            "https://platform.example.com/api/open/v1/supervision/events?after_seq=42",
            SupervisionEventStreamClient.buildStreamUrl(
                mcpEndpoint = "https://platform.example.com/api/open/v1/mcp",
                afterSeq = 42L,
            ),
        )
        assertEquals(
            "http://192.168.1.7:18744/api/open/v1/supervision/events?after_seq=9&project_id=proj+a",
            SupervisionEventStreamClient.buildStreamUrl(
                mcpEndpoint = "http://192.168.1.7:18744/api/open/v1/mcp",
                afterSeq = 9L,
                projectId = "proj a",
            ),
        )
        assertTrue(SupervisionEventStreamClient.isLocalOnlyEndpoint(""))
        assertTrue(SupervisionEventStreamClient.isLocalOnlyEndpoint("https://example.invalid/api/open/v1/mcp"))
        assertFalse(SupervisionEventStreamClient.isLocalOnlyEndpoint("https://platform.example.com/api/open/v1/mcp"))
    }

    @Test
    fun sseParserParsesSnapshotIncrementsAndHeartbeat() {
        val parser = SupervisionSseParser()
        assertNull(parser.feedLine(": comment line"))
        assertNull(parser.feedLine("id: 12"))
        assertNull(parser.feedLine("event: snapshot"))
        assertNull(
            parser.feedLine(
                """data: {"v":1,"type":"snapshot","seq":12,"snapshot":{"authorized":true,"next_after_seq":12}}""",
            ),
        )
        val snap = parser.feedLine("")
        assertNotNull(snap)
        assertEquals(SupervisionStreamEventType.SNAPSHOT, snap!!.type)
        assertEquals(12L, snap.seq)
        assertTrue(snap.authorized)
        assertTrue(snap.type.shouldRefreshSnapshot)

        // Task increment with CRLF
        assertNull(parser.feedLine("id: 13\r"))
        assertNull(parser.feedLine("event: task.progress\r"))
        assertNull(parser.feedLine("""data: {"v":1,"type":"task.progress","seq":13,"subject_id":"task-abc"}""" + "\r"))
        val progress = parser.feedLine("\r")
        assertNotNull(progress)
        assertEquals(SupervisionStreamEventType.TASK_PROGRESS, progress!!.type)
        assertEquals(13L, progress.seq)
        assertEquals("task-abc", progress.subjectId)
        assertTrue(progress.type.shouldRefreshSnapshot)

        // Heartbeat does not trigger snapshot refresh
        assertNull(parser.feedLine("id: 13"))
        assertNull(parser.feedLine("event: heartbeat"))
        assertNull(parser.feedLine("""data: {"v":1,"type":"heartbeat","seq":13}"""))
        val beat = parser.feedLine("")
        assertNotNull(beat)
        assertEquals(SupervisionStreamEventType.HEARTBEAT, beat!!.type)
        assertFalse(beat.type.shouldRefreshSnapshot)

        // Malformed payload is skipped safely
        assertNull(parser.feedLine("data: not-json"))
        assertNull(parser.feedLine(""))
    }

    @Test
    fun controllerTransitionsLiveOnSnapshotAndRefreshesOnIncrementsOnly() = runTest {
        val streamChannel = Channel<SupervisionStreamSignal>(Channel.UNLIMITED)
        var snapshotCalls = 0
        var workingCount = 1
        val observedAfterSeqs = mutableListOf<Long>()

        val provider = object : SupervisorDataProvider {
            override suspend fun loadSnapshot(): SupervisorSnapshot {
                snapshotCalls += 1
                return SupervisorSnapshot(
                    seats = listOf(
                        SupervisorSeat(
                            id = "seat-1",
                            name = "AGY",
                            presenceState = "online",
                            lastActionAt = 1_000.0,
                            currentTask = SupervisorCurrentTask(
                                id = "t1",
                                title = "Task",
                                status = "claimed",
                                claimedAt = 900.0,
                                leaseExpiresAt = 5_000.0,
                                lastProgressAt = 1_000.0,
                            ),
                            queuedCount = 0,
                        ),
                    ),
                    summary = SupervisorSummary(totalSeats = 1, workingTasks = workingCount),
                )
            }

            override fun observeSupervisionEvents(afterSeq: Long, projectId: String?): Flow<SupervisionStreamSignal> {
                observedAfterSeqs.add(afterSeq)
                return streamChannel.receiveAsFlow()
            }
        }

        val states = mutableListOf<SupervisorUiState>()
        val controller = SupervisorRealtimeController(
            provider = provider,
            scope = backgroundScope,
            onStateChange = { states.add(it) },
            pollIntervalMs = 30_000L,
            reconnectDelaysMs = listOf(1_000L, 2_000L),
            eventRefreshDebounceMs = 0L,
        )

        controller.setVisible(true)
        runCurrent()
        // Before snapshot frame arrives, never pretend to be LIVE
        assertEquals(SupervisorConnectionState.CONNECTING, controller.currentState.connectionState)
        assertEquals(listOf(0L), observedAfterSeqs)
        assertEquals(1, snapshotCalls)

        // Snapshot frame transitions to LIVE and aligns full snapshot
        streamChannel.send(
            SupervisionStreamSignal.Event(
                SupervisionStreamEvent(type = SupervisionStreamEventType.SNAPSHOT, seq = 10L),
            ),
        )
        runCurrent()
        assertEquals(SupervisorConnectionState.LIVE, controller.currentState.connectionState)
        assertEquals("实时", controller.currentState.connectionState.label)
        assertEquals(10L, controller.currentCursor)
        assertEquals(2, snapshotCalls)

        // Heartbeat keeps LIVE and does not trigger extra snapshot fetch
        streamChannel.send(
            SupervisionStreamSignal.Event(
                SupervisionStreamEvent(type = SupervisionStreamEventType.HEARTBEAT, seq = 10L),
            ),
        )
        runCurrent()
        assertEquals(SupervisorConnectionState.LIVE, controller.currentState.connectionState)
        assertEquals(2, snapshotCalls)

        // Incremental event refreshes snapshot & updates summary counts
        workingCount = 2
        streamChannel.send(
            SupervisionStreamSignal.Event(
                SupervisionStreamEvent(
                    type = SupervisionStreamEventType.SUPERVISION_COUNTS,
                    seq = 11L,
                    subjectId = "*",
                ),
            ),
        )
        runCurrent()
        assertEquals(3, snapshotCalls)
        assertEquals(2, controller.currentState.summary.workingTasks)
        assertEquals(11L, controller.currentCursor)

        // Page invisible -> disconnects immediately and preserves cursor
        controller.setVisible(false)
        runCurrent()
        assertEquals(SupervisorConnectionState.DISCONNECTED, controller.currentState.connectionState)
        assertEquals(11L, controller.currentCursor)

        // Page visible again -> resumes with after_seq = 11
        controller.setVisible(true)
        runCurrent()
        assertEquals(listOf(0L, 11L), observedAfterSeqs)
        controller.dispose()
    }

    @Test
    fun controllerFallsBackToPollingOnDisconnectAndReconnectsWithCursor() = runTest {
        val channels = ArrayDeque<Channel<SupervisionStreamSignal>>()
        val ch1 = Channel<SupervisionStreamSignal>(Channel.UNLIMITED)
        val ch2 = Channel<SupervisionStreamSignal>(Channel.UNLIMITED)
        channels.add(ch1)
        channels.add(ch2)

        var snapshotCalls = 0
        val observedAfterSeqs = mutableListOf<Long>()

        val provider = object : SupervisorDataProvider {
            override suspend fun loadSnapshot(): SupervisorSnapshot {
                snapshotCalls += 1
                return SupervisorSnapshot(seats = emptyList(), summary = SupervisorSummary(totalSeats = 1))
            }

            override fun observeSupervisionEvents(afterSeq: Long, projectId: String?): Flow<SupervisionStreamSignal> {
                observedAfterSeqs.add(afterSeq)
                return channels.removeFirst().receiveAsFlow()
            }
        }

        val controller = SupervisorRealtimeController(
            provider = provider,
            scope = backgroundScope,
            onStateChange = {},
            pollIntervalMs = 5_000L,
            reconnectDelaysMs = listOf(10_000L),
            eventRefreshDebounceMs = 0L,
        )

        controller.setVisible(true)
        runCurrent()
        ch1.send(
            SupervisionStreamSignal.Event(
                SupervisionStreamEvent(type = SupervisionStreamEventType.SNAPSHOT, seq = 25L),
            ),
        )
        runCurrent()
        assertEquals(SupervisorConnectionState.LIVE, controller.currentState.connectionState)
        val callsAfterConnect = snapshotCalls

        // Stream drops -> honest fallback state + polling while waiting to reconnect
        ch1.send(SupervisionStreamSignal.Closed(SupervisionStreamCloseReason.DISCONNECTED))
        runCurrent()
        assertEquals(SupervisorConnectionState.FALLBACK_DISCONNECTED, controller.currentState.connectionState)
        assertEquals("已断线回退", controller.currentState.connectionState.label)
        assertFalse(controller.currentState.connectionState.isLive)

        // Fallback polling fires at 5s before 10s reconnect
        advanceTimeBy(5_001L)
        runCurrent()
        assertEquals(callsAfterConnect + 1, snapshotCalls)

        // Reconnect fires at 10s with after_seq=25
        advanceTimeBy(5_000L)
        runCurrent()
        assertEquals(listOf(0L, 25L), observedAfterSeqs)

        ch2.send(
            SupervisionStreamSignal.Event(
                SupervisionStreamEvent(type = SupervisionStreamEventType.SNAPSHOT, seq = 28L),
            ),
        )
        runCurrent()
        assertEquals(SupervisorConnectionState.LIVE, controller.currentState.connectionState)
        assertEquals(28L, controller.currentCursor)
        controller.dispose()
    }

    @Test
    fun controllerFallsBackWithoutReconnectLoopWhenStreamUnsupported() = runTest {
        var snapshotCalls = 0
        var subscribeCalls = 0
        val provider = object : SupervisorDataProvider {
            override suspend fun loadSnapshot(): SupervisorSnapshot {
                snapshotCalls += 1
                return SupervisorSnapshot(seats = emptyList(), summary = SupervisorSummary(totalSeats = 1))
            }

            override fun observeSupervisionEvents(afterSeq: Long, projectId: String?): Flow<SupervisionStreamSignal>? {
                subscribeCalls += 1
                return null
            }
        }

        val controller = SupervisorRealtimeController(
            provider = provider,
            scope = backgroundScope,
            onStateChange = {},
            pollIntervalMs = 5_000L,
            reconnectDelaysMs = listOf(1_000L),
            eventRefreshDebounceMs = 0L,
        )

        controller.setVisible(true)
        runCurrent()
        assertEquals(SupervisorConnectionState.FALLBACK_UNSUPPORTED, controller.currentState.connectionState)
        assertEquals("已断线回退", controller.currentState.connectionState.label)
        assertEquals(1, subscribeCalls)
        assertEquals(1, snapshotCalls)

        advanceTimeBy(11_000L)
        runCurrent()
        assertEquals(1, subscribeCalls) // No reconnect spam
        assertEquals(3, snapshotCalls)  // Fallback polling continues every 5s

        // Invisible stops fallback polling
        controller.setVisible(false)
        runCurrent()
        advanceTimeBy(20_000L)
        runCurrent()
        assertEquals(3, snapshotCalls)
        controller.dispose()
    }

    @Test
    fun controllerPropagatesSnapshotSourceModeToUiState() = runTest {
        assertEquals(
            SupervisorSourceMode.LOCAL,
            SupervisorSeatJson.parseSourceMode(JSONObject().put("sourceMode", "local")),
        )
        assertEquals(
            SupervisorSourceMode.PLATFORM,
            SupervisorSeatJson.parseSourceMode(JSONObject().put("source_mode", "platform")),
        )

        var mode = SupervisorSourceMode.LOCAL
        var shouldThrow = false
        val provider = object : SupervisorDataProvider {
            override suspend fun loadSnapshot(): SupervisorSnapshot {
                if (shouldThrow) throw IllegalStateException("network down")
                return SupervisorSnapshot(
                    seats = emptyList(),
                    summary = SupervisorSummary(totalSeats = 1),
                    sourceMode = mode,
                )
            }
        }

        val controller = SupervisorRealtimeController(
            provider = provider,
            scope = backgroundScope,
            onStateChange = {},
            pollIntervalMs = 30_000L,
            reconnectDelaysMs = listOf(1_000L),
            eventRefreshDebounceMs = 0L,
        )

        controller.setVisible(true)
        runCurrent()
        assertEquals(SupervisorSourceMode.LOCAL, controller.currentState.sourceMode)
        assertEquals("本地模式 · 仅本机任务库（未连平台）", controller.currentState.sourceMode.label)

        mode = SupervisorSourceMode.PLATFORM
        controller.manualRefresh()
        runCurrent()
        assertEquals(SupervisorSourceMode.PLATFORM, controller.currentState.sourceMode)
        assertEquals("平台连接", controller.currentState.sourceMode.label)

        mode = SupervisorSourceMode.LOCAL
        controller.manualRefresh()
        runCurrent()
        assertEquals(SupervisorSourceMode.LOCAL, controller.currentState.sourceMode)

        shouldThrow = true
        controller.manualRefresh()
        runCurrent()
        assertEquals(SupervisorSourceMode.PLATFORM, controller.currentState.sourceMode)
        assertEquals("network down", controller.currentState.errorText)
        controller.dispose()
    }

    @Test
    fun buildStreamUrlSupportsDetailAndToolSeq() {
        assertEquals(
            "https://platform.example.com/api/open/v1/supervision/events?after_seq=10&detail=1&after_tool_seq=7",
            SupervisionEventStreamClient.buildStreamUrl(
                mcpEndpoint = "https://platform.example.com/api/open/v1/mcp",
                afterSeq = 10L,
                detail = true,
                afterToolSeq = 7L,
            ),
        )
    }

    @Test
    fun sseParserParsesDetailSnapshotProgressAndToolCallFeed() = runTest {
        val parser = SupervisionSseParser()
        val snapJson = """{"v":1,"type":"snapshot","seq":20,"detail":true,"next_after_tool_seq":5,"snapshot":{"authorized":true,"next_after_seq":20},"recent_stream_events":[{"v":1,"type":"tool.call","seq":20,"tool_seq":5,"subject_id":"agy","agent_id":"agy","agent_name":"AGY","tool_name":"github_read_file","summary":"调用 github_read_file · server/platform.py","at":1700000001}]}"""
        assertNull(parser.feedLine("event: snapshot"))
        assertNull(parser.feedLine("data: $snapJson"))
        val snap = parser.feedLine("")
        assertNotNull(snap)
        assertEquals(5L, snap!!.nextAfterToolSeq)
        assertEquals(1, snap.recentEvents.size)
        assertEquals("github_read_file", snap.recentEvents.first().toolName)

        val toolJson = """{"v":1,"type":"tool.call","seq":20,"tool_seq":6,"subject_id":"agy","agent_id":"agy","agent_name":"AGY","tool_name":"report_progress","task_id":"t-1","summary":"调用 report_progress · 任务 t-1","at":1700000002}"""
        assertNull(parser.feedLine("event: tool.call"))
        assertNull(parser.feedLine("data: $toolJson"))
        val toolEv = parser.feedLine("")
        assertNotNull(toolEv)
        assertEquals(SupervisionStreamEventType.TOOL_CALL, toolEv!!.type)
        assertEquals(6L, toolEv.toolSeq)
        assertFalse(toolEv.type.shouldRefreshSnapshot)
        assertTrue(toolEv.type.isLiveFeedEvent)

        val streamChannel = Channel<SupervisionStreamSignal>(Channel.UNLIMITED)
        var snapshotCalls = 0
        val provider = object : SupervisorDataProvider {
            override suspend fun loadSnapshot(): SupervisorSnapshot {
                snapshotCalls += 1
                return SupervisorSnapshot(seats = emptyList(), summary = SupervisorSummary())
            }

            override fun observeSupervisionEvents(afterSeq: Long, projectId: String?): Flow<SupervisionStreamSignal> =
                streamChannel.receiveAsFlow()
        }
        val controller = SupervisorRealtimeController(
            provider = provider,
            scope = backgroundScope,
            onStateChange = {},
            eventRefreshDebounceMs = 0L,
        )
        controller.setVisible(true)
        runCurrent()
        streamChannel.trySend(SupervisionStreamSignal.Event(snap))
        runCurrent()
        val callsAfterSnap = snapshotCalls
        assertEquals(1, controller.currentState.liveFeed.size)
        assertEquals("github_read_file", controller.currentState.seatLiveActivity["agy"]?.toolName)

        streamChannel.trySend(SupervisionStreamSignal.Event(toolEv))
        runCurrent()
        assertEquals(callsAfterSnap, snapshotCalls)
        assertEquals(2, controller.currentState.liveFeed.size)
        assertEquals("report_progress", controller.currentState.seatLiveActivity["agy"]?.toolName)
        controller.dispose()
    }

    @Test
    fun seatModelsHonestlyReportCloudSeatWithoutReports() {
        val root = JSONObject(
            """
            {
              "cards": [
                {
                  "agent_id": "cloud-1",
                  "name": "云席A",
                  "presence": {"last_action_at": 1700000000},
                  "current_task": {"task_id": "t-1", "title": "云端任务", "state": "claimed"},
                  "queued_count": 0,
                  "report_status": "no_report"
                },
                {
                  "agent_id": "dev-1",
                  "name": "本地席B",
                  "presence": {"last_action_at": 1700000010, "last_tool": "github_read_file"},
                  "current_task": {"task_id": "t-2", "title": "流升级", "state": "claimed", "latest_progress_text": "正在写双端实时流水"},
                  "queued_count": 1,
                  "activity_summary": "正在写双端实时流水",
                  "report_status": "reporting"
                }
              ]
            }
            """.trimIndent(),
        )
        val seats = SupervisorSeatJson.parseSeats(root)
        assertEquals(2, seats.size)
        val silent = seats[0]
        assertNull(silent.liveDoingText())
        assertTrue(silent.isUnreported())

        val active = seats[1]
        assertEquals("正在写双端实时流水", active.liveDoingText())
        assertFalse(active.isUnreported())
    }
}
