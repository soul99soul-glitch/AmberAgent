package app.amber.feature.ui.pages.personalagent

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.staggeredgrid.LazyVerticalStaggeredGrid
import androidx.compose.foundation.lazy.staggeredgrid.StaggeredGridCells
import androidx.compose.foundation.lazy.staggeredgrid.StaggeredGridItemSpan
import androidx.compose.foundation.lazy.staggeredgrid.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.amber.agent.R
import app.amber.feature.bot.SpecialistBot
import app.amber.feature.bot.SpecialistBotStore
import app.amber.feature.macgateway.ProactiveCard
import app.amber.feature.notes.AgentNoteSourceKind
import app.amber.feature.notes.AgentNotesState
import app.amber.feature.prompts.AgentSoulStore
import app.amber.feature.ui.theme.AmberTokens
import app.amber.feature.ui.theme.LocalAmberTokens
import app.amber.feature.ui.theme.LocalAmberType
import com.composables.icons.lucide.Lucide
import com.composables.icons.lucide.MessageCircle
import com.composables.icons.lucide.Pin
import com.composables.icons.lucide.Sparkles
import kotlin.math.abs
import kotlin.uuid.Uuid

internal data class NotesWallEntry(
    val id: String,
    val rawId: String,
    val isCloudCard: Boolean,
    val authorBotId: String? = null,
    val authorName: String,
    val authorAvatarEmoji: String? = null,
    val isMainPersona: Boolean = true,
    val title: String,
    val body: String,
    val createdAtMs: Long = 0L,
    val conversationId: String? = null,
    val pinned: Boolean = false,
    val read: Boolean = false,
    val sourceKind: AgentNoteSourceKind = AgentNoteSourceKind.BOT_NOTE,
    val cloudCard: ProactiveCard? = null,
)

internal data class NotesWallProjection(
    val focusNote: NotesWallEntry? = null,
    val gridNotes: List<NotesWallEntry> = emptyList(),
    val unreadCount: Int = 0,
) {
    val isEmpty: Boolean
        get() = focusNote == null && gridNotes.isEmpty()

    fun findById(id: String?): NotesWallEntry? {
        if (id == null) return null
        if (focusNote?.id == id) return focusNote
        return gridNotes.firstOrNull { it.id == id }
    }
}

private val NOTE_UUID_INLINE = Regex(
    "[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}",
)

private fun sanitizeNoteBody(raw: String): String = raw
    .replace(NOTE_UUID_INLINE, "")
    .replace(Regex("[ \\t]{2,}"), " ")
    .trim()

private fun String?.validNoteConvId(): String? {
    val clean = this?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    return if (runCatching { Uuid.parse(clean) }.isSuccess) clean else null
}

/**
 * Projects persisted agent notes (Cron / Heartbeat / `leave_note`) and Cloud Proactive cards
 * into a unified, warm human-readable Notes wall:
 * - Promotes the top pinned or unread note to [NotesWallProjection.focusNote] (full-width postcard)
 * - Flows all remaining notes in [NotesWallProjection.gridNotes] (2-column staggered waterfall)
 * - Strictly excludes archived / dismissed items and strips raw UUID noise
 */
