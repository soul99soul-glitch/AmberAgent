package app.amber.feature.macgateway

import android.content.ContextWrapper
import app.amber.ai.core.MessageRole
import app.amber.ai.ui.ToolApprovalState
import app.amber.ai.ui.UIMessage
import app.amber.ai.ui.UIMessagePart
import app.amber.core.model.Conversation
import app.amber.core.model.MessageNode
import app.amber.feature.runtime.AgentToolActivityStore
import app.amber.feature.runtime.PermissionDecisionAction
import app.amber.feature.runtime.PermissionDecisionResolver
import app.amber.feature.runtime.ToolInvocationContext
import app.amber.feature.tools.CrossDeviceOutboundAuthorization
import app.amber.feature.tools.CrossDeviceToolGateway
import app.amber.feature.tools.CrossDeviceTools
import app.amber.feature.tools.TOOL_DELEGATE_TO
import app.amber.feature.tools.TOOL_HANDOFF_TO_DEVICE
import app.amber.feature.tools.TOOL_SEND_TO_DEVICE
import app.amber.feature.tools.ToolRegistry
import app.amber.feature.ui.pages.setting.toApprovalFeedback
import java.io.File
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger
import kotlin.uuid.Uuid
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Targeted security hotfix tests for H-01 (outbound handoff/delegate host authorization gate)
 * and H-02 (client human-readable feedback when cloud suspends or rejects remote L3 approval).
 */
@org.junit.runner.RunWith(org.robolectric.RobolectricTestRunner::class)
@org.robolectric.annotation.Config(sdk = [34], application = android.app.Application::class)
class CrossDeviceSecurityHotfixTest {

    private open class CountingGateway : CrossDeviceToolGateway {
        val listDevicesCalls = AtomicInteger(0)
        val relayUploadCalls = AtomicInteger(0)
        val handoffUploadCalls = AtomicInteger(0)
        val delegateCalls = AtomicInteger(0)
        var lastHandoffRequest: ConversationHandoffCreateRequest? = null

        override suspend fun listDevices(): List<DeviceCapabilitiesSnapshot> {
            listDevicesCalls.incrementAndGet()
            return listOf(
                DeviceCapabilitiesSnapshot(
                    deviceId = "mac-1",
                    deviceName = "MacBook Pro",
                    platform = "macos",
                    live = true,
                ),
            )
        }

        override suspend fun createDeviceCall(targetDeviceId: String, request: DeviceCallCreateRequest) =
            DeviceCallStatusResponse(callId = "c-1", status = CrossDeviceUnifiedContract.CALL_STATUS_COMPLETED)

        override suspend fun getDeviceCall(callId: String) =
            DeviceCallStatusResponse(callId = callId, status = CrossDeviceUnifiedContract.CALL_STATUS_COMPLETED)

        override suspend fun screenPeek(request: DeviceScreenPeekRequest) = DeviceScreenPeekResponse()

        override suspend fun createRelayItem(request: RelayItemCreateRequest): RelayItemMeta {
            relayUploadCalls.incrementAndGet()
            return RelayItemMeta(
                id = "rel-${relayUploadCalls.get()}",
                kind = request.kind,
                sourceDeviceId = "android-self",
                sourceDeviceName = "Android",
                sourcePlatform = "android",
                mimeType = request.mimeType,
                filename = request.filename,
                byteSize = 4,
                createdAtMs = 1_000L,
                expiresAtMs = 999_000L,
            )
        }

        override suspend fun getRelayItem(relayId: String) = throw UnsupportedOperationException()

        override suspend fun createHandoff(request: ConversationHandoffCreateRequest): ConversationHandoffItem {
            handoffUploadCalls.incrementAndGet()
            lastHandoffRequest = request
            return ConversationHandoffItem(
                id = "ho-${handoffUploadCalls.get()}",
                kind = request.kind ?: CrossDeviceWave2Contract.HANDOFF_KIND_CONTINUE,
                targetConversationId = request.targetConversationId,
                sourceDeviceId = "android-self",
                sourceDeviceName = "Android",
                sourcePlatform = "android",
                summary = request.summary,
                createdAtMs = 1_000L,
                expiresAtMs = 999_000L,
            )
        }

