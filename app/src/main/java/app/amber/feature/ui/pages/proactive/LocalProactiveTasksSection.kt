package app.amber.feature.ui.pages.proactive

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import android.widget.Toast
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import app.amber.feature.ui.pages.personalagent.SpecialistBotAvatar
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.LineHeightStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.app.NotificationManagerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.amber.agent.CHAT_COMPLETED_NOTIFICATION_CHANNEL_ID
import app.amber.agent.R
import app.amber.agent.Screen
import app.amber.ai.provider.ModelType
import app.amber.core.repository.ConversationRepository
import app.amber.core.settings.Settings as AgentSettings
import app.amber.core.settings.getCurrentChatModel
import app.amber.core.settings.prefs.SettingsAggregator
import app.amber.core.utils.NotificationUtil
import app.amber.core.utils.appLocale
import app.amber.feature.bot.SpecialistBot
import app.amber.feature.bot.visibleBots
import app.amber.feature.bot.SpecialistBotStore
import app.amber.feature.cron.AgentCronManager
import app.amber.feature.cron.AgentCronTask
import app.amber.feature.cron.AgentCronTaskStatus
import app.amber.feature.cron.CronExpression
import app.amber.feature.cron.CronSchedulePreset
import app.amber.feature.cron.formatCronScheduleHumanReadable
import app.amber.feature.prompts.AgentSoulStore
import app.amber.feature.proactive.heartbeat.LocalHeartbeatConfig
import app.amber.feature.proactive.heartbeat.LocalHeartbeatDecisionCode
import app.amber.feature.proactive.heartbeat.LocalHeartbeatScheduler
import app.amber.feature.proactive.heartbeat.LocalHeartbeatStore
import app.amber.feature.proactive.heartbeat.formatMinutesAsHHmm
import app.amber.feature.proactive.heartbeat.parseHHmmToMinutes
import app.amber.feature.ui.components.ai.pickerModelsByProvider
import app.amber.feature.ui.components.ai.visibleForPicker
import app.amber.feature.ui.components.ui.CardGroup
import app.amber.feature.ui.components.ui.SubAgentAvatar
import app.amber.feature.ui.components.ui.Switch
import app.amber.feature.ui.components.ui.workspaceColors
import app.amber.feature.subagent.SubAgentRunStatus
import app.amber.feature.ui.context.LocalNavController
import app.amber.feature.ui.pages.setting.SettingCardGroup
import app.amber.feature.ui.pages.setting.SettingSegmentedChoice
import app.amber.feature.ui.pages.setting.settingSingleLine
import app.amber.feature.ui.pages.setting.settingTwoLine
import app.amber.feature.ui.theme.LocalAmberTokens
import app.amber.feature.ui.theme.LocalAmberType
import app.amber.feature.ui.theme.LocalThemeDesign
import com.composables.icons.lucide.ChevronRight
import com.composables.icons.lucide.Lucide
import com.composables.icons.lucide.MessageSquare
import com.composables.icons.lucide.Pencil
import com.composables.icons.lucide.Play
import com.composables.icons.lucide.Plus
import com.composables.icons.lucide.Trash2
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import org.koin.compose.koinInject
import java.text.DateFormat
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Date
import kotlin.uuid.Uuid

/**
 * Adds the on-device proactive task groups to a [LazyColumn]:
 * 1. Scheduled tasks (with optional slim model-setup hint right above when unconfigured)
 * 2. Auto check-in (collapses cleanly when off; low-frequency options and permissions tucked in a sheet)
 */
internal fun LazyListScope.localProactiveTasksItems(
    onOpenConversation: (String) -> Unit,
) {
    item(key = "local_scheduled_tasks") {
        LocalScheduledTasksSection(onOpenConversation = onOpenConversation)
    }
    item(key = "local_heartbeat") {
        LocalHeartbeatSettingsSection(onOpenConversation = onOpenConversation)
    }
}

