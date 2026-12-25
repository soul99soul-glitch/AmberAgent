package app.amber.feature.ui.pages.proactive

import app.amber.feature.voice.voiceClip
import app.amber.feature.ui.components.message.VoiceMessageBar
import app.amber.feature.ui.components.message.rememberChatMessageTextStyle
import android.text.format.DateUtils
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ProvideTextStyle
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.amber.agent.R
import app.amber.feature.macgateway.CloudProactiveRepository
import app.amber.feature.macgateway.ProactiveCard
import app.amber.feature.macgateway.ProactiveDetailRequest
import app.amber.feature.macgateway.ProactiveFeedbackAction
import app.amber.feature.proactive.ProactivePixelHelperStore
import app.amber.feature.prompts.AgentSoulStore
import app.amber.feature.subagent.SubAgentPixelSpriteCatalog
import app.amber.feature.ui.components.ui.SubAgentAvatar
import app.amber.feature.ui.pages.chat.LocalChatTheme
import app.amber.feature.ui.theme.LocalAmberTokens
import com.composables.icons.lucide.ChevronRight
import com.composables.icons.lucide.CircleAlert
import com.composables.icons.lucide.CircleCheck
import com.composables.icons.lucide.Clock
import com.composables.icons.lucide.Ellipsis
import com.composables.icons.lucide.EyeOff
import com.composables.icons.lucide.Lucide
import com.composables.icons.lucide.ThumbsDown
import com.composables.icons.lucide.ThumbsUp
import com.composables.icons.lucide.Zap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import org.koin.core.context.GlobalContext

/**
 * Optional opener provided by [app.amber.feature.ui.pages.personalagent.PersonalAgentPage]
 * so tapping a proactive card in the cloud main timeline opens the top-level [ProactiveDetailSheet].
 */
val LocalProactiveCardDetailOpener = compositionLocalOf<((String) -> Unit)?> { null }

enum class ProactiveCardActionKind(val wire: String) {
    ACT("act"),
    SNOOZE("snooze"),
    MUTE("mute"),
}

enum class ProactiveCardUrgency {
    NORMAL,
    URGENT,
    LOW,
}

enum class ProactiveCardFeedbackBadge {
    OPENED,
    REPLIED,
    SNOOZED,
    MUTED,
    DISMISSED,
}

enum class ProactiveCardSourceFallback {
    EXPLICIT,
    WATCHTOWER,
    WEBHOOK,
    PULSE,
    COMMITMENT,
    SNOOZE,
    AGENT,
    RAW_CATEGORY,
}

@Immutable
data class ProactiveCardPresentation(
    val eventId: String,
    val signalId: String,
    val sourceLabel: String,
    val sourceFallback: ProactiveCardSourceFallback,
    val category: String,
    val title: String,
    val body: String,
    val urgency: ProactiveCardUrgency,
    val isUrgent: Boolean,
    val actions: List<ProactiveCardActionKind>,
    val feedbackBadge: ProactiveCardFeedbackBadge?,
    val receivedAtMs: Long,
)

/**
 * Pure value mapper from [ProactiveCard] to [ProactiveCardPresentation].
 * Handles unknown urgency/action values safely and derives fallback source labels from `category`.
 */
object ProactiveCardPresentationMapper {
    fun map(card: ProactiveCard): ProactiveCardPresentation {
        val explicitSource = card.meta.sourceLabel.trim()
        val (resolvedSource, fallbackKind) = if (explicitSource.isNotEmpty()) {
            explicitSource to ProactiveCardSourceFallback.EXPLICIT
        } else {
            fallbackSource(card.meta.category)
        }
        val urgency = parseUrgency(card.meta.urgency)
        return ProactiveCardPresentation(
            eventId = card.eventId,
            signalId = card.signalId,
            sourceLabel = resolvedSource,
            sourceFallback = fallbackKind,
            category = card.meta.category.trim(),
            title = card.meta.title.trim(),
            body = card.text,
            urgency = urgency,
            isUrgent = urgency == ProactiveCardUrgency.URGENT,
            actions = parseActions(card.meta.actions),
            feedbackBadge = parseFeedbackBadge(card.feedbackState),
            receivedAtMs = card.receivedAt,
        )
    }

    fun parseUrgency(raw: String?): ProactiveCardUrgency = when (raw?.trim()?.lowercase()) {
        "urgent", "time-sensitive", "time_sensitive" -> ProactiveCardUrgency.URGENT
        "low", "passive" -> ProactiveCardUrgency.LOW
        else -> ProactiveCardUrgency.NORMAL
    }

