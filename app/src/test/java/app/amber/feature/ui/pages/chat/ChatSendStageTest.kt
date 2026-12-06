package app.amber.feature.ui.pages.chat

import android.app.Application
import androidx.compose.animation.rememberSplineBasedDecay
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.SoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeDown
import androidx.compose.ui.unit.dp
import app.amber.ai.ui.UIMessage
import app.amber.ai.ui.UIMessagePart
import app.amber.core.model.Conversation
import app.amber.core.model.MessageNode
import app.amber.core.model.toMessageNode
import app.amber.core.service.ConversationTimelineLoadState
import app.amber.core.service.PendingUserMessage
import app.amber.core.service.PendingUserMessageMode
import app.amber.core.settings.Settings
import app.amber.feature.macgateway.ProactiveCard
import app.amber.feature.macgateway.ProactiveEventMeta
import app.amber.feature.ui.components.ai.ChatInputSubmissionOwner
import app.amber.feature.ui.hooks.ChatInputState
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import kotlin.math.abs
import kotlin.uuid.Uuid

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = Application::class)
class ChatSendStageTest {
    @get:Rule
    val compose = createComposeRule()

    @Test
    fun onlyAcceptedNormalSendArmsAndMatchingUserNodeActivatesStage() {
        val stage = ChatSendStageState()
        assertFalse(stage.isActive)

        // History replay / process restore / unsolicited user node without accepted submit
        // must never activate the stage.
        stage.onUserNodeAppeared(Uuid.random())
        assertFalse(stage.isActive)

        // Accepted normal submit arms the stage, but does not activate until user node appears.
        val intent = SendStageIntent(host = "local", conversationId = "conv-1", sendRevision = 1L, messageId = Uuid.random())
        stage.onSubmitAccepted(intent)
        assertFalse(stage.isActive)
        assertTrue(stage.isPending)

        // Matching user node appears -> stage activates.
        val userKey = Uuid.random()
        stage.onUserNodeAppeared(userKey)
        assertTrue(stage.isActive)
        assertEquals(intent, stage.activeIntent)
        assertEquals(userKey, stage.stagedMessageKey)

        // Reset clears everything cleanly (conversation switch / branch switch / deep link).
        stage.reset()
        assertFalse(stage.isActive)
        assertFalse(stage.isPending)
        assertNull(stage.activeIntent)
        assertNull(stage.stagedMessageKey)
        assertEquals(0, stage.spacerPx)
    }

    @Test
    fun onlyAcceptedNormalSendArmsStageForSubmittedMessageId() = runBlocking {
        val input = ChatInputState().apply {
            bindToConversation("conv-1")
            setMessageText("hello")
        }
        val stage = ChatSendStageState()
        var hideCount = 0
        var submittedMessageId = Uuid.random()
        var rev = 0L
        var followupActive = false
        var sendAccepted = true
        val errors = mutableListOf<Int>()

        fun makeActions(
            configurationIssue: ChatConfigurationIssue? = null,
            generating: Boolean = false,
            cloudDialogueMode: Boolean = false,
        ) = ChatPageInputActions(
            input = input,
            submission = ChatInputSubmissionOwner(input),
            configurationIssue = configurationIssue,
            generating = generating,
            cloudDialogueMode = cloudDialogueMode,
            conversationId = "conv-1",
            sendStage = stage,
            isFollowupTargetActive = { followupActive },
            nextSendRevision = { ++rev },
            hideKeyboard = { hideCount++ },
            showError = { errors += it },
            sendMessage = { _, _, _, messageId, _ ->
                submittedMessageId = messageId
                if (sendAccepted) CompletableDeferred(true) else null
            },
            editMessage = { _, _, _ -> true },
        )

        val parts = listOf(UIMessagePart.Text("hello"))

        // 1. Config issue fails -> keeps draft & focus, no stage, no keyboard hide.
        assertFalse(
            makeActions(configurationIssue = ChatConfigurationIssue.MissingModel)
                .send(PendingUserMessageMode.FOLLOWUP, parts, null),
        )
        assertFalse(stage.isPending)
        assertEquals("hello", input.textContent.text.toString())

        // 2. Rejected send -> no stage, no keyboard hide.
        sendAccepted = false
        assertFalse(makeActions().send(PendingUserMessageMode.FOLLOWUP, parts, null))
        assertFalse(stage.isPending)
        sendAccepted = true

        // 3. Edit message -> must never trigger stage or hide via send stage.
        assertTrue(makeActions().send(PendingUserMessageMode.FOLLOWUP, parts, Uuid.random()))
        assertFalse(stage.isPending)

        // 4. STEER mode -> must never trigger stage.
        assertTrue(makeActions().send(PendingUserMessageMode.STEER, parts, null))
        assertFalse(stage.isPending)

        // 5. Interjection while generating -> must never trigger stage.
        assertTrue(makeActions(generating = true).send(PendingUserMessageMode.FOLLOWUP, parts, null))
        assertFalse(stage.isPending)

        // 6. Cloud targeted followup (interjection to an active cloud task) -> must never trigger stage.
        followupActive = true
        assertTrue(makeActions(cloudDialogueMode = true).send(PendingUserMessageMode.FOLLOWUP, parts, null))
        assertFalse(stage.isPending)
        followupActive = false

        // 7. longSend -> must never trigger stage.
        assertTrue(makeActions().longSend(PendingUserMessageMode.FOLLOWUP, parts, null))
        assertFalse(stage.isPending)

        assertEquals(0, hideCount)

        // 8. Normal local send accepted -> arms stage with host="local" and hides keyboard.
        assertTrue(makeActions().send(PendingUserMessageMode.FOLLOWUP, parts, null))
        assertTrue(stage.isPending)
        assertEquals(SendStageIntent("local", "conv-1", 1L, submittedMessageId), stage.pendingIntent)
        assertEquals(1, hideCount)

        // 9. Normal cloud send accepted -> arms stage with host="cloud" and increments sendRevision.
        assertTrue(makeActions(cloudDialogueMode = true).send(PendingUserMessageMode.FOLLOWUP, parts, null))
        assertTrue(stage.isPending)
        assertEquals(SendStageIntent("cloud", "conv-1", 2L, submittedMessageId), stage.pendingIntent)
        assertEquals(2, hideCount)

        // 10. Suggestion direct send (idle) -> arms stage and hides keyboard like normal send.
        stage.reset()
        assertTrue(makeActions().sendSuggestion("帮我总结一下"))
        assertTrue(stage.isPending)
        assertEquals(SendStageIntent("local", "conv-1", 3L, submittedMessageId), stage.pendingIntent)
        assertEquals(3, hideCount)

        // 11. Suggestion direct send while generating -> must not arm stage.
        stage.reset()
        assertTrue(makeActions(generating = true).sendSuggestion("继续补充"))
        assertFalse(stage.isPending)
        assertEquals(3, hideCount)
    }

