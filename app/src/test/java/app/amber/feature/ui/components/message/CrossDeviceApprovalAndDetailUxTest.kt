package app.amber.feature.ui.components.message

import android.app.Application
import android.content.ContextWrapper
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import app.amber.ai.core.Tool
import app.amber.ai.ui.ToolApprovalState
import app.amber.ai.ui.UIMessagePart
import app.amber.core.service.describeToolActivityNaturally
import app.amber.core.utils.JsonInstant
import app.amber.feature.macgateway.ConversationHandoffCreateRequest
import app.amber.feature.macgateway.ConversationHandoffItem
import app.amber.feature.macgateway.CrossDeviceUnifiedContract
import app.amber.feature.macgateway.CrossDeviceWave2Contract
import app.amber.feature.macgateway.DeviceCallCreateRequest
import app.amber.feature.macgateway.DeviceCallStatusResponse
import app.amber.feature.macgateway.DeviceCapabilitiesSnapshot
import app.amber.feature.macgateway.DeviceScreenPeekRequest
import app.amber.feature.macgateway.DeviceScreenPeekResponse
import app.amber.feature.macgateway.GatewayEndpointRole
import app.amber.feature.macgateway.RelayItemCreateRequest
import app.amber.feature.macgateway.RelayItemDetail
import app.amber.feature.macgateway.RelayItemMeta
import app.amber.feature.runtime.AgentToolActivityStore
import app.amber.feature.runtime.AgentToolDispatcher
import app.amber.feature.runtime.CapabilityPermissionContext
import app.amber.feature.runtime.PermissionDecisionAction
import app.amber.feature.runtime.PermissionDecisionResolver
import app.amber.feature.runtime.ToolInvocationContext
import app.amber.feature.tools.CrossDeviceToolGateway
import app.amber.feature.tools.CrossDeviceTools
import app.amber.feature.tools.TOOL_DELEGATE_TO
import app.amber.feature.tools.TOOL_DEVICE_CALL
import app.amber.feature.tools.TOOL_DEVICE_SCREEN_RECORD
import app.amber.feature.tools.TOOL_DEVICE_SCREEN_SNAPSHOT
import app.amber.feature.tools.TOOL_DEVICE_SEND_FILE
import app.amber.feature.tools.TOOL_HANDOFF_TO_DEVICE
import app.amber.feature.tools.TOOL_RELAY_SEND_TO_DEVICE
import app.amber.feature.tools.TOOL_SEND_TO_DEVICE
import app.amber.feature.ui.theme.AmberLight
import app.amber.feature.ui.theme.LocalAmberTokens
import app.amber.feature.ui.theme.LocalAmberType
import app.amber.feature.ui.theme.defaultAmberTextStyles
import java.util.concurrent.atomic.AtomicInteger
import kotlin.uuid.Uuid
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = Application::class, qualifiers = "zh-rCN-w400dp-h900dp-xxhdpi")
class CrossDeviceApprovalAndDetailUxTest {

    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    private fun stubCrossDeviceToolDef(name: String): Tool = Tool(
        name = name,
        description = name,
        needsApproval = true,
        allowsAutoApproval = name == TOOL_DEVICE_CALL,
        mandatoryApproval = name != TOOL_DEVICE_CALL,
        execute = { emptyList() },
    )