    fun parseActions(rawActions: List<String>): List<ProactiveCardActionKind> {
        val seen = LinkedHashSet<ProactiveCardActionKind>()
        for (raw in rawActions) {
            when (raw.trim().lowercase()) {
                ProactiveCardActionKind.ACT.wire -> seen.add(ProactiveCardActionKind.ACT)
                ProactiveCardActionKind.SNOOZE.wire -> seen.add(ProactiveCardActionKind.SNOOZE)
                ProactiveCardActionKind.MUTE.wire -> seen.add(ProactiveCardActionKind.MUTE)
            }
        }
        return seen.toList()
    }

    fun parseFeedbackBadge(feedbackState: String?): ProactiveCardFeedbackBadge? =
        when (ProactiveFeedbackAction.fromWire(feedbackState)) {
            ProactiveFeedbackAction.OPENED -> ProactiveCardFeedbackBadge.OPENED
            ProactiveFeedbackAction.REPLIED -> ProactiveCardFeedbackBadge.REPLIED
            ProactiveFeedbackAction.SNOOZE -> ProactiveCardFeedbackBadge.SNOOZED
            ProactiveFeedbackAction.MUTE_TOPIC -> ProactiveCardFeedbackBadge.MUTED
            ProactiveFeedbackAction.DISMISS -> ProactiveCardFeedbackBadge.DISMISSED
            null -> null
        }

    fun fallbackSource(category: String): Pair<String, ProactiveCardSourceFallback> {
        val normalized = category.trim()
        return when (normalized.lowercase()) {
            "watchtower", "monitor", "web_monitor", "github_release" ->
                "Watchtower" to ProactiveCardSourceFallback.WATCHTOWER
            "webhook", "inbound_webhook" ->
                "Webhook" to ProactiveCardSourceFallback.WEBHOOK
            "pulse", "daily_pulse", "digest", "morning_brief" ->
                "Daily Pulse" to ProactiveCardSourceFallback.PULSE
            "commitment", "followup", "follow_up", "reminder" ->
                "Reminder" to ProactiveCardSourceFallback.COMMITMENT
            "snooze" ->
                "Snoozed" to ProactiveCardSourceFallback.SNOOZE
            "agent", "proactive", "" ->
                "Amber" to ProactiveCardSourceFallback.AGENT
            else ->
                normalized to ProactiveCardSourceFallback.RAW_CATEGORY
        }
    }
}

sealed interface ProactiveCardActionOutcome {
    data class Success(val action: ProactiveCardActionKind) : ProactiveCardActionOutcome
    data class Failure(val action: ProactiveCardActionKind, val detail: String? = null) : ProactiveCardActionOutcome
}

/**
 * Timeline wrapper wired directly from `ChatTimelineItems`.
 * Resolves [CloudProactiveRepository] safely via Koin [GlobalContext] so unit/Robolectric tests
 * without Koin stay crash-free.
 */
@Composable
internal fun TimelineProactiveCardItem(
    card: ProactiveCard,
    conversationId: String,
    modifier: Modifier = Modifier,
) {
    val koin = remember { GlobalContext.getOrNull() }
    val repository = remember(koin) { koin?.getOrNull<CloudProactiveRepository>() }
    val hostDetailOpener = LocalProactiveCardDetailOpener.current
    var localDetailSignalId by remember(card.signalId) { mutableStateOf<String?>(null) }

    ProactiveCardView(
        card = card,
        modifier = modifier,
        maxBodyLines = 6,
        onOpenDetail = { selected ->
            if (hostDetailOpener != null) hostDetailOpener(selected.signalId) else localDetailSignalId = selected.signalId
        },
        onAct = { target ->
            repository?.act(target, conversationId = conversationId) ?: false
        },
        onSnooze = { target ->
            repository?.sendFeedback(
                card = target,
                action = ProactiveFeedbackAction.SNOOZE,
                snoozeMinutes = DEFAULT_SNOOZE_MINUTES,
            ) ?: false
        },
        onMute = { target ->
            repository?.sendFeedback(
                card = target,
                action = ProactiveFeedbackAction.MUTE_TOPIC,
                muteHours = DEFAULT_MUTE_HOURS,
            ) ?: false
        },
        onPositiveReaction = { target ->
            repository?.sendFeedback(
                card = target,
                action = ProactiveFeedbackAction.OPENED,
            ) ?: false
        },
        onNegativeReaction = { target ->
            repository?.sendFeedback(
                card = target,
                action = ProactiveFeedbackAction.DISMISS,
            ) ?: false
        },
    )

    val fallbackSignal = localDetailSignalId
    if (fallbackSignal != null && repository != null) {
        ProactiveDetailSheet(
            request = ProactiveDetailRequest(fallbackSignal, card.gatewayId, card.deviceId, conversationId),
            conversationId = conversationId,
            repository = repository,
            onDismiss = { localDetailSignalId = null },
        )
    }
}

