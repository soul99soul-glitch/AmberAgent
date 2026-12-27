package app.amber.feature.ui.components.message

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import app.amber.feature.ui.pages.personalagent.SpecialistBotAvatar
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.zIndex
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.amber.agent.R
import app.amber.ai.core.MessageRole
import app.amber.ai.ui.MESSAGE_REACTION_ACTOR_AGENT
import app.amber.ai.ui.MESSAGE_REACTION_ACTOR_USER
import app.amber.ai.ui.MessageReactionState
import app.amber.ai.ui.MessageReplyTo
import app.amber.ai.ui.UIMessage
import app.amber.feature.prompts.AgentPersonaAvatarStore
import app.amber.feature.ui.components.ui.workspaceColors
import app.amber.feature.ui.pages.chat.ChatReplyDraft
import app.amber.feature.ui.pages.chat.LocalChatTheme
import app.amber.feature.ui.pages.chat.LocalPersonalAgentStage
import app.amber.feature.ui.pages.chat.bubbleReactionChoices
import app.amber.feature.ui.theme.LocalAmberTokens
import coil3.compose.AsyncImage
import com.composables.icons.lucide.CornerUpLeft
import com.composables.icons.lucide.Lucide
import com.composables.icons.lucide.X
import org.koin.core.context.GlobalContext
import kotlin.uuid.Uuid

/**
 * Host-provided hooks for structured quote replies and bubble emoji reactions so both
 * standard [ChatMessage] and virtualized [ChatMessageVirtualItemContent] stay in sync.
 */
@Immutable
data class ChatMessageInteractionCallbacks(
    val canReply: (UIMessage) -> Boolean = { false },
    val canReact: (UIMessage) -> Boolean = { false },
    val onReplyToMessage: ((UIMessage, Uuid) -> Unit)? = null,
    val onToggleReaction: ((UIMessage, String) -> Unit)? = null,
    /**
     * Returns `true` if the target message is loaded in the current timeline window and was
     * scrolled/highlighted; returns `false` when not loaded so the card expands in-place.
     */
    val onTapReplyReference: ((MessageReplyTo) -> Boolean)? = null,
    /** Keys of newly arriving visible reactions (`"<canonicalKey>|<actor>|<seq>"`). Empty on replay. */
    val animatedReactionKeys: Set<String> = emptySet(),
    /** Currently read-aloud message ID, if any. */
    val speakingMessageId: String? = null,
    /** Toggle read-aloud / stop for an assistant message. */
    val onToggleReadAloud: ((UIMessage) -> Unit)? = null,
) {
    companion object {
        val None = ChatMessageInteractionCallbacks()
    }
}

val LocalChatMessageInteraction = compositionLocalOf { ChatMessageInteractionCallbacks.None }

/**
 * Compact quote card rendered at the top of a message bubble when `message.replyTo != null`.
 *
 * - Tapping a loaded target jumps and highlights it.
 * - Tapping an unloaded target expands the authorized short preview in-place (never triggers
 *   full pagination).
 * - Deleted / revoked targets render `"原消息不可用"` and never show a cached preview.
 */