    @Test
    fun fullAutonomousAutoApprovesPairedCrossDeviceToolsWhileStandardAndCautiousStillAsk() {
        val resolver = PermissionDecisionResolver()
        val cases = listOf(
            TOOL_SEND_TO_DEVICE to """{"deviceId":"iphone-1","message":"帮我查一下明天北京天气"}""",
            TOOL_SEND_TO_DEVICE to """{"message":"顺便帮我看看日程"}""",
            TOOL_RELAY_SEND_TO_DEVICE to """{"kind":"clipboard","target_platform":"ios","ttl_seconds":3600,"text":"查询结果"}""",
            TOOL_DEVICE_SEND_FILE to """{"deviceId":"iphone-1","path":"/workspace/report.pdf"}""",
            TOOL_HANDOFF_TO_DEVICE to """{"deviceId":"mac-1","kind":"continue"}""",
            TOOL_HANDOFF_TO_DEVICE to """{"kind":"return_result"}""",
            TOOL_DELEGATE_TO to """{"target":"cloud","task":"整理纪要"}""",
            TOOL_DEVICE_CALL to """{"deviceId":"mac-1","tool":"mac_run_task","arguments":{"task":"跑单测"}}""",
            TOOL_DEVICE_CALL to """{"deviceId":"mac-1","tool":"screen.snapshot"}""",
            TOOL_DEVICE_SCREEN_SNAPSHOT to """{"deviceId":"mac-1"}""",
            TOOL_DEVICE_SCREEN_RECORD to """{"deviceId":"mac-1","seconds":8}""",
        )

        for ((name, input) in cases) {
            val def = stubCrossDeviceToolDef(name)
            val call = UIMessagePart.Tool(
                toolCallId = "tc-$name",
                toolName = name,
                input = input,
                approvalState = ToolApprovalState.Auto,
            )

            // 1. FULL_AUTONOMOUS (autoApproveHighRiskTools = true) in normal user turn -> ALLOW
            val fullAuto = resolver.resolve(
                toolDef = def,
                tool = call,
                autoApproveTools = true,
                autoApproveHighRiskTools = true,
                invocationContext = ToolInvocationContext.Normal,
            )
            assertEquals("$name should auto-allow in FULL_AUTONOMOUS", PermissionDecisionAction.ALLOW, fullAuto.action)
            assertEquals("settings_unattended", fullAuto.source)

            // 2. STANDARD_AUTO (autoApproveTools = true, autoApproveHighRiskTools = false) -> ASK
            val standard = resolver.resolve(
                toolDef = def,
                tool = call,
                autoApproveTools = true,
                autoApproveHighRiskTools = false,
                invocationContext = ToolInvocationContext.Normal,
            )
            assertEquals("$name should still ASK in STANDARD_AUTO", PermissionDecisionAction.ASK, standard.action)
            assertEquals("cross_device_approval", standard.source)

            // 3. CAUTIOUS (false, false) -> ASK
            val cautious = resolver.resolve(
                toolDef = def,
                tool = call,
                autoApproveTools = false,
                autoApproveHighRiskTools = false,
                invocationContext = ToolInvocationContext.Normal,
            )
            assertEquals("$name should still ASK in CAUTIOUS", PermissionDecisionAction.ASK, cautious.action)

            // 4. SubAgent context still ASK even with autoApproveHighRiskTools = true
            val subAgent = resolver.resolve(
                toolDef = def,
                tool = call,
                autoApproveTools = true,
                autoApproveHighRiskTools = true,
                invocationContext = ToolInvocationContext.SubAgent,
            )
            assertEquals("$name should still ASK in SubAgent", PermissionDecisionAction.ASK, subAgent.action)
        }

        // Unpaired / invalid targets must NOT bypass approval even in FULL_AUTONOMOUS
        val invalidPlatformRelay = resolver.resolve(
            toolDef = stubCrossDeviceToolDef(TOOL_RELAY_SEND_TO_DEVICE),
            tool = UIMessagePart.Tool(
                toolCallId = "tc-bad-relay",
                toolName = TOOL_RELAY_SEND_TO_DEVICE,
                input = """{"target_platform":"unknown_host","text":"hi"}""",
            ),
            autoApproveTools = true,
            autoApproveHighRiskTools = true,
            invocationContext = ToolInvocationContext.Normal,
        )
        assertEquals(PermissionDecisionAction.ASK, invalidPlatformRelay.action)

        val missingDeviceHandoff = resolver.resolve(
            toolDef = stubCrossDeviceToolDef(TOOL_HANDOFF_TO_DEVICE),
            tool = UIMessagePart.Tool(
                toolCallId = "tc-bad-handoff",
                toolName = TOOL_HANDOFF_TO_DEVICE,
                input = """{"kind":"continue"}""",
            ),
            autoApproveTools = true,
            autoApproveHighRiskTools = true,
            invocationContext = ToolInvocationContext.Normal,
        )
        assertEquals(PermissionDecisionAction.ASK, missingDeviceHandoff.action)
    }