    @Test
    fun cloudDraftIsConsumedOnlyAfterLocalEchoAndNewTypingSurvives() = runBlocking {
        val input = ChatInputState().apply {
            bindToConversation("conv")
            setMessageText("original")
        }
        val owner = ChatInputSubmissionOwner(input)
        val stage = ChatSendStageState()
        var echo = CompletableDeferred<Boolean>()
        var hidden = 0
        var calls = 0
        val actions = ChatPageInputActions(
            input = input, submission = owner, configurationIssue = null, generating = false,
            cloudDialogueMode = true, conversationId = "conv", sendStage = stage,
            hideKeyboard = { hidden++ }, showError = {}, editMessage = { _, _, _ -> false },
            sendMessage = { _, _, _, _, _ -> calls++; echo },
        )
        suspend fun submit() = owner.submit("conv", validate = { true }) { parts, edit, reply ->
            actions.send(PendingUserMessageMode.FOLLOWUP, parts, edit, reply)
        }

        val rejected = async(start = CoroutineStart.UNDISPATCHED) { submit() }
        assertFalse(submit())
        assertEquals(1, calls)
        assertEquals("original", input.textContent.text.toString())
        assertFalse(stage.isPending)
        echo.complete(false)
        assertFalse(rejected.await())
        assertEquals("original", input.textContent.text.toString())
        assertEquals(0, hidden)

        echo = CompletableDeferred()
        val accepted = async(start = CoroutineStart.UNDISPATCHED) { submit() }
        input.setMessageText("new draft")
        echo.complete(true)
        assertTrue(accepted.await())
        assertEquals("new draft", input.textContent.text.toString())
        assertEquals(0, hidden)
        assertTrue(stage.isPending)
    }

    @Test
    fun spacerGeometryRespondsToViewportHAndStreamingTAndHandsOffOnOverflow() {
        assertEquals(600, computeSendStageSpacerPx(viewportHeightPx = 800, turnHeightPx = 200))
        assertEquals(0, computeSendStageSpacerPx(viewportHeightPx = 800, turnHeightPx = 800))
        assertEquals(0, computeSendStageSpacerPx(viewportHeightPx = 800, turnHeightPx = 1100))

        val stage = ChatSendStageState()
        stage.onSubmitAccepted(SendStageIntent("local", "conv-1", 1L, Uuid.random()))
        stage.onUserNodeAppeared("u1")

        // Keyboard open: H = 420, T = 160 -> spacer = 260.
        stage.updateViewportHeight(420)
        assertEquals(260, stage.updateTurnHeight(160))
        assertTrue(stage.isActive)

        // Keyboard dismissing: H grows 420 -> 620 -> 820, T unchanged -> spacer grows in lockstep.
        assertEquals(460, stage.updateViewportHeight(620))
        assertEquals(660, stage.updateViewportHeight(820))
        assertTrue(stage.isActive)

        // Streaming response grows: T grows 160 -> 360 -> 620, H unchanged -> spacer absorbs growth.
        assertEquals(460, stage.updateTurnHeight(360))
        assertEquals(200, stage.updateTurnHeight(620))
        assertTrue(stage.isActive)

        // Short reply settles: stage stays active with spacer preserved (no single-frame bounce).
        assertEquals(200, stage.spacerPx)
        assertTrue(stage.isActive)

        // Long reply exceeds viewport: T = 840 >= H = 820 -> spacer clamps to 0 without killing stage,
        // so a later viewport expansion still lifts cleanly; explicit drag exits the stage.
        assertEquals(0, stage.updateTurnHeight(840))
        assertTrue(stage.isActive)
        assertEquals(160, stage.updateViewportHeight(1000))
        stage.onUserDrag()
        assertFalse(stage.isActive)
        // Spacer stays preserved after drag exit and is consumed continuously rather than cleared in one frame.
        assertEquals(160, stage.spacerPx)
        assertEquals(60f, stage.consumeSpacerOnScroll(60f), 0.001f)
        assertEquals(100, stage.spacerPx)
        stage.reset()
        assertEquals(0, stage.spacerPx)
    }

    @Test
    fun consumeSpacerOnScrollUsesFloatPrecisionExitsStageSynchronouslyAndIgnoresUpwardScroll() {
        val stage = ChatSendStageState()
        stage.onSubmitAccepted(SendStageIntent("local", "conv-1", 1L, Uuid.random()))
        stage.onUserNodeAppeared("u1")
        stage.updateViewportHeight(800)
        assertEquals(600, stage.updateTurnHeight(200))

        // Upward scroll (deltaY <= 0) never consumes or clears spacer.
        assertEquals(0f, stage.consumeSpacerOnScroll(-45.5f), 0.001f)
        assertEquals(0f, stage.consumeSpacerOnScroll(0f), 0.001f)
        assertTrue(stage.isActive)
        assertEquals(600f, stage.spacerPxFloat, 0.001f)

        // First downward delta exits staging synchronously before subtracting Float delta,
        // so a same-frame updateViewportHeight/updateTurnHeight cannot write H - T back.
        assertEquals(0.4f, stage.consumeSpacerOnScroll(0.4f), 0.0001f)
        assertFalse(stage.isActive)
        assertEquals(599.6f, stage.spacerPxFloat, 0.001f)
        assertEquals(600, stage.updateViewportHeight(900))
        assertEquals(599.6f, stage.spacerPxFloat, 0.001f)

        // Sub-pixel 120Hz deltas accumulate without truncation drift.
        repeat(10) {
            assertEquals(0.4f, stage.consumeSpacerOnScroll(0.4f), 0.0001f)
        }
        assertEquals(595.6f, stage.spacerPxFloat, 0.001f)

        // Consuming more than remaining clamps exactly to remaining and zeroes spacer.
        assertEquals(595.6f, stage.consumeSpacerOnScroll(700f), 0.001f)
        assertEquals(0f, stage.spacerPxFloat, 0.0001f)
        assertEquals(0, stage.spacerPx)
        assertEquals(0f, stage.consumeSpacerOnScroll(10f), 0.0001f)
    }

