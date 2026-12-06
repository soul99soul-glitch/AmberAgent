package app.amber.feature.ui.components.ai

import android.content.ActivityNotFoundException
import android.net.Uri
import android.os.Build
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.core.tween
import androidx.compose.animation.core.updateTransition
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.BorderStroke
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
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.ModalBottomSheetProperties
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.hideFromAccessibility
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.amber.agent.R
import app.amber.feature.macgateway.MacGatewayRepository
import app.amber.feature.prompts.AgentPersonaAvatarStore
import app.amber.feature.prompts.AgentSoulSnapshot
import app.amber.feature.prompts.AgentSoulState
import app.amber.feature.prompts.AgentSoulStore
import app.amber.feature.prompts.PersonaAvatarAsset
import app.amber.feature.prompts.PersonaAvatarRuntimeState
import app.amber.feature.prompts.PersonaAvatarSlot
import app.amber.feature.prompts.PersonaAvatarStatePack
import app.amber.feature.ui.components.ds.AmberFeedback
import app.amber.feature.ui.pages.personalagent.AmberPersonaMedallion
import app.amber.feature.ui.theme.LocalAmberTokens
import app.amber.feature.ui.theme.LocalAmberType
import com.composables.icons.lucide.Image
import com.composables.icons.lucide.Lucide
import com.composables.icons.lucide.X
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import org.koin.compose.koinInject

/**
 * Compact overview card for Settings (`Agent 与记忆`) that displays the current「形象人设」
 * and opens [AgentSoulSheet].
 */
@Composable
fun AgentSoulOverviewCard(
    onOpenSheet: () -> Unit,
    modifier: Modifier = Modifier,
    agentSoulStore: AgentSoulStore = koinInject(),
) {
    val soulState by agentSoulStore.state.collectAsStateWithLifecycle()
    val tokens = LocalAmberTokens.current
    val type = LocalAmberType.current
    val summaryText = when {
        soulState.tagline.isNotBlank() -> soulState.tagline
        soulState.soulMarkdown.isNotBlank() ->
            soulState.soulMarkdown.lineSequence().firstOrNull { it.isNotBlank() }.orEmpty()
        else -> "可在对话中直接告诉 AI 更换称呼、性格或说话方式，并自动跨端同步。"
    }

    Card(
        modifier = modifier
            .fillMaxWidth()
            .testTag("agent-soul-overview-card"),
        shape = RoundedCornerShape(14.dp),
        colors = CardDefaults.cardColors(containerColor = tokens.surface),
        elevation = CardDefaults.cardElevation(defaultElevation = 0.dp),
        border = BorderStroke(1.dp, tokens.line),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable(onClick = onOpenSheet)
                .padding(horizontal = 14.dp, vertical = 12.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            AmberPersonaMedallion(diameter = 38.dp)
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(3.dp),
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = "形象人设 · ${soulState.displayName}",
                        style = type.body.copy(fontWeight = FontWeight.SemiBold),
                        color = tokens.ink,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    PersonaSourcePill(state = soulState)
                }
                Text(
                    text = summaryText,
                    style = type.secondary,
                    color = tokens.ink2,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            TextButton(onClick = onOpenSheet) {
                Text("管理", style = type.secondary.copy(color = tokens.accent, fontWeight = FontWeight.SemiBold))
            }
        }
    }
}