internal fun buildNotesWallProjection(
    notesState: AgentNotesState,
    cloudCards: List<ProactiveCard>,
    mainConversationId: String = "",
    mainPersonaName: String = AgentSoulStore.DEFAULT_DISPLAY_NAME,
    specialistBots: List<SpecialistBot> = emptyList(),
): NotesWallProjection {
    val resolvedMainName = mainPersonaName.trim().ifEmpty { AgentSoulStore.DEFAULT_DISPLAY_NAME }
    val botsById = specialistBots.associateBy { it.id }
    val allEntries = mutableListOf<NotesWallEntry>()

    // 1. Persisted on-device notes (Cron / Heartbeat / leave_note).
    notesState.notes.forEach { note ->
        if (note.archived) return@forEach
        val cleanBody = sanitizeNoteBody(note.body)
        val cleanTitle = sanitizeNoteBody(note.title).ifEmpty { cleanBody.lineSequence().firstOrNull().orEmpty() }
        if (cleanTitle.isEmpty() && cleanBody.isEmpty()) return@forEach

        val liveBot = note.authorBotId?.let(botsById::get)
        val authorName = when {
            liveBot != null -> liveBot.name
            note.isMainPersona -> resolvedMainName
            else -> note.authorName.trim().ifEmpty { resolvedMainName }
        }
        val authorEmoji = when {
            liveBot != null -> liveBot.avatarEmoji
            !note.isMainPersona -> note.authorAvatarEmoji?.takeIf { it.isNotBlank() }
                ?: SpecialistBotStore.DEFAULT_AVATAR_EMOJI
            else -> null
        }

        allEntries += NotesWallEntry(
            id = "note:${note.id}",
            rawId = note.id,
            isCloudCard = false,
            authorBotId = liveBot?.id ?: note.authorBotId,
            authorName = authorName,
            authorAvatarEmoji = authorEmoji,
            isMainPersona = note.isMainPersona && liveBot == null,
            title = cleanTitle,
            body = cleanBody,
            createdAtMs = note.createdAtMs,
            conversationId = note.conversationId.validNoteConvId() ?: liveBot?.conversationId ?: mainConversationId.validNoteConvId(),
            pinned = note.pinned,
            read = note.read,
            sourceKind = note.sourceKind,
        )
    }

    // 2. Cloud Proactive cards projected directly onto the wall.
    cloudCards.forEach { card ->
        val feedback = card.feedbackState?.trim()?.lowercase()
        if (feedback == "dismiss" || feedback == "mute_topic") return@forEach
        if (card.signalId in notesState.archivedCloudSignalIds) return@forEach

        val cleanBody = sanitizeNoteBody(card.text)
        val cleanTitle = sanitizeNoteBody(card.meta.title).ifEmpty { "主动发现" }
        if (cleanTitle.isEmpty() && cleanBody.isEmpty()) return@forEach

        val isRead = feedback != null || card.signalId in notesState.readCloudSignalIds
        val isPinned = card.signalId in notesState.pinnedCloudSignalIds

        allEntries += NotesWallEntry(
            id = "cloud:${card.signalId}",
            rawId = card.signalId,
            isCloudCard = true,
            authorName = resolvedMainName,
            isMainPersona = true,
            title = cleanTitle,
            body = cleanBody,
            createdAtMs = card.receivedAt,
            conversationId = card.privateReplyTo?.conversationId.validNoteConvId() ?: mainConversationId.validNoteConvId(),
            pinned = isPinned,
            read = isRead,
            sourceKind = AgentNoteSourceKind.CLOUD_PROACTIVE,
            cloudCard = card,
        )
    }

    val sorted = allEntries.sortedWith(
        compareByDescending<NotesWallEntry> { it.pinned }
            .thenByDescending { it.createdAtMs },
    )
    val focusIndex = sorted.indexOfFirst { it.pinned || !it.read }
    val focusNote = if (focusIndex >= 0) sorted[focusIndex] else null
    val gridNotes = if (focusIndex >= 0) {
        sorted.filterIndexed { index, _ -> index != focusIndex }
    } else {
        sorted
    }
    return NotesWallProjection(
        focusNote = focusNote,
        gridNotes = gridNotes,
        unreadCount = sorted.count { !it.read },
    )
}