        override suspend fun delegateTask(
            target: GatewayEndpointRole,
            conversationId: String,
            task: String,
        ): CrossDeviceToolGateway.DelegateOutcome {
            delegateCalls.incrementAndGet()
            return CrossDeviceToolGateway.DelegateOutcome(
                status = CrossDeviceUnifiedContract.CARD_STATUS_DONE,
                targetLabel = if (target == GatewayEndpointRole.MAC) "Mac" else "云端",
                summary = "ok",
                detailText = "ok",
            )
        }

        override fun onlineCloudConnection() = MacGatewayConnection("gw", "Cloud", listOf("127.0.0.1"), 1, "fp", "android-self")
        override fun localDeviceId(): String = "android-self"
        override fun localDeviceName(): String = "Android"
        override fun localCapabilities(): List<String> = emptyList()
    }

    @Test
    fun blockRunRequiresBoundGrantAndUsesHostDepth() = runBlocking {
        val calls = mutableListOf<DeviceCallCreateRequest>()
        val gateway = object : CountingGateway() {
            var cached = true
            val peer = DeviceCapabilitiesSnapshot(deviceId = "peer", live = true,
                tools = listOf("block_run"), consent = mapOf("block_run" to true))
            override fun cachedOnlineDevices() = if (cached) listOf(peer) else emptyList()
            override suspend fun listDevices(): List<DeviceCapabilitiesSnapshot> {
                listDevicesCalls.incrementAndGet()
                return listOf(peer.copy(live = false, pushReachable = true))
            }
            override suspend fun createDeviceCall(targetDeviceId: String, request: DeviceCallCreateRequest): DeviceCallStatusResponse {
                calls += request
                return DeviceCallStatusResponse("call", "completed", buildJsonObject { put("ok", true) })
            }
        }
        val owner = Uuid.random()
        val tool = CrossDeviceTools(context = ContextWrapper(null), gateway = gateway, conversationStore = null,
            workspaceManager = null, filesManager = null, screenAutomationTools = null,
            activityStore = AgentToolActivityStore()).getTools(owner).single { it.name == "device_call" }
        val raw = """{"deviceId":"peer","tool":"block_run","arguments":{"name":"recipe__hello","inputs":{},"depth":1}}"""
        val args = kotlinx.serialization.json.Json.parseToJsonElement(raw)
        val request = UIMessagePart.Tool("block", tool.name, raw)
        val decision = PermissionDecisionResolver().resolve(tool, request, true, false)
        assertEquals(PermissionDecisionAction.ASK, decision.action)
        assertTrue(decision.reason.contains("命名积木"))
        assertTrue(app.amber.feature.runtime.AgentLiveStatusNotifier.requiresInAppApprovalOnly(request))
        assertTrue(app.amber.feature.bubble.AgentBubbleReducer.requiresInAppApproval(request))
        assertTrue(app.amber.feature.voice.VoiceInteractiveDecisionMatcher.isHighRiskTool("device_call", raw))
        val grant = checkNotNull(app.amber.feature.tools.buildCrossDeviceOutboundAuthorization(tool.name, owner.toString(), args))
        tool.execute(args)
        withContext(grant + app.amber.feature.recipe.BlockPath(List(4) { "parent" })) { tool.execute(args) }
        withContext(grant) { tool.execute(kotlinx.serialization.json.Json.parseToJsonElement(raw.replace("hello", "wrong"))) }
        assertTrue(calls.isEmpty())
        withContext(grant + app.amber.feature.recipe.BlockPath(listOf("one", "two"))) { tool.execute(args) }
        val sent = calls.single()
        assertEquals(owner.toString(), sent.conversationId)
        assertEquals("block_run", sent.tool)
        assertEquals("3", sent.arguments.getValue("depth").jsonPrimitive.content)
        assertEquals(0, gateway.listDevicesCalls.get())
        gateway.cached = false
        withContext(grant) { tool.execute(args) }
        assertEquals(1, gateway.listDevicesCalls.get())
        assertEquals(2, calls.size)
        assertEquals(PermissionDecisionAction.ASK, PermissionDecisionResolver().resolve(
            tool, request, true, true, invocationContext = ToolInvocationContext.SubAgent,
        ).action)
    }

