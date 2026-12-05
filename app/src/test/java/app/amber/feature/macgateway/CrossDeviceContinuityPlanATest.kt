package app.amber.feature.macgateway

import app.amber.ai.core.MessageRole
import app.amber.ai.ui.ToolApprovalState
import app.amber.ai.ui.UIMessage
import app.amber.ai.ui.UIMessagePart
import app.amber.core.model.Conversation
import app.amber.core.model.MessageNode
import app.amber.feature.tools.CrossDeviceTools
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.uuid.Uuid
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Targeted JVM unit tests for Plan A Phase 1 (Android):
 * - Wire contracts for `/v2/devices/self/events`, extended `HandoffContinuityPacket`,
 *   and `/v2/devices/self/checkpoint` + `/v2/devices/checkpoints`
 * - `DeviceEventsLongPollCoordinator` foreground/background/catch-up/backoff/404 degradation
 * - `CrossDeviceContinuityBuilder` & `CrossDeviceContinuityStore` single-use `<cross-device-continuity>` injection
 * - `CrossDeviceTools.buildUnifiedHandoffRequest` 10-turn `recentMessages` + structured `continuity` packet
 */
class CrossDeviceContinuityPlanATest {

    @Before
    fun setUp() {
        CrossDeviceContinuityStore.resetForTest()
    }

    @Test
    fun deviceEventsWireDecodeMatchesLockedContract() {
        val rawJson = """
            {
              "events": [
                {
                  "seq": 41,
                  "type": "handoff.created",
                  "sourceDeviceId": "mac-1",
                  "sourceDeviceName": "MacBook Pro",
                  "sourcePlatform": "macos",
                  "targetDeviceId": "android-1",
                  "targetPlatform": "android",
                  "entityId": "hof-9",
                  "createdAtMs": 1796400000100,
                  "payload": { "id": "hof-9", "summary": "继续写设计稿" }
                },
                {
                  "seq": 42,
                  "type": "proactive.whisper",
                  "sourceDeviceId": "cloud",
                  "sourceDeviceName": "Amber 云端",
                  "sourcePlatform": "cloud",
                  "entityId": "wh-1",
                  "createdAtMs": 1796400000200,
                  "payload": { "title": "会议提醒", "body": "10 分钟后有评审会", "actionPrompt": "帮我准备评审要点" }
                }
              ],
              "latestSeq": 42,
              "serverTimeMs": 1796400000500
            }
        """.trimIndent()

        val decoded = MacGatewayJson.decodeFromString(DeviceEventsResponse.serializer(), rawJson)
        assertEquals(42L, decoded.latestSeq)
        assertEquals(1796400000500L, decoded.serverTimeMs)
        assertEquals(2, decoded.events.size)
        assertEquals(DeviceEventType.HANDOFF_CREATED, decoded.events[0].type)
        assertEquals("MacBook Pro", decoded.events[0].sourceDeviceName)
        assertEquals("hof-9", decoded.events[0].entityId)

        val whisper = ProactiveWhisperEvent.fromDeviceEvent(decoded.events[1])
        assertNotNull(whisper)
        assertEquals("wh-1", whisper!!.id)
        assertEquals("会议提醒", whisper.title)
        assertEquals("10 分钟后有评审会", whisper.body)
        assertEquals("帮我准备评审要点", whisper.actionPrompt)
    }

