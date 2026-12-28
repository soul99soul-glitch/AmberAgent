package app.amber.feature.macgateway

import android.app.Application
import android.app.Notification
import android.content.Context
import android.content.ContextWrapper
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import app.amber.agent.data.db.AppDatabase
import app.amber.agent.PROACTIVE_ACTIVE_CHANNEL_ID
import app.amber.agent.PROACTIVE_PASSIVE_CHANNEL_ID
import app.amber.agent.PROACTIVE_URGENT_CHANNEL_ID
import app.amber.agent.PersonalAgentMainSessionStore
import app.amber.agent.RouteActivity
import app.amber.agent.data.db.fts.MessageFtsManager
import app.amber.ai.core.MessageRole
import app.amber.ai.ui.UIMessagePart
import app.amber.ai.ui.dialogueSourceLabel
import app.amber.core.files.FilesManager
import app.amber.core.infra.AppScope
import app.amber.core.model.Conversation
import app.amber.core.repository.ConversationRepository
import app.amber.core.repository.FilesRepository
import app.amber.core.service.ChatErrorStore
import app.amber.core.service.ConversationStore
import app.amber.core.service.PendingMessageQueue
import app.amber.core.service.PendingMessageStore
import app.amber.core.settings.Settings
import app.amber.core.settings.prefs.SettingsAggregator
import app.amber.core.settings.secret.SecretStore
import app.amber.core.sync.core.SyncRestoreWriteGate
import app.amber.review.ReflectionFixture
import com.sun.net.httpserver.HttpServer
import java.io.File
import java.net.InetSocketAddress
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.uuid.Uuid
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ProactivePushMessageTest {

    private val context: Context
        get() = ApplicationProvider.getApplicationContext()

    private val pairedConnection = MacGatewayConnection(
        gatewayId = "gw-cloud-1",
        name = "Cloud Amber",
        addrs = listOf("127.0.0.1"),
        port = 8443,
        fingerprint = "fp-1",
        deviceId = "dev-android-1",
    )

    private fun validProactiveData(
        signalId: String = "wt_signal_01",
        gatewayId: String = pairedConnection.gatewayId,
        deviceId: String = pairedConnection.deviceId,
        interruptionLevel: String = "active",
    ): Map<String, String> = mapOf(
        "amber_v" to "1",
        "type" to "proactive",
        "title" to "Release v2.0 published",
        "body" to "Your watched repository published a new tag.",
        "gateway_id" to gatewayId,
        "device_id" to deviceId,
        "signal_id" to signalId,
        "deep_link" to "amber://proactive/$signalId",
        "interruption_level" to interruptionLevel,
        "category" to "amber.proactive.card",
        "tag" to "proactive:$signalId",
    )

    private fun sampleCard(
        signalId: String = "wt_signal_01",
        notifiedAt: Long? = null,
        feedbackState: String? = null,
    ): ProactiveCard = ProactiveCard(
        gatewayId = pairedConnection.gatewayId,
        deviceId = pairedConnection.deviceId,
        eventId = "proactive:$signalId",
        signalId = signalId,
        seq = 10L,
        text = "Body",
        meta = ProactiveEventMeta(
            signalId = signalId,
            topicKey = "watchtower:1",
            category = "WATCHTOWER",
            title = "Release v2.0 published",
        ),
        receivedAt = 1_000L,
        notifiedAt = notifiedAt,
        feedbackState = feedbackState,
    )

    @Test
    fun `parses valid amber_v=1 proactive, approval, and generic payloads with length clamps`() {
        val longTitle = "T".repeat(140)
        val longBody = "B".repeat(250)
        val proactive = ProactivePushMessage.parseForPairing(
            data = validProactiveData() + mapOf("title" to longTitle, "body" to longBody),
            connection = pairedConnection,
        )
        assertNotNull(proactive)
        assertEquals(ProactivePushType.PROACTIVE, proactive!!.type)
        assertEquals(100, proactive.title.length)
        assertEquals(180, proactive.body.length)
        assertEquals("wt_signal_01", proactive.signalId)
        assertEquals("amber://proactive/wt_signal_01", proactive.canonicalProactiveDeepLink())

        val approval = ProactivePushMessage.parseForPairing(
            data = mapOf(
                "amber_v" to "1",
                "type" to "approval",
                "title" to "Approval required",
                "body" to "Confirm terminal action in app.",
                "gateway_id" to pairedConnection.gatewayId,
                "device_id" to pairedConnection.deviceId,
                "session_key" to "sess-1",
                "tool_call_id" to "tc-42",
                "work_item_id" to "wi-7",
                "high_risk" to "true",
                "interruption_level" to "time-sensitive",
                "tag" to "approval:tc-42",
            ),
            connection = pairedConnection,
        )
        assertNotNull(approval)
        assertEquals(ProactivePushType.APPROVAL, approval!!.type)
        assertEquals("tc-42", approval.toolCallId)
        assertEquals("wi-7", approval.workItemId)
        assertTrue(approval.highRisk)
        assertEquals(ProactiveInterruptionLevel.TIME_SENSITIVE, approval.interruptionLevel)

        val generic = ProactivePushMessage.parseForPairing(
            data = mapOf(
                "amber_v" to "1",
                "type" to "generic",
                "title" to "Sync notice",
                "body" to "Gateway connected.",
                "gateway_id" to pairedConnection.gatewayId,
                "device_id" to pairedConnection.deviceId,
                "interruption_level" to "passive",
            ),
            connection = pairedConnection,
        )
        assertNotNull(generic)
        assertEquals(ProactivePushType.GENERIC, generic!!.type)
        assertEquals(ProactiveInterruptionLevel.PASSIVE, generic.interruptionLevel)
    }

    @Test
    fun `drops payloads with missing fields, invalid signal_id, or mismatched gateway or device`() {
        val base = validProactiveData()

        // Missing or wrong amber_v
        assertNull(ProactivePushMessage.parse(base - "amber_v"))
        assertNull(ProactivePushMessage.parse(base + ("amber_v" to "2")))

        // Missing required fields
        assertNull(ProactivePushMessage.parse(base - "type"))
        assertNull(ProactivePushMessage.parse(base + ("type" to "unknown")))
        assertNull(ProactivePushMessage.parse(base - "title"))
        assertNull(ProactivePushMessage.parse(base + ("title" to "   ")))
        assertNull(ProactivePushMessage.parse(base - "body"))
        assertNull(ProactivePushMessage.parse(base - "gateway_id"))
        assertNull(ProactivePushMessage.parse(base - "device_id"))
        assertNull(ProactivePushMessage.parse(base - "signal_id"))

        // Invalid signal_id values
        val badSignalIds = listOf(
            "",
            " ",
            "../etc",
            "sig/extra",
            "sig?x=1",
            "sig#frag",
            "sig.dot",
            "sig with space",
            "a".repeat(49),
        )
        for (bad in badSignalIds) {
            assertNull("Expected rejection for signal_id=$bad", ProactivePushMessage.parse(base + ("signal_id" to bad)))
        }

        // Pairing mismatch drops silently
        assertNull(ProactivePushMessage.parseForPairing(base, connection = null))
        assertNull(
            ProactivePushMessage.parseForPairing(
                base + ("gateway_id" to "gw-other"),
                connection = pairedConnection,
            ),
        )
        assertNull(
            ProactivePushMessage.parseForPairing(
                base + ("device_id" to "dev-other"),
                connection = pairedConnection,
            ),
        )
    }

    @Test
    fun `maps three interruption levels to three frozen proactive channels`() {
        assertEquals(
            PROACTIVE_PASSIVE_CHANNEL_ID,
            ProactiveNotificationPresenter.channelIdFor(ProactiveInterruptionLevel.PASSIVE),
        )
        assertEquals(
            PROACTIVE_ACTIVE_CHANNEL_ID,
            ProactiveNotificationPresenter.channelIdFor(ProactiveInterruptionLevel.ACTIVE),
        )
        assertEquals(
            PROACTIVE_URGENT_CHANNEL_ID,
            ProactiveNotificationPresenter.channelIdFor(ProactiveInterruptionLevel.TIME_SENSITIVE),
        )
    }

    @Test
    fun `approval notification exposes only open-app action and never an approve button`() {
        val presenter = ProactiveNotificationPresenter(
            context = context,
            awaitGatewayReady = {},
            currentConnection = { pairedConnection },
            isCloudMainStageVisible = { false },
            requestImmediatePoll = {},
            alreadyHandled = { _, _, _ -> false },
            markCardNotified = { _, _, _, _ -> },
            hasNotificationPermission = { true },
            notifyPlatform = { _, _, _ -> },
        )
        val approvalMsg = ProactivePushMessage.parseForPairing(
            data = mapOf(
                "amber_v" to "1",
                "type" to "approval",
                "title" to "High-risk command",
                "body" to "Needs in-app approval.",
                "gateway_id" to pairedConnection.gatewayId,
                "device_id" to pairedConnection.deviceId,
                "tool_call_id" to "tc_999",
                "high_risk" to "true",
                "interruption_level" to "time-sensitive",
            ),
            connection = pairedConnection,
        )!!

        val built = presenter.buildNotification(approvalMsg)
        assertEquals(PROACTIVE_URGENT_CHANNEL_ID, built.channelId)
        assertEquals(1, built.actions.size)
        val onlyAction = built.actions.single()
        assertEquals(BuiltProactiveNotification.ActionKind.OPEN_APPROVAL, onlyAction.kind)
        assertEquals(RouteActivity::class.java.name, onlyAction.intent.component?.className)
        assertFalse(onlyAction.title.contains("批准", ignoreCase = true) && !onlyAction.title.contains("App", ignoreCase = true))
        assertEquals(1, built.notification.actions.size)
    }

    @Test
    fun `proactive notification PendingIntent requestCodes and data URIs are unique across gateway, signal, and action`() {
        val presenter = ProactiveNotificationPresenter(
            context = context,
            awaitGatewayReady = {},
            currentConnection = { pairedConnection },
            isCloudMainStageVisible = { false },
            requestImmediatePoll = {},
            alreadyHandled = { _, _, _ -> false },
            markCardNotified = { _, _, _, _ -> },
            hasNotificationPermission = { true },
            notifyPlatform = { _, _, _ -> },
        )
        val msg1 = ProactivePushMessage.parse(validProactiveData(signalId = "sig_1", gatewayId = "gw-1"))!!
        val msg2 = ProactivePushMessage.parse(validProactiveData(signalId = "sig_2", gatewayId = "gw-1"))!!
        val msg3 = ProactivePushMessage.parse(validProactiveData(signalId = "sig_1", gatewayId = "gw-2"))!!

        val built1 = presenter.buildNotification(msg1)
        val built2 = presenter.buildNotification(msg2)
        val built3 = presenter.buildNotification(msg3)

        // Direct Activity PendingIntent for "Let Amber handle" (no trampoline)
        val act1 = built1.actions.first { it.kind == BuiltProactiveNotification.ActionKind.ACT }
        assertEquals(RouteActivity::class.java.name, act1.intent.component?.className)
        assertEquals("amber://proactive/sig_1", act1.intent.dataString)
        assertEquals("gw-1|sig_1|act".hashCode(), act1.requestCode)

        // Snooze and Mute point explicitly to ProactiveNotificationActionReceiver with distinct data URIs
        val snooze1 = built1.actions.first { it.kind == BuiltProactiveNotification.ActionKind.SNOOZE }
        val mute1 = built1.actions.first { it.kind == BuiltProactiveNotification.ActionKind.MUTE }
        val snooze2 = built2.actions.first { it.kind == BuiltProactiveNotification.ActionKind.SNOOZE }
        val snooze3 = built3.actions.first { it.kind == BuiltProactiveNotification.ActionKind.SNOOZE }

        assertEquals(ProactiveNotificationActionReceiver::class.java.name, snooze1.intent.component?.className)
        assertEquals(ProactiveNotificationActionReceiver::class.java.name, mute1.intent.component?.className)
        assertEquals(ACTION_PROACTIVE_SNOOZE, snooze1.intent.action)
        assertEquals(ACTION_PROACTIVE_MUTE, mute1.intent.action)
        assertEquals("gw-1|sig_1|$ACTION_PROACTIVE_SNOOZE".hashCode(), snooze1.requestCode)
        assertEquals("gw-1|sig_1|$ACTION_PROACTIVE_MUTE".hashCode(), mute1.requestCode)

        // Same signal after re-pairing must never update a prior, still-clickable token's extras.
        val repaired = presenter.buildNotification(msg1.copy(deviceId = "new-device"))
        for (oldAction in built1.actions) {
            val newAction = repaired.actions.single { it.kind == oldAction.kind }
            assertFalse(oldAction.intent.filterEquals(newAction.intent))
        }

        // Distinct request codes AND non-equal Intent filters (extras are ignored by Android PendingIntent matching)
        val codes = setOf(act1.requestCode, snooze1.requestCode, mute1.requestCode, snooze2.requestCode, snooze3.requestCode)
        assertEquals(5, codes.size)
        assertFalse(snooze1.intent.filterEquals(snooze2.intent))
        assertFalse(snooze1.intent.filterEquals(snooze3.intent))
        assertFalse(snooze1.intent.filterEquals(mute1.intent))
        assertNotEquals(snooze1.intent.dataString, snooze2.intent.dataString)
    }

    @Test
    fun `foreground visible cloud main stage suppresses banner and only triggers immediate poll`() = runBlocking {
        val posted = CopyOnWriteArrayList<Triple<String, Int, Notification>>()
        val pollReasons = CopyOnWriteArrayList<String>()
        val marked = CopyOnWriteArrayList<String>()

        val presenter = ProactiveNotificationPresenter(
            context = context,
            awaitGatewayReady = {},
            currentConnection = { pairedConnection },
            isCloudMainStageVisible = { true },
            requestImmediatePoll = { pollReasons += it },
            alreadyHandled = { _, _, _ -> false },
            markCardNotified = { _, _, signalId, _ -> marked += signalId },
            hasNotificationPermission = { true },
            notifyPlatform = { tag, id, n -> posted += Triple(tag, id, n) },
        )

        val outcome = presenter.handleIncomingDataPush(validProactiveData(signalId = "sig_fg_1"))
        assertEquals(ProactivePushPresentationOutcome.SuppressedForegroundPolled, outcome)
        assertTrue(posted.isEmpty())
        assertTrue(marked.isEmpty())
        assertEquals(listOf("push"), pollReasons)
    }

    @Test
    fun `background handoff queues only the paired handoff and posts a direct activity link`() = runBlocking {
        val posted = mutableListOf<Notification>()
        val queued = mutableListOf<ProactivePushMessage>()
        var permission = true
        val presenter = ProactiveNotificationPresenter(
            context = context,
            awaitGatewayReady = {},
            currentConnection = { pairedConnection },
            isCloudMainStageVisible = { false },
            requestImmediatePoll = {},
            alreadyHandled = { _, _, _ -> false },
            markCardNotified = { _, _, _, _ -> },
            hasNotificationPermission = { permission },
            notifyPlatform = { _, _, notification -> posted += notification },
            onCrossDevicePushWake = { queued += it },
        )
        val handoff = validProactiveData() - "signal_id" - "deep_link" + mapOf(
            "type" to "handoff",
            "handoff_id" to "ho-ios-01",
            "conversation_id" to "foreign-conversation-id",
            "tag" to "handoff:ho-ios-01",
        )

        assertEquals(
            ProactivePushPresentationOutcome.DroppedInvalidOrMismatched,
            presenter.handleIncomingDataPush(handoff + ("device_id" to "different-device")),
        )
        assertTrue(queued.isEmpty())
        assertTrue(posted.isEmpty())

        assertTrue(presenter.handleIncomingDataPush(handoff) is ProactivePushPresentationOutcome.Notified)
        val launch = shadowOf(posted.single().contentIntent).savedIntent
        assertEquals("amber://handoff/ho-ios-01", launch.dataString)
        assertEquals(RouteActivity::class.java.name, launch.component?.className)
        assertEquals(pairedConnection.gatewayId, queued.single().gatewayId)
        assertEquals("ho-ios-01", queued.single().handoffId)

        permission = false
        assertEquals(
            ProactivePushPresentationOutcome.SuppressedNoPermission,
            presenter.handleIncomingDataPush(handoff),
        )
        assertEquals(2, queued.size)
        assertEquals(1, posted.size)
    }

    @Test
    fun `only resumed cloud stages matching the current pairing suppress notifications`() {
        val first = Any()
        val second = Any()
        val other = pairedConnection.copy(deviceId = "new-device")
        try {
            ProactiveForegroundStageTracker.enter(first, pairedConnection)
            ProactiveForegroundStageTracker.enter(second, other)
            assertTrue(ProactiveForegroundStageTracker.isVisible(pairedConnection))
            ProactiveForegroundStageTracker.leave(first)
            assertFalse(ProactiveForegroundStageTracker.isVisible(pairedConnection))
            assertTrue(ProactiveForegroundStageTracker.isVisible(other))
        } finally {
            ProactiveForegroundStageTracker.leave(first)
            ProactiveForegroundStageTracker.leave(second)
        }
        assertFalse(ProactiveForegroundStageTracker.isVisible(other))
    }

    @Test
    fun `late push for already-handled or already-notified card does not re-notify`() = runBlocking {
        val posted = CopyOnWriteArrayList<Triple<String, Int, Notification>>()
        val marked = CopyOnWriteArrayList<String>()
        val cards = mutableMapOf(
            "sig_handled" to sampleCard(signalId = "sig_handled", feedbackState = "opened"),
            "sig_notified" to sampleCard(signalId = "sig_notified", notifiedAt = 9_999L),
        )

        val presenter = ProactiveNotificationPresenter(
            context = context,
            awaitGatewayReady = {},
            currentConnection = { pairedConnection },
            isCloudMainStageVisible = { false },
            requestImmediatePoll = {},
            alreadyHandled = { _, _, signalId -> cards[signalId]?.let { it.notifiedAt != null || it.feedbackState != null } == true },
            markCardNotified = { _, _, signalId, _ -> marked += signalId },
            hasNotificationPermission = { true },
            notifyPlatform = { tag, id, n -> posted += Triple(tag, id, n) },
        )

        assertEquals(
            ProactivePushPresentationOutcome.SuppressedAlreadyHandled,
            presenter.handleIncomingDataPush(validProactiveData(signalId = "sig_handled")),
        )
        assertEquals(
            ProactivePushPresentationOutcome.SuppressedAlreadyHandled,
            presenter.handleIncomingDataPush(validProactiveData(signalId = "sig_notified")),
        )
        assertTrue(posted.isEmpty())
        assertTrue(marked.isEmpty())

        // Fresh signal not yet notified/handled succeeds and records markNotified.
        val freshOutcome = presenter.handleIncomingDataPush(
            validProactiveData(signalId = "sig_fresh", interruptionLevel = "passive"),
        )
        assertTrue(freshOutcome is ProactivePushPresentationOutcome.Notified)
        assertEquals(
            PROACTIVE_PASSIVE_CHANNEL_ID,
            (freshOutcome as ProactivePushPresentationOutcome.Notified).channelId,
        )
        assertEquals(1, posted.size)
        assertEquals(listOf("sig_fresh"), marked)
    }

    @Test
    fun `handoff zero-body notification copy matches spec section 3_3 and never leaks chat body`() {
        val roundtripMsg = ProactivePushMessage.parseForPairing(
            data = mapOf(
                "amber_v" to "1",
                "type" to "handoff",
                "title" to "来自 iPhone 18 Pro 的消息",
                "body" to "点击查看并自动回复",
                "gateway_id" to pairedConnection.gatewayId,
                "device_id" to pairedConnection.deviceId,
                "handoff_id" to "hnd_rt_1",
                "handoff_kind" to "continue",
                "roundtrip_id" to "rt_1234",
                "auto_return" to "true",
            ),
            connection = pairedConnection,
        )!!
        assertEquals("rt_1234", roundtripMsg.roundtripId)
        assertTrue(roundtripMsg.autoReturn)
        assertEquals(
            "来自 iPhone 18 Pro 的消息" to "点击查看并自动回复",
            ProactiveNotificationPresenter.formatZeroBodyHandoffNotificationCopy(roundtripMsg),
        )

        val returnMsg = ProactivePushMessage.parseForPairing(
            data = mapOf(
                "amber_v" to "1",
                "type" to "handoff",
                "title" to "来自 小米 15 的回复",
                "body" to "已带回原对话，点击查看",
                "gateway_id" to pairedConnection.gatewayId,
                "device_id" to pairedConnection.deviceId,
                "handoff_id" to "hnd_ret_1",
                "handoff_kind" to "return_result",
                "roundtrip_id" to "rt_1234",
            ),
            connection = pairedConnection,
        )!!
        assertEquals(
            "来自 小米 15 的回复" to "已带回原对话，点击查看",
            ProactiveNotificationPresenter.formatZeroBodyHandoffNotificationCopy(returnMsg),
        )

        val legacyMsg = ProactivePushMessage.parseForPairing(
            data = mapOf(
                "amber_v" to "1",
                "type" to "handoff",
                "title" to "来自 MacBook Pro 的对话接力",
                "body" to "点击继续对话",
                "gateway_id" to pairedConnection.gatewayId,
                "device_id" to pairedConnection.deviceId,
                "handoff_id" to "hnd_leg_1",
                "handoff_kind" to "continue",
            ),
            connection = pairedConnection,
        )!!
        assertEquals(
            "来自 MacBook Pro 的对话接力" to "点击继续对话",
            ProactiveNotificationPresenter.formatZeroBodyHandoffNotificationCopy(legacyMsg),
        )

        // Rogue chat content in title/body must never leak into the system notification
        val rogueMsg = roundtripMsg.copy(title = "私密密码是 123456", body = "详细聊天正文")
        val (safeTitle, safeBody) = ProactiveNotificationPresenter.formatZeroBodyHandoffNotificationCopy(rogueMsg)
        assertFalse(safeTitle.contains("123456"))
        assertFalse(safeBody.contains("详细聊天正文"))
        assertEquals("点击查看并自动回复", safeBody)
    }

    @Test fun silentReturnWakesIngestionWithoutPostingNotification() = runBlocking {
        var wakes = 0
        val presenter = ProactiveNotificationPresenter(
            context = context, awaitGatewayReady = {},
            currentConnection = { pairedConnection }, isCloudMainStageVisible = { false },
            requestImmediatePoll = {}, alreadyHandled = { _, _, _ -> false }, markCardNotified = { _, _, _, _ -> },
            hasNotificationPermission = { true }, notifyPlatform = { _, _, _ -> error("unexpected notification") },
            silentDelivery = { it.roundtripId == "rt_1234" }, onCrossDevicePushWake = { wakes++ },
        )
        val outcome = presenter.handleIncomingDataPush(mapOf("amber_v" to "1", "type" to "handoff",
            "gateway_id" to pairedConnection.gatewayId, "device_id" to pairedConnection.deviceId,
            "handoff_id" to "hnd_ret_1", "handoff_kind" to "return_result", "roundtrip_id" to "rt_1234",
            "title" to "回复", "body" to "点击查看"))
        assertEquals(ProactivePushPresentationOutcome.SuppressedAlreadyHandled, outcome)
        assertEquals(1, wakes)
    }

    @Test
    fun `roundtrip background fcm persists before ack resumes on foreground retries return and deduplicates return_result`() = runBlocking {
        CrossDeviceRoundtripReplyStore.resetForTest()
        CrossDeviceContinuityStore.resetForTest()
        HandoffOriginStore.resetForTest()

        val tempDir = Files.createTempDirectory("amber-roundtrip-e2e").toFile()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val foreground = MutableStateFlow(false)
        val deletedIds = CopyOnWriteArrayList<String>()
        val postedReturns = CopyOnWriteArrayList<String>()
        val postAttempts = AtomicInteger(0)
        val triggeredReplies = CopyOnWriteArrayList<Pair<Uuid, String>>()

        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val convId = Uuid.random()
        val originConvId = Uuid.random()
        val deletedConvId = Uuid.random()

        val currentHandoffsJson = java.util.concurrent.atomic.AtomicReference(
            """
                [
                  {
                    "id": "hnd_bg_01",
                    "kind": "continue",
                    "roundtripId": "rt_bg_01",
                    "autoReturn": true,
                    "sourceConversationId": "$originConvId",
                    "sourceDeviceId": "iphone-18-pro",
                    "sourceDeviceName": "iPhone 18 Pro",
                    "sourcePlatform": "ios",
                    "targetDeviceId": "xiaomi-15",
                    "summary": "帮我查一下明天北京天气",
                    "pendingTask": "帮我查一下明天北京天气",
                    "messages": [
                      { "role": "user", "text": "帮我查一下明天北京天气" }
                    ],
                    "createdAtMs": ${System.currentTimeMillis()},
                    "expiresAtMs": 9999999999999
                  }
                ]
            """.trimIndent(),
        )

        server.createContext("/v2/handoff") { ex ->
            when (ex.requestMethod.uppercase()) {
                "POST" -> {
                    val reqBody = ex.requestBody.bufferedReader().use { it.readText() }
                    val attempt = postAttempts.incrementAndGet()
                    if (attempt == 1) {
                        // First attempt fails with transient 503 -> triggers backoff retry
                        val err = """{"error":"service_unavailable"}""".toByteArray()
                        ex.sendResponseHeaders(503, err.size.toLong())
                        ex.responseBody.use { it.write(err) }
                    } else {
                        postedReturns += reqBody
                        val resp = """
                            {
                              "id": "hnd_ret_created",
                              "kind": "return_result",
                              "roundtripId": "rt_bg_01",
                              "autoReturn": false,
                              "summary": "明天北京晴，10-20°C。",
                              "sourceDeviceId": "xiaomi-15",
                              "sourceDeviceName": "小米 15",
                              "sourcePlatform": "android",
                              "targetDeviceId": "iphone-18-pro",
                              "targetConversationId": "$originConvId",
                              "createdAtMs": 2000,
                              "expiresAtMs": 9999999999999
                            }
                        """.trimIndent().toByteArray()
                        ex.sendResponseHeaders(200, resp.size.toLong())
                        ex.responseBody.use { it.write(resp) }
                    }
                }
                "DELETE" -> {
                    val id = ex.requestURI.path.substringAfterLast('/')
                    deletedIds += id
                    val resp = """{"deleted":true,"id":"$id"}""".toByteArray()
                    ex.sendResponseHeaders(200, resp.size.toLong())
                    ex.responseBody.use { it.write(resp) }
                }
                else -> {
                    val resp = """{"items":${currentHandoffsJson.get()},"serverTimeMs":2000}""".toByteArray()
                    ex.sendResponseHeaders(200, resp.size.toLong())
                    ex.responseBody.use { it.write(resp) }
                }
            }
        }
        server.createContext("/v2/cross-device/inbox") { ex ->
            val resp = """{"approvals":[],"handoffs":${currentHandoffsJson.get()},"relays":[],"serverTimeMs":2000}""".toByteArray()
            ex.sendResponseHeaders(200, resp.size.toLong())
            ex.responseBody.use { it.write(resp) }
        }
        server.createContext("/v1/status") { ex ->
            val resp = """{"gateway":{"id":"gw-1","name":"Cloud"},"device":{"id":"xiaomi-15","name":"小米 15"}}""".toByteArray()
            ex.sendResponseHeaders(200, resp.size.toLong())
            ex.responseBody.use { it.write(resp) }
        }
        server.start()

        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        db.openHelper.writableDatabase.execSQL(
            "CREATE TABLE IF NOT EXISTS message_fts(text TEXT, node_id TEXT, message_id TEXT, conversation_id TEXT, title TEXT, update_at TEXT)",
        )
        db.openHelper.writableDatabase.execSQL(
            "CREATE TABLE IF NOT EXISTS conversation_title_fts(title TEXT, conversation_id TEXT, update_at TEXT)",
        )
        val gate = SyncRestoreWriteGate()
        val files = FilesManager(context, FilesRepository(db.managedFileDao()), AppScope(), gate)
        val convRepo = ConversationRepository(
            conversationDAO = db.conversationDao(),
            messageNodeDAO = db.messageNodeDao(),
            messageStatsDAO = db.messageStatsDao(),
            favoriteDAO = db.favoriteDao(),
            database = db,
            filesManager = files,
            messageFtsManager = MessageFtsManager(db),
            restoreWriteGate = gate,
        )
        convRepo.insertConversation(Conversation.ofId(convId).copy(title = "主对话"))
        convRepo.insertConversation(Conversation.ofId(originConvId).copy(title = "原对话"))
        val aggregator = ReflectionFixture.allocate<SettingsAggregator>()
        ReflectionFixture.set(aggregator, "_settingsFlow", MutableStateFlow(Settings()))
        val pendingStore = PendingMessageStore(
            object : ContextWrapper(context) { override fun getFilesDir() = tempDir },
            Json,
        )
        val pendingQueue = PendingMessageQueue(scope, pendingStore, gate)
        val convStore = ConversationStore(convRepo, aggregator, scope, files, pendingQueue, ChatErrorStore(), gate)

        try {
            val prefsFile = File(tempDir, "mac_gw_rt.preferences_pb")
            val dataStore = PreferenceDataStoreFactory.create(scope = scope) { prefsFile }
            val secretStore = SecretStore(
                object : app.amber.core.settings.secret.SecretStoreBackend {
                    private val m = LinkedHashMap<String, String>()
                    override fun get(key: String) = m[key]
                    override fun put(key: String, value: String) { m[key] = value }
                    override fun remove(key: String) { m.remove(key) }
                    override fun keys() = m.keys.toSet()
                },
                object : app.amber.core.settings.secret.SecretCipher {
                    override fun encrypt(plaintext: String) = plaintext
                    override fun decrypt(stored: String) = stored
                },
            )
            GatewayTokenVault(secretStore).write("gw-1", "tok-1")
            val conn = MacGatewayConnection(
                gatewayId = "gw-1",
                deviceId = "xiaomi-15",
                name = "Amber Cloud",
                addrs = listOf("127.0.0.1"),
                port = server.address.port,
                fingerprint = "unused",
                role = GatewayEndpointRole.CLOUD,
            )
            dataStore.edit { prefs ->
                prefs[stringPreferencesKey("connection")] =
                    MacGatewayJson.encodeToString(MacGatewayConnection.serializer(), conn)
            }
            val macRepo = MacGatewayRepository(
                context = context,
                appScope = scope,
                secretStore = secretStore,
                dataStore = dataStore,
                foregroundFlow = foreground,
                clientFactory = { c, token ->
                    MacGatewayClient(
                        addrs = c.addrs,
                        port = c.port,
                        fingerprint = c.fingerprint,
                        token = token,
                        scheme = "http",
                        endpointRole = c.role ?: GatewayEndpointRole.CLOUD,
                    )
                },
                backgroundDispatcher = Dispatchers.IO,
                todoSyncStateStore = InMemoryTodoSyncStateStore(),
                deviceContextPrefStore = InMemoryDeviceContextPreferenceStore(),
            )
            macRepo.awaitReady()
            val generation = macRepo.connectionGeneration.value

            val mainStore = ReflectionFixture.allocate<PersonalAgentMainSessionStore>()
            val coordinator = CrossDeviceHandoffCoordinator(
                context = context,
                appScope = scope,
                macGatewayRepository = macRepo,
                conversationStore = convStore,
                filesManager = files,
                mainSessionStore = mainStore,
                chatServiceProvider = { error("not used in override test") },
                returnRetryDelaysMs = listOf(10L, 10L),
                localDeviceNameProvider = { "小米 15" },
                triggerRoundtripReplyOverride = { cid, rtId ->
                    triggeredReplies += (cid to rtId)
                    true
                },
            )
            coordinator.setActiveConversation(convId)
            coordinator.start()

            // 1. Background FCM poll + ingest: persists user bubble + PendingRoundtripReply BEFORE ACK, does NOT run LLM in background
            val inbox = macRepo.pollCrossDeviceInbox(expectedGeneration = generation, fullSnapshot = true)
            assertNotNull(inbox)
            assertTrue(coordinator.ingestPushedHandoff("hnd_bg_01", generation))
            assertEquals(listOf("hnd_bg_01"), deletedIds)
            assertTrue("Must not trigger LLM while backgrounded", triggeredReplies.isEmpty())
            assertEquals(convId, coordinator.conversationForHandoff("hnd_bg_01"))

            val bMessages = convRepo.getConversationById(convId)!!.currentMessages
            assertEquals(1, bMessages.size)
            assertEquals(MessageRole.USER, bMessages.single().role)
            assertEquals("来自 iPhone 18 Pro", bMessages.single().dialogueSourceLabel)
            assertEquals("帮我查一下明天北京天气", (bMessages.single().parts.single() as UIMessagePart.Text).text)

            val persistedPending = CrossDeviceRoundtripReplyStore.get(context, "rt_bg_01")
            assertNotNull(persistedPending)
            assertEquals(RoundtripReplyState.PENDING_REPLY, persistedPending!!.state)

            // 2. Duplicate delivery with different handoffId but same roundtripId -> idempotently ACKed, zero duplicate user messages
            currentHandoffsJson.set(
                """
                    [
                      {
                        "id": "hnd_bg_01_dup",
                        "kind": "continue",
                        "roundtripId": "rt_bg_01",
                        "autoReturn": true,
                        "sourceConversationId": "$originConvId",
                        "sourceDeviceId": "iphone-18-pro",
                        "sourceDeviceName": "iPhone 18 Pro",
                        "sourcePlatform": "ios",
                        "targetDeviceId": "xiaomi-15",
                        "summary": "帮我查一下明天北京天气",
                        "pendingTask": "帮我查一下明天北京天气",
                        "messages": [
                          { "role": "user", "text": "帮我查一下明天北京天气" }
                        ],
                        "createdAtMs": 1005,
                        "expiresAtMs": 9999999999999
                      }
                    ]
                """.trimIndent(),
            )
            assertNotNull(macRepo.pollCrossDeviceInbox(expectedGeneration = generation, fullSnapshot = true))
            assertTrue(coordinator.ingestPushedHandoff("hnd_bg_01_dup", generation))
            assertEquals(1, convRepo.getConversationById(convId)!!.currentMessages.size)
            assertTrue("hnd_bg_01_dup" in deletedIds)

            // 3. Returning to foreground immediately auto-triggers the persisted roundtrip reply
            foreground.value = true
            withTimeout(3_000L) {
                while (triggeredReplies.isEmpty()) delay(20L)
            }
            assertEquals(listOf(convId to "rt_bg_01"), triggeredReplies.toList())

            // 4. Auto-return delivery retries transient 503 and sends return_result(autoReturn=false)
            assertNotNull(CrossDeviceRoundtripReplyStore.tryBeginReplying(context, "rt_bg_01"))
            val pendingReturn = CrossDeviceRoundtripReplyStore.markPendingReturn(
                context = context,
                roundtripId = "rt_bg_01",
                replyText = "明天北京晴，10-20°C。",
            )!!
            assertTrue(coordinator.deliverReturnResult(pendingReturn))
            assertEquals(2, postAttempts.get())
            assertEquals(1, postedReturns.size)
            val postedJson = MacGatewayJson.parseToJsonElement(postedReturns.single()).jsonObject
            assertEquals("return_result", postedJson["kind"]?.jsonPrimitive?.content)
            assertEquals("rt_bg_01", postedJson["roundtripId"]?.jsonPrimitive?.content)
            assertEquals("false", postedJson["autoReturn"]?.jsonPrimitive?.content)
            assertEquals("iphone-18-pro", postedJson["targetDeviceId"]?.jsonPrimitive?.content)
            assertEquals(originConvId.toString(), postedJson["targetConversationId"]?.jsonPrimitive?.content)
            assertEquals(RoundtripReplyState.RETURNED, CrossDeviceRoundtripReplyStore.get(context, "rt_bg_01")?.state)

            // 5. A-side applyReturnResultHandoff deduplicates by roundtripId across distinct handoffIds & triggers 0 LLM turns
            // 6. return_result targeting a deleted conversation discards safely & ACKs without error
            currentHandoffsJson.set(
                """
                    [
                      {
                        "id": "hnd_ret_a1",
                        "kind": "return_result",
                        "roundtripId": "rt_ret_dedup",
                        "autoReturn": false,
                        "summary": "明天北京晴，10-20°C。",
                        "messages": [
                          { "role": "assistant", "text": "明天北京晴，10-20°C。" }
                        ],
                        "sourceDeviceId": "iphone-18-pro",
                        "sourceDeviceName": "iPhone 18 Pro",
                        "sourcePlatform": "ios",
                        "targetDeviceId": "xiaomi-15",
                        "targetConversationId": "$originConvId",
                        "createdAtMs": ${System.currentTimeMillis() - 10_000 + 3000},
                        "expiresAtMs": 9999999999999
                      },
                      {
                        "id": "hnd_ret_a2",
                        "kind": "return_result",
                        "roundtripId": "rt_ret_dedup",
                        "autoReturn": false,
                        "summary": "明天北京晴，10-20°C。",
                        "messages": [
                          { "role": "assistant", "text": "明天北京晴，10-20°C。" }
                        ],
                        "sourceDeviceId": "iphone-18-pro",
                        "sourceDeviceName": "iPhone 18 Pro",
                        "sourcePlatform": "ios",
                        "targetDeviceId": "xiaomi-15",
                        "targetConversationId": "$originConvId",
                        "createdAtMs": ${System.currentTimeMillis() - 10_000 + 3001},
                        "expiresAtMs": 9999999999999
                      },
                      {
                        "id": "hnd_ret_deleted",
                        "kind": "return_result",
                        "roundtripId": "rt_deleted",
                        "autoReturn": false,
                        "summary": "忽略已删除会话",
                        "messages": [
                          { "role": "assistant", "text": "忽略已删除会话" }
                        ],
                        "sourceDeviceId": "iphone-18-pro",
                        "sourceDeviceName": "iPhone 18 Pro",
                        "sourcePlatform": "ios",
                        "targetDeviceId": "xiaomi-15",
                        "targetConversationId": "$deletedConvId",
                        "createdAtMs": ${System.currentTimeMillis() - 10_000 + 3002},
                        "expiresAtMs": 9999999999999
                      }
                    ]
                """.trimIndent(),
            )
            assertNotNull(macRepo.pollCrossDeviceInbox(expectedGeneration = generation, fullSnapshot = true))
            withTimeout(3_000L) {
                while ("hnd_ret_a1" !in deletedIds || "hnd_ret_a2" !in deletedIds || "hnd_ret_deleted" !in deletedIds) {
                    delay(20L)
                }
            }
            val originMessages = convRepo.getConversationById(originConvId)!!.currentMessages
            assertEquals(1, originMessages.size)
            assertEquals(MessageRole.ASSISTANT, originMessages.single().role)
            assertEquals("iPhone 18 Pro", originMessages.single().dialogueSourceLabel)
            assertEquals("明天北京晴，10-20°C。", (originMessages.single().parts.single() as UIMessagePart.Text).text)
            // Zero new reply turns triggered by return_result (anti-ping-pong)
            assertEquals(1, triggeredReplies.size)
        } finally {
            convStore.cleanup()
            pendingQueue.cleanup()
            scope.cancel()
            db.close()
            server.stop(0)
            tempDir.deleteRecursively()
            CrossDeviceRoundtripReplyStore.resetForTest()
        }
    }
}