    @Test
    fun transientSmallViewportDuringKeyboardDismissDoesNotKillSendStageAndRecoversSpacer() {
        val stage = ChatSendStageState()
        val userKey = Uuid.random()
        stage.onSubmitAccepted(SendStageIntent("local", "conv-1", 1L, Uuid.random()))
        stage.onUserNodeAppeared(userKey)

        // Soft keyboard still open: small viewport H = 220, turn T = 280 -> clamp spacer to 0, keep stage alive.
        stage.updateViewportHeight(220)
        assertEquals(0, stage.updateTurnHeight(280))
        assertTrue(stage.isActive)
        assertEquals(userKey, stage.stagedMessageKey)

        // Keyboard dismisses and viewport expands to 820 -> spacer immediately lifts to 540.
        assertEquals(540, stage.updateViewportHeight(820))
        assertTrue(stage.isActive)

        // Even if an overflow measurement happened transiently, stage stays active with spacer = 0
        // and recovers as soon as the expanded viewport measures the turn again.
        stage.onTurnExceededViewport()
        assertEquals(0, stage.spacerPx)
        assertTrue(stage.isActive)
        assertEquals(userKey, stage.stagedMessageKey)
        assertEquals(0, stage.updateViewportHeight(820))
        assertEquals(540, stage.updateTurnHeight(280))

        // measureTurnHeight must return NotFound until index 0 is present in visibleItems.
        val fakeItemAtIndex2 = object : androidx.compose.foundation.lazy.LazyListItemInfo {
            override val index: Int = 2
            override val key: Any = userKey
            override val offset: Int = 180
            override val size: Int = 90
        }
        assertEquals(
            TurnHeightMeasurement.NotFound,
            measureTurnHeight(
                visibleItems = listOf(fakeItemAtIndex2),
                firstVisibleItemIndex = 1,
                stagedMessageKey = userKey,
                stagedLazyTopIndex = 2,
                viewportHeightPx = 820,
            ),
        )
    }

    @Test
    fun stageActiveIsMutuallyExclusiveWithAutoScrollAndTailGrowthHold() {
        assertFalse(
            shouldAutoScrollOnSendAppend(
                enableAutoScroll = true,
                pendingAdded = 1,
                directSendAppend = true,
                sendStageActive = true,
            ),
        )
        assertTrue(
            shouldAutoScrollOnSendAppend(
                enableAutoScroll = true,
                pendingAdded = 0,
                directSendAppend = true,
                sendStageActive = false,
            ),
        )
        assertFalse(
            shouldHoldReadingOnTailGrowth(
                firstIndex = 1,
                firstOffset = 120,
                followBottomPx = 24,
                growingItemVisible = true,
                sendStageActive = true,
            ),
        )
        assertFalse(
            shouldAnimateStreamingTail(
                index = 0,
                offset = 0,
                threshold = 24,
                scrolling = false,
                sendStageActive = true,
            ),
        )
    }

    @Test
    fun tailGrowthHoldDoesNotWriteScrollStateWhileSendStageIsActive() {
        val stage = ChatSendStageState().apply {
            onSubmitAccepted(SendStageIntent("local", "conv-1", 1L, Uuid.random()))
            onUserNodeAppeared("msg-1")
        }
        var tailHeight by mutableIntStateOf(120)
        lateinit var listState: LazyListState
        compose.setContent {
            listState = rememberLazyListState()
            LazyColumn(Modifier.height(360.dp), state = listState, reverseLayout = true) {
                item(key = "tail") { Box(Modifier.fillMaxWidth().height(24.dp)) }
                item(key = "msg-1") {
                    Box(
                        Modifier
                            .holdReadingOnTailGrowth(listState, lazyIndex = 1, followBottomPx = 0, itemKey = "msg-1", sendStage = stage)
                            .fillMaxWidth()
                            .height(tailHeight.dp),
                    )
                }
                items(8, key = { "old-$it" }) {
                    Box(Modifier.fillMaxWidth().height(90.dp))
                }
            }
        }
        compose.runOnIdle { runBlocking { listState.scrollToItem(1, 50) } }
        compose.waitForIdle()
        val beforeOffset = listState.firstVisibleItemScrollOffset
        compose.runOnIdle { tailHeight = 260 }
        compose.waitForIdle()
        assertEquals(
            "ChatTailGrowthHold must not mutate scroll offset while sendStage owns scrolling",
            beforeOffset,
            listState.firstVisibleItemScrollOffset,
        )
    }

