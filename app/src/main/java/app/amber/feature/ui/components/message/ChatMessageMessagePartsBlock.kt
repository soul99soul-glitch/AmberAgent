package app.amber.feature.ui.components.message

import android.content.Intent
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.Easing
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ProvideTextStyle
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.isSpecified
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.util.fastAll
import androidx.compose.ui.util.fastForEachIndexed
import androidx.core.content.FileProvider
import androidx.core.net.toFile
import androidx.core.net.toUri
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.flow.debounce
import app.amber.ai.core.MessageRole
import app.amber.ai.provider.Model
import app.amber.ai.ui.UIMessagePart
import app.amber.ai.ui.streamToolIndex
import app.amber.ai.util.formatMediaDurationLabel
import app.amber.ai.util.localFileFromUrl
import app.amber.ai.util.mediaDisplayName
import app.amber.ai.util.mediaDurationSeconds
import com.composables.icons.lucide.Lucide
import com.composables.icons.lucide.FileText
import com.composables.icons.lucide.Music
import app.amber.agent.R
import app.amber.agent.Screen
import app.amber.core.model.AssistantRegex
import app.amber.core.service.ConversationPresentationRevealTracker
import app.amber.core.settings.ReplyDeliveryMode
import app.amber.core.ai.generative.GenerativeWidgetCopy
import app.amber.core.ai.generative.GenerativeWidgetParser
import app.amber.feature.ui.components.media.ChatVideoCard
import app.amber.feature.ui.components.media.ChatAudioPlaybackDialog
import app.amber.feature.ui.components.richtext.GlobalSegmentedBlockEntranceRegistry
import app.amber.feature.ui.components.richtext.LocalConversationPresentationReveal
import app.amber.feature.ui.components.richtext.MarkdownBlock
import app.amber.feature.ui.components.richtext.SegmentedBlockEntranceScope
import app.amber.feature.ui.components.richtext.StreamingSingleTextMarkdown
import app.amber.feature.ui.components.richtext.MarkPresented
import app.amber.feature.ui.components.richtext.rememberStreamingPresentationLifetime
import app.amber.feature.ui.components.richtext.ZoomableAsyncImage
import app.amber.feature.ui.components.ui.ChainOfThought
import app.amber.feature.ui.utils.AmberTraceSection
import app.amber.feature.ui.modifier.shimmer
import app.amber.feature.ui.context.LocalNavController
import app.amber.feature.ui.context.LocalSettings
import app.amber.feature.ui.theme.LocalAmberTokens
import app.amber.feature.ui.pages.miniapp.components.MiniAppChatCard
import java.util.concurrent.atomic.AtomicReference
import kotlin.time.Duration.Companion.milliseconds

/**
 * On Personal Agent stage, foldable tool execution steps are unified into the composer-top
 * Operation Preview (or merged into the single-line living status when preview is hidden) instead
 * of scattering multiple `CompactToolRunCard`s across interspersed assistant text turns.
 * Strong interactive steps (pending approvals, `ask_user`, `generate_image`) always stay visible
 * directly inside the conversation timeline.
 */
internal fun shouldSuppressInlineFoldableToolCards(isPersonalAgentStage: Boolean): Boolean =
    isPersonalAgentStage

internal fun extractInlineStandaloneToolSteps(
    toolSteps: List<ThinkingStep.ToolStep>,
    themeTryOnCardTarget: ThemeTryOnCardTarget?,
): List<ThinkingStep.ToolStep> =
    toolSteps.filter { it.tool.requiresStandaloneInteractiveCard(themeTryOnCardTarget) }

/**
 * Filters `ThinkingStep` entries for rendering: segmented block delivery hides inline
 * reasoning pills (`思考了X秒`) while preserving tool, subagent, and council cards.
 */
internal fun filterVisibleThinkingSteps(
    steps: List<ThinkingStep>,
    role: MessageRole,
    replyDeliveryMode: ReplyDeliveryMode,
): List<ThinkingStep> = if (role == MessageRole.ASSISTANT && replyDeliveryMode == ReplyDeliveryMode.SEGMENTED_BLOCKS) {
    steps.filterNot { it is ThinkingStep.ReasoningStep }
} else {
    steps
}