@Composable
internal fun LocalScheduledTasksSection(
    onOpenConversation: (String) -> Unit,
    cronManager: AgentCronManager = koinInject(),
    settingsStore: SettingsAggregator = koinInject(),
    specialistBotStore: SpecialistBotStore = koinInject(),
    agentSoulStore: AgentSoulStore = koinInject(),
) {
    val settings by settingsStore.settingsFlow.collectAsStateWithLifecycle()
    val allBots by specialistBotStore.bots.collectAsStateWithLifecycle()
    val specialistBots = remember(allBots) { allBots.visibleBots() }
    val soulState by agentSoulStore.state.collectAsStateWithLifecycle()
    val mainPersonaName = soulState.displayName.trim().ifEmpty { AgentSoulStore.DEFAULT_DISPLAY_NAME }
    val botsById = remember(allBots) { allBots.associateBy { it.id } }
    val workspace = workspaceColors()
    val tokens = LocalAmberTokens.current
    val type = LocalAmberType.current
    val context = LocalContext.current
    val isChinese = remember(context) {
        context.appLocale().language.startsWith("zh", ignoreCase = true)
    }
    val tasks by produceState<List<AgentCronTask>>(initialValue = emptyList(), cronManager) {
        value = cronManager.listTasksSnapshot()
        cronManager.tasksFlow.collect { value = it }
    }
    val scope = rememberCoroutineScope()

    var editingTask by remember { mutableStateOf<AgentCronTask?>(null) }
    var showCreateSheet by remember { mutableStateOf(false) }
    var detailTaskId by rememberSaveable { mutableStateOf<String?>(null) }
    var deleteTask by remember { mutableStateOf<AgentCronTask?>(null) }

    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        LocalProactiveModelSetup(settings)

        SettingCardGroup(
            title = stringResource(R.string.local_proactive_tasks_card_title),
            headerTrailing = {
                Row(
                    modifier = Modifier
                        .clip(CircleShape)
                        .clickable(role = Role.Button) { showCreateSheet = true }
                        .padding(horizontal = 8.dp, vertical = 4.dp)
                        .testTag("local-proactive-add-task"),
                    horizontalArrangement = Arrangement.spacedBy(3.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(
                        imageVector = Lucide.Plus,
                        contentDescription = null,
                        tint = tokens.accentLabel,
                        modifier = Modifier.size(14.dp),
                    )
                    Text(
                        text = stringResource(R.string.local_proactive_tasks_add),
                        style = type.meta.copy(fontWeight = FontWeight.Medium),
                        color = tokens.accentLabel,
                    )
                }
            },
        ) {
            if (tasks.isEmpty()) {
                rawItem {
                    Text(
                        text = stringResource(R.string.local_proactive_tasks_empty),
                        style = type.secondary,
                        color = workspace.muted,
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 10.dp),
                    )
                }
            } else {
                tasks.forEach { task ->
                    val humanSchedule = remember(task.cronExpression, isChinese) {
                        formatCronScheduleHumanReadable(task.cronExpression, isChinese)
                    }
                    val statusSuffix = when (task.lastStatus) {
                        AgentCronTaskStatus.Queued -> stringResource(R.string.local_proactive_status_queued)
                        AgentCronTaskStatus.Running -> stringResource(R.string.local_proactive_status_running)
                        AgentCronTaskStatus.Failed -> stringResource(R.string.local_proactive_status_failed)
                        AgentCronTaskStatus.Idle, AgentCronTaskStatus.Succeeded -> null
                    }
                    val hasError = !task.lastError.isNullOrBlank()
                    val summaryText = task.lastResultSummary?.takeIf { it.isNotBlank() }
                    val pixelHelper = task.resolvedPixelHelperName()
                    LaunchedEffect(task.id, task.pixelHelperName) {
                        if (task.pixelHelperName.isNullOrBlank()) {
                            cronManager.ensurePixelHelperAssigned(task.id)
                        }
                    }

                    item(
                        onClick = { detailTaskId = task.id },
                        modifier = Modifier.settingTwoLine(),
                        leadingContent = {
                            SubAgentAvatar(
                                id = "dq:$pixelHelper|cron:${task.id}",
                                name = pixelHelper,
                                avatarSize = 26.dp,
                                status = if (task.lastStatus == AgentCronTaskStatus.Running) {
                                    SubAgentRunStatus.RUNNING
                                } else {
                                    null
                                },
                                showBadgeBackground = true,
                            )
                        },
                        headlineContent = {
                            Text(
                                text = task.title,
                                color = if (task.enabled) workspace.ink else workspace.muted,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        },
                        supportingContent = {
                            val boundBot = task.targetBotId?.let { botsById[it] }
                            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                                    if (boundBot != null) SpecialistBotAvatar(boundBot.avatarPath, boundBot.avatarEmoji, 18.dp)
                                    Text(
                                        text = buildString {
                                            if (boundBot != null) {
                                                append("${boundBot.name} · ")
                                            } else {
                                                append("$pixelHelper · ")
                                            }
                                            append(humanSchedule)
                                            if (statusSuffix != null) {
                                                append(" · ")
                                                append(statusSuffix)
                                            }
                                        },
                                        color = if (task.lastStatus == AgentCronTaskStatus.Failed) {
                                            workspace.red
                                        } else {
                                            workspace.muted
                                        },
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                                if (hasError) {
                                    Text(
                                        text = task.lastError.orEmpty(),
                                        style = type.meta,
                                        color = workspace.red,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                } else if (summaryText != null) {
                                    Text(
                                        text = summaryText,
                                        style = type.meta,
                                        color = workspace.faint,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            }
                        },
                        trailingContent = {
                            Switch(
                                checked = task.enabled,
                                onCheckedChange = { enabled ->
                                    scope.launch { cronManager.updateTask(task.id, enabled = enabled) }
                                },
                                modifier = Modifier.semantics { contentDescription = task.title },
                            )
                        },
                    )
                }
            }
        }
    }

    if (showCreateSheet) {
        LocalTaskEditorSheet(
            initialTask = null,
            specialistBots = specialistBots,
            mainPersonaName = mainPersonaName,
            onDismiss = { showCreateSheet = false },
            onSubmit = { title, prompt, expression, targetBotId ->
                scope.launch {
                    cronManager.createTask(
                        title = title,
                        prompt = prompt,
                        cronExpression = expression,
                        timezoneId = ZoneId.systemDefault().id,
                        enabled = true,
                        targetBotId = targetBotId,
                    )
                    showCreateSheet = false
                }
            },
        )
    }

    editingTask?.let { task ->
        LocalTaskEditorSheet(
            initialTask = task,
            specialistBots = allBots.filter { !it.archived || it.id == task.targetBotId }.sortedByDescending { it.pinned },
            mainPersonaName = mainPersonaName,
            onDismiss = { editingTask = null },
            onSubmit = { title, prompt, expression, targetBotId ->
                scope.launch {
                    cronManager.updateTask(
                        id = task.id,
                        title = title,
                        prompt = prompt,
                        cronExpression = expression,
                        timezoneId = task.timezoneId,
                        targetBotId = targetBotId,
                        clearTargetBot = targetBotId == null,
                    )
                    editingTask = null
                }
            },
        )
    }

    tasks.firstOrNull { it.id == detailTaskId }?.let { task ->
        val boundBot = task.targetBotId?.let { botsById[it] }
        LocalTaskDetailSheet(
            task = task,
            boundBot = boundBot,
            isChinese = isChinese,
            onDismiss = { detailTaskId = null },
            onEdit = {
                detailTaskId = null
                editingTask = task
            },
            onOpenConversation = {
                detailTaskId = null
                onOpenConversation(boundBot?.conversationId ?: task.conversationId)
            },
            onRunNow = {
                scope.launch { cronManager.runTaskNow(task.id) }
                detailTaskId = null
            },
            onDelete = {
                detailTaskId = null
                deleteTask = task
            },
        )
    }

    deleteTask?.let { task ->
        AlertDialog(
            onDismissRequest = { deleteTask = null },
            title = { Text(stringResource(R.string.setting_cron_tasks_delete_title)) },
            text = { Text(stringResource(R.string.setting_cron_tasks_delete_message, task.title)) },
            confirmButton = {
                TextButton(
                    onClick = {
                        scope.launch {
                            cronManager.deleteTask(task.id)
                            deleteTask = null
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
                TextButton(onClick = { deleteTask = null }) {
                    Text(stringResource(R.string.cancel))
                }
            },
        )
    }
}

@Composable
internal fun LocalProactiveModelSetup(settings: AgentSettings) {
    if (settings.init || settings.getCurrentChatModel() != null) return
    val canChooseModel = remember(settings.providers, settings.hiddenModelIds) {
        settings.providers.filter { it.enabled }.visibleForPicker(settings.hiddenModelIds, null)
            .pickerModelsByProvider(ModelType.CHAT, preferredInputModality = null)
            .values.any { it.isNotEmpty() }
    }
    val navController = LocalNavController.current
    val workspace = workspaceColors()
    val type = LocalAmberType.current
    val shape = RoundedCornerShape(LocalThemeDesign.current?.components?.cardRadius?.toFloat()?.dp ?: 14.dp)

    Surface(
        onClick = {
            navController.navigate(if (canChooseModel) Screen.SettingModels else Screen.SettingProvider)
        },
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 6.dp),
        shape = shape,
        color = workspace.amberContainer,
        border = BorderStroke(1.dp, workspace.amber.copy(alpha = 0.22f)),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 48.dp)
                .padding(horizontal = 14.dp, vertical = 10.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = stringResource(
                    if (canChooseModel) R.string.local_proactive_model_choose_hint
                    else R.string.local_proactive_model_missing,
                ),
                style = type.secondary,
                color = workspace.ink,
                modifier = Modifier.weight(1f),
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            Row(
                horizontalArrangement = Arrangement.spacedBy(2.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = stringResource(
                        if (canChooseModel) R.string.local_proactive_model_choose_action
                        else R.string.local_proactive_model_setup_action,
                    ),
                    style = type.meta.copy(fontWeight = FontWeight.Medium),
                    color = workspace.amber,
                )
                Icon(
                    imageVector = Lucide.ChevronRight,
                    contentDescription = null,
                    tint = workspace.amber,
                    modifier = Modifier.size(15.dp),
                )
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun LocalTaskEditorSheet(
    initialTask: AgentCronTask?,
    specialistBots: List<SpecialistBot>,
    mainPersonaName: String,
    onDismiss: () -> Unit,
    onSubmit: (title: String, prompt: String, cronExpression: String, targetBotId: String?) -> Unit,
) {
    val workspace = workspaceColors()
    val type = LocalAmberType.current
    val initialPreset = remember(initialTask) {
        if (initialTask == null) {
            CronSchedulePreset.DAILY_MORNING
        } else {
            CronSchedulePreset.fromExpression(initialTask.cronExpression)
        }
    }
    var titleDraft by remember(initialTask) { mutableStateOf(initialTask?.title.orEmpty()) }
    var promptDraft by remember(initialTask) { mutableStateOf(initialTask?.prompt.orEmpty()) }
    var selectedPreset by remember(initialTask) { mutableStateOf(initialPreset) }
    var customExpression by remember(initialTask) {
        mutableStateOf(
            initialTask?.cronExpression ?: CronSchedulePreset.DAILY_MORNING.cronExpression,
        )
    }
    var targetBotDraft by remember(initialTask) { mutableStateOf(initialTask?.targetBotId) }
    val selectedTargetBotId = targetBotDraft?.takeIf { id -> specialistBots.any { it.id == id } }
    var validationError by remember { mutableStateOf<String?>(null) }

    val effectiveExpression = if (selectedPreset == CronSchedulePreset.CUSTOM) {
        customExpression.trim()
    } else {
        selectedPreset.cronExpression
    }
    val nextPreview = remember(effectiveExpression) {
        runCatching {
            val parsed = CronExpression.parse(effectiveExpression)
            parsed.nextRunAfter(System.currentTimeMillis(), ZoneId.systemDefault())
        }.getOrNull()
    }

    val promptRequiredMsg = stringResource(R.string.local_proactive_prompt_required)
    val invalidExprMsg = stringResource(R.string.local_proactive_expr_invalid)

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = workspace.paper,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .imePadding()
                .verticalScroll(rememberScrollState())
                .padding(start = 20.dp, end = 20.dp, bottom = 28.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Text(
                text = stringResource(
                    if (initialTask == null) R.string.local_proactive_tasks_create_title
                    else R.string.local_proactive_tasks_edit,
                ),
                style = MaterialTheme.typography.titleLarge,
                color = workspace.ink,
            )

            OutlinedTextField(
                value = promptDraft,
                onValueChange = {
                    promptDraft = it
                    validationError = null
                },
                label = { Text(stringResource(R.string.local_proactive_tasks_prompt_label)) },
                placeholder = { Text(stringResource(R.string.local_proactive_tasks_prompt_placeholder)) },
                minLines = 2,
                maxLines = 4,
                modifier = Modifier.fillMaxWidth(),
            )

            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = stringResource(R.string.local_proactive_tasks_schedule_label),
                    style = type.secondary.copy(fontWeight = FontWeight.Medium),
                    color = workspace.ink,
                )
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    val presetItems = listOf(
                        CronSchedulePreset.DAILY_MORNING to R.string.local_proactive_preset_daily_morning,
                        CronSchedulePreset.WEEKDAY_MORNING to R.string.local_proactive_preset_weekday_morning,
                        CronSchedulePreset.DAILY_EVENING to R.string.local_proactive_preset_daily_evening,
                        CronSchedulePreset.HOURLY to R.string.local_proactive_preset_hourly,
                        CronSchedulePreset.CUSTOM to R.string.local_proactive_preset_custom,
                    )
                    presetItems.forEach { (preset, labelRes) ->
                        FilterChip(
                            selected = selectedPreset == preset,
                            onClick = {
                                selectedPreset = preset
                                if (preset != CronSchedulePreset.CUSTOM) {
                                    customExpression = preset.cronExpression
                                }
                                validationError = null
                            },
                            label = { Text(stringResource(labelRes)) },
                            modifier = Modifier.heightIn(min = 38.dp),
                        )
                    }
                }
                AnimatedVisibility(visible = selectedPreset == CronSchedulePreset.CUSTOM) {
                    OutlinedTextField(
                        value = customExpression,
                        onValueChange = {
                            customExpression = it
                            validationError = null
                        },
                        label = { Text(stringResource(R.string.local_proactive_custom_expr_label)) },
                        placeholder = { Text(stringResource(R.string.local_proactive_custom_expr_placeholder)) },
                        singleLine = true,
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = 4.dp),
                    )
                }
                if (nextPreview != null) {
                    Text(
                        text = stringResource(
                            R.string.local_proactive_next_preview,
                            formatTimeFriendly(nextPreview),
                        ),
                        style = type.meta,
                        color = workspace.muted,
                    )
                }
            }

            OutlinedTextField(
                value = titleDraft,
                onValueChange = {
                    titleDraft = it
                    validationError = null
                },
                label = { Text(stringResource(R.string.local_proactive_tasks_title_label)) },
                placeholder = { Text(stringResource(R.string.local_proactive_tasks_title_placeholder)) },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )

            if (specialistBots.isNotEmpty()) {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = stringResource(R.string.local_proactive_target_bot_label),
                        style = type.secondary.copy(fontWeight = FontWeight.Medium),
                        color = workspace.ink,
                    )
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        FilterChip(
                            selected = selectedTargetBotId == null,
                            onClick = { targetBotDraft = null },
                            label = {
                                Text(
                                    stringResource(
                                        R.string.local_proactive_target_bot_main,
                                        mainPersonaName,
                                    ),
                                )
                            },
                            modifier = Modifier.heightIn(min = 38.dp),
                        )
                        specialistBots.forEach { bot ->
                            FilterChip(
                                selected = selectedTargetBotId == bot.id,
                                onClick = { targetBotDraft = bot.id },
                                leadingIcon = { SpecialistBotAvatar(bot.avatarPath, bot.avatarEmoji, 20.dp) },
                                label = { Text(bot.name) },
                                modifier = Modifier.heightIn(min = 38.dp),
                            )
                        }
                    }
                }
            }

            validationError?.let { err ->
                Text(
                    text = err,
                    style = type.secondary,
                    color = workspace.red,
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                TextButton(
                    onClick = onDismiss,
                    modifier = Modifier.heightIn(min = 44.dp),
                ) {
                    Text(stringResource(R.string.cancel))
                }
                Button(
                    onClick = {
                        val cleanPrompt = promptDraft.trim()
                        if (cleanPrompt.isBlank()) {
                            validationError = promptRequiredMsg
                            return@Button
                        }
                        val valid = runCatching {
                            CronExpression.parse(effectiveExpression)
                                .nextRunAfter(System.currentTimeMillis(), ZoneId.systemDefault())
                        }.getOrNull() != null
                        if (!valid) {
                            validationError = invalidExprMsg
                            return@Button
                        }
                        onSubmit(titleDraft.trim(), cleanPrompt, effectiveExpression, selectedTargetBotId)
                    },
                    modifier = Modifier.heightIn(min = 44.dp),
                ) {
                    Text(
                        stringResource(
                            if (initialTask == null) R.string.local_proactive_tasks_create
                            else R.string.local_proactive_tasks_save,
                        ),
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun LocalTaskDetailSheet(
    task: AgentCronTask,
    boundBot: SpecialistBot?,
    isChinese: Boolean,
    onDismiss: () -> Unit,
    onEdit: () -> Unit,
    onOpenConversation: () -> Unit,
    onRunNow: () -> Unit,
    onDelete: () -> Unit,
) {
    val workspace = workspaceColors()
    val type = LocalAmberType.current
    val humanSchedule = remember(task.cronExpression, isChinese) {
        formatCronScheduleHumanReadable(task.cronExpression, isChinese)
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = workspace.paper,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(start = 20.dp, end = 20.dp, bottom = 28.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(
                    text = task.title,
                    style = MaterialTheme.typography.titleLarge,
                    color = workspace.ink,
                )
                val metaLine = buildString {
                    if (boundBot != null) {
                        append("${boundBot.name} · ")
                    }
                    append(humanSchedule)
                    task.nextRunAtMs?.takeIf { task.enabled && it > 0L }?.let { next ->
                        append(" · ")
                        append(stringResource(R.string.local_proactive_next_preview, formatTimeFriendly(next)))
                    }
                }
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    if (boundBot != null) SpecialistBotAvatar(boundBot.avatarPath, boundBot.avatarEmoji, 18.dp)
                    Text(
                        text = metaLine,
                        style = type.secondary,
                        color = workspace.muted,
                    )
                }
            }

            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(12.dp),
                color = workspace.row,
            ) {
                Text(
                    text = task.prompt,
                    style = type.body,
                    color = workspace.ink,
                    modifier = Modifier.padding(14.dp),
                )
            }

            task.lastError?.takeIf { it.isNotBlank() }?.let { err ->
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(12.dp),
                    color = workspace.redContainer,
                ) {
                    Column(
                        modifier = Modifier.padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Text(
                            text = stringResource(R.string.local_proactive_status_failed),
                            style = type.meta.copy(fontWeight = FontWeight.Medium),
                            color = workspace.red,
                        )
                        Text(
                            text = err,
                            style = type.secondary,
                            color = workspace.ink,
                        )
                    }
                }
            } ?: task.lastResultSummary?.takeIf { it.isNotBlank() }?.let { summary ->
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(12.dp),
                    color = workspace.row,
                ) {
                    Column(
                        modifier = Modifier.padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Text(
                            text = buildString {
                                append(stringResource(R.string.local_proactive_detail_summary))
                                task.lastRunAtMs?.takeIf { it > 0L }?.let { ts ->
                                    append(" · ")
                                    append(formatTimeFriendly(ts))
                                }
                            },
                            style = type.meta,
                            color = workspace.muted,
                        )
                        Text(
                            text = summary,
                            style = type.secondary,
                            color = workspace.ink,
                            maxLines = 4,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Button(
                    onClick = onOpenConversation,
                    modifier = Modifier
                        .weight(1f)
                        .heightIn(min = 44.dp),
                ) {
                    Icon(
                        imageVector = Lucide.MessageSquare,
                        contentDescription = null,
                        modifier = Modifier
                            .padding(end = 6.dp)
                            .size(15.dp),
                    )
                    Text(stringResource(R.string.local_proactive_view_result))
                }
                OutlinedButton(
                    onClick = onRunNow,
                    modifier = Modifier
                        .weight(1f)
                        .heightIn(min = 44.dp),
                ) {
                    Icon(
                        imageVector = Lucide.Play,
                        contentDescription = null,
                        modifier = Modifier
                            .padding(end = 6.dp)
                            .size(15.dp),
                    )
                    Text(stringResource(R.string.setting_cron_tasks_run_now))
                }
            }

            HorizontalDivider(
                thickness = 0.5.dp,
                color = workspace.hairline.copy(alpha = 0.5f),
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                TextButton(
                    onClick = onEdit,
                    modifier = Modifier.heightIn(min = 44.dp),
                ) {
                    Icon(
                        imageVector = Lucide.Pencil,
                        contentDescription = null,
                        modifier = Modifier
                            .padding(end = 6.dp)
                            .size(15.dp),
                    )
                    Text(stringResource(R.string.local_proactive_tasks_edit_action))
                }
                TextButton(
                    onClick = onDelete,
                    modifier = Modifier.heightIn(min = 44.dp),
                ) {
                    Icon(
                        imageVector = Lucide.Trash2,
                        contentDescription = null,
                        tint = workspace.red,
                        modifier = Modifier
                            .padding(end = 6.dp)
                            .size(15.dp),
                    )
                    Text(
                        text = stringResource(R.string.delete),
                        color = workspace.red,
                    )
                }
            }
        }
    }
}

@Composable
internal fun LocalHeartbeatSettingsSection(
    onOpenConversation: (String) -> Unit,
    store: LocalHeartbeatStore = koinInject(),
    scheduler: LocalHeartbeatScheduler = koinInject(),
) {
    val workspace = workspaceColors()
    val tokens = LocalAmberTokens.current
    val type = LocalAmberType.current
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val snapshot = store.snapshotFlow.collectAsStateWithLifecycle(initialValue = null).value ?: return
    val config = snapshot.config
    val state = snapshot.state
    val scope = rememberCoroutineScope()

    var batteryOptIgnored by remember { mutableStateOf(isIgnoringBatteryOptimizations(context)) }
    var exactAlarmGranted by remember { mutableStateOf(LocalHeartbeatScheduler.exactAlarmAllowed(context)) }
    var notificationsEnabled by remember { mutableStateOf(areNotificationsEnabled(context)) }
    DisposableEffect(lifecycleOwner, context) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                batteryOptIgnored = isIgnoringBatteryOptimizations(context)
                exactAlarmGranted = LocalHeartbeatScheduler.exactAlarmAllowed(context)
                notificationsEnabled = areNotificationsEnabled(context)
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    val hasMissingPermissions = !batteryOptIgnored || !exactAlarmGranted || !notificationsEnabled

    var showPromptSheet by rememberSaveable { mutableStateOf(false) }
    var promptSheetRunAfterSave by rememberSaveable { mutableStateOf(false) }
    var showMoreSettingsSheet by rememberSaveable { mutableStateOf(false) }
    var justTriggered by remember { mutableStateOf(false) }
    var actionError by remember { mutableStateOf<String?>(null) }

    val usedToday = state.effectiveBudgetUsedOn(LocalDate.now().toString())
    val hasActivePrompt = config.periodicCheckInEnabled && config.periodicCheckInPrompt.isNotBlank()

    fun runAction(action: suspend () -> Unit) {
        actionError = null
        scope.launch {
            try {
                action()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                actionError = error.localizedMessage ?: error.javaClass.simpleName
            }
        }
    }

    fun persistAndSync(transform: (LocalHeartbeatConfig) -> LocalHeartbeatConfig) {
        justTriggered = false
        runAction {
            store.updateConfig(transform)
            scheduler.syncSchedule()
        }
    }

    val masterTitle = stringResource(R.string.local_heartbeat_master_title)
    val intervalLabelStyle = MaterialTheme.typography.bodySmall.copy(
        lineHeightStyle = LineHeightStyle(
            alignment = LineHeightStyle.Alignment.Center,
            trim = LineHeightStyle.Trim.None,
        ),
    )

    SettingCardGroup(title = stringResource(R.string.local_heartbeat_card_title)) {
        item(
            modifier = Modifier.settingTwoLine(),
            headlineContent = { Text(masterTitle) },
            supportingContent = {
                Text(
                    text = stringResource(R.string.local_heartbeat_master_desc),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            },
            trailingContent = {
                Switch(
                    checked = config.enabled,
                    onCheckedChange = { checked ->
                        persistAndSync { it.copy(enabled = checked) }
                    },
                    modifier = Modifier.semantics { contentDescription = masterTitle },
                )
            },
        )

        AnimatedVisibility(
            visible = config.enabled,
            enter = expandVertically() + fadeIn(),
            exit = shrinkVertically() + fadeOut(),
        ) {
            Column(modifier = Modifier.fillMaxWidth()) {
                this@SettingCardGroup.item(
                    onClick = {
                        promptSheetRunAfterSave = false
                        showPromptSheet = true
                    },
                    modifier = Modifier.settingTwoLine(),
                    headlineContent = { Text(stringResource(R.string.local_heartbeat_prompt_row_title)) },
                    supportingContent = {
                        Text(
                            text = if (hasActivePrompt) {
                                config.periodicCheckInPrompt
                            } else {
                                stringResource(R.string.local_heartbeat_prompt_row_empty)
                            },
                            color = if (hasActivePrompt) workspace.muted else workspace.faint,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    },
                    trailingContent = {
                        Icon(
                            imageVector = Lucide.ChevronRight,
                            contentDescription = null,
                            tint = workspace.faint,
                            modifier = Modifier.size(16.dp),
                        )
                    },
                )

                this@SettingCardGroup.item(
                    headlineContent = { Text(stringResource(R.string.local_heartbeat_interval_title)) },
                    supportingContent = {
                        SettingSegmentedChoice(
                            options = LocalHeartbeatConfig.INTERVAL_PRESETS_MINUTES,
                            selected = config.intervalMinutes,
                            onSelected = { minutes ->
                                persistAndSync { it.copy(intervalMinutes = minutes) }
                            },
                            modifier = Modifier.padding(top = 4.dp, bottom = 2.dp),
                        ) { minutes ->
                            val labelRes = when (minutes) {
                                30 -> R.string.local_heartbeat_interval_30m
                                60 -> R.string.local_heartbeat_interval_1h
                                else -> R.string.local_heartbeat_interval_2h
                            }
                            Text(
                                text = stringResource(labelRes),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(vertical = 7.dp),
                                style = intervalLabelStyle,
                                textAlign = TextAlign.Center,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    },
                )

                val moreSummary = if (config.quietHoursEnabled) {
                    stringResource(
                        R.string.local_heartbeat_more_summary_quiet,
                        formatMinutesAsHHmm(config.quietStartMinutes),
                        formatMinutesAsHHmm(config.quietEndMinutes),
                        config.dailyBudget,
                    )
                } else {
                    stringResource(R.string.local_heartbeat_more_summary_budget, config.dailyBudget)
                }

                this@SettingCardGroup.item(
                    onClick = { showMoreSettingsSheet = true },
                    modifier = Modifier.settingTwoLine(),
                    headlineContent = { Text(stringResource(R.string.local_heartbeat_more_settings)) },
                    supportingContent = {
                        Text(
                            text = moreSummary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    },
                    trailingContent = {
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            if (hasMissingPermissions) {
                                Box(
                                    modifier = Modifier
                                        .size(6.dp)
                                        .clip(CircleShape)
                                        .background(workspace.amber),
                                )
                                Text(
                                    text = stringResource(R.string.local_heartbeat_permissions_badge),
                                    style = type.meta,
                                    color = workspace.amber,
                                )
                            }
                            Icon(
                                imageVector = Lucide.ChevronRight,
                                contentDescription = null,
                                tint = workspace.faint,
                                modifier = Modifier.size(16.dp),
                            )
                        }
                    },
                )

                this@SettingCardGroup.rawItem(modifier = Modifier.settingSingleLine()) {
                    val hasConversation = if (state.lastPeriodicCheckInAtMs != null) {
                        val conversations = koinInject<ConversationRepository>()
                        val exists by produceState(
                            false,
                            state.heartbeatConversationId,
                            state.lastTriggeredAtMs,
                        ) {
                            val id = runCatching { Uuid.parse(state.heartbeatConversationId) }.getOrNull()
                            value = id != null && conversations.existsConversationById(id)
                        }
                        exists
                    } else {
                        false
                    }

                    val statusText = when {
                        justTriggered -> stringResource(R.string.local_heartbeat_status_checking)
                        state.lastDecision == LocalHeartbeatDecisionCode.EXECUTION_FAILED ->
                            stringResource(R.string.local_heartbeat_status_failed)
                        state.lastHeartbeatAtMs != null && state.nextScheduledAtMs != null ->
                            stringResource(
                                R.string.local_heartbeat_status_last_next,
                                formatTimeFriendly(state.lastHeartbeatAtMs),
                                formatTimeFriendly(state.nextScheduledAtMs),
                            )
                        state.nextScheduledAtMs != null ->
                            stringResource(
                                R.string.local_heartbeat_status_next,
                                formatTimeFriendly(state.nextScheduledAtMs),
                            )
                        state.lastHeartbeatAtMs != null ->
                            stringResource(
                                R.string.local_heartbeat_status_last,
                                formatTimeFriendly(state.lastHeartbeatAtMs),
                            )
                        else -> stringResource(R.string.local_heartbeat_status_active)
                    }
                    val statusColor = when {
                        justTriggered -> tokens.accentLabel
                        state.lastDecision == LocalHeartbeatDecisionCode.EXECUTION_FAILED -> workspace.red
                        else -> workspace.faint
                    }

                    Column(
                        modifier = Modifier.fillMaxWidth(),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = statusText,
                                style = type.meta,
                                color = statusColor,
                                modifier = Modifier.weight(1f),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            if (hasConversation) {
                                Text(
                                    text = stringResource(R.string.local_heartbeat_view_result),
                                    style = type.meta.copy(fontWeight = FontWeight.Medium),
                                    color = workspace.muted,
                                    modifier = Modifier
                                        .clip(CircleShape)
                                        .clickable(role = Role.Button) {
                                            onOpenConversation(state.heartbeatConversationId)
                                        }
                                        .padding(horizontal = 8.dp, vertical = 6.dp),
                                )
                            }
                            Text(
                                text = stringResource(R.string.local_heartbeat_run_now),
                                style = type.meta.copy(fontWeight = FontWeight.Medium),
                                color = tokens.accentLabel,
                                modifier = Modifier
                                    .clip(CircleShape)
                                    .clickable(role = Role.Button) {
                                        if (hasActivePrompt) {
                                            runAction {
                                                scheduler.triggerNow("manual_check")
                                                justTriggered = true
                                            }
                                        } else {
                                            promptSheetRunAfterSave = true
                                            showPromptSheet = true
                                        }
                                    }
                                    .padding(horizontal = 8.dp, vertical = 6.dp)
                                    .testTag("local-heartbeat-run-now"),
                            )
                        }
                        actionError?.let { err ->
                            Text(
                                text = err,
                                style = type.meta,
                                color = workspace.red,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
            }
        }
    }

    if (showPromptSheet) {
        LocalCheckInPromptSheet(
            initialPrompt = config.periodicCheckInPrompt,
            runAfterSave = promptSheetRunAfterSave,
            onDismiss = {
                showPromptSheet = false
                promptSheetRunAfterSave = false
            },
            onSave = { newPrompt, runNow ->
                val clean = newPrompt.trim()
                showPromptSheet = false
                promptSheetRunAfterSave = false
                runAction {
                    store.updateConfig { current ->
                        current.copy(
                            periodicCheckInEnabled = clean.isNotBlank(),
                            periodicCheckInPrompt = clean,
                        )
                    }
                    if (runNow && clean.isNotBlank()) {
                        scheduler.triggerNow("manual_check")
                        justTriggered = true
                    } else {
                        scheduler.reschedule()
                    }
                }
            },
        )
    }

    if (showMoreSettingsSheet) {
        LocalHeartbeatMoreSettingsSheet(
            config = config,
            usedToday = usedToday,
            batteryOptIgnored = batteryOptIgnored,
            exactAlarmGranted = exactAlarmGranted,
            notificationsEnabled = notificationsEnabled,
            onDismiss = { showMoreSettingsSheet = false },
            onUpdateConfig = { transform -> persistAndSync(transform) },
            onRequestBattery = { openIgnoreBatteryOptimizationSettings(context) },
            onRequestAlarm = { openExactAlarmSettings(context) },
            onRequestNotification = { openAppNotificationSettings(context) },
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun LocalCheckInPromptSheet(
    initialPrompt: String,
    runAfterSave: Boolean,
    onDismiss: () -> Unit,
    onSave: (prompt: String, runNow: Boolean) -> Unit,
) {
    val workspace = workspaceColors()
    val type = LocalAmberType.current
    var draft by remember(initialPrompt) { mutableStateOf(initialPrompt) }
    val canSubmit = !runAfterSave || draft.isNotBlank()

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = workspace.paper,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .imePadding()
                .padding(start = 20.dp, end = 20.dp, bottom = 28.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                text = stringResource(R.string.local_heartbeat_prompt_sheet_title),
                style = MaterialTheme.typography.titleLarge,
                color = workspace.ink,
            )
            if (runAfterSave) {
                Text(
                    text = stringResource(R.string.local_heartbeat_prompt_run_hint),
                    style = type.secondary,
                    color = workspace.muted,
                )
            }
            OutlinedTextField(
                value = draft,
                onValueChange = { draft = it },
                placeholder = { Text(stringResource(R.string.local_heartbeat_prompt_placeholder)) },
                minLines = 3,
                maxLines = 5,
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("local-heartbeat-prompt-input"),
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (initialPrompt.isNotBlank() && !runAfterSave) {
                    TextButton(
                        onClick = { onSave("", false) },
                        modifier = Modifier.heightIn(min = 44.dp),
                    ) {
                        Text(
                            text = stringResource(R.string.local_heartbeat_clear),
                            color = workspace.red,
                        )
                    }
                } else {
                    Spacer(Modifier.size(1.dp))
                }
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    TextButton(
                        onClick = onDismiss,
                        modifier = Modifier.heightIn(min = 44.dp),
                    ) {
                        Text(stringResource(R.string.cancel))
                    }
                    Button(
                        onClick = { onSave(draft, runAfterSave) },
                        enabled = canSubmit,
                        modifier = Modifier.heightIn(min = 44.dp),
                    ) {
                        Text(
                            stringResource(
                                if (runAfterSave) R.string.local_heartbeat_save_and_run
                                else R.string.local_proactive_tasks_save,
                            ),
                        )
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun LocalHeartbeatMoreSettingsSheet(
    config: LocalHeartbeatConfig,
    usedToday: Int,
    batteryOptIgnored: Boolean,
    exactAlarmGranted: Boolean,
    notificationsEnabled: Boolean,
    onDismiss: () -> Unit,
    onUpdateConfig: ((LocalHeartbeatConfig) -> LocalHeartbeatConfig) -> Unit,
    onRequestBattery: () -> Unit,
    onRequestAlarm: () -> Unit,
    onRequestNotification: () -> Unit,
) {
    val workspace = workspaceColors()
    val tokens = LocalAmberTokens.current
    val type = LocalAmberType.current
    val cardShape = RoundedCornerShape(LocalThemeDesign.current?.components?.cardRadius?.toFloat()?.dp ?: 14.dp)

    var quietStartDraft by rememberSaveable(config.quietStartMinutes) {
        mutableStateOf(formatMinutesAsHHmm(config.quietStartMinutes))
    }
    var quietEndDraft by rememberSaveable(config.quietEndMinutes) {
        mutableStateOf(formatMinutesAsHHmm(config.quietEndMinutes))
    }
    val startParsed = parseHHmmToMinutes(quietStartDraft)
    val endParsed = parseHHmmToMinutes(quietEndDraft)
    val showTimeFormatError = config.quietHoursEnabled && (startParsed == null || endParsed == null)

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = workspace.canvas,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .imePadding()
                .verticalScroll(rememberScrollState())
                .padding(start = 16.dp, end = 16.dp, bottom = 28.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Text(
                text = stringResource(R.string.local_heartbeat_more_settings),
                style = MaterialTheme.typography.titleLarge,
                color = workspace.ink,
                modifier = Modifier.padding(horizontal = 4.dp),
            )

            CardGroup(
                shape = cardShape,
                containerColor = workspace.paper,
                border = BorderStroke(1.dp, workspace.hairline),
                itemSpacing = 0.dp,
                dividerColor = workspace.hairline.copy(alpha = 0.28f),
                dividerStartPadding = 12.dp,
            ) {
                val quietTitle = stringResource(R.string.local_heartbeat_quiet_title)
                item(
                    modifier = Modifier.settingTwoLine(),
                    headlineContent = { Text(quietTitle) },
                    supportingContent = {
                        Text(
                            stringResource(
                                R.string.local_heartbeat_quiet_desc,
                                formatMinutesAsHHmm(config.quietStartMinutes),
                                formatMinutesAsHHmm(config.quietEndMinutes),
                            ),
                        )
                    },
                    trailingContent = {
                        Switch(
                            checked = config.quietHoursEnabled,
                            onCheckedChange = { checked ->
                                onUpdateConfig { it.copy(quietHoursEnabled = checked) }
                            },
                            modifier = Modifier.semantics { contentDescription = quietTitle },
                        )
                    },
                )

                AnimatedVisibility(visible = config.quietHoursEnabled) {
                    this@CardGroup.rawItem {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 4.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                OutlinedTextField(
                                    value = quietStartDraft,
                                    onValueChange = { value ->
                                        quietStartDraft = value
                                        val nextStart = parseHHmmToMinutes(value)
                                        if (nextStart != null && nextStart != config.quietStartMinutes) {
                                            onUpdateConfig { it.copy(quietStartMinutes = nextStart) }
                                        }
                                    },
                                    label = { Text(stringResource(R.string.local_heartbeat_quiet_start)) },
                                    singleLine = true,
                                    modifier = Modifier.weight(1f),
                                )
                                OutlinedTextField(
                                    value = quietEndDraft,
                                    onValueChange = { value ->
                                        quietEndDraft = value
                                        val nextEnd = parseHHmmToMinutes(value)
                                        if (nextEnd != null && nextEnd != config.quietEndMinutes) {
                                            onUpdateConfig { it.copy(quietEndMinutes = nextEnd) }
                                        }
                                    },
                                    label = { Text(stringResource(R.string.local_heartbeat_quiet_end)) },
                                    singleLine = true,
                                    modifier = Modifier.weight(1f),
                                )
                            }
                            if (showTimeFormatError) {
                                Text(
                                    text = stringResource(R.string.proactive_center_invalid_time),
                                    style = type.meta,
                                    color = workspace.red,
                                )
                            }
                        }
                    }
                }

                item(
                    modifier = Modifier.settingTwoLine(),
                    headlineContent = { Text(stringResource(R.string.local_heartbeat_budget_title)) },
                    supportingContent = {
                        Text(
                            stringResource(
                                R.string.local_heartbeat_budget_usage,
                                usedToday,
                                config.dailyBudget,
                            ),
                        )
                    },
                    trailingContent = {
                        CompactStepper(
                            value = config.dailyBudget,
                            canDecrease = config.dailyBudget > LocalHeartbeatConfig.MIN_DAILY_BUDGET,
                            canIncrease = config.dailyBudget < LocalHeartbeatConfig.MAX_DAILY_BUDGET,
                            onDecrease = {
                                onUpdateConfig {
                                    it.copy(
                                        dailyBudget = (it.dailyBudget - 1)
                                            .coerceAtLeast(LocalHeartbeatConfig.MIN_DAILY_BUDGET),
                                    )
                                }
                            },
                            onIncrease = {
                                onUpdateConfig {
                                    it.copy(
                                        dailyBudget = (it.dailyBudget + 1)
                                            .coerceAtMost(LocalHeartbeatConfig.MAX_DAILY_BUDGET),
                                    )
                                }
                            },
                        )
                    },
                )

                val chargingTitle = stringResource(R.string.local_heartbeat_require_charging_title)
                item(
                    modifier = Modifier.settingTwoLine(),
                    headlineContent = { Text(chargingTitle) },
                    supportingContent = {
                        Text(
                            stringResource(
                                R.string.local_heartbeat_require_charging_desc,
                                config.minBatteryPercent,
                            ),
                        )
                    },
                    trailingContent = {
                        Switch(
                            checked = config.requireCharging,
                            onCheckedChange = { checked ->
                                onUpdateConfig { it.copy(requireCharging = checked) }
                            },
                            modifier = Modifier.semantics { contentDescription = chargingTitle },
                        )
                    },
                )
            }

            SettingCardGroup(title = stringResource(R.string.local_bg_health_title)) {
                PermissionSettingRow(
                    title = stringResource(R.string.local_bg_health_battery_title),
                    granted = batteryOptIgnored,
                    accentColor = tokens.accentLabel,
                    onRequest = onRequestBattery,
                )
                PermissionSettingRow(
                    title = stringResource(R.string.local_bg_health_alarm_title),
                    granted = exactAlarmGranted,
                    accentColor = tokens.accentLabel,
                    onRequest = onRequestAlarm,
                )
                PermissionSettingRow(
                    title = stringResource(R.string.local_bg_health_notification_title),
                    granted = notificationsEnabled,
                    accentColor = tokens.accentLabel,
                    onRequest = onRequestNotification,
                )
            }
        }
    }
}

@Composable
private fun app.amber.feature.ui.components.ui.CardGroupScope.PermissionSettingRow(
    title: String,
    granted: Boolean,
    accentColor: androidx.compose.ui.graphics.Color,
    onRequest: () -> Unit,
) {
    val workspace = workspaceColors()
    val type = LocalAmberType.current
    item(
        onClick = if (granted) null else onRequest,
        modifier = Modifier.settingSingleLine(),
        headlineContent = { Text(title) },
        trailingContent = {
            if (granted) {
                Text(
                    text = stringResource(R.string.local_bg_health_status_ok),
                    style = type.meta,
                    color = workspace.green,
                )
            } else {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(2.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = stringResource(R.string.local_bg_health_action_enable),
                        style = type.meta.copy(fontWeight = FontWeight.Medium),
                        color = accentColor,
                    )
                    Icon(
                        imageVector = Lucide.ChevronRight,
                        contentDescription = null,
                        tint = accentColor,
                        modifier = Modifier.size(15.dp),
                    )
                }
            }
        },
    )
}

@Composable
internal fun CompactStepper(
    value: Int,
    canDecrease: Boolean,
    canIncrease: Boolean,
    onDecrease: () -> Unit,
    onIncrease: () -> Unit,
) {
    val workspace = workspaceColors()
    Row(
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Surface(
            onClick = onDecrease,
            enabled = canDecrease,
            shape = CircleShape,
            color = workspace.row,
            border = BorderStroke(1.dp, workspace.hairline),
            modifier = Modifier.size(34.dp),
        ) {
            Box(contentAlignment = Alignment.Center) {
                Text(
                    text = "−",
                    style = MaterialTheme.typography.titleSmall,
                    color = if (canDecrease) workspace.ink else workspace.faint,
                )
            }
        }
        Text(
            text = value.toString(),
            style = MaterialTheme.typography.bodyMedium.copy(
                fontFamily = FontFamily.Monospace,
                fontWeight = FontWeight.Medium,
            ),
            color = workspace.ink,
            textAlign = TextAlign.Center,
            modifier = Modifier.defaultMinSize(minWidth = 24.dp),
        )
        Surface(
            onClick = onIncrease,
            enabled = canIncrease,
            shape = CircleShape,
            color = workspace.row,
            border = BorderStroke(1.dp, workspace.hairline),
            modifier = Modifier.size(34.dp),
        ) {
            Box(contentAlignment = Alignment.Center) {
                Text(
                    text = "+",
                    style = MaterialTheme.typography.titleSmall,
                    color = if (canIncrease) workspace.ink else workspace.faint,
                )
            }
        }
    }
}

@Composable
private fun formatTimeFriendly(epochMs: Long): String {
    if (epochMs <= 0L) return "-"
    val zone = ZoneId.systemDefault()
    val target = Instant.ofEpochMilli(epochMs).atZone(zone)
    val today = LocalDate.now(zone)
    val hhmm = target.toLocalTime().format(TIME_HH_MM_FORMATTER)
    return when (target.toLocalDate()) {
        today -> hhmm
        today.plusDays(1) -> stringResource(R.string.local_heartbeat_time_tomorrow, hhmm)
        else -> DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(epochMs))
    }
}

private val TIME_HH_MM_FORMATTER: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm")

private fun isIgnoringBatteryOptimizations(context: Context): Boolean {
    val pm = context.getSystemService(PowerManager::class.java) ?: return false
    return runCatching { pm.isIgnoringBatteryOptimizations(context.packageName) }.getOrDefault(false)
}

private fun areNotificationsEnabled(context: Context): Boolean =
    NotificationUtil.canShowNotification(context, CHAT_COMPLETED_NOTIFICATION_CHANNEL_ID)

private fun openIgnoreBatteryOptimizationSettings(context: Context) {
    val requestIntent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
        data = Uri.parse("package:${context.packageName}")
    }
    val fallbackIntent = Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
    openPermissionSettings(context, requestIntent, fallbackIntent)
}

private fun openExactAlarmSettings(context: Context) {
    val intent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM).apply {
            data = Uri.parse("package:${context.packageName}")
        }
    } else {
        Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
            data = Uri.parse("package:${context.packageName}")
        }
    }
    openPermissionSettings(context, intent)
}

private fun openAppNotificationSettings(context: Context) {
    val appSettings = Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
        .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
    val manager = NotificationManagerCompat.from(context)
    if (manager.areNotificationsEnabled() && NotificationUtil.hasNotificationPermission(context)) {
        val channelSettings = Intent(Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS)
            .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
            .putExtra(Settings.EXTRA_CHANNEL_ID, CHAT_COMPLETED_NOTIFICATION_CHANNEL_ID)
        openPermissionSettings(context, channelSettings, appSettings)
    } else {
        openPermissionSettings(context, appSettings)
    }
}

private fun openPermissionSettings(context: Context, vararg intents: Intent) {
    for (intent in intents) {
        if (runCatching { context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }.isSuccess) return
    }
    Toast.makeText(context, R.string.setting_system_access_open_failed, Toast.LENGTH_SHORT).show()
}