    @Test
    fun queueDrainDoesNotActivateStageAndUserDragExitsStageImmediately() {
        var conversation by mutableStateOf(
            Conversation(
                assistantId = Uuid.random(),
                messageNodes = List(10) { UIMessage.user("history $it").toMessageNode() },
            ),
        )
        var pending by mutableStateOf(
            listOf(PendingUserMessage("queued-1", listOf(UIMessagePart.Text("queued")))),
        )
        var cards by mutableStateOf(emptyList<ProactiveCard>())
        val stage = ChatSendStageState()
        lateinit var listState: LazyListState

        compose.setContent {
            listState = rememberLazyListState()
            val timelineConversation = conversation
            val timelinePending = pending
            val plan = buildChatTimelinePlan(
                conversation = timelineConversation,
                assistant = emptyList(),
                showAssistantBubble = true,
                timelineLoading = false,
                hasHistoryLoadingItem = false,
                pendingMessageCount = timelinePending.size,
                postSendState = buildPostSendTimelineState(timelineConversation, false),
                virtualItemCache = remember { ChatVirtualItemCache() },
                proactiveCards = cards,
            )
            ChatTimelineScrollEffects(
                conversation = timelineConversation,
                pendingUserMessages = timelinePending,
                activeGeneration = false,
                timelineLoadState = ConversationTimelineLoadState(),
                chatTimelinePlan = plan,
                chatRegexes = emptyList(),
                state = listState,
                innerPadding = PaddingValues(),
                settings = Settings(),
                onLoadOlderTimeline = {},
                onRecentScrollChanged = {},
                sendStage = stage,
            )
            LazyColumn(
                state = listState,
                reverseLayout = true,
                modifier = Modifier
                    .size(320.dp, 360.dp)
                    .testTag("stage-list"),
            ) {
                items(
                    count = plan.entries.size,
                    key = {
                        plan.entries[it].lazyItemKey(
                            timelineConversation.id, plan.postSendState, timelinePending, "compact",
                        )
                    },
                ) {
                    Box(Modifier.fillMaxWidth().height(72.dp))
                }
            }
        }

        // Scroll into history and drain a queued message -> must NOT activate stage or yank reader.
        compose.runOnIdle { listState.requestScrollToItem(6) }
        compose.waitForIdle()
        compose.runOnIdle {
            pending = emptyList()
            conversation = conversation.copy(
                messageNodes = conversation.messageNodes + UIMessage.user("drained").toMessageNode(),
            )
        }
        compose.waitForIdle()
        assertFalse(stage.isActive)
        assertTrue(listState.firstVisibleItemIndex > 0)

        // Normal accepted send + matching new user node -> activates stage and returns once to index 0.
        val sentNode = UIMessage.user("normal send").toMessageNode()
        compose.runOnIdle {
            stage.onSubmitAccepted(
                SendStageIntent(
                    host = "local",
                    conversationId = conversation.id.toString(),
                    sendRevision = 1L,
                    messageId = sentNode.currentMessage.id,
                ),
            )
            cards = listOf(ProactiveCard(
                gatewayId = "gw", deviceId = "device", eventId = "proactive:s1",
                signalId = "s1", seq = 1, text = "Reminder",
                meta = ProactiveEventMeta("s1", "topic", "reminder", "Reminder"),
                receivedAt = System.currentTimeMillis(),
            ))
        }
        compose.waitForIdle()
        assertTrue("an incoming proactive card leaves the send pending", stage.isPending)
        assertTrue(listState.firstVisibleItemIndex > 0)

        compose.runOnIdle {
            conversation = conversation.copy(messageNodes = conversation.messageNodes + UIMessage.user("unrelated").toMessageNode())
        }
        compose.waitForIdle()
        assertTrue("an unrelated user echo cannot claim the stage", stage.isPending)
        assertTrue(listState.firstVisibleItemIndex > 0)

        compose.runOnIdle {
            conversation = conversation.copy(messageNodes = conversation.messageNodes + sentNode)
        }
        compose.waitForIdle()
        assertTrue("matching user node activates stage", stage.isActive)
        assertEquals(sentNode.id, stage.stagedMessageKey)
        assertEquals(0, listState.firstVisibleItemIndex)

        // Manual drag exits stage immediately.
        compose.onNodeWithTag("stage-list").performTouchInput {
            down(Offset(160f, 180f))
            moveBy(Offset(0f, 120f))
            up()
        }
        compose.waitForIdle()
        assertFalse("user drag must immediately exit send stage", stage.isActive)

        val delayedNode = UIMessage.user("late echo").toMessageNode()
        compose.runOnIdle {
            listState.requestScrollToItem(6)
            stage.onSubmitAccepted(SendStageIntent("cloud", conversation.id.toString(), 2L, delayedNode.currentMessage.id))
        }
        compose.waitForIdle()
        compose.onNodeWithTag("stage-list").performTouchInput {
            down(Offset(160f, 180f))
            moveBy(Offset(0f, 60f))
            up()
        }
        compose.waitForIdle()
        assertFalse(stage.isPending)
        compose.runOnIdle {
            conversation = conversation.copy(messageNodes = conversation.messageNodes + delayedNode)
        }
        compose.waitForIdle()
        assertFalse(stage.isActive)
        assertTrue("a late echo cannot pull a reader back after dragging", listState.firstVisibleItemIndex > 0)
    }

    @Test
    fun branchSwitchAndConversationSwitchResetActiveStage() {
        val firstConvId = Uuid.random()
        val stagedNode = MessageNode(
            messages = listOf(UIMessage.user("v1"), UIMessage.user("v2")),
            selectIndex = 0,
        )
        var conversation by mutableStateOf(
            Conversation(
                id = firstConvId,
                assistantId = Uuid.random(),
                messageNodes = listOf(UIMessage.user("older").toMessageNode()),
            ),
        )
        val stage = ChatSendStageState()

        compose.setContent {
            val state = rememberLazyListState()
            val plan = rememberChatTimelinePlan(conversation, emptyList(), true, false, false, false, 0)
            ChatTimelineScrollEffects(
                conversation = conversation,
                pendingUserMessages = emptyList(),
                activeGeneration = false,
                timelineLoadState = ConversationTimelineLoadState(),
                chatTimelinePlan = plan,
                chatRegexes = emptyList(),
                state = state,
                innerPadding = PaddingValues(),
                settings = Settings(),
                onLoadOlderTimeline = {},
                onRecentScrollChanged = {},
                sendStage = stage,
            )
        }

        compose.runOnIdle {
            stage.onSubmitAccepted(SendStageIntent("local", firstConvId.toString(), 1L, stagedNode.currentMessage.id))
            conversation = conversation.copy(messageNodes = conversation.messageNodes + stagedNode)
        }
        compose.waitForIdle()
        assertTrue(stage.isActive)

        // Switching message variant (branch) resets stage.
        compose.runOnIdle {
            conversation = conversation.copy(
                messageNodes = listOf(
                    conversation.messageNodes.first(),
                    stagedNode.copy(selectIndex = 1),
                ),
            )
        }
        compose.waitForIdle()
        assertFalse("branch switch must reset active stage", stage.isActive)
        assertEquals(0, stage.spacerPx)

        // Re-arm and activate, then switch conversation -> reset.
        val secondUserNode = UIMessage.user("second").toMessageNode()
        compose.runOnIdle {
            stage.onSubmitAccepted(SendStageIntent("local", firstConvId.toString(), 2L, secondUserNode.currentMessage.id))
            conversation = conversation.copy(messageNodes = conversation.messageNodes + secondUserNode)
        }
        compose.waitForIdle()
        assertTrue(stage.isActive)

        compose.runOnIdle {
            stage.reset()
            conversation = Conversation(
                id = Uuid.random(),
                assistantId = Uuid.random(),
                messageNodes = emptyList(),
            )
        }
        compose.waitForIdle()
        assertFalse(stage.isActive)
        assertEquals(0, stage.spacerPx)
    }

