package app.amber.feature.ui.components.message

import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ProvideTextStyle
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.util.fastForEach
import app.amber.ai.core.MessageRole
import app.amber.ai.provider.Model
import app.amber.ai.ui.UIMessage
import app.amber.ai.ui.UIMessagePart
import app.amber.ai.ui.dialogueSourceLabel
import app.amber.ai.ui.isEmptyUIMessage
import app.amber.ai.ui.voiceCallSummary
import app.amber.feature.voice.LocalOpenVoiceCallDetail
import app.amber.feature.voice.VoiceCallSummaryCard
import app.amber.agent.Screen
import app.amber.core.model.AssistantRegex
import app.amber.core.model.MessageNode
import app.amber.feature.ui.components.richtext.buildMarkdownPreviewHtml
import app.amber.feature.ui.components.ui.ChainOfThought
import app.amber.feature.ui.context.LocalChatFontScale
import app.amber.feature.ui.context.LocalNavController
import app.amber.feature.ui.context.LocalSettings
import app.amber.feature.ui.theme.AmberSans
import app.amber.feature.ui.theme.JetBrainsMonoFamily
import app.amber.feature.ui.theme.NotoSerifSC
import app.amber.feature.ui.utils.amberTraceMeasure
import app.amber.core.utils.copyMessageToClipboard
import app.amber.core.settings.ChatFontFamily
import app.amber.core.settings.DisplaySetting
import app.amber.core.settings.ReplyDeliveryMode
import app.amber.core.utils.base64Encode

internal fun List<UIMessagePart>.hasRenderableChatMessageContent(): Boolean {
    return any { part ->
        when (part) {
            is UIMessagePart.Text -> part.text.isNotBlank()
            is UIMessagePart.Image -> part.url.isNotBlank()
            is UIMessagePart.Document -> part.url.isNotBlank()
            is UIMessagePart.Video -> part.url.isNotBlank()
            is UIMessagePart.Audio -> part.url.isNotBlank()
            is UIMessagePart.MiniApp -> part.appId.isNotBlank()
            is UIMessagePart.CrossDeviceCard -> part.cardId.isNotBlank() || part.title.isNotBlank()
            is UIMessagePart.Reasoning -> part.reasoning.isNotBlank()
            is UIMessagePart.Tool -> true
        }
    }
}

/**
 * Mirrors whether `MessagePartsBlock` actually renders any visible body/card right now.
 *
 * In `ReplyDeliveryMode.SEGMENTED_BLOCKS` while streaming, an assistant message whose only
 * trailing part is an uncommitted in-flight prose fragment renders nothing yet; withholding
 * the persona header and outer item spacing until a real block (committed text paragraph,
 * tool/thinking card, or media) appears prevents the persona label and inline status line
 * from jumping during the waiting -> thinking -> preparing-reply handoff.
 */
internal fun List<UIMessagePart>.hasVisibleChatMessageContent(
    role: MessageRole,
    loading: Boolean,
    replyDeliveryMode: ReplyDeliveryMode,
    regexes: List<AssistantRegex> = emptyList(),
    processScreenshotPolicy: MessageProcessScreenshotPolicy? = null,
    precomputedGroupedParts: List<MessagePartBlock>? = null,
): Boolean {
    if (role != MessageRole.ASSISTANT || replyDeliveryMode != ReplyDeliveryMode.SEGMENTED_BLOCKS) {
        return hasRenderableChatMessageContent()
    }
    val grouped = precomputedGroupedParts ?: groupMessageParts(processScreenshotPolicy)
    if (grouped.isEmpty()) return false
    val lastIdx = grouped.lastIndex
    return grouped.withIndex().any { (idx, block) ->
        when (block) {
            is MessagePartBlock.ThinkingBlock -> block.steps.any { it !is ThinkingStep.ReasoningStep }
            is MessagePartBlock.SubAgentBlock,
            is MessagePartBlock.SubAgentReturnStackBlock,
            is MessagePartBlock.CouncilBlock,
            is MessagePartBlock.ProcessScreenshotsBlock -> true
            is MessagePartBlock.ContentBlock -> when (val part = block.part) {
                is UIMessagePart.Text -> {
                    if (app.amber.core.ai.generative.GenUiAndroidRuntime.textSurfaceJson(part) != null) {
                        true
                    } else {
                        val displayText = MessageRenderCache.displayMarkdownText(
                            text = part.text,
                            regexes = regexes,
                            role = MessageRole.ASSISTANT,
                        )
                        if (loading && idx == lastIdx) {
                            committedSegmentedReplyPrefix(
                                text = displayText,
                                isStreaming = true,
                            ).isNotEmpty() ||
                                app.amber.core.ai.generative.StreamingFrontendArtifact.classify(
                                    displayText,
                                    hint = null,
                                ) != null
                        } else {
                            displayText.isNotBlank()
                        }
                    }
                }
                is UIMessagePart.Image -> part.url.isNotBlank()
                is UIMessagePart.Document -> part.url.isNotBlank()
                is UIMessagePart.Video -> part.url.isNotBlank()
                is UIMessagePart.Audio -> part.url.isNotBlank()
                is UIMessagePart.MiniApp -> part.appId.isNotBlank()
                is UIMessagePart.CrossDeviceCard -> part.cardId.isNotBlank() || part.title.isNotBlank()
                is UIMessagePart.Reasoning -> false
                is UIMessagePart.Tool -> true
            }
        }
    }
}

