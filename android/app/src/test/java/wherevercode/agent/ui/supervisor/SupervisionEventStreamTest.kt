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
import org.junit.After
import org.junit.Before
import org.junit.Test
import wherevercode.agent.core.agent.PlatformHttpException

/** 含监督增量缓存回归：种子不整页 load、有效空快照覆盖、失败保留、游标/liveFeed 回写重建续接。 */
@OptIn(ExperimentalCoroutinesApi::class)
class SupervisionEventStreamTest {
    @Before fun clearCache() { SupervisorSnapshotCache.clearForTest() }
    @After fun clearCacheAfter() { SupervisorSnapshotCache.clearForTest() }

    @Test
    fun controllerSeedsFromCacheWithoutFullReload() = runTest {
        SupervisorSnapshotCache.lastState = SupervisorUiState(
            seats = listOf(SupervisorSeat(id = "seat-1", name = "AGY", presenceState = "online", lastActionAt = 1_000.0, currentTask = null, queuedCount = 0)),
            summary = SupervisorSummary(totalSeats = 1),
        )
        SupervisorSnapshotCache.lastSeq = 42L
        SupervisorSnapshotCache.lastToolSeq = 7L
        var snapshotCalls = 0
        val provider = object : SupervisorDataProvider {
            override suspend fun loadSnapshot(): SupervisorSnapshot {
                snapshotCalls += 1
                return SupervisorSnapshot(seats = emptyList(), summary = SupervisorSummary())
            }
        }
        val controller = SupervisorRealtimeController(provider = provider, scope = backgroundScope, onStateChange = {})
        assertEquals(1, controller.currentState.seats.size)
        assertFalse(controller.currentState.isLoading)
        assertEquals(42L, controller.currentCursor)
        // 种子构造不触发整页 load。
        assertEquals(0, snapshotCalls)
    }

    @Test
    fun validEmptySnapshotOverwritesCacheAndFailureRetainsIt() = runTest {
        SupervisorSnapshotCache.lastState = SupervisorUiState(
            seats = listOf(SupervisorSeat(id = "seat-1", name = "AGY", presenceState = "online", lastActionAt = 1_000.0, currentTask = null, queuedCount = 0)),
            summary = SupervisorSummary(totalSeats = 1),
        )
        SupervisorSnapshotCache.lastSeq = 42L
        var snapshotCalls = 0
        var failNext = false
        val provider = object : SupervisorDataProvider {
            override suspend fun loadSnapshot(): SupervisorSnapshot {
                snapshotCalls += 1
                if (failNext) throw RuntimeException("boom")
                return SupervisorSnapshot(seats = emptyList(), summary = SupervisorSummary())
            }
        }
        val controller = SupervisorRealtimeController(
            provider = provider, scope = backgroundScope, onStateChange = {},
            eventRefreshDebounceMs = 0L,
        )
        controller.setVisible(true)
        runCurrent()
        // 合法空快照是有效成功：覆盖旧缓存（含游标同步），不显示过期席位。
        assertEquals(1, snapshotCalls)
        assertTrue(controller.currentState.seats.isEmpty())
        assertFalse(controller.currentState.isLoading)
        assertNotNull(SupervisorSnapshotCache.lastState)
        assertTrue(SupervisorSnapshotCache.lastState!!.seats.isEmpty())
        assertEquals(42L, SupervisorSnapshotCache.lastSeq)

        // 增量刷新失败：保留上次有效（空）快照与缓存，只报错误。
        failNext = true
        controller.manualRefresh()
        runCurrent()
        assertEquals(2, snapshotCalls)
        assertTrue(controller.currentState.seats.isEmpty())
        assertEquals("boom", controller.currentState.errorText)
        assertTrue(SupervisorSnapshotCache.lastState!!.seats.isEmpty())
        controller.setVisible(false)
        runCurrent()

        // 重建以有效空快照种子启动：非 loading、不触发整页 load、游标续接。
        val rebuilt = SupervisorRealtimeController(
            provider = provider, scope = backgroundScope, onStateChange = {},
            eventRefreshDebounceMs = 0L,
        )
        assertTrue(rebuilt.currentState.seats.isEmpty())
        assertFalse(rebuilt.currentState.isLoading)
        assertEquals(42L, rebuilt.currentCursor)
        assertEquals(2, snapshotCalls)
        rebuilt.dispose()
    }