@Composable
internal fun ChatMessageReplyCard(
    replyTo: MessageReplyTo,
    onTapReference: ((MessageReplyTo) -> Boolean)?,
    modifier: Modifier = Modifier,
) {
    val chatTheme = LocalChatTheme.current
    var expandedInPlace by remember(replyTo.conversationId, replyTo.originLedgerId, replyTo.eventId, replyTo.unavailable) {
        mutableStateOf(false)
    }
    val roleLabel = when (replyTo.role.trim().lowercase()) {
        "user" -> stringResource(R.string.chat_reply_role_user)
        else -> stringResource(R.string.chat_reply_role_assistant)
    }
    val unavailableText = stringResource(R.string.chat_reply_unavailable)
    val cardDescription = if (replyTo.unavailable) {
        unavailableText
    } else {
        stringResource(R.string.chat_reply_card_a11y, roleLabel, replyTo.preview)
    }

    Surface(
        modifier = modifier
            .testTag("chat-reply-card-${replyTo.eventId}")
            .semantics { contentDescription = cardDescription }
            .then(
                if (!replyTo.unavailable) {
                    Modifier.clickable(role = Role.Button) {
                        val jumped = onTapReference?.invoke(replyTo) == true
                        if (!jumped) {
                            expandedInPlace = !expandedInPlace
                        }
                    }
                } else {
                    Modifier
                },
            ),
        shape = RoundedCornerShape(10.dp),
        color = chatTheme.surface.copy(alpha = 0.72f),
        contentColor = chatTheme.inkSoft,
        border = BorderStroke(0.8.dp, chatTheme.surfaceEdge),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                modifier = Modifier
                    .width(2.5.dp)
                    .heightIn(min = 24.dp)
                    .background(
                        color = if (replyTo.unavailable) chatTheme.inkSoft.copy(alpha = 0.3f) else chatTheme.accent,
                        shape = RoundedCornerShape(999.dp),
                    ),
            )
            Column(
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                if (replyTo.unavailable) {
                    Text(
                        text = unavailableText,
                        style = MaterialTheme.typography.labelMedium,
                        color = chatTheme.inkSoft.copy(alpha = 0.75f),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                } else {
                    Text(
                        text = roleLabel,
                        style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Medium),
                        color = chatTheme.accent,
                        maxLines = 1,
                    )
                    Text(
                        text = replyTo.preview.ifBlank { unavailableText },
                        style = MaterialTheme.typography.bodySmall,
                        color = chatTheme.inkSoft,
                        maxLines = if (expandedInPlace) 4 else 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (expandedInPlace) {
                        Text(
                            text = stringResource(R.string.chat_reply_unloaded_preview_hint),
                            style = MaterialTheme.typography.labelSmall,
                            color = chatTheme.inkSoft.copy(alpha = 0.65f),
                            maxLines = 1,
                        )
                    }
                }
            }
        }
    }
}

internal data class ReactionBadgeGroup(
    val emoji: String,
    val hasUser: Boolean,
    val hasAgent: Boolean,
    val count: Int,
    val animationKeys: List<String>,
)

internal fun groupMessageReactions(
    reactions: Map<String, MessageReactionState>,
    canonicalTargetKey: String?,
): List<ReactionBadgeGroup> {
    if (reactions.isEmpty()) return emptyList()
    val byEmoji = LinkedHashMap<String, MutableList<Pair<String, MessageReactionState>>>()
    reactions.entries.forEach { (actor, state) ->
        val emoji = state.emoji.trim()
        if (emoji.isEmpty()) return@forEach
        byEmoji.getOrPut(emoji) { mutableListOf() }.add(actor to state)
    }
    return byEmoji.map { (emoji, items) ->
        val hasUser = items.any { it.first == MESSAGE_REACTION_ACTOR_USER }
        val hasAgent = items.any { it.first == MESSAGE_REACTION_ACTOR_AGENT }
        val animKeys = if (canonicalTargetKey != null) {
            items.map { (actor, state) -> "$canonicalTargetKey|$actor|${state.seq}" }
        } else {
            emptyList()
        }
        ReactionBadgeGroup(
            emoji = emoji,
            hasUser = hasUser,
            hasAgent = hasAgent,
            count = items.size,
            animationKeys = animKeys,
        )
    }
}

/**
 * Compact reaction chips rendered below a message bubble.
 *
 * Plays a light entrance animation ONLY when a chip's key is in [animatedReactionKeys]
 * (freshly arrived visible events). Historical replay renders immediately without motion.
 */