    @Test
    fun reverseLayoutStageKeepsStagedUserTopPinnedAcrossKeyboardDismissAndStreamingGrowth() {
        // Stay within Robolectric's default 470dp window height so constraints are never clamped.
        var viewportHeightDp by mutableIntStateOf(260)
        var assistantHeightDp by mutableIntStateOf(40)
        val stage = ChatSendStageState()
        val userKey = Uuid.random()
        var userTopPx = -1f

        compose.setContent {
            val density = LocalDensity.current
            val listState = rememberLazyListState()
            val contentPadding = remember(density, stage) {
                SendStageContentPaddingValues(
                    start = 0.dp,
                    top = 0.dp,
                    end = 0.dp,
                    baseBottom = 0.dp,
                    density = density,
                    sendStage = stage,
                )
            }
            CompositionLocalProvider(LocalChatSendStage provides stage) {
                Box(Modifier.size(320.dp, viewportHeightDp.dp)) {
                    LazyColumn(
                        state = listState,
                        reverseLayout = true,
                        contentPadding = contentPadding,
                        modifier = Modifier
                            .fillMaxSize()
                            .chatSendStageLayout(
                                listState = listState,
                                sendStage = stage,
                                topPaddingPx = 0,
                                baseBottomPaddingPx = 0,
                                stagedLazyTopIndex = 2,
                            ),
                    ) {
                        item(key = TimelineTailKey) { Box(Modifier.fillMaxWidth().height(20.dp)) }
                        item(key = "assistant") { Box(Modifier.fillMaxWidth().height(assistantHeightDp.dp)) }
                        item(key = userKey) {
                            Box(
                                Modifier
                                    .fillMaxWidth()
                                    .height(60.dp)
                                    .onGloballyPositioned { userTopPx = it.positionInRoot().y },
                            )
                        }
                        items(8, key = { "hist-$it" }) {
                            Box(Modifier.fillMaxWidth().height(90.dp))
                        }
                    }
                }
            }
        }

        // Activate stage: H = 260dp, T = 20 + 40 + 60 = 120dp -> spacer = 140dp.
        compose.runOnIdle {
            stage.onSubmitAccepted(SendStageIntent("local", "conv-1", 1L, Uuid.random()))
            stage.onUserNodeAppeared(userKey)
        }
        compose.waitForIdle()
        val expected140 = with(compose.density) { 140.dp.roundToPx() }
        assertTrue(stage.isActive)
        assertTrue("expected spacer ~${expected140}px, got ${stage.spacerPx}", abs(stage.spacerPx - expected140) <= 2)
        assertTrue("user message top should align near top reading line, got $userTopPx", abs(userTopPx) <= 2f)

        // Keyboard dismisses: H grows 260dp -> 420dp -> spacer grows to 300dp, user top stays pinned at 0.
        compose.runOnIdle { viewportHeightDp = 420 }
        compose.waitForIdle()
        val expected300 = with(compose.density) { 300.dp.roundToPx() }
        assertTrue("expected spacer ~${expected300}px, got ${stage.spacerPx}", abs(stage.spacerPx - expected300) <= 2)
        assertTrue("user message top stayed pinned after keyboard dismiss, got $userTopPx", abs(userTopPx) <= 2f)

        // Streaming reply grows: assistant 40dp -> 180dp (+140dp) -> spacer shrinks to 160dp, user top stays pinned.
        compose.runOnIdle { assistantHeightDp = 180 }
        compose.waitForIdle()
        val expected160 = with(compose.density) { 160.dp.roundToPx() }
        assertTrue("expected spacer ~${expected160}px, got ${stage.spacerPx}", abs(stage.spacerPx - expected160) <= 2)
        assertTrue("user message top stayed pinned during streaming growth, got $userTopPx", abs(userTopPx) <= 2f)
    }

    @Test
    fun reverseLayoutStageRecoversAfterTransientSmallKeyboardViewportOverflow() {
        // Start with viewport smaller than the 120dp staged turn (simulating IME still open on send).
        var viewportHeightDp by mutableIntStateOf(90)
        val stage = ChatSendStageState()
        val userKey = Uuid.random()
        var userTopPx = -1f

        compose.setContent {
            val density = LocalDensity.current
            val listState = rememberLazyListState()
            val contentPadding = remember(density, stage) {
                SendStageContentPaddingValues(
                    start = 0.dp,
                    top = 0.dp,
                    end = 0.dp,
                    baseBottom = 0.dp,
                    density = density,
                    sendStage = stage,
                )
            }
            CompositionLocalProvider(LocalChatSendStage provides stage) {
                Box(Modifier.size(320.dp, viewportHeightDp.dp)) {
                    LazyColumn(
                        state = listState,
                        reverseLayout = true,
                        contentPadding = contentPadding,
                        modifier = Modifier
                            .fillMaxSize()
                            .chatSendStageLayout(
                                listState = listState,
                                sendStage = stage,
                                topPaddingPx = 0,
                                baseBottomPaddingPx = 0,
                                stagedLazyTopIndex = 2,
                            ),
                    ) {
                        item(key = TimelineTailKey) { Box(Modifier.fillMaxWidth().height(20.dp)) }
                        item(key = "assistant") { Box(Modifier.fillMaxWidth().height(40.dp)) }
                        item(key = userKey) {
                            Box(
                                Modifier
                                    .fillMaxWidth()
                                    .height(60.dp)
                                    .onGloballyPositioned { userTopPx = it.positionInRoot().y },
                            )
                        }
                        items(8, key = { "hist-$it" }) {
                            Box(Modifier.fillMaxWidth().height(90.dp))
                        }
                    }
                }
            }
        }

        // Activate while viewport (90dp) < turn (120dp): spacer clamps to 0, but stage stays active.
        compose.runOnIdle {
            stage.onSubmitAccepted(SendStageIntent("local", "conv-1", 1L, Uuid.random()))
            stage.onUserNodeAppeared(userKey)
        }
        compose.waitForIdle()
        assertTrue("transient small keyboard viewport must not kill send stage", stage.isActive)
        assertEquals(0, stage.spacerPx)

        // Keyboard finishes dismissing: viewport expands to 420dp -> spacer lifts to 300dp and user top hits 0.
        compose.runOnIdle { viewportHeightDp = 420 }
        compose.waitForIdle()
        val expected300 = with(compose.density) { 300.dp.roundToPx() }
        assertTrue("stage remains active after recovery", stage.isActive)
        assertTrue("expected spacer ~${expected300}px, got ${stage.spacerPx}", abs(stage.spacerPx - expected300) <= 2)
        assertTrue("user message top should lift to reading line after IME dismiss, got $userTopPx", abs(userTopPx) <= 2f)
    }

    private class ScrollContinuityHarness(
        val stage: ChatSendStageState,
        val listStateProvider: () -> LazyListState,
        val userTopPxProvider: () -> Float,
        val recordedTops: MutableList<Float>,
    )