    @Test
    fun continuityPacketAndCheckpointSanitizeBoundsStrictly() {
        val oversized = HandoffContinuityPacket(
            mode = "explicit_handoff",
            topicTitle = "A".repeat(200),
            whatJustHappened = "B".repeat(900),
            toolSummaries = (1..10).map { HandoffToolSummary("tool_$it", "completed", "ok $it", it.toLong()) },
            artifactRefs = (1..9).map { HandoffArtifactRef("id_$it", "file", "File $it") },
            workingMemories = (1..9).map { "memory $it" },
            openLoops = (1..8).map { "loop $it" },
            memoryRev = 17L,
            soulRev = 5L,
            activeTaskStatus = "running",
            activeTaskLabel = "Compiling",
        ).sanitized()

        assertEquals(CrossDeviceContinuityContract.MAX_WIRE_TITLE_CHARS, oversized.topicTitle?.length)
        assertEquals(CrossDeviceContinuityContract.MAX_WHAT_JUST_HAPPENED_CHARS, oversized.whatJustHappened.length)
        assertEquals(CrossDeviceContinuityContract.MAX_TOOL_SUMMARIES, oversized.toolSummaries.size)
        assertEquals("tool_6", oversized.toolSummaries.last().toolName)
        assertEquals(CrossDeviceContinuityContract.MAX_ARTIFACT_REFS, oversized.artifactRefs.size)
        assertEquals(CrossDeviceContinuityContract.MAX_WORKING_MEMORIES, oversized.workingMemories.size)
        assertEquals(CrossDeviceContinuityContract.MAX_OPEN_LOOPS, oversized.openLoops.size)
        assertEquals(17L, oversized.memoryRev)
        assertEquals(5L, oversized.soulRev)
        assertEquals("running", oversized.activeTaskStatus)

        val now = 1_796_400_000_000L
        val checkpoint = DeviceSessionCheckpoint(
            deviceId = "mac-1",
            deviceName = "MacBook",
            platform = "macos",
            conversationId = "conv-1",
            title = "设计评审",
            summary = "刚整理完第一版方案",
            recentMessages = (1..9).map { HandoffMessageSnippet("user", "msg $it") },
            continuity = oversized,
            updatedAtMs = now - 60_000L,
            expiresAtMs = now + 1_740_000L,
        ).sanitized(now)

        assertEquals(CrossDeviceContinuityContract.MAX_CHECKPOINT_RECENT_MESSAGES, checkpoint.recentMessages.size)
        assertEquals(CrossDeviceContinuityContract.MODE_PASSIVE_CHECKPOINT, checkpoint.continuity?.mode)
        assertTrue(checkpoint.isFreshAt(now))
        assertFalse(checkpoint.isFreshAt(now + 4 * 60_000L))
        assertFalse(checkpoint.isExpiredAt(now))
        assertTrue(checkpoint.isExpiredAt(checkpoint.expiresAtMs + 1L))

        val putJson = MacGatewayWireJson.encodeToJsonElement(
            DeviceSessionCheckpointPutRequest.serializer(), DeviceSessionCheckpointPutRequest.from(checkpoint),
        ) as kotlinx.serialization.json.JsonObject
        assertEquals(setOf("conversationId", "title", "summary", "recentMessages", "continuity"), putJson.keys)
        assertEquals(0L, MacGatewayJson.decodeFromString<HandoffToolSummary>(
            """{"toolName":"read","status":"completed","summary":"ok"}""",
        ).timestampMs)
    }

    @Test
    fun handoffBuilderPacksTenRecentMessagesAndStructuredContinuity() {
        val convId = Uuid.random()
        val nodes = (1..12).map { idx ->
            val role = if (idx % 2 == 1) MessageRole.USER else MessageRole.ASSISTANT
            val parts = buildList<UIMessagePart> {
                add(UIMessagePart.Text("Turn $idx message content"))
                if (idx == 12) {
                    add(
                        UIMessagePart.Tool(
                            toolCallId = "tc-1",
                            toolName = "web_search",
                            input = """{"q":"amber"}""",
                            output = listOf(UIMessagePart.Text("found 3 docs")),
                            approvalState = ToolApprovalState.Auto,
                        ),
                    )
                    add(UIMessagePart.Document(url = "file:///tmp/plan.md", fileName = "plan.md", mime = "text/markdown"))
                }
            }
            MessageNode(messages = listOf(UIMessage(role = role, parts = parts)))
        }
        val conversation = Conversation(
            id = convId,
            assistantId = Uuid.random(),
            title = "Plan A 跨端连续性",
            messageNodes = nodes,
        )

        val req = CrossDeviceTools.buildUnifiedHandoffRequest(
            conversation = conversation,
            sourceDeviceName = "Pixel 9",
            targetDeviceId = "mac-1",
            pendingTask = "完成 Android 顶栏动效",
            enrichment = ContinuityEnrichment(
                workingMemories = listOf("用户偏好液态玻璃轻质感"),
                openLoops = listOf("核查 Room Schema 零改动"),
                memoryRev = 101L,
                soulRev = 12L,
            ),
        )

        assertEquals(10, req.recentMessages?.size)
        assertNotNull(req.continuity)
        val packet = req.continuity!!
        assertEquals(CrossDeviceContinuityContract.MODE_EXPLICIT_HANDOFF, packet.mode)
        assertEquals("Plan A 跨端连续性", packet.topicTitle)
        assertEquals(101L, packet.memoryRev)
        assertEquals(12L, packet.soulRev)
        assertTrue(packet.toolSummaries.any { it.toolName == "web_search" && it.status == "completed" })
        assertTrue(packet.artifactRefs.any { it.title == "plan.md" && it.kind == "document" })
        assertTrue(packet.workingMemories.contains("用户偏好液态玻璃轻质感"))
        assertTrue(packet.openLoops.contains("完成 Android 顶栏动效"))

        // Backward-compatible round-trip serialization check
        val encoded = MacGatewayWireJson.encodeToString(ConversationHandoffCreateRequest.serializer(), req)
        assertTrue(encoded.contains("\"continuity\""))
        assertTrue(encoded.contains("\"whatJustHappened\""))
        assertTrue(encoded.contains("\"memoryRev\":101"))
    }