@Composable
internal fun ChatMessageReactionRow(
    message: UIMessage,
    canToggle: Boolean,
    onToggleEmoji: ((String) -> Unit)?,
    animatedReactionKeys: Set<String>,
    horizontalArrangement: Arrangement.Horizontal,
    modifier: Modifier = Modifier,
    overlappingBubble: Boolean = false,
) {
    val groups = remember(message.reactions, message.originRef) {
        groupMessageReactions(message.reactions, message.originRef?.canonicalKey())
    }
    if (groups.isEmpty()) return
    val chatTheme = LocalChatTheme.current
    val amberTokens = LocalAmberTokens.current
    val isUserBubble = message.role == MessageRole.USER
    val overlapDp = if (overlappingBubble) {
        if (isUserBubble) 12.dp else 14.dp
    } else {
        0.dp
    }
    val cornerInsetModifier = if (overlappingBubble) {
        if (isUserBubble) Modifier.padding(end = 10.dp) else Modifier.padding(start = 10.dp)
    } else {
        Modifier
    }
    val overlapModifier = if (overlapDp > 0.dp) {
        Modifier
            .zIndex(2f)
            .layout { measurable, constraints ->
                val placeable = measurable.measure(constraints)
                val overlapPx = overlapDp.roundToPx().coerceAtMost(placeable.height)
                layout(placeable.width, (placeable.height - overlapPx).coerceAtLeast(0)) {
                    placeable.placeRelative(0, -overlapPx)
                }
            }
    } else {
        Modifier
    }

    FlowRow(
        modifier = modifier
            .then(overlapModifier)
            .fillMaxWidth()
            .then(cornerInsetModifier)
            .testTag("chat-reaction-row-${message.id}"),
        horizontalArrangement = horizontalArrangement,
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        groups.forEach { group ->
            val shouldAnimate = group.animationKeys.any { it in animatedReactionKeys }
            val alpha = remember(group.emoji, shouldAnimate) { Animatable(if (shouldAnimate) 0f else 1f) }
            val scale = remember(group.emoji, shouldAnimate) { Animatable(if (shouldAnimate) 0.86f else 1f) }
            LaunchedEffect(group.emoji, shouldAnimate) {
                if (shouldAnimate) {
                    alpha.animateTo(1f, tween(durationMillis = 180))
                    scale.animateTo(1f, tween(durationMillis = 180))
                }
            }
            val a11yDescription = when {
                group.hasUser && group.hasAgent ->
                    stringResource(R.string.chat_reaction_a11y_both, group.emoji)
                group.hasAgent ->
                    stringResource(R.string.chat_reaction_a11y_agent, group.emoji)
                else ->
                    stringResource(R.string.chat_reaction_a11y_user, group.emoji)
            }
            val borderColor = if (group.hasUser) {
                chatTheme.accent.copy(alpha = 0.55f)
            } else {
                chatTheme.surfaceEdge
            }
            val containerColor = if (group.hasUser) {
                chatTheme.accentTint.copy(alpha = 0.92f)
            } else {
                chatTheme.surface
            }

            Surface(
                modifier = Modifier
                    .padding(end = if (isUserBubble) 0.dp else 6.dp, start = if (isUserBubble) 6.dp else 0.dp)
                    .graphicsLayer {
                        this.alpha = alpha.value
                        scaleX = scale.value
                        scaleY = scale.value
                    }
                    .then(
                        if (overlappingBubble) {
                            Modifier.border(1.5.dp, amberTokens.bg, CircleShape)
                        } else {
                            Modifier
                        },
                    )
                    .semantics { contentDescription = a11yDescription }
                    .testTag("chat-reaction-badge-${group.emoji}")
                    .then(
                        if (canToggle && onToggleEmoji != null && group.emoji in message.bubbleReactionChoices()) {
                            Modifier.clickable(role = Role.Button) { onToggleEmoji(group.emoji) }
                        } else {
                            Modifier
                        },
                    ),
                shape = RoundedCornerShape(999.dp),
                color = containerColor,
                contentColor = chatTheme.ink,
                shadowElevation = if (overlappingBubble && !amberTokens.isDark) 2.dp else 0.dp,
                border = BorderStroke(
                    width = if (overlappingBubble) 0.75.dp else 0.8.dp,
                    color = borderColor,
                ),
            ) {
                Row(
                    modifier = Modifier.padding(
                        start = 7.dp,
                        end = if (group.hasAgent && group.count <= 1) 5.dp else 7.dp,
                        top = 2.5.dp,
                        bottom = 2.5.dp,
                    ),
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = group.emoji,
                        fontSize = 13.sp,
                    )
                    if (group.hasAgent) {
                        AgentReactionMiniAvatar(size = 16.dp)
                    }
                    if (group.count > 1) {
                        Text(
                            text = group.count.toString(),
                            style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Medium),
                            color = if (group.hasUser) chatTheme.accent else chatTheme.inkSoft,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun AgentReactionMiniAvatar(
    size: Dp,
    modifier: Modifier = Modifier,
) {
    val bot = LocalPersonalAgentStage.current?.activeSpecialistBot
    val avatarBytes = if (bot == null) {
        val avatarStore = remember { GlobalContext.getOrNull()?.getOrNull<AgentPersonaAvatarStore>() }
        avatarStore?.avatar?.collectAsStateWithLifecycle()?.value
    } else null
    val chatTheme = LocalChatTheme.current
    Box(
        modifier = modifier
            .size(size)
            .clip(CircleShape)
            .background(chatTheme.accentTint)
            .border(0.5.dp, chatTheme.surfaceEdge.copy(alpha = 0.7f), CircleShape),
        contentAlignment = Alignment.Center,
    ) {
        if (bot != null) {
            SpecialistBotAvatar(bot.avatarPath, bot.avatarEmoji, size, 9.sp)
        } else if (avatarBytes != null) {
            AsyncImage(
                model = avatarBytes,
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier.size(size),
            )
        } else {
            Text(
                text = "A",
                fontSize = 9.sp,
                fontWeight = FontWeight.SemiBold,
                color = chatTheme.accent,
            )
        }
    }
}

/**
 * Compact horizontal emoji reaction picker placed inside [ChatMessageActionsSheet].
 */
@Composable
internal fun ChatMessageReactionPickerBar(
    choices: List<String>,
    currentUserEmoji: String?,
    onSelectEmoji: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val workspace = workspaceColors()
    Surface(
        modifier = modifier
            .fillMaxWidth()
            .testTag("chat-reaction-picker-bar"),
        shape = RoundedCornerShape(10.dp),
        color = workspace.paper,
        border = BorderStroke(1.dp, workspace.hairline),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.SpaceEvenly,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            choices.forEach { emoji ->
                val selected = currentUserEmoji == emoji
                val description = if (selected) {
                    stringResource(R.string.chat_reaction_withdraw_a11y, emoji)
                } else {
                    stringResource(R.string.chat_reaction_add_a11y, emoji)
                }
                Surface(
                    modifier = Modifier
                        .defaultMinSize(minWidth = 48.dp, minHeight = 44.dp)
                        .semantics { contentDescription = description }
                        .testTag("chat-reaction-pick-$emoji")
                        .clickable(role = Role.Button) { onSelectEmoji(emoji) },
                    shape = RoundedCornerShape(999.dp),
                    color = if (selected) {
                        MaterialTheme.colorScheme.primaryContainer
                    } else {
                        workspace.row
                    },
                    border = BorderStroke(
                        width = if (selected) 1.2.dp else 0.6.dp,
                        color = if (selected) MaterialTheme.colorScheme.primary else workspace.hairline,
                    ),
                ) {
                    Box(
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(text = emoji, fontSize = 20.sp)
                    }
                }
            }
        }
    }
}

/**
 * Cancellable quote-reply draft bar rendered above [app.amber.feature.ui.components.ai.ChatInput].
 */
@Composable
internal fun ChatReplyDraftBar(
    draft: ChatReplyDraft,
    warningText: String?,
    onCancel: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val chatTheme = LocalChatTheme.current
    val roleLabel = when (draft.replyTo.role.trim().lowercase()) {
        "user" -> stringResource(R.string.chat_reply_role_user)
        else -> stringResource(R.string.chat_reply_role_assistant)
    }
    Surface(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 4.dp)
            .testTag("chat-reply-draft-bar"),
        shape = RoundedCornerShape(12.dp),
        color = chatTheme.surface,
        contentColor = chatTheme.ink,
        border = BorderStroke(
            width = 1.dp,
            color = if (warningText != null) MaterialTheme.colorScheme.error.copy(alpha = 0.55f) else chatTheme.surfaceEdge,
        ),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 10.dp, end = 4.dp, top = 6.dp, bottom = 6.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                imageVector = Lucide.CornerUpLeft,
                contentDescription = null,
                tint = chatTheme.accent,
                modifier = Modifier.size(15.dp),
            )
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(
                    text = stringResource(R.string.chat_reply_draft_title, roleLabel),
                    style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
                    color = chatTheme.accent,
                    maxLines = 1,
                )
                Text(
                    text = draft.replyTo.preview.ifBlank { stringResource(R.string.chat_reply_unavailable) },
                    style = MaterialTheme.typography.bodySmall,
                    color = chatTheme.inkSoft,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (!warningText.isNullOrBlank()) {
                    Text(
                        text = warningText,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            }
            IconButton(
                onClick = onCancel,
                modifier = Modifier
                    .defaultMinSize(minWidth = 40.dp, minHeight = 40.dp)
                    .testTag("chat-reply-draft-cancel"),
            ) {
                Icon(
                    imageVector = Lucide.X,
                    contentDescription = stringResource(R.string.chat_reply_cancel_a11y),
                    tint = chatTheme.inkSoft,
                    modifier = Modifier.size(16.dp),
                )
            }
        }
    }
}