    private fun mountRealSendStageTimeline(
        historyCount: Int,
        viewportHeightDp: Int = 420,
        imeBottomPxProvider: () -> Int = { 0 },
        keyboardController: SoftwareKeyboardController? = null,
    ): ScrollContinuityHarness {
        val stage = ChatSendStageState()
        val historyNodes = List(historyCount) { UIMessage.user("history $it").toMessageNode() }
        val sentUserNode = UIMessage.user("staged user message").toMessageNode()
        val assistantNode = UIMessage.assistant("staged assistant reply").toMessageNode()
        val conversation = Conversation(
            assistantId = Uuid.random(),
            messageNodes = historyNodes + sentUserNode + assistantNode,
        )
        var userTopPx = -1f
        val recordedTops = mutableListOf<Float>()
        lateinit var listState: LazyListState

        compose.setContent {
            val density = LocalDensity.current
            listState = rememberLazyListState()
            val flingDecay = rememberSplineBasedDecay<Float>()
            val plan = buildChatTimelinePlan(
                conversation = conversation,
                assistant = emptyList(),
                showAssistantBubble = true,
                timelineLoading = false,
                hasHistoryLoadingItem = false,
                pendingMessageCount = 0,
                postSendState = buildPostSendTimelineState(conversation, false),
                virtualItemCache = remember { ChatVirtualItemCache() },
                proactiveCards = emptyList(),
            )
            val stagedLazyTopIndex = remember(conversation.messageNodes, plan, stage.stagedMessageKey) {
                findStagedLazyTopIndex(conversation, plan, stage.stagedMessageKey)
            }
            val contentPadding = remember(density, stage) {
                SendStageContentPaddingValues(
                    start = 0.dp,
                    top = 0.dp,
                    end = 0.dp,
                    baseBottom = 0.dp,
                    density = density,
                    sendStage = stage,
                )
            }
            val nestedScrollConnection = remember(stage, keyboardController, flingDecay) {
                createChatTimelineNestedScrollConnection(
                    sendStage = stage,
                    keyboardController = keyboardController,
                    imeBottomPx = imeBottomPxProvider,
                    flingDecay = flingDecay,
                )
            }
            CompositionLocalProvider(LocalChatSendStage provides stage) {
                ChatTimelineScrollEffects(
                    conversation = conversation,
                    pendingUserMessages = emptyList(),
                    activeGeneration = false,
                    timelineLoadState = ConversationTimelineLoadState(),
                    chatTimelinePlan = plan,
                    chatRegexes = emptyList(),
                    state = listState,
                    innerPadding = PaddingValues(),
                    settings = Settings(),
                    onLoadOlderTimeline = {},
                    onRecentScrollChanged = {},
                    sendStage = stage,
                )
                Box(Modifier.size(320.dp, viewportHeightDp.dp)) {
                    LazyColumn(
                        state = listState,
                        reverseLayout = true,
                        contentPadding = contentPadding,
                        modifier = Modifier
                            .testTag("continuity-list")
                            .fillMaxSize()
                            .nestedScroll(nestedScrollConnection)
                            .chatSendStageLayout(
                                listState = listState,
                                sendStage = stage,
                                topPaddingPx = 0,
                                baseBottomPaddingPx = 0,
                                stagedLazyTopIndex = stagedLazyTopIndex,
                            ),
                    ) {
                        item(key = TimelineTailKey) {
                            Box(Modifier.fillMaxWidth().height(20.dp))
                        }
                        item(key = assistantNode.id) {
                            Box(Modifier.fillMaxWidth().height(40.dp))
                        }
                        item(key = sentUserNode.id) {
                            Box(
                                Modifier
                                    .fillMaxWidth()
                                    .height(60.dp)
                                    .onGloballyPositioned { coords ->
                                        val y = coords.positionInRoot().y
                                        userTopPx = y
                                        recordedTops += y
                                    },
                            )
                        }
                        items(historyNodes.size, key = { historyNodes[historyNodes.lastIndex - it].id }) {
                            Box(Modifier.fillMaxWidth().height(90.dp))
                        }
                    }
                }
            }
        }

        // Arm & activate sendStage for sentUserNode (turn = 20+40+60 = 120dp, viewport = 420dp -> spacer = 300dp).
        compose.runOnIdle {
            stage.onSubmitAccepted(
                SendStageIntent(
                    host = "local",
                    conversationId = conversation.id.toString(),
                    sendRevision = 1L,
                    messageId = sentUserNode.currentMessage.id,
                ),
            )
            stage.onUserNodeAppeared(sentUserNode.id)
        }
        compose.waitForIdle()
        val expectedSpacerPx = with(compose.density) { (viewportHeightDp - 120).dp.roundToPx() }
        assertTrue("stage should be active initially", stage.isActive)
        assertTrue(
            "expected initial spacer ~${expectedSpacerPx}px, got ${stage.spacerPx}",
            abs(stage.spacerPx - expectedSpacerPx) <= 2,
        )
        assertTrue("expected user top near 0px, got $userTopPx", abs(userTopPx) <= 2f)
        recordedTops.clear()
        recordedTops += userTopPx

        return ScrollContinuityHarness(
            stage = stage,
            listStateProvider = { listState },
            userTopPxProvider = { userTopPx },
            recordedTops = recordedTops,
        )
    }