    @Test
    fun `H-01 permission resolver enforces confirmation in cautious and standard modes while full autonomous allows paired targets`() {
        val gateway = CountingGateway()
        val tools = CrossDeviceTools(
            context = ContextWrapper(null),
            gateway = gateway,
            conversationStore = null,
            workspaceManager = null,
            filesManager = null,
            screenAutomationTools = null,
            activityStore = AgentToolActivityStore(),
        ).getTools(Uuid.random())
        val registry = ToolRegistry.from(tools)
        val byName = registry.tools().associateBy { it.name }
        val resolver = PermissionDecisionResolver()

        val sendTool = UIMessagePart.Tool(
            toolCallId = "tc-send",
            toolName = TOOL_SEND_TO_DEVICE,
            input = """{"deviceId":"mac-1","message":"帮我查一下今天的构建日志"}""",
            approvalState = ToolApprovalState.Auto,
        )
        val delegateTool = UIMessagePart.Tool(
            toolCallId = "tc-delegate",
            toolName = TOOL_DELEGATE_TO,
            input = """{"target":"cloud","task":"总结这段隐私对话"}""",
            approvalState = ToolApprovalState.Auto,
        )
        val macTask = delegateTool.copy(toolName = "device_call", input = """{"deviceId":"mac-1","tool":"mac_run_task"}""")

        // Cautious (false, false) and Standard-Auto (true, false) must still ASK and disclose target + scope
        for (autoApproveTools in listOf(false, true)) {
            val sendDecision = resolver.resolve(
                toolDef = byName[TOOL_SEND_TO_DEVICE],
                tool = sendTool,
                autoApproveTools = autoApproveTools,
                autoApproveHighRiskTools = false,
                invocationContext = ToolInvocationContext.Normal,
            )
            assertEquals(PermissionDecisionAction.ASK, sendDecision.action)
            assertTrue(sendDecision.reason.contains("mac-1"))
            assertTrue(sendDecision.reason.contains("范围"))

            val delegateDecision = resolver.resolve(
                toolDef = byName[TOOL_DELEGATE_TO],
                tool = delegateTool,
                autoApproveTools = autoApproveTools,
                autoApproveHighRiskTools = false,
                invocationContext = ToolInvocationContext.Normal,
            )
            assertEquals(PermissionDecisionAction.ASK, delegateDecision.action)
            assertTrue(delegateDecision.reason.contains("云端"))
            assertTrue(delegateDecision.reason.contains("范围"))

            assertEquals(PermissionDecisionAction.ASK, resolver.resolve(byName["device_call"], macTask, autoApproveTools, false).action)
        }
        assertTrue(app.amber.feature.runtime.AgentLiveStatusNotifier.requiresInAppApprovalOnly(macTask))
        assertTrue(app.amber.feature.runtime.AgentLiveStatusNotifier.requiresInAppApprovalOnly(sendTool))

        // FULL_AUTONOMOUS (autoApproveHighRiskTools = true) in Normal user turn auto-approves paired cross-device calls
        assertEquals(
            PermissionDecisionAction.ALLOW,
            resolver.resolve(byName[TOOL_SEND_TO_DEVICE], sendTool, true, true, invocationContext = ToolInvocationContext.Normal).action,
        )
        assertEquals(
            PermissionDecisionAction.ALLOW,
            resolver.resolve(byName[TOOL_DELEGATE_TO], delegateTool, true, true, invocationContext = ToolInvocationContext.Normal).action,
        )
        assertEquals(
            PermissionDecisionAction.ALLOW,
            resolver.resolve(byName["device_call"], macTask, true, true, invocationContext = ToolInvocationContext.Normal).action,
        )

        // SubAgent / background without approval still parks at ASK (pending confirmation) even in full-autonomous
        val bgDecision = resolver.resolve(
            toolDef = byName[TOOL_DELEGATE_TO],
            tool = delegateTool,
            autoApproveTools = true,
            autoApproveHighRiskTools = true,
            invocationContext = ToolInvocationContext.SubAgent,
        )
        assertEquals(PermissionDecisionAction.ASK, bgDecision.action)
        val subAgentSend = resolver.resolve(
            toolDef = byName[TOOL_SEND_TO_DEVICE],
            tool = sendTool,
            autoApproveTools = true,
            autoApproveHighRiskTools = true,
            invocationContext = ToolInvocationContext.SubAgent,
        )
        assertEquals(PermissionDecisionAction.ASK, subAgentSend.action)
    }