    @Test
    fun eventCursorsAndLiveFeedPersistAndRebuildResumes() = runTest {
        val seat = SupervisorSeat(id = "seat-1", name = "AGY", presenceState = "online", lastActionAt = 1_000.0, currentTask = null, queuedCount = 0)
        SupervisorSnapshotCache.lastState = SupervisorUiState(
            seats = listOf(seat),
            summary = SupervisorSummary(totalSeats = 1),
        )
        SupervisorSnapshotCache.lastSeq = 10L
        SupervisorSnapshotCache.lastToolSeq = 5L
        val streamChannel = Channel<SupervisionStreamSignal>(Channel.UNLIMITED)
        var snapshotCalls = 0
        val observedAfterSeqs = mutableListOf<Long>()
        val provider = object : SupervisorDataProvider {
            override suspend fun loadSnapshot(): SupervisorSnapshot {
                snapshotCalls += 1
                return SupervisorSnapshot(seats = listOf(seat), summary = SupervisorSummary(totalSeats = 1))
            }

            override fun observeSupervisionEvents(afterSeq: Long, projectId: String?): Flow<SupervisionStreamSignal> {
                observedAfterSeqs.add(afterSeq)
                return streamChannel.receiveAsFlow()
            }
        }
        val controller = SupervisorRealtimeController(
            provider = provider, scope = backgroundScope, onStateChange = {},
            eventRefreshDebounceMs = 0L,
        )
        controller.setVisible(true)
        runCurrent()
        assertEquals(listOf(10L), observedAfterSeqs)
        assertEquals(1, snapshotCalls)

        // 事件流推进 seq/toolSeq 并产生 liveFeed：三者都回写缓存。
        streamChannel.send(
            SupervisionStreamSignal.Event(
                SupervisionStreamEvent(
                    type = SupervisionStreamEventType.TASK_PROGRESS,
                    seq = 11L,
                    toolSeq = 7L,
                    nextAfterToolSeq = 9L,
                    agentId = "seat-1",
                    summary = "推进中",
                ),
            ),
        )
        runCurrent()
        assertEquals(11L, SupervisorSnapshotCache.lastSeq)
        assertEquals(9L, SupervisorSnapshotCache.lastToolSeq)
        assertTrue(SupervisorSnapshotCache.lastState!!.liveFeed.any { it.summary == "推进中" })

        // 心跳只推进游标：不拉快照，但游标仍回写。
        val callsBeforeHeartbeat = snapshotCalls
        streamChannel.send(
            SupervisionStreamSignal.Event(
                SupervisionStreamEvent(
                    type = SupervisionStreamEventType.HEARTBEAT,
                    seq = 12L,
                    toolSeq = 10L,
                ),
            ),
        )
        runCurrent()
        assertEquals(callsBeforeHeartbeat, snapshotCalls)
        assertEquals(12L, SupervisorSnapshotCache.lastSeq)
        assertEquals(10L, SupervisorSnapshotCache.lastToolSeq)
        controller.setVisible(false)
        runCurrent()

        // 重建：快照/liveFeed/游标种子续接，构造不整页 load，可见时以新游标订阅。
        val rebuilt = SupervisorRealtimeController(
            provider = provider, scope = backgroundScope, onStateChange = {},
            eventRefreshDebounceMs = 0L,
        )
        assertEquals(1, rebuilt.currentState.seats.size)
        assertFalse(rebuilt.currentState.isLoading)
        assertEquals(12L, rebuilt.currentCursor)
        assertTrue(rebuilt.currentState.liveFeed.any { it.summary == "推进中" })
        assertEquals(callsBeforeHeartbeat, snapshotCalls)
        rebuilt.setVisible(true)
        runCurrent()
        assertEquals(12L, observedAfterSeqs.last())
        rebuilt.dispose()
    }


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
        // 合法空快照是有效快照：增量失败保留上次快照（含 sourceMode），只报错误不清空。
        assertEquals(SupervisorSourceMode.LOCAL, controller.currentState.sourceMode)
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