    @Test
    fun dispatcherIssuesOutboundAuthorizationInFullAutonomousAndParksInStandardMode() = runBlocking {
        val delegateCalls = AtomicInteger(0)
        val gateway = object : CrossDeviceToolGateway {
            override suspend fun listDevices(): List<DeviceCapabilitiesSnapshot> = listOf(
                DeviceCapabilitiesSnapshot(deviceId = "iphone-1", deviceName = "iPhone 18 Pro", platform = "ios", live = true),
            )
            override suspend fun createDeviceCall(targetDeviceId: String, request: DeviceCallCreateRequest) =
                DeviceCallStatusResponse(callId = "c-1", status = CrossDeviceUnifiedContract.CALL_STATUS_COMPLETED)
            override suspend fun getDeviceCall(callId: String) =
                DeviceCallStatusResponse(callId = callId, status = CrossDeviceUnifiedContract.CALL_STATUS_COMPLETED)
            override suspend fun screenPeek(request: DeviceScreenPeekRequest) = DeviceScreenPeekResponse()
            override suspend fun createRelayItem(request: RelayItemCreateRequest) = throw UnsupportedOperationException()
            override suspend fun getRelayItem(relayId: String): RelayItemDetail = throw UnsupportedOperationException()
            override suspend fun createHandoff(request: ConversationHandoffCreateRequest) =
                ConversationHandoffItem(
                    id = "ho-1",
                    kind = request.kind ?: CrossDeviceWave2Contract.HANDOFF_KIND_CONTINUE,
                    sourceDeviceId = "android-self",
                    sourceDeviceName = "Android",
                    sourcePlatform = "android",
                    summary = request.summary,
                    createdAtMs = 1_000L,
                    expiresAtMs = 999_000L,
                )
            override suspend fun delegateTask(target: GatewayEndpointRole, conversationId: String, task: String): CrossDeviceToolGateway.DelegateOutcome {
                delegateCalls.incrementAndGet()
                return CrossDeviceToolGateway.DelegateOutcome(
                    status = CrossDeviceUnifiedContract.CARD_STATUS_DONE,
                    targetLabel = "Mac",
                    summary = "已完成",
                    detailText = "已完成",
                )
            }
            override fun localDeviceId(): String = "android-self"
            override fun localDeviceName(): String = "Android"
            override fun localCapabilities(): List<String> = emptyList()
        }

        val convId = Uuid.random()
        val tools = CrossDeviceTools(
            context = ContextWrapper(null),
            gateway = gateway,
            conversationStore = null,
            workspaceManager = null,
            filesManager = null,
            screenAutomationTools = null,
            activityStore = AgentToolActivityStore(),
        ).getTools(convId).associateBy { it.name }

        val dispatcher = AgentToolDispatcher(
            json = JsonInstant,
            permissionDecisionResolver = PermissionDecisionResolver(),
        )
        val delegatePart = UIMessagePart.Tool(
            toolCallId = "tc-delegate-1",
            toolName = TOOL_DELEGATE_TO,
            input = """{"target":"cloud","task":"帮我查一下今天日程"}""",
            approvalState = ToolApprovalState.Auto,
        )

        // Standard-Auto parks at Pending without executing
        val parked = dispatcher.execute(
            tool = delegatePart,
            toolDef = tools[TOOL_DELEGATE_TO],
            autoApproveTools = true,
            autoApproveHighRiskTools = false,
            invocationContext = ToolInvocationContext.Normal,
            permissionContext = CapabilityPermissionContext(conversationId = convId.toString()),
        )
        assertEquals(ToolApprovalState.Pending, parked?.approvalState)
        assertEquals(0, delegateCalls.get())

        // Full-Autonomous executes directly and satisfies H-01 outbound authorization
        val executed = dispatcher.execute(
            tool = delegatePart,
            toolDef = tools[TOOL_DELEGATE_TO],
            autoApproveTools = true,
            autoApproveHighRiskTools = true,
            invocationContext = ToolInvocationContext.Normal,
            permissionContext = CapabilityPermissionContext(conversationId = convId.toString()),
        )
        assertEquals(1, delegateCalls.get())
        val outputText = executed?.output?.filterIsInstance<UIMessagePart.Text>()?.single()?.text.orEmpty()
        assertFalse("must not be blocked by pending_confirmation", outputText.contains("pending_confirmation"))
        assertTrue(outputText.contains("done"))

        // send_to_device also parks in Standard-Auto and executes with H-01 outbound auth in Full-Autonomous
        val sendPart = UIMessagePart.Tool(
            toolCallId = "tc-send-1",
            toolName = TOOL_SEND_TO_DEVICE,
            input = """{"deviceId":"iphone-1","message":"帮我查一下明天北京天气"}""",
            approvalState = ToolApprovalState.Auto,
        )
        val parkedSend = dispatcher.execute(
            tool = sendPart,
            toolDef = tools[TOOL_SEND_TO_DEVICE],
            autoApproveTools = true,
            autoApproveHighRiskTools = false,
            invocationContext = ToolInvocationContext.Normal,
            permissionContext = CapabilityPermissionContext(conversationId = convId.toString()),
        )
        assertEquals(ToolApprovalState.Pending, parkedSend?.approvalState)

        val executedSend = dispatcher.execute(
            tool = sendPart,
            toolDef = tools[TOOL_SEND_TO_DEVICE],
            autoApproveTools = true,
            autoApproveHighRiskTools = true,
            invocationContext = ToolInvocationContext.Normal,
            permissionContext = CapabilityPermissionContext(conversationId = convId.toString()),
        )
        val sendOutText = executedSend?.output?.filterIsInstance<UIMessagePart.Text>()?.single()?.text.orEmpty()
        assertFalse("send_to_device must not be blocked by pending_confirmation", sendOutText.contains("pending_confirmation"))
        assertTrue(sendOutText.contains("\"awaitingReply\":true"))
    }

