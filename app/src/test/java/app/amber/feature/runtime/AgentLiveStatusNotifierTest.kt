package app.amber.feature.runtime

import android.Manifest
import android.app.Application
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.drawable.Icon
import androidx.core.app.NotificationCompat
import androidx.core.graphics.drawable.toBitmap
import androidx.test.core.app.ApplicationProvider
import app.amber.agent.CHAT_COMPLETED_NOTIFICATION_CHANNEL_ID
import app.amber.agent.CHAT_LIVE_UPDATE_NOTIFICATION_CHANNEL_ID
import app.amber.agent.feature.runtime.AgentNotificationActionReceiver
import app.amber.ai.core.MessageRole
import app.amber.ai.ui.ToolApprovalState
import app.amber.ai.ui.UIMessage
import app.amber.ai.ui.UIMessagePart
import app.amber.core.utils.XiaomiSuperIsland
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.ByteArrayOutputStream
import java.io.IOException
import kotlin.uuid.Uuid

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class AgentLiveStatusNotifierTest {
    private lateinit var context: Application
    private lateinit var manager: NotificationManager
    private lateinit var notifier: AgentLiveStatusNotifier
    private val conversationId = Uuid.parse("11111111-2222-3333-4444-555555555555")

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        manager = context.getSystemService(NotificationManager::class.java)
        shadowOf(context).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        manager.createNotificationChannel(
            NotificationChannel(
                CHAT_LIVE_UPDATE_NOTIFICATION_CHANNEL_ID,
                "Live generation",
                NotificationManager.IMPORTANCE_LOW,
            ),
        )
        manager.createNotificationChannel(
            NotificationChannel(CHAT_COMPLETED_NOTIFICATION_CHANNEL_ID, "Completed", NotificationManager.IMPORTANCE_DEFAULT),
        )
        notifier = AgentLiveStatusNotifier(context, NotificationApprovalTokenRegistry())
        // Availability is an OEM capability probe. Keep the real serialization/build path,
        // but supply a positive probe result so the test can inspect the actual island extras.
        setIslandAvailability(System.currentTimeMillis() to true)
    }

    @After
    fun tearDown() {
        manager.cancelAll()
        setIslandAvailability(null)
    }

    @Test
    fun `inline reply action allows Android to attach RemoteInput`() {
        notify(
            parts = listOf(
                UIMessagePart.Tool(
                    toolCallId = "question-call",
                    toolName = "ask_user",
                    input = """{"questions":[{"question":"Continue?","options":["Yes","No"]}]}""",
                    approvalState = ToolApprovalState.Pending,
                ),
            ),
        )

        val action = notification().actions.single()
        assertEquals(
            AgentNotificationActionReceiver.EXTRA_REPLY_TEXT,
            action.remoteInputs.single().resultKey,
        )
        assertFalse("inline replies require a mutable PendingIntent", action.actionIntent.isImmutable)
        val intent = shadowOf(action.actionIntent).savedIntent
        assertEquals(AgentNotificationActionReceiver::class.java.name, intent.component?.className)
        assertEquals(AgentNotificationActionReceiver.ACTION_REPLY_ASK_USER, intent.action)
        assertNotNull(intent.getStringExtra(AgentNotificationActionReceiver.EXTRA_APPROVAL_TOKEN))
    }

    @Test
    fun `approval actions remain immutable and share the one time decision token`() {
        notify(
            parts = listOf(
                UIMessagePart.Tool(
                    toolCallId = "terminal-call",
                    toolName = "terminal_execute",
                    input = """{"command":"echo safe"}""",
                    approvalState = ToolApprovalState.Pending,
                ),
            ),
        )

        val actions = notification().actions
        assertEquals(2, actions.size)
        assertTrue(actions.all { it.actionIntent.isImmutable })
        val tokens = actions.map {
            shadowOf(it.actionIntent).savedIntent
                .getStringExtra(AgentNotificationActionReceiver.EXTRA_APPROVAL_TOKEN)
        }
        assertNotNull(tokens.first())
        assertEquals(tokens.first(), tokens.last())
    }

    @Test
    fun `saved stop action keeps its original run when a successor notification is posted`() {
        notify(parts = listOf(UIMessagePart.Text("First reply")), runId = "run-1")
        val first = notification().actions.single().actionIntent
        notifier.cancel(conversationId)

        notify(parts = listOf(UIMessagePart.Text("Next reply")), runId = "run-2")
        val successor = notification().actions.single().actionIntent

        assertEquals("run-1", shadowOf(first).savedIntent.getStringExtra(AgentNotificationActionReceiver.EXTRA_RUN_ID))
        assertEquals("run-2", shadowOf(successor).savedIntent.getStringExtra(AgentNotificationActionReceiver.EXTRA_RUN_ID))
    }

    @Test
    fun `saved approval action keeps its original tool and token when another question is posted`() {
        fun question(id: String) = UIMessagePart.Tool(
            toolCallId = id,
            toolName = "ask_user",
            input = """{"questions":[{"question":"Continue?","options":["Yes","No"]}]}""",
            approvalState = ToolApprovalState.Pending,
        )
        notify(parts = listOf(question("first-question")))
        val first = notification().actions.single().actionIntent
        val originalToken = shadowOf(first).savedIntent.getStringExtra(AgentNotificationActionReceiver.EXTRA_APPROVAL_TOKEN)
        notifier.cancel(conversationId)

        notify(parts = listOf(question("next-question")))
        val next = notification().actions.single().actionIntent

        assertEquals("first-question", shadowOf(first).savedIntent.getStringExtra(AgentNotificationActionReceiver.EXTRA_TOOL_CALL_ID))
        assertEquals(originalToken, shadowOf(first).savedIntent.getStringExtra(AgentNotificationActionReceiver.EXTRA_APPROVAL_TOKEN))
        assertEquals("next-question", shadowOf(next).savedIntent.getStringExtra(AgentNotificationActionReceiver.EXTRA_TOOL_CALL_ID))

        val nextToken = shadowOf(next).savedIntent.getStringExtra(AgentNotificationActionReceiver.EXTRA_APPROVAL_TOKEN)
        notifier.cancel(conversationId)
        notify(parts = listOf(question("next-question")))
        val refreshed = notification().actions.single().actionIntent
        assertEquals(nextToken, shadowOf(next).savedIntent.getStringExtra(AgentNotificationActionReceiver.EXTRA_APPROVAL_TOKEN))
        assertNotEquals(nextToken, shadowOf(refreshed).savedIntent.getStringExtra(AgentNotificationActionReceiver.EXTRA_APPROVAL_TOKEN))
    }

    @Test
    fun `raw terminal command stays private while unlocked details remain visible`() {
        notifyTerminal("LEAK curl https://private.example", hideSensitive = false)

        val notification = notification()
        assertTrue(notification.extras.getCharSequence(Notification.EXTRA_TITLE).toString().contains("LEAK"))
        assertNotNull(notification.publicVersion)
        assertEquals(Notification.VISIBILITY_PUBLIC, notification.publicVersion.visibility)
        assertFalse(
            "public lock screen title must redact command contents",
            notification.publicVersion.extras.getCharSequence(Notification.EXTRA_TITLE).toString().contains("LEAK"),
        )
        val island = notification.extras.getString("miui.focus.param")
        assertNotNull("exercise the actual Xiaomi island payload", island)
        assertFalse("island/AOD data must redact command contents", island!!.contains("LEAK"))
    }

    @Test
    fun `hide sensitive also removes command from unlocked title`() {
        notifyTerminal("LEAK curl https://private.example", hideSensitive = true)

        val notification = notification()
        assertFalse(notification.extras.getCharSequence(Notification.EXTRA_TITLE).toString().contains("LEAK"))
        assertFalse(notification.publicVersion.extras.getCharSequence(Notification.EXTRA_TITLE).toString().contains("LEAK"))
        assertFalse(notification.extras.getString("miui.focus.param").orEmpty().contains("LEAK"))
    }

    @Test
    fun `two lines and one colored track follow real phases and stop on failure`() {
        notify(emptyList())
        assertCard("#D9934C", 18)
        val tool = UIMessagePart.Tool("next", "file_read", "{}")
        notify(listOf(tool))
        assertCard("#D9934C", 58)
        val done = tool.copy(toolCallId = "done", output = listOf(UIMessagePart.Text("ok")))
        notify(listOf(done, tool))
        assertCard("#D9934C", 60)
        notify(List(15) { done } + tool)
        assertCard("#D9934C", 80)
        notify(listOf(UIMessagePart.Text("private")))
        assertCard("#D9934C", 84)
        notifier.notifyFailure(conversationId, IOException("private"), null)
        assertCard("#D65A54", 84)
        assertEquals(
            AgentNotificationActionReceiver.ACTION_RETRY_GENERATION,
            shadowOf(notification().actions.single().actionIntent).savedIntent.action,
        )
        notifier.notifyFailure(conversationId, IOException(), null)
        assertCard("#D65A54", 36)
    }

    @Test
    fun `completion removes the tracker and redacts the result from public and hidden cards`() {
        val reply = UIMessage(role = MessageRole.ASSISTANT, parts = listOf(UIMessagePart.Text("private\nreply")))
        for (hidden in listOf(false, true)) {
            notifier.notifyCompleted(conversationId, listOf(reply), hidden, alert = false, launchIntent = null)
            assertCard("#5CA687", 100)
            val card = notification()
            assertEquals(!hidden, card.extras.getCharSequence(Notification.EXTRA_TEXT).toString().contains("private reply"))
            assertFalse(card.publicVersion.extras.getCharSequence(Notification.EXTRA_TEXT).toString().contains("private"))
            assertFalse(card.extras.getString("miui.focus.param")!!.contains("private"))
        }
    }

    @Test
    fun `waiting keeps private questions and options out of public surfaces and high risk approval in app`() {
        val question = UIMessagePart.Tool(
            toolCallId = "question",
            toolName = "ask_user",
            input = """{"questions":[{"question":"private?","options":["private choice"]}]}""",
            approvalState = ToolApprovalState.Pending,
        )
        for (hidden in listOf(false, true)) {
            notify(listOf(question), hideSensitive = hidden)
            assertCard("#C8643F", 52)
            val card = notification()
            assertEquals(!hidden, card.extras.getCharSequence(Notification.EXTRA_TITLE).toString().contains("private"))
            assertEquals(hidden, card.actions.single().remoteInputs.single().choices.isNullOrEmpty())
            assertFalse(card.publicVersion.extras.getCharSequence(Notification.EXTRA_TITLE).toString().contains("private"))
            assertTrue(card.publicVersion.actions.isNullOrEmpty())
            assertFalse(card.extras.getString("miui.focus.param")!!.contains("private"))
        }
        notify(listOf(question.copy(toolCallId = "handoff", toolName = "handoff_to_device", input = "{}")))
        assertCard("#C8643F", 52)
        val deny = notification().actions.single()
        assertEquals(AgentNotificationActionReceiver.ACTION_DENY_TOOL, shadowOf(deny.actionIntent).savedIntent.action)
        assertTrue(deny.isAuthenticationRequired)
    }

    @Test
    @Config(qualifiers = "xxhdpi")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun `portrait is center cropped with transparent cutout and public Amber fallback`() {
        val source = Bitmap.createBitmap(288, 144, Bitmap.Config.ARGB_8888)
        source.eraseColor(Color.RED)
        Canvas(source).drawRect(72f, 0f, 216f, 144f, Paint().apply { color = Color.BLUE })
        val bytes = ByteArrayOutputStream().apply { source.compress(Bitmap.CompressFormat.PNG, 100, this) }.toByteArray()
        val icons = LiveStatusIcons(context)
        val tone = Color.parseColor("#D9934C")
        val avatar = icons.quietCircle(tone, bytes)
        assertSame(avatar, icons.quietCircle(tone, bytes))
        assertEquals(Color.GREEN, icons.quietCircle(Color.GREEN, bytes).getPixel(117, 117))
        assertEquals(Color.BLUE, avatar.getPixel(20, 72))
        assertEquals(Color.BLUE, avatar.getPixel(123, 72))
        val fallback = icons.quietCircle(tone)
        val invalid = icons.quietCircle(tone, byteArrayOf(1, 2, 3))
        for (bitmap in listOf(avatar, fallback, invalid)) {
            assertEquals(144, bitmap.width)
            assertEquals(144, bitmap.height)
            assertEquals(Color.TRANSPARENT, bitmap.getPixel(7, 72))
            assertEquals(Color.TRANSPARENT, bitmap.getPixel(105, 105))
            assertEquals(tone, bitmap.getPixel(117, 117))
        }
        assertTrue(invalid.sameAs(fallback))
        assertEquals(Color.WHITE, fallback.getPixel(72, 52))
        assertEquals(Color.parseColor("#1E1915"), fallback.getPixel(20, 72))
        notifier = AgentLiveStatusNotifier(context, NotificationApprovalTokenRegistry(), portrait = { bytes })
        notify(emptyList())
        val card = notification()
        val personal = requireNotNull(card.getLargeIcon().loadDrawable(context)).toBitmap()
        val public = requireNotNull(card.publicVersion.getLargeIcon().loadDrawable(context)).toBitmap()
        assertEquals(144, personal.width)
        assertEquals(144, public.width)
        assertTrue(avatar.sameAs(personal))
        assertTrue(fallback.sameAs(public))
        val disc = requireNotNull(icons.tracker(tone).bitmap)
        assertEquals(tone, disc.getPixel(27, 27))
        assertTrue(Color.alpha(disc.getPixel(45, 27)) in 65..67)
    }

    private fun assertCard(hex: String, progress: Int) {
        val notification = notification()
        for (card in listOf(notification, notification.publicVersion)) {
            assertNull(card.extras.getCharSequence(Notification.EXTRA_SUB_TEXT))
            assertFalse(card.extras.getCharSequence(Notification.EXTRA_TITLE).isNullOrBlank())
            assertFalse(card.extras.getCharSequence(Notification.EXTRA_TEXT).isNullOrBlank())
            assertEquals(Color.parseColor(hex), card.color)
            assertEquals(Icon.TYPE_BITMAP, card.getLargeIcon().type)
            val style = NotificationCompat.Style.extractStyleFromNotification(card) as NotificationCompat.ProgressStyle
            assertTrue(style.isStyledByProgress)
            assertEquals(100, style.progressSegments.single().length)
            assertEquals(card.color, style.progressSegments.single().color)
            assertTrue(style.progressPoints.isEmpty())
            assertEquals(progress, style.progress)
            assertEquals(progress == 100, style.progressTrackerIcon == null)
        }
    }

    private fun notifyTerminal(command: String, hideSensitive: Boolean) = notify(
        parts = emptyList(),
        activity = SandboxActivityUiState(
            toolCallId = "terminal-call",
            toolName = "terminal_execute",
            title = "Terminal",
            status = ToolActivityStatus.RUNNING,
            inputPreview = command,
        ),
        hideSensitive = hideSensitive,
    )

    private fun notify(
        parts: List<UIMessagePart>,
        activity: SandboxActivityUiState? = null,
        hideSensitive: Boolean = false,
        runId: String = "notification-test-run",
    ) {
        notifier.notifyRunning(
            conversationId = conversationId,
            messages = listOf(UIMessage(role = MessageRole.ASSISTANT, parts = parts)),
            activity = activity,
            hideSensitive = hideSensitive,
            launchIntent = { null },
            runId = runId,
        )
    }

    private fun notification(): Notification = manager.activeNotifications.single().notification

    private fun setIslandAvailability(value: Pair<Long, Boolean>?) {
        XiaomiSuperIsland::class.java.getDeclaredField("cachedAvailability").apply {
            isAccessible = true
            set(null, value)
        }
    }
}
