package app.amber.feature.ui.components.message

import app.amber.ai.ui.ToolApprovalState
import app.amber.ai.ui.UIMessagePart
import app.amber.core.settings.AgentBubbleWidthMode
import app.amber.core.settings.DisplaySetting
import app.amber.core.utils.JsonInstant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatBubbleWidthTest {
    @Test
    fun capsToTheSameFractionTheOldBoxWithConstraintsUsed() {
        assertEquals(344, cappedBubbleWidth(parentWidth = 400, fraction = 0.86f))
        assertEquals(368, cappedBubbleWidth(parentWidth = 400, fraction = 0.92f))
    }

    @Test
    fun roundsToTheNearestPixelAndClampsToTheParent() {
        assertEquals(87, cappedBubbleWidth(parentWidth = 100, fraction = 0.866f))
        assertEquals(100, cappedBubbleWidth(parentWidth = 100, fraction = 1f))
        assertEquals(0, cappedBubbleWidth(parentWidth = 100, fraction = 0f))
    }

    @Test
    fun agentBubbleWidthModeDefaultsToStandardPersistsAndResolvesExpectedCap() {
        val defaultSetting = DisplaySetting()
        assertEquals(AgentBubbleWidthMode.STANDARD, defaultSetting.agentBubbleWidthMode)
        assertEquals(0.90f, resolveAssistantBubbleMaxWidthFraction(AgentBubbleWidthMode.STANDARD), 0.0001f)
        assertEquals(1.0f, resolveAssistantBubbleMaxWidthFraction(AgentBubbleWidthMode.FULL_WIDTH), 0.0001f)
        assertEquals(360, cappedBubbleWidth(parentWidth = 400, fraction = resolveAssistantBubbleMaxWidthFraction(AgentBubbleWidthMode.STANDARD)))
        assertEquals(400, cappedBubbleWidth(parentWidth = 400, fraction = resolveAssistantBubbleMaxWidthFraction(AgentBubbleWidthMode.FULL_WIDTH)))

        // Round-trip persistence and legacy JSON compatibility
        val fullWidth = defaultSetting.copy(agentBubbleWidthMode = AgentBubbleWidthMode.FULL_WIDTH)
        val encoded = JsonInstant.encodeToString(DisplaySetting.serializer(), fullWidth)
        assertTrue(encoded.contains("\"full_width\""))
        val decoded = JsonInstant.decodeFromString(DisplaySetting.serializer(), encoded)
        assertEquals(AgentBubbleWidthMode.FULL_WIDTH, decoded.agentBubbleWidthMode)

        val legacyDecoded = JsonInstant.decodeFromString(DisplaySetting.serializer(), "{}")
        assertEquals(AgentBubbleWidthMode.STANDARD, legacyDecoded.agentBubbleWidthMode)
    }

    @Test
    fun personalAgentSuppressesInlineFoldableToolsWhileKeepingInteractiveCards() {
        assertTrue(shouldSuppressInlineFoldableToolCards(isPersonalAgentStage = true))
        assertFalse(shouldSuppressInlineFoldableToolCards(isPersonalAgentStage = false))

        val foldableScreenRead = ThinkingStep.ToolStep(
            UIMessagePart.Tool(
                toolCallId = "t1",
                toolName = "screen_read_ui",
                input = "{}",
                output = listOf(UIMessagePart.Text("""{"status":"ok"}""")),
                approvalState = ToolApprovalState.Approved,
            ),
        )
        val pendingApproval = ThinkingStep.ToolStep(
            UIMessagePart.Tool(
                toolCallId = "t2",
                toolName = "screen_click",
                input = "{}",
                approvalState = ToolApprovalState.Pending,
            ),
        )
        val askUser = ThinkingStep.ToolStep(
            UIMessagePart.Tool(
                toolCallId = "t3",
                toolName = ToolNames.ASK_USER,
                input = """{"question":"确认继续吗？"}""",
                approvalState = ToolApprovalState.Auto,
            ),
        )
        val generateImage = ThinkingStep.ToolStep(
            UIMessagePart.Tool(
                toolCallId = "t4",
                toolName = "generate_image",
                input = """{"prompt":"amber sunset"}""",
                approvalState = ToolApprovalState.Approved,
            ),
        )

        val standalone = extractInlineStandaloneToolSteps(
            toolSteps = listOf(foldableScreenRead, pendingApproval, askUser, generateImage),
            themeTryOnCardTarget = null,
        )
        assertEquals(listOf("t2", "t3", "t4"), standalone.map { it.tool.toolCallId })
    }
}
