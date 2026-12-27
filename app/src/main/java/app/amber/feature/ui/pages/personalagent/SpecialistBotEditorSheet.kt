package app.amber.feature.ui.pages.personalagent

import android.content.ActivityNotFoundException
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.amber.agent.R
import app.amber.feature.bot.SpecialistBot
import app.amber.feature.bot.SpecialistBotStore
import app.amber.feature.prompts.AgentPersonaAvatarStore
import app.amber.feature.ui.theme.LocalAmberTokens
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.koin.compose.koinInject
import java.io.IOException

private val BOT_EMOJI_PRESETS = listOf(
    "🤖", "💰", "📅", "📚", "✍️", "🔍", "🎯", "💪", "🍳", "✈️",
)

/**
 * Lightweight sheet for creating, editing, or deleting an on-device Specialist Bot.
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun SpecialistBotEditorSheet(
    bot: SpecialistBot?,
    specialistBotStore: SpecialistBotStore,
    onDismiss: () -> Unit,
    onSaved: (SpecialistBot) -> Unit,
    onDeleted: (SpecialistBot) -> Unit = {},
) {
    val tokens = LocalAmberTokens.current
    val changeFailed = stringResource(R.string.specialist_bot_change_failed)
    val isEditing = bot != null
    var name by remember(bot?.id) { mutableStateOf(bot?.name.orEmpty()) }
    var emoji by remember(bot?.id) { mutableStateOf(bot?.avatarEmoji ?: SpecialistBotStore.DEFAULT_AVATAR_EMOJI) }
    var tagline by remember(bot?.id) { mutableStateOf(bot?.tagline.orEmpty()) }
    var instructions by remember(bot?.id) { mutableStateOf(bot?.instructions.orEmpty()) }
    var errorText by remember(bot?.id) { mutableStateOf<String?>(null) }
    var confirmDelete by remember(bot?.id) { mutableStateOf(false) }

    val scope = rememberCoroutineScope()
    val importer = koinInject<AgentPersonaAvatarStore>()
    val importError = stringResource(R.string.agent_persona_avatar_import_error)
    var draft by remember(bot?.id) { mutableStateOf<ByteArray?>(null) }
    var clearAvatar by remember(bot?.id) { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    val avatarPath = bot?.avatarPath?.takeUnless { clearAvatar }
    val hasAvatar = draft != null || avatarPath != null
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        if (uri != null) {
            busy = true
            scope.launch {
                try {
                    draft = importer.importSlotMedia(uri).bytes
                    clearAvatar = false
                    errorText = null
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    errorText = importError
                } finally {
                    busy = false
                }
            }
        }
    }

    ModalBottomSheet(
        onDismissRequest = { if (!busy) onDismiss() },
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = tokens.bg,
        contentColor = tokens.ink,
        shape = RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .imePadding()
                .navigationBarsPadding()
                .verticalScroll(rememberScrollState())
                .padding(start = 20.dp, end = 20.dp, bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Text(
                text = stringResource(
                    if (isEditing) R.string.specialist_bot_edit_title else R.string.specialist_bot_create_title,
                ),
                color = tokens.ink,
                fontSize = 18.sp,
                fontWeight = FontWeight.SemiBold,
            )

            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                SpecialistBotAvatar(avatarPath, emoji, 52.dp, draft = draft)
                TextButton(
                    enabled = !busy,
                    onClick = {
                        try {
                            picker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
                        } catch (_: ActivityNotFoundException) {
                            errorText = importError
                        }
                    },
                ) {
                    Text(stringResource(if (hasAvatar) R.string.avatar_change_avatar else R.string.specialist_bot_custom_avatar))
                }
                if (hasAvatar) {
                    TextButton(
                        enabled = !busy,
                        onClick = {
                            draft = null
                            clearAvatar = true
                            errorText = null
                        },
                    ) {
                        Text(stringResource(R.string.specialist_bot_restore_avatar))
                    }
                }
            }

            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = stringResource(R.string.specialist_bot_emoji_label),
                    color = tokens.ink2,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Medium,
                )
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    BOT_EMOJI_PRESETS.forEach { preset ->
                        val selected = emoji.trim() == preset
                        Box(
                            modifier = Modifier
                                .size(40.dp)
                                .clip(CircleShape)
                                .background(
                                    if (selected) tokens.accent.copy(alpha = 0.16f) else tokens.surface,
                                )
                                .border(
                                    width = if (selected) 1.5.dp else 0.75.dp,
                                    color = if (selected) tokens.accent else tokens.line,
                                    shape = CircleShape,
                                )
                                .clickable { emoji = preset },
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(text = preset, fontSize = 18.sp)
                        }
                    }
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.Top,
            ) {
                OutlinedTextField(
                    value = emoji,
                    onValueChange = {
                        emoji = it.take(8)
                        errorText = null
                    },
                    label = { Text(stringResource(R.string.specialist_bot_emoji_short)) },
                    singleLine = true,
                    modifier = Modifier.weight(0.28f),
                )
                OutlinedTextField(
                    value = name,
                    onValueChange = {
                        name = it.take(SpecialistBotStore.MAX_NAME_LENGTH)
                        errorText = null
                    },
                    label = { Text(stringResource(R.string.specialist_bot_name_label)) },
                    placeholder = { Text(stringResource(R.string.specialist_bot_name_placeholder)) },
                    singleLine = true,
                    modifier = Modifier.weight(0.72f),
                )
            }

            OutlinedTextField(
                value = tagline,
                onValueChange = {
                    tagline = it.take(SpecialistBotStore.MAX_TAGLINE_LENGTH)
                    errorText = null
                },
                label = { Text(stringResource(R.string.specialist_bot_tagline_label)) },
                placeholder = { Text(stringResource(R.string.specialist_bot_tagline_placeholder)) },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )

            OutlinedTextField(
                value = instructions,
                onValueChange = {
                    instructions = it.take(SpecialistBotStore.MAX_INSTRUCTIONS_LENGTH)
                    errorText = null
                },
                label = { Text(stringResource(R.string.specialist_bot_instructions_label)) },
                placeholder = { Text(stringResource(R.string.specialist_bot_instructions_placeholder)) },
                minLines = 4,
                maxLines = 8,
                modifier = Modifier.fillMaxWidth(),
            )

            errorText?.let { err ->
                Text(
                    text = err,
                    color = MaterialTheme.colorScheme.error,
                    fontSize = 13.sp,
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (isEditing) {
                    TextButton(
                        enabled = !busy,
                        onClick = { confirmDelete = true },
                        modifier = Modifier.heightIn(min = 44.dp),
                    ) {
                        Text(
                            text = stringResource(R.string.specialist_bot_delete_action),
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                }
                Spacer(Modifier.weight(1f))
                TextButton(
                    enabled = !busy,
                    onClick = onDismiss,
                    modifier = Modifier.heightIn(min = 44.dp),
                ) {
                    Text(stringResource(R.string.cancel))
                }
                Button(
                    enabled = !busy,
                    onClick = {
                        busy = true
                        scope.launch {
                            try {
                                val saved = withContext(Dispatchers.IO) {
                                    if (bot == null) {
                                        specialistBotStore.create(
                                            name = name,
                                            instructions = instructions,
                                            avatarEmoji = emoji,
                                            tagline = tagline,
                                            avatarBytes = draft,
                                        )
                                    } else {
                                        specialistBotStore.update(
                                            id = bot.id,
                                            name = name,
                                            avatarEmoji = emoji,
                                            tagline = tagline,
                                            instructions = instructions,
                                            avatarBytes = draft,
                                            clearAvatar = clearAvatar,
                                        )
                                    }
                                }
                                if (saved != null) onSaved(saved) else errorText = changeFailed
                            } catch (e: IllegalArgumentException) {
                                errorText = e.message ?: changeFailed
                            } catch (_: IOException) {
                                errorText = changeFailed
                            } finally {
                                busy = false
                            }
                        }
                    },
                    modifier = Modifier.heightIn(min = 44.dp),
                ) {
                    Text(
                        stringResource(
                            if (isEditing) R.string.specialist_bot_save_action else R.string.specialist_bot_create_action,
                        ),
                    )
                }
            }
        }
    }

    if (confirmDelete && bot != null) {
        AlertDialog(
            onDismissRequest = { confirmDelete = false },
            title = { Text(stringResource(R.string.specialist_bot_delete_confirm_title, bot.name)) },
            text = { Text(stringResource(R.string.specialist_bot_delete_confirm_message)) },
            confirmButton = {
                TextButton(
                    onClick = {
                        confirmDelete = false
                        busy = true
                        scope.launch {
                            try {
                                val removed = withContext(Dispatchers.IO) { specialistBotStore.delete(bot.id) }
                                if (removed != null) onDeleted(removed) else errorText = changeFailed
                            } catch (_: IOException) {
                                errorText = changeFailed
                            } finally {
                                busy = false
                            }
                        }
                    },
                ) {
                    Text(
                        text = stringResource(R.string.delete),
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            },
            dismissButton = {
                TextButton(onClick = { confirmDelete = false }) {
                    Text(stringResource(R.string.cancel))
                }
            },
        )
    }
}