/**
 * Modal bottom sheet for viewing, editing, rolling back snapshots, or resetting「形象人设」.
 * Follows Arquiel Design warm paper/ink tokens and strictly uses the「形象人设」naming convention.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AgentSoulSheet(
    onDismiss: () -> Unit,
    agentSoulStore: AgentSoulStore = koinInject(),
    macGatewayRepository: MacGatewayRepository = koinInject(),
) {
    val soulState by agentSoulStore.state.collectAsStateWithLifecycle()
    val conflictBackup by agentSoulStore.conflictBackup.collectAsStateWithLifecycle()
    val avatarStore: AgentPersonaAvatarStore = koinInject()
    val avatarPack by avatarStore.statePack.collectAsStateWithLifecycle()
    val tokens = LocalAmberTokens.current
    val type = LocalAmberType.current
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)

    var editing by rememberSaveable { mutableStateOf(false) }
    var draftName by rememberSaveable { mutableStateOf<String?>(null) }
    var draftUserAddressing by rememberSaveable { mutableStateOf<String?>(null) }
    var draftTagline by rememberSaveable { mutableStateOf<String?>(null) }
    var draftSoul by rememberSaveable { mutableStateOf<String?>(null) }
    var previewSlot by remember { mutableStateOf(PersonaAvatarSlot.IDLE) }
    var idlePreviewTick by remember { mutableIntStateOf(0) }
    var pickingSlot by rememberSaveable { mutableStateOf<PersonaAvatarSlot?>(null) }
    var pendingImport by remember { mutableStateOf<Pair<PersonaAvatarSlot, Uri>?>(null) }
    var photoMessage by remember { mutableIntStateOf(0) }
    var saving by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()

    val previewRuntimeState = when (previewSlot) {
        PersonaAvatarSlot.IDLE -> PersonaAvatarRuntimeState.IDLE
        PersonaAvatarSlot.WORKING -> PersonaAvatarRuntimeState.WORKING
        PersonaAvatarSlot.HANDOFF -> PersonaAvatarRuntimeState.HANDOFF
        PersonaAvatarSlot.SEARCHING -> PersonaAvatarRuntimeState.SEARCHING
    }

    fun beginEditing() {
        if (editing) return
        draftName = null
        draftUserAddressing = null
        draftTagline = null
        draftSoul = null
        editing = true
    }

    val photoPicker = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        val slot = pickingSlot
        pickingSlot = null
        if (uri != null && slot != null) {
            pendingImport = slot to uri
        }
    }
    val contentFallbackPicker = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        val slot = pickingSlot
        pickingSlot = null
        if (uri != null && slot != null) {
            pendingImport = slot to uri
        }
    }

    fun launchSlotPicker(slot: PersonaAvatarSlot) {
        if (saving || pickingSlot != null || pendingImport != null) return
        photoMessage = 0
        pickingSlot = slot
        try {
            photoPicker.launch(
                PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly),
            )
        } catch (_: ActivityNotFoundException) {
            try {
                contentFallbackPicker.launch("image/*")
            } catch (_: ActivityNotFoundException) {
                pickingSlot = null
                photoMessage = R.string.agent_persona_avatar_import_error
            }
        }
    }

    LaunchedEffect(pendingImport) {
        val request = pendingImport ?: return@LaunchedEffect
        val (slot, uri) = request
        photoMessage = 0
        try {
            val imported = avatarStore.importSlotMedia(uri)
            avatarStore.saveSlot(slot, imported)
            if (pendingImport == request) {
                previewSlot = slot
                if (slot == PersonaAvatarSlot.IDLE) {
                    idlePreviewTick += 1
                }
            }
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            if (pendingImport == request) photoMessage = R.string.agent_persona_avatar_import_error
        }
        if (pendingImport == request) pendingImport = null
    }

    LaunchedEffect(Unit) {
        macGatewayRepository.syncSoulWithCloud()
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        sheetGesturesEnabled = !saving,
        containerColor = tokens.bg,
        contentColor = tokens.ink,
        properties = ModalBottomSheetProperties(
            shouldDismissOnBackPress = !editing,
            shouldDismissOnClickOutside = !saving,
        ),
    ) {
        val focusManager = LocalFocusManager.current
        val keyboard = LocalSoftwareKeyboardController.current
        val changeAvatarLabel = stringResource(R.string.avatar_change_avatar)
        fun closeEditor() {
            if (!editing) return
            focusManager.clearFocus(force = true)
            keyboard?.hide()
            photoMessage = 0
            editing = false
        }

        BackHandler(enabled = editing) { if (!saving) closeEditor() }
        val editorTransition = updateTransition(editing, label = "Agent soul editor")
        val resizeSpec = tween<IntSize>(240, easing = AmberFeedback.EaseOut)
        val fadeSpec = tween<Float>(AmberFeedback.OptionMs, easing = AmberFeedback.EaseOut)

        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 18.dp, vertical = 8.dp),
        ) {
            // Sheet Title Bar
            Row(
                modifier = Modifier.fillMaxWidth().padding(bottom = 14.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        text = "形象人设",
                        style = type.screenTitle,
                        color = tokens.ink,
                    )
                    Text(
                        text = "当前 AI 身份称呼、签名与性格设定",
                        style = type.secondary,
                        color = tokens.ink3,
                    )
                }
                if (!soulState.isDefault) {
                    TextButton(
                        onClick = {
                            closeEditor()
                            agentSoulStore.resetToDefault(source = AgentSoulStore.SOURCE_ANDROID_UI)
                        },
                        enabled = !saving,
                        modifier = Modifier.testTag("agent-soul-reset-default"),
                    ) {
                        Text(
                            text = "恢复默认 Amber",
                            style = type.secondary.copy(color = tokens.ink2, fontWeight = FontWeight.Medium),
                        )
                    }
                }
            }

            // Non-blocking Conflict / First-Connect Backup Banner
            conflictBackup?.let { backup ->
                val isFirstConnect = backup.reason == AgentSoulStore.CONFLICT_REASON_FIRST_CONNECT ||
                    backup.reason == AgentSoulStore.CONFLICT_REASON_DIFFERENT_GATEWAY
                val bannerText = if (isFirstConnect) {
                    "已同步云端人设，本机原有人设「${backup.displayName}」已单独备份，可一键切换回本机版本。"
                } else {
                    "检测到人设同步冲突，已采用云端版本，你的本机修改「${backup.displayName}」已单独备份。"
                }
                val restoreLabel = if (isFirstConnect) "使用本机人设" else "恢复本机版本"
                Card(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(bottom = 12.dp)
                        .testTag("agent-soul-conflict-banner"),
                    shape = RoundedCornerShape(14.dp),
                    colors = CardDefaults.cardColors(containerColor = tokens.surface2),
                    elevation = CardDefaults.cardElevation(defaultElevation = 0.dp),
                    border = BorderStroke(1.dp, tokens.accent.copy(alpha = 0.35f)),
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 14.dp, vertical = 10.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Text(
                            text = bannerText,
                            style = type.secondary,
                            color = tokens.ink,
                        )
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.End,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            TextButton(
                                onClick = { agentSoulStore.dismissConflictBackup() },
                                enabled = !saving,
                                modifier = Modifier.testTag("agent-soul-dismiss-backup-button"),
                            ) {
                                Text("忽略", style = type.secondary.copy(color = tokens.ink3))
                            }
                            TextButton(
                                onClick = {
                                    closeEditor()
                                    macGatewayRepository.restoreSoulConflictBackup(
                                        source = AgentSoulStore.SOURCE_ANDROID_UI,
                                    )
                                },
                                enabled = !saving,
                                modifier = Modifier.testTag("agent-soul-restore-backup-button"),
                            ) {
                                Text(
                                    text = restoreLabel,
                                    style = type.secondary.copy(
                                        color = tokens.accent,
                                        fontWeight = FontWeight.SemiBold,
                                    ),
                                )
                            }
                        }
                    }
                }
            }

            // Hero Persona Card
            Card(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(16.dp),
                colors = CardDefaults.cardColors(containerColor = tokens.surface),
                elevation = CardDefaults.cardElevation(defaultElevation = 0.dp),
                border = BorderStroke(1.dp, tokens.line),
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(16.dp),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Box(
                            modifier = Modifier
                                .size(56.dp)
                                .clip(RoundedCornerShape(14.dp))
                                .clickable(
                                    enabled = !saving && pickingSlot == null && pendingImport == null,
                                    role = Role.Button,
                                ) {
                                    launchSlotPicker(previewSlot)
                                }
                                .semantics { contentDescription = changeAvatarLabel }
                                .testTag("agent-soul-change-avatar"),
                            contentAlignment = Alignment.Center,
                        ) {
                            AmberPersonaMedallion(
                                diameter = 50.dp,
                                generating = previewRuntimeState.isLoopingState,
                                avatar = null,
                                runtimeState = previewRuntimeState,
                                avatarPack = avatarPack,
                                idlePreviewTriggerKey = idlePreviewTick,
                            )
                            Box(
                                modifier = Modifier
                                    .align(Alignment.BottomEnd)
                                    .size(20.dp)
                                    .border(1.5.dp, tokens.surface, CircleShape)
                                    .background(tokens.accent, CircleShape),
                                contentAlignment = Alignment.Center,
                            ) {
                                Icon(
                                    imageVector = Lucide.Image,
                                    contentDescription = null,
                                    tint = tokens.accentInk,
                                    modifier = Modifier.size(11.dp),
                                )
                            }
                        }
                        Column(
                            modifier = Modifier.weight(1f),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Text(
                                    text = soulState.displayName,
                                    style = type.sessionTitle,
                                    color = tokens.ink,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                PersonaSourcePill(state = soulState)
                            }
                            Text(
                                text = soulState.tagline.ifBlank {
                                    if (soulState.isDefault) "默认形象人设 · 自然、克制、可靠的随身搭档" else "未设置一句话签名"
                                },
                                style = type.secondary,
                                color = tokens.ink2,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                            if (soulState.userAddressing.isNotBlank()) {
                                Text(
                                    text = "对你的称呼：${soulState.userAddressing}",
                                    style = type.secondary,
                                    color = tokens.ink3,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                        TextButton(
                            onClick = {
                                if (editing) closeEditor() else beginEditing()
                            },
                            enabled = !saving,
                            modifier = Modifier.testTag("agent-soul-toggle-edit"),
                        ) {
                            Text(
                                text = if (editing) "收起" else "编辑",
                                style = type.secondary.copy(
                                    color = tokens.accent,
                                    fontWeight = FontWeight.SemiBold,
                                ),
                            )
                        }
                    }

                    val statusMessage = if (pendingImport != null) {
                        R.string.agent_persona_avatar_importing
                    } else {
                        photoMessage
                    }
                    if (statusMessage != 0) {
                        Text(
                            text = stringResource(statusMessage),
                            style = type.secondary,
                            color = if (photoMessage != 0) MaterialTheme.colorScheme.error else tokens.ink3,
                            modifier = Modifier.padding(top = 8.dp).semantics { liveRegion = LiveRegionMode.Polite },
                        )
                    }

                    editorTransition.AnimatedContent(
                        modifier = Modifier.fillMaxWidth(),
                        transitionSpec = {
                            (fadeIn(fadeSpec) togetherWith fadeOut(fadeSpec))
                                .using(SizeTransform { _, _ -> resizeSpec })
                        },
                    ) { showEditor ->
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .then(
                                    if (showEditor == editing) Modifier
                                    else Modifier.semantics { hideFromAccessibility() },
                                ),
                        ) {
                            if (showEditor) {
                                Column(
                                    modifier = Modifier.fillMaxWidth().padding(top = 12.dp),
                                    verticalArrangement = Arrangement.spacedBy(12.dp),
                                ) {
                                    if (avatarPack.hasAnyCustomAvatar) {
                                        TextButton(
                                            onClick = {
                                                scope.launch {
                                                    runCatching { avatarStore.clearAllSlots() }
                                                        .onFailure { photoMessage = R.string.agent_persona_avatar_save_error }
                                                }
                                            },
                                            enabled = editing && !saving && pickingSlot == null && pendingImport == null,
                                            modifier = Modifier.testTag("agent-soul-reset-avatar"),
                                        ) {
                                            Text(stringResource(R.string.agent_persona_avatar_restore))
                                        }
                                    }
                                    val fieldColors = OutlinedTextFieldDefaults.colors(
                                        focusedBorderColor = tokens.accent,
                                        unfocusedBorderColor = tokens.line2,
                                        focusedLabelColor = tokens.accent,
                                        unfocusedLabelColor = tokens.ink3,
                                        focusedTextColor = tokens.ink,
                                        unfocusedTextColor = tokens.ink,
                                    )
                                    OutlinedTextField(
                                        value = draftName ?: soulState.displayName,
                                        enabled = editing && !saving,
                                        onValueChange = {
                                            draftName = it.take(AgentSoulStore.MAX_NAME_LENGTH)
                                        },
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .testTag("agent-soul-name-input"),
                                        singleLine = true,
                                        label = { Text("称呼（默认 Amber）", style = type.secondary) },
                                        colors = fieldColors,
                                    )
                                    OutlinedTextField(
                                        value = draftUserAddressing ?: soulState.userAddressing,
                                        enabled = editing && !saving,
                                        onValueChange = {
                                            draftUserAddressing = it.take(AgentSoulStore.MAX_USER_ADDRESSING_LENGTH)
                                        },
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .testTag("agent-soul-user-addressing-input"),
                                        singleLine = true,
                                        label = { Text("对你的称呼（可选）", style = type.secondary) },
                                        colors = fieldColors,
                                    )
                                    OutlinedTextField(
                                        value = draftTagline ?: soulState.tagline,
                                        enabled = editing && !saving,
                                        onValueChange = {
                                            draftTagline = it.take(AgentSoulStore.MAX_TAGLINE_LENGTH)
                                        },
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .testTag("agent-soul-tagline-input"),
                                        singleLine = true,
                                        label = { Text("一句话签名", style = type.secondary) },
                                        colors = fieldColors,
                                    )
                                    OutlinedTextField(
                                        value = draftSoul ?: soulState.soulMarkdown,
                                        enabled = editing && !saving,
                                        onValueChange = {
                                            draftSoul = it.take(AgentSoulStore.MAX_SOUL_LENGTH)
                                        },
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .heightIn(min = 140.dp, max = 280.dp)
                                            .testTag("agent-soul-markdown-input"),
                                        minLines = 5,
                                        maxLines = 12,
                                        label = { Text("性格、语气与相处方式（Soul Markdown）", style = type.secondary) },
                                        colors = fieldColors,
                                    )
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.End,
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        TextButton(onClick = ::closeEditor, enabled = editing && !saving) {
                                            Text("取消", style = type.secondary.copy(color = tokens.ink3))
                                        }
                                        TextButton(
                                            onClick = {
                                                if (!editing || saving || pendingImport != null) return@TextButton
                                                saving = true
                                                scope.launch {
                                                    try {
                                                        agentSoulStore.update(
                                                            displayName = draftName,
                                                            tagline = draftTagline,
                                                            soulMarkdown = draftSoul,
                                                            userAddressing = draftUserAddressing,
                                                            source = AgentSoulStore.SOURCE_ANDROID_UI,
                                                        )
                                                    } finally {
                                                        saving = false
                                                    }
                                                    closeEditor()
                                                }
                                            },
                                            enabled = editing && !saving && pendingImport == null,
                                            modifier = Modifier.testTag("agent-soul-save-button"),
                                        ) {
                                            Text(
                                                text = "保存形象人设",
                                                style = type.secondary.copy(
                                                    color = tokens.accent,
                                                    fontWeight = FontWeight.SemiBold,
                                                ),
                                            )
                                        }
                                    }
                                }
                            } else if (soulState.soulMarkdown.isNotBlank()) {
                                Box(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(top = 12.dp)
                                        .clip(RoundedCornerShape(10.dp))
                                        .background(tokens.surface2)
                                        .padding(12.dp),
                                ) {
                                    Text(
                                        text = soulState.soulMarkdown,
                                        style = type.body,
                                        color = tokens.ink,
                                    )
                                }
                            }
                        }
                    }
                }
            }

            editorTransition.AnimatedVisibility(
                visible = { !it },
                enter = expandVertically(resizeSpec, expandFrom = Alignment.Top) + fadeIn(fadeSpec),
                exit = shrinkVertically(resizeSpec, shrinkTowards = Alignment.Top) + fadeOut(fadeSpec),
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 14.dp)
                        .then(
                            if (editing) Modifier.semantics { hideFromAccessibility() }
                            else Modifier,
                        ),
                    verticalArrangement = Arrangement.spacedBy(14.dp),
                ) {
                    // 4-Slot User-Imported Dynamic Avatar Card (Local-only, Muse idle cadence)
                    PersonaAvatarSlotsCard(
                        avatarPack = avatarPack,
                        selectedSlot = previewSlot,
                        busy = saving || pickingSlot != null || pendingImport != null,
                        onSelectPreview = { slot ->
                            previewSlot = slot
                            if (slot == PersonaAvatarSlot.IDLE) {
                                idlePreviewTick += 1
                            }
                        },
                        onImportSlot = ::launchSlotPicker,
                        onClearSlot = { slot ->
                            scope.launch {
                                runCatching { avatarStore.clearSlot(slot) }
                                    .onFailure { photoMessage = R.string.agent_persona_avatar_save_error }
                            }
                        },
                        onClearAll = {
                            scope.launch {
                                runCatching { avatarStore.clearAllSlots() }
                                    .onFailure { photoMessage = R.string.agent_persona_avatar_save_error }
                            }
                        },
                    )

                    // Conversational Self-Shaping Guidance Banner
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .background(tokens.surface2)
                            .border(1.dp, tokens.line, RoundedCornerShape(12.dp))
                            .padding(horizontal = 14.dp, vertical = 10.dp),
                    ) {
                        Text(
                            text = "提示：你也可以直接在聊天中对 AI 说「以后叫你小琥珀，说话简洁毒舌一点」，AI 会直接调用 agent_soul_update 工具更新形象人设并同步到云端。",
                            style = type.secondary,
                            color = tokens.ink2,
                        )
                    }

                    // History Snapshots Section
                    if (soulState.history.isNotEmpty()) {
                        Column(
                            modifier = Modifier.fillMaxWidth(),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Text(
                                text = "历史人设快照（最近 ${soulState.history.size} 条）",
                                style = type.secondary.copy(fontWeight = FontWeight.SemiBold),
                                color = tokens.ink2,
                            )
                            soulState.history.forEach { snapshot ->
                                SnapshotHistoryRow(
                                    snapshot = snapshot,
                                    enabled = !editing,
                                    onRestore = {
                                        if (!editing) {
                                            agentSoulStore.restoreSnapshot(
                                                snapshotId = snapshot.id,
                                                source = AgentSoulStore.SOURCE_ANDROID_UI,
                                            )
                                        }
                                    },
                                )
                            }
                        }
                    }
                }
            }

            Spacer(Modifier.height(26.dp))
        }
    }
}

@Composable
private fun SnapshotHistoryRow(
    snapshot: AgentSoulSnapshot,
    enabled: Boolean,
    onRestore: () -> Unit,
) {
    val tokens = LocalAmberTokens.current
    val type = LocalAmberType.current
    val preview = snapshot.tagline.ifBlank {
        snapshot.soulMarkdown.lineSequence().firstOrNull { it.isNotBlank() }.orEmpty()
    }.ifBlank { "无签名设定" }
    val timeLabel = remember(snapshot.updatedAtMs) {
        if (snapshot.updatedAtMs <= 0L) ""
        else SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()).format(Date(snapshot.updatedAtMs))
    }

    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(12.dp),
        colors = CardDefaults.cardColors(containerColor = tokens.surface),
        elevation = CardDefaults.cardElevation(defaultElevation = 0.dp),
        border = BorderStroke(1.dp, tokens.line),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 10.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            PersonaMonogramBadge(name = snapshot.displayName, sizeDp = 32)
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(
                        text = snapshot.displayName,
                        style = type.body.copy(fontWeight = FontWeight.Medium),
                        color = tokens.ink,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (timeLabel.isNotEmpty()) {
                        Text(
                            text = timeLabel,
                            style = type.meta.copy(fontSize = 10.5.sp),
                            color = tokens.ink3,
                        )
                    }
                }
                Text(
                    text = preview,
                    style = type.secondary,
                    color = tokens.ink2,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            TextButton(
                onClick = onRestore,
                enabled = enabled,
                modifier = Modifier.testTag("agent-soul-restore-${snapshot.id}"),
            ) {
                Text(
                    text = "切回",
                    style = type.secondary.copy(color = tokens.accent, fontWeight = FontWeight.SemiBold),
                )
            }
        }
    }
}

@Composable
private fun PersonaMonogramBadge(
    name: String,
    sizeDp: Int,
) {
    val tokens = LocalAmberTokens.current
    val type = LocalAmberType.current
    val initial = name.trim().firstOrNull()?.uppercaseChar()?.toString() ?: "A"
    Box(
        modifier = Modifier
            .size(sizeDp.dp)
            .clip(CircleShape)
            .background(tokens.accent.copy(alpha = 0.14f))
            .border(1.dp, tokens.accent.copy(alpha = 0.35f), CircleShape),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = initial,
            style = type.body.copy(
                fontWeight = FontWeight.Bold,
                fontSize = (sizeDp * 0.42f).sp,
            ),
            color = tokens.accent,
        )
    }
}

@Composable
private fun PersonaSourcePill(state: AgentSoulState) {
    val tokens = LocalAmberTokens.current
    val type = LocalAmberType.current
    val label = when {
        state.isDefault -> "默认"
        state.source.contains("chat", ignoreCase = true) ||
            state.source.contains("conversation", ignoreCase = true) -> "对话塑造"
        state.source.startsWith("ios") || state.source.startsWith("mac") || state.source.startsWith("web") -> "云端同步"
        else -> "自定义"
    }
    Box(
        modifier = Modifier
            .clip(CircleShape)
            .background(tokens.surface2)
            .border(1.dp, tokens.line, CircleShape)
            .padding(horizontal = 7.dp, vertical = 2.dp),
    ) {
        Text(
            text = label,
            style = type.tinyTag,
            color = tokens.ink2,
            maxLines = 1,
        )
    }
}

private data class PersonaSlotDescriptor(
    val slot: PersonaAvatarSlot,
    val title: String,
    val hint: String,
    val runtimeState: PersonaAvatarRuntimeState,
)

private val PersonaSlotDescriptors = listOf(
    PersonaSlotDescriptor(
        slot = PersonaAvatarSlot.IDLE,
        title = "待机小动作",
        hint = "静置每 6–12 秒轻动一次",
        runtimeState = PersonaAvatarRuntimeState.IDLE,
    ),
    PersonaSlotDescriptor(
        slot = PersonaAvatarSlot.WORKING,
        title = "执行任务",
        hint = "思考、生成、调用工具时循环",
        runtimeState = PersonaAvatarRuntimeState.WORKING,
    ),
    PersonaSlotDescriptor(
        slot = PersonaAvatarSlot.HANDOFF,
        title = "跨端接力",
        hint = "接力、委派或远程看屏时循环",
        runtimeState = PersonaAvatarRuntimeState.HANDOFF,
    ),
    PersonaSlotDescriptor(
        slot = PersonaAvatarSlot.SEARCHING,
        title = "搜索寻物",
        hint = "联网、检索记忆或文件时循环",
        runtimeState = PersonaAvatarRuntimeState.SEARCHING,
    ),
)

@Composable
private fun PersonaAvatarSlotsCard(
    avatarPack: PersonaAvatarStatePack,
    selectedSlot: PersonaAvatarSlot,
    busy: Boolean,
    onSelectPreview: (PersonaAvatarSlot) -> Unit,
    onImportSlot: (PersonaAvatarSlot) -> Unit,
    onClearSlot: (PersonaAvatarSlot) -> Unit,
    onClearAll: () -> Unit,
) {
    val tokens = LocalAmberTokens.current
    val type = LocalAmberType.current
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("agent-soul-dynamic-avatar-card"),
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(containerColor = tokens.surface),
        elevation = CardDefaults.cardElevation(defaultElevation = 0.dp),
        border = BorderStroke(1.dp, tokens.line),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    Text(
                        text = "动态头像",
                        style = type.body.copy(fontWeight = FontWeight.SemiBold),
                        color = tokens.ink,
                    )
                    Text(
                        text = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                            "支持 GIF / 动图 WebP / 静图，仅存本机，点状态行可实时预览"
                        } else {
                            "支持 GIF / 静图，仅存本机，点状态行可实时预览"
                        },
                        style = type.meta,
                        color = tokens.ink3,
                    )
                }
                if (avatarPack.hasAnyCustomAvatar) {
                    TextButton(
                        onClick = onClearAll,
                        enabled = !busy,
                        modifier = Modifier.testTag("agent-soul-clear-all-slots"),
                    ) {
                        Text(
                            text = "恢复默认",
                            style = type.secondary.copy(color = tokens.ink2, fontWeight = FontWeight.Medium),
                        )
                    }
                }
            }

            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                PersonaSlotDescriptors.forEach { descriptor ->
                    val asset: PersonaAvatarAsset? = avatarPack.assetForSlot(descriptor.slot)
                    val isLegacyIdle = descriptor.slot == PersonaAvatarSlot.IDLE &&
                        asset == null &&
                        avatarPack.legacyStaticBytes != null
                    val hasSlotMedia = asset != null || isLegacyIdle
                    val selected = selectedSlot == descriptor.slot
                    val slotStatusText = when {
                        asset != null && asset.isAnimated -> "已导入动图 · ${descriptor.hint}"
                        asset != null || isLegacyIdle -> "已导入静图 · ${descriptor.hint}"
                        descriptor.slot == PersonaAvatarSlot.IDLE -> "默认狐狸 · ${descriptor.hint}"
                        else -> "未配置（自动回退）· ${descriptor.hint}"
                    }

                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .background(
                                if (selected) tokens.accent.copy(alpha = 0.08f) else tokens.surface2.copy(alpha = 0.65f),
                            )
                            .border(
                                width = if (selected) 1.dp else 0.75.dp,
                                color = if (selected) tokens.accent.copy(alpha = 0.42f) else tokens.line,
                                shape = RoundedCornerShape(12.dp),
                            )
                            .clickable(role = Role.Button) {
                                onSelectPreview(descriptor.slot)
                            }
                            .padding(horizontal = 12.dp, vertical = 10.dp)
                            .testTag("agent-soul-slot-${descriptor.slot.key}"),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        // Static frame-0 thumbnail in list so only the top Hero medallion runs the active decoder.
                        AmberPersonaMedallion(
                            diameter = 36.dp,
                            generating = false,
                            avatar = if (isLegacyIdle) avatarPack.legacyStaticBytes else null,
                            animated = false,
                            runtimeState = descriptor.runtimeState,
                            avatarPack = PersonaAvatarStatePack(
                                assets = asset?.let { mapOf(descriptor.slot to it) }.orEmpty(),
                                legacyStaticBytes = if (isLegacyIdle) avatarPack.legacyStaticBytes else null,
                            ),
                        )

                        Column(
                            modifier = Modifier.weight(1f),
                            verticalArrangement = Arrangement.spacedBy(2.dp),
                        ) {
                            Text(
                                text = descriptor.title,
                                style = type.body.copy(
                                    fontSize = 14.sp,
                                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                                ),
                                color = tokens.ink,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                text = slotStatusText,
                                style = type.meta,
                                color = tokens.ink3,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }

                        Box(
                            modifier = Modifier
                                .clip(CircleShape)
                                .background(
                                    if (hasSlotMedia) tokens.surface else tokens.accent.copy(alpha = 0.14f),
                                )
                                .border(
                                    width = 0.75.dp,
                                    color = if (hasSlotMedia) tokens.line else tokens.accent.copy(alpha = 0.30f),
                                    shape = CircleShape,
                                )
                                .clickable(enabled = !busy, role = Role.Button) {
                                    onImportSlot(descriptor.slot)
                                }
                                .padding(horizontal = 10.dp, vertical = 5.dp)
                                .testTag("agent-soul-slot-import-${descriptor.slot.key}"),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                text = if (hasSlotMedia) "替换" else "导入",
                                style = type.meta.copy(
                                    fontWeight = FontWeight.Medium,
                                    color = if (hasSlotMedia) tokens.ink2 else tokens.accentLabel,
                                ),
                                maxLines = 1,
                            )
                        }

                        if (hasSlotMedia) {
                            Box(
                                modifier = Modifier
                                    .size(28.dp)
                                    .clip(CircleShape)
                                    .background(tokens.surface)
                                    .border(0.75.dp, tokens.line, CircleShape)
                                    .clickable(enabled = !busy, role = Role.Button) {
                                        onClearSlot(descriptor.slot)
                                    }
                                    .semantics { contentDescription = "清除${descriptor.title}头像" }
                                    .testTag("agent-soul-slot-clear-${descriptor.slot.key}"),
                                contentAlignment = Alignment.Center,
                            ) {
                                Icon(
                                    imageVector = Lucide.X,
                                    contentDescription = null,
                                    tint = tokens.ink3,
                                    modifier = Modifier.size(13.dp),
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}