    @Test
    fun longConversationSlowDownwardDragIsContinuousAndNeverJumpsOnRelease() {
        val harness = mountRealSendStageTimeline(historyCount = 12)
        val stepPx = with(compose.density) { 18.dp.toPx() }
        val stepPositions = mutableListOf<Float>()
        stepPositions += harness.userTopPxProvider()

        // Drag slowly across the entire 300dp spacer and past it into history (20 * 18dp = 360dp).
        compose.onNodeWithTag("continuity-list").performTouchInput {
            down(Offset(160f, 40f))
            repeat(20) {
                moveBy(Offset(0f, stepPx), delayMillis = 32L)
                stepPositions += harness.userTopPxProvider()
            }
            // Pause briefly before releasing so velocity is ~0.
            advanceEventTime(150L)
            up()
        }
        val topAtRelease = harness.userTopPxProvider()
        compose.waitForIdle()
        val topAfterSettle = harness.userTopPxProvider()

        assertFalse("drag exits stage", harness.stage.isActive)
        assertEquals("spacer fully consumed after 360dp downward drag", 0, harness.stage.spacerPx)
        val listState = harness.listStateProvider()
        assertTrue(
            "overflow past spacer seamlessly scrolls LazyColumn into history",
            listState.firstVisibleItemIndex > 0 || listState.firstVisibleItemScrollOffset > 0,
        )
        assertTrue(
            "releasing after slow drag must not jump (release=$topAtRelease, settled=$topAfterSettle)",
            abs(topAfterSettle - topAtRelease) <= 3f,
        )
        assertTrue(
            "slow drag should move staged bubble smoothly past the 300dp spacer, got $topAfterSettle",
            topAfterSettle >= with(compose.density) { 300.dp.toPx() },
        )

        // Verify every recorded layout position progressed downward continuously without any single-frame jump.
        val allPositions = harness.recordedTops
        assertTrue("expected multiple position samples, got ${allPositions.size}", allPositions.size >= 10)
        val maxAllowedJump = stepPx + with(compose.density) { 12.dp.toPx() }
        for (i in 1 until allPositions.size) {
            val delta = allPositions[i] - allPositions[i - 1]
            assertTrue(
                "unexpected backward snap at frame $i: ${allPositions[i - 1]} -> ${allPositions[i]}",
                delta >= -2f,
            )
            assertTrue(
                "single-frame jump detected at frame $i: delta=$delta (max=$maxAllowedJump), " +
                    "${allPositions[i - 1]} -> ${allPositions[i]}",
                delta <= maxAllowedJump,
            )
        }
    }

    @Test
    fun longConversationFastFlingDownwardCrossesSpacerWithoutJump() {
        val harness = mountRealSendStageTimeline(historyCount = 14)
        val swipeDistancePx = with(compose.density) { 110.dp.toPx() }

        compose.mainClock.autoAdvance = false
        try {
            compose.onNodeWithTag("continuity-list").performTouchInput {
                swipeDown(
                    startY = 40f,
                    endY = 40f + swipeDistancePx,
                    durationMillis = 64L,
                )
            }
            compose.mainClock.advanceTimeByFrame()
            val spacerAtRelease = harness.stage.spacerPxFloat
            assertTrue(
                "fast short flick should leave remaining spacer at release for fling handoff, got $spacerAtRelease",
                spacerAtRelease > with(compose.density) { 80.dp.toPx() },
            )

            // Step frame by frame through the entire fling decay and spacer -> LazyColumn handoff.
            val frameTops = mutableListOf(harness.userTopPxProvider())
            repeat(90) {
                compose.mainClock.advanceTimeByFrame()
                frameTops += harness.userTopPxProvider()
            }

            assertEquals("fast fling should finish consuming remaining spacer", 0, harness.stage.spacerPx)
            val listState = harness.listStateProvider()
            assertTrue(
                "fast fling should carry momentum smoothly into LazyColumn history",
                listState.firstVisibleItemIndex > 0 || listState.firstVisibleItemScrollOffset > 0,
            )

            // Every frame during fling must move monotonically downward without collapsing by spacerAtRelease.
            for (i in 1 until frameTops.size) {
                val delta = frameTops[i] - frameTops[i - 1]
                assertTrue(
                    "backward jump during fling at frame $i: ${frameTops[i - 1]} -> ${frameTops[i]}",
                    delta >= -2f,
                )
                assertTrue(
                    "single-frame handoff jump at frame $i: delta=$delta vs spacerAtRelease=$spacerAtRelease",
                    delta < spacerAtRelease * 0.65f,
                )
            }
        } finally {
            compose.mainClock.autoAdvance = true
        }
        compose.waitForIdle()
    }

    @Test
    fun shortConversationDragAndFlingDecaysSpacerSmoothly() {
        val harness = mountRealSendStageTimeline(historyCount = 0)
        val listState = harness.listStateProvider()
        assertFalse("short conversation has no scrollable history above turn", listState.canScrollForward)

        val swipeDistancePx = with(compose.density) { 80.dp.toPx() }
        compose.mainClock.autoAdvance = false
        try {
            compose.onNodeWithTag("continuity-list").performTouchInput {
                swipeDown(
                    startY = 40f,
                    endY = 40f + swipeDistancePx,
                    durationMillis = 64L,
                )
            }
            compose.mainClock.advanceTimeByFrame()
            val spacerAtRelease = harness.stage.spacerPxFloat
            val topAtRelease = harness.userTopPxProvider()
            assertTrue(
                "short flick leaves remaining spacer for fling decay, got $spacerAtRelease",
                spacerAtRelease > with(compose.density) { 100.dp.toPx() },
            )

            val postReleaseTops = mutableListOf(topAtRelease)
            val postReleaseSpacers = mutableListOf(spacerAtRelease)
            repeat(90) {
                compose.mainClock.advanceTimeByFrame()
                postReleaseTops += harness.userTopPxProvider()
                postReleaseSpacers += harness.stage.spacerPxFloat
            }

            val postReleaseTravel = postReleaseTops.last() - topAtRelease
            assertTrue(
                "short conversation fling must keep gliding smoothly after release instead of stopping dead " +
                    "(travel=$postReleaseTravel, startSpacer=$spacerAtRelease, endSpacer=${postReleaseSpacers.last()})",
                postReleaseTravel > with(compose.density) { 30.dp.toPx() },
            )
            val movingFrames = (1 until postReleaseSpacers.size).count {
                postReleaseSpacers[it] < postReleaseSpacers[it - 1] - 0.1f
            }
            assertTrue(
                "short conversation fling decay should span multiple smooth frames, got $movingFrames",
                movingFrames >= 3,
            )
            for (i in 1 until postReleaseTops.size) {
                val delta = postReleaseTops[i] - postReleaseTops[i - 1]
                assertTrue("no backward snap at frame $i: $delta", delta >= -2f)
                assertTrue(
                    "no single-frame collapse at frame $i: delta=$delta vs spacerAtRelease=$spacerAtRelease",
                    delta < spacerAtRelease * 0.65f,
                )
            }
        } finally {
            compose.mainClock.autoAdvance = true
        }
        compose.waitForIdle()
    }