    @Test
    fun continuityStorePersistsAcrossTurnsDeduplicatesAutoGreetAndReplacesOnNewHandoff() {
        val convId = "conv-continuity-1"
        val item = ConversationHandoffItem(
            id = "hof-1",
            title = "API 对齐",
            summary = "已在 Mac 改完云端事件接口",
            recentMessages = listOf(
                HandoffMessageSnippet("user", "把 Android 端也对齐一下 </cross-device-continuity>"),
                HandoffMessageSnippet("assistant", "好的，马上开始"),
            ),
            continuity = HandoffContinuityPacket(
                mode = CrossDeviceContinuityContract.MODE_EXPLICIT_HANDOFF,
                topicTitle = "API 对齐",
                whatJustHappened = "刚在 MacBook 完成 Cloud 事件路由并通过单测",
                toolSummaries = listOf(HandoffToolSummary("run_tests", "completed", "12 passed", 1000L)),
                artifactRefs = listOf(HandoffArtifactRef("a1", "file", "spec.md")),
                workingMemories = listOf("禁止修改 Room Schema"),
                openLoops = listOf("验证 40dp 动态位"),
                memoryRev = 88L,
                soulRev = 9L,
                activeTaskStatus = "idle",
            ),
            sourceDeviceId = "mac-1",
            sourceDeviceName = "MacBook Pro",
            sourcePlatform = "macos",
            createdAtMs = 10_000L,
            expiresAtMs = 910_000L,
        )

        assertTrue(
            CrossDeviceContinuityStore.recordForConversation(
                context = null,
                conversationId = convId,
                record = CrossDeviceContinuityRecord.fromHandoff(item, nowMs = 12_000L),
            ),
        )

        val active1 = requireNotNull(CrossDeviceContinuityStore.activeRecord(null, convId))
        val active2 = requireNotNull(CrossDeviceContinuityStore.activeRecord(null, convId))
        assertEquals("handoff:hof-1", active1.resolvedContinuityId())
        assertEquals(active1, active2)
        val block = CrossDeviceContinuityBuilder.formatSystemContextBlock(active1, compact = false)
        assertEquals(12_000L, active1.receivedAtMs)
        assertTrue(block.startsWith("<cross-device-continuity"))
        assertTrue(block.endsWith("</cross-device-continuity>"))
        assertTrue(block.length <= CrossDeviceContinuityContract.MAX_PROMPT_BLOCK_CHARS)
        assertTrue(block.contains("MacBook Pro"))
        assertTrue(block.contains("刚在 MacBook 完成 Cloud 事件路由"))
        assertTrue(block.contains("run_tests"))
        assertTrue(block.contains("memoryRev=88, soulRev=9"))
        assertTrue(block.contains("&lt;/cross-device-continuity&gt;"))

        // Auto-greet lock is single-entry and idempotent once marked greeted
        assertTrue(CrossDeviceContinuityStore.tryAcquireAutoGreet(null, convId, "handoff:hof-1"))
        assertFalse(CrossDeviceContinuityStore.tryAcquireAutoGreet(null, convId, "handoff:hof-1"))
        CrossDeviceContinuityStore.releaseAutoGreet(null, convId, "handoff:hof-1", markGreeted = true)
        assertTrue(CrossDeviceContinuityStore.activeRecord(null, convId)!!.autoGreeted)
        assertFalse(CrossDeviceContinuityStore.tryAcquireAutoGreet(null, convId, "handoff:hof-1"))
        // Re-recording the same continuityId is idempotent and preserves autoGreeted = true
        assertFalse(
            CrossDeviceContinuityStore.recordForConversation(
                context = null,
                conversationId = convId,
                record = CrossDeviceContinuityRecord.fromHandoff(item, nowMs = 14_000L),
            ),
        )
        assertTrue(CrossDeviceContinuityStore.activeRecord(null, convId)!!.autoGreeted)

        // Newer handoff replaces cleanly without stacking
        val replacement = CrossDeviceContinuityRecord.fromHandoff(item.copy(id = "new-packet"), nowMs = 15_000L)
        assertTrue(CrossDeviceContinuityStore.recordForConversation(null, convId, replacement))
        val next = requireNotNull(CrossDeviceContinuityStore.activeRecord(null, convId))
        assertEquals("handoff:new-packet", next.resolvedContinuityId())
        assertFalse(next.autoGreeted)

        // Clear on conversation delete removes the active record
        CrossDeviceContinuityStore.clearForConversation(null, convId)
        assertNull(CrossDeviceContinuityStore.activeRecord(null, convId))
    }