@OptIn(FlowPreview::class)
@Composable
internal fun MessagePartsBlock(
    regexes: List<AssistantRegex>,
    role: MessageRole,
    model: Model?,
    parts: List<UIMessagePart>,
    loading: Boolean,
    onToolApproval: ((toolCallId: String, approved: Boolean, reason: String) -> Unit)? = null,
    onToolAnswer: ((toolCallId: String, answer: String) -> Unit)? = null,
    onOpenWorkspaceFile: ((String) -> Unit)? = null,
    onUserMessageClick: (() -> Unit)? = null,
    /** V3: 长按 user 消息胶囊触发 menu sheet（复制/重试/编辑/分享/收藏/删除）. */
    onUserMessageLongClick: (() -> Unit)? = null,
    onGenerativeWidgetAction: (String) -> Unit = {},
    onMiniAppModify: (String) -> Boolean = { false },
    themeTryOnCardTarget: ThemeTryOnCardTarget? = null,
    onStreamingVisibleFrame: (() -> Unit)? = null,
    onStreamingVisualActiveChange: ((Boolean) -> Unit)? = null,
    deferStreamingParse: Boolean = false,
    messageId: String? = null,
    processScreenshotPolicy: MessageProcessScreenshotPolicy? = null,
    precomputedGroupedParts: List<MessagePartBlock>? = null,
) {
    val appearedDuringLiveTurn = remember(messageId) {
        val consumedLiveArrival = messageId != null &&
            app.amber.core.utils.ChatSendTransitionTracker.consumeLiveAssistantArrival(messageId)
        loading || consumedLiveArrival
    }
    val context = LocalContext.current
    val navController = LocalNavController.current
    val generativeWidgetCopy = remember(context) { GenerativeWidgetCopy.from(context) }

    // 消息输出HapticFeedback
    val settings = LocalSettings.current
    val partsState by rememberUpdatedState(parts)
    val handleClickCitation = rememberClickCitationHandler(parts)
    val hapticEnabled = settings.displaySetting.enableMessageGenerationHapticEffect
    if (loading && hapticEnabled) {
        val hapticFeedback = LocalHapticFeedback.current
        LaunchedEffect(hapticEnabled) {
            snapshotFlow { partsState }
                .debounce(50.milliseconds)
                .collect { nextParts ->
                    if (nextParts.isNotEmpty()) {
                        hapticFeedback.performHapticFeedback(HapticFeedbackType.KeyboardTap)
                    }
                }
        }
    }

    // Render parts in original order (group thinking/tool as chain-of-thought)
    val groupedParts = precomputedGroupedParts ?: remember(parts, processScreenshotPolicy) {
        parts.groupMessageParts(processScreenshotPolicy)
    }
    val contentBlockKeys = remember(groupedParts) { groupedParts.stableContentBlockKeys() }
    val hasThinkingBlock = remember(groupedParts) {
        groupedParts.any { it is MessagePartBlock.ThinkingBlock }
    }
    val hasVisibleWidgetContent = remember(hasThinkingBlock, parts, generativeWidgetCopy) {
        hasThinkingBlock && parts.any { part ->
            part is UIMessagePart.Text &&
                GenerativeWidgetParser.hasRenderableWidget(part.text, copy = generativeWidgetCopy)
        }
    }
    // A Text block is "the streaming tail" (still being appended to) if and ONLY
    // if it sits at the very end of the grouped block sequence. The first
    // attempt at this fix (indexOfLast { ContentBlock && Text }) was wrong:
    // it kept declaring intermediate Text blocks as the tail when there was
    // only one Text in the message, even if a Tool/Thinking block followed it
    // — e.g. `[Reasoning, Text, Tool(subagent_task)]` would mark idx=1 (Text)
    // as the only-and-therefore-last Text, but it's already sealed off by the
    // trailing Tool. Result: 1.8.6 still showed permanent grey-tail mid-message.
    //
    // Correct rule: blockIdx == groupedParts.lastIndex is the canonical "this
    // is the trailing block right now" test. If it happens to be a Text block,
    // it's streaming; if it's a Tool/Thinking block, the Text branch never
    // reads isStreamingText anyway (the `when (block)` doesn't enter Text).
    val lastBlockIdx = groupedParts.lastIndex
    val replyDeliveryMode = settings.displaySetting.replyDeliveryMode
    groupedParts.fastForEachIndexed { blockIdx, block ->
        when (block) {
            is MessagePartBlock.ThinkingBlock -> {
                val visibleSteps = filterVisibleThinkingSteps(
                    steps = block.steps,
                    role = role,
                    replyDeliveryMode = replyDeliveryMode,
                )
                if (visibleSteps.isNotEmpty()) {
                    val isReasoningOnlyBlock = visibleSteps.fastAll { it is ThinkingStep.ReasoningStep }
                    val isPersonalAgentStage =
                        app.amber.feature.ui.pages.chat.LocalPersonalAgentStage.current != null
                    val useCompactToolCard = shouldUseCompactToolRunCard(
                        steps = visibleSteps,
                        isPersonalAgentStage = isPersonalAgentStage,
                    )
                    val themeTryOnTool = themeTryOnCardTarget?.let { target ->
                        visibleSteps.asSequence().flatMap { step ->
                            when (step) {
                                is ThinkingStep.ToolStep -> sequenceOf(step.tool)
                                is ThinkingStep.SubAgentTaskStep -> step.tools.asSequence()
                                is ThinkingStep.CouncilTaskStep -> step.tools.asSequence()
                                is ThinkingStep.ReasoningStep -> emptySequence()
                            }
                        }.firstOrNull { it.matchesThemeTryOnCardTarget(target) }
                    }
                    // 2026-05-14: removed outer `Modifier.animateContentSizeIf(loading)` — the
                    // ChainOfThought card was the most visible jank source. Its inner
                    // `animateContentChanges = loading` still drives the step-list spring
                    // (less aggressive, single layer), so the user-visible "新思维步骤滑入"
                    // motion is preserved. Removing the outer Card-level spring is the
                    // free win — it stacked on top of the inner one with no added value.
                    AmberTraceSection("Amber chain of thought") {
                    if (shouldSuppressInlineFoldableToolCards(isPersonalAgentStage)) {
                        val nonToolSteps = visibleSteps.filterNot { it is ThinkingStep.ToolStep }
                        val standaloneToolSteps = extractInlineStandaloneToolSteps(
                            toolSteps = visibleSteps.filterIsInstance<ThinkingStep.ToolStep>(),
                            themeTryOnCardTarget = themeTryOnCardTarget,
                        )
                        val inlineSteps = nonToolSteps + standaloneToolSteps
                        if (inlineSteps.isNotEmpty()) {
                            val inlineReasoningOnly = inlineSteps.fastAll { it is ThinkingStep.ReasoningStep }
                            ChainOfThought(
                                steps = inlineSteps,
                                collapsedVisibleCount = Int.MAX_VALUE,
                                collapsedAdaptiveWidth = inlineReasoningOnly,
                                animateContentChanges = loading,
                                drawTimeline = false,
                            ) { step ->
                                when (step) {
                                    is ThinkingStep.ReasoningStep -> {
                                        AmberTraceSection("Amber reasoning step") {
                                        key(step.reasoning.createdAt) {
                                            ChatMessageReasoningStep(
                                                reasoning = step.reasoning,
                                                model = model,
                                                regexes = regexes,
                                                loading = loading,
                                                framed = true,
                                                collapsedAdaptiveWidth = inlineReasoningOnly,
                                            )
                                        }
                                        }
                                    }

                                    is ThinkingStep.ToolStep -> {
                                        AmberTraceSection("Amber tool step ${step.tool.toolName}") {
                                        key(step.tool.stableStepKey()) {
                                            ChatMessageToolStep(
                                                tool = step.tool,
                                                loading = loading && !step.tool.isExecuted,
                                                onToolApproval = onToolApproval,
                                                onToolAnswer = onToolAnswer,
                                                onOpenWorkspaceFile = onOpenWorkspaceFile,
                                                themeTryOnCardTarget = themeTryOnCardTarget,
                                            )
                                        }
                                        }
                                    }

                                    is ThinkingStep.SubAgentTaskStep -> {
                                        key(step.runId) {
                                            SubAgentTaskStepView(
                                                step = step,
                                                loading = loading,
                                            )
                                        }
                                    }

                                    is ThinkingStep.CouncilTaskStep -> {
                                        key(step.runId) {
                                            CouncilTaskStepView(
                                                step = step,
                                                loading = loading,
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    } else if (useCompactToolCard) {
                        val nonToolSteps = visibleSteps.filterNot { it is ThinkingStep.ToolStep }
                        val toolSteps = visibleSteps.filterIsInstance<ThinkingStep.ToolStep>()
                        if (nonToolSteps.isNotEmpty()) {
                            val nonToolReasoningOnly = nonToolSteps.fastAll { it is ThinkingStep.ReasoningStep }
                            ChainOfThought(
                                steps = nonToolSteps,
                                collapsedAdaptiveWidth = nonToolReasoningOnly,
                                animateContentChanges = loading,
                                drawTimeline = false,
                            ) { step ->
                                when (step) {
                                    is ThinkingStep.ReasoningStep -> {
                                        AmberTraceSection("Amber reasoning step") {
                                        key(step.reasoning.createdAt) {
                                            ChatMessageReasoningStep(
                                                reasoning = step.reasoning,
                                                model = model,
                                                regexes = regexes,
                                                loading = loading,
                                                framed = true,
                                                collapsedAdaptiveWidth = nonToolReasoningOnly,
                                            )
                                        }
                                        }
                                    }

                                    is ThinkingStep.SubAgentTaskStep -> {
                                        key(step.runId) {
                                            SubAgentTaskStepView(
                                                step = step,
                                                loading = loading,
                                            )
                                        }
                                    }

                                    is ThinkingStep.CouncilTaskStep -> {
                                        key(step.runId) {
                                            CouncilTaskStepView(
                                                step = step,
                                                loading = loading,
                                            )
                                        }
                                    }

                                    is ThinkingStep.ToolStep -> Unit
                                }
                            }
                        }
                        CompactToolRunCard(
                            toolSteps = toolSteps,
                            loading = loading,
                            onToolApproval = onToolApproval,
                            onToolAnswer = onToolAnswer,
                            onOpenWorkspaceFile = onOpenWorkspaceFile,
                            themeTryOnCardTarget = themeTryOnCardTarget,
                        )
                    } else {
                        ChainOfThought(
                            steps = visibleSteps,
                            collapsedAdaptiveWidth = isReasoningOnlyBlock,
                            animateContentChanges = loading,
                            // V3: wrapper 不画 timeline. 改由 ReasoningContent 内部自带 quote
                            // line, 这样 reasoning step 有竖线、tool call step 没竖线 (符合
                            // 语义 — tool 是平级独立调用, 不该被串起来).
                            drawTimeline = false,
                        ) { step ->
                            when (step) {
                                is ThinkingStep.ReasoningStep -> {
                                    AmberTraceSection("Amber reasoning step") {
                                    key(step.reasoning.createdAt) {
                                        ChatMessageReasoningStep(
                                            reasoning = step.reasoning,
                                            model = model,
                                            regexes = regexes,
                                            loading = loading,
                                            framed = true,
                                            collapsedAdaptiveWidth = isReasoningOnlyBlock,
                                        )
                                    }
                                    }
                                }

                                is ThinkingStep.ToolStep -> {
                                    AmberTraceSection("Amber tool step ${step.tool.toolName}") {
                                    key(step.tool.stableStepKey()) {
                                        ChatMessageToolStep(
                                            tool = step.tool,
                                            loading = loading && !step.tool.isExecuted,
                                            onToolApproval = onToolApproval,
                                            onToolAnswer = onToolAnswer,
                                            onOpenWorkspaceFile = onOpenWorkspaceFile,
                                            themeTryOnCardTarget = themeTryOnCardTarget,
                                        )
                                    }
                                    }
                                }

                                is ThinkingStep.SubAgentTaskStep -> {
                                    key(step.runId) {
                                        SubAgentTaskStepView(
                                            step = step,
                                            loading = loading,
                                        )
                                    }
                                }

                                is ThinkingStep.CouncilTaskStep -> {
                                    // Council steps are normally lifted to top-level CouncilBlock by
                                    // groupMessageParts. This branch only fires if a council task slips
                                    // into a ThinkingBlock somehow (e.g. fan-out re-render path) — render
                                    // the same card so nothing is lost.
                                    key(step.runId) {
                                        CouncilTaskStepView(
                                            step = step,
                                            loading = loading,
                                        )
                                    }
                                }
                            }
                        }
                    }
                    }
                    themeTryOnTool?.let { tool ->
                        ThemeTryOnToolCard(
                            tool = tool,
                            target = themeTryOnCardTarget!!,
                            onToolApproval = onToolApproval,
                        )
                    }
                    visibleSteps.filterIsInstance<ThinkingStep.ToolStep>().forEach { step ->
                        step.tool.output.filterIsInstance<UIMessagePart.Video>().forEach { video ->
                            ChatVideoCard(video)
                        }
                        step.tool.output.filterIsInstance<UIMessagePart.CrossDeviceCard>().forEach { card ->
                            key(card.cardId) {
                                CrossDeviceCardView(card)
                            }
                        }
                    }
                    if (!hasVisibleWidgetContent) {
                        ReasoningWidgetRescue(
                            steps = block.steps,
                            streaming = loading,
                            onGenerativeWidgetAction = onGenerativeWidgetAction,
                        )
                    }
                }
            }

            is MessagePartBlock.ContentBlock -> key(contentBlockKeys[blockIdx]) {
                when (val part = block.part) {
                    is UIMessagePart.Text -> {
                        MessageSelectionContainer(enabled = role != MessageRole.ASSISTANT) {
                                if (role == MessageRole.USER) {
                                    // Graphite user bubble: solid userBubble fill, asymmetric
                                    // corners, no outline/stripe. 长按弹 menu sheet
                                    //（复制/重试/编辑/分享/...); 短按维持 edit 兼容旧行为.
                                    // DisableSelection 屏蔽 Android 系统的 text selection toolbar
                                    // (复制/全选/朗读/搜索) ——避免跟我们的 menu sheet 两个面板同时出现.
                                    androidx.compose.foundation.text.selection.DisableSelection {
                                    // Graphite §6.2 "User bubble": userBg fill, userInk text,
                                    // asymmetric radius 23/23/14/23 (topStart/topEnd/bottomEnd/
                                    // bottomStart), right-aligned, max-width ~92% of available.
                                    // The bottomEnd corner keeps the same 14dp radius as the
                                    // right-side prototype; the entire bubble stays softly round.
                                    val themeRadius = themeBubbleRadius()
                                    val userBubbleShape = themeRadius?.let {
                                        RoundedCornerShape(
                                            topStart = it,
                                            topEnd = it,
                                            bottomStart = it,
                                            bottomEnd = minOf(it, 6.dp),
                                        )
                                    } ?: androidx.compose.foundation.shape.RoundedCornerShape(
                                        topStart = 23.dp,
                                        topEnd = 23.dp,
                                        bottomEnd = 14.dp,
                                        bottomStart = 23.dp,
                                    )
                                    // §6.2 max-width = 92% of available width, right-aligned.
                                    // A plain layout modifier caps/places the bubble without a
                                    // nested subcomposition; see Modifier.chatBubbleWidth.
                                    Surface(
                                        modifier = Modifier
                                            .chatBubbleWidth(0.92f, alignEnd = true)
                                            .clip(userBubbleShape)
                                            .combinedClickable(
                                                onClick = { onUserMessageClick?.invoke() },
                                                onLongClick = { onUserMessageLongClick?.invoke() },
                                            ),
                                        shape = userBubbleShape,
                                        color = LocalAmberTokens.current.userBg,
                                        // 深底用户气泡 → 浅色文字 userInk（之前误用 ink 造成黑底黑字）
                                        contentColor = LocalAmberTokens.current.userInk,
                                        tonalElevation = 0.dp,
                                        shadowElevation = 0.dp,
                                        border = themeBubbleBorderWidth()?.takeIf { it > 0.dp }
                                            ?.let { BorderStroke(it, LocalAmberTokens.current.line) },
                                    ) {
                                        Column(
                                            modifier = Modifier
                                                .padding(horizontal = 14.dp, vertical = 10.dp)
                                        ) {
                                            MarkdownBlock(
                                                content = MessageRenderCache.displayMarkdownText(
                                                    text = part.text,
                                                    regexes = regexes,
                                                    role = MessageRole.USER,
                                                ),
                                                fillWidth = false,
                                                onClickCitation = handleClickCitation
                                            )
                                        }
                                    }
                                    } // end DisableSelection
                                } else {
                                    // True only when this Text block is the very last block
                                    // in the message AND generation is ongoing. See lastBlockIdx
                                    // note above for why this is "is the trailing block" rather
                                    // than "is the last Text block".
                                    val isStreamingText = loading && blockIdx == lastBlockIdx
                                    val isSegmentedDelivery =
                                        settings.displaySetting.replyDeliveryMode == ReplyDeliveryMode.SEGMENTED_BLOCKS
                                    val assistantDisplayText = MessageRenderCache.displayMarkdownText(
                                        text = part.text,
                                        regexes = regexes,
                                        role = MessageRole.ASSISTANT,
                                    )
                                    var committedSegmentedLen by remember(messageId) {
                                        mutableIntStateOf(if (isStreamingText) 0 else assistantDisplayText.length)
                                    }
                                    val visibleAssistantText = if (isSegmentedDelivery) {
                                        val committed = committedSegmentedReplyPrefix(
                                            text = assistantDisplayText,
                                            isStreaming = isStreamingText,
                                            previouslyCommittedLength = committedSegmentedLen,
                                        )
                                        if (committed.length > committedSegmentedLen) {
                                            committedSegmentedLen = committed.length
                                        }
                                        committed
                                    } else {
                                        assistantDisplayText
                                    }
                                    if (visibleAssistantText.isBlank()) {
                                        // Hold back empty assistant shells and incomplete in-flight
                                        // segmented prose so neither renders a padded empty bubble
                                        // while the single-line 3-dot wave status is shown.
                                    } else {
                                        // Streaming tail text block: single-Text markdown layer
                                        // (layout only grows, no block-tree re-layout mid-stream).
                                        // Disabled in segmented delivery mode so completed blocks
                                        // render cleanly via MarkdownBlock without word-by-word streaming.
                                        val presentationLifetime = rememberStreamingPresentationLifetime(
                                            streaming = isStreamingText && !isSegmentedDelivery,
                                            settledContent = visibleAssistantText,
                                        )
                                        val streamingMarkdownContent: (@Composable () -> Unit)? =
                                            if (!isSegmentedDelivery &&
                                                (isStreamingText || presentationLifetime.retained) &&
                                                !deferStreamingParse
                                            ) {
                                                {
                                                    presentationLifetime.MarkPresented()
                                                    StreamingSingleTextMarkdown(
                                                        text = app.amber.core.ai.stripAssistantBubbleSplitMarkers(
                                                            part.text,
                                                            stripIncompleteStreamingTail = isStreamingText,
                                                        ),
                                                        regexes = regexes,
                                                        streaming = isStreamingText,
                                                        onSettled = presentationLifetime.onDrained,
                                                    )
                                                }
                                            } else {
                                                null
                                            }
                                        val effectiveStreaming = isStreamingText && !isSegmentedDelivery
                                        val isPersonalAgentStage =
                                            app.amber.feature.ui.pages.chat.LocalPersonalAgentStage.current != null
                                        val reduceMotion = remember(context) {
                                            UIGenerationMotion.isReduceMotionEnabled(context)
                                        }
                                        val segmentedEntranceEnabled = isSegmentedDelivery && appearedDuringLiveTurn
                                        val blockContentKey = contentBlockKeys[blockIdx] ?: "block-$blockIdx"
                                        val segmentedEntranceScope = if (segmentedEntranceEnabled) {
                                            val skipInitialMount = settings.displaySetting.showAssistantBubble
                                            remember(messageId, blockContentKey, skipInitialMount) {
                                                if (messageId != null) {
                                                    GlobalSegmentedBlockEntranceRegistry.obtain(
                                                        scopeId = "$messageId:$blockContentKey:$skipInitialMount",
                                                        skipInitialMountBatch = skipInitialMount,
                                                    )
                                                } else {
                                                    SegmentedBlockEntranceScope(
                                                        skipInitialMountBatch = skipInitialMount,
                                                    )
                                                }
                                            }
                                        } else {
                                            null
                                        }
                                        val segmentedBubbleSizeModifier =
                                            if (segmentedEntranceEnabled && !reduceMotion) {
                                                Modifier.animateContentSize(
                                                    animationSpec = tween(
                                                        durationMillis = SegmentedBubbleExpandDurationMs,
                                                        easing = FastOutSlowInEasing,
                                                    ),
                                                )
                                            } else {
                                                Modifier
                                            }
                                        val visibleFrameCallback = if (
                                            effectiveStreaming ||
                                                (segmentedEntranceEnabled && onStreamingVisibleFrame != null)
                                        ) {
                                            onStreamingVisibleFrame
                                        } else {
                                            null
                                        }
                                        if (settings.displaySetting.showAssistantBubble) {
                                            val amberTokens = LocalAmberTokens.current
                                            val themeRadius = themeBubbleRadius()
                                            val themeBorderWidth = themeBubbleBorderWidth()
                                            val assistantBubbleShape = RoundedCornerShape(themeRadius ?: 18.dp)
                                            val assistantWidthFraction = resolveAssistantBubbleMaxWidthFraction(
                                                settings.displaySetting.agentBubbleWidthMode,
                                            )
                                            val bubbleBorder = if (themeBorderWidth == null) {
                                                BorderStroke(0.5.dp, amberTokens.line)
                                            } else {
                                                themeBorderWidth.takeIf { it > 0.dp }
                                                    ?.let { BorderStroke(it, amberTokens.line) }
                                            }
                                            val liveStreamingSurfaceMounted = remember(messageId, blockContentKey) {
                                                booleanArrayOf(false)
                                            }
                                            if (isPersonalAgentStage && !effectiveStreaming) {
                                                val animateSettledBubbleEntrance =
                                                    appearedDuringLiveTurn && !liveStreamingSurfaceMounted[0]
                                                val bubbleSegments = key(messageId, blockContentKey, replyDeliveryMode, regexes) {
                                                    rememberConversationalAssistantBubbles(visibleAssistantText)
                                                }
                                                val renderedSegmentCountRef = remember {
                                                    intArrayOf(if (animateSettledBubbleEntrance) 0 else bubbleSegments.size)
                                                }
                                                val batchBaseIndex = renderedSegmentCountRef[0]
                                                SideEffect {
                                                    renderedSegmentCountRef[0] = bubbleSegments.size
                                                }
                                                val singleUnifiedBubble = bubbleSegments.size == 1
                                                Column(
                                                    verticalArrangement = Arrangement.spacedBy(7.dp),
                                                    horizontalAlignment = Alignment.Start,
                                                ) {
                                                    bubbleSegments.fastForEachIndexed { bubbleIndex, segmentText ->
                                                        val batchStaggerIndex = computeBatchBubbleStaggerIndex(
                                                            bubbleIndex = bubbleIndex,
                                                            previouslyRenderedCount = batchBaseIndex,
                                                        )
                                                        key(bubbleIndex) {
                                                            Surface(
                                                                modifier = Modifier
                                                                    .chatBubbleWidth(assistantWidthFraction)
                                                                    .assistantBubbleEntrance(
                                                                        animate = animateSettledBubbleEntrance,
                                                                        staggerIndex = batchStaggerIndex,
                                                                    )
                                                                    .then(
                                                                        if (singleUnifiedBubble) {
                                                                            segmentedBubbleSizeModifier
                                                                        } else {
                                                                            Modifier
                                                                        },
                                                                    ),
                                                                shape = assistantBubbleShape,
                                                                color = amberTokens.surface,
                                                                contentColor = amberTokens.ink,
                                                                tonalElevation = 0.dp,
                                                                shadowElevation = 0.dp,
                                                                border = bubbleBorder,
                                                            ) {
                                                                Column(modifier = Modifier.padding(horizontal = 15.dp, vertical = 12.dp)) {
                                                                    AssistantMarkdownBlockOrWidgets(
                                                                        content = segmentText,
                                                                        streaming = false,
                                                                        deferStreamingParse = false,
                                                                        segmentedBlockEntranceScope = if (singleUnifiedBubble) {
                                                                            segmentedEntranceScope
                                                                        } else {
                                                                            null
                                                                        },
                                                                        streamingMarkdownContent = null,
                                                                        onClickCitation = handleClickCitation,
                                                                        onGenerativeWidgetAction = onGenerativeWidgetAction,
                                                                        onStreamingVisibleFrame = if (singleUnifiedBubble) {
                                                                            visibleFrameCallback
                                                                        } else {
                                                                            null
                                                                        },
                                                                        onStreamingVisualActiveChange = null,
                                                                    )
                                                                }
                                                            }
                                                        }
                                                    }
                                                }
                                            } else if (isPersonalAgentStage) {
                                                val liveBubbleSegments = remember(visibleAssistantText) {
                                                    app.amber.core.ai.splitExplicitAssistantBubbles(
                                                        visibleAssistantText,
                                                        stripIncompleteStreamingTail = true,
                                                    )
                                                }
                                                SideEffect {
                                                    liveStreamingSurfaceMounted[0] = true
                                                }
                                                if (liveBubbleSegments.size > 1) {
                                                    Column(
                                                        verticalArrangement = Arrangement.spacedBy(7.dp),
                                                        horizontalAlignment = Alignment.Start,
                                                    ) {
                                                        liveBubbleSegments.fastForEachIndexed { bubbleIndex, segmentText ->
                                                            val isTailSegment = bubbleIndex == liveBubbleSegments.lastIndex
                                                            key(bubbleIndex) {
                                                                Surface(
                                                                    modifier = Modifier
                                                                        .chatBubbleWidth(assistantWidthFraction)
                                                                        .assistantBubbleEntrance(
                                                                            animate = appearedDuringLiveTurn && bubbleIndex > 0,
                                                                        ),
                                                                    shape = assistantBubbleShape,
                                                                    color = amberTokens.surface,
                                                                    contentColor = amberTokens.ink,
                                                                    tonalElevation = 0.dp,
                                                                    shadowElevation = 0.dp,
                                                                    border = bubbleBorder,
                                                                ) {
                                                                    Column(modifier = Modifier.padding(horizontal = 15.dp, vertical = 12.dp)) {
                                                                        if (isTailSegment) {
                                                                            val tailStreamingContent: (@Composable () -> Unit)? =
                                                                                if (!deferStreamingParse) {
                                                                                    {
                                                                                        presentationLifetime.MarkPresented()
                                                                                        StreamingSingleTextMarkdown(
                                                                                            text = segmentText,
                                                                                            regexes = regexes,
                                                                                            streaming = isStreamingText,
                                                                                            onSettled = presentationLifetime.onDrained,
                                                                                        )
                                                                                    }
                                                                                } else {
                                                                                    null
                                                                                }
                                                                            AssistantMarkdownBlockOrWidgets(
                                                                                content = segmentText,
                                                                                streaming = true,
                                                                                deferStreamingParse = deferStreamingParse,
                                                                                segmentedBlockEntranceScope = null,
                                                                                streamingMarkdownContent = tailStreamingContent,
                                                                                onClickCitation = handleClickCitation,
                                                                                onGenerativeWidgetAction = onGenerativeWidgetAction,
                                                                                onStreamingVisibleFrame = visibleFrameCallback,
                                                                                onStreamingVisualActiveChange = onStreamingVisualActiveChange,
                                                                            )
                                                                        } else {
                                                                            AssistantMarkdownBlockOrWidgets(
                                                                                content = segmentText,
                                                                                streaming = false,
                                                                                deferStreamingParse = false,
                                                                                segmentedBlockEntranceScope = null,
                                                                                streamingMarkdownContent = null,
                                                                                onClickCitation = handleClickCitation,
                                                                                onGenerativeWidgetAction = onGenerativeWidgetAction,
                                                                                onStreamingVisibleFrame = null,
                                                                                onStreamingVisualActiveChange = null,
                                                                            )
                                                                        }
                                                                    }
                                                                }
                                                            }
                                                        }
                                                    }
                                                } else {
                                                    val cleanVisibleText = remember(visibleAssistantText) {
                                                        app.amber.core.ai.stripAssistantBubbleSplitMarkers(
                                                            visibleAssistantText,
                                                            stripIncompleteStreamingTail = true,
                                                        )
                                                    }
                                                    Surface(
                                                        modifier = Modifier
                                                            .chatBubbleWidth(assistantWidthFraction)
                                                            .assistantBubbleEntrance(animate = appearedDuringLiveTurn)
                                                            .then(segmentedBubbleSizeModifier),
                                                        shape = assistantBubbleShape,
                                                        color = amberTokens.surface,
                                                        contentColor = amberTokens.ink,
                                                        tonalElevation = 0.dp,
                                                        shadowElevation = 0.dp,
                                                        border = bubbleBorder,
                                                    ) {
                                                        Column(modifier = Modifier.padding(horizontal = 15.dp, vertical = 12.dp)) {
                                                            AssistantMarkdownBlockOrWidgets(
                                                                content = cleanVisibleText,
                                                                streaming = effectiveStreaming,
                                                                deferStreamingParse = deferStreamingParse && effectiveStreaming,
                                                                segmentedBlockEntranceScope = segmentedEntranceScope,
                                                                streamingMarkdownContent = streamingMarkdownContent,
                                                                onClickCitation = handleClickCitation,
                                                                onGenerativeWidgetAction = onGenerativeWidgetAction,
                                                                onStreamingVisibleFrame = visibleFrameCallback,
                                                                onStreamingVisualActiveChange = if (
                                                                    effectiveStreaming || onStreamingVisibleFrame != null
                                                                ) {
                                                                    onStreamingVisualActiveChange
                                                                } else {
                                                                    null
                                                                },
                                                            )
                                                        }
                                                    }
                                                }
                                            } else {
                                                SideEffect {
                                                    liveStreamingSurfaceMounted[0] = true
                                                }
                                                val cleanVisibleText = remember(visibleAssistantText, effectiveStreaming) {
                                                    app.amber.core.ai.stripAssistantBubbleSplitMarkers(
                                                        visibleAssistantText,
                                                        stripIncompleteStreamingTail = effectiveStreaming,
                                                    )
                                                }
                                                Surface(
                                                    modifier = Modifier
                                                        .chatBubbleWidth(assistantWidthFraction)
                                                        .assistantBubbleEntrance(animate = appearedDuringLiveTurn)
                                                        .then(segmentedBubbleSizeModifier),
                                                    shape = assistantBubbleShape,
                                                    color = amberTokens.surface,
                                                    contentColor = amberTokens.ink,
                                                    tonalElevation = 0.dp,
                                                    shadowElevation = 0.dp,
                                                    border = bubbleBorder,
                                                ) {
                                                    Column(modifier = Modifier.padding(horizontal = 15.dp, vertical = 12.dp)) {
                                                        AssistantMarkdownBlockOrWidgets(
                                                            content = cleanVisibleText,
                                                            streaming = effectiveStreaming,
                                                            deferStreamingParse = deferStreamingParse && effectiveStreaming,
                                                            segmentedBlockEntranceScope = segmentedEntranceScope,
                                                            streamingMarkdownContent = streamingMarkdownContent,
                                                            onClickCitation = handleClickCitation,
                                                            onGenerativeWidgetAction = onGenerativeWidgetAction,
                                                            onStreamingVisibleFrame = visibleFrameCallback,
                                                            onStreamingVisualActiveChange = if (
                                                                effectiveStreaming || onStreamingVisibleFrame != null
                                                            ) {
                                                                onStreamingVisualActiveChange
                                                            } else {
                                                                null
                                                            },
                                                        )
                                                    }
                                                }
                                            }
                                        } else {
                                            val cleanVisibleText = remember(visibleAssistantText, effectiveStreaming) {
                                                app.amber.core.ai.stripAssistantBubbleSplitMarkers(
                                                    visibleAssistantText,
                                                    stripIncompleteStreamingTail = effectiveStreaming,
                                                )
                                            }
                                            AssistantMarkdownBlockOrWidgets(
                                                content = cleanVisibleText,
                                                onClickCitation = handleClickCitation,
                                                streaming = effectiveStreaming,
                                                deferStreamingParse = deferStreamingParse && effectiveStreaming,
                                                segmentedBlockEntranceScope = segmentedEntranceScope,
                                                streamingMarkdownContent = streamingMarkdownContent,
                                                onGenerativeWidgetAction = onGenerativeWidgetAction,
                                                onStreamingVisibleFrame = if (effectiveStreaming || onStreamingVisibleFrame != null) {
                                                    onStreamingVisibleFrame
                                                } else {
                                                    null
                                                },
                                                onStreamingVisualActiveChange = if (
                                                    effectiveStreaming || onStreamingVisibleFrame != null
                                                ) {
                                                    onStreamingVisualActiveChange
                                                } else {
                                                    null
                                                },
                                            )
                                        }
                                    }
                                }
                        }
                    }

                    is UIMessagePart.Video -> ChatVideoCard(part)

                    is UIMessagePart.Audio -> {
                        val localUnavailable = remember(part.url) {
                            part.url.startsWith("file:", ignoreCase = true) &&
                                localFileFromUrl(part.url)?.let { !it.exists() || !it.isFile } != false
                        }
                        if (localUnavailable) {
                            val chatTheme = app.amber.feature.ui.pages.chat.LocalChatTheme.current
                            Surface(
                                shape = RoundedCornerShape(50),
                                color = chatTheme.surfaceEdge.copy(alpha = 0.6f),
                                contentColor = chatTheme.inkSoft,
                            ) {
                                ProvideTextStyle(MaterialTheme.typography.labelSmall) {
                                    Row(
                                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                                    ) {
                                        Icon(
                                            imageVector = Lucide.Music,
                                            contentDescription = null,
                                            modifier = Modifier.size(16.dp),
                                        )
                                        Text(
                                            text = androidx.compose.ui.res.stringResource(R.string.chat_media_audio_unavailable),
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                }
                            }
                        } else {
                            var showPlayer by remember(part.url) { mutableStateOf(false) }
                            val displayName = remember(part.fileName, part.url, part.metadata) {
                                part.mediaDisplayName()
                            }
                            val durationSuffix = remember(part.metadata) {
                                part.mediaDurationSeconds()?.let { " · ${formatMediaDurationLabel(it)}" }.orEmpty()
                            }
                            Surface(
                                onClick = { showPlayer = true },
                                modifier = Modifier,
                                shape = RoundedCornerShape(50),
                                // 配色用 chatTheme.accent 系列, 跟随当前聊天主题
                                color = app.amber.feature.ui.pages.chat.LocalChatTheme.current.accentSoft,
                                contentColor = app.amber.feature.ui.pages.chat.LocalChatTheme.current.accent,
                                border = BorderStroke(1.dp, app.amber.feature.ui.pages.chat.LocalChatTheme.current.accent.copy(alpha = 0.12f)),
                            ) {
                                ProvideTextStyle(MaterialTheme.typography.labelSmall) {
                                    Row(
                                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                                    ) {
                                        Icon(
                                            imageVector = Lucide.Music,
                                            contentDescription = null,
                                            modifier = Modifier.size(20.dp)
                                        )
                                        Text(
                                            text = "$displayName$durationSuffix",
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                            modifier = Modifier.widthIn(max = 220.dp)
                                        )
                                    }
                                }
                            }
                            if (showPlayer) ChatAudioPlaybackDialog(part, displayName) { showPlayer = false }
                        }
                    }

                    is UIMessagePart.Image -> {
                        val isImageLoading =
                            part.url.isBlank() || part.url.matches(Regex("^data:image/[^;]*;base64,\\s*$"))
                        if (isImageLoading) {
                            val chatTheme = app.amber.feature.ui.pages.chat.LocalChatTheme.current
                            Box(
                                modifier = Modifier
                                    .heightIn(min = 120.dp, max = 216.dp)
                                    .widthIn(min = 120.dp, max = 360.dp)
                                    .clip(MaterialTheme.shapes.medium)
                                    .background(chatTheme.widgetCanvas.takeIf { it.isSpecified } ?: chatTheme.surface)
                                    .shimmer(isLoading = true)
                            )
                        } else {
                            ZoomableAsyncImage(
                                model = part.url,
                                contentDescription = null,
                                modifier = Modifier
                                    .clip(MaterialTheme.shapes.medium)
                                    .heightIn(max = 216.dp)
                                    .widthIn(max = 360.dp)
                            )
                        }
                    }

                    is UIMessagePart.Document -> {
                        Surface(
                            tonalElevation = 2.dp,
                            onClick = {
                                val intent = Intent(Intent.ACTION_VIEW)
                                intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                val uri = part.url.toUri()
                                intent.data = if (uri.scheme == "file") {
                                    FileProvider.getUriForFile(
                                        context,
                                        "${context.packageName}.fileprovider",
                                        uri.toFile(),
                                    )
                                } else uri
                                val chooserIndent = Intent.createChooser(intent, null)
                                context.startActivity(chooserIndent)
                            },
                            modifier = Modifier,
                            shape = RoundedCornerShape(50),
                            color = MaterialTheme.colorScheme.tertiaryContainer
                        ) {
                            ProvideTextStyle(MaterialTheme.typography.labelSmall) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    when (part.mime) {
                                        "application/vnd.openxmlformats-officedocument.wordprocessingml.document" -> {
                                            Icon(
                                                painter = painterResource(R.drawable.docx),
                                                contentDescription = null,
                                                modifier = Modifier.size(20.dp)
                                            )
                                        }

                                        "application/pdf" -> {
                                            Icon(
                                                painter = painterResource(R.drawable.pdf),
                                                contentDescription = null,
                                                modifier = Modifier.size(20.dp)
                                            )
                                        }

                                        else -> {
                                            Icon(
                                                imageVector = Lucide.FileText,
                                                contentDescription = null,
                                                modifier = Modifier.size(20.dp)
                                            )
                                        }
                                    }

                                    Text(
                                        text = part.fileName,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.widthIn(max = 200.dp)
                                    )
                                }
                            }
                        }
                    }

                    is UIMessagePart.MiniApp -> {
                        MiniAppChatCard(
                            part = part,
                            onRun = { navController.navigate(Screen.MiniAppRunner(part.appId)) },
                            onOpenList = { navController.navigate(Screen.MiniAppList) },
                            onModify = onMiniAppModify,
                        )
                    }

                    is UIMessagePart.CrossDeviceCard -> {
                        CrossDeviceCardView(card = part)
                    }

                    is UIMessagePart.Reasoning,
                    is UIMessagePart.Tool -> Unit
                }
            }

            is MessagePartBlock.SubAgentBlock -> key("subagent-${block.step.runId}") {
                SubAgentTaskStepView(
                    step = block.step,
                    loading = loading,
                )
            }

            is MessagePartBlock.SubAgentReturnStackBlock -> key(
                "subagent-stack-${block.steps.joinToString("-") { it.runId }}"
            ) {
                SubAgentReturnStackCapsule(
                    steps = block.steps,
                )
            }

            is MessagePartBlock.CouncilBlock -> key("council-${block.step.runId}") {
                CouncilTaskStepView(
                    step = block.step,
                    loading = loading,
                )
            }

            is MessagePartBlock.ProcessScreenshotsBlock -> key("process-screenshots-${block.group.runKey}") {
                ProcessScreenshotCard(group = block.group)
            }
        }
    }
}

/**
 * ContentBlock 的稳定 Compose key: 用"同类 part 在消息内的序号"代替原始 part 下标。
 *
 * 原始下标 (`block.index`) 在流式中会平移 —— 例如 ThinkTagTransformer 把 `<think>`
 * 提取成 Reasoning 插到 Text 之前时, Text 的 part 下标从 0 变 1, key 变化导致整块
 * Compose 状态 (选区/MarkdownBlock 内部 remember) 被销毁重建, 视觉上闪一下。
 * 同类序号在前面插入异类 part 时保持稳定。
 */
private fun List<MessagePartBlock>.stableContentBlockKeys(): List<String?> {
    val counters = HashMap<String, Int>()
    return map { block ->
        if (block !is MessagePartBlock.ContentBlock) return@map null
        val type = block.part::class.simpleName ?: "part"
        val ordinal = counters.merge(type, 1, Int::plus)!! - 1
        "content-$type-$ordinal"
    }
}

/**
 * Tool step 的稳定 Compose key: toolCallId 优先; blank id 时退到 provider 写入的
 * stream tool index (参数流式增长时不再每个 chunk 换 key); 两者都缺时才退回
 * hashCode (含 input, 每 chunk 都变, 仅作最后兜底)。
 */
internal fun UIMessagePart.Tool.stableStepKey(): String =
    toolCallId.ifBlank {
        streamToolIndex()?.let { "stream-tool-$it" } ?: hashCode().toString()
    }

internal const val AssistantBubbleEntranceAlphaDurationMs = 460
internal const val AssistantBubbleEntranceReducedAlphaDurationMs = 150
internal const val SegmentedBubbleExpandDurationMs = 280
internal val AssistantBubbleEntranceSlideDistance = 12.dp
internal const val AssistantBubbleEntranceSpringDampingRatio = Spring.DampingRatioNoBouncy
internal const val AssistantBubbleEntranceSpringStiffness = 220f
internal const val AssistantBubbleEntranceSpringVisibilityThreshold = 0.005f
internal const val AssistantBubbleEntranceStaggerStepMs = 65
internal const val AssistantBubbleEntranceMaxStaggerMs = 195
internal val AssistantBubbleEntranceAlphaEasing: Easing = CubicBezierEasing(0.22f, 0.61f, 0.36f, 1f)

internal fun computeBatchBubbleStaggerIndex(
    bubbleIndex: Int,
    previouslyRenderedCount: Int,
): Int = (bubbleIndex - previouslyRenderedCount.coerceAtLeast(0)).coerceAtLeast(0)

internal fun computeAssistantBubbleEntranceDelayMs(staggerIndex: Int): Int =
    (staggerIndex.coerceAtLeast(0) * AssistantBubbleEntranceStaggerStepMs)
        .coerceAtMost(AssistantBubbleEntranceMaxStaggerMs)

/**
 * Silky whole-bubble entrance pairing an unhurried ease-out alpha reveal (460ms) with a
 * critically damped spring glide (12dp -> 0dp, no scale jitter). Yields one frame before
 * ticking so initial Markdown layout finishes prior to frame 0 of the motion. Historical
 * messages skip animation (`animate == false`), and system reduce-motion falls back to a
 * short opacity-only reveal.
 */
internal fun Modifier.assistantBubbleEntrance(
    animate: Boolean,
    staggerIndex: Int = 0,
): Modifier = composed {
    if (!animate) return@composed this
    val revealHost = LocalConversationPresentationReveal.current
    val context = LocalContext.current
    val reduceMotion = remember(context) { UIGenerationMotion.isReduceMotionEnabled(context) }
    val alphaProgress = remember { Animatable(0f) }
    val motionProgress = remember { Animatable(if (reduceMotion) 1f else 0f) }
    var entranceFinished by remember { mutableStateOf(false) }
    val activeLease = remember { AtomicReference<ConversationPresentationRevealTracker.Lease?>(null) }
    DisposableEffect(revealHost, entranceFinished) {
        val lease = if (!entranceFinished) {
            revealHost?.tracker?.acquireReveal(revealHost.conversationId)
        } else {
            null
        }
        activeLease.getAndSet(lease)?.release()
        onDispose {
            activeLease.compareAndSet(lease, null)
            lease?.release()
        }
    }
    LaunchedEffect(Unit) {
        try {
            if (alphaProgress.value < 1f || motionProgress.value < 1f) {
                withFrameNanos { }
                val delayMs = if (reduceMotion) 0 else computeAssistantBubbleEntranceDelayMs(staggerIndex)
                if (delayMs > 0) {
                    delay(delayMs.toLong())
                }
                if (reduceMotion) {
                    alphaProgress.animateTo(
                        targetValue = 1f,
                        animationSpec = tween(
                            durationMillis = AssistantBubbleEntranceReducedAlphaDurationMs,
                            easing = AssistantBubbleEntranceAlphaEasing,
                        ),
                    )
                } else {
                    coroutineScope {
                        launch {
                            alphaProgress.animateTo(
                                targetValue = 1f,
                                animationSpec = tween(
                                    durationMillis = AssistantBubbleEntranceAlphaDurationMs,
                                    easing = AssistantBubbleEntranceAlphaEasing,
                                ),
                            )
                        }
                        launch {
                            motionProgress.animateTo(
                                targetValue = 1f,
                                animationSpec = spring(
                                    dampingRatio = AssistantBubbleEntranceSpringDampingRatio,
                                    stiffness = AssistantBubbleEntranceSpringStiffness,
                                    visibilityThreshold = AssistantBubbleEntranceSpringVisibilityThreshold,
                                ),
                            )
                        }
                    }
                }
            }
        } finally {
            entranceFinished = true
            activeLease.getAndSet(null)?.release()
        }
    }
    this.graphicsLayer {
        alpha = alphaProgress.value
        translationY = if (reduceMotion) {
            0f
        } else {
            AssistantBubbleEntranceSlideDistance.toPx() * (1f - motionProgress.value)
        }
    }
}

@Composable
internal fun rememberConversationalAssistantBubbles(text: String): List<String> =
    remember(text) { splitConversationalAssistantBubbles(text) }

/**
 * Splits an assistant reply into separate bubbles only on explicit `<amber-split/>` markers
 * emitted by the model outside fenced code/math blocks. Blank-line-separated paragraphs,
 * headings, lists, and horizontal rules stay together in a single unified bubble.
 */
internal fun splitConversationalAssistantBubbles(
    text: String,
    @Suppress("UNUSED_PARAMETER") preserveExistingSplit: Boolean = false,
): List<String> = app.amber.core.ai.splitExplicitAssistantBubbles(text)

private const val SegmentedMaxStreamingCommitsPerBubble = 4
private val SegmentedStreamingCommitThresholds = intArrayOf(160, 280, 450, 700)
private const val SegmentedLeadInMaxLength = 60

/**
 * Segmented reply commit policy matching iOS `ChatSegmentedMarkdownCommitPolicy`:
 * - Hard cap of 4 active streaming commits per bubble (`<= 5` total visible updates including the
 *   final `isStreaming == false` flush), with escalating thresholds `[160, 280, 450, 700]` so
 *   short replies flush once and medium replies naturally land in 1–3 updates.
 * - Semantic integrity guards: never commits at a blank line right after a hanging opener
 *   (Markdown heading, horizontal rule, or short colon lead-in `<= 60` chars), never splits a
 *   loose list mid-group (`pendingListCommitEnd`), and never splits inside fenced code or `$$`
 *   display math blocks.
 * - Explicit standalone `<amber-split/>` lines commit the preceding bubble and reset the per-bubble
 *   commit counter and visible length accumulator.
 * - Once streaming finishes (`isStreaming == false`), flushes the full text immediately.
 */
internal fun committedSegmentedReplyPrefix(
    text: String,
    isStreaming: Boolean,
    previouslyCommittedLength: Int = 0,
): String {
    if (!isStreaming) return text
    if (text.isEmpty()) return ""

    val safePrevious = previouslyCommittedLength.coerceIn(0, text.length)
    var fenceChar: Char? = null
    var fenceLen = 0
    var insideMathBlock = false
    var lastNonBlankContentEnd = 0
    var hasUncommittedBlockContent = false
    var uncommittedVisibleLength = 0
    var commitsInCurrentBubble = 0
    var lastNonBlankWasHangingLeadIn = false
    var lastNonBlankWasListLine = false
    var pendingListCommitEnd = -1
    var pendingListVisibleLength = 0
    var committedEnd = 0

    fun tryCommit(candidateEnd: Int, candidateVisibleLength: Int): Boolean {
        if (commitsInCurrentBubble >= SegmentedMaxStreamingCommitsPerBubble) return false
        if (candidateVisibleLength < SegmentedStreamingCommitThresholds[commitsInCurrentBubble]) {
            return false
        }
        committedEnd = candidateEnd
        commitsInCurrentBubble++
        uncommittedVisibleLength = 0
        hasUncommittedBlockContent = false
        return true
    }

    var lineStart = 0
    while (lineStart < text.length) {
        var lineContentEnd = lineStart
        while (lineContentEnd < text.length && text[lineContentEnd] != '\n' && text[lineContentEnd] != '\r') {
            lineContentEnd++
        }
        val hasNewline = lineContentEnd < text.length
        if (!hasNewline) break

        var lineEnd = lineContentEnd + 1
        if (text[lineContentEnd] == '\r' && lineEnd < text.length && text[lineEnd] == '\n') {
            lineEnd++
        }
        val trimmed = text.substring(lineStart, lineContentEnd).trim()

        // Active code fence body & closing fence (never split mid-fence)
        if (fenceChar != null) {
            var closedFence = false
            val first = trimmed.firstOrNull()
            if (first == fenceChar) {
                var run = 0
                while (run < trimmed.length && trimmed[run] == first) run++
                if (run >= fenceLen && trimmed.substring(run).isBlank()) {
                    fenceChar = null
                    fenceLen = 0
                    closedFence = true
                }
            }
            if (trimmed.isNotEmpty()) {
                lastNonBlankContentEnd = lineContentEnd
                hasUncommittedBlockContent = true
                uncommittedVisibleLength += trimmed.length
            }
            if (closedFence) {
                lastNonBlankWasHangingLeadIn = false
                lastNonBlankWasListLine = false
                tryCommit(lineContentEnd, uncommittedVisibleLength)
            }
            lineStart = lineEnd
            continue
        }

        // Active multi-line display math block body & closing $$ (never split mid-block)
        if (insideMathBlock) {
            if (trimmed.isNotEmpty()) {
                lastNonBlankContentEnd = lineContentEnd
                hasUncommittedBlockContent = true
                uncommittedVisibleLength += trimmed.length
            }
            if (trimmed.startsWith("$$")) {
                val singleLineMath = trimmed.length >= 4 && trimmed.endsWith("$$")
                if (!singleLineMath) {
                    insideMathBlock = false
                    lastNonBlankWasHangingLeadIn = false
                    lastNonBlankWasListLine = false
                    tryCommit(lineContentEnd, uncommittedVisibleLength)
                }
            }
            lineStart = lineEnd
            continue
        }

        // Top-level blank line
        if (trimmed.isEmpty()) {
            if (hasUncommittedBlockContent) {
                when {
                    lastNonBlankWasHangingLeadIn -> Unit
                    lastNonBlankWasListLine -> {
                        pendingListCommitEnd = lastNonBlankContentEnd
                        pendingListVisibleLength = uncommittedVisibleLength
                    }
                    else -> {
                        if (tryCommit(lastNonBlankContentEnd, uncommittedVisibleLength)) {
                            lastNonBlankWasHangingLeadIn = false
                            lastNonBlankWasListLine = false
                        }
                    }
                }
            }
            lineStart = lineEnd
            continue
        }

        // Standalone explicit bubble split marker (`<amber-split/>`)
        if (app.amber.core.ai.isStandaloneAssistantBubbleSplitLine(trimmed)) {
            if (hasUncommittedBlockContent) {
                committedEnd = lastNonBlankContentEnd
                hasUncommittedBlockContent = false
            }
            uncommittedVisibleLength = 0
            commitsInCurrentBubble = 0
            lastNonBlankWasHangingLeadIn = false
            lastNonBlankWasListLine = false
            pendingListCommitEnd = -1
            pendingListVisibleLength = 0
            lineStart = lineEnd
            continue
        }

        // Resolve pending loose-list candidate boundary once the next non-blank line arrives
        val isListItem = isSegmentedListItemLine(trimmed)
        val isIndentedContinuation = hasLeadingListIndentation(text, lineStart, lineContentEnd)
        if (pendingListCommitEnd >= 0) {
            if (isListItem || isIndentedContinuation) {
                pendingListCommitEnd = -1
                pendingListVisibleLength = 0
            } else {
                tryCommit(pendingListCommitEnd, pendingListVisibleLength)
                pendingListCommitEnd = -1
                pendingListVisibleLength = 0
                lastNonBlankWasListLine = false
            }
        }

        // Opening a fenced code block (``` or ~~~)
        val first = trimmed[0]
        if (first == '`' || first == '~') {
            var run = 0
            while (run < trimmed.length && trimmed[run] == first) run++
            if (run >= 3) {
                fenceChar = first
                fenceLen = run
                lastNonBlankContentEnd = lineContentEnd
                hasUncommittedBlockContent = true
                uncommittedVisibleLength += trimmed.length
                lastNonBlankWasHangingLeadIn = false
                lastNonBlankWasListLine = false
                lineStart = lineEnd
                continue
            }
        }

        // Opening (or single-line) display math block ($$)
        if (trimmed.startsWith("$$")) {
            val singleLineMath = trimmed.length >= 4 && trimmed.endsWith("$$")
            lastNonBlankContentEnd = lineContentEnd
            hasUncommittedBlockContent = true
            uncommittedVisibleLength += trimmed.length
            lastNonBlankWasHangingLeadIn = false
            lastNonBlankWasListLine = false
            if (!singleLineMath) {
                insideMathBlock = true
            } else {
                tryCommit(lineContentEnd, uncommittedVisibleLength)
            }
            lineStart = lineEnd
            continue
        }

        // Regular non-blank line
        val isHangingLeadIn = isSegmentedHangingLeadInLine(trimmed)
        lastNonBlankContentEnd = lineContentEnd
        hasUncommittedBlockContent = true
        uncommittedVisibleLength += trimmed.length
        lastNonBlankWasHangingLeadIn = isHangingLeadIn
        lastNonBlankWasListLine = isListItem || (lastNonBlankWasListLine && isIndentedContinuation)
        lineStart = lineEnd
    }

    val finalEnd = maxOf(committedEnd, safePrevious).coerceAtMost(text.length)
    return if (finalEnd == 0) "" else text.substring(0, finalEnd)
}

private fun isSegmentedMarkdownHeadingLine(trimmed: String): Boolean {
    var hashes = 0
    while (hashes < trimmed.length && hashes < 6 && trimmed[hashes] == '#') {
        hashes++
    }
    return hashes in 1..6 && hashes < trimmed.length && trimmed[hashes].isWhitespace()
}

private fun isSegmentedHorizontalRuleLine(trimmed: String): Boolean {
    if (trimmed.length < 3) return false
    val marker = trimmed[0]
    if (marker != '-' && marker != '*' && marker != '_') return false
    var count = 0
    for (i in 0 until trimmed.length) {
        val ch = trimmed[i]
        when {
            ch == marker -> count++
            ch == ' ' || ch == '\t' -> Unit
            else -> return false
        }
    }
    return count >= 3
}

private fun isSegmentedHangingLeadInLine(trimmed: String): Boolean {
    if (isSegmentedMarkdownHeadingLine(trimmed) || isSegmentedHorizontalRuleLine(trimmed)) {
        return true
    }
    if (trimmed.length > SegmentedLeadInMaxLength) return false
    return trimmed.endsWith(':') ||
        trimmed.endsWith('：') ||
        trimmed.endsWith(":**") ||
        trimmed.endsWith("：**")
}

private fun isSegmentedListItemLine(trimmed: String): Boolean {
    if (trimmed.length < 2) return false
    val first = trimmed[0]
    if (first == '-' || first == '*' || first == '+') {
        return trimmed[1] == ' ' || trimmed[1] == '\t'
    }
    if (first in '0'..'9') {
        var idx = 0
        while (idx < trimmed.length && idx < 9 && trimmed[idx] in '0'..'9') {
            idx++
        }
        if (idx in 1 until trimmed.length && (trimmed[idx] == '.' || trimmed[idx] == ')')) {
            return idx + 1 < trimmed.length && (trimmed[idx + 1] == ' ' || trimmed[idx + 1] == '\t')
        }
    }
    return false
}

private fun hasLeadingListIndentation(text: String, lineStart: Int, lineContentEnd: Int): Boolean {
    if (lineStart >= lineContentEnd) return false
    if (text[lineStart] == '\t') return true
    return lineStart + 1 < lineContentEnd && text[lineStart] == ' ' && text[lineStart + 1] == ' '
}
