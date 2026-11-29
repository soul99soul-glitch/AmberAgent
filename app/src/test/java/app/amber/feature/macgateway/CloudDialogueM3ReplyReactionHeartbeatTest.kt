package app.amber.feature.macgateway

import app.amber.ai.core.MessageRole
import app.amber.ai.ui.DEFAULT_CLOUD_ORIGIN_LEDGER_ID
import app.amber.ai.ui.LOCAL_ORIGIN_LEDGER_ID
import app.amber.ai.ui.MESSAGE_REACTION_ACTOR_AGENT
import app.amber.ai.ui.MESSAGE_REACTION_ACTOR_USER
import app.amber.ai.ui.MessageOriginRef
import app.amber.ai.ui.MessageReactionState
import app.amber.ai.ui.MessageReplyTo
import app.amber.ai.ui.UIMessage
import app.amber.ai.ui.UIMessageAnnotation
import app.amber.ai.ui.UIMessagePart
import app.amber.core.model.toMessageNode
import app.amber.core.utils.JsonInstant
import app.amber.feature.ui.pages.chat.ChatReplyDraft
import app.amber.feature.ui.pages.chat.ReplySendGuardResult
import app.amber.feature.ui.pages.chat.canOfferBubbleReaction
import app.amber.feature.ui.pages.chat.canOfferQuoteReply
import app.amber.feature.ui.pages.chat.evaluateReplySendGuard
import app.amber.feature.ui.pages.chat.findLoadedReplyTargetNode
import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

class CloudDialogueM3ReplyReactionHeartbeatTest {
    private val wireJson = Json { ignoreUnknownKeys = true }

    @Test
    fun legacyMessageJsonDecodesInPlaceAndNewOptionalFieldsRoundTripWithoutNewAnnotationSubtypes() {
        val msgId = Uuid.random()
        val legacyRoomJson = """
            [
              {
                "id": "$msgId",
                "role": "assistant",
                "parts": [{"type": "text", "text": "旧版本落盘消息"}],
                "annotations": [{"type": "dialogue_host_source", "host": "cloud"}],
                "createdAt": "2026-11-29T10:00:00",
                "unknownFutureField": {"nested": 123}
              }
            ]
        """.trimIndent()

        val decodedLegacy = JsonInstant.decodeFromString<List<UIMessage>>(legacyRoomJson)
        assertEquals(1, decodedLegacy.size)
        val legacyMsg = decodedLegacy.single()
        assertEquals(msgId, legacyMsg.id)
        assertNull(legacyMsg.originRef)
        assertNull(legacyMsg.replyTo)
        assertTrue(legacyMsg.reactions.isEmpty())
        assertEquals(1, legacyMsg.annotations.size)
        assertTrue(legacyMsg.annotations.single() is UIMessageAnnotation.DialogueHostSource)

        val origin = MessageOriginRef("conv-1", DEFAULT_CLOUD_ORIGIN_LEDGER_ID, "evt-10")
        val reply = MessageReplyTo(
            conversationId = "conv-1",
            originLedgerId = DEFAULT_CLOUD_ORIGIN_LEDGER_ID,
            eventId = "evt-9",
            role = "user",
            preview = "交付日期改了吗？",
            unavailable = false,
        )
        val enriched = legacyMsg.copy(
            originRef = origin,
            replyTo = reply,
            reactions = mapOf(
                MESSAGE_REACTION_ACTOR_USER to MessageReactionState("👍", seq = 12L, updatedAtMs = 1000L, sourceLedgerId = DEFAULT_CLOUD_ORIGIN_LEDGER_ID),
                MESSAGE_REACTION_ACTOR_AGENT to MessageReactionState("🫶", seq = 13L, updatedAtMs = 2000L, sourceLedgerId = DEFAULT_CLOUD_ORIGIN_LEDGER_ID),
            ),
        )
        val serialized = JsonInstant.encodeToString(listOf(enriched))
        val roundTripped = JsonInstant.decodeFromString<List<UIMessage>>(serialized).single()
        assertEquals(origin, roundTripped.originRef)
        assertEquals(reply, roundTripped.replyTo)
        assertEquals(enriched.reactions, roundTripped.reactions)
        assertEquals(1, roundTripped.annotations.size)
    }