    @Test
    fun `H-01 unauthorized local turn uploads zero bodies and zero attachments while user handoff and origin-bound return succeed`() =
        runBlocking {
            val tempDir = Files.createTempDirectory("h01-android-test").toFile()
            try {
                val application = org.robolectric.RuntimeEnvironment.getApplication()
                val context = object : ContextWrapper(application) {
                    override fun getFilesDir(): File = tempDir
                }
                val attachmentFile = File(tempDir, "upload/secret.txt").apply {
                    parentFile!!.mkdirs()
                    writeText("local-only-secret")
                }
                val convId = Uuid.random()
                val conversation = Conversation(
                    id = convId,
                    assistantId = Uuid.random(),
                    title = "私密本机对话",
                    messageNodes = listOf(
                        MessageNode.of(
                            UIMessage(
                                role = MessageRole.USER,
                                parts = listOf(
                                    UIMessagePart.Text("这是一条本机私密消息"),
                                    UIMessagePart.Document(
                                        url = attachmentFile.toURI().toString(),
                                        fileName = "secret.txt",
                                        mime = "text/plain",
                                    ),
                                ),
                            ),
                        ),
                        MessageNode.of(UIMessage.assistant("已完成的结论").let { it.copy(finishedAt = it.createdAt) }),
                    ),
                )
                val gateway = CountingGateway()
                var historyReads = 0
                val crossDeviceTools = CrossDeviceTools(
                    context = context,
                    gateway = gateway,
                    conversationStore = null,
                    handoffConversation = { id ->
                        historyReads++
                        conversation.takeIf { it.id == id }
                    },
                    workspaceManager = app.amber.feature.workspace.WorkspaceManager(context),
                    filesManager = null,
                    screenAutomationTools = null,
                    activityStore = AgentToolActivityStore(),
                )
                val toolMap = crossDeviceTools.getTools(convId).associateBy { it.name }

                // 1. Unauthorized send_to_device -> 0 body uploads, 0 attachment uploads
                val blockedSend = toolMap.getValue(TOOL_SEND_TO_DEVICE).execute(
                    buildJsonObject {
                        put("deviceId", "mac-1")
                        put("message", "私密内容")
                    },
                )
                val blockedSendJson = MacGatewayJson.parseToJsonElement(
                    blockedSend.filterIsInstance<UIMessagePart.Text>().single().text,
                ).jsonObject
                assertEquals("pending_confirmation", blockedSendJson["status"]?.jsonPrimitive?.content)
                assertEquals(0, gateway.handoffUploadCalls.get())
                assertEquals(0, gateway.relayUploadCalls.get())

                // 2. Unauthorized direct sendHandoff -> 0 body uploads, 0 attachment uploads
                val blockedDirect = crossDeviceTools.sendHandoff(
                    conversation = conversation,
                    deviceId = "mac-1",
                    targetDeviceName = "MacBook Pro",
                )
                assertTrue(blockedDirect.none { it is UIMessagePart.CrossDeviceCard })
                assertEquals(0, gateway.handoffUploadCalls.get())
                assertEquals(0, gateway.relayUploadCalls.get())

                // 3. Unauthorized delegate_to(cloud) -> 0 delegate calls
                val blockedDelegate = toolMap.getValue(TOOL_DELEGATE_TO).execute(
                    buildJsonObject {
                        put("target", "cloud")
                        put("task", "把私密对话发到云端")
                    },
                )
                val blockedDelegateJson = MacGatewayJson.parseToJsonElement(
                    blockedDelegate.filterIsInstance<UIMessagePart.Text>().single().text,
                ).jsonObject
                assertEquals("pending_confirmation", blockedDelegateJson["status"]?.jsonPrimitive?.content)
                assertEquals(0, gateway.delegateCalls.get())

                val standby = withContext(CrossDeviceOutboundAuthorization.forDelegate(convId.toString(), "cloud")) {
                    toolMap.getValue(TOOL_DELEGATE_TO).execute(buildJsonObject {
                        put("target", "cloud")
                        put("task", "公开天气预报")
                        put("ifBackgroundExpires", true)
                    })
                }
                val receipt = MacGatewayJson.parseToJsonElement((standby.single() as UIMessagePart.Text).text).jsonObject
                assertEquals("background_standby", receipt["status"]?.jsonPrimitive?.content)
                assertEquals(gateway.onlineCloudConnection().continuationBinding(convId.toString()), receipt["binding"]?.jsonPrimitive?.content)
                assertEquals(0, gateway.delegateCalls.get())

                val wrongSession = CrossDeviceOutboundAuthorization.forUserHandoff(Uuid.random().toString(), "mac-1")
                val scoped = CrossDeviceOutboundAuthorization.forUserHandoff(convId.toString(), "mac-1")
                for ((grant, target) in listOf(wrongSession to "mac-1", scoped to null)) {
                    crossDeviceTools.sendHandoff(conversation, deviceId = target, authorization = grant)
                }
                crossDeviceTools.sendHandoff(conversation, deviceId = "mac-1", kind = "return_result",
                    targetConversationId = "unverified", authorization = CrossDeviceOutboundAuthorization.forUserHandoff(
                        convId.toString(), "mac-1", "return_result", "unverified"))
                assertEquals(0, gateway.handoffUploadCalls.get())
                val macTask = toolMap.getValue("device_call").execute(buildJsonObject {
                    put("tool", "mac_run_task")
                    put("deviceId", "mac-1")
                })
                assertTrue(macTask.filterIsInstance<UIMessagePart.Text>().single().text.contains("请使用跨端发消息工具"))

                // 4. User-initiated handoff with explicit host authorization succeeds in one step
                val userHandoff = crossDeviceTools.sendHandoff(
                    conversation = conversation,
                    deviceId = "mac-1",
                    targetDeviceName = "MacBook Pro",
                    authorization = CrossDeviceOutboundAuthorization.forUserHandoff(
                        conversationId = convId.toString(),
                        targetDeviceId = "mac-1",
                    ),
                )
                assertTrue(userHandoff.filterIsInstance<UIMessagePart.CrossDeviceCard>().isEmpty())
                assertTrue(userHandoff.filterIsInstance<UIMessagePart.Text>().single().text.contains("\"handoffId\""))
                assertEquals(1, gateway.handoffUploadCalls.get())

                assertEquals(1, gateway.relayUploadCalls.get())

                // 5. return_result strictly bound to origin device & origin conversation
                HandoffOriginStore.resetForTest()
                HandoffOriginStore.record(
                    context = null,
                    conversationId = convId.toString(),
                    pointer = HandoffOriginPointer(
                        sourceDeviceId = "origin-mac",
                        sourceDeviceName = "Origin Mac",
                        sourceConversationId = "origin-conv-42",
                        createdAtMs = 1_000L,
                    ),
                )
                val mismatchReturn = crossDeviceTools.sendHandoff(
                    conversation = conversation,
                    deviceId = "attacker-dev",
                    kind = CrossDeviceWave2Contract.HANDOFF_KIND_RETURN_RESULT,
                    targetConversationId = "attacker-conv",
                    authorization = CrossDeviceOutboundAuthorization.forUserHandoff(
                        conversationId = convId.toString(),
                        targetDeviceId = "attacker-dev",
                        kind = CrossDeviceWave2Contract.HANDOFF_KIND_RETURN_RESULT,
                        targetConversationId = "attacker-conv",
                    ),
                )
                assertTrue(mismatchReturn.none { it is UIMessagePart.CrossDeviceCard })
                assertEquals(1, gateway.handoffUploadCalls.get())

                assertEquals(0, historyReads)

                val boundReturn = crossDeviceTools.sendHandoff(
                    conversation = conversation,
                    deviceId = null,
                    kind = CrossDeviceWave2Contract.HANDOFF_KIND_RETURN_RESULT,
                    authorization = CrossDeviceOutboundAuthorization.forUserHandoff(
                        conversationId = convId.toString(),
                        targetDeviceId = null,
                        kind = CrossDeviceWave2Contract.HANDOFF_KIND_RETURN_RESULT,
                    ),
                )
                assertTrue(boundReturn.filterIsInstance<UIMessagePart.CrossDeviceCard>().isEmpty())
                assertTrue(boundReturn.filterIsInstance<UIMessagePart.Text>().single().text.contains("\"handoffId\""))
                assertEquals(2, gateway.handoffUploadCalls.get())
                assertEquals(1, gateway.relayUploadCalls.get())
                assertEquals(listOf("已完成的结论"), gateway.lastHandoffRequest?.messages?.map { it.text })
                assertEquals("已完成的结论", gateway.lastHandoffRequest?.summary)
                assertEquals("origin-mac", gateway.lastHandoffRequest?.targetDeviceId)
                assertEquals("origin-conv-42", gateway.lastHandoffRequest?.targetConversationId)

                val incoming = ConversationHandoffItem(id = "result", kind = "return_result", targetDeviceId = "android-self",
                    targetConversationId = convId.toString(), createdAtMs = 1, expiresAtMs = 100)
                assertEquals(convId, incoming.returnDestination("android-self"))
                assertEquals(null, incoming.returnDestination("another-device"))
                assertEquals(null, incoming.copy(targetConversationId = null).returnDestination("android-self"))
            } finally {
                HandoffOriginStore.resetForTest()
                tempDir.deleteRecursively()
            }
        }