@Composable
fun ChatMessage(
    node: MessageNode,
    modifier: Modifier = Modifier,
    loading: Boolean = false,
    /** Minor-1: 全局生成中（timeline 级）标记，用于禁用与生成写竞争的交互。 */
    timelineLoading: Boolean = false,
    model: Model? = null,
    regexes: List<AssistantRegex> = emptyList(),
    lastMessage: Boolean = false,
    onFork: () -> Unit,
    onRegenerate: () -> Unit,
    onEdit: () -> Unit,
    onShare: () -> Unit,
    onDelete: () -> Unit,
    onQuote: (String) -> Unit,
    onUpdate: (MessageNode) -> Unit,
    isFavorite: Boolean = false,
    onToggleFavorite: (() -> Unit)? = null,
    /** P3-02: 保存到 Workspace (null 时不显示入口, 由 flag 控制). */
    onSaveToWorkspace: ((UIMessage) -> Unit)? = null,
    onToolApproval: ((toolCallId: String, approved: Boolean, reason: String) -> Unit)? = null,
    onToolAnswer: ((toolCallId: String, answer: String) -> Unit)? = null,
    onOpenWorkspaceFile: ((String) -> Unit)? = null,
    themeTryOnCardTarget: ThemeTryOnCardTarget? = null,
    onGenerativeWidgetAction: (String) -> Unit = {},
    onMiniAppModify: (String) -> Boolean = { false },
    onStreamingVisibleFrame: (() -> Unit)? = null,
    onStreamingVisualActiveChange: ((Boolean) -> Unit)? = null,
    deferStreamingParse: Boolean = false,
    processScreenshotPolicy: MessageProcessScreenshotPolicy? = null,
    precomputedGroupedParts: List<MessagePartBlock>? = null,
    precomputedHasVisibleContent: Boolean? = null,
) {
    val message = node.messages[node.selectIndex]
    val voiceCallSummary = message.voiceCallSummary
    if (voiceCallSummary != null) {
        val openVoiceCallDetail = LocalOpenVoiceCallDetail.current
        VoiceCallSummaryCard(
            summary = voiceCallSummary,
            onClick = { openVoiceCallDetail(voiceCallSummary) },
            modifier = modifier,
        )
        return
    }
    val settings = LocalSettings.current.displaySetting
    val textStyle = rememberChatMessageTextStyle()
    var showActionsSheet by remember { mutableStateOf(false) }
    var showSelectCopySheet by remember { mutableStateOf(false) }
    val navController = LocalNavController.current
    val context = LocalContext.current
    val colorScheme = MaterialTheme.colorScheme
    val interaction = LocalChatMessageInteraction.current
    val searchPresentation = rememberSearchPresentation(message.parts)
    val searchSources = searchPresentation.sources.takeIf { it.isNotEmpty }
    val searchImageUrls = searchPresentation.imageUrls
    val groupedParts = precomputedGroupedParts ?: remember(message.parts, processScreenshotPolicy) {
        message.parts.groupMessageParts(processScreenshotPolicy)
    }
    val hasVisibleContent = precomputedHasVisibleContent ?: remember(
        message.parts,
        message.role,
        loading,
        settings.replyDeliveryMode,
        regexes,
        processScreenshotPolicy,
        groupedParts,
    ) {
        message.parts.hasVisibleChatMessageContent(
            role = message.role,
            loading = loading,
            replyDeliveryMode = settings.replyDeliveryMode,
            regexes = regexes,
            processScreenshotPolicy = processScreenshotPolicy,
            precomputedGroupedParts = groupedParts,
        )
    }
    Column(
        modifier = modifier
            .fillMaxWidth()
            .messageActionsOnLongPress(
                if (message.role == MessageRole.ASSISTANT && !loading && message.parts.hasRenderableChatMessageContent()) {
                    { showActionsSheet = true }
                } else null,
            )
            .amberTraceMeasure("Amber ChatMessage ${message.role.name.lowercase()} measure"),
        horizontalAlignment = if (message.role == MessageRole.USER) Alignment.End else Alignment.Start,
        verticalArrangement = Arrangement.spacedBy(if (message.role == MessageRole.ASSISTANT) 6.dp else 4.dp)
    ) {
        if (hasVisibleContent) {
            when (message.role) {
                MessageRole.ASSISTANT -> {
                    if (!message.isInlineHandoffSourceMarker()) {
                        ChatMessageAssistantAvatar(
                            message = message,
                            model = model,
                            modifier = Modifier.fillMaxWidth()
                        )
                    }
                }

                MessageRole.USER -> {
                    if (settings.showUserAvatar) {
                        ChatMessageUserAvatar(
                            message = message,
                            avatar = settings.userAvatar,
                            nickname = settings.userNickname,
                            modifier = Modifier.fillMaxWidth()
                        )
                    }
                    (message.syncOrigin?.let { "来自 ${it.originDeviceName}" } ?: formatIncomingUserSourceLabel(message.dialogueSourceLabel))?.let { sourceLabel ->
                        Text(
                            text = sourceLabel,
                            style = app.amber.feature.ui.theme.LocalAmberType.current.meta,
                            color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.72f),
                            maxLines = 1,
                            modifier = Modifier.padding(end = 4.dp),
                        )
                    }
                }

                else -> Unit
            }
        }
        CompositionLocalProvider(
            LocalSearchSources provides searchSources,
            LocalSearchImageUrls provides searchImageUrls,
            LocalChatFontScale provides settings.fontSizeRatio,
        ) {
            message.replyTo?.let { replyRef ->
                ChatMessageReplyCard(
                    replyTo = replyRef,
                    onTapReference = interaction.onTapReplyReference,
                )
            }
            if (message.role == MessageRole.ASSISTANT) {
                SearchImageGallery(
                    images = searchPresentation.images,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            ProvideTextStyle(textStyle) {
                MessagePartsBlock(
                    regexes = regexes,
                    role = message.role,
                    parts = message.parts,
                    loading = loading,
                    model = model,
                    messageId = message.id.toString(),
                    localCronReport = message.isLocalCronReport,
                    onToolApproval = onToolApproval,
                    onToolAnswer = onToolAnswer,
                    onOpenWorkspaceFile = onOpenWorkspaceFile,
                    themeTryOnCardTarget = themeTryOnCardTarget,
                    onUserMessageClick = if (message.role == MessageRole.USER) onEdit else null,
                    onUserMessageLongClick = if (message.role == MessageRole.USER) {
                        { showActionsSheet = true }
                    } else null,
                    onGenerativeWidgetAction = onGenerativeWidgetAction,
                    onMiniAppModify = onMiniAppModify,
                    onStreamingVisibleFrame = onStreamingVisibleFrame,
                    onStreamingVisualActiveChange = onStreamingVisualActiveChange,
                    deferStreamingParse = deferStreamingParse,
                    processScreenshotPolicy = processScreenshotPolicy,
                    precomputedGroupedParts = groupedParts,
                )
                if (loading && message.role == MessageRole.ASSISTANT) {
                    message.nativePreviewJson?.let { json ->
                        remember(json) { app.amber.core.ai.generative.GenUiSurfaceSnapshot.fromJsonString(json) }
                            ?.let { GenUiNativeSurface(it, preview = true) }
                    }
                }
            }
        }

        if (message.reactions.isNotEmpty()) {
            ChatMessageReactionRow(
                message = message,
                canToggle = interaction.canReact(message),
                onToggleEmoji = interaction.onToggleReaction?.let { handler -> { emoji -> handler(message, emoji) } },
                animatedReactionKeys = interaction.animatedReactionKeys,
                horizontalArrangement = if (message.role == MessageRole.USER) Arrangement.End else Arrangement.Start,
                overlappingBubble = message.role == MessageRole.USER || settings.showAssistantBubble,
            )
        }

        // P8-02: user bubble 也可切换 variant（原分支/编辑后分支）。单 variant 时
        // 不渲染、不占布局；生成中禁用交互，避免切换截断正在流式写入的下游分支。
        // Minor-1: 禁用条件不限于本消息 loading（仅最后一条消息为 true），
        // 全局生成中（timelineLoading）即禁用，杜绝与服务端守卫之间的竞争窗口。
        if (node.showUserVariantSelector()) {
            ChatMessageBranchSelector(
                node = node,
                onUpdate = onUpdate,
                interactionEnabled = !loading && !timelineLoading,
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End,
            )
        }

        val actionFooterMode = resolveActionFooterMode(
            role = message.role,
            lastMessage = lastMessage,
            loading = loading,
            hasContent = message.parts.isEmptyUIMessage().not(),
        )
        ChatMessageMessageFooter(
            annotations = message.annotations,
            loading = loading,
            textStyle = textStyle,
            actionFooterMode = actionFooterMode,
            node = node,
            onUpdate = onUpdate,
        )
    }
    if (showActionsSheet) {
        val canReplyMessage = interaction.canReply(message) && interaction.onReplyToMessage != null
        val canReactMessage = interaction.canReact(message) && interaction.onToggleReaction != null
        ChatMessageActionsSheet(
            message = message,
            onEdit = onEdit,
            onDelete = onDelete,
            onShare = onShare,
            onFork = onFork,
            onQuote = onQuote,
            onReplyToMessage = if (canReplyMessage) {
                { interaction.onReplyToMessage?.invoke(message, node.id) }
            } else null,
            canReact = canReactMessage,
            onSelectReaction = if (canReactMessage) {
                { emoji -> interaction.onToggleReaction?.invoke(message, emoji) }
            } else null,
            model = model,
            onSelectAndCopy = {
                showSelectCopySheet = true
            },
            onCopy = {
                context.copyMessageToClipboard(message)
            },
            onRegenerate = onRegenerate,
            isFavorite = isFavorite,
            onToggleFavorite = onToggleFavorite,
            isReadingAloud = interaction.speakingMessageId == message.id.toString(),
            onToggleReadAloud = if (message.role == MessageRole.ASSISTANT && interaction.onToggleReadAloud != null) {
                { interaction.onToggleReadAloud.invoke(message) }
            } else null,
            onSaveToWorkspace = onSaveToWorkspace?.let { callback -> { callback(message) } },
            onDismissRequest = {
                showActionsSheet = false
            }
        )
    }

    if (showSelectCopySheet) {
        ChatMessageCopySheet(
            message = message,
            onDismissRequest = {
                showSelectCopySheet = false
            }
        )
    }
}

// 2026-05-14 caveat: do NOT add new `animateContentSizeIf(loading)` callsites in the
// message render path. We had 5 such callsites stacked 4-5 deep during streaming
// (MessageAnnotations + ChainOfThought card + Surface bubble + Markdown wrapper)
// and the result was a hard-to-pin "streaming feels janky" regression: every 200ms
// accumulator flush kicked off a fresh spring at each layer, none of which had
// time to settle before the next chunk arrived. The remaining callers
// (`loading && lastMessage` guards on the action-button column) are fine — they
// wrap a tiny, low-frequency-changing payload (the action buttons row), not the
// streamed text itself.
internal fun Modifier.animateContentSizeIf(enabled: Boolean): Modifier =
    if (enabled) animateContentSize() else this

@Composable
internal fun rememberChatMessageTextStyle(): TextStyle =
    chatMessageTextStyle(LocalTextStyle.current, LocalSettings.current.displaySetting)

internal fun chatMessageTextStyle(base: TextStyle, display: DisplaySetting): TextStyle =
    base.copy(
        fontSize = 14.sp * display.fontSizeRatio,
        lineHeight = base.lineHeight * display.fontSizeRatio,
        fontFamily = display.chatFontFamily.composeFamily,
    )

internal val ChatFontFamily.composeFamily
    get() = when (this) {
        ChatFontFamily.DEFAULT -> AmberSans
        ChatFontFamily.SERIF -> NotoSerifSC
        ChatFontFamily.MONOSPACE -> JetBrainsMonoFamily
    }