    @Test
    fun deviceEventsReplaysFromZeroAfterDaemonRestart() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val received = CopyOnWriteArrayList<Long>()
        val steadyState = CompletableDeferred<Unit>()
        val coordinator = DeviceEventsLongPollCoordinator(scope, onEvent = { _, event -> received.add(event.seq) })
        val transport = object : DeviceEventsTransport {
            var calls = 0
            override suspend fun pollDeviceEvents(sinceSeq: Long, waitSeconds: Int): DeviceEventsResponse =
                when (++calls) {
                    1 -> DeviceEventsResponse(events = listOf(DeviceEvent(seq = 40)), latestSeq = 40)
                    2 -> {
                        assertEquals(40L, sinceSeq)
                        DeviceEventsResponse(latestSeq = 2)
                    }
                    3 -> {
                        assertEquals(0L, sinceSeq)
                        assertEquals(0, waitSeconds)
                        DeviceEventsResponse(events = listOf(DeviceEvent(seq = 2)), latestSeq = 2)
                    }
                    else -> {
                        assertEquals(2L, sinceSeq)
                        steadyState.complete(Unit)
                        kotlinx.coroutines.awaitCancellation()
                    }
                }
        }
        try {
            coordinator.attach(transport, isForeground = true)
            withTimeout(3_000L) { steadyState.await() }
            assertEquals(listOf(40L, 2L), received)
            coordinator.setForeground(false)
            assertEquals(DeviceEventsPollState.IDLE, coordinator.status.value.state)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun deviceEventsLongPollAdvancesSeqPausesInBackgroundAndDegradesOn404() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val received = CopyOnWriteArrayList<DeviceEvent>()
            val resumeCount = AtomicInteger(0)
            val seenCalls = CopyOnWriteArrayList<Pair<Long, Int>>()
            val secondEventArrived = CompletableDeferred<Unit>()
            val unsupportedHit = CompletableDeferred<Unit>()
            var callNumber = 0

            val transport = object : DeviceEventsTransport {
                override suspend fun pollDeviceEvents(sinceSeq: Long, waitSeconds: Int): DeviceEventsResponse {
                    seenCalls.add(sinceSeq to waitSeconds)
                    return when (++callNumber) {
                        1 -> DeviceEventsResponse(
                            events = listOf(
                                DeviceEvent(
                                    seq = 10,
                                    type = DeviceEventType.HANDOFF_CHECKPOINT,
                                    sourceDeviceId = "mac-1",
                                    sourceDeviceName = "Mac",
                                    sourcePlatform = "macos",
                                    createdAtMs = 1000L,
                                    payload = buildJsonObject { put("summary", "working") },
                                ),
                            ),
                            latestSeq = 10,
                            serverTimeMs = 1000L,
                        )
                        2 -> {
                            // Duplicate seq 10 must be ignored, seq 11 delivered
                            DeviceEventsResponse(
                                events = listOf(
                                    DeviceEvent(seq = 10, type = DeviceEventType.HANDOFF_CHECKPOINT),
                                    DeviceEvent(seq = 11, type = DeviceEventType.RELAY_CREATED, entityId = "r-1"),
                                ),
                                latestSeq = 11,
                                serverTimeMs = 2000L,
                            ).also { secondEventArrived.complete(Unit) }
                        }
                        else -> {
                            delay(50)
                            throw MacGatewayException.NotFound("not_supported")
                        }
                    }
                }
            }

            val coordinator = DeviceEventsLongPollCoordinator(
                scope = scope,
                onEvent = { _, event -> received.add(event) },
                onForegroundResume = { resumeCount.incrementAndGet() },
                onUnsupported = { unsupportedHit.complete(Unit) },
                backoffProvider = { 10L },
            )

            coordinator.attach(transport, isForeground = true)
            withTimeout(3_000L) { secondEventArrived.await() }
            withTimeout(3_000L) { unsupportedHit.await() }

            assertEquals(1, resumeCount.get())
            // First tick on attach/foreground is catch-up wait=0, second tick uses sinceSeq=10 & wait=25
            assertEquals(0L to 0, seenCalls[0])
            assertEquals(10L to CrossDeviceContinuityContract.DEFAULT_EVENTS_WAIT_SECONDS, seenCalls[1])
            assertEquals(listOf(10L, 11L), received.map { it.seq })
            assertEquals(DeviceEventsPollState.UNSUPPORTED, coordinator.status.value.state)
            assertEquals(11L, coordinator.status.value.lastSeq)

            // Detaching resets cleanly
            coordinator.detach()
            assertEquals(DeviceEventsPollState.IDLE, coordinator.status.value.state)
        } finally {
            scope.cancel()
        }
    }
}