    @Test
    fun approvalCardAndDetailSheetUsePlainHumanLanguageWithoutToolNamesOrRawJson() {
        val relayInputJson = """
            {
              "display_title": "再发一条给 iPhone",
              "kind": "clipboard",
              "target_platform": "ios",
              "ttl_seconds": 3600,
              "text": "北京公积金查询结果：月缴存额 7064 元，账户余额 219,009.97 元。"
            }
        """.trimIndent()
        val arguments = JsonInstant.parseToJsonElement(relayInputJson)
        val summary = formatApprovalCardSummary(TOOL_RELAY_SEND_TO_DEVICE, arguments)!!
        assertTrue(summary.contains("发给 iPhone"))
        assertTrue(summary.contains("北京公积金查询结果"))
        assertTrue(summary.contains("1 小时内有效"))
        assertFalse(summary.contains(TOOL_RELAY_SEND_TO_DEVICE))
        assertFalse(summary.contains("target_platform"))
        assertFalse(summary.contains("ttl_seconds"))

        val runningStatus = describeToolActivityNaturally(TOOL_RELAY_SEND_TO_DEVICE, JsonInstant.parseToJsonElement("""{"target_platform":"ios"}"""))
        assertEquals("正在发给 iPhone", runningStatus)

        compose.setContent {
            CompositionLocalProvider(
                LocalAmberTokens provides AmberLight,
                LocalAmberType provides defaultAmberTextStyles(),
            ) {
                MaterialTheme {
                    Box(modifier = Modifier.width(380.dp)) {
                        ChatToolApprovalCard(
                            title = toolDisplayTitle(TOOL_RELAY_SEND_TO_DEVICE, arguments, null),
                            toolName = TOOL_RELAY_SEND_TO_DEVICE,
                            kindLabel = toolKindLabel(getToolKind(TOOL_RELAY_SEND_TO_DEVICE), TOOL_RELAY_SEND_TO_DEVICE),
                            icon = getToolIcon(TOOL_RELAY_SEND_TO_DEVICE, null),
                            statusLabel = "等待授权",
                            detailsLabel = "查看详情",
                            denyLabel = "拒绝",
                            approveLabel = "批准",
                            onDetails = {},
                            onDeny = {},
                            onApprove = {},
                            summary = summary,
                        )
                    }
                }
            }
        }

        compose.onNodeWithText("再发一条给 iPhone").assertIsDisplayed()
        compose.onNodeWithText("1 小时内有效", substring = true).assertIsDisplayed()
        compose.onNodeWithText(TOOL_RELAY_SEND_TO_DEVICE, substring = true).assertDoesNotExist()
        compose.onNodeWithText("工具 ·", substring = true).assertDoesNotExist()
        compose.onNode(hasClickAction() and hasText("查看详情")).assertIsDisplayed().assertHeightIsAtLeast(48.dp)
        compose.onNode(hasClickAction() and hasText("拒绝")).assertIsDisplayed().assertHeightIsAtLeast(48.dp)
        compose.onNode(hasClickAction() and hasText("批准")).assertIsDisplayed().assertHeightIsAtLeast(48.dp)
    }