    @Test
    fun `H-02 suspended waiting and denied remote L3 approval produce clear non-error human feedback`() {
        val suspendedResp = ApprovalResolveResponse(
            resolved = false,
            id = "ap-l3-1",
            status = CrossDeviceWave2Contract.STATUS_SUSPENDED,
        )
        assertTrue(suspendedResp.isAwaitingOrSuspended)
        val suspendedFb = suspendedResp.toApprovalFeedback()
        assertFalse(suspendedFb.isError)
        assertEquals(CrossDeviceUnifiedContract.CARD_STATUS_PENDING, suspendedFb.cardStatus)
        assertTrue(suspendedFb.message.contains("原设备"))
        assertTrue(suspendedFb.message.contains("等待") || suspendedFb.message.contains("暂挂"))

        val deniedResp = ApprovalResolveResponse(
            resolved = true,
            id = "ap-l3-2",
            status = CrossDeviceWave2Contract.STATUS_DENIED,
        )
        assertTrue(deniedResp.isDeniedOrRejected)
        val deniedFb = deniedResp.toApprovalFeedback()
        assertFalse(deniedFb.isError)
        assertEquals(CrossDeviceUnifiedContract.CARD_STATUS_FAILED, deniedFb.cardStatus)
        assertTrue(deniedFb.message.contains("拒绝"))

        val forbiddenSuspended = MacGatewayException.Forbidden(
            code = "remote_l3_approval_suspended",
            requiresLocalApproval = true,
            riskLevel = "L3",
        ).toApprovalFeedback()
        assertFalse(forbiddenSuspended.isError)
        assertEquals(CrossDeviceUnifiedContract.CARD_STATUS_PENDING, forbiddenSuspended.cardStatus)
        assertTrue(forbiddenSuspended.message.contains("暂挂"))
        assertTrue(forbiddenSuspended.message.contains("原设备"))

        val failed = ApprovalResolveResponse(false, "ap-l3-1", "failed")
        assertFalse(failed.isAwaitingOrSuspended)
        assertTrue(failed.toApprovalFeedback().isError)
        assertEquals(CrossDeviceUnifiedContract.CARD_STATUS_FAILED, failed.toApprovalFeedback().cardStatus)
        assertTrue(MacGatewayException.Forbidden("device_revoked", riskLevel = "L3").toApprovalFeedback().isError)

        val biometricWaiting = MacGatewayException.Forbidden(
            code = "foreground_biometric_required",
            requiresLocalApproval = true,
            riskLevel = "L3",
        ).toApprovalFeedback()
        assertFalse(biometricWaiting.isError)
        assertEquals(CrossDeviceUnifiedContract.CARD_STATUS_PENDING, biometricWaiting.cardStatus)
        assertTrue(biometricWaiting.message.contains("等待"))
    }
}