    @Test
    fun rateLimitPolicyDetects429AndComputesBackoffWithRetryAfter() {
        val http429 = PlatformHttpException(429, "平台返回 HTTP 429：Too Many Requests", retryAfterMs = 15_000L)
        val detected = SupervisionRateLimitPolicy.detectRateLimit(http429)
        assertNotNull(detected)
        assertEquals(15_000L, detected!!.retryAfterMs)

        val fallbackMsg = IllegalStateException("平台返回 HTTP 429（rate_limited），retry-after: 12")
        val detectedMsg = SupervisionRateLimitPolicy.detectRateLimit(fallbackMsg)
        assertNotNull(detectedMsg)
        assertEquals(12_000L, detectedMsg!!.retryAfterMs)

        assertNull(SupervisionRateLimitPolicy.detectRateLimit(PlatformHttpException(500, "平台返回 HTTP 500")))
        assertNull(SupervisionRateLimitPolicy.detectRateLimit(IllegalStateException("network down")))

        assertEquals(5_000L, SupervisionRateLimitPolicy.nextBackoffMs(attempt = 0))
        assertEquals(10_000L, SupervisionRateLimitPolicy.nextBackoffMs(attempt = 1))
        assertEquals(20_000L, SupervisionRateLimitPolicy.nextBackoffMs(attempt = 2))
        assertEquals(40_000L, SupervisionRateLimitPolicy.nextBackoffMs(attempt = 3))
        assertEquals(60_000L, SupervisionRateLimitPolicy.nextBackoffMs(attempt = 4))
        assertEquals(60_000L, SupervisionRateLimitPolicy.nextBackoffMs(attempt = 10))
        // Retry-After overrides shorter base backoff and clamps at 120s
        assertEquals(15_000L, SupervisionRateLimitPolicy.nextBackoffMs(attempt = 0, retryAfterMs = 15_000L))
        assertEquals(120_000L, SupervisionRateLimitPolicy.nextBackoffMs(attempt = 0, retryAfterMs = 999_000L))
    }

