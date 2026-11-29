package app.amber.feature.ui.pages.proactive

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import android.widget.Toast
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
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
import app.amber.feature.cron.AgentCronManager
import app.amber.feature.cron.AgentCronTask
import app.amber.feature.cron.AgentCronTaskStatus
import app.amber.feature.cron.CronExpression
import app.amber.feature.cron.CronSchedulePreset
import app.amber.feature.cron.formatCronScheduleHumanReadable
import app.amber.feature.proactive.heartbeat.LocalHeartbeatConfig
import app.amber.feature.proactive.heartbeat.LocalHeartbeatDecisionCode
import app.amber.feature.proactive.heartbeat.LocalHeartbeatScheduleMode
import app.amber.feature.proactive.heartbeat.LocalHeartbeatScheduler
import app.amber.feature.proactive.heartbeat.LocalHeartbeatStore
import app.amber.feature.proactive.heartbeat.formatMinutesAsHHmm
import app.amber.feature.proactive.heartbeat.parseHHmmToMinutes
import app.amber.feature.ui.components.ai.pickerModelsByProvider
import app.amber.feature.ui.components.ui.Switch
import app.amber.feature.ui.components.ui.workspaceColors
import app.amber.feature.ui.context.LocalNavController
import app.amber.feature.ui.pages.setting.ExperimentNote
import app.amber.feature.ui.pages.setting.ExperimentSectionCard
import com.composables.icons.lucide.Activity
import com.composables.icons.lucide.AlarmClock
import com.composables.icons.lucide.EllipsisVertical
import com.composables.icons.lucide.Lucide
import com.composables.icons.lucide.Play
import com.composables.icons.lucide.Plus
import com.composables.icons.lucide.Trash2
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import org.koin.compose.koinInject
import java.text.DateFormat
import java.time.LocalDate
import java.time.ZoneId
import java.util.Date
import kotlin.uuid.Uuid

@Composable
internal fun ProactiveGroupHeader(
    title: String,
    modifier: Modifier = Modifier,
) {
    val workspace = workspaceColors()
    Text(
        text = title,
        style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.SemiBold),
        color = workspace.muted,
        modifier = modifier.padding(horizontal = 4.dp, vertical = 2.dp),
    )
}

