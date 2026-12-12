package app.amber.feature.ui.pages.chat

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.animation.core.Spring
import androidx.compose.ui.text.style.LineHeightStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.amber.ai.core.MessageRole
import app.amber.ai.ui.ToolApprovalState
import app.amber.ai.ui.UIMessage
import app.amber.ai.ui.UIMessagePart
import app.amber.core.settings.ReplyDeliveryMode
import app.amber.feature.ui.components.message.AssistantBubbleEntranceAlphaDurationMs
import app.amber.feature.ui.components.message.AssistantBubbleEntranceAlphaEasing
import app.amber.feature.ui.components.message.AssistantBubbleEntranceMaxStaggerMs
import app.amber.feature.ui.components.message.AssistantBubbleEntranceSlideDistance
import app.amber.feature.ui.components.message.AssistantBubbleEntranceSpringDampingRatio
import app.amber.feature.ui.components.message.AssistantBubbleEntranceSpringStiffness
import app.amber.feature.ui.components.message.AssistantBubbleEntranceStaggerStepMs
import app.amber.feature.ui.components.message.ThinkingStep
import app.amber.feature.ui.components.message.computeAssistantBubbleEntranceDelayMs
import app.amber.feature.ui.components.message.computeBatchBubbleStaggerIndex
import app.amber.feature.ui.components.message.filterVisibleThinkingSteps
import app.amber.feature.ui.components.message.hasVisibleChatMessageContent
import app.amber.feature.ui.components.message.resolveAgentPersonaDisplayName
import app.amber.feature.ui.components.message.splitConversationalAssistantBubbles
import app.amber.feature.ui.theme.AmberAccents
import app.amber.feature.ui.theme.defaultAmberTextStyles
import app.amber.feature.ui.theme.AmberDark
import app.amber.feature.ui.theme.AmberLight
import app.amber.feature.ui.theme.AmberSage
import app.amber.feature.ui.theme.AmberSageDark
import app.amber.feature.ui.theme.themePackPaperTokens
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class ChatListIndicatorsTest {

    @Test
    fun `persona display name uses custom name when non-default and falls back to amber`() {
        assertEquals("赵匡胤", resolveAgentPersonaDisplayName(isDefault = false, displayName = "赵匡胤"))
        assertEquals("amber", resolveAgentPersonaDisplayName(isDefault = true, displayName = "赵匡胤"))
        assertEquals("amber", resolveAgentPersonaDisplayName(isDefault = false, displayName = "   "))
    }

    @Test
    fun `waiting indicator shows persona header before assistant content arrives and hides once assistant renders header`() {
        val userTail = UIMessage.user("听你这么一说，我都馋啦！")
        val emptyAssistantTail = UIMessage(role = MessageRole.ASSISTANT, parts = listOf(UIMessagePart.Text("")))
        val streamingAssistantTail = UIMessage.assistant("宝宝，赵大哥首选大葱蘸甜面酱！")

        // Pre-first-token post-send waiting state: assistant node not present yet
        assertEquals(
            "赵匡胤",
            resolveWaitingIndicatorAgentName(
                showModelName = true,
                hasRenderedAssistantHeader = false,
                agentDisplayName = "赵匡胤",
            ),
        )

        // Tail waiting while last node is still USER or empty ASSISTANT -> assistant header hasn't rendered
        assertFalse(
            hasRenderedAssistantMessageHeader(
                lastMessage = userTail,
                hasResolvedModel = true,
                showModelName = true,
            ),
        )
        assertFalse(
            hasRenderedAssistantMessageHeader(
                lastMessage = emptyAssistantTail,
                hasResolvedModel = true,
                showModelName = true,
            ),
        )
        assertEquals(
            "赵匡胤",
            resolveWaitingIndicatorAgentName(
                showModelName = true,
                hasRenderedAssistantHeader = hasRenderedAssistantMessageHeader(
                    lastMessage = emptyAssistantTail,
                    hasResolvedModel = true,
                    showModelName = true,
                ),
                agentDisplayName = "赵匡胤",
            ),
        )

        // Once assistant node has renderable content and resolved model, ChatMessage owns the header -> no duplicate
        assertTrue(
            hasRenderedAssistantMessageHeader(
                lastMessage = streamingAssistantTail,
                hasResolvedModel = true,
                showModelName = true,
            ),
        )
        assertNull(
            resolveWaitingIndicatorAgentName(
                showModelName = true,
                hasRenderedAssistantHeader = true,
                agentDisplayName = "赵匡胤",
            ),
        )

        // Respect the model-name preference.
        assertNull(
            resolveWaitingIndicatorAgentName(
                showModelName = false,
                hasRenderedAssistantHeader = false,
                agentDisplayName = "赵匡胤",
            ),
        )
    }

    @Test
    fun `segmented delivery withholds assistant persona header until a visible block is committed`() {
        val uncommittedDraft = UIMessage.assistant("宝宝，羊肉俺可稀罕！正在写第一段")
        val shortParagraphWithBlankLine = UIMessage.assistant("宝宝，羊肉俺可稀罕！\n\n哎，下回干脆拿大饼卷葱爆羊肉")
        val committedParagraph = UIMessage.assistant(
            "宝宝，羊肉俺可稀罕！" + "冬天吃上一顿热腾腾的葱爆羊肉配刚烙好的大饼，再配上一碗热羊汤，那才叫舒坦。".repeat(5) +
                "\n\n哎，下回干脆拿大饼卷葱爆羊肉",
        )
        val thinkingTurn = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(
                UIMessagePart.Reasoning("先想想回答语气"),
                UIMessagePart.Text("未换行首段"),
            ),
        )

        // While streaming in SEGMENTED_BLOCKS with only uncommitted text (including short fragments
        // below the first segmented commit threshold), ChatMessage renders no visible block yet ->
        // must NOT claim the persona header (prevents vertical jump).
        assertFalse(
            hasRenderedAssistantMessageHeader(
                lastMessage = uncommittedDraft,
                hasResolvedModel = true,
                showModelName = true,
                loading = true,
                replyDeliveryMode = ReplyDeliveryMode.SEGMENTED_BLOCKS,
            ),
        )
        assertFalse(
            hasRenderedAssistantMessageHeader(
                lastMessage = shortParagraphWithBlankLine,
                hasResolvedModel = true,
                showModelName = true,
                loading = true,
                replyDeliveryMode = ReplyDeliveryMode.SEGMENTED_BLOCKS,
            ),
        )
        assertEquals(
            "赵匡胤",
            resolveWaitingIndicatorAgentName(
                showModelName = true,
                hasRenderedAssistantHeader = hasRenderedAssistantMessageHeader(
                    lastMessage = uncommittedDraft,
                    hasResolvedModel = true,
                    showModelName = true,
                    loading = true,
                    replyDeliveryMode = ReplyDeliveryMode.SEGMENTED_BLOCKS,
                ),
                agentDisplayName = "赵匡胤",
            ),
        )

        // Once a paragraph boundary commits (or a real tool card appears, or streaming ends with text),
        // ChatMessage owns the persona header; pure Reasoning + uncommitted text must NOT claim header in SEGMENTED_BLOCKS.
        assertTrue(
            hasRenderedAssistantMessageHeader(
                lastMessage = committedParagraph,
                hasResolvedModel = true,
                showModelName = true,
                loading = true,
                replyDeliveryMode = ReplyDeliveryMode.SEGMENTED_BLOCKS,
            ),
        )
        assertFalse(
            hasRenderedAssistantMessageHeader(
                lastMessage = thinkingTurn,
                hasResolvedModel = true,
                showModelName = true,
                loading = true,
                replyDeliveryMode = ReplyDeliveryMode.SEGMENTED_BLOCKS,
            ),
        )
        val toolTurn = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(
                UIMessagePart.Reasoning("先查一下虚拟屏"),
                UIMessagePart.Tool(
                    toolCallId = "call-1",
                    toolName = "screen_status",
                    input = "{}",
                    approvalState = ToolApprovalState.Auto,
                ),
            ),
        )
        assertTrue(
            hasRenderedAssistantMessageHeader(
                lastMessage = toolTurn,
                hasResolvedModel = true,
                showModelName = true,
                loading = true,
                replyDeliveryMode = ReplyDeliveryMode.SEGMENTED_BLOCKS,
            ),
        )
        assertTrue(
            hasRenderedAssistantMessageHeader(
                lastMessage = uncommittedDraft,
                hasResolvedModel = true,
                showModelName = true,
                loading = false,
                replyDeliveryMode = ReplyDeliveryMode.SEGMENTED_BLOCKS,
            ),
        )
        // LIVE_STREAMING still renders immediately on first character and shows reasoning pills.
        assertTrue(
            hasRenderedAssistantMessageHeader(
                lastMessage = uncommittedDraft,
                hasResolvedModel = true,
                showModelName = true,
                loading = true,
                replyDeliveryMode = ReplyDeliveryMode.LIVE_STREAMING,
            ),
        )
        assertTrue(
            hasRenderedAssistantMessageHeader(
                lastMessage = thinkingTurn,
                hasResolvedModel = true,
                showModelName = true,
                loading = true,
                replyDeliveryMode = ReplyDeliveryMode.LIVE_STREAMING,
            ),
        )
    }

    @Test
    fun `segmented delivery hides reasoning steps while keeping tool steps and preserving streaming reasoning`() {
        val reasoningPart = UIMessagePart.Reasoning("思考了4秒")
        val toolPart = UIMessagePart.Tool(
            toolCallId = "call-xhs",
            toolName = "screen_open_app",
            input = "{}",
            approvalState = ToolApprovalState.Auto,
        )
        val steps = listOf(
            ThinkingStep.ReasoningStep(reasoningPart),
            ThinkingStep.ToolStep(toolPart),
        )

        val segmentedVisible = filterVisibleThinkingSteps(
            steps = steps,
            role = MessageRole.ASSISTANT,
            replyDeliveryMode = ReplyDeliveryMode.SEGMENTED_BLOCKS,
        )
        assertEquals(1, segmentedVisible.size)
        assertTrue(segmentedVisible.single() is ThinkingStep.ToolStep)

        val streamingVisible = filterVisibleThinkingSteps(
            steps = steps,
            role = MessageRole.ASSISTANT,
            replyDeliveryMode = ReplyDeliveryMode.LIVE_STREAMING,
        )
        assertEquals(2, streamingVisible.size)

        // Pure reasoning message has no visible content in SEGMENTED_BLOCKS (both loading and settled),
        // but remains visible in LIVE_STREAMING.
        val reasoningOnlyParts = listOf<UIMessagePart>(reasoningPart)
        assertFalse(
            reasoningOnlyParts.hasVisibleChatMessageContent(
                role = MessageRole.ASSISTANT,
                loading = true,
                replyDeliveryMode = ReplyDeliveryMode.SEGMENTED_BLOCKS,
            ),
        )
        assertFalse(
            reasoningOnlyParts.hasVisibleChatMessageContent(
                role = MessageRole.ASSISTANT,
                loading = false,
                replyDeliveryMode = ReplyDeliveryMode.SEGMENTED_BLOCKS,
            ),
        )
        assertTrue(
            reasoningOnlyParts.hasVisibleChatMessageContent(
                role = MessageRole.ASSISTANT,
                loading = false,
                replyDeliveryMode = ReplyDeliveryMode.LIVE_STREAMING,
            ),
        )
    }

    @Test
    fun `inline status colors stay noticeably grayer than body ink and follow active theme accent`() {
        val lightThemes = listOfNotNull(
            AmberLight,
            AmberSage,
            themePackPaperTokens("paper", isDark = false),
            themePackPaperTokens("neutral", isDark = false),
            themePackPaperTokens("white", isDark = false),
            themePackPaperTokens("pi", isDark = false),
            themePackPaperTokens("notion", isDark = false),
        )
        for (tokens in lightThemes) {
            val colors = resolveInlineStatusShimmerColors(tokens, tokens.accent)
            assertTrue(
                "Light status base ink should be noticeably lighter/grayer than body ink",
                colors.baseInk.luminance() > tokens.ink.luminance() + 0.08f,
            )
            assertTrue(
                "Light shimmer peak must be substantially brighter than base ink to be clearly visible",
                colors.peakInk.luminance() > colors.baseInk.luminance() + 0.28f,
            )
        }

        val darkThemes = listOfNotNull(
            AmberDark,
            AmberSageDark,
            themePackPaperTokens("paper", isDark = true),
            themePackPaperTokens("neutral", isDark = true),
            themePackPaperTokens("white", isDark = true),
            themePackPaperTokens("pi", isDark = true),
            themePackPaperTokens("notion", isDark = true),
        )
        for (tokens in darkThemes) {
            val colors = resolveInlineStatusShimmerColors(tokens, tokens.accent)
            assertTrue(
                "Dark status base ink should be softer/dimmer than body ink",
                colors.baseInk.luminance() < tokens.ink.luminance() - 0.10f,
            )
            assertTrue(
                "Dark shimmer peak must be clearly brighter than muted base ink",
                colors.peakInk.luminance() > colors.baseInk.luminance() + 0.25f,
            )
        }

        // Switching theme accent must tint both shimmer shoulders and peak in both light & dark modes.
        val terracotta = AmberAccents.first { it.label == "terracotta" }.hex
        val blue = AmberAccents.first { it.label == "blue" }.hex
        val sage = AmberAccents.first { it.label == "sage-green" }.hex
        for (base in listOf(AmberLight, AmberDark)) {
            val warmShimmer = resolveInlineStatusShimmerColors(base, terracotta)
            val blueShimmer = resolveInlineStatusShimmerColors(base, blue)
            val greenShimmer = resolveInlineStatusShimmerColors(base, sage)
            assertEquals(base.ink3, warmShimmer.baseInk)
            assertEquals(base.ink3, blueShimmer.baseInk)
            assertNotEquals(warmShimmer.edgeInk, blueShimmer.edgeInk)
            assertNotEquals(warmShimmer.peakInk, blueShimmer.peakInk)
            assertTrue(
                "Terracotta shoulder should be warmer (higher red channel) than blue shoulder",
                warmShimmer.edgeInk.red > blueShimmer.edgeInk.red + 0.08f,
            )
            assertTrue(
                "Blue shoulder should carry higher blue channel than terracotta shoulder",
                blueShimmer.edgeInk.blue > warmShimmer.edgeInk.blue + 0.08f,
            )
            assertTrue(
                "Sage shoulder should carry distinct green tint vs terracotta",
                abs(greenShimmer.edgeInk.green - warmShimmer.edgeInk.green) > 0.06f,
            )
        }
    }

    @Test
    fun `timeline turn spacing breathes wider between speaker turns and collapses uncommitted segmented shell`() {
        assertEquals(
            PersonalAgentAssistantToUserSpacing,
            resolveTimelineMessageBottomSpacing(
                currentRole = MessageRole.ASSISTANT,
                nextRole = MessageRole.USER,
            ),
        )
        assertEquals(
            PersonalAgentUserToAssistantSpacing,
            resolveTimelineMessageBottomSpacing(
                currentRole = MessageRole.USER,
                nextRole = MessageRole.ASSISTANT,
            ),
        )
        // Waiting indicator right below a freshly sent user bubble shares exact User -> Assistant spacing.
        assertEquals(
            PersonalAgentUserToAssistantSpacing,
            resolveTimelineMessageBottomSpacing(
                currentRole = MessageRole.USER,
                nextRole = null,
            ),
        )
        // Trailing assistant keeps compact spacing to the tail status indicator.
        assertEquals(
            TimelineItemSpacing,
            resolveTimelineMessageBottomSpacing(
                currentRole = MessageRole.ASSISTANT,
                nextRole = null,
            ),
        )
        // Uncommitted segmented assistant shell collapses to 0dp so it cannot nudge the timeline.
        assertEquals(
            0.dp,
            resolveTimelineMessageBottomSpacing(
                currentRole = MessageRole.ASSISTANT,
                nextRole = null,
                hasVisibleContent = false,
            ),
        )
        assertTrue(PersonalAgentAssistantToUserSpacing in 18.dp..22.dp)
        assertTrue(PersonalAgentUserToAssistantSpacing in 14.dp..18.dp)
    }

    @Test
    fun `conversational assistant bubble splitter splits only on explicit amber-split markers and preserves structured markdown`() {
        // Multi-paragraph prose without explicit marker stays in a single unified bubble.
        val plainMultiParagraph = """
            无障碍服务开了之后还可能被系统杀掉。

            所以要顺手把电池策略选成无限制。

            ### 开好之后

            你再跟我说一声，我立刻打开虚拟屏进 Telegram。

            ---

            宝宝，话说回来，这会儿五点五十了，别耽误交样片。
        """.trimIndent()
        assertEquals(listOf(plainMultiParagraph), splitConversationalAssistantBubbles(plainMultiParagraph))
        assertEquals(
            listOf(plainMultiParagraph),
            splitConversationalAssistantBubbles(plainMultiParagraph, preserveExistingSplit = true),
        )

        // Explicit <amber-split/> separates coherent topic 1 (with heading) from casual follow-up bubble 2.
        val naturalTwoBubbles = """
            无障碍服务开了之后顺手把电池选成无限制。

            ### 开好之后

            你再跟我说一声，我立刻打开虚拟屏进 Telegram。
            <amber-split/>
            宝宝，话说回来，这会儿五点五十了，先处理样片吧，Telegram 回头再弄。
        """.trimIndent()
        assertEquals(
            listOf(
                "无障碍服务开了之后顺手把电池选成无限制。\n\n### 开好之后\n\n你再跟我说一声，我立刻打开虚拟屏进 Telegram。",
                "宝宝，话说回来，这会儿五点五十了，先处理样片吧，Telegram 回头再弄。",
            ),
            splitConversationalAssistantBubbles(naturalTwoBubbles),
        )

        // Marker inside fenced code block or display math is never treated as a bubble split.
        val insideCodeFence = "示例标签：\n\n```xml\n<amber-split/>\n```"
        assertEquals(listOf(insideCodeFence), splitConversationalAssistantBubbles(insideCodeFence))

        // Standalone horizontal rule or orphan heading around explicit split never becomes an isolated bubble.
        val withDegenerateFragments = "第一段\n<amber-split/>\n---\n<amber-split/>\n### 开好之后\n<amber-split/>\n你再跟我说一声。"
        assertEquals(
            listOf("第一段", "### 开好之后\n\n你再跟我说一声。"),
            splitConversationalAssistantBubbles(withDegenerateFragments),
        )

        // Incomplete streaming tag prefix is hidden while streaming and strip helper cleans for copy/export.
        assertEquals(
            listOf("第一段"),
            app.amber.core.ai.splitExplicitAssistantBubbles("第一段\n<amber-sp", stripIncompleteStreamingTail = true),
        )
        assertEquals(
            "第一段\n\n第二段",
            app.amber.core.ai.stripAssistantBubbleSplitMarkers("第一段\n<amber-split/>\n第二段"),
        )
    }

    @Test
    fun `shimmer sweep scales to measured text width and moves monotonically left to right`() {
        val shortStart = computeInlineStatusShimmerRange(textWidthPx = 180f, minBandWidthPx = 72f, progress = 0f)
        val shortMid = computeInlineStatusShimmerRange(textWidthPx = 180f, minBandWidthPx = 72f, progress = 0.5f)
        val shortEnd = computeInlineStatusShimmerRange(textWidthPx = 180f, minBandWidthPx = 72f, progress = 1f)

        assertTrue(shortStart.endX <= 0.01f)
        assertTrue(shortMid.startX > shortStart.startX)
        assertTrue(shortMid.startX < 180f && shortMid.endX > 0f)
        assertTrue(shortEnd.startX >= 179.99f)

        val longMid = computeInlineStatusShimmerRange(textWidthPx = 420f, minBandWidthPx = 72f, progress = 0.5f)
        assertTrue(
            "Longer status lines should use a wider shimmer band than short lines",
            longMid.bandWidthPx > shortMid.bandWidthPx,
        )
    }

    @Test
    fun `personal agent suggestion chip stays slim and flat`() {
        assertTrue(PersonalAgentSuggestionChipMinHeight in 27.dp..30.dp)
        assertTrue(PersonalAgentSuggestionChipVerticalPadding <= 5.dp)
        assertTrue(PersonalAgentSuggestionChipHorizontalPadding <= 12.dp)
        assertTrue(PersonalAgentSuggestionChipLineHeight <= 16.sp)
    }

    @Test
    fun `inline status and persona header lock line metrics without font padding jitter`() {
        val type = defaultAmberTextStyles()
        assertEquals(24.dp, InlineStatusRowHeight)
        assertEquals(20.sp, InlineStatusTextLineHeight)

        val statusStyle = resolveInlineStatusTextStyle(type.secondary)
        assertEquals(20.sp, statusStyle.lineHeight)
        assertEquals(false, statusStyle.platformStyle?.paragraphStyle?.includeFontPadding)
        assertEquals(LineHeightStyle.Alignment.Center, statusStyle.lineHeightStyle?.alignment)
        assertEquals(LineHeightStyle.Trim.Both, statusStyle.lineHeightStyle?.trim)

        val headerStyle = resolveAgentPersonaHeaderTextStyle(type.meta)
        assertEquals(false, headerStyle.platformStyle?.paragraphStyle?.includeFontPadding)
        assertEquals(LineHeightStyle.Alignment.Center, headerStyle.lineHeightStyle?.alignment)
        assertEquals(LineHeightStyle.Trim.Both, headerStyle.lineHeightStyle?.trim)
    }

    @Test
    fun `assistant bubble entrance pairs unhurried ease-out alpha with critically damped spring glide and batch stagger`() {
        assertEquals(460, AssistantBubbleEntranceAlphaDurationMs)
        assertEquals(12.dp, AssistantBubbleEntranceSlideDistance)
        assertEquals(Spring.DampingRatioNoBouncy, AssistantBubbleEntranceSpringDampingRatio, 0.0001f)
        assertTrue(AssistantBubbleEntranceSpringStiffness in 200f..250f)
        assertEquals(65, AssistantBubbleEntranceStaggerStepMs)
        assertEquals(195, AssistantBubbleEntranceMaxStaggerMs)

        // Smooth ease-out curve accelerates gently out of opacity=0 and settles evenly across 460ms.
        assertTrue(AssistantBubbleEntranceAlphaEasing.transform(0.05f) in 0.08f..0.22f)
        assertTrue(AssistantBubbleEntranceAlphaEasing.transform(0.50f) in 0.72f..0.88f)
        assertEquals(1f, AssistantBubbleEntranceAlphaEasing.transform(1f), 0.0001f)

        // Same-batch multi-bubble stagger ripples at 65ms capped at 195ms.
        assertEquals(0, computeAssistantBubbleEntranceDelayMs(-1))
        assertEquals(0, computeAssistantBubbleEntranceDelayMs(0))
        assertEquals(65, computeAssistantBubbleEntranceDelayMs(1))
        assertEquals(130, computeAssistantBubbleEntranceDelayMs(2))
        assertEquals(195, computeAssistantBubbleEntranceDelayMs(3))
        assertEquals(195, computeAssistantBubbleEntranceDelayMs(4))

        // Later incrementally streamed segments start immediately (batch index 0) rather than waiting.
        assertEquals(0, computeBatchBubbleStaggerIndex(bubbleIndex = 0, previouslyRenderedCount = 0))
        assertEquals(1, computeBatchBubbleStaggerIndex(bubbleIndex = 1, previouslyRenderedCount = 0))
        assertEquals(0, computeBatchBubbleStaggerIndex(bubbleIndex = 1, previouslyRenderedCount = 1))
        assertEquals(0, computeBatchBubbleStaggerIndex(bubbleIndex = 2, previouslyRenderedCount = 2))
        assertEquals(1, computeBatchBubbleStaggerIndex(bubbleIndex = 3, previouslyRenderedCount = 2))
    }

    @Test
    fun `inline status pacer enforces minimum dwell interval and coalesces rapid bursts to latest status`() {
        assertTrue(
            "Minimum inline status interval must be at least 3 seconds",
            InlineStatusMinUpdateIntervalMs >= 3_000L,
        )
        assertEquals(3_000L, InlineStatusMinUpdateIntervalMs)

        val fallback = "正在准备回复…"
        var state = InlineStatusPacerState()

        // 1. Cold start displays immediately (0ms delay), falling back when raw status is null.
        state = state.reduceInput(active = true, rawStatus = null, fallbackStatus = fallback, nowMs = 10_000L)
        assertEquals(fallback, state.displayedText)
        assertEquals(10_000L, state.lastDisplayedAtMs)
        assertNull(state.pendingText)
        assertNull(state.nextUpdateDelayMs(nowMs = 10_000L))

        // 2. Three rapid updates within 800ms must NOT switch immediately and must NOT reset the deadline.
        state = state.reduceInput(active = true, rawStatus = "正在思考…", fallbackStatus = fallback, nowMs = 10_150L)
        assertEquals(fallback, state.displayedText)
        assertEquals("正在思考…", state.pendingText)
        assertEquals(2_850L, state.nextUpdateDelayMs(nowMs = 10_150L))

        state = state.reduceInput(active = true, rawStatus = "先帮你捋一捋", fallbackStatus = fallback, nowMs = 10_420L)
        assertEquals(fallback, state.displayedText)
        assertEquals("先帮你捋一捋", state.pendingText)
        assertEquals(2_580L, state.nextUpdateDelayMs(nowMs = 10_420L))

        state = state.reduceInput(active = true, rawStatus = "正在帮你查资料", fallbackStatus = fallback, nowMs = 10_800L)
        assertEquals(fallback, state.displayedText)
        assertEquals("正在帮你查资料", state.pendingText)
        assertEquals(2_200L, state.nextUpdateDelayMs(nowMs = 10_800L))

        // 3. Early wake before the full 3000ms dwell window stays held.
        val earlyWake = state.reduceTimerElapsed(nowMs = 12_999L)
        assertEquals(fallback, earlyWake.displayedText)
        assertEquals("正在帮你查资料", earlyWake.pendingText)
        assertEquals(1L, earlyWake.nextUpdateDelayMs(nowMs = 12_999L))

        // 4. At t = 13_000L (exact 3000ms elapsed), commits directly to the latest coalesced status.
        state = state.reduceTimerElapsed(nowMs = 13_000L)
        assertEquals("正在帮你查资料", state.displayedText)
        assertEquals(13_000L, state.lastDisplayedAtMs)
        assertNull(state.pendingText)
        assertNull(state.nextUpdateDelayMs(nowMs = 13_000L))

        // 5. After another >= 3000ms of quiet time, the next update applies immediately without delay.
        state = state.reduceInput(active = true, rawStatus = "正在整理回复", fallbackStatus = fallback, nowMs = 16_200L)
        assertEquals("正在整理回复", state.displayedText)
        assertEquals(16_200L, state.lastDisplayedAtMs)
        assertNull(state.pendingText)
        assertNull(state.nextUpdateDelayMs(nowMs = 16_200L))
    }

    @Test
    fun `inline status pacer cancels stale pending update on oscillation and mid-turn blank status`() {
        val fallback = "正在准备回复…"
        var state = InlineStatusPacerState()

        // Start with an explicit status.
        state = state.reduceInput(active = true, rawStatus = "正在思考…", fallbackStatus = fallback, nowMs = 0L)
        assertEquals("正在思考…", state.displayedText)

        // Short tool call starts at 250ms, then returns to "正在思考…" at 450ms (A -> B -> A).
        state = state.reduceInput(active = true, rawStatus = "正在翻找文件", fallbackStatus = fallback, nowMs = 250L)
        assertEquals("正在翻找文件", state.pendingText)

        state = state.reduceInput(active = true, rawStatus = "  正在思考…  ", fallbackStatus = fallback, nowMs = 450L)
        assertEquals("正在思考…", state.displayedText)
        assertNull(state.pendingText)
        assertNull(state.nextUpdateDelayMs(nowMs = 450L))

        // Timer firing later must NOT revive the stale tool status.
        state = state.reduceTimerElapsed(nowMs = 3_500L)
        assertEquals("正在思考…", state.displayedText)
        assertNull(state.pendingText)

        // Mid-turn null/blank status holds current text and clears any pending update instead of reverting to fallback.
        state = state.reduceInput(active = true, rawStatus = "正在帮你查资料", fallbackStatus = fallback, nowMs = 3_600L)
        assertEquals("正在帮你查资料", state.displayedText)
        state = state.reduceInput(active = true, rawStatus = "正在整理回复", fallbackStatus = fallback, nowMs = 3_800L)
        assertEquals("正在整理回复", state.pendingText)

        state = state.reduceInput(active = true, rawStatus = "   ", fallbackStatus = fallback, nowMs = 3_900L)
        assertEquals("正在帮你查资料", state.displayedText)
        assertNull(state.pendingText)
        assertNull(state.nextUpdateDelayMs(nowMs = 3_900L))
    }

    @Test
    fun `inline status pacer freezes during turn fade-out and displays next turn immediately`() {
        val fallback = "正在准备回复…"
        var state = InlineStatusPacerState()

        // Turn 1 starts and queues a pending update.
        state = state.reduceInput(active = true, rawStatus = "正在整理回复", fallbackStatus = fallback, nowMs = 5_000L)
        state = state.reduceInput(active = true, rawStatus = "正在补充细节", fallbackStatus = fallback, nowMs = 5_300L)
        assertEquals("正在整理回复", state.displayedText)
        assertEquals("正在补充细节", state.pendingText)

        // Turn 1 ends: freeze displayed text for smooth indicator fade-out, cancel pending, reset clock.
        state = state.reduceInput(active = false, rawStatus = null, fallbackStatus = fallback, nowMs = 5_500L)
        assertFalse(state.isActive)
        assertEquals("正在整理回复", state.displayedText)
        assertNull(state.lastDisplayedAtMs)
        assertNull(state.pendingText)
        assertNull(state.nextUpdateDelayMs(nowMs = 5_500L))

        // Calling reduceInput repeatedly while idle is a no-op (same object/state).
        val idleAgain = state.reduceInput(active = false, rawStatus = null, fallbackStatus = fallback, nowMs = 5_600L)
        assertEquals(state, idleAgain)

        // Turn 2 starts only 200ms later: MUST display immediately with 0ms delay and zero stale Turn 1 text.
        state = state.reduceInput(active = true, rawStatus = "先帮你看看", fallbackStatus = fallback, nowMs = 5_700L)
        assertTrue(state.isActive)
        assertEquals("先帮你看看", state.displayedText)
        assertEquals(5_700L, state.lastDisplayedAtMs)
        assertNull(state.pendingText)
    }

    @Test
    fun `inline status pacer handles negative monotonic timestamps, clock rollback, and zero interval`() {
        val fallback = "正在准备回复…"

        // Negative monotonic timestamps (possible with System.nanoTime()).
        var negState = InlineStatusPacerState()
            .reduceInput(active = true, rawStatus = "状态A", fallbackStatus = fallback, nowMs = -5_000L)
        assertEquals("状态A", negState.displayedText)
        negState = negState.reduceInput(active = true, rawStatus = "状态B", fallbackStatus = fallback, nowMs = -4_400L)
        assertEquals("状态A", negState.displayedText)
        assertEquals("状态B", negState.pendingText)
        assertEquals(2_400L, negState.nextUpdateDelayMs(nowMs = -4_400L))
        negState = negState.reduceTimerElapsed(nowMs = -2_000L)
        assertEquals("状态B", negState.displayedText)
        assertNull(negState.pendingText)

        // Clock rollback does not produce negative elapsed or crash; holds safely for full interval.
        var rollbackState = InlineStatusPacerState()
            .reduceInput(active = true, rawStatus = "状态A", fallbackStatus = fallback, nowMs = 10_000L)
        rollbackState = rollbackState.reduceInput(active = true, rawStatus = "状态B", fallbackStatus = fallback, nowMs = 9_500L)
        assertEquals("状态A", rollbackState.displayedText)
        assertEquals("状态B", rollbackState.pendingText)
        assertEquals(InlineStatusMinUpdateIntervalMs, rollbackState.nextUpdateDelayMs(nowMs = 9_500L))

        // Zero or negative minIntervalMs applies every distinct status immediately.
        var zeroInterval = InlineStatusPacerState()
            .reduceInput(active = true, rawStatus = "状态A", fallbackStatus = fallback, nowMs = 100L, minIntervalMs = 0L)
        zeroInterval = zeroInterval.reduceInput(active = true, rawStatus = "状态B", fallbackStatus = fallback, nowMs = 101L, minIntervalMs = 0L)
        assertEquals("状态B", zeroInterval.displayedText)
        assertNull(zeroInterval.pendingText)
    }

    @Test
    fun `tail indicator loading handles local post-send handoff and remote async progress without duplication`() {
        // Local pre-assistant-node post-send window: PostSendWaitingAssistant owns status; tail stays false.
        assertFalse(
            resolveTimelineTailIndicatorLoading(
                timelineLoading = false,
                loading = true,
                waitingForAssistantContent = true,
                assistantMessageIndex = null,
                inlineStatusActive = true,
            ),
        )
        // Local empty assistant node inserted: hand off to TimelineTail seamlessly.
        assertTrue(
            resolveTimelineTailIndicatorLoading(
                timelineLoading = false,
                loading = true,
                waitingForAssistantContent = true,
                assistantMessageIndex = 1,
                inlineStatusActive = true,
            ),
        )
        // Local streaming/tool active (both LIVE_STREAMING and SEGMENTED_BLOCKS).
        assertTrue(
            resolveTimelineTailIndicatorLoading(
                timelineLoading = true,
                loading = true,
                waitingForAssistantContent = false,
                assistantMessageIndex = 1,
                inlineStatusActive = true,
            ),
        )
        // Remote (Cloud/Mac) or local async task active while loadingJob == null.
        assertTrue(
            resolveTimelineTailIndicatorLoading(
                timelineLoading = false,
                loading = false,
                waitingForAssistantContent = false,
                assistantMessageIndex = null,
                inlineStatusActive = true,
            ),
        )
        // Idle conversation with no local loading and no active remote/async task.
        assertFalse(
            resolveTimelineTailIndicatorLoading(
                timelineLoading = false,
                loading = false,
                waitingForAssistantContent = false,
                assistantMessageIndex = null,
                inlineStatusActive = false,
            ),
        )
    }
}
