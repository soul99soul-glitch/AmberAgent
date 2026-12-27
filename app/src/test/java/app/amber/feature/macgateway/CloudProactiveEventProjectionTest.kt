package app.amber.feature.macgateway

import app.amber.agent.data.db.entity.ProactiveCardEntity
import app.amber.ai.ui.UIMessage
import app.amber.ai.ui.UIMessagePart
import app.amber.feature.tools.ToolExposureState
import app.amber.feature.tools.ToolRegistry
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import app.amber.feature.chat.impl.chatTurnGuidance
import kotlin.uuid.Uuid
import kotlinx.serialization.json.jsonObject
import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CloudProactiveEventProjectionTest {

    private class InMemoryProactiveCardStore {
        private val lock = Any()
        private val rows = LinkedHashMap<Triple<String, String, String>, ProactiveCardEntity>()
        var insertAttempts: Int = 0
        var failOnSignalId: String? = null

        suspend fun insert(entity: ProactiveCardEntity): Long {
            synchronized(lock) {
                insertAttempts += 1
                if (failOnSignalId == entity.signalId) {
                    throw IllegalStateException("simulated room disk failure")
                }
                val key = Triple(entity.gatewayId, entity.deviceId, entity.eventId)
                if (key in rows) return -1L
                rows[key] = entity
                return rows.size.toLong()
            }
        }

        fun all(): List<ProactiveCardEntity> = synchronized(lock) { rows.values.toList() }
    }

    private fun startServer(handler: (String, String, String) -> Pair<Int, String>): HttpServer {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            val path = exchange.requestURI.path
            val query = exchange.requestURI.rawQuery.orEmpty()
            val body = exchange.requestBody.bufferedReader().readText()
            val (status, payload) = handler(exchange.requestMethod, if (query.isEmpty()) path else "$path?$query", body)
            val bytes = payload.toByteArray()
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(status, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.start()
        return server
    }

    @Test
    fun storylineToolBindsTurnChecksPairingAndRefreshesAfterChanges() = runBlocking {
        val conversation = Uuid.random()
        val anchor = UIMessage.user("请帮我留意下一次公开发射时间")
        val calls = CopyOnWriteArrayList<String>()
        val line = """{"id":"loop:1","subjectKey":"航天","canManage":true}"""
        var active = true
        val server = startServer { method, path, body ->
            calls += "$method $path $body"
            200 to when {
                method == "GET" -> if (active) """{"storylines":[$line]}""" else """{"storylines":[]}"""
                method == "DELETE" -> { active = false; """{"id":"loop:1","deleted":true}""" }
                path.endsWith("/mute") -> { active = false; """{"id":"loop:1","muted":true}""" }
                else -> { active = true; """{"storyline":$line}""" }
            }
        }
        try {
            val client = MacGatewayClient(listOf("127.0.0.1"), server.address.port, "fp", "token", scheme = "http")
            val connection = MacGatewayConnection("gw", "cloud", listOf("127.0.0.1"), server.address.port, "fp", "device")
            var paired: MacGatewayClient? = client
            val store = CloudStorylines { paired }
            fun bind(source: MacGatewayConnection?) = cloudStorylineTool(
                source, conversation, listOf(UIMessage.user("旧消息"), anchor), store,
            ) { paired }
            assertNull(bind(null))
            assertNull(bind(connection.copy(role = GatewayEndpointRole.MAC)))
            val tool = checkNotNull(bind(connection))
            assertTrue(ToolExposureState.isResidentTool(tool.name, null))
            val policy = ToolRegistry.from(listOf(tool)).evaluateInvocation(tool.name)!!
            assertFalse(policy.needsApproval)
            assertTrue(policy.mutates)
            assertEquals("在交给云端持续盯着", app.amber.core.service.describeToolActivityNaturally(
                tool.name, """{"action":"watch","display_title":"cloud_storyline_manage"}""",
            ))
            suspend fun call(json: String): String =
                (tool.execute(Json.parseToJsonElement(json)).single() as UIMessagePart.Text).text

            for (subject in listOf(anchor.toText(), "password=secret123", "长".repeat(81))) {
                assertTrue(call("""{"action":"watch","subject":"$subject","angle":"日期"}""").contains("error"))
            }
            assertTrue(call("""{"action":"watch","subject":"航天","angle":"日期","next_milestone_ms":0}""").contains("error"))
            assertTrue(call("""{"action":"watch","subject":"航天","angle":"日期","mode":"other"}""").contains("error"))
            assertTrue(calls.isEmpty())
            val fact = "已".repeat(150)
            val response = call("""{"action":"watch","subject":"航天","angle":"日期","known_fact":"$fact","mode":"probe","next_milestone_ms":12345,"localDeviceId":"fake"}""")
            assertTrue(response.contains("loop:1"))
            val body = Json.parseToJsonElement(calls.first().substringAfter("POST /v2/proactive/storylines ")).jsonObject
            assertEquals("device", body["localDeviceId"]!!.jsonPrimitive.content)
            assertEquals(conversation.toString(), body["localConversationId"]!!.jsonPrimitive.content)
            assertEquals(anchor.id.toString(), body["localAnchorMessageId"]!!.jsonPrimitive.content)
            assertEquals("probe", body["mode"]!!.jsonPrimitive.content)
            assertEquals("12345", body["nextMilestoneAtMs"].toString())
            assertEquals(fact, body["knownFacts"]!!.jsonArray.joinToString("") { it.jsonPrimitive.content })
            assertEquals(1, store.feed.value!!.storylines.size)
            val nullOptions = call("""{"action":"watch","subject":"航天","angle":"日期","known_fact":null,"mode":null,"next_milestone_ms":null}""")
            assertTrue(nullOptions, nullOptions.contains("loop:1"))
            val posted = calls.last { it.startsWith("POST /v2/proactive/storylines ") }
            val defaults = Json.decodeFromString<StorylineRequest>(posted.substringAfter("POST /v2/proactive/storylines "))
            assertEquals("explicit", defaults.mode)
            assertTrue(defaults.knownFacts.isEmpty())
            assertNull(defaults.nextMilestoneAtMs)
            assertFalse(call("""{"action":"list"}""").contains("localDeviceId"))
            assertTrue(call("""{"action":"stop","storyline_id":"other"}""").contains("error"))
            for (action in listOf("mute", "stop")) {
                assertTrue(call("""{"action":"list"}""").contains("loop:1"))
                assertTrue(call("""{"action":"$action","storyline_id":"loop:1"}""").contains("true"))
                assertTrue(store.feed.value!!.storylines.isEmpty())
                assertTrue(calls.last().startsWith("GET "))
                if (action == "mute") call("""{"action":"watch","subject":"航天","angle":"日期"}""")
            }
            assertTrue(calls.any { it.startsWith("POST /v2/proactive/storylines/loop:1/mute ") })
            assertTrue(calls.any { it.startsWith("DELETE /v2/proactive/storylines/loop:1 ") })
            paired = null
            val count = calls.size
            assertTrue(call("""{"action":"list"}""").contains("error"))
            assertEquals(count, calls.size)
            assertEquals("explicit", StorylineRequest.explicit("航天", "日期", "", "device", conversation, UIMessage.user("请关注航天")).mode)
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun shortPrivateQuoteCannotBecomeACloudQueryOrFact() {
        for (quote in listOf("私事", "只在本地保存的用户原话")) {
            val anchor = UIMessage.user(quote)
            assertTrue(runCatching { StorylineRequest.explicit(quote, "日期", "", "d", Uuid.random(), anchor) }.isFailure)
            assertTrue(runCatching { StorylineRequest.explicit("航天", "日期", quote, "d", Uuid.random(), anchor) }.isFailure)
        }
    }

    @Test
    fun storylineWireScopeAndPublicContext() = runBlocking {
        val conversation = Uuid.random()
        val user = UIMessage.user("只在本地保存的用户聊天原话")
        val request = StorylineRequest.explicit("航天", "发射日期", "已立项", "device", conversation, user)
        assertTrue(runCatching { StorylineRequest.explicit(user.toText(), "日期", "", "device", conversation, user) }.isFailure)
        assertTrue(runCatching { StorylineRequest.explicit("航天", "日期", "password=secret123", "device", conversation, user) }.isFailure)
        val line = """{"id":"loop:1","subjectKey":"航天","facet":"发射日期","origin":"local","canManage":true,
            "localDeviceId":"device","localConversationId":"$conversation","localAnchorMessageId":"${user.id}"}"""
        val fact = """{"storylineId":"loop:1","eventId":"event","summary":"<已发布>","sourceLabel":"公告"}"""
        val calls = CopyOnWriteArrayList<String>()
        val server = startServer { method, path, body ->
            calls += "$method $path $body"
            200 to when {
                method == "GET" -> """{"storylines":[$line],"deliveredFacts":[$fact,$fact],"silentNotes":[]}"""
                method == "DELETE" -> """{"id":"loop:1","deleted":true}"""
                path.endsWith("/mute") -> """{"id":"loop:1","muted":true}"""
                else -> """{"storyline":$line}"""
            }
        }
        try {
            val client = MacGatewayClient(listOf("127.0.0.1"), server.address.port, "fp", "token", scheme = "http")
            val saved = client.createStoryline(request)
            val sent = calls.single().substringAfter("POST /v2/proactive/storylines ")
            assertFalse(sent.contains(user.toText()))
            assertEquals(setOf("subjectKey", "facet", "questionSummary", "searchQuery", "knownFacts", "mode",
                "localDeviceId", "localConversationId", "localAnchorMessageId"), Json.parseToJsonElement(sent).jsonObject.keys)
            val store = CloudStorylines { client }
            store.refresh(client)
            val feed = store.feed.value!!
            assertNull(feed.context("device", "other", true))
            assertNull(feed.context("another", conversation.toString(), false))
            val context = feed.context("device", conversation.toString(), false)!!
            assertEquals(2, context.lines().size)
            assertTrue(context.contains("＜已发布＞"))
            assertFalse(chatTurnGuidance(emptySet(), false, emptyList(), null).contains("send_voice_message"))
            assertTrue(chatTurnGuidance(setOf("send_voice_message"), false, emptyList(), null).contains("send_voice_message"))
            assertTrue(runCatching { store.stop(client, saved.copy(canManage = false), false) }.isFailure)
            val compact = CloudStoryline(id = saved.id, canManage = true)
            assertTrue(runCatching { store.stop(client, compact.copy(id = "other"), false) }.isFailure)
            store.stop(client, compact, false)
            assertTrue(store.feed.value!!.deliveredFacts.isEmpty())
            store.refresh(client)
            store.stop(client, compact, true)
            assertTrue(store.feed.value!!.storylines.isEmpty())
            assertEquals(listOf("GET /v2/proactive/storylines", "POST /v2/proactive/storylines/loop:1/mute",
                "GET /v2/proactive/storylines", "DELETE /v2/proactive/storylines/loop:1"), calls.drop(1).map { it.trim() })
            val cards = InMemoryProactiveCardStore()
            var wakes = 0
            val coordinator = CloudDialogueCoordinator({ client }, CloudDialogueTimelineSink.NoOp, {},
                onStoryline = { wakes++ }, onProactiveCard = { cards.insert(it) }, onDiagnostic = {})
            coordinator.restore(false, MacGatewayConnection("gw", "cloud", listOf("127.0.0.1"), server.address.port, "fp", "device"), null)
            val event = CloudDialogueEvent(seq = 1, id = "proactive:x", kind = PROACTIVE_MESSAGE_KIND,
                text = "新进展", conversationId = CLOUD_PRIMARY_ID, localDeviceId = "device",
                localConversationId = conversation.toString(), localAnchorMessageId = user.id.toString(),
                sourceKind = "open_loop_storyline", proactive = ProactiveEventMeta("x", "topic", "OPEN_LOOP", "航天"))
            coordinator.applyStreamDialogueEvent(client, event)
            coordinator.applyStreamDialogueEvent(client, event)
            val card = ProactiveCard.fromEntityOrNull(cards.all().single())!!
            assertTrue(card.belongsTo(conversation.toString(), false))
            assertFalse(card.belongsTo("other", true))
            assertEquals(user.id.toString(), card.meta.anchorMessageId)
            assertEquals(1, wakes)
            assertNull(event.scopedProactive("other"))
            assertNull(event.copy(proactive = event.proactive!!.copy(silent = true, urgency = "digest")).scopedProactive("device"))
        } finally { server.stop(0) }
    }

    @Test
    fun continuationDoesNotEchoSwitchOrSubmitTwiceAndReplyReturnsToOwner() = runBlocking {
        val request = CONTINUATION_PREFIX + "run"
        val sent = CopyOnWriteArrayList<String>()
        val server = startServer { _, _, body ->
            sent += body
            200 to """{"eventId":"input","requestId":"$request","conversationId":"origin","topicId":"topic","state":"received"}"""
        }
        try {
            val client = MacGatewayClient(listOf("127.0.0.1"), server.address.port, "fp", "token", scheme = "http")
            val timeline = mutableListOf<String>()
            val sink = object : CloudDialogueTimelineSink by CloudDialogueTimelineSink.NoOp {
                override suspend fun appendLocalUserMessage(conversationId: String, text: String, eventId: String?, requestId: String) {
                    timeline += "unexpected echo"
                }
                override suspend fun appendAssistantReply(conversationId: String, text: String, eventId: String, topicId: String) {
                    timeline += "$conversationId:$text"
                }
            }
            var state = CloudDialogueUiState()
            val coordinator = CloudDialogueCoordinator({ client }, sink, {}, onStateChanged = { state = it })
            coordinator.restore(false, MacGatewayConnection("gw", "cloud", listOf("127.0.0.1"), server.address.port, "fp", "device"), null)
            coordinator.bindActiveConversation("other")
            repeat(2) { coordinator.sendMessage("origin", "公开目标", request, continuationAllowed = { true }) }
            assertEquals(1, sent.size)
            val reply = CloudDialogueEvent(seq = 1, id = "reply:input:0", kind = "assistant_reply",
                text = "已完成", topicId = "topic", causedByInputId = "input")
            repeat(2) { coordinator.applyStreamDialogueEvent(client, reply) }
            assertEquals(listOf("origin:已完成"), timeline)
            assertEquals("other", state.activeConversationId)
            assertEquals("origin", state.submissions.single().finalReplyRef?.conversationId)
        } finally { server.stop(0) }
    }

    @Test
    fun continuationJournalFailureKeepsLocalOwnershipAndLostResponseReconciles() = runBlocking {
        val request = CONTINUATION_PREFIX + "once"
        val posts = AtomicInteger()
        val server = startServer { method, path, _ ->
            when {
                method == "POST" -> { posts.incrementAndGet(); 200 to "{}" }
                path.startsWith("/v2/dialogue/events") -> 200 to """{"items":[],"nextCursor":0}"""
                path.startsWith("/v2/dialogue/receipts/") -> 200 to
                    """{"requestId":"$request","conversationId":"origin","eventId":"input","topicId":"topic","state":"consumed"}"""
                else -> 404 to "{}"
            }
        }
        try {
            val client = MacGatewayClient(listOf("127.0.0.1"), server.address.port, "fp", "token", scheme = "http")
            var persisted: CloudDialoguePersistedState? = null
            var failSave = true
            val coordinator = CloudDialogueCoordinator({ client }, CloudDialogueTimelineSink.NoOp, {
                if (failSave) error("storage unavailable")
                persisted = it
            })
            val conn = MacGatewayConnection("gw", "cloud", listOf("127.0.0.1"), server.address.port, "fp", "device")
            coordinator.restore(false, conn, null)
            suspend fun submit() = coordinator.sendMessage("origin", "公开目标", request, continuationAllowed = { true })
            assertTrue(runCatching { submit() }.isFailure)
            assertEquals(0, posts.get())
            failSave = false
            assertTrue(submit().outcomeUnknown)
            coordinator.restore(false, conn, persisted)
            submit()
            coordinator.pollOnce(reportFailure = true)
            assertEquals(1, posts.get())
            val recovered = checkNotNull(persisted)
            assertEquals("input", recovered.submissions.single().eventId)
            assertEquals("origin", recovered.topicToConversation["topic"])
            assertEquals("origin", recovered.submissions.single().originRef?.conversationId)
            assertTrue("input" in recovered.localEchoedEventIds)
        } finally { server.stop(0) }
    }

    @Test
    fun continuationLostPostAndMissingReceiptStopsPollingAfterRestart() = runBlocking {
        val checks = AtomicInteger()
        val server = startServer { method, path, _ ->
            when {
                method == "POST" -> 503 to "{}"
                path.startsWith("/v2/dialogue/events") -> 200 to """{"items":[],"nextCursor":0}"""
                path.startsWith("/v2/dialogue/receipts/") -> { checks.incrementAndGet(); 404 to "{}" }
                else -> 404 to "{}"
            }
        }
        try {
            val client = MacGatewayClient(listOf("127.0.0.1"), server.address.port, "fp", "token", scheme = "http")
            val conn = MacGatewayConnection("gw", "cloud", listOf("127.0.0.1"), server.address.port, "fp", "device")
            var persisted: CloudDialoguePersistedState? = null
            var state = CloudDialogueUiState()
            val coordinator = CloudDialogueCoordinator({ client }, CloudDialogueTimelineSink.NoOp, { persisted = it },
                onStateChanged = { state = it })
            coordinator.restore(false, conn, null)
            val sub = coordinator.sendMessage("origin", "公开目标", CONTINUATION_PREFIX + "lost", continuationAllowed = { true })
            assertTrue(sub.outcomeUnknown)
            assertNotNull(persisted!!.submissions.single().error)
            assertTrue(state.hasPendingSubmissions())
            coordinator.pollOnce(reportFailure = true)
            assertEquals(CloudInputDisposition.CANCELLED, checkNotNull(persisted).submissions.single().state)
            assertFalse(state.hasPendingSubmissions())
            coordinator.restore(false, conn, persisted)
            assertFalse(state.hasPendingSubmissions())
            coordinator.pollOnce(reportFailure = true)
            assertEquals(1, checks.get())
        } finally { server.stop(0) }
    }

    @Test
    fun mixedPageIsolatesProactiveCardFromDialogueReceiptsWaitingStateTopicMappingAndTimeline() = runBlocking {
        val timeline = CopyOnWriteArrayList<Pair<String, String>>()
        val sink = object : CloudDialogueTimelineSink {
            override suspend fun appendUserMessage(conversationId: String, text: String, eventId: String?) {
                timeline += "user" to text
            }

            override suspend fun appendAssistantReply(conversationId: String, text: String, eventId: String, topicId: String) {
                timeline += "reply:$eventId" to text
            }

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
            ) {
                timeline += "result:$eventId" to text
            }
        }

        val mixedPage = """
            {
              "schemaVersion": 1,
              "nextCursor": 3,
              "items": [
                {
                  "seq": 1,
                  "id": "ack:in-a:0",
                  "kind": "assistant_reply",
                  "role": "assistant",
                  "text": "开始处理任务 A",
                  "topicId": "topic-a",
                  "conversationId": "conv-a",
                  "causedByInputId": "in-a"
                },
                {
                  "seq": 2,
                  "id": "proactive:wt_release_1",
                  "kind": "proactive_message",
                  "role": "assistant",
                  "text": "Amber v2.0 已发布，包含虚拟屏支持。",
                  "topicId": "proactive:wt_release_1",
                  "causedByInputId": "in-a",
                  "causedByRequestId": "req-a",
                  "proactive": {
                    "signalId": "wt_release_1",
                    "topicKey": "watchtower:github:amber",
                    "category": "WATCHTOWER",
                    "title": "Amber 新版本发布",
                    "urgency": "urgent",
                    "sourceLabel": "网页监控"
                  }
                },
                {
                  "seq": 3,
                  "id": "reply:in-a:1",
                  "kind": "assistant_reply",
                  "role": "assistant",
                  "text": "任务 A 已完成回复。",
                  "topicId": "topic-a",
                  "conversationId": "conv-a",
                  "causedByInputId": "in-a"
                }
              ]
            }
        """.trimIndent()

        var servedMixed = false
        val server = startServer { method, path, _ ->
            when {
                method == "POST" && path == "/v2/dialogue/messages" ->
                    202 to """{"eventId":"in-a","requestId":"req-a","topicId":"topic-a","workItemIds":["work-a"],"state":"received","conversationId":"conv-a"}"""
                method == "GET" && path.startsWith("/v2/dialogue/events") -> {
                    val body = if (!servedMixed) {
                        servedMixed = true
                        mixedPage
                    } else {
                        """{"items":[],"nextCursor":3}"""
                    }
                    200 to body
                }
                method == "GET" && path == "/v2/dialogue/receipts/req-a" ->
                    200 to """{"eventId":"in-a","requestId":"req-a","topicId":"topic-a","workItemIds":["work-a"],"state":"received","conversationId":"conv-a"}"""
                else -> 500 to """{"error":"unexpected $method $path"}"""
            }
        }

        try {
            val client = MacGatewayClient(listOf("127.0.0.1"), server.address.port, "fp", "tok", scheme = "http")
            val cardStore = InMemoryProactiveCardStore()
            val persistedStates = CopyOnWriteArrayList<CloudDialoguePersistedState>()
            var latestUi = CloudDialogueUiState()
            var clock = 10_000L

            val coordinator = CloudDialogueCoordinator(
                clientProvider = { client },
                timelineSink = sink,
                persistState = { persistedStates += it },
                onStateChanged = { latestUi = it },
                persistCoalesceWindowMs = 0L,
                onProactiveCard = { cardStore.insert(it) },
                nowMs = { clock },
            )
            val conn = MacGatewayConnection("gw-1", "Cloud", listOf("127.0.0.1"), server.address.port, "fp", "dev-1")
            coordinator.restore(enabled = true, connection = conn, persisted = null)
            coordinator.bindActiveConversation("conv-a")
            coordinator.sendMessage("conv-a", "帮我检查 A", "req-a")

            coordinator.pollOnce()

            // Proactive card was stored once with monotonic receivedAt and NEVER entered timeline or topic mapping.
            val stored = cardStore.all()
            assertEquals(1, stored.size)
            assertEquals("wt_release_1", stored.single().signalId)
            assertEquals("proactive:wt_release_1", stored.single().eventId)
            assertEquals("gw-1", stored.single().gatewayId)
            assertEquals("dev-1", stored.single().deviceId)
            assertEquals(2L, stored.single().seq)
            assertTrue(stored.single().receivedAt > 10_000L)

            // Timeline contains only user message + A's two replies (no proactive card).
            assertEquals(
                listOf("user", "reply:ack:in-a:0", "reply:reply:in-a:1"),
                timeline.map { it.first },
            )

            // Task A remains active/waiting, submission A became CONSUMED only via reply:in-a:1,
            // and topicToConversation does NOT contain proactive topic.
            val taskA = latestUi.tasks.single { it.workItemId == "work-a" }
            assertTrue(taskA.active)
            assertEquals("reply:in-a:1", latestUi.submissions.single { it.requestId == "req-a" }.finalReplyRef?.eventId)
            assertEquals(CloudInputDisposition.CONSUMED, latestUi.submissions.single { it.requestId == "req-a" }.state)
            assertFalse(persistedStates.last().topicToConversation.containsKey("proactive:wt_release_1"))
            assertEquals("conv-a", persistedStates.last().topicToConversation["topic-a"])
            assertEquals(3L, latestUi.cursor)
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun duplicatePagesAndRestartReplayPersistCardOnceAndExposePageRevisionToItsSyncOwner() = runBlocking {
        val pageJson = """
            {
              "nextCursor": 10,
              "soulRevision": 99,
              "items": [
                {
                  "seq": 10,
                  "id": "proactive:sig_dup_1",
                  "kind": "proactive_message",
                  "role": "assistant",
                  "text": "每日提醒正文",
                  "topicId": "proactive:sig_dup_1",
                  "proactive": {
                    "signalId": "sig_dup_1",
                    "topicKey": "wakeup:wk_1",
                    "category": "CLOCK_CRON",
                    "title": "喝水提醒"
                  }
                }
              ]
            }
        """.trimIndent()
        val server = startServer { method, path, _ ->
            if (method == "GET" && path.startsWith("/v2/dialogue/events")) 200 to pageJson
            else 500 to """{"error":"unexpected"}"""
        }

        try {
            val client = MacGatewayClient(listOf("127.0.0.1"), server.address.port, "fp", "tok", scheme = "http")
            val cardStore = InMemoryProactiveCardStore()
            val soulCalls = AtomicInteger(0)
            var persisted: CloudDialoguePersistedState? = null
            val conn = MacGatewayConnection("gw-1", "Cloud", listOf("127.0.0.1"), server.address.port, "fp", "dev-1")

            fun newCoordinator() = CloudDialogueCoordinator(
                clientProvider = { client },
                timelineSink = CloudDialogueTimelineSink.NoOp,
                persistState = { persisted = it },
                onSoulRevision = { revision, _ ->
                    assertEquals(99L, revision)
                    soulCalls.incrementAndGet()
                },
                persistCoalesceWindowMs = 0L,
                onProactiveCard = { cardStore.insert(it) },
            )

            val first = newCoordinator()
            first.restore(enabled = true, connection = conn, persisted = null)
            first.pollOnce()
            // Duplicate page on the same coordinator instance is skipped via seenEventIds.
            first.pollOnce()

            assertEquals(1, cardStore.all().size)
            assertEquals(1, cardStore.insertAttempts)
            assertEquals(2, soulCalls.get())

            // Simulate process restart losing persisted cursor (replaying from cursor 0):
            // composite PK in Room (IGNORE) guarantees only 1 stored card.
            val restarted = newCoordinator()
            restarted.restore(enabled = true, connection = conn, persisted = null)
            restarted.pollOnce()

            assertEquals(1, cardStore.all().size)
            assertEquals(10L, persisted?.cursor)
            assertEquals(3, soulCalls.get())
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun malformedProactiveMetaSkipsBadCardAndContinuesRestOfPage() = runBlocking {
        val pageWithBadMeta = """
            {
              "nextCursor": 13,
              "items": [
                {
                  "seq": 11,
                  "id": "proactive:bad_missing_fields",
                  "kind": "proactive_message",
                  "role": "assistant",
                  "text": "SECRET_BODY_SHOULD_NOT_BE_LOGGED",
                  "proactive": {
                    "signalId": "bad_only_id"
                  }
                },
                {
                  "seq": 12,
                  "id": "proactive:bad_type",
                  "kind": "proactive_message",
                  "role": "assistant",
                  "text": "ANOTHER_SECRET",
                  "proactive": "not-an-object"
                },
                {
                  "seq": 13,
                  "id": "proactive:sig_good_1",
                  "kind": "proactive_message",
                  "role": "assistant",
                  "text": "正常提醒内容",
                  "proactive": {
                    "signalId": "sig_good_1",
                    "topicKey": "watchtower:ok",
                    "category": "WATCHTOWER",
                    "title": "正常提醒"
                  }
                }
              ]
            }
        """.trimIndent()
        val server = startServer { method, path, _ ->
            if (method == "GET" && path.startsWith("/v2/dialogue/events")) 200 to pageWithBadMeta
            else 500 to """{"error":"unexpected"}"""
        }

        try {
            val client = MacGatewayClient(listOf("127.0.0.1"), server.address.port, "fp", "tok", scheme = "http")
            val cardStore = InMemoryProactiveCardStore()
            val diagnostics = CopyOnWriteArrayList<String>()
            var latestUi = CloudDialogueUiState()
            val coordinator = CloudDialogueCoordinator(
                clientProvider = { client },
                timelineSink = CloudDialogueTimelineSink.NoOp,
                persistState = {},
                onStateChanged = { latestUi = it },
                persistCoalesceWindowMs = 0L,
                onProactiveCard = { cardStore.insert(it) },
                onDiagnostic = { diagnostics += it },
            )
            val conn = MacGatewayConnection("gw-1", "Cloud", listOf("127.0.0.1"), server.address.port, "fp", "dev-1")
            coordinator.restore(enabled = true, connection = conn, persisted = null)

            coordinator.pollOnce()

            assertEquals(1, cardStore.all().size)
            assertEquals("sig_good_1", cardStore.all().single().signalId)
            assertEquals(13L, latestUi.cursor)
            assertEquals(2, diagnostics.size)
            assertTrue(diagnostics.none { it.contains("SECRET_BODY") || it.contains("ANOTHER_SECRET") })
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun staleGenerationResponseAfterRePairDoesNotStoreCardOrAdvanceCursorOrTriggerUnauthorized() = runBlocking {
        val requestStarted = CountDownLatch(1)
        val allowResponse = CountDownLatch(1)
        val pageJson = """
            {
              "nextCursor": 25,
              "soulRevision": 7,
              "items": [
                {
                  "seq": 25,
                  "id": "proactive:sig_old_gw",
                  "kind": "proactive_message",
                  "role": "assistant",
                  "text": "来自旧网关的迟到卡片",
                  "proactive": {
                    "signalId": "sig_old_gw",
                    "topicKey": "watchtower:old",
                    "category": "WATCHTOWER",
                    "title": "旧网关提醒"
                  }
                }
              ]
            }
        """.trimIndent()
        val server = startServer { method, path, _ ->
            if (method == "GET" && path.startsWith("/v2/dialogue/events")) {
                requestStarted.countDown()
                allowResponse.await(5, TimeUnit.SECONDS)
                200 to pageJson
            } else {
                500 to """{"error":"unexpected"}"""
            }
        }

        try {
            val client = MacGatewayClient(listOf("127.0.0.1"), server.address.port, "fp", "tok", scheme = "http")
            val cardStore = InMemoryProactiveCardStore()
            val persistedStates = CopyOnWriteArrayList<CloudDialoguePersistedState>()
            val soulCalls = AtomicInteger(0)
            val generation = AtomicLong(1L)
            var latestUi = CloudDialogueUiState()

            val coordinator = CloudDialogueCoordinator(
                clientProvider = { client },
                timelineSink = CloudDialogueTimelineSink.NoOp,
                persistState = { persistedStates += it },
                onStateChanged = { latestUi = it },
                onSoulRevision = { _, _ -> soulCalls.incrementAndGet() },
                persistCoalesceWindowMs = 0L,
                onProactiveCard = { cardStore.insert(it) },
                connectionGenerationProvider = { generation.get() },
            )
            val oldConn = MacGatewayConnection("gw-old", "Old", listOf("127.0.0.1"), server.address.port, "fp", "dev-1")
            val newConn = MacGatewayConnection("gw-new", "New", listOf("127.0.0.1"), server.address.port, "fp", "dev-2")
            coordinator.restore(enabled = true, connection = oldConn, persisted = null)

            val inFlight = async(Dispatchers.IO) { coordinator.pollOnce() }
            assertTrue(requestStarted.await(5, TimeUnit.SECONDS))

            // Simulate re-pairing to a new gateway while old poll is still in flight.
            generation.incrementAndGet()
            coordinator.restore(enabled = true, connection = newConn, persisted = null)
            allowResponse.countDown()
            inFlight.await()

            assertTrue(cardStore.all().isEmpty())
            assertEquals(0L, latestUi.cursor)
            assertTrue(persistedStates.isEmpty())
            assertEquals(0, soulCalls.get())
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun changingPairingWhileObtainingClientCannotBindOldClientToNewGeneration() = runBlocking {
        val requests = AtomicInteger()
        val server = startServer { _, _, _ ->
            requests.incrementAndGet()
            401 to "{}"
        }
        try {
            val client = MacGatewayClient(listOf("127.0.0.1"), server.address.port, "fp", "old", scheme = "http")
            val acquiring = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val rejected = AtomicInteger()
            val generation = AtomicLong(1)
            val coordinator = CloudDialogueCoordinator(
                clientProvider = {
                    acquiring.complete(Unit)
                    release.await()
                    client
                },
                timelineSink = CloudDialogueTimelineSink.NoOp,
                persistState = { error("stale poll wrote a cursor") },
                onUnauthorized = { rejected.incrementAndGet() },
                connectionGenerationProvider = generation::get,
            )
            val first = MacGatewayConnection("A", "A", listOf("127.0.0.1"), server.address.port, "fp", "device")
            coordinator.restore(true, first, null)
            val poll = async { coordinator.pollOnce() }
            acquiring.await()
            generation.incrementAndGet()
            coordinator.restore(true, first.copy(gatewayId = "B"), null)
            release.complete(Unit)
            poll.await()
            assertEquals(0, requests.get())
            assertEquals(0, rejected.get())
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun missingCardWriterKeepsCursorForReplay() = runBlocking {
        val server = startServer { _, _, _ ->
            200 to """{"items":[{"seq":1,"id":"proactive:x","kind":"proactive_message","proactive":{"signalId":"x","topicKey":"topic","category":"test","title":"Card"}}],"nextCursor":1}"""
        }
        try {
            val client = MacGatewayClient(listOf("127.0.0.1"), server.address.port, "fp", "token", scheme = "http")
            var latestUi = CloudDialogueUiState()
            val coordinator = CloudDialogueCoordinator(
                clientProvider = { client }, timelineSink = CloudDialogueTimelineSink.NoOp,
                persistState = { error("cursor advanced without storing the card") },
                onStateChanged = { latestUi = it },
            )
            coordinator.restore(true, MacGatewayConnection("A", "A", listOf("127.0.0.1"), server.address.port, "fp", "D"), null)
            val failure = runCatching { coordinator.pollOnce(reportFailure = true) }.exceptionOrNull()
            assertEquals("Proactive card storage is unavailable", failure?.message)
            assertEquals(0L, latestUi.cursor)
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun proactiveCardPersistFailureDoesNotAdvanceCursorPastFailedCard() = runBlocking {
        val pageJson = """
            {
              "nextCursor": 31,
              "items": [
                {
                  "seq": 30,
                  "id": "proactive:sig_fail_1",
                  "kind": "proactive_message",
                  "role": "assistant",
                  "text": "首次落库失败的卡片",
                  "proactive": {
                    "signalId": "sig_fail_1",
                    "topicKey": "watchtower:fail",
                    "category": "WATCHTOWER",
                    "title": "失败重试卡片"
                  }
                },
                {
                  "seq": 31,
                  "id": "proactive:sig_after_1",
                  "kind": "proactive_message",
                  "role": "assistant",
                  "text": "后续卡片",
                  "proactive": {
                    "signalId": "sig_after_1",
                    "topicKey": "watchtower:after",
                    "category": "WATCHTOWER",
                    "title": "后续卡片"
                  }
                }
              ]
            }
        """.trimIndent()
        val server = startServer { method, path, _ ->
            if (method == "GET" && path.startsWith("/v2/dialogue/events")) 200 to pageJson
            else 500 to """{"error":"unexpected"}"""
        }

        try {
            val client = MacGatewayClient(listOf("127.0.0.1"), server.address.port, "fp", "tok", scheme = "http")
            val cardStore = InMemoryProactiveCardStore().apply {
                failOnSignalId = "sig_fail_1"
            }
            val persistedStates = CopyOnWriteArrayList<CloudDialoguePersistedState>()
            var latestUi = CloudDialogueUiState()
            val coordinator = CloudDialogueCoordinator(
                clientProvider = { client },
                timelineSink = CloudDialogueTimelineSink.NoOp,
                persistState = { persistedStates += it },
                onStateChanged = { latestUi = it },
                persistCoalesceWindowMs = 0L,
                onProactiveCard = { cardStore.insert(it) },
            )
            val conn = MacGatewayConnection("gw-1", "Cloud", listOf("127.0.0.1"), server.address.port, "fp", "dev-1")
            coordinator.restore(enabled = true, connection = conn, persisted = null)

            val thrown = runCatching { coordinator.pollOnce(reportFailure = true) }.exceptionOrNull()
            assertNotNull(thrown)
            assertEquals(0L, latestUi.cursor)
            assertTrue(cardStore.all().isEmpty())
            assertTrue(persistedStates.isEmpty())

            // Next poll succeeds once DB recovers: both cards are now persisted and cursor advances to 31.
            cardStore.failOnSignalId = null
            coordinator.pollOnce(reportFailure = true)

            assertEquals(listOf("sig_fail_1", "sig_after_1"), cardStore.all().map { it.signalId })
            assertEquals(31L, latestUi.cursor)
            assertEquals(31L, persistedStates.last().cursor)
            assertTrue(cardStore.all()[1].receivedAt > cardStore.all()[0].receivedAt)
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun proactiveEventMetaDefaultsDecodeWithoutOptionalFields() {
        val raw = """
            {
              "seq": 5,
              "id": "proactive:sig_min",
              "kind": "proactive_message",
              "text": "body",
              "proactive": {
                "signalId": "sig_min",
                "topicKey": "topic:1",
                "category": "WATCHTOWER",
                "title": "Title"
              }
            }
        """.trimIndent()
        val event = Json { ignoreUnknownKeys = true }.decodeFromString(CloudDialogueEvent.serializer(), raw)
        val meta = event.proactive
        assertNotNull(meta)
        assertEquals("sig_min", meta!!.signalId)
        assertEquals("normal", meta.urgency)
        assertFalse(meta.silent)
        assertEquals("", meta.sourceLabel)
        assertEquals(listOf("act", "snooze", "mute"), meta.actions)
        assertNull(meta.checkPrompt)
        assertNull(meta.wakeupId)
        assertNull(meta.originSignalId)
    }

    @Test
    fun proactiveEventPreservesServerCreatedAtMsOverLocalSyncClock() = runBlocking {
        val historicalCreatedAtMs = 1_764_374_400_000L // historical morning brief timestamp
        val pageJson = """
            {
              "nextCursor": 12,
              "items": [
                {
                  "seq": 12,
                  "id": "proactive:sig_hist_1",
                  "kind": "proactive_message",
                  "role": "assistant",
                  "text": "晨间简报内容",
                  "topicId": "proactive:sig_hist_1",
                  "createdAtMs": $historicalCreatedAtMs,
                  "proactive": {
                    "signalId": "sig_hist_1",
                    "topicKey": "pulse:morning",
                    "category": "PULSE_DIGEST",
                    "title": "晨间 Pulse 简报"
                  }
                }
              ]
            }
        """.trimIndent()
        val server = startServer { method, path, _ ->
            if (method == "GET" && path.startsWith("/v2/dialogue/events")) 200 to pageJson
            else 500 to """{"error":"unexpected"}"""
        }
        try {
            val client = MacGatewayClient(listOf("127.0.0.1"), server.address.port, "fp", "tok", scheme = "http")
            val cardStore = InMemoryProactiveCardStore()
            val coordinator = CloudDialogueCoordinator(
                clientProvider = { client },
                timelineSink = CloudDialogueTimelineSink.NoOp,
                persistState = {},
                persistCoalesceWindowMs = 0L,
                onProactiveCard = { cardStore.insert(it) },
                nowMs = { historicalCreatedAtMs + 86_400_000L },
            )
            val conn = MacGatewayConnection("gw-1", "Cloud", listOf("127.0.0.1"), server.address.port, "fp", "dev-1")
            coordinator.restore(enabled = true, connection = conn, persisted = null)
            coordinator.pollOnce()

            val stored = cardStore.all().single()
            assertEquals(historicalCreatedAtMs, stored.receivedAt)
        } finally {
            server.stop(0)
        }
    }
}
