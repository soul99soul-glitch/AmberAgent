package app.amber.feature.ui.components.message

import android.app.Application
import app.amber.ai.core.MessageRole
import app.amber.ai.ui.UIMessage
import app.amber.ai.ui.UIMessageAnnotation
import app.amber.ai.ui.UIMessagePart
import app.amber.core.ai.withScreenCaptureForModel
import app.amber.core.model.Conversation
import app.amber.core.model.toMessageNode
import app.amber.feature.macgateway.ConversationHandoffCreateRequest
import app.amber.feature.macgateway.ConversationHandoffItem
import app.amber.feature.macgateway.CrossDeviceInboxCardProjector
import app.amber.feature.macgateway.CrossDeviceUnifiedContract
import app.amber.feature.macgateway.DeviceCallCreateRequest
import app.amber.feature.macgateway.DeviceCallStatusResponse
import app.amber.feature.macgateway.DeviceCapabilitiesSnapshot
import app.amber.feature.macgateway.DeviceScreenPeekRequest
import app.amber.feature.macgateway.DeviceScreenPeekResponse
import app.amber.feature.macgateway.DeviceToolContract
import app.amber.feature.macgateway.GatewayEndpointRole
import app.amber.feature.macgateway.RelayContract
import app.amber.feature.macgateway.RelayItemCreateRequest
import app.amber.feature.macgateway.RelayItemDetail
import app.amber.feature.macgateway.RelayItemMeta
import app.amber.feature.runtime.AgentToolActivityStore
import app.amber.feature.tools.CrossDeviceToolGateway
import app.amber.feature.tools.CrossDeviceTools
import app.amber.feature.tools.TOOL_DEVICE_CALL
import app.amber.feature.ui.pages.chat.ChatTimelineEntry
import app.amber.feature.ui.pages.chat.ChatTimelinePlanReuseCache
import app.amber.feature.ui.pages.chat.ChatVirtualItemCache
import app.amber.feature.ui.pages.chat.PostSendTimelineState
import app.amber.feature.ui.pages.chat.buildChatTimelinePlan
import java.util.Base64
import kotlin.uuid.Uuid
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ProcessScreenshotGroupingTest {

    @Test
    fun sameRunIdAcrossMultipleMessagesProducesSingleCardAndKeepsConclusionUncollapsed() {
        val nodes = listOf(
            UIMessage.user("看看酷安传奇一瞬话题").toMessageNode(),
            UIMessage(
                role = MessageRole.ASSISTANT,
                virtualScreenRunId = "run-coolapk-1",
                parts = listOf(
                    sendToChatShot(
                        callId = "c1",
                        url = "file:///chat/shot1.jpg",
                        caption = "传奇一瞬话题里的帖子 · 第一屏",
                    ),
                ),
            ).toMessageNode(),
            UIMessage(
                role = MessageRole.ASSISTANT,
                virtualScreenRunId = "run-coolapk-1",
                parts = listOf(
                    sendToChatShot(
                        callId = "c2",
                        url = "file:///chat/shot2.jpg",
                        caption = "传奇一瞬话题里的帖子 · 第二屏",
                    ),
                ),
            ).toMessageNode(),
            UIMessage(
                role = MessageRole.ASSISTANT,
                virtualScreenRunId = "run-coolapk-1",
                virtualScreenResult = true,
                parts = listOf(
                    sendToChatShot(
                        callId = "c3",
                        url = "file:///chat/shot3.jpg",
                        caption = "传奇一瞬话题里的帖子 · 第三屏",
                    ),
                    UIMessagePart.Text("整理好了，这是传奇一瞬话题的最终结论。"),
                ),
            ).toMessageNode(),
        )

        val plan = buildPlan(nodes)
        val screenshotEntries = plan.entries.filterIsInstance<ChatTimelineEntry.ProcessScreenshots>()
        assertEquals(1, screenshotEntries.size)
        val group = screenshotEntries.single().group
        assertEquals("run:run-coolapk-1", group.runKey)
        assertEquals(
            listOf("file:///chat/shot1.jpg", "file:///chat/shot2.jpg", "file:///chat/shot3.jpg"),
            group.items.map { it.url },
        )
        assertEquals(
            listOf(
                "传奇一瞬话题里的帖子 · 第一屏",
                "传奇一瞬话题里的帖子 · 第二屏",
                "传奇一瞬话题里的帖子 · 第三屏",
            ),
            group.items.map { it.caption },
        )

        // Intermediate screenshot-only node (index 2) is omitted; conclusion node (index 3) stays visible.
        val messageEntries = plan.entries.filterIsInstance<ChatTimelineEntry.Message>()
        assertEquals(listOf(3, 0), messageEntries.map { it.messageIndex })
        val conclusionEntry = messageEntries.first { it.messageIndex == 3 }
        val conclusionBlocks = conclusionEntry.node.currentMessage.parts
            .groupMessageParts(conclusionEntry.processScreenshotPolicy)
        assertEquals(1, conclusionBlocks.size)
        val textBlock = conclusionBlocks.single() as MessagePartBlock.ContentBlock
        assertEquals("整理好了，这是传奇一瞬话题的最终结论。", (textBlock.part as UIMessagePart.Text).text)

        // Jump lookup for absorbed message index 2 maps cleanly to the anchor card.
        assertEquals(plan.lazyIndexForMessage(1), plan.lazyIndexForMessage(2))
    }

    @Test
    fun differentRunIdsNeverMergeEvenWhenAdjacent() {
        val nodes = listOf(
            UIMessage.user("连续看两个应用").toMessageNode(),
            UIMessage(
                role = MessageRole.ASSISTANT,
                virtualScreenRunId = "run-A",
                parts = listOf(sendToChatShot("a1", "file:///chat/a1.jpg", "Run A · 第 1 屏")),
            ).toMessageNode(),
            UIMessage(
                role = MessageRole.ASSISTANT,
                virtualScreenRunId = "run-A",
                parts = listOf(sendToChatShot("a2", "file:///chat/a2.jpg", "Run A · 第 2 屏")),
            ).toMessageNode(),
            UIMessage(
                role = MessageRole.ASSISTANT,
                virtualScreenRunId = "run-B",
                parts = listOf(sendToChatShot("b1", "file:///chat/b1.jpg", "Run B · 第 1 屏")),
            ).toMessageNode(),
            UIMessage(
                role = MessageRole.ASSISTANT,
                virtualScreenRunId = "run-B",
                parts = listOf(sendToChatShot("b2", "file:///chat/b2.jpg", "Run B · 第 2 屏")),
            ).toMessageNode(),
            UIMessage(
                role = MessageRole.ASSISTANT,
                virtualScreenRunId = "run-B",
                parts = listOf(sendToChatShot("b3", "file:///chat/b3.jpg", "Run B · 第 3 屏")),
            ).toMessageNode(),
        )

        val plan = buildPlan(nodes)
        // entries are in reverseLayout order (newest -> oldest); reverse for reading order
        val cards = plan.entries.asReversed().filterIsInstance<ChatTimelineEntry.ProcessScreenshots>()
        assertEquals(2, cards.size)
        assertEquals("run:run-A", cards[0].group.runKey)
        assertEquals(2, cards[0].group.items.size)
        assertEquals("run:run-B", cards[1].group.runKey)
        assertEquals(3, cards[1].group.items.size)
    }

    @Test
    fun sameRunIdInsideSingleMessagePreservesLeadingAndTrailingTextSeparately() {
        val nodes = listOf(
            UIMessage(
                role = MessageRole.ASSISTANT,
                parts = listOf(
                    UIMessagePart.Text("我先打开酷安看看。"),
                    UIMessagePart.Tool(
                        toolCallId = "open-1",
                        toolName = "screen_open_app",
                        input = """{"package_name":"com.coolapk.market"}""",
                        output = listOf(UIMessagePart.Text("""{"status":"opened","display_mode":"virtual","run_id":"fg-run-1"}""")),
                    ),
                    sendToChatShot("s1", "file:///chat/s1.jpg", "第一屏"),
                    sendToChatShot("s2", "file:///chat/s2.jpg", "第二屏"),
                    UIMessagePart.Text("看完了，这是总结。"),
                ),
            ).toMessageNode(),
        )

        val projection = buildProcessScreenshotTimelineProjection(nodes)
        val policy = projection.messagePolicies[0]
        assertNotNull(policy)
        val blocks = nodes[0].currentMessage.parts.groupMessageParts(policy)
        val processBlocks = blocks.filterIsInstance<MessagePartBlock.ProcessScreenshotsBlock>()
        assertEquals(1, processBlocks.size)
        assertEquals("run:fg-run-1", processBlocks.single().group.runKey)
        assertEquals(listOf("file:///chat/s1.jpg", "file:///chat/s2.jpg"), processBlocks.single().group.items.map { it.url })

        val textBlocks = blocks.filterIsInstance<MessagePartBlock.ContentBlock>()
            .map { (it.part as UIMessagePart.Text).text }
        assertEquals(listOf("我先打开酷安看看。", "看完了，这是总结。"), textBlocks)
    }

    @Test
    fun singleToolCallWithoutRunIdMergesItsShotsWhileSeparateCallsStayDistinct() {
        val multiShotTool = UIMessagePart.Tool(
            toolCallId = "call-batch-1",
            toolName = "send_to_chat",
            input = """{"paths":["/cache/virtual-screen-1.jpg","/cache/virtual-screen-2.jpg"],"caption":"批量过程图"}""",
            output = listOf(
                UIMessagePart.Image(
                    url = "file:///chat/batch1.jpg",
                    metadata = buildJsonObject {
                        put("source", "send_to_chat")
                        put("source_kind", "virtual_screen_capture")
                        put("caption", "第一张")
                    },
                ),
                UIMessagePart.Image(
                    url = "file:///chat/batch2.jpg",
                    metadata = buildJsonObject {
                        put("source", "send_to_chat")
                        put("source_kind", "virtual_screen_capture")
                        put("caption", "第二张")
                    },
                ),
                UIMessagePart.Text("""{"status":"sent","count":2}"""),
            ),
        )
        val separateCall = sendToChatShot("call-single-2", "file:///chat/single.jpg", "另一次调用")
        val nodes = listOf(
            UIMessage(role = MessageRole.ASSISTANT, parts = listOf(multiShotTool)).toMessageNode(),
            UIMessage(role = MessageRole.ASSISTANT, parts = listOf(separateCall)).toMessageNode(),
        )

        val cards = buildPlan(nodes).entries.asReversed().filterIsInstance<ChatTimelineEntry.ProcessScreenshots>()
        assertEquals(2, cards.size)
        assertEquals("tool:call-batch-1", cards[0].group.runKey)
        assertEquals(2, cards[0].group.items.size)
        assertEquals("tool:call-single-2", cards[1].group.runKey)
        assertEquals(1, cards[1].group.items.size)
    }

    @Test
    fun crossDeviceRemoteControlDeviceCallsMergeByRemoteRunIdAndDeduplicateRelayReceive() {
        val step1 = deviceCallShot(
            callId = "dc-1",
            remoteRunId = "remote-vd-42",
            relayId = "rel-1",
            url = "file:///chat/r1.jpg",
            caption = "小米 18 · 打开虚拟屏应用",
        )
        val step2 = deviceCallShot(
            callId = "dc-2",
            remoteRunId = "remote-vd-42",
            relayId = "rel-2",
            url = "file:///chat/r2.jpg",
            caption = "小米 18 · 点击屏幕",
        )
        val dupRelayReceive = UIMessagePart.Tool(
            toolCallId = "rr-1",
            toolName = "relay_receive_item",
            input = """{"id":"rel-2"}""",
            output = listOf(
                UIMessagePart.Image(
                    url = "file:///chat/r2-copy.jpg",
                    metadata = buildJsonObject {
                        put("source", "relay_receive_item")
                        put("relay_id", "rel-2")
                        put("name", "virtual-screen.jpg")
                    },
                ),
                UIMessagePart.Text("""{"status":"received","id":"rel-2"}"""),
            ),
        )
        val step3 = deviceCallShot(
            callId = "dc-3",
            remoteRunId = "remote-vd-42",
            relayId = "rel-3",
            url = "file:///chat/r3.jpg",
            caption = "小米 18 · 滑动屏幕",
        )
        val otherRun = deviceCallShot(
            callId = "dc-4",
            remoteRunId = "remote-vd-99",
            relayId = "rel-4",
            url = "file:///chat/other.jpg",
            caption = "另一台设备 · 截图",
        )

        val relayFile = CrossDeviceInboxCardProjector.incomingRelayFileCard(
            RelayItemMeta(id = "rel-2", kind = RelayContract.KIND_IMAGE, mimeType = "image/jpeg", filename = "virtual-screen.jpg"),
        )
        val relayScreen = relayFile.copy(kind = CrossDeviceUnifiedContract.CARD_KIND_SCREEN, cardId = "screen:relay:rel-2")
        val cloudImage = UIMessagePart.Image(
            url = "file:///chat/legacy_virtual-screen.jpg",
            metadata = buildJsonObject {
                put("source", "cloud_dialogue_attachment")
                put("name", "virtual-screen.jpg")
                put("relay_id", "rel-2")
            },
        )
        val ordinaryPhoto = UIMessagePart.Tool(
            toolCallId = "keep-photo",
            toolName = "relay_receive_item",
            input = """{"id":"ordinary-photo"}""",
            output = listOf(
                cloudImage.copy(metadata = buildJsonObject {
                    put("source", "relay_receive_item")
                    put("name", "virtual-screen.jpg")
                    put("relay_id", "ordinary-photo")
                }),
                UIMessagePart.Text("""{"status":"received","id":"ordinary-photo"}"""),
            ),
        )
        val nodes = listOf(
            UIMessage(role = MessageRole.ASSISTANT, parts = listOf(step1)).toMessageNode(),
            UIMessage(role = MessageRole.ASSISTANT, parts = listOf(cloudImage, relayFile, relayScreen, dupRelayReceive)).toMessageNode(),
            UIMessage(role = MessageRole.ASSISTANT, parts = listOf(step2)).toMessageNode(),
            UIMessage(
                role = MessageRole.ASSISTANT,
                parts = listOf(step3, UIMessagePart.Text("远程任务已完成。")),
            ).toMessageNode(),
            UIMessage(role = MessageRole.ASSISTANT, parts = listOf(otherRun)).toMessageNode(),
            UIMessage(role = MessageRole.ASSISTANT, virtualScreenRunId = "remote-vd-99", parts = listOf(ordinaryPhoto)).toMessageNode(),
        )

        val plan = buildPlan(nodes)
        val cards = plan.entries.asReversed().filterIsInstance<ChatTimelineEntry.ProcessScreenshots>()
        assertEquals(2, cards.size)
        assertEquals("run:remote-vd-42", cards[0].group.runKey)
        assertEquals(
            listOf("file:///chat/r1.jpg", "file:///chat/r2.jpg", "file:///chat/r3.jpg"),
            cards[0].group.items.map { it.url },
        )
        assertEquals("run:remote-vd-99", cards[1].group.runKey)
        assertEquals(listOf("file:///chat/other.jpg"), cards[1].group.items.map { it.url })

        val visibleMessages = plan.entries.filterIsInstance<ChatTimelineEntry.Message>()
        assertTrue(visibleMessages.none { it.messageIndex == 1 })
        assertTrue(visibleMessages.any { it.messageIndex == 5 })
        val conclusion = visibleMessages.single { it.messageIndex == 3 }
        val conclusionTexts = conclusion.node.currentMessage.parts
            .groupMessageParts(conclusion.processScreenshotPolicy)
            .filterIsInstance<MessagePartBlock.ContentBlock>()
            .map { (it.part as UIMessagePart.Text).text }
        assertEquals(listOf("远程任务已完成。"), conclusionTexts)
    }

    @Test
    fun explicitRemotePeekUsesOneScreenCardEvenWhenCloudAlsoContainsItsImageAndFileCard() {
        val frame = "file:///chat/screen.jpg"
        val relayId = "peek-relay"
        val peekCard = UIMessagePart.CrossDeviceCard(
            kind = CrossDeviceUnifiedContract.CARD_KIND_SCREEN,
            cardId = "screen:xiaomi:123",
            payload = buildJsonObject {
                put("deviceId", "xiaomi")
                put("imageRef", frame)
                put("relayId", relayId)
            },
        )
        val inboxFile = CrossDeviceInboxCardProjector.incomingRelayFileCard(
            RelayItemMeta(id = relayId, kind = RelayContract.KIND_IMAGE, mimeType = "image/jpeg"),
        )
        val nodes = listOf(
            UIMessage(role = MessageRole.ASSISTANT, parts = listOf(inboxFile)).toMessageNode(),
            UIMessage(role = MessageRole.ASSISTANT, parts = listOf(UIMessagePart.Image(url = frame))).toMessageNode(),
            UIMessage(role = MessageRole.ASSISTANT, parts = listOf(peekCard)).toMessageNode(),
        )

        val plan = buildPlan(nodes)
        assertEquals(listOf(2), plan.entries.filterIsInstance<ChatTimelineEntry.Message>().map { it.messageIndex })
        assertTrue(plan.entries.none { it is ChatTimelineEntry.ProcessScreenshots })
    }

    @Test
    fun cloudDialogueRemoteScreenshotsMergeByRunIdWhileNormalImagesRemainInline() {
        val cloudShot1 = UIMessagePart.Image(
            url = "file:///chat/token1_virtual-screen.jpg",
            metadata = buildJsonObject {
                put("source", "cloud_dialogue_attachment")
                put("name", "virtual-screen.jpg")
                put("run_id", "cloud-work-77")
            },
        )
        val cloudShot2 = UIMessagePart.Image(
            url = "file:///chat/token2_virtual-screen.jpg",
            metadata = buildJsonObject {
                put("source", "cloud_dialogue_attachment")
                put("name", "virtual-screen.jpg")
                put("run_id", "cloud-work-77")
            },
        )
        val normalPhoto = UIMessagePart.Image(
            url = "file:///chat/token3_sunset.jpg",
            metadata = buildJsonObject {
                put("source", "cloud_dialogue_attachment")
                put("name", "sunset.jpg")
                put("run_id", "cloud-work-88")
            },
        )
        val nodes = listOf(
            UIMessage(
                role = MessageRole.ASSISTANT,
                parts = listOf(cloudShot1),
                annotations = listOf(UIMessageAnnotation.DialogueHostSource("cloud")),
            ).toMessageNode(),
            UIMessage(
                role = MessageRole.ASSISTANT,
                parts = listOf(UIMessagePart.Text("两张远程截图都拿到了。"), cloudShot2),
                annotations = listOf(UIMessageAnnotation.DialogueHostSource("cloud")),
            ).toMessageNode(),
            UIMessage(
                role = MessageRole.ASSISTANT,
                parts = listOf(normalPhoto),
                annotations = listOf(UIMessageAnnotation.DialogueHostSource("cloud")),
            ).toMessageNode(),
        )

        val plan = buildPlan(nodes)
        val cards = plan.entries.filterIsInstance<ChatTimelineEntry.ProcessScreenshots>()
        assertEquals(1, cards.size)
        assertEquals("run:cloud-work-77", cards.single().group.runKey)
        assertEquals(2, cards.single().group.items.size)

        // Normal photo message stays a regular Message with its Image part untouched.
        val normalEntry = plan.entries.filterIsInstance<ChatTimelineEntry.Message>().single { it.messageIndex == 2 }
        assertEquals(null, normalEntry.processScreenshotPolicy)
        assertTrue(normalEntry.node.currentMessage.parts.single() is UIMessagePart.Image)
    }

    @Test
    fun nonScreenshotMediaStaysInlineAndMixedSendToChatRetainsDocuments() {
        val galleryPhotoTool = UIMessagePart.Tool(
            toolCallId = "gallery-1",
            toolName = "send_to_chat",
            input = """{"path":"content://media/external/images/media/9"}""",
            output = listOf(
                UIMessagePart.Image(
                    url = "file:///chat/photo.jpg",
                    metadata = buildJsonObject {
                        put("source", "send_to_chat")
                        put("source_kind", "system_media")
                    },
                ),
                UIMessagePart.Text("""{"status":"sent","count":1}"""),
            ),
        )
        val generatedImageTool = UIMessagePart.Tool(
            toolCallId = "gen-1",
            toolName = "generate_image",
            input = """{"prompt":"cat"}""",
            output = listOf(
                UIMessagePart.Image(url = "file:///chat/cat.png"),
                UIMessagePart.Text("""{"status":"ok"}"""),
            ),
        )
        val mixedTool = UIMessagePart.Tool(
            toolCallId = "mixed-1",
            toolName = "send_to_chat",
            input = """{"paths":["/no_backup/screen-process/run-x/virtual-screen-1.jpg","/workspace/report.pdf"]}""",
            output = listOf(
                UIMessagePart.Image(
                    url = "file:///chat/vs1.jpg",
                    metadata = buildJsonObject {
                        put("source", "send_to_chat")
                        put("source_kind", "virtual_screen_capture")
                    },
                ),
                UIMessagePart.Document(
                    url = "file:///chat/report.pdf",
                    fileName = "report.pdf",
                    mime = "application/pdf",
                ),
                UIMessagePart.Text("""{"status":"sent","count":2}"""),
            ),
        )
        val nodes = listOf(
            UIMessage(role = MessageRole.ASSISTANT, parts = listOf(galleryPhotoTool, generatedImageTool)).toMessageNode(),
            UIMessage(role = MessageRole.ASSISTANT, parts = listOf(mixedTool)).toMessageNode(),
        )

        val projection = buildProcessScreenshotTimelineProjection(nodes)
        assertFalse(0 in projection.messagePolicies)
        assertFalse(0 in projection.standaloneGroupsByMessageIndex)

        val mixedPolicy = projection.messagePolicies[1]
        assertNotNull(mixedPolicy)
        val blocks = nodes[1].currentMessage.parts.groupMessageParts(mixedPolicy)
        assertEquals(1, blocks.filterIsInstance<MessagePartBlock.ProcessScreenshotsBlock>().size)
        val remainingTool = blocks.filterIsInstance<MessagePartBlock.ThinkingBlock>()
            .flatMap { it.steps }
            .filterIsInstance<ThinkingStep.ToolStep>()
            .single()
            .tool
        assertTrue(remainingTool.output.none { it is UIMessagePart.Image })
        assertEquals(1, remainingTool.output.filterIsInstance<UIMessagePart.Document>().size)
    }

    @Test
    fun incrementalPlanCacheUpdatesHeadCardWhenTailStreamsNewScreenshotForSameRun() {
        val user = UIMessage.user("操作酷安").toMessageNode()
        val head = UIMessage(
            role = MessageRole.ASSISTANT,
            virtualScreenRunId = "run-stream",
            parts = listOf(sendToChatShot("s1", "file:///chat/stream1.jpg", "第 1 步")),
        ).toMessageNode()
        val tailInitial = UIMessage(
            role = MessageRole.ASSISTANT,
            virtualScreenRunId = "run-stream",
            parts = listOf(UIMessagePart.Text("")),
        ).toMessageNode()

        val reuse = ChatTimelinePlanReuseCache()
        val cache = ChatVirtualItemCache()
        val postSend = PostSendTimelineState(null, null, null, null, false)
        val conv1 = Conversation(assistantId = Uuid.random(), messageNodes = listOf(user, head, tailInitial))

        val plan1 = reuse.build(
            conversation = conv1,
            assistant = null,
            showAssistantBubble = true,
            timelineLoading = true,
            hasHistoryLoadingItem = false,
            pendingMessageCount = 0,
            postSendState = postSend,
            virtualItemCache = cache,
        )
        assertEquals(
            1,
            plan1.entries.filterIsInstance<ChatTimelineEntry.ProcessScreenshots>().single().group.items.size,
        )

        val tailWithShot2 = tailInitial.copy(
            messages = listOf(
                tailInitial.currentMessage.copy(
                    parts = listOf(sendToChatShot("s2", "file:///chat/stream2.jpg", "第 2 步")),
                ),
            ),
        )
        val conv2 = conv1.copy(messageNodes = listOf(user, head, tailWithShot2))
        val plan2 = reuse.build(
            conversation = conv2,
            assistant = null,
            showAssistantBubble = true,
            timelineLoading = true,
            hasHistoryLoadingItem = false,
            pendingMessageCount = 0,
            postSendState = postSend,
            virtualItemCache = cache,
        )
        val fullPlan2 = buildPlan(conv2.messageNodes, timelineLoading = true)
        assertEquals(fullPlan2, plan2)
        val updatedCard = plan2.entries.filterIsInstance<ChatTimelineEntry.ProcessScreenshots>().single()
        assertEquals(2, updatedCard.group.items.size)
        assertEquals("file:///chat/stream2.jpg", updatedCard.group.items.last().url)
    }

    @Test
    fun crossDeviceToolsMaterializesRemoteVirtualScreenStepScreenshotForCardAndVision() = runTest {
        val context = RuntimeEnvironment.getApplication()
        val fakeJpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xD9.toByte())
        val fakeGateway = object : CrossDeviceToolGateway {
            override suspend fun listDevices(): List<DeviceCapabilitiesSnapshot> = cachedOnlineDevices()
            override fun cachedOnlineDevices(): List<DeviceCapabilitiesSnapshot> = listOf(
                DeviceCapabilitiesSnapshot(
                    deviceId = "xiaomi-18",
                    deviceName = "小米 18",
                    platform = "android",
                    live = true,
                    tools = listOf(DeviceToolContract.TOOL_VIRTUAL_SCREEN_RUN),
                ),
            )
            override suspend fun createDeviceCall(
                targetDeviceId: String,
                request: DeviceCallCreateRequest,
            ): DeviceCallStatusResponse = DeviceCallStatusResponse(
                callId = "call-tap-1",
                status = CrossDeviceUnifiedContract.CALL_STATUS_COMPLETED,
                result = buildJsonObject {
                    put("runId", "remote-vd-777")
                    put("packageName", "com.coolapk.market")
                    put("action", "tap")
                    put("executed", true)
                    put(
                        "screenshot",
                        buildJsonObject {
                            put("available", true)
                            put("runId", "remote-vd-777")
                            put("relayId", "relay-shot-1")
                            put("mimeType", "image/jpeg")
                            put("summary", "Android 虚拟屏截图")
                        },
                    )
                },
            )
            override suspend fun getDeviceCall(callId: String): DeviceCallStatusResponse = error("unused")
            override suspend fun screenPeek(request: DeviceScreenPeekRequest): DeviceScreenPeekResponse = error("unused")
            override suspend fun createRelayItem(request: RelayItemCreateRequest): RelayItemMeta = error("unused")
            override suspend fun getRelayItem(relayId: String): RelayItemDetail = RelayItemDetail(
                id = relayId,
                kind = RelayContract.KIND_IMAGE,
                mimeType = "image/jpeg",
                filename = "virtual-screen.jpg",
                dataBase64 = Base64.getEncoder().encodeToString(fakeJpeg),
            )
            override suspend fun createHandoff(request: ConversationHandoffCreateRequest): ConversationHandoffItem = error("unused")
            override suspend fun delegateTask(
                target: GatewayEndpointRole,
                conversationId: String,
                task: String,
            ): CrossDeviceToolGateway.DelegateOutcome = error("unused")
            override fun localDeviceId(): String = "local-android"
            override fun localDeviceName(): String = "Local Android"
            override fun localCapabilities(): List<String> = emptyList()
        }

        val tools = CrossDeviceTools(
            context = context,
            gateway = fakeGateway,
            conversationStore = null,
            workspaceManager = null,
            filesManager = null,
            screenAutomationTools = null,
            activityStore = AgentToolActivityStore(),
        )
        val deviceCall = tools.getTools(conversationId = null).first { it.name == TOOL_DEVICE_CALL }
        val output = deviceCall.execute(
            buildJsonObject {
                put("deviceId", "xiaomi-18")
                put("tool", DeviceToolContract.TOOL_VIRTUAL_SCREEN_RUN)
                put(
                    "arguments",
                    buildJsonObject {
                        put("action", "tap")
                        put("runId", "remote-vd-777")
                        put("x", 360)
                        put("y", 800)
                    },
                )
            },
        )

        // First part stays Text for existing contract compatibility.
        assertTrue(output.first() is UIMessagePart.Text)
        val image = output.filterIsInstance<UIMessagePart.Image>().single()
        assertEquals("remote_virtual_screen_capture", image.metadata?.get("source_kind")?.jsonPrimitive?.contentOrNull)
        assertEquals("remote-vd-777", image.metadata?.get("run_id")?.jsonPrimitive?.contentOrNull)
        assertEquals("relay-shot-1", image.metadata?.get("relay_id")?.jsonPrimitive?.contentOrNull)
        assertEquals("小米 18 · 点击屏幕", image.metadata?.get("caption")?.jsonPrimitive?.contentOrNull)

        // Vision model bridge strips raw tool image and forwards it as observation.
        val toolMessage = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(
                UIMessagePart.Tool(
                    toolCallId = "dc-tap-1",
                    toolName = TOOL_DEVICE_CALL,
                    input = """{"deviceId":"xiaomi-18","tool":"android_virtual_screen_run"}""",
                    output = output,
                ),
            ),
        )
        val visionMessages = withScreenCaptureForModel(listOf(toolMessage), vision = true)
        assertEquals(2, visionMessages.size)
        assertEquals(image, visionMessages.last().parts.last())
        assertTrue(
            (visionMessages.first().parts.single() as UIMessagePart.Tool).output.none { it is UIMessagePart.Image },
        )
    }

    @Test
    fun screenProcessFolderPathsGroupSameRunWithoutVirtualScreenRunId() {
        val dirA = "/data/no_backup/screen-process/dir-run-a"
        val dirB = "/data/no_backup/screen-process/dir-run-b"
        val nodes = listOf(
            UIMessage(
                role = MessageRole.ASSISTANT,
                parts = listOf(
                    sendToChatShot("f1", "file:///chat/f1.jpg", "A-1", inputPath = "$dirA/virtual-screen-1.jpg"),
                ),
            ).toMessageNode(),
            UIMessage(
                role = MessageRole.ASSISTANT,
                parts = listOf(
                    sendToChatShot("f2", "file:///chat/f2.jpg", "A-2", inputPath = "$dirA/virtual-screen-2.jpg"),
                ),
            ).toMessageNode(),
            UIMessage(
                role = MessageRole.ASSISTANT,
                parts = listOf(
                    sendToChatShot("f3", "file:///chat/f3.jpg", "B-1", inputPath = "$dirB/virtual-screen-3.jpg"),
                ),
            ).toMessageNode(),
        )

        val cards = buildPlan(nodes).entries.asReversed().filterIsInstance<ChatTimelineEntry.ProcessScreenshots>()
        assertEquals(2, cards.size)
        assertEquals("run-dir:dir-run-a", cards[0].group.runKey)
        assertEquals(2, cards[0].group.items.size)
        assertEquals("run-dir:dir-run-b", cards[1].group.runKey)
        assertEquals(1, cards[1].group.items.size)
    }

    private fun buildPlan(
        nodes: List<app.amber.core.model.MessageNode>,
        timelineLoading: Boolean = false,
    ) = buildChatTimelinePlan(
        conversation = Conversation(assistantId = Uuid.random(), messageNodes = nodes),
        assistant = null,
        showAssistantBubble = true,
        timelineLoading = timelineLoading,
        hasHistoryLoadingItem = false,
        pendingMessageCount = 0,
        postSendState = PostSendTimelineState(null, null, null, null, false),
        virtualItemCache = ChatVirtualItemCache(),
    )

    private fun sendToChatShot(
        callId: String,
        url: String,
        caption: String,
        sourceKind: String = "virtual_screen_capture",
        inputPath: String = url.removePrefix("file://"),
    ): UIMessagePart.Tool = UIMessagePart.Tool(
        toolCallId = callId,
        toolName = "send_to_chat",
        input = buildJsonObject {
            put("path", inputPath)
            put("caption", caption)
        }.toString(),
        output = listOf(
            UIMessagePart.Image(
                url = url,
                metadata = buildJsonObject {
                    put("source", "send_to_chat")
                    put("source_kind", sourceKind)
                    put("caption", caption)
                },
            ),
            UIMessagePart.Text(
                buildJsonObject {
                    put("status", "sent")
                    put("count", 1)
                    put("image_count", 1)
                    put("caption", caption)
                }.toString(),
            ),
        ),
    )

    private fun deviceCallShot(
        callId: String,
        remoteRunId: String,
        relayId: String,
        url: String,
        caption: String,
    ): UIMessagePart.Tool = UIMessagePart.Tool(
        toolCallId = callId,
        toolName = "device_call",
        input = buildJsonObject {
            put("deviceId", "xiaomi-18")
            put("tool", DeviceToolContract.TOOL_VIRTUAL_SCREEN_RUN)
            put("arguments", buildJsonObject { put("runId", remoteRunId) })
        }.toString(),
        output = listOf(
            UIMessagePart.Text(
                buildJsonObject {
                    put("callId", callId)
                    put("status", CrossDeviceUnifiedContract.CALL_STATUS_COMPLETED)
                    put(
                        "result",
                        buildJsonObject {
                            put("runId", remoteRunId)
                            put(
                                "screenshot",
                                buildJsonObject {
                                    put("runId", remoteRunId)
                                    put("relayId", relayId)
                                    put("summary", caption)
                                },
                            )
                        },
                    )
                }.toString(),
            ),
            UIMessagePart.Image(
                url = url,
                metadata = buildJsonObject {
                    put("source", "device_call")
                    put("source_kind", "remote_virtual_screen_capture")
                    put("run_id", remoteRunId)
                    put("relay_id", relayId)
                    put("caption", caption)
                },
            ),
        ),
    )
}