internal fun resolveProactiveActLabel(
    personaName: String?,
    fallbackLabel: String,
    personaTemplate: (String) -> String,
): String {
    val clean = personaName?.trim().orEmpty()
    if (clean.isEmpty() || clean.equals(AgentSoulStore.DEFAULT_DISPLAY_NAME, ignoreCase = true)) {
        return fallbackLabel
    }
    return personaTemplate(clean)
}

@Composable
fun ProactiveCardView(
    card: ProactiveCard,
    modifier: Modifier = Modifier,
    maxBodyLines: Int = 6,
    showDetailHint: Boolean = true,
    mainPersonaName: String? = null,
    onOpenDetail: ((ProactiveCard) -> Unit)? = null,
    onAct: (suspend (ProactiveCard) -> Boolean)? = null,
    onSnooze: (suspend (ProactiveCard) -> Boolean)? = null,
    onMute: (suspend (ProactiveCard) -> Boolean)? = null,
    onPositiveReaction: (suspend (ProactiveCard) -> Boolean)? = null,
    onNegativeReaction: (suspend (ProactiveCard) -> Boolean)? = null,
) {
    val presentation = remember(card) { ProactiveCardPresentationMapper.map(card) }
    val chatTheme = LocalChatTheme.current
    val tokens = LocalAmberTokens.current
    val scheme = MaterialTheme.colorScheme
    val scope = rememberCoroutineScope()
    val helperStore = remember {
        GlobalContext.getOrNull()?.getOrNull<ProactivePixelHelperStore>()
    }
    val soulStore = remember {
        GlobalContext.getOrNull()?.getOrNull<AgentSoulStore>()
    }
    val soulState by (soulStore?.state?.collectAsState() ?: remember { mutableStateOf(null) })
    val resolvedPersonaName = mainPersonaName ?: soulState?.displayName

    val helperBindingKey = remember(card.meta.topicKey, card.meta.category, card.meta.title, card.signalId) {
        ProactivePixelHelperStore.bindingKeyForCard(card)
    }
    val helperBindings by (helperStore?.bindings?.collectAsState() ?: remember { mutableStateOf(emptyMap()) })
    LaunchedEffect(helperStore, helperBindingKey) {
        if (helperStore != null && helperStore.existingBinding(helperBindingKey) == null) {
            helperStore.ensureBinding(helperBindingKey)
        }
    }
    val pixelHelperName = remember(helperBindings, helperBindingKey) {
        helperBindings[helperBindingKey.trim().lowercase()]?.takeIf { it.isNotBlank() }
            ?: SubAgentPixelSpriteCatalog.spriteName("proactive:$helperBindingKey")
    }

    var pendingAction by remember(card.eventId) { mutableStateOf<ProactiveCardActionKind?>(null) }
    var lastOutcome by remember(card.eventId) { mutableStateOf<ProactiveCardActionOutcome?>(null) }
    var selectedReactionEmoji by remember(card.gatewayId, card.deviceId, card.signalId) { mutableStateOf<String?>(null) }
    var reactionPending by remember(card.gatewayId, card.deviceId, card.signalId) { mutableStateOf(false) }
    var reactionFailed by remember(card.gatewayId, card.deviceId, card.signalId) { mutableStateOf(false) }
    var reactionWithdrawnNoteVisible by remember(card.gatewayId, card.deviceId, card.signalId) { mutableStateOf(false) }
    var overflowMenuExpanded by remember(card.eventId) { mutableStateOf(false) }

    fun react(emoji: String, submit: suspend (ProactiveCard) -> Boolean) {
        if (reactionPending) return
        reactionFailed = false
        if (selectedReactionEmoji == emoji) {
            selectedReactionEmoji = null
            reactionWithdrawnNoteVisible = true
            return
        }
        reactionPending = true
        reactionWithdrawnNoteVisible = false
        scope.launch {
            try {
                // Re-selecting after a withdrawal is idempotent on the server by (signalId, action).
                if (submit(card)) selectedReactionEmoji = emoji else reactionFailed = true
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                reactionFailed = true
            } finally {
                reactionPending = false
            }
        }
    }

    val sourceBadgeText = localizedSourceLabel(presentation)
    val cardBackground = if (tokens.isDark) {
        lerp(tokens.surface, tokens.raised, 0.36f)
    } else {
        lerp(tokens.surface, Color(0xFFFAF6EE), 0.48f)
    }
    val borderColor = if (presentation.isUrgent) {
        scheme.error.copy(alpha = 0.48f)
    } else {
        tokens.line.copy(alpha = if (tokens.isDark) 0.9f else 0.85f)
    }
    val helperBadgeBg = if (tokens.isDark) {
        lerp(tokens.raised, tokens.accent, 0.14f)
    } else {
        lerp(Color(0xFFF6EFE2), tokens.accent, 0.06f)
    }

    fun execute(action: ProactiveCardActionKind, handler: (suspend (ProactiveCard) -> Boolean)?) {
        if (pendingAction != null) return
        if (handler == null) {
            lastOutcome = ProactiveCardActionOutcome.Failure(action)
            return
        }
        pendingAction = action
        lastOutcome = null
        scope.launch {
            val outcome = try {
                if (handler(card)) {
                    ProactiveCardActionOutcome.Success(action)
                } else {
                    ProactiveCardActionOutcome.Failure(action)
                }
            } catch (error: Throwable) {
                ProactiveCardActionOutcome.Failure(action, error.message)
            }
            pendingAction = null
            lastOutcome = outcome
        }
    }

    val hasAct = ProactiveCardActionKind.ACT in presentation.actions
    val secondaryActions = remember(presentation.actions) {
        presentation.actions.filter { it != ProactiveCardActionKind.ACT }
    }
    val leadingSecondary = if (!hasAct) secondaryActions.firstOrNull() else null
    val overflowActions = remember(hasAct, secondaryActions) {
        if (hasAct) secondaryActions else secondaryActions.drop(1)
    }
    val hasFooterControls = hasAct ||
        leadingSecondary != null ||
        overflowActions.isNotEmpty() ||
        onPositiveReaction != null ||
        onNegativeReaction != null

    val fallbackActLabel = stringResource(R.string.proactive_card_action_act)
    val actPersonaTemplate = stringResource(R.string.proactive_card_action_act_persona, "%s")
    val actButtonLabel = remember(resolvedPersonaName, fallbackActLabel, actPersonaTemplate) {
        resolveProactiveActLabel(
            personaName = resolvedPersonaName,
            fallbackLabel = fallbackActLabel,
            personaTemplate = { persona -> actPersonaTemplate.replace("%s", persona) },
        )
    }
    val messengerBroughtText = stringResource(R.string.proactive_card_messenger_brought)

    Surface(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(18.dp))
            .testTag("proactive-card-${card.signalId}")
            .then(
                if (onOpenDetail != null) {
                    Modifier.clickable(role = Role.Button) { onOpenDetail(card) }
                } else {
                    Modifier
                },
            ),
        shape = RoundedCornerShape(18.dp),
        color = cardBackground,
        contentColor = tokens.ink,
        border = BorderStroke(if (presentation.isUrgent) 1.dp else 0.75.dp, borderColor),
        tonalElevation = 0.dp,
        shadowElevation = 0.dp,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(9.dp),
        ) {
            // Header: Playful pixel messenger head ("独眼巨人 捎来消息") + subtle category chip + time & chevron
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(
                    modifier = Modifier
                        .size(28.dp)
                        .clip(RoundedCornerShape(9.dp))
                        .background(helperBadgeBg)
                        .border(0.5.dp, tokens.line.copy(alpha = 0.85f), RoundedCornerShape(9.dp)),
                    contentAlignment = Alignment.Center,
                ) {
                    SubAgentAvatar(
                        id = "dq:$pixelHelperName|$helperBindingKey",
                        name = pixelHelperName,
                        avatarSize = 22.dp,
                    )
                }

                Row(
                    modifier = Modifier.weight(1f),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = buildAnnotatedString {
                            withStyle(SpanStyle(fontWeight = FontWeight.SemiBold, color = tokens.ink)) {
                                append(pixelHelperName)
                            }
                            append(' ')
                            withStyle(SpanStyle(fontWeight = FontWeight.Normal, color = tokens.ink3)) {
                                append(messengerBroughtText)
                            }
                        },
                        style = MaterialTheme.typography.labelMedium.copy(fontSize = 12.5.sp),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false),
                    )

                    if (sourceBadgeText.isNotBlank()) {
                        Surface(
                            shape = RoundedCornerShape(6.dp),
                            color = tokens.ink.copy(alpha = if (tokens.isDark) 0.09f else 0.05f),
                            contentColor = tokens.ink3,
                            tonalElevation = 0.dp,
                            shadowElevation = 0.dp,
                        ) {
                            Text(
                                text = sourceBadgeText,
                                style = MaterialTheme.typography.labelSmall.copy(
                                    fontSize = 10.5.sp,
                                    fontWeight = FontWeight.Medium,
                                ),
                                color = tokens.ink3,
                                maxLines = 1,
                                modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                            )
                        }
                    }

                    if (presentation.isUrgent) {
                        Surface(
                            modifier = Modifier.testTag("proactive-card-urgent-badge"),
                            shape = RoundedCornerShape(6.dp),
                            color = scheme.errorContainer,
                            contentColor = scheme.onErrorContainer,
                            border = BorderStroke(0.5.dp, scheme.error.copy(alpha = 0.35f)),
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 5.dp, vertical = 2.dp),
                                horizontalArrangement = Arrangement.spacedBy(2.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Icon(
                                    imageVector = Lucide.Zap,
                                    contentDescription = null,
                                    modifier = Modifier.size(10.dp),
                                )
                                Text(
                                    text = stringResource(R.string.proactive_card_urgent_badge),
                                    style = MaterialTheme.typography.labelSmall.copy(
                                        fontSize = 10.5.sp,
                                        fontWeight = FontWeight.SemiBold,
                                    ),
                                    maxLines = 1,
                                )
                            }
                        }
                    }
                }

                Row(
                    horizontalArrangement = Arrangement.spacedBy(2.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (presentation.receivedAtMs > 0L) {
                        Text(
                            text = formatProactiveRelativeTime(presentation.receivedAtMs),
                            style = MaterialTheme.typography.labelSmall.copy(fontSize = 11.sp),
                            color = tokens.ink4,
                            maxLines = 1,
                        )
                    }
                    if (showDetailHint && onOpenDetail != null) {
                        Icon(
                            imageVector = Lucide.ChevronRight,
                            contentDescription = null,
                            tint = tokens.ink4,
                            modifier = Modifier.size(13.dp),
                        )
                    }
                }
            }

            // Delicate stationery dashed divider separating messenger header from the note body
            val dividerColor = tokens.line.copy(alpha = if (tokens.isDark) 0.72f else 0.80f)
            Canvas(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(1.dp),
            ) {
                drawLine(
                    color = dividerColor,
                    start = Offset(0f, size.height / 2f),
                    end = Offset(size.width, size.height / 2f),
                    strokeWidth = size.height,
                    pathEffect = PathEffect.dashPathEffect(floatArrayOf(7f, 6f), 0f),
                )
            }

            // Note body block
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(5.dp),
            ) {
                if (presentation.title.isNotEmpty()) {
                    Text(
                        text = presentation.title,
                        style = MaterialTheme.typography.titleMedium.copy(
                            fontSize = 15.sp,
                            lineHeight = 21.sp,
                            fontWeight = FontWeight.SemiBold,
                        ),
                        color = tokens.ink,
                    )
                }

                card.meta.anchorMessageId?.let { anchor ->
                    val owner = card.ownerConversationId
                    val preview by androidx.compose.runtime.produceState<String?>(null, owner, anchor, card.gatewayId) {
                        val repo = GlobalContext.getOrNull()?.getOrNull<app.amber.core.repository.ConversationRepository>()
                            ?: return@produceState
                        val id = owner?.let { kotlin.uuid.Uuid.parseOrNull(it) } ?: return@produceState
                        val message = try {
                            val node = repo.findNodeIdContainingMessage(id, anchor) ?: return@produceState
                            repo.selectedSyncMessage(id, node) ?: return@produceState
                        } catch (cancelled: kotlinx.coroutines.CancellationException) {
                            throw cancelled
                        } catch (_: Exception) {
                            return@produceState
                        }
                        if (message.id.toString() == anchor && message.role == app.amber.ai.core.MessageRole.USER &&
                            message.originGatewayId == null && message.syncOrigin == null
                        ) value = app.amber.core.context.ContextFactRedaction.redact(message.toText()).trim().take(96)
                    }
                    if (!preview.isNullOrBlank()) Text("「$preview」", style = MaterialTheme.typography.bodySmall,
                        color = tokens.ink2, maxLines = 2, overflow = TextOverflow.Ellipsis)
                }
                val audio = card.meta.localVoice
                val clip = audio?.voiceClip()
                if (audio != null && clip != null) {
                    ProvideTextStyle(rememberChatMessageTextStyle()) {
                        VoiceMessageBar(audio, clip)
                    }
                }
                if (presentation.body.isNotBlank() && (clip == null || !card.meta.hideVoiceBody)) {
                    Text(
                        text = presentation.body,
                        style = MaterialTheme.typography.bodyMedium.copy(
                            fontSize = 13.5.sp,
                            lineHeight = 20.sp,
                        ),
                        color = tokens.ink2,
                        maxLines = maxBodyLines,
                        overflow = if (maxBodyLines == Int.MAX_VALUE) TextOverflow.Clip else TextOverflow.Ellipsis,
                    )
                }
            }

            // Execution outcome or persisted feedback status
            ProactiveCardStatusBanner(
                outcome = lastOutcome,
                persistedBadge = presentation.feedbackBadge,
            )

            // Compact single-row footer: primary persona CTA on the left, lightweight linear tools on the right
            if (hasFooterControls) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 2.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (hasAct) {
                        val isRunning = pendingAction == ProactiveCardActionKind.ACT
                        val enabled = pendingAction == null
                        Surface(
                            modifier = Modifier
                                .height(34.dp)
                                .clip(RoundedCornerShape(999.dp))
                                .testTag("proactive-card-action-act")
                                .clickable(enabled = enabled, role = Role.Button) {
                                    execute(ProactiveCardActionKind.ACT, onAct)
                                },
                            shape = RoundedCornerShape(999.dp),
                            color = if (enabled) tokens.accent else tokens.accent.copy(alpha = 0.55f),
                            contentColor = tokens.accentInk,
                            tonalElevation = 0.dp,
                            shadowElevation = 0.dp,
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 14.dp),
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                if (isRunning) {
                                    CircularProgressIndicator(
                                        modifier = Modifier.size(12.dp),
                                        strokeWidth = 1.8.dp,
                                        color = tokens.accentInk,
                                    )
                                }
                                Text(
                                    text = actButtonLabel,
                                    style = MaterialTheme.typography.labelMedium.copy(
                                        fontSize = 12.5.sp,
                                        fontWeight = FontWeight.Medium,
                                    ),
                                    color = tokens.accentInk,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                    } else if (leadingSecondary != null) {
                        val isRunning = pendingAction == leadingSecondary
                        val enabled = pendingAction == null
                        val (labelRes, icon, tag, handler) = when (leadingSecondary) {
                            ProactiveCardActionKind.SNOOZE -> QuadActionSpec(
                                labelRes = R.string.proactive_card_action_snooze,
                                icon = Lucide.Clock,
                                tag = "proactive-card-action-snooze",
                                handler = onSnooze,
                            )
                            ProactiveCardActionKind.MUTE -> QuadActionSpec(
                                labelRes = R.string.proactive_card_action_mute,
                                icon = Lucide.EyeOff,
                                tag = "proactive-card-action-mute",
                                handler = onMute,
                            )
                            ProactiveCardActionKind.ACT -> QuadActionSpec(
                                labelRes = R.string.proactive_card_action_act,
                                icon = Lucide.Zap,
                                tag = "proactive-card-action-act",
                                handler = onAct,
                            )
                        }
                        Surface(
                            modifier = Modifier
                                .height(32.dp)
                                .clip(RoundedCornerShape(999.dp))
                                .testTag(tag)
                                .clickable(enabled = enabled, role = Role.Button) {
                                    execute(leadingSecondary, handler)
                                },
                            shape = RoundedCornerShape(999.dp),
                            color = tokens.surface,
                            contentColor = tokens.ink2,
                            border = BorderStroke(0.75.dp, tokens.line),
                            tonalElevation = 0.dp,
                            shadowElevation = 0.dp,
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 12.dp),
                                horizontalArrangement = Arrangement.spacedBy(5.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                if (isRunning) {
                                    CircularProgressIndicator(
                                        modifier = Modifier.size(12.dp),
                                        strokeWidth = 1.8.dp,
                                        color = tokens.ink2,
                                    )
                                } else {
                                    Icon(
                                        imageVector = icon,
                                        contentDescription = null,
                                        tint = tokens.ink3,
                                        modifier = Modifier.size(13.dp),
                                    )
                                }
                                Text(
                                    text = stringResource(labelRes),
                                    style = MaterialTheme.typography.labelMedium.copy(
                                        fontSize = 12.sp,
                                        fontWeight = FontWeight.Medium,
                                    ),
                                    color = tokens.ink2,
                                    maxLines = 1,
                                )
                            }
                        }
                    }

                    Spacer(modifier = Modifier.weight(1f))

                    Row(
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        val thumbsUpA11y = stringResource(R.string.proactive_reaction_positive_a11y)
                        val thumbsDownA11y = stringResource(R.string.proactive_reaction_negative_a11y)

                        if (onPositiveReaction != null) {
                            val selected = selectedReactionEmoji == "👍"
                            Box(
                                modifier = Modifier
                                    .size(32.dp)
                                    .clip(CircleShape)
                                    .background(
                                        if (selected) {
                                            tokens.accent.copy(alpha = if (tokens.isDark) 0.22f else 0.12f)
                                        } else {
                                            Color.Transparent
                                        },
                                    )
                                    .then(
                                        if (selected) {
                                            Modifier.border(
                                                width = 0.75.dp,
                                                color = tokens.accent.copy(alpha = 0.35f),
                                                shape = CircleShape,
                                            )
                                        } else {
                                            Modifier
                                        },
                                    )
                                    .semantics { contentDescription = thumbsUpA11y }
                                    .testTag("proactive-card-react-up")
                                    .clickable(enabled = !reactionPending, role = Role.Button) {
                                        react("👍", onPositiveReaction)
                                    },
                                contentAlignment = Alignment.Center,
                            ) {
                                Icon(
                                    imageVector = Lucide.ThumbsUp,
                                    contentDescription = null,
                                    tint = if (selected) tokens.accent else tokens.ink3,
                                    modifier = Modifier.size(15.dp),
                                )
                            }
                        }

                        if (onNegativeReaction != null) {
                            val selected = selectedReactionEmoji == "👎"
                            Box(
                                modifier = Modifier
                                    .size(32.dp)
                                    .clip(CircleShape)
                                    .background(
                                        if (selected) {
                                            scheme.errorContainer.copy(alpha = 0.85f)
                                        } else {
                                            Color.Transparent
                                        },
                                    )
                                    .then(
                                        if (selected) {
                                            Modifier.border(
                                                width = 0.75.dp,
                                                color = scheme.error.copy(alpha = 0.38f),
                                                shape = CircleShape,
                                            )
                                        } else {
                                            Modifier
                                        },
                                    )
                                    .semantics { contentDescription = thumbsDownA11y }
                                    .testTag("proactive-card-react-down")
                                    .clickable(enabled = !reactionPending, role = Role.Button) {
                                        react("👎", onNegativeReaction)
                                    },
                                contentAlignment = Alignment.Center,
                            ) {
                                Icon(
                                    imageVector = Lucide.ThumbsDown,
                                    contentDescription = null,
                                    tint = if (selected) scheme.error else tokens.ink3,
                                    modifier = Modifier.size(15.dp),
                                )
                            }
                        }

                        if (overflowActions.isNotEmpty()) {
                            val moreA11y = stringResource(R.string.proactive_card_more_actions_a11y)
                            val overflowRunning = pendingAction in overflowActions
                            Box {
                                Box(
                                    modifier = Modifier
                                        .size(32.dp)
                                        .clip(CircleShape)
                                        .semantics { contentDescription = moreA11y }
                                        .testTag("proactive-card-more-actions")
                                        .clickable(enabled = pendingAction == null, role = Role.Button) {
                                            overflowMenuExpanded = true
                                        },
                                    contentAlignment = Alignment.Center,
                                ) {
                                    if (overflowRunning) {
                                        CircularProgressIndicator(
                                            modifier = Modifier.size(13.dp),
                                            strokeWidth = 1.8.dp,
                                            color = tokens.ink3,
                                        )
                                    } else {
                                        Icon(
                                            imageVector = Lucide.Ellipsis,
                                            contentDescription = null,
                                            tint = tokens.ink3,
                                            modifier = Modifier.size(16.dp),
                                        )
                                    }
                                }

                                DropdownMenu(
                                    expanded = overflowMenuExpanded,
                                    onDismissRequest = { overflowMenuExpanded = false },
                                    containerColor = tokens.raised,
                                ) {
                                    overflowActions.forEach { action ->
                                        when (action) {
                                            ProactiveCardActionKind.SNOOZE -> {
                                                DropdownMenuItem(
                                                    modifier = Modifier.testTag("proactive-card-action-snooze"),
                                                    text = {
                                                        Text(
                                                            text = stringResource(R.string.proactive_card_action_snooze),
                                                            style = MaterialTheme.typography.bodyMedium,
                                                            color = tokens.ink,
                                                        )
                                                    },
                                                    leadingIcon = {
                                                        Icon(
                                                            imageVector = Lucide.Clock,
                                                            contentDescription = null,
                                                            tint = tokens.ink2,
                                                            modifier = Modifier.size(15.dp),
                                                        )
                                                    },
                                                    enabled = pendingAction == null,
                                                    onClick = {
                                                        overflowMenuExpanded = false
                                                        execute(ProactiveCardActionKind.SNOOZE, onSnooze)
                                                    },
                                                )
                                            }

                                            ProactiveCardActionKind.MUTE -> {
                                                DropdownMenuItem(
                                                    modifier = Modifier.testTag("proactive-card-action-mute"),
                                                    text = {
                                                        Text(
                                                            text = stringResource(R.string.proactive_card_action_mute),
                                                            style = MaterialTheme.typography.bodyMedium,
                                                            color = tokens.ink,
                                                        )
                                                    },
                                                    leadingIcon = {
                                                        Icon(
                                                            imageVector = Lucide.EyeOff,
                                                            contentDescription = null,
                                                            tint = tokens.ink2,
                                                            modifier = Modifier.size(15.dp),
                                                        )
                                                    },
                                                    enabled = pendingAction == null,
                                                    onClick = {
                                                        overflowMenuExpanded = false
                                                        execute(ProactiveCardActionKind.MUTE, onMute)
                                                    },
                                                )
                                            }

                                            ProactiveCardActionKind.ACT -> Unit
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }

            if (reactionFailed) {
                Text(
                    text = stringResource(R.string.chat_reaction_failed),
                    style = MaterialTheme.typography.labelSmall,
                    color = scheme.error,
                )
            }
            if (reactionWithdrawnNoteVisible) {
                Text(
                    text = stringResource(R.string.proactive_reaction_withdrawn_note),
                    style = MaterialTheme.typography.labelSmall,
                    color = tokens.ink3,
                    modifier = Modifier.testTag("proactive-card-react-withdrawn-note"),
                )
            }
        }
    }
}

private data class QuadActionSpec(
    val labelRes: Int,
    val icon: androidx.compose.ui.graphics.vector.ImageVector,
    val tag: String,
    val handler: (suspend (ProactiveCard) -> Boolean)?,
)

@Composable
private fun ProactiveCardStatusBanner(
    outcome: ProactiveCardActionOutcome?,
    persistedBadge: ProactiveCardFeedbackBadge?,
) {
    val scheme = MaterialTheme.colorScheme
    val chatTheme = LocalChatTheme.current
    when (outcome) {
        is ProactiveCardActionOutcome.Failure -> {
            Surface(
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("proactive-card-status-error"),
                shape = RoundedCornerShape(10.dp),
                color = scheme.errorContainer,
                contentColor = scheme.onErrorContainer,
                border = BorderStroke(1.dp, scheme.error.copy(alpha = 0.35f)),
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(
                        imageVector = Lucide.CircleAlert,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp),
                    )
                    Text(
                        text = outcome.detail?.takeIf { it.isNotBlank() }
                            ?: stringResource(R.string.proactive_card_action_failed),
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            }
        }

        is ProactiveCardActionOutcome.Success -> {
            val textRes = when (outcome.action) {
                ProactiveCardActionKind.ACT -> R.string.proactive_card_status_act_sent
                ProactiveCardActionKind.SNOOZE -> R.string.proactive_card_status_snoozed
                ProactiveCardActionKind.MUTE -> R.string.proactive_card_status_muted
            }
            Surface(
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("proactive-card-status-success"),
                shape = RoundedCornerShape(10.dp),
                color = scheme.primaryContainer.copy(alpha = 0.65f),
                contentColor = scheme.onPrimaryContainer,
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(
                        imageVector = Lucide.CircleCheck,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp),
                    )
                    Text(
                        text = stringResource(textRes),
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            }
        }

        null -> {
            val badgeRes = when (persistedBadge) {
                ProactiveCardFeedbackBadge.REPLIED -> R.string.proactive_card_status_act_sent
                ProactiveCardFeedbackBadge.SNOOZED -> R.string.proactive_card_status_snoozed
                ProactiveCardFeedbackBadge.MUTED -> R.string.proactive_card_status_muted
                ProactiveCardFeedbackBadge.DISMISSED -> R.string.proactive_card_status_dismissed
                ProactiveCardFeedbackBadge.OPENED, null -> null
            }
            if (badgeRes != null) {
                Surface(
                    shape = RoundedCornerShape(8.dp),
                    color = chatTheme.accentTint.copy(alpha = 0.6f),
                    contentColor = chatTheme.inkSoft,
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(
                            imageVector = Lucide.CircleCheck,
                            contentDescription = null,
                            modifier = Modifier.size(14.dp),
                            tint = chatTheme.accent,
                        )
                        Text(
                            text = stringResource(badgeRes),
                            style = MaterialTheme.typography.labelMedium,
                        )
                    }
                }
            }
        }
    }
}

@Composable
internal fun localizedSourceLabel(presentation: ProactiveCardPresentation): String =
    when (presentation.sourceFallback) {
        ProactiveCardSourceFallback.EXPLICIT,
        ProactiveCardSourceFallback.RAW_CATEGORY,
        -> presentation.sourceLabel
        ProactiveCardSourceFallback.WATCHTOWER -> stringResource(R.string.proactive_card_source_watchtower)
        ProactiveCardSourceFallback.WEBHOOK -> stringResource(R.string.proactive_card_source_webhook)
        ProactiveCardSourceFallback.PULSE -> stringResource(R.string.proactive_card_source_pulse)
        ProactiveCardSourceFallback.COMMITMENT -> stringResource(R.string.proactive_card_source_commitment)
        ProactiveCardSourceFallback.SNOOZE -> stringResource(R.string.proactive_card_source_snooze)
        ProactiveCardSourceFallback.AGENT -> stringResource(R.string.proactive_card_source_agent)
    }

@Composable
internal fun formatProactiveRelativeTime(epochMs: Long): String {
    val now = System.currentTimeMillis()
    val clamped = minOf(epochMs, now)
    if (now - clamped < DateUtils.MINUTE_IN_MILLIS) {
        return stringResource(R.string.workspace_time_just_now)
    }
    return DateUtils.getRelativeTimeSpanString(clamped, now, DateUtils.MINUTE_IN_MILLIS).toString()
}

internal const val DEFAULT_SNOOZE_MINUTES = 60
internal const val DEFAULT_MUTE_HOURS = 168
