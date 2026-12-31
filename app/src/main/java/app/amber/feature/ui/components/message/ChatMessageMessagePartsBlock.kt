package app.amber.feature.ui.components.message

import app.amber.feature.voice.voiceClip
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
import app.amber.core.ai.generative.GenUiFenceClassifier
import app.amber.core.ai.generative.GenUiSegmentedFenceTag
import app.amber.core.ai.generative.GenerativeWidgetCopy
import app.amber.core.ai.generative.GenerativeWidgetParser
import app.amber.core.ai.generative.StreamingFrontendArtifact
import app.amber.feature.ui.components.media.ChatVideoCard
import app.amber.feature.ui.components.media.ChatAudioPlaybackDialog
import app.amber.feature.ui.components.media.ChatAudioCard
import app.amber.feature.ui.components.media.LinkedMediaCards
import app.amber.feature.ui.components.media.assistantMediaDisplay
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
    localCronReport: Boolean = false,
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
    val renderedGenUiSurfaceKeys = HashSet<String>()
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
                        val toolSurfaceJson = app.amber.core.ai.generative.GenUiAndroidRuntime.toolSurfaceJson(step.tool)
                        if (toolSurfaceJson != null) {
                            val dedupKey = app.amber.core.ai.generative.GenUiSurfaceSnapshot.fromJsonString(toolSurfaceJson)?.surfaceId
                                ?: "tool:${step.tool.toolCallId}"
                            if (renderedGenUiSurfaceKeys.add(dedupKey)) {
                                val fallback = step.tool.output.filterIsInstance<UIMessagePart.Text>()
                                    .firstOrNull()?.text.orEmpty()
                                key("genui-tool-$dedupKey") {
                                    GenUiSurfaceHost(
                                        rawSurfaceJson = toolSurfaceJson,
                                        fallbackText = fallback,
                                    )
                                }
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
                                } else if (part.isCronReport) {
                                    CronReportCard(part, localCronReport)
                                } else if (app.amber.core.ai.generative.GenUiAndroidRuntime.textSurfaceJson(part) != null) {
                                    val rawSurfaceJson = app.amber.core.ai.generative.GenUiAndroidRuntime.textSurfaceJson(part)!!
                                    val dedupKey = app.amber.core.ai.generative.GenUiSurfaceSnapshot.fromJsonString(rawSurfaceJson)?.surfaceId
                                        ?: "text:$blockIdx"
                                    if (renderedGenUiSurfaceKeys.add(dedupKey)) {
                                        key("genui-text-$dedupKey") {
                                            GenUiSurfaceHost(
                                                rawSurfaceJson = rawSurfaceJson,
                                                fallbackText = part.text,
                                            )
                                        }
                                    }
                                } else {
                                    // True only when this Text block is the very last block
                                    // in the message AND generation is ongoing. See lastBlockIdx
                                    // note above for why this is "is the trailing block" rather
                                    // than "is the last Text block".
                                    val isStreamingText = loading && blockIdx == lastBlockIdx
                                    val isSegmentedDelivery =
                                        settings.displaySetting.replyDeliveryMode == ReplyDeliveryMode.SEGMENTED_BLOCKS
                                    val visualText = MessageRenderCache.displayMarkdownText(
                                        text = part.text,
                                        regexes = regexes,
                                        role = MessageRole.ASSISTANT,
                                    )
                                    val media = remember(visualText, isStreamingText, role) {
                                        if (!isStreamingText && role == MessageRole.ASSISTANT) assistantMediaDisplay(visualText) else null
                                    }
                                    val assistantDisplayText = media?.text ?: visualText
                                    val streamingFrontendHint = LocalStreamingFrontendHint.current
                                    val isStreamingFrontendArtifact = isStreamingText &&
                                        StreamingFrontendArtifact.classify(
                                            assistantDisplayText,
                                            hint = streamingFrontendHint,
                                        ) == StreamingFrontendArtifact.MINI_APP
                                    var committedSegmentedText by remember(messageId, blockIdx) {
                                        mutableStateOf(if (isStreamingText) "" else assistantDisplayText)
                                    }
                                    val visibleAssistantText = if (isSegmentedDelivery && !isStreamingFrontendArtifact) {
                                        val committed = committedSegmentedReplyPrefix(
                                            text = assistantDisplayText,
                                            isStreaming = isStreamingText,
                                            previouslyCommittedLength = committedSegmentedText.length
                                                .takeIf { assistantDisplayText.startsWith(committedSegmentedText) } ?: 0,
                                        )
                                        committedSegmentedText = committed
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
                                            if (!isSegmentedDelivery && assistantDisplayText == visualText &&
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
                                                                        sourceStreaming = isStreamingText && bubbleIndex == bubbleSegments.lastIndex,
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
                                                                sourceStreaming = isStreamingText,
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
                                                sourceStreaming = isStreamingText,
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
                                        if (media != null) LinkedMediaCards(media)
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
                        val voice = part.voiceClip()
                        if (voice != null) {
                            VoiceMessageBar(part, voice)
                        } else if (localUnavailable) {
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
                        } else if (role == MessageRole.ASSISTANT) {
                            ChatAudioCard(part)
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

/**
 * Segmented reply commit policy matching iOS `ChatSegmentedMarkdownCommitPolicy`:
 * - While streaming (`isStreaming == true`), holds the in-flight bubble back so a single bubble
 *   is never revealed piecemeal with long pauses between partial segments (blank lines, headings,
 *   lists, and closed code/math blocks do not trigger mid-bubble commits).
 * - Commits during streaming only on an explicit standalone `<amber-split/>` marker line outside
 *   fenced code (```` ``` ```` / `~~~`) and display math (`$$`) blocks, advancing to the preceding
 *   bubble's `lastNonBlankContentEnd` (no leaked split tag, no empty leading bubble).
 * - Once streaming finishes (`isStreaming == false`), flushes the full `text` immediately for a
 *   unified entrance reveal.
 */
internal data class SegmentedReplyCommitDecision(
    val committedLength: Int,
    val activeGenUiFence: GenUiFenceClassifier.ActiveGenUiFence? = null,
) {
    val hasIsolatedGenUiFence: Boolean
        get() = activeGenUiFence?.tag == GenUiSegmentedFenceTag.GENUI
}

internal fun evaluateSegmentedReplyCommit(
    text: String,
    isStreaming: Boolean,
    previouslyCommittedLength: Int = 0,
): SegmentedReplyCommitDecision {
    if (!isStreaming) return SegmentedReplyCommitDecision(committedLength = text.length)
    if (text.isEmpty()) return SegmentedReplyCommitDecision(committedLength = 0)

    val safePrevious = previouslyCommittedLength.coerceIn(0, text.length)
    var fenceChar: Char? = null
    var fenceLen = 0
    var activeGenUiFence: GenUiFenceClassifier.ActiveGenUiFence? = null
    var insideMathBlock = false
    val blockContext = GenUiFenceClassifier.BlockContext()
    var lastNonBlankContentEnd = 0
    var hasUncommittedBlockContent = false
    var committedEnd = 0

    var lineStart = 0
    while (lineStart < text.length) {
        val lineBreak = GenUiFenceClassifier.findLineBreak(text, lineStart)
        if (!lineBreak.hasNewline) {
            val active = activeGenUiFence
            if (active != null && active.streamsInMarkdown) {
                val trailingSlice = text.subSequence(lineStart, lineBreak.contentEnd)
                if (!GenUiFenceClassifier.trailingLineMayBecomeClosingFence(trailingSlice, active.marker)) {
                    committedEnd = lineBreak.contentEnd
                }
            }
            break
        }
        if (lineBreak.endsWithLoneCarriageReturn) {
            break
        }

        val lineContentEnd = lineBreak.contentEnd
        val lineEnd = lineBreak.nextLineStart
        val lineSlice = text.subSequence(lineStart, lineContentEnd)
        val trimmed = GenUiFenceClassifier.trimHorizontalWhitespace(lineSlice)

        // 1. Inside an open fenced block (``` or ~~~).
        val currentFence = fenceChar
        if (currentFence != null) {
            if (GenUiFenceClassifier.isClosingFence(lineSlice, marker = currentFence, minLength = fenceLen)) {
                val closedGenUi = activeGenUiFence
                fenceChar = null
                fenceLen = 0
                activeGenUiFence = null
                if (closedGenUi != null) {
                    committedEnd = if (closedGenUi.streamsInMarkdown) lineContentEnd else lineEnd
                    hasUncommittedBlockContent = false
                } else if (trimmed.isNotEmpty()) {
                    lastNonBlankContentEnd = lineContentEnd
                    hasUncommittedBlockContent = true
                }
            } else {
                val active = activeGenUiFence
                if (active != null) {
                    activeGenUiFence = active.copy(lastCompleteLineEnd = lineContentEnd)
                    if (active.streamsInMarkdown) {
                        committedEnd = lineEnd
                        hasUncommittedBlockContent = false
                    }
                } else if (trimmed.isNotEmpty()) {
                    lastNonBlankContentEnd = lineContentEnd
                    hasUncommittedBlockContent = true
                }
            }
            lineStart = lineEnd
            continue
        }

        val isTopLevel = blockContext.isTopLevel(lineSlice)

        // 2. Inside multi-line display math blocks ($$).
        if (insideMathBlock) {
            if (trimmed.isNotEmpty()) {
                lastNonBlankContentEnd = lineContentEnd
                hasUncommittedBlockContent = true
            }
            if (trimmed.startsWith("$$")) {
                val singleLineMath = trimmed.length >= 4 && trimmed.endsWith("$$")
                if (!singleLineMath) {
                    insideMathBlock = false
                }
            }
            lineStart = lineEnd
            continue
        }

        if (trimmed.isEmpty()) {
            lineStart = lineEnd
            continue
        }

        // 3. Explicit standalone `<amber-split/>` commits the completed preceding bubble.
        if (app.amber.core.ai.isStandaloneAssistantBubbleSplitLine(trimmed)) {
            if (hasUncommittedBlockContent) {
                committedEnd = lastNonBlankContentEnd
                hasUncommittedBlockContent = false
            }
            lineStart = lineEnd
            continue
        }

        // 4. Opening a fenced code block (``` or ~~~) — whitelisted top-level GenUI fences bypass buffering.
        val opening = GenUiFenceClassifier.parseOpeningFence(lineSlice)
        if (opening != null) {
            fenceChar = opening.marker
            fenceLen = opening.runLength
            val genUiTag = if (isTopLevel) opening.genUiTag else null
            if (genUiTag != null) {
                val active = GenUiFenceClassifier.ActiveGenUiFence(
                    tag = genUiTag,
                    marker = opening.marker,
                    runLength = opening.runLength,
                    fenceStart = lineStart,
                    bodyStart = lineEnd,
                    lastCompleteLineEnd = lineEnd,
                )
                activeGenUiFence = active
                if (active.streamsInMarkdown) {
                    committedEnd = lineEnd
                    hasUncommittedBlockContent = false
                } else {
                    if (hasUncommittedBlockContent) {
                        committedEnd = lastNonBlankContentEnd
                        hasUncommittedBlockContent = false
                    }
                }
            } else {
                lastNonBlankContentEnd = lineContentEnd
                hasUncommittedBlockContent = true
            }
            lineStart = lineEnd
            continue
        }

        // 5. Opening a display math block ($$).
        if (trimmed.startsWith("$$")) {
            val singleLineMath = trimmed.length >= 4 && trimmed.endsWith("$$")
            if (!singleLineMath) {
                insideMathBlock = true
            }
            lastNonBlankContentEnd = lineContentEnd
            hasUncommittedBlockContent = true
            lineStart = lineEnd
            continue
        }

        // 6. Regular non-blank line.
        lastNonBlankContentEnd = lineContentEnd
        hasUncommittedBlockContent = true
        lineStart = lineEnd
    }

    val isolatedFenceCap = activeGenUiFence
        ?.takeIf { !it.streamsInMarkdown }
        ?.fenceStart
        ?: text.length
    val boundedPrevious = safePrevious.coerceAtMost(isolatedFenceCap)
    val finalEnd = maxOf(committedEnd, boundedPrevious).coerceAtMost(isolatedFenceCap)
    return SegmentedReplyCommitDecision(
        committedLength = finalEnd,
        activeGenUiFence = activeGenUiFence,
    )
}

internal fun committedSegmentedReplyPrefix(
    text: String,
    isStreaming: Boolean,
    previouslyCommittedLength: Int = 0,
): String {
    if (!isStreaming) return text
    val decision = evaluateSegmentedReplyCommit(
        text = text,
        isStreaming = true,
        previouslyCommittedLength = previouslyCommittedLength,
    )
    return if (decision.committedLength == 0) "" else text.substring(0, decision.committedLength)
}