    @Test
    fun featureHeaderNegotiationComputesIntersectionAndDegradesCleanlyOnOldServer() = runBlocking {
        var echoedFeaturesHeader: String? = "reply-ref-v1,reaction-v1,future-v9"
        val observedRequestFeatureHeaders = CopyOnWriteArrayList<String?>()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            observedRequestFeatureHeaders += exchange.requestHeaders.getFirst(CloudDialogueContract.FEATURES_HEADER)
            val bytes = """{"items":[],"nextCursor":0,"schemaVersion":1}""".toByteArray()
            exchange.responseHeaders.add("Content-Type", "application/json")
            echoedFeaturesHeader?.let { exchange.responseHeaders.add(CloudDialogueContract.FEATURES_HEADER, it) }
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.start()
        try {
            val client = MacGatewayClient(listOf("127.0.0.1"), server.address.port, "fp", "tok", scheme = "http")
            var latestUi = CloudDialogueUiState()
            val coordinator = CloudDialogueCoordinator(
                clientProvider = { client },
                timelineSink = CloudDialogueTimelineSink.NoOp,
                persistState = {},
                onStateChanged = { latestUi = it },
            )
            coordinator.restore(true, MacGatewayConnection("gw", "cloud", listOf("127.0.0.1"), server.address.port, "fp", "dev"), null)

            // 1. Modern server echoing both + unknown future token -> exact client intersection.
            coordinator.pollOnce(reportFailure = true)
            assertEquals(CloudDialogueContract.CLIENT_SUPPORTED_FEATURES_HEADER, observedRequestFeatureHeaders.last())
            assertEquals(setOf("reply-ref-v1", "reaction-v1"), latestUi.negotiatedFeatures)
            assertTrue(latestUi.supportsReplyRef)
            assertTrue(latestUi.supportsReaction)

            // 2. M2a server echoing only reply-ref-v1 -> reaction disabled.
            echoedFeaturesHeader = "reply-ref-v1"
            coordinator.pollOnce(reportFailure = true)
            assertTrue(latestUi.supportsReplyRef)
            assertFalse(latestUi.supportsReaction)

            // 3. Old server omitting X-Amber-Dialogue-Features -> both hidden/disabled.
            echoedFeaturesHeader = null
            coordinator.pollOnce(reportFailure = true)
            assertEquals(emptySet<String>(), latestUi.negotiatedFeatures)
            assertFalse(latestUi.supportsReplyRef)
            assertFalse(latestUi.supportsReaction)
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun quoteSendUploadsOnlyThreeCanonicalIdsAndAlignsPendingBubbleOnAckAndEcho() = runBlocking {
        val convId = Uuid.random().toString()
        val reqId = Uuid.random().toString()
        val capturedBodies = CopyOnWriteArrayList<String>()
        var eventsResponse = """{"items":[],"nextCursor":0,"schemaVersion":1}"""
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            val body = exchange.requestBody.bufferedReader().readText()
            if (exchange.requestMethod == "POST") capturedBodies += body
            val payload = when {
                exchange.requestMethod == "POST" && exchange.requestURI.path == "/v2/dialogue/messages" ->
                    """{"eventId":"evt-ack-42","requestId":"$reqId","topicId":"topic-1","workItemIds":[],"state":"received","conversationId":"$convId","originLedgerId":"cloud-main","schemaVersion":1}"""
                exchange.requestMethod == "GET" && exchange.requestURI.path == "/v2/dialogue/events" ->
                    eventsResponse
                else -> """{"eventId":"evt-ack-42","requestId":"$reqId","topicId":"topic-1","workItemIds":[],"state":"consumed","conversationId":"$convId","schemaVersion":1}"""
            }
            val bytes = payload.toByteArray()
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.responseHeaders.add(CloudDialogueContract.FEATURES_HEADER, "reply-ref-v1,reaction-v1")
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.start()
        try {
            val sink = InMemoryM3TimelineSink()
            val client = MacGatewayClient(listOf("127.0.0.1"), server.address.port, "fp", "tok", scheme = "http")
            val coordinator = CloudDialogueCoordinator(
                clientProvider = { client },
                timelineSink = sink,
                persistState = {},
                persistCoalesceWindowMs = 0L,
            )
            coordinator.restore(true, MacGatewayConnection("gw", "cloud", listOf("127.0.0.1"), server.address.port, "fp", "dev"), null)

            val replyDraft = MessageReplyTo(
                conversationId = convId,
                originLedgerId = "cloud-main",
                eventId = "evt-orig-7",
                role = "assistant",
                preview = "不应该被上传的原消息正文预览",
            )
            coordinator.sendMessage(
                conversationId = convId,
                text = "确认一下这个日期",
                requestId = reqId,
                replyTo = replyDraft,
            )

            // Verify HTTP POST payload contains ONLY the 3 canonical IDs inside replyTo.
            val postObj = wireJson.parseToJsonElement(capturedBodies.single()).jsonObject
            val replyObj = postObj["replyTo"]?.jsonObject
            assertNotNull(replyObj)
            assertEquals(setOf("conversationId", "originLedgerId", "eventId"), replyObj!!.keys)
            assertEquals(convId, replyObj["conversationId"]?.jsonPrimitive?.content)
            assertEquals("cloud-main", replyObj["originLedgerId"]?.jsonPrimitive?.content)
            assertEquals("evt-orig-7", replyObj["eventId"]?.jsonPrimitive?.content)

            // Verify ACK aligned the pending local bubble strictly by localMessageId.
            assertEquals(1, sink.messages.size)
            val alignedAfterAck = sink.messages.single()
            assertEquals(reqId, alignedAfterAck.id.toString())
            assertEquals(MessageOriginRef(convId, "cloud-main", "evt-ack-42"), alignedAfterAck.originRef)

            // Inbound user_message echo updates authoritative server preview without duplicating bubble.
            eventsResponse = """
                {
                  "items": [
                    {
                      "seq": 5,
                      "id": "evt-ack-42",
                      "kind": "user_message",
                      "role": "user",
                      "text": "确认一下这个日期",
                      "topicId": "topic-1",
                      "conversationId": "$convId",
                      "originLedgerId": "cloud-main",
                      "causedByRequestId": "$reqId",
                      "replyTo": {
                        "conversationId": "$convId",
                        "originLedgerId": "cloud-main",
                        "eventId": "evt-orig-7",
                        "role": "assistant",
                        "preview": "服务端脱敏预览"
                      }
                    }
                  ],
                  "nextCursor": 5,
                  "schemaVersion": 1
                }
            """.trimIndent()
            coordinator.pollOnce(reportFailure = true)

            assertEquals(1, sink.messages.size)
            val afterEcho = sink.messages.single()
            assertEquals("服务端脱敏预览", afterEcho.replyTo?.preview)
            assertEquals(MessageOriginRef(convId, "cloud-main", "evt-ack-42"), afterEcho.originRef)
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun foldedReactionBeforeTargetAppearsDualLedgerIsolationAndNoAnimationOnReplay() = runBlocking {
        val convId = Uuid.random().toString()
        val pages = ArrayDeque<String>()
        // Page 1: reaction arrives BEFORE target bubble is loaded, plus a reaction for a second ledger with same eventId!
        pages.add(
            """
            {
              "items": [
                {
                  "seq": 10,
                  "id": "rx-1",
                  "kind": "message_reaction",
                  "role": "system",
                  "text": "",
                  "conversationId": "$convId",
                  "originLedgerId": "cloud-main",
                  "reaction": {
                    "target": {"conversationId": "$convId", "originLedgerId": "cloud-main", "eventId": "evt-shared"},
                    "actor": "agent",
                    "emoji": "🫶",
                    "updatedAtMs": 5000
                  }
                },
                {
                  "seq": 11,
                  "id": "rx-2",
                  "kind": "message_reaction",
                  "role": "system",
                  "text": "",
                  "conversationId": "$convId",
                  "originLedgerId": "mac-ledger-2",
                  "reaction": {
                    "target": {"conversationId": "$convId", "originLedgerId": "mac-ledger-2", "eventId": "evt-shared"},
                    "actor": "agent",
                    "emoji": "🎉",
                    "updatedAtMs": 6000
                  }
                }
              ],
              "nextCursor": 11,
              "schemaVersion": 1
            }
            """.trimIndent(),
        )
        // Page 2: both ledgers' messages with identical eventId="evt-shared" arrive later.
        pages.add(
            """
            {
              "items": [
                {
                  "seq": 12,
                  "id": "evt-shared",
                  "kind": "assistant_reply",
                  "role": "assistant",
                  "text": "来自云账本的回复",
                  "topicId": "t-1",
                  "conversationId": "$convId",
                  "originLedgerId": "cloud-main"
                },
                {
                  "seq": 13,
                  "id": "evt-shared-mac-wrap",
                  "kind": "assistant_reply",
                  "role": "assistant",
                  "text": "占位",
                  "topicId": "t-2",
                  "conversationId": "$convId",
                  "originLedgerId": "mac-ledger-2"
                }
              ],
              "nextCursor": 13,
              "schemaVersion": 1
            }
            """.trimIndent(),
        )
        // Page 3: live reaction arrives on already-loaded cloud-main message -> triggers live animation key.
        pages.add(
            """
            {
              "items": [
                {
                  "seq": 14,
                  "id": "rx-live-3",
                  "kind": "message_reaction",
                  "role": "system",
                  "text": "",
                  "conversationId": "$convId",
                  "originLedgerId": "cloud-main",
                  "reaction": {
                    "target": {"conversationId": "$convId", "originLedgerId": "cloud-main", "eventId": "evt-shared"},
                    "actor": "user",
                    "emoji": "❤️",
                    "updatedAtMs": 7000
                  }
                }
              ],
              "nextCursor": 14,
              "schemaVersion": 1
            }
            """.trimIndent(),
        )

        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            val payload = if (pages.isEmpty()) """{"items":[],"nextCursor":14,"schemaVersion":1}""" else pages.removeFirst()
            val bytes = payload.toByteArray()
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.responseHeaders.add(CloudDialogueContract.FEATURES_HEADER, "reply-ref-v1,reaction-v1")
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.start()
        try {
            val sink = InMemoryM3TimelineSink()
            var persistedSnapshot: CloudDialoguePersistedState? = null
            var soulCalls = 0
            var memoryCalls = 0
            var latestUi = CloudDialogueUiState()
            val client = MacGatewayClient(listOf("127.0.0.1"), server.address.port, "fp", "tok", scheme = "http")
            val coordinator = CloudDialogueCoordinator(
                clientProvider = { client },
                timelineSink = sink,
                persistState = { persistedSnapshot = it },
                onStateChanged = { latestUi = it },
                onSoulRevision = { _, _ -> soulCalls++ },
                onMemoryRev = { _, _ -> memoryCalls++ },
                persistCoalesceWindowMs = 0L,
            )
            val conn = MacGatewayConnection("gw", "cloud", listOf("127.0.0.1"), server.address.port, "fp", "dev")
            coordinator.restore(true, conn, null)

            // Page 1: reaction-only page creates NO bubbles, triggers NO soul/memory, durably persists folded reactions with cursor.
            coordinator.pollOnce(reportFailure = true)
            assertTrue(sink.messages.isEmpty())
            assertEquals(0, soulCalls)
            assertEquals(0, memoryCalls)
            assertEquals(11L, persistedSnapshot?.cursor)
            assertEquals(2, persistedSnapshot?.foldedReactions?.size)

            // Also simulate a second ledger message with the exact same eventId="evt-shared" arriving directly via sink + reconcile.
            val macMsg = UIMessage(
                role = MessageRole.ASSISTANT,
                parts = listOf(UIMessagePart.Text("来自 Mac 账本的同形 ID 消息")),
                originRef = MessageOriginRef(convId, "mac-ledger-2", "evt-shared"),
            )
            sink.messages += macMsg
            coordinator.reconcileLoadedConversation(convId)

            // Page 2: cloud-main evt-shared arrives -> auto-attaches its folded 🫶 without cross-contaminating mac-ledger-2's 🎉.
            coordinator.pollOnce(reportFailure = true)
            val cloudBubble = sink.messages.first { it.originRef == MessageOriginRef(convId, "cloud-main", "evt-shared") }
            val macBubble = sink.messages.first { it.originRef == MessageOriginRef(convId, "mac-ledger-2", "evt-shared") }
            assertEquals("🫶", cloudBubble.reactions[MESSAGE_REACTION_ACTOR_AGENT]?.emoji)
            assertEquals("🎉", macBubble.reactions[MESSAGE_REACTION_ACTOR_AGENT]?.emoji)

            // findLoadedReplyTargetNode must isolate the two ledgers with identical eventId.
            val nodes = sink.messages.map { it.toMessageNode() }
            assertEquals(
                cloudBubble.id,
                findLoadedReplyTargetNode(nodes, MessageReplyTo(convId, "cloud-main", "evt-shared"))?.currentMessage?.id,
            )
            assertEquals(
                macBubble.id,
                findLoadedReplyTargetNode(nodes, MessageReplyTo(convId, "mac-ledger-2", "evt-shared"))?.currentMessage?.id,
            )

            // Page 3: live visible reaction triggers animation key.
            coordinator.pollOnce(reportFailure = true)
            val expectedLiveKey = "$convId|cloud-main|evt-shared|user|14"
            assertTrue(expectedLiveKey in latestUi.recentlyAnimatedReactionKeys)
            assertEquals("❤️", sink.messages.first { it.id == cloudBubble.id }.reactions[MESSAGE_REACTION_ACTOR_USER]?.emoji)

            // Cold restore from persisted state preserves folded reactions & clears animation keys (no history replay animation).
            val restored = CloudDialogueCoordinator(
                clientProvider = { client },
                timelineSink = sink,
                persistState = {},
                onStateChanged = { latestUi = it },
            )
            restored.restore(true, conn, persistedSnapshot)
            assertTrue(latestUi.recentlyAnimatedReactionKeys.isEmpty())
            assertEquals(3, restored.persistedStateSnapshotForTest().foldedReactions.size)
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun putReactionHandlesReplayUnchangedWithdrawStaleSeqAnd409ConflictConvergence() = runBlocking {
        val convId = Uuid.random().toString()
        val target = MessageOriginRef(convId, "cloud-main", "evt-99")
        val putBodies = CopyOnWriteArrayList<String>()
        var putStep = 0
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            val body = exchange.requestBody.bufferedReader().readText()
            if (exchange.requestMethod == "PUT") {
                putBodies += body
                putStep++
                val (status, resp) = when (putStep) {
                    1 -> 200 to """{"actor":"user","emoji":"👍","seq":5,"updatedAtMs":1000,"replayed":false,"unchanged":false,"reactionEventId":"rx-put-1"}"""
                    2 -> 200 to """{"actor":"user","emoji":"👍","seq":5,"updatedAtMs":1000,"replayed":true,"unchanged":true,"reactionEventId":"rx-put-1"}"""
                    3 -> 200 to """{"actor":"user","emoji":null,"seq":8,"updatedAtMs":2000,"replayed":false,"unchanged":false,"reactionEventId":"rx-put-2"}"""
                    else -> 409 to """{"error":"reaction_conflict","current":{"actor":"user","emoji":"❤️","seq":11,"updatedAtMs":3000}}"""
                }
                val bytes = resp.toByteArray()
                exchange.responseHeaders.add("Content-Type", "application/json")
                exchange.responseHeaders.add(CloudDialogueContract.FEATURES_HEADER, "reply-ref-v1,reaction-v1")
                exchange.sendResponseHeaders(status, bytes.size.toLong())
                exchange.responseBody.use { it.write(bytes) }
            } else {
                // Stale seq=6 event from same ledger arriving AFTER withdrawal at seq=8 must be ignored.
                val resp = """
                    {
                      "items": [
                        {
                          "seq": 6,
                          "id": "rx-stale-old",
                          "kind": "message_reaction",
                          "role": "system",
                          "text": "",
                          "conversationId": "$convId",
                          "originLedgerId": "cloud-main",
                          "reaction": {
                            "target": {"conversationId": "$convId", "originLedgerId": "cloud-main", "eventId": "evt-99"},
                            "actor": "user",
                            "emoji": "🎉",
                            "updatedAtMs": 1500
                          }
                        }
                      ],
                      "nextCursor": 6,
                      "schemaVersion": 1
                    }
                """.trimIndent()
                val bytes = resp.toByteArray()
                exchange.responseHeaders.add("Content-Type", "application/json")
                exchange.responseHeaders.add(CloudDialogueContract.FEATURES_HEADER, "reply-ref-v1,reaction-v1")
                exchange.sendResponseHeaders(200, bytes.size.toLong())
                exchange.responseBody.use { it.write(bytes) }
            }
        }
        server.start()
        try {
            val sink = InMemoryM3TimelineSink()
            sink.messages += UIMessage(
                role = MessageRole.ASSISTANT,
                parts = listOf(UIMessagePart.Text("已处理完成")),
                originRef = target,
            )
            val client = MacGatewayClient(listOf("127.0.0.1"), server.address.port, "fp", "tok", scheme = "http")
            val coordinator = CloudDialogueCoordinator(
                clientProvider = { client },
                timelineSink = sink,
                persistState = {},
                persistCoalesceWindowMs = 0L,
            )
            coordinator.restore(true, MacGatewayConnection("gw", "cloud", listOf("127.0.0.1"), server.address.port, "fp", "dev"), null)

            // 1. Set reaction (baseSeq = 0)
            val first = coordinator.setReaction(target, "👍", "req-r1") as CloudDialogueReactionOutcome.Applied
            assertEquals("👍", first.emoji)
            assertEquals(5L, first.seq)
            assertEquals("👍", sink.messages.single().reactions[MESSAGE_REACTION_ACTOR_USER]?.emoji)
            assertEquals(0, wireJson.parseToJsonElement(putBodies[0]).jsonObject["baseSeq"]?.jsonPrimitive?.int)

            // 2. Replay / unchanged
            val replay = coordinator.setReaction(target, "👍", "req-r1") as CloudDialogueReactionOutcome.Applied
            assertTrue(replay.replayed)
            assertTrue(replay.unchanged)
            assertEquals(5, wireJson.parseToJsonElement(putBodies[1]).jsonObject["baseSeq"]?.jsonPrimitive?.int)

            // 3. Withdraw (emoji = null serialized explicitly)
            val withdraw = coordinator.setReaction(target, null, "req-r2") as CloudDialogueReactionOutcome.Applied
            assertNull(withdraw.emoji)
            assertEquals(8L, withdraw.seq)
            assertNull(sink.messages.single().reactions[MESSAGE_REACTION_ACTOR_USER])
            assertTrue(wireJson.parseToJsonElement(putBodies[2]).jsonObject["emoji"] is JsonNull)

            // 4. Stale seq=6 reaction from same ledger cannot resurrect withdrawn state at seq=8
            coordinator.pollOnce(reportFailure = true)
            assertNull(sink.messages.single().reactions[MESSAGE_REACTION_ACTOR_USER])

            // 5. 409 Conflict converges local folded & timeline state to authoritative ❤️ @ seq=11
            val conflict = coordinator.setReaction(target, "🫶", "req-r3") as CloudDialogueReactionOutcome.ConflictConverged
            assertEquals("❤️", conflict.currentEmoji)
            assertEquals(11L, conflict.currentSeq)
            assertEquals("❤️", sink.messages.single().reactions[MESSAGE_REACTION_ACTOR_USER]?.emoji)
            assertEquals(11L, sink.messages.single().reactions[MESSAGE_REACTION_ACTOR_USER]?.seq)
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun offlineLocalQuoteWorksLocallyAndBlocksUnsyncedCloudSendUntilExplicitlyCancelled() {
        val convId = Uuid.random().toString()
        val localMsg = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(UIMessagePart.Text("本地离线回答")),
            originRef = null,
        )
        val cloudMsg = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(UIMessagePart.Text("云端回答")),
            originRef = MessageOriginRef(convId, DEFAULT_CLOUD_ORIGIN_LEDGER_ID, "evt-cloud-1"),
        )

        // Pure local quote allowed in local mode
        val localDraft = ChatReplyDraft.fromMessage(convId, localMsg)
        assertFalse(localDraft.isCloudAnchored)
        assertEquals(LOCAL_ORIGIN_LEDGER_ID, localDraft.replyTo.originLedgerId)
        assertEquals(
            ReplySendGuardResult.ALLOWED,
            evaluateReplySendGuard(localDraft, convId, isCloudHost = false, cloudSupportsReplyRef = false),
        )

        // Switching to cloud host with unmirrored local quote MUST block (keep draft, require explicit cancel)
        assertEquals(
            ReplySendGuardResult.BLOCKED_LOCAL_QUOTE_ON_CLOUD,
            evaluateReplySendGuard(localDraft, convId, isCloudHost = true, cloudSupportsReplyRef = true),
        )

        // Cloud-anchored quote allowed on reply-ref-v1 server, blocked on old server without feature
        val cloudDraft = ChatReplyDraft.fromMessage(convId, cloudMsg)
        assertTrue(cloudDraft.isCloudAnchored)
        assertEquals(
            ReplySendGuardResult.ALLOWED,
            evaluateReplySendGuard(cloudDraft, convId, isCloudHost = true, cloudSupportsReplyRef = true),
        )
        assertEquals(
            ReplySendGuardResult.BLOCKED_CLOUD_SERVER_UNSUPPORTED,
            evaluateReplySendGuard(cloudDraft, convId, isCloudHost = true, cloudSupportsReplyRef = false),
        )

        // UI action visibility gating
        assertTrue(canOfferQuoteReply(localMsg, isCloudHost = false, cloudSupportsReplyRef = false))
        assertFalse(canOfferQuoteReply(localMsg, isCloudHost = true, cloudSupportsReplyRef = true))
        assertTrue(canOfferQuoteReply(cloudMsg, isCloudHost = true, cloudSupportsReplyRef = true))
        assertFalse(canOfferQuoteReply(cloudMsg, isCloudHost = true, cloudSupportsReplyRef = false))
        assertTrue(canOfferBubbleReaction(cloudMsg, isCloudHost = true, cloudSupportsReaction = true))
        assertFalse(canOfferBubbleReaction(cloudMsg, isCloudHost = true, cloudSupportsReaction = false))
        assertFalse(canOfferBubbleReaction(localMsg, isCloudHost = false, cloudSupportsReaction = true))
    }

    @Test
    fun proactiveRestraintPatchValidatesBoundsAndSerializesOnlyChangedKeys() = runBlocking {
        // Boundary validation
        assertTrue(ProactiveHeartbeatConfig.isValidIntervalMinutes(0))
        assertTrue(ProactiveHeartbeatConfig.isValidIntervalMinutes(15))
        assertTrue(ProactiveHeartbeatConfig.isValidIntervalMinutes(30))
        assertTrue(ProactiveHeartbeatConfig.isValidIntervalMinutes(1440))
        assertFalse(ProactiveHeartbeatConfig.isValidIntervalMinutes(14))
        assertFalse(ProactiveHeartbeatConfig.isValidIntervalMinutes(1441))
        assertFalse(ProactiveHeartbeatConfig.isValidIntervalMinutes(-5))

        assertThrows(IllegalArgumentException::class.java) {
            ProactiveHeartbeatConfig.buildRestraintPatchPayload(
                CloudProactiveRestraintPatch(heartbeatIntervalMinutes = 10),
            )
        }
        assertThrows(IllegalArgumentException::class.java) {
            ProactiveHeartbeatConfig.buildRestraintPatchPayload(
                CloudProactiveRestraintPatch(heartbeatMaxDigsPerDay = 49),
            )
        }
        assertThrows(IllegalArgumentException::class.java) {
            ProactiveHeartbeatConfig.buildRestraintPatchPayload(
                CloudProactiveRestraintPatch(heartbeatMaxTokensPerDay = 500_001),
            )
        }
        assertThrows(IllegalArgumentException::class.java) {
            ProactiveHeartbeatConfig.buildRestraintPatchPayload(
                CloudProactiveRestraintPatch(heartbeatMaxDeliveriesPerDay = 6),
            )
        }

        // Sparse PATCH over real HTTP
        val recordedBodies = CopyOnWriteArrayList<String>()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            recordedBodies += exchange.requestBody.bufferedReader().readText()
            val payload = """
                {
                  "restraint": {
                    "quietHoursEnabled": true,
                    "quietHoursStart": "23:00",
                    "quietHoursEnd": "08:00",
                    "zoneId": "Asia/Shanghai",
                    "dailyMaxPushes": 5,
                    "pushesToday": 1,
                    "remainingToday": 4,
                    "bufferedPulseCount": 0,
                    "mutedTopicsCount": 0,
                    "heartbeatIntervalMinutes": 30,
                    "heartbeatMaxDigsPerDay": 12,
                    "heartbeatMaxTokensPerDay": 80000,
                    "heartbeatMaxDeliveriesPerDay": 3,
                    "heartbeatDigsToday": 2,
                    "heartbeatTokensUsedToday": 4500,
                    "heartbeatDeliveriesToday": 1,
                    "autoReactionEnabled": false
                  }
                }
            """.trimIndent()
            val bytes = payload.toByteArray()
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.start()
        try {
            val client = MacGatewayClient(listOf("127.0.0.1"), server.address.port, "fp", "tok", scheme = "http")

            val snap1 = client.proactivePatchRestraint(
                CloudProactiveRestraintPatch(heartbeatIntervalMinutes = 30),
            )
            val body1 = wireJson.parseToJsonElement(recordedBodies[0]).jsonObject
            assertEquals(setOf("heartbeatIntervalMinutes"), body1.keys)
            assertEquals(30, body1["heartbeatIntervalMinutes"]?.jsonPrimitive?.int)
            assertEquals(30, snap1.heartbeatIntervalMinutes)
            assertEquals(2, snap1.heartbeatDigsToday)
            assertEquals(4500, snap1.heartbeatTokensUsedToday)
            assertEquals(1, snap1.heartbeatDeliveriesToday)

            val snap2 = client.proactivePatchRestraint(
                CloudProactiveRestraintPatch(autoReactionEnabled = false),
            )
            val body2 = wireJson.parseToJsonElement(recordedBodies[1]).jsonObject
            assertEquals(setOf("autoReactionEnabled"), body2.keys)
            assertEquals(false, body2["autoReactionEnabled"]?.jsonPrimitive?.boolean)
            assertFalse(snap2.autoReactionEnabled)
        } finally {
            server.stop(0)
        }
    }

    private class InMemoryM3TimelineSink : RichCloudDialogueTimelineSink {
        val messages = mutableListOf<UIMessage>()

        override suspend fun appendUserMessage(conversationId: String, text: String, eventId: String?) = Unit
        override suspend fun appendAssistantReply(conversationId: String, text: String, eventId: String, topicId: String) = Unit
        override suspend fun appendTaskResult(
            conversationId: String,
            workItemId: String,
            taskTitle: String?,
            outcome: String?,
            text: String,
            eventId: String,
            topicId: String,
            sourceRefs: List<String>,
            sourcePaths: List<String>,
            outcomeUnknown: Boolean,
        ) = Unit

        override suspend fun appendLocalUserMessageWithMeta(
            conversationId: String,
            text: String,
            eventId: String?,
            requestId: String,
            originRef: MessageOriginRef?,
            replyTo: MessageReplyTo?,
        ): String {
            val id = runCatching { Uuid.parse(requestId) }.getOrElse { Uuid.random() }
            messages += UIMessage(
                id = id,
                role = MessageRole.USER,
                parts = listOf(UIMessagePart.Text(text)),
                originRef = originRef,
                replyTo = replyTo,
            )
            return id.toString()
        }

        override suspend fun appendUserMessageWithMeta(
            conversationId: String,
            text: String,
            eventId: String?,
            originRef: MessageOriginRef?,
            replyTo: MessageReplyTo?,
            initialReactions: Map<String, MessageReactionState>,
        ) {
            messages += UIMessage(
                role = MessageRole.USER,
                parts = listOf(UIMessagePart.Text(text)),
                originRef = originRef,
                replyTo = replyTo,
                reactions = initialReactions,
            )
        }

        override suspend fun appendAssistantReplyWithMeta(
            conversationId: String,
            text: String,
            eventId: String,
            topicId: String,
            originRef: MessageOriginRef?,
            replyTo: MessageReplyTo?,
            initialReactions: Map<String, MessageReactionState>,
        ) {
            messages += UIMessage(
                role = MessageRole.ASSISTANT,
                parts = listOf(UIMessagePart.Text(text)),
                originRef = originRef,
                replyTo = replyTo,
                reactions = initialReactions,
            )
        }

        override suspend fun appendTaskResultWithMeta(
            conversationId: String,
            workItemId: String,
            taskTitle: String?,
            outcome: String?,
            text: String,
            eventId: String,
            topicId: String,
            sourceRefs: List<String>,
            sourcePaths: List<String>,
            outcomeUnknown: Boolean,
            originRef: MessageOriginRef?,
            replyTo: MessageReplyTo?,
            initialReactions: Map<String, MessageReactionState>,
        ) {
            messages += UIMessage(
                role = MessageRole.ASSISTANT,
                parts = listOf(UIMessagePart.Text(text)),
                originRef = originRef,
                replyTo = replyTo,
                reactions = initialReactions,
            )
        }

        override suspend fun bindMessageOrigin(
            conversationId: String,
            localMessageId: String,
            originRef: MessageOriginRef,
            replyTo: MessageReplyTo?,
            foldedReactions: Map<String, MessageReactionState>,
        ): Boolean {
            val idx = messages.indexOfFirst { it.id.toString() == localMessageId }
            if (idx < 0) return false
            val cur = messages[idx]
            messages[idx] = cur.copy(
                originRef = originRef,
                replyTo = replyTo ?: cur.replyTo,
                reactions = cur.reactions + foldedReactions,
            )
            return true
        }

        override suspend fun applyMessageReaction(
            target: MessageOriginRef,
            actor: String,
            emoji: String?,
            seq: Long,
            updatedAtMs: Long,
            sourceLedgerId: String,
        ): Boolean {
            val idx = messages.indexOfFirst { it.originRef == target }
            if (idx < 0) return false
            val cur = messages[idx]
            val next = cur.reactions.toMutableMap()
            if (emoji.isNullOrBlank()) {
                next.remove(actor)
            } else {
                next[actor] = MessageReactionState(emoji, seq, updatedAtMs, sourceLedgerId)
            }
            messages[idx] = cur.copy(reactions = next.toMap())
            return true
        }

        override suspend fun reconcileFoldedReactions(
            conversationId: String,
            foldedByCanonicalKey: Map<String, Map<String, MessageReactionState>>,
        ): Boolean {
            var changed = false
            messages.indices.forEach { idx ->
                val cur = messages[idx]
                val origin = cur.originRef ?: return@forEach
                val folded = foldedByCanonicalKey[origin.canonicalKey()] ?: return@forEach
                messages[idx] = cur.copy(reactions = cur.reactions + folded)
                changed = true
            }
            return changed
        }
    }
}