/**
 * Pure presentation composable for Tab 3 ("动态" sticky-note wall):
 * - Zero settings switches or configuration forms
 * - Full-width editorial focus postcard for the top pinned / unread note
 * - 2-column staggered warm paper sticky-note waterfall below
 * - Smooth ModalBottomSheet detail card with "接着聊", "置顶 / 取消置顶", and "知道了"
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun PersonalNotesWallContent(
    projection: NotesWallProjection,
    personaAvatar: ByteArray?,
    onMarkRead: (NotesWallEntry) -> Unit,
    onTogglePin: (NotesWallEntry) -> Unit,
    onArchive: (NotesWallEntry) -> Unit,
    onContinueInChat: (NotesWallEntry) -> Unit,
    onOpenProactiveSettings: () -> Unit,
    modifier: Modifier = Modifier,
    nowMs: Long = System.currentTimeMillis(),
) {
    val tokens = LocalAmberTokens.current
    val type = LocalAmberType.current
    var selectedNoteId by remember { mutableStateOf<String?>(null) }

    val openDetail: (NotesWallEntry) -> Unit = { entry ->
        if (!entry.read) {
            onMarkRead(entry)
        }
        selectedNoteId = entry.id
    }

    if (projection.isEmpty) {
        Box(
            modifier = modifier
                .fillMaxSize()
                .padding(horizontal = 32.dp)
                .testTag("personal-notes-empty"),
            contentAlignment = Alignment.Center,
        ) {
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Box(
                    modifier = Modifier
                        .size(46.dp)
                        .clip(CircleShape)
                        .background(tokens.accent.copy(alpha = 0.12f)),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = Lucide.Sparkles,
                        contentDescription = null,
                        tint = tokens.accent,
                        modifier = Modifier.size(21.dp),
                    )
                }
                Text(
                    text = stringResource(R.string.personal_agent_notes_empty_title),
                    style = type.body.copy(fontSize = 15.sp, fontWeight = FontWeight.SemiBold),
                    color = tokens.ink,
                    textAlign = TextAlign.Center,
                )
                Text(
                    text = stringResource(R.string.personal_agent_notes_empty_desc),
                    style = type.meta.copy(fontSize = 13.sp, lineHeight = 19.sp),
                    color = tokens.ink3,
                    textAlign = TextAlign.Center,
                )
                Spacer(Modifier.height(4.dp))
                Surface(
                    modifier = Modifier
                        .clip(CircleShape)
                        .testTag("notes-empty-open-settings")
                        .clickable(role = Role.Button, onClick = onOpenProactiveSettings),
                    shape = CircleShape,
                    color = tokens.accent.copy(alpha = if (tokens.isDark) 0.22f else 0.12f),
                    contentColor = tokens.accentLabel,
                    border = BorderStroke(0.5.dp, tokens.accent.copy(alpha = 0.25f)),
                    tonalElevation = 0.dp,
                    shadowElevation = 0.dp,
                ) {
                    Text(
                        text = stringResource(R.string.personal_agent_notes_empty_action),
                        style = type.meta.copy(fontSize = 13.sp, fontWeight = FontWeight.Medium),
                        color = tokens.accentLabel,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 9.dp),
                    )
                }
            }
        }
    } else {
        LazyVerticalStaggeredGrid(
            columns = StaggeredGridCells.Fixed(2),
            modifier = modifier
                .fillMaxSize()
                .testTag("personal-notes-wall-grid"),
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 14.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalItemSpacing = 10.dp,
        ) {
            projection.focusNote?.let { focus ->
                item(
                    key = "focus-${focus.id}",
                    span = StaggeredGridItemSpan.FullLine,
                ) {
                    FocusPostcardNote(
                        entry = focus,
                        personaAvatar = personaAvatar,
                        nowMs = nowMs,
                        onClick = { openDetail(focus) },
                    )
                }
            }

            items(
                items = projection.gridNotes,
                key = { it.id },
            ) { note ->
                StickyGridNoteCard(
                    entry = note,
                    personaAvatar = personaAvatar,
                    nowMs = nowMs,
                    onClick = { openDetail(note) },
                )
            }
        }
    }

    val selectedNote = projection.findById(selectedNoteId)
    if (selectedNote != null) {
        val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
        ModalBottomSheet(
            onDismissRequest = { selectedNoteId = null },
            sheetState = sheetState,
            containerColor = tokens.bg,
            contentColor = tokens.ink,
            shape = RoundedCornerShape(topStart = 26.dp, topEnd = 26.dp),
        ) {
            NoteDetailSheetBody(
                entry = selectedNote,
                personaAvatar = personaAvatar,
                nowMs = nowMs,
                onContinueInChat = {
                    selectedNoteId = null
                    onContinueInChat(selectedNote)
                },
                onTogglePin = { onTogglePin(selectedNote) },
                onArchive = {
                    selectedNoteId = null
                    onArchive(selectedNote)
                },
            )
        }
    }
}

@Composable
private fun FocusPostcardNote(
    entry: NotesWallEntry,
    personaAvatar: ByteArray?,
    nowMs: Long,
    onClick: () -> Unit,
) {
    val tokens = LocalAmberTokens.current
    val type = LocalAmberType.current
    val cardColor = if (tokens.isDark) {
        lerp(tokens.surface, tokens.accent, 0.08f)
    } else {
        lerp(tokens.raised, Color(0xFFF6ECDD), 0.55f)
    }
    val borderColor = tokens.accent.copy(alpha = if (tokens.isDark) 0.34f else 0.24f)
    val relTime = remember(entry.createdAtMs, nowMs) {
        formatRelativeTaskTime(entry.createdAtMs, nowMs)
    }

    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(18.dp))
            .testTag("notes-focus-card")
            .clickable(role = Role.Button, onClick = onClick),
        shape = RoundedCornerShape(18.dp),
        color = cardColor,
        contentColor = tokens.ink,
        border = BorderStroke(0.75.dp, borderColor),
        tonalElevation = 0.dp,
        shadowElevation = 0.dp,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                NoteAuthorAvatar(
                    isMainPersona = entry.isMainPersona,
                    emoji = entry.authorAvatarEmoji,
                    personaAvatar = personaAvatar,
                    size = 34.dp,
                )
                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
                    Text(
                        text = entry.authorName,
                        style = type.body.copy(fontSize = 13.sp, fontWeight = FontWeight.SemiBold),
                        color = tokens.ink,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (relTime.isNotEmpty()) {
                        Text(
                            text = relTime,
                            style = type.meta.copy(fontSize = 11.5.sp),
                            color = tokens.ink4,
                            maxLines = 1,
                        )
                    }
                }
                if (entry.pinned) {
                    Icon(
                        imageVector = Lucide.Pin,
                        contentDescription = "已置顶",
                        tint = tokens.accent,
                        modifier = Modifier.size(14.dp),
                    )
                }
                if (!entry.read) {
                    Box(
                        modifier = Modifier
                            .size(8.dp)
                            .clip(CircleShape)
                            .background(tokens.accent)
                            .testTag("notes-unread-dot-${entry.id}"),
                    )
                }
            }

            if (entry.title.isNotBlank()) {
                Text(
                    text = entry.title,
                    style = type.body.copy(fontSize = 15.5.sp, lineHeight = 21.sp, fontWeight = FontWeight.SemiBold),
                    color = tokens.ink,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (entry.body.isNotBlank() && entry.body != entry.title) {
                Text(
                    text = entry.body,
                    style = type.body.copy(fontSize = 13.sp, lineHeight = 19.sp),
                    color = tokens.ink2,
                    maxLines = 3,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Composable
private fun StickyGridNoteCard(
    entry: NotesWallEntry,
    personaAvatar: ByteArray?,
    nowMs: Long,
    onClick: () -> Unit,
) {
    val tokens = LocalAmberTokens.current
    val type = LocalAmberType.current
    val cardColor = remember(entry.id, tokens) { stickyPaperFill(entry.id, tokens) }
    val borderColor = if (entry.pinned || !entry.read) {
        tokens.accent.copy(alpha = if (tokens.isDark) 0.30f else 0.22f)
    } else {
        tokens.line
    }
    val relTime = remember(entry.createdAtMs, nowMs) {
        formatRelativeTaskTime(entry.createdAtMs, nowMs)
    }

    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .testTag("notes-grid-card-${entry.id}")
            .clickable(role = Role.Button, onClick = onClick),
        shape = RoundedCornerShape(16.dp),
        color = cardColor,
        contentColor = tokens.ink,
        border = BorderStroke(0.5.dp, borderColor),
        tonalElevation = 0.dp,
        shadowElevation = 0.dp,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(7.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                NoteAuthorAvatar(
                    isMainPersona = entry.isMainPersona,
                    emoji = entry.authorAvatarEmoji,
                    personaAvatar = personaAvatar,
                    size = 22.dp,
                )
                Text(
                    text = entry.authorName,
                    style = type.meta.copy(fontSize = 11.5.sp, fontWeight = FontWeight.Medium),
                    color = tokens.ink3,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                if (entry.pinned) {
                    Icon(
                        imageVector = Lucide.Pin,
                        contentDescription = "已置顶",
                        tint = tokens.accent,
                        modifier = Modifier.size(11.dp),
                    )
                }
                if (!entry.read) {
                    Box(
                        modifier = Modifier
                            .size(6.dp)
                            .clip(CircleShape)
                            .background(tokens.accent),
                    )
                }
            }

            if (entry.title.isNotBlank()) {
                Text(
                    text = entry.title,
                    style = type.body.copy(fontSize = 13.5.sp, lineHeight = 18.5.sp, fontWeight = FontWeight.SemiBold),
                    color = tokens.ink,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }

            if (entry.body.isNotBlank() && entry.body != entry.title) {
                Text(
                    text = entry.body,
                    style = type.meta.copy(fontSize = 12.5.sp, lineHeight = 18.sp),
                    color = tokens.ink2,
                    maxLines = 4,
                    overflow = TextOverflow.Ellipsis,
                )
            }

            if (relTime.isNotEmpty()) {
                Text(
                    text = relTime,
                    style = type.meta.copy(fontSize = 10.5.sp),
                    color = tokens.ink4,
                    maxLines = 1,
                )
            }
        }
    }
}

@Composable
private fun NoteDetailSheetBody(
    entry: NotesWallEntry,
    personaAvatar: ByteArray?,
    nowMs: Long,
    onContinueInChat: () -> Unit,
    onTogglePin: () -> Unit,
    onArchive: () -> Unit,
) {
    val tokens = LocalAmberTokens.current
    val type = LocalAmberType.current
    val relTime = remember(entry.createdAtMs, nowMs) {
        formatRelativeTaskTime(entry.createdAtMs, nowMs)
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .navigationBarsPadding()
            .padding(horizontal = 20.dp)
            .padding(bottom = 20.dp)
            .testTag("note-detail-sheet"),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            NoteAuthorAvatar(
                isMainPersona = entry.isMainPersona,
                emoji = entry.authorAvatarEmoji,
                personaAvatar = personaAvatar,
                size = 38.dp,
            )
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = entry.authorName,
                    style = type.body.copy(fontSize = 14.5.sp, fontWeight = FontWeight.SemiBold),
                    color = tokens.ink,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (relTime.isNotEmpty()) {
                    Text(
                        text = relTime,
                        style = type.meta.copy(fontSize = 12.sp),
                        color = tokens.ink4,
                    )
                }
            }
            if (entry.pinned) {
                Icon(
                    imageVector = Lucide.Pin,
                    contentDescription = "已置顶",
                    tint = tokens.accent,
                    modifier = Modifier.size(16.dp),
                )
            }
        }

        Column(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f, fill = false)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            if (entry.title.isNotBlank()) {
                Text(
                    text = entry.title,
                    style = type.screenTitle.copy(fontSize = 18.sp, lineHeight = 25.sp),
                    color = tokens.ink,
                )
            }
            if (entry.body.isNotBlank() && entry.body != entry.title) {
                Text(
                    text = entry.body,
                    style = type.body.copy(fontSize = 14.5.sp, lineHeight = 22.sp),
                    color = tokens.ink2,
                )
            }
        }

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            // 1. Primary action: 接着聊
            Surface(
                modifier = Modifier
                    .weight(1f)
                    .clip(CircleShape)
                    .testTag("note-detail-continue-chat")
                    .clickable(role = Role.Button, onClick = onContinueInChat),
                shape = CircleShape,
                color = tokens.accent,
                contentColor = tokens.accentInk,
                tonalElevation = 0.dp,
                shadowElevation = 0.dp,
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 11.dp),
                    horizontalArrangement = Arrangement.Center,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(
                        imageVector = Lucide.MessageCircle,
                        contentDescription = null,
                        tint = tokens.accentInk,
                        modifier = Modifier.size(15.dp),
                    )
                    Spacer(Modifier.width(6.dp))
                    Text(
                        text = stringResource(R.string.personal_agent_notes_continue_chat),
                        style = type.body.copy(fontSize = 13.5.sp, fontWeight = FontWeight.SemiBold),
                        color = tokens.accentInk,
                        maxLines = 1,
                    )
                }
            }

            // 2. Pin / Unpin
            Surface(
                modifier = Modifier
                    .clip(CircleShape)
                    .testTag("note-detail-toggle-pin")
                    .clickable(role = Role.Button, onClick = onTogglePin),
                shape = CircleShape,
                color = tokens.surface,
                contentColor = tokens.ink2,
                border = BorderStroke(0.5.dp, tokens.line),
                tonalElevation = 0.dp,
                shadowElevation = 0.dp,
            ) {
                Text(
                    text = stringResource(
                        if (entry.pinned) R.string.personal_agent_notes_unpin else R.string.personal_agent_notes_pin,
                    ),
                    style = type.meta.copy(fontSize = 13.sp, fontWeight = FontWeight.Medium),
                    color = if (entry.pinned) tokens.accentLabel else tokens.ink2,
                    maxLines = 1,
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 11.dp),
                )
            }

            // 3. Archive ("知道了")
            Surface(
                modifier = Modifier
                    .clip(CircleShape)
                    .testTag("note-detail-archive")
                    .clickable(role = Role.Button, onClick = onArchive),
                shape = CircleShape,
                color = tokens.surface,
                contentColor = tokens.ink3,
                border = BorderStroke(0.5.dp, tokens.line),
                tonalElevation = 0.dp,
                shadowElevation = 0.dp,
            ) {
                Text(
                    text = stringResource(R.string.personal_agent_notes_got_it),
                    style = type.meta.copy(fontSize = 13.sp, fontWeight = FontWeight.Medium),
                    color = tokens.ink3,
                    maxLines = 1,
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 11.dp),
                )
            }
        }
    }
}

@Composable
private fun NoteAuthorAvatar(
    isMainPersona: Boolean,
    emoji: String?,
    personaAvatar: ByteArray?,
    size: Dp,
) {
    val tokens = LocalAmberTokens.current
    if (isMainPersona) {
        AmberPersonaMedallion(
            diameter = size,
            generating = false,
            avatar = personaAvatar,
        )
    } else {
        Box(
            modifier = Modifier
                .size(size)
                .clip(CircleShape)
                .background(tokens.accent.copy(alpha = if (tokens.isDark) 0.22f else 0.13f)),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = emoji?.takeIf { it.isNotBlank() } ?: SpecialistBotStore.DEFAULT_AVATAR_EMOJI,
                fontSize = (size.value * 0.52f).sp,
                lineHeight = (size.value * 0.60f).sp,
            )
        }
    }
}

private fun stickyPaperFill(seedKey: String, tokens: AmberTokens): Color {
    val bucket = abs(seedKey.hashCode()) % 4
    return if (tokens.isDark) {
        when (bucket) {
            0 -> tokens.surface
            1 -> lerp(tokens.surface, tokens.raised, 0.45f)
            2 -> lerp(tokens.surface, tokens.accent, 0.06f)
            else -> lerp(tokens.surface, tokens.signal, 0.05f)
        }
    } else {
        when (bucket) {
            0 -> lerp(tokens.surface, Color(0xFFFFFAF0), 0.55f)
            1 -> lerp(tokens.surface, Color(0xFFF7F2E8), 0.65f)
            2 -> lerp(tokens.surface, Color(0xFFFBF1EA), 0.55f)
            else -> lerp(tokens.surface, Color(0xFFF2F4EC), 0.55f)
        }
    }
}