    @Test
    fun controllerSilentlyRetriesOn429WithExponentialBackoffAndPreservesSnapshot() = runTest {
        var callCount = 0
        var mode = "ok"
        var workingTasks = 1
        val provider = object : SupervisorDataProvider {
            override suspend fun loadSnapshot(): SupervisorSnapshot {
                callCount += 1
                when (mode) {
                    "429" -> throw PlatformHttpException(429, "平台返回 HTTP 429：rate_limited")
                    "429_retry_after" -> throw PlatformHttpException(429, "平台返回 HTTP 429", retryAfterMs = 7_000L)
                }
                return SupervisorSnapshot(
                    seats = listOf(
                        SupervisorSeat(
                            id = "seat-1",
                            name = "AGY",
                            presenceState = "online",
                            lastActionAt = 1_000.0,
                            currentTask = null,
                            queuedCount = 0,
                        ),
                    ),
                    summary = SupervisorSummary(totalSeats = 1, workingTasks = workingTasks),
                )
            }
        }

        val controller = SupervisorRealtimeController(
            provider = provider,
            scope = backgroundScope,
            onStateChange = {},
            pollIntervalMs = 2_000L,
            reconnectDelaysMs = listOf(1_000L),
            eventRefreshDebounceMs = 0L,
            rateLimitBackoffDelaysMs = listOf(5_000L, 10_000L, 20_000L),
            clockMs = { testScheduler.currentTime },
        )

        // Initial load succeeds
        controller.setVisible(true)
        runCurrent()
        assertEquals(1, callCount)
        assertEquals(1, controller.currentState.seats.size)
        assertNull(controller.currentState.errorText)

        // Next poll hits 429 -> preserve snapshot, no red error, backoff 5s
        mode = "429"
        advanceTimeBy(2_001L)
        runCurrent()
        assertEquals(2, callCount)
        assertEquals(1, controller.currentState.seats.size)
        assertNull(controller.currentState.errorText)
        assertFalse(controller.currentState.isLoading)
        assertEquals(1, controller.currentRateLimitAttempt)

        // During 5s cooldown, 2s fallback polls are suppressed (no extra calls)
        advanceTimeBy(4_000L)
        runCurrent()
        assertEquals(2, callCount)

        // At 5s mark, silent retry fires; hit 429 again -> backoff escalates to 10s
        advanceTimeBy(1_001L)
        runCurrent()
        assertEquals(3, callCount)
        assertEquals(2, controller.currentRateLimitAttempt)
        assertEquals(1, controller.currentState.seats.size)
        assertNull(controller.currentState.errorText)

        // During 10s cooldown, still suppressed
        advanceTimeBy(9_000L)
        runCurrent()
        assertEquals(3, callCount)

        // Recover at 10s mark -> updates snapshot and resets backoff counter
        mode = "ok"
        workingTasks = 3
        advanceTimeBy(1_001L)
        runCurrent()
        assertEquals(4, callCount)
        assertEquals(0, controller.currentRateLimitAttempt)
        assertEquals(3, controller.currentState.summary.workingTasks)
        assertNull(controller.currentState.errorText)

        // Leaving page cancels any pending silent retry
        mode = "429_retry_after"
        controller.manualRefresh()
        runCurrent()
        assertEquals(5, callCount)
        assertEquals(1, controller.currentRateLimitAttempt)
        controller.setVisible(false)
        advanceTimeBy(30_000L)
        runCurrent()
        assertEquals(5, callCount)
        controller.dispose()
    }

    @Test
    fun controllerBacksOffStreamReconnectOnSse429AndThrottlesBurstEvents() = runTest {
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
            pollIntervalMs = 45_000L,
            reconnectDelaysMs = listOf(1_000L),
            eventRefreshDebounceMs = 1_500L,
            minAutoRefreshIntervalMs = 5_000L,
            rateLimitBackoffDelaysMs = listOf(8_000L, 16_000L),
            clockMs = { testScheduler.currentTime },
        )

        controller.setVisible(true)
        runCurrent()
        assertEquals(1, snapshotCalls)

        // Snapshot + burst of incremental events within 5s should coalesce into one delayed refresh
        ch1.send(SupervisionStreamSignal.Event(SupervisionStreamEvent(type = SupervisionStreamEventType.SNAPSHOT, seq = 5L)))
        ch1.send(SupervisionStreamSignal.Event(SupervisionStreamEvent(type = SupervisionStreamEventType.TASK_PROGRESS, seq = 6L)))
        ch1.send(SupervisionStreamSignal.Event(SupervisionStreamEvent(type = SupervisionStreamEventType.TASK_PROGRESS, seq = 7L)))
        runCurrent()
        assertEquals(1, snapshotCalls) // Throttled until 5s min interval

        advanceTimeBy(5_001L)
        runCurrent()
        assertEquals(2, snapshotCalls) // Coalesced into a single refresh

        // SSE 429 with Retry-After=12s delays reconnect past normal 1s reconnect delay
        ch1.send(SupervisionStreamSignal.Closed(SupervisionStreamCloseReason.RATE_LIMITED, retryAfterMs = 12_000L))
        runCurrent()
        assertEquals(SupervisorConnectionState.FALLBACK_DISCONNECTED, controller.currentState.connectionState)
        assertEquals(1, controller.currentRateLimitAttempt)

        advanceTimeBy(11_000L)
        runCurrent()
        assertEquals(listOf(0L), observedAfterSeqs) // Still backing off

        advanceTimeBy(1_001L)
        runCurrent()
        assertEquals(listOf(0L, 7L), observedAfterSeqs) // Reconnected after Retry-After with cursor 7
        controller.dispose()
    }
}