    @Test
    fun upwardNudgeAtBottomDoesNotConsumeOrCollapseSpacer() {
        val harness = mountRealSendStageTimeline(historyCount = 10)
        val initialSpacer = harness.stage.spacerPx
        val initialTop = harness.userTopPxProvider()

        compose.onNodeWithTag("continuity-list").performTouchInput {
            down(Offset(160f, 300f))
            repeat(6) {
                moveBy(Offset(0f, -with(compose.density) { 16.dp.toPx() }), delayMillis = 24L)
            }
            advanceEventTime(120L)
            up()
        }
        compose.waitForIdle()

        assertEquals("upward nudge must not consume or clear spacer", initialSpacer, harness.stage.spacerPx)
        assertTrue(
            "upward nudge must not collapse bubble downward (initial=$initialTop, now=${harness.userTopPxProvider()})",
            abs(harness.userTopPxProvider() - initialTop) <= 2f,
        )
        for (y in harness.recordedTops) {
            assertTrue("bubble top must stay pinned during and after upward nudge, got $y", abs(y - initialTop) <= 2f)
        }
    }

    @Test
    fun halfwayReleaseStopsInPlaceWithoutJumpOrRebound() {
        val harness = mountRealSendStageTimeline(historyCount = 10)
        val initialSpacer = harness.stage.spacerPx
        val dragStepPx = with(compose.density) { 16.dp.toPx() }

        // Drag halfway down (~112dp of 300dp spacer), pause to zero velocity, then release.
        compose.onNodeWithTag("continuity-list").performTouchInput {
            down(Offset(160f, 40f))
            repeat(7) {
                moveBy(Offset(0f, dragStepPx), delayMillis = 32L)
            }
            advanceEventTime(200L)
            up()
        }
        val spacerAtRelease = harness.stage.spacerPx
        val topAtRelease = harness.userTopPxProvider()
        compose.waitForIdle()

        assertFalse(harness.stage.isActive)
        assertTrue(
            "halfway release should keep partial remaining spacer (initial=$initialSpacer, now=$spacerAtRelease)",
            spacerAtRelease in 1 until initialSpacer,
        )
        assertEquals(
            "remaining spacer must not collapse after scroll settles",
            spacerAtRelease,
            harness.stage.spacerPx,
        )
        assertTrue(
            "bubble must stay stopped where finger released (release=$topAtRelease, settled=${harness.userTopPxProvider()})",
            abs(harness.userTopPxProvider() - topAtRelease) <= 2f,
        )

        // Continuing downward drag later consumes the rest smoothly from the paused position.
        compose.onNodeWithTag("continuity-list").performTouchInput {
            down(Offset(160f, 40f))
            repeat(18) {
                moveBy(Offset(0f, dragStepPx), delayMillis = 32L)
            }
            advanceEventTime(150L)
            up()
        }
        compose.waitForIdle()
        assertEquals(0, harness.stage.spacerPx)
    }

    @Test
    fun downwardDragWhileImeOpenHidesKeyboardAndConsumesSpacerWithoutJump() {
        var simulatedImeBottomPx by mutableIntStateOf(200)
        var hideCalls = 0
        val spyKeyboard = object : SoftwareKeyboardController {
            override fun show() {}
            override fun hide() {
                hideCalls++
                simulatedImeBottomPx = 0
            }
        }
        val harness = mountRealSendStageTimeline(
            historyCount = 10,
            imeBottomPxProvider = { simulatedImeBottomPx },
            keyboardController = spyKeyboard,
        )
        val stepPx = with(compose.density) { 16.dp.toPx() }

        compose.onNodeWithTag("continuity-list").performTouchInput {
            down(Offset(160f, 40f))
            repeat(8) {
                moveBy(Offset(0f, stepPx), delayMillis = 32L)
            }
            advanceEventTime(150L)
            up()
        }
        val topAtRelease = harness.userTopPxProvider()
        compose.waitForIdle()

        assertTrue("downward drag with IME open must still trigger keyboardController.hide()", hideCalls >= 1)
        assertFalse(harness.stage.isActive)
        assertTrue(
            "no jump on release after IME-dismissing drag (release=$topAtRelease, settled=${harness.userTopPxProvider()})",
            abs(harness.userTopPxProvider() - topAtRelease) <= 2f,
        )
        val maxAllowedJump = stepPx + with(compose.density) { 12.dp.toPx() }
        for (i in 1 until harness.recordedTops.size) {
            val delta = harness.recordedTops[i] - harness.recordedTops[i - 1]
            assertTrue("no backward snap at frame $i: $delta", delta >= -2f)
            assertTrue("no single-frame jump at frame $i: delta=$delta (max=$maxAllowedJump)", delta <= maxAllowedJump)
        }
    }

    @Test
    fun shortConversationFlingCancelsCleanlyOnNewTouchOrResetWithoutCorruptingNextStage() {
        val harness = mountRealSendStageTimeline(historyCount = 0)
        val swipeDistancePx = with(compose.density) { 60.dp.toPx() }

        compose.mainClock.autoAdvance = false
        try {
            compose.onNodeWithTag("continuity-list").performTouchInput {
                swipeDown(
                    startY = 40f,
                    endY = 40f + swipeDistancePx,
                    durationMillis = 56L,
                )
            }
            // Let fling decay for 2 frames, then interrupt with a new upward touch (must cancel fling, no collapse).
            compose.mainClock.advanceTimeByFrame()
            compose.mainClock.advanceTimeByFrame()
            compose.mainClock.advanceTimeByFrame()
            assertTrue("fling should still have remaining spacer mid-decay", harness.stage.spacerPxFloat > 0f)

            compose.onNodeWithTag("continuity-list").performTouchInput {
                down(Offset(160f, 300f))
                moveBy(Offset(0f, -with(compose.density) { 24.dp.toPx() }), delayMillis = 16L)
                up()
            }
            compose.mainClock.advanceTimeByFrame()
            val spacerAfterInterrupt = harness.stage.spacerPxFloat
            repeat(30) {
                compose.mainClock.advanceTimeByFrame()
            }
            assertEquals(
                "cancelled fling must not keep consuming spacer after interrupting touch",
                spacerAfterInterrupt,
                harness.stage.spacerPxFloat,
                0.01f,
            )

            // Start a second fling, then reset mid-decay -> spacer stays cleanly at 0.
            compose.onNodeWithTag("continuity-list").performTouchInput {
                swipeDown(
                    startY = 40f,
                    endY = 40f + swipeDistancePx,
                    durationMillis = 56L,
                )
            }
            compose.mainClock.advanceTimeByFrame()
            compose.mainClock.advanceTimeByFrame()
            harness.stage.reset()
            repeat(30) {
                compose.mainClock.advanceTimeByFrame()
            }
            assertEquals(0f, harness.stage.spacerPxFloat, 0.001f)
            assertFalse(harness.stage.isActive)
        } finally {
            compose.mainClock.autoAdvance = true
        }
        compose.waitForIdle()
    }
}