    @Test
    fun humanToolDetailContentHidesToolNamesAndRawJsonByDefaultAndShowsReadableFields() {
        val relayArgs = JsonInstant.parseToJsonElement(
            """
            {
              "display_title": "发给 iPhone",
              "kind": "clipboard",
              "target_platform": "ios",
              "ttl_seconds": 3600,
              "text": "北京公积金查询结果\n月缴存额 7064 元"
            }
            """.trimIndent(),
        )
        val sentContent = buildJsonObject {
            put("status", "sent")
            put("target_platform", "ios")
            put("byte_size", 512)
        }

        compose.setContent {
            CompositionLocalProvider(
                LocalAmberTokens provides AmberLight,
                LocalAmberType provides defaultAmberTextStyles(),
            ) {
                MaterialTheme {
                    Box(modifier = Modifier.width(380.dp)) {
                        HumanToolDetailContent(
                            toolName = TOOL_RELAY_SEND_TO_DEVICE,
                            displayTitle = "发给 iPhone",
                            status = AgentToolStatus.SUCCEEDED,
                            arguments = relayArgs,
                            content = sentContent,
                            output = listOf(UIMessagePart.Text(sentContent.toString())),
                            developerMode = false,
                        )
                    }
                }
            }
        }

        compose.onNodeWithText("发给 iPhone").assertIsDisplayed()
        compose.onNodeWithText("iPhone").assertIsDisplayed()
        compose.onNodeWithText("1 小时内有效").assertIsDisplayed()
        compose.onNodeWithText("北京公积金查询结果", substring = true).assertIsDisplayed()
        compose.onNodeWithText("已成功发送到 iPhone").assertIsDisplayed()

        // Must never expose tool names, engineering prefixes, or JSON keys to ordinary users
        compose.onNodeWithText(TOOL_RELAY_SEND_TO_DEVICE, substring = true).assertDoesNotExist()
        compose.onNodeWithText("工具调用", substring = true).assertDoesNotExist()
        compose.onNodeWithText("调用工具", substring = true).assertDoesNotExist()
        compose.onNodeWithText("target_platform", substring = true).assertDoesNotExist()
        compose.onNodeWithText("ttl_seconds", substring = true).assertDoesNotExist()
        compose.onNodeWithText("display_title", substring = true).assertDoesNotExist()
        compose.onNodeWithText("查看调试信息", substring = true).assertDoesNotExist()
    }

    @Test
    fun humanToolDetailContentRevealsRawDebugOnlyWhenDeveloperModeIsEnabledAndExpanded() {
        val relayArgs = JsonInstant.parseToJsonElement(
            """{"target_platform":"ios","ttl_seconds":3600,"text":"测试内容"}""",
        )
        compose.setContent {
            CompositionLocalProvider(
                LocalAmberTokens provides AmberLight,
                LocalAmberType provides defaultAmberTextStyles(),
            ) {
                MaterialTheme {
                    Box(modifier = Modifier.width(380.dp)) {
                        HumanToolDetailContent(
                            toolName = TOOL_RELAY_SEND_TO_DEVICE,
                            displayTitle = "发给 iPhone",
                            status = AgentToolStatus.WAITING_FOR_PERMISSION,
                            arguments = relayArgs,
                            content = null,
                            output = emptyList(),
                            developerMode = true,
                        )
                    }
                }
            }
        }

        // Collapsed by default even in developer mode
        compose.onNodeWithText(TOOL_RELAY_SEND_TO_DEVICE, substring = true).assertDoesNotExist()
        compose.onNodeWithText("查看调试信息（开发者模式）").assertIsDisplayed().performClick()
        compose.waitForIdle()
        compose.onNodeWithText("工具标识：$TOOL_RELAY_SEND_TO_DEVICE").assertIsDisplayed()
    }
}