/**
 * Adds the unified on-device proactive task cards to a [LazyColumn]:
 * 1. On-device scheduled tasks (create / edit / toggle / run now / delete / detail + summary)
 * 2. Local L1 self-driven background heartbeat configuration & status
 * 3. Background reliability permission check card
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
    item(key = "local_bg_health") {
        LocalBackgroundHealthCard()
    }
}

@Composable
internal fun LocalScheduledTasksSection(
    onOpenConversation: (String) -> Unit,
    cronManager: AgentCronManager = koinInject(),
    settingsStore: SettingsAggregator = koinInject(),
) {
    val settings by settingsStore.settingsFlow.collectAsStateWithLifecycle()
    val workspace = workspaceColors()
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
    var showCreateDialog by remember { mutableStateOf(false) }
    var detailTaskId by rememberSaveable { mutableStateOf<String?>(null) }
    var deleteTask by remember { mutableStateOf<AgentCronTask?>(null) }

    ExperimentSectionCard(title = stringResource(R.string.local_proactive_tasks_card_title)) {
        LocalProactiveModelSetup(settings)
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = stringResource(R.string.setting_cron_tasks_scope_desc),
                style = MaterialTheme.typography.bodySmall,
                color = workspace.muted,
                modifier = Modifier
                    .weight(1f)
                    .padding(end = 8.dp),
            )
            Button(
                onClick = { showCreateDialog = true },
                modifier = Modifier
                    .heightIn(min = 44.dp)
                    .testTag("local-proactive-add-task"),
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
            ) {
                Icon(
                    imageVector = Lucide.Plus,
                    contentDescription = null,
                    modifier = Modifier
                        .padding(end = 4.dp)
                        .size(15.dp),
                )
                Text(stringResource(R.string.local_proactive_tasks_add))
            }
        }

        if (tasks.isEmpty()) {
            ExperimentNote(text = stringResource(R.string.setting_cron_tasks_empty_desc))
        } else {
            tasks.forEach { task ->
                LocalScheduledTaskRow(
                    task = task,
                    isChinese = isChinese,
                    onClick = { detailTaskId = task.id },
                    onToggle = { enabled ->
                        scope.launch { cronManager.updateTask(task.id, enabled = enabled) }
                    },
                    onEdit = { editingTask = task },
                    onRunNow = {
                        scope.launch { cronManager.runTaskNow(task.id) }
                    },
                    onOpenConversation = { onOpenConversation(task.conversationId) },
                    onDelete = { deleteTask = task },
                )
            }
        }
    }

    if (showCreateDialog) {
        LocalTaskEditorDialog(
            initialTask = null,
            onDismiss = { showCreateDialog = false },
            onSubmit = { title, prompt, expression ->
                scope.launch {
                    cronManager.createTask(
                        title = title,
                        prompt = prompt,
                        cronExpression = expression,
                        timezoneId = ZoneId.systemDefault().id,
                        enabled = true,
                    )
                    showCreateDialog = false
                }
            },
        )
    }

    editingTask?.let { task ->
        LocalTaskEditorDialog(
            initialTask = task,
            onDismiss = { editingTask = null },
            onSubmit = { title, prompt, expression ->
                scope.launch {
                    cronManager.updateTask(
                        id = task.id,
                        title = title,
                        prompt = prompt,
                        cronExpression = expression,
                        timezoneId = task.timezoneId,
                    )
                    editingTask = null
                }
            },
        )
    }

    tasks.firstOrNull { it.id == detailTaskId }?.let { task ->
        LocalTaskDetailDialog(
            task = task,
            isChinese = isChinese,
            onDismiss = { detailTaskId = null },
            onEdit = {
                detailTaskId = null
                editingTask = task
            },
            onOpenConversation = {
                detailTaskId = null
                onOpenConversation(task.conversationId)
            },
            onRunNow = {
                scope.launch { cronManager.runTaskNow(task.id) }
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
    val canChooseModel = remember(settings.providers) {
        settings.providers.filter { it.enabled }
            .pickerModelsByProvider(ModelType.CHAT, preferredInputModality = null)
            .values.any { it.isNotEmpty() }
    }
    val navController = LocalNavController.current
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = stringResource(
                if (canChooseModel) R.string.chat_page_select_model_first
                else R.string.setting_model_page_follow_chat_model_unavailable,
            ),
            style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.weight(1f),
        )
        TextButton(onClick = {
            navController.navigate(if (canChooseModel) Screen.SettingModels else Screen.SettingProvider)
        }) {
            Text(stringResource(if (canChooseModel) R.string.chat_setup_choose_model else R.string.setting_page_providers))
        }
    }
}

@Composable
private fun LocalScheduledTaskRow(
    task: AgentCronTask,
    isChinese: Boolean,
    onClick: () -> Unit,
    onToggle: (Boolean) -> Unit,
    onEdit: () -> Unit,
    onRunNow: () -> Unit,
    onOpenConversation: () -> Unit,
    onDelete: () -> Unit,
) {
    val workspace = workspaceColors()
    var menuExpanded by remember { mutableStateOf(false) }
    val humanSchedule = remember(task.cronExpression, isChinese) {
        formatCronScheduleHumanReadable(task.cronExpression, isChinese)
    }

    Surface(
        onClick = onClick,
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(10.dp),
        color = workspace.row,
        border = BorderStroke(1.dp, workspace.hairline),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 10.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(
                    imageVector = Lucide.AlarmClock,
                    contentDescription = null,
                    tint = workspace.muted,
                    modifier = Modifier.size(16.dp),
                )
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    Text(
                        text = task.title,
                        style = MaterialTheme.typography.bodyLarge.copy(fontWeight = FontWeight.Medium),
                        color = workspace.ink,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = task.prompt,
                        style = MaterialTheme.typography.bodySmall,
                        color = workspace.muted,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Switch(
                    checked = task.enabled,
                    onCheckedChange = onToggle,
                )
                IconButton(onClick = { menuExpanded = true }) {
                    Icon(
                        imageVector = Lucide.EllipsisVertical,
                        contentDescription = stringResource(R.string.setting_cron_tasks_more_actions),
                        modifier = Modifier.size(18.dp),
                    )
                }
                DropdownMenu(
                    expanded = menuExpanded,
                    onDismissRequest = { menuExpanded = false },
                ) {
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.setting_cron_tasks_view_details)) },
                        onClick = {
                            menuExpanded = false
                            onClick()
                        },
                    )
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.local_proactive_tasks_edit_action)) },
                        onClick = {
                            menuExpanded = false
                            onEdit()
                        },
                    )
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.setting_cron_tasks_run_now)) },
                        leadingIcon = { Icon(Lucide.Play, null, modifier = Modifier.size(15.dp)) },
                        onClick = {
                            menuExpanded = false
                            onRunNow()
                        },
                    )
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.setting_cron_tasks_open_conversation)) },
                        onClick = {
                            menuExpanded = false
                            onOpenConversation()
                        },
                    )
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.delete)) },
                        leadingIcon = { Icon(Lucide.Trash2, null, modifier = Modifier.size(15.dp)) },
                        onClick = {
                            menuExpanded = false
                            onDelete()
                        },
                    )
                }
            }

            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                LocalStatusPill(text = humanSchedule)
                LocalStatusPill(
                    text = stringResource(
                        R.string.setting_cron_tasks_next_run_value,
                        formatEpochShort(task.nextRunAtMs),
                    ),
                )
                LocalStatusPill(
                    text = stringResource(
                        R.string.setting_cron_tasks_detail_status_value,
                        localizeTaskStatus(task.lastStatus),
                        task.runCount,
                    ),
                )
            }

            if (task.lastRunAtMs != null) {
                Text(
                    text = stringResource(
                        R.string.local_proactive_last_run_value,
                        formatEpochShort(task.lastRunAtMs),
                        localizeTaskStatus(task.lastStatus),
                    ),
                    style = MaterialTheme.typography.labelSmall,
                    color = workspace.faint,
                )
            }
            task.lastResultSummary?.takeIf { it.isNotBlank() }?.let { summary ->
                Text(
                    text = stringResource(R.string.local_proactive_last_summary_value, summary),
                    style = MaterialTheme.typography.bodySmall,
                    color = workspace.muted,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            task.lastError?.takeIf { it.isNotBlank() }?.let { error ->
                Text(
                    text = stringResource(R.string.setting_cron_tasks_error_value, error),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Composable
private fun LocalTaskEditorDialog(
    initialTask: AgentCronTask?,
    onDismiss: () -> Unit,
    onSubmit: (title: String, prompt: String, cronExpression: String) -> Unit,
) {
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

    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(
                stringResource(
                    if (initialTask == null) R.string.local_proactive_tasks_add
                    else R.string.local_proactive_tasks_edit,
                ),
            )
        },
        text = {
            Column(
                modifier = Modifier
                    .widthIn(max = 520.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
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
                Text(
                    text = stringResource(R.string.local_proactive_tasks_schedule_label),
                    style = MaterialTheme.typography.labelMedium,
                )
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    val presetItems = listOf(
                        CronSchedulePreset.DAILY_MORNING to R.string.local_proactive_preset_daily_morning,
                        CronSchedulePreset.WEEKDAY_MORNING to R.string.local_proactive_preset_weekday_morning,
                        CronSchedulePreset.HOURLY to R.string.local_proactive_preset_hourly,
                        CronSchedulePreset.DAILY_EVENING to R.string.local_proactive_preset_daily_evening,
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
                            modifier = Modifier.heightIn(min = 40.dp),
                        )
                    }
                }
                if (selectedPreset == CronSchedulePreset.CUSTOM) {
                    OutlinedTextField(
                        value = customExpression,
                        onValueChange = {
                            customExpression = it
                            validationError = null
                        },
                        label = { Text(stringResource(R.string.local_proactive_custom_expr_label)) },
                        placeholder = { Text(stringResource(R.string.local_proactive_custom_expr_placeholder)) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                if (nextPreview != null) {
                    Text(
                        text = stringResource(R.string.local_proactive_next_preview, formatEpochShort(nextPreview)),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }
                validationError?.let { err ->
                    ExperimentNote(text = err, error = true)
                }
            }
        },
        confirmButton = {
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
                    onSubmit(titleDraft.trim(), cleanPrompt, effectiveExpression)
                },
            ) {
                Text(
                    stringResource(
                        if (initialTask == null) R.string.local_proactive_tasks_create
                        else R.string.local_proactive_tasks_save,
                    ),
                )
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.cancel))
            }
        },
    )
}

@Composable
private fun LocalTaskDetailDialog(
    task: AgentCronTask,
    isChinese: Boolean,
    onDismiss: () -> Unit,
    onEdit: () -> Unit,
    onOpenConversation: () -> Unit,
    onRunNow: () -> Unit,
    onDelete: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(task.title) },
        text = {
            Column(
                modifier = Modifier
                    .widthIn(max = 520.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                DetailRow(
                    label = stringResource(R.string.setting_cron_tasks_detail_schedule),
                    value = "${formatCronScheduleHumanReadable(task.cronExpression, isChinese)} (${task.cronExpression})",
                )
                DetailRow(
                    label = stringResource(R.string.setting_cron_tasks_detail_next_run),
                    value = formatEpochShort(task.nextRunAtMs),
                )
                DetailRow(
                    label = stringResource(R.string.setting_cron_tasks_detail_last_run),
                    value = formatEpochShort(task.lastRunAtMs),
                )
                DetailRow(
                    label = stringResource(R.string.setting_cron_tasks_detail_status),
                    value = stringResource(
                        R.string.setting_cron_tasks_detail_status_value,
                        localizeTaskStatus(task.lastStatus),
                        task.runCount,
                    ),
                )
                task.lastResultSummary?.takeIf { it.isNotBlank() }?.let { summary ->
                    DetailRow(
                        label = stringResource(R.string.local_proactive_detail_summary),
                        value = summary,
                    )
                }
                task.lastError?.takeIf { it.isNotBlank() }?.let { err ->
                    DetailRow(
                        label = stringResource(R.string.setting_cron_tasks_detail_error),
                        value = err,
                    )
                }
                DetailRow(
                    label = stringResource(R.string.local_proactive_tasks_prompt_label),
                    value = task.prompt,
                )
            }
        },
        confirmButton = {
            TextButton(onClick = onOpenConversation) {
                Text(stringResource(R.string.setting_cron_tasks_open_conversation))
            }
        },
        dismissButton = {
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                TextButton(onClick = onEdit) {
                    Text(stringResource(R.string.local_proactive_tasks_edit_action))
                }
                TextButton(onClick = onRunNow) {
                    Text(stringResource(R.string.setting_cron_tasks_run_now))
                }
                TextButton(onClick = onDelete) {
                    Text(
                        text = stringResource(R.string.delete),
                        color = MaterialTheme.colorScheme.error,
                    )
                }
                TextButton(onClick = onDismiss) {
                    Text(stringResource(R.string.update_card_close))
                }
            }
        },
    )
}

@Composable
private fun DetailRow(label: String, value: String) {
    val workspace = workspaceColors()
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = workspace.muted,
        )
        Text(
            text = value,
            style = MaterialTheme.typography.bodySmall,
            color = workspace.ink,
            maxLines = 6,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
internal fun LocalHeartbeatSettingsSection(
    onOpenConversation: (String) -> Unit,
    store: LocalHeartbeatStore = koinInject(),
    scheduler: LocalHeartbeatScheduler = koinInject(),
) {
    val workspace = workspaceColors()
    val snapshot = store.snapshotFlow.collectAsStateWithLifecycle(initialValue = null).value ?: return
    val config = snapshot.config
    val state = snapshot.state
    val scope = rememberCoroutineScope()

    var quietStartDraft by rememberSaveable(config.quietStartMinutes) {
        mutableStateOf(formatMinutesAsHHmm(config.quietStartMinutes))
    }
    var quietEndDraft by rememberSaveable(config.quietEndMinutes) {
        mutableStateOf(formatMinutesAsHHmm(config.quietEndMinutes))
    }
    var periodicEnabledDraft by rememberSaveable(config.periodicCheckInEnabled) {
        mutableStateOf(config.periodicCheckInEnabled)
    }
    var periodicPromptDraft by rememberSaveable(config.periodicCheckInPrompt) {
        mutableStateOf(config.periodicCheckInPrompt)
    }
    var invalidQuietTime by remember { mutableStateOf(false) }
    var notice by remember { mutableStateOf<Int?>(null) }
    var actionError by remember { mutableStateOf<String?>(null) }
    val missingPrompt = periodicEnabledDraft && periodicPromptDraft.isBlank()
    val usedToday = state.effectiveBudgetUsedOn(LocalDate.now().toString())

    fun runAction(action: suspend () -> Unit) {
        actionError = null
        notice = null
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
        runAction {
            store.updateConfig(transform)
            scheduler.syncSchedule()
        }
    }

    fun submitDraft(checkNow: Boolean) {
        val start = parseHHmmToMinutes(quietStartDraft)
        val end = parseHHmmToMinutes(quietEndDraft)
        invalidQuietTime = config.quietHoursEnabled && (start == null || end == null)
        if (invalidQuietTime || missingPrompt) return
        val enableCheckIn = periodicEnabledDraft
        val prompt = periodicPromptDraft.trim()
        runAction {
            store.updateConfig { current ->
                current.copy(
                    quietStartMinutes = start ?: current.quietStartMinutes,
                    quietEndMinutes = end ?: current.quietEndMinutes,
                    periodicCheckInEnabled = enableCheckIn,
                    periodicCheckInPrompt = prompt,
                )
            }
            if (checkNow) {
                scheduler.triggerNow("manual_check")
                notice = R.string.local_heartbeat_check_requested
            } else {
                scheduler.reschedule()
                notice = R.string.proactive_center_saved
            }
        }
    }

    ExperimentSectionCard(title = stringResource(R.string.local_heartbeat_card_title)) {
        // Master toggle
        LocalToggleRow(
            title = stringResource(R.string.local_heartbeat_master_title),
            subtitle = stringResource(R.string.local_heartbeat_master_desc),
            checked = config.enabled,
            onCheckedChange = { checked ->
                persistAndSync { it.copy(enabled = checked) }
            },
        )

        // Status summary strip
        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(10.dp),
            color = workspace.row,
            border = BorderStroke(1.dp, workspace.hairline),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(10.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                val modeLabel = when (state.scheduleMode) {
                    LocalHeartbeatScheduleMode.EXACT_ALARM -> stringResource(R.string.local_heartbeat_mode_exact)
                    LocalHeartbeatScheduleMode.WORK_MANAGER_FALLBACK -> stringResource(R.string.local_heartbeat_mode_fallback)
                    LocalHeartbeatScheduleMode.NONE -> stringResource(R.string.local_heartbeat_mode_off)
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(
                        imageVector = Lucide.Activity,
                        contentDescription = null,
                        tint = workspace.muted,
                        modifier = Modifier.size(15.dp),
                    )
                    Text(
                        text = stringResource(
                            R.string.local_heartbeat_status_line,
                            modeLabel,
                            formatEpochShort(state.nextScheduledAtMs),
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = workspace.ink,
                        modifier = Modifier.weight(1f),
                    )
                }
                if (state.lastHeartbeatAtMs != null) {
                    Text(
                        text = stringResource(
                            R.string.local_heartbeat_last_tick_line,
                            formatEpochShort(state.lastHeartbeatAtMs),
                            localizeHeartbeatDecision(state.lastDecision),
                        ),
                        style = MaterialTheme.typography.labelSmall,
                        color = workspace.muted,
                    )
                }
                state.lastSummary?.takeIf { it.isNotBlank() }?.let { summary ->
                    Text(
                        text = summary,
                        style = MaterialTheme.typography.bodySmall,
                        color = workspace.muted,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                if (state.lastPeriodicCheckInAtMs != null) {
                    val conversations = koinInject<ConversationRepository>()
                    val hasConversation by produceState(false, state.heartbeatConversationId, state.lastTriggeredAtMs) {
                        val id = runCatching { Uuid.parse(state.heartbeatConversationId) }.getOrNull()
                        value = id != null && conversations.existsConversationById(id)
                    }
                    if (hasConversation) {
                        TextButton(onClick = { onOpenConversation(state.heartbeatConversationId) }) {
                            Text(stringResource(R.string.local_heartbeat_open_conversation))
                        }
                    }
                }
            }
        }

        // Interval presets
        Text(
            text = stringResource(R.string.local_heartbeat_interval_title),
            style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium),
            color = workspace.ink,
        )
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            val presets = listOf(
                30 to R.string.local_heartbeat_interval_30m,
                60 to R.string.local_heartbeat_interval_1h,
                120 to R.string.local_heartbeat_interval_2h,
            )
            presets.forEach { (minutes, labelRes) ->
                FilterChip(
                    selected = config.intervalMinutes == minutes,
                    onClick = { persistAndSync { it.copy(intervalMinutes = minutes) } },
                    label = { Text(stringResource(labelRes)) },
                    modifier = Modifier.heightIn(min = 44.dp),
                )
            }
        }

        // Quiet hours
        LocalToggleRow(
            title = stringResource(R.string.local_heartbeat_quiet_title),
            subtitle = stringResource(R.string.local_heartbeat_quiet_desc),
            checked = config.quietHoursEnabled,
            onCheckedChange = { checked ->
                persistAndSync { it.copy(quietHoursEnabled = checked) }
            },
        )
        if (config.quietHoursEnabled) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                OutlinedTextField(
                    value = quietStartDraft,
                    onValueChange = {
                        quietStartDraft = it
                        invalidQuietTime = false
                        notice = null
                    },
                    label = { Text(stringResource(R.string.proactive_center_quiet_start)) },
                    singleLine = true,
                    modifier = Modifier.weight(1f),
                )
                OutlinedTextField(
                    value = quietEndDraft,
                    onValueChange = {
                        quietEndDraft = it
                        invalidQuietTime = false
                        notice = null
                    },
                    label = { Text(stringResource(R.string.proactive_center_quiet_end)) },
                    singleLine = true,
                    modifier = Modifier.weight(1f),
                )
            }
            if (invalidQuietTime) {
                ExperimentNote(text = stringResource(R.string.proactive_center_invalid_time), error = true)
            }
        }

        // Daily budget stepper
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(
                    text = stringResource(R.string.local_heartbeat_budget_title),
                    style = MaterialTheme.typography.bodyLarge,
                    color = workspace.ink,
                )
                Text(
                    text = stringResource(
                        R.string.local_heartbeat_budget_usage,
                        usedToday,
                        config.dailyBudget,
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = workspace.muted,
                )
            }
            OutlinedButton(
                onClick = {
                    persistAndSync { it.copy(dailyBudget = (it.dailyBudget - 1).coerceAtLeast(LocalHeartbeatConfig.MIN_DAILY_BUDGET)) }
                },
                enabled = config.dailyBudget > LocalHeartbeatConfig.MIN_DAILY_BUDGET,
                modifier = Modifier.defaultMinSize(minWidth = 44.dp, minHeight = 44.dp),
                contentPadding = PaddingValues(horizontal = 10.dp),
            ) {
                Text("-")
            }
            Text(
                text = config.dailyBudget.toString(),
                style = MaterialTheme.typography.titleMedium.copy(fontFamily = FontFamily.Monospace),
                color = workspace.ink,
            )
            OutlinedButton(
                onClick = {
                    persistAndSync { it.copy(dailyBudget = (it.dailyBudget + 1).coerceAtMost(LocalHeartbeatConfig.MAX_DAILY_BUDGET)) }
                },
                enabled = config.dailyBudget < LocalHeartbeatConfig.MAX_DAILY_BUDGET,
                modifier = Modifier.defaultMinSize(minWidth = 44.dp, minHeight = 44.dp),
                contentPadding = PaddingValues(horizontal = 10.dp),
            ) {
                Text("+")
            }
        }

        // Battery protection & charging only
        Text(
            text = stringResource(R.string.local_heartbeat_battery_guard_title, config.minBatteryPercent),
            style = MaterialTheme.typography.bodySmall,
            color = workspace.muted,
        )
        LocalToggleRow(
            title = stringResource(R.string.local_heartbeat_require_charging_title),
            subtitle = stringResource(R.string.local_heartbeat_require_charging_desc),
            checked = config.requireCharging,
            onCheckedChange = { checked ->
                persistAndSync { it.copy(requireCharging = checked) }
            },
        )

        // Optional periodic check-in
        LocalToggleRow(
            title = stringResource(R.string.local_heartbeat_periodic_title),
            subtitle = stringResource(R.string.local_heartbeat_periodic_desc),
            checked = periodicEnabledDraft,
            onCheckedChange = { checked ->
                periodicEnabledDraft = checked
                notice = null
                if (!checked && config.periodicCheckInEnabled) {
                    persistAndSync { it.copy(periodicCheckInEnabled = false) }
                }
            },
        )
        if (periodicEnabledDraft) {
            OutlinedTextField(
                value = periodicPromptDraft,
                onValueChange = {
                    periodicPromptDraft = it
                    notice = null
                },
                label = { Text(stringResource(R.string.local_heartbeat_periodic_prompt_label)) },
                placeholder = { Text(stringResource(R.string.local_heartbeat_periodic_prompt_placeholder)) },
                isError = missingPrompt,
                supportingText = if (missingPrompt) {
                    { Text(stringResource(R.string.local_heartbeat_prompt_required)) }
                } else null,
                minLines = 2,
                maxLines = 3,
                modifier = Modifier.fillMaxWidth(),
            )
        }

        notice?.let { ExperimentNote(text = stringResource(it)) }
        actionError?.let { ExperimentNote(text = stringResource(R.string.proactive_center_error_generic, it), error = true) }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
        ) {
            if (config.enabled) {
                OutlinedButton(
                    onClick = { submitDraft(checkNow = true) },
                    enabled = !missingPrompt,
                    modifier = Modifier.heightIn(min = 44.dp),
                ) {
                    Text(stringResource(R.string.local_heartbeat_check_now))
                }
            }
            Button(
                onClick = { submitDraft(checkNow = false) },
                enabled = !missingPrompt,
                modifier = Modifier.heightIn(min = 44.dp),
            ) {
                Text(stringResource(R.string.local_heartbeat_save_config))
            }
        }
    }
}

@Composable
internal fun LocalBackgroundHealthCard() {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val workspace = workspaceColors()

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

    ExperimentSectionCard(title = stringResource(R.string.local_bg_health_title)) {
        Text(
            text = stringResource(R.string.local_bg_health_desc),
            style = MaterialTheme.typography.bodySmall,
            color = workspace.muted,
        )

        PermissionCheckRow(
            title = stringResource(R.string.local_bg_health_battery_title),
            granted = batteryOptIgnored,
            onRequest = { openIgnoreBatteryOptimizationSettings(context) },
        )
        PermissionCheckRow(
            title = stringResource(R.string.local_bg_health_alarm_title),
            granted = exactAlarmGranted,
            onRequest = { openExactAlarmSettings(context) },
        )
        PermissionCheckRow(
            title = stringResource(R.string.local_bg_health_notification_title),
            granted = notificationsEnabled,
            onRequest = { openAppNotificationSettings(context) },
        )

        ExperimentNote(text = stringResource(R.string.local_bg_health_rom_tip))
    }
}

@Composable
private fun PermissionCheckRow(
    title: String,
    granted: Boolean,
    onRequest: () -> Unit,
) {
    val workspace = workspaceColors()
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(10.dp),
        color = workspace.row,
        border = BorderStroke(1.dp, workspace.hairline),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 10.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium),
                    color = workspace.ink,
                )
                Text(
                    text = stringResource(
                        if (granted) R.string.local_bg_health_status_ok
                        else R.string.local_bg_health_status_missing,
                    ),
                    style = MaterialTheme.typography.labelSmall,
                    color = if (granted) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error,
                )
            }
            if (!granted) {
                OutlinedButton(
                    onClick = onRequest,
                    modifier = Modifier.heightIn(min = 40.dp),
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                ) {
                    Text(stringResource(R.string.local_bg_health_action_enable))
                }
            }
        }
    }
}

@Composable
private fun LocalToggleRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    val workspace = workspaceColors()
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Text(
                text = title,
                style = MaterialTheme.typography.bodyLarge,
                color = workspace.ink,
            )
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = workspace.muted,
            )
        }
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
            modifier = Modifier.semantics { contentDescription = title },
        )
    }
}

@Composable
private fun LocalStatusPill(text: String) {
    val workspace = workspaceColors()
    Surface(
        shape = RoundedCornerShape(999.dp),
        color = workspace.paper,
        border = BorderStroke(1.dp, workspace.hairline),
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.labelSmall,
            color = workspace.muted,
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
        )
    }
}

@Composable
private fun localizeTaskStatus(status: AgentCronTaskStatus): String = when (status) {
    AgentCronTaskStatus.Idle -> stringResource(R.string.local_proactive_status_idle)
    AgentCronTaskStatus.Queued -> stringResource(R.string.local_proactive_status_queued)
    AgentCronTaskStatus.Running -> stringResource(R.string.local_proactive_status_running)
    AgentCronTaskStatus.Succeeded -> stringResource(R.string.local_proactive_status_succeeded)
    AgentCronTaskStatus.Failed -> stringResource(R.string.local_proactive_status_failed)
}

@Composable
private fun localizeHeartbeatDecision(code: LocalHeartbeatDecisionCode?): String = when (code) {
    LocalHeartbeatDecisionCode.SILENT_NO_WORK -> stringResource(R.string.local_heartbeat_decision_silent_no_work)
    LocalHeartbeatDecisionCode.EXECUTED -> stringResource(R.string.local_heartbeat_decision_executed)
    LocalHeartbeatDecisionCode.SKIPPED_DISABLED -> stringResource(R.string.local_heartbeat_decision_disabled)
    LocalHeartbeatDecisionCode.SKIPPED_QUIET_HOURS -> stringResource(R.string.local_heartbeat_decision_quiet)
    LocalHeartbeatDecisionCode.SKIPPED_LOW_BATTERY -> stringResource(R.string.local_heartbeat_decision_battery)
    LocalHeartbeatDecisionCode.SKIPPED_NO_NETWORK -> stringResource(R.string.local_heartbeat_decision_network)
    LocalHeartbeatDecisionCode.SKIPPED_DAILY_BUDGET -> stringResource(R.string.local_heartbeat_decision_budget)
    LocalHeartbeatDecisionCode.EXECUTION_FAILED -> stringResource(R.string.local_heartbeat_decision_failed)
    null -> "-"
}

private fun formatEpochShort(epochMs: Long?): String {
    if (epochMs == null || epochMs <= 0L) return "-"
    return DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(epochMs))
}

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
