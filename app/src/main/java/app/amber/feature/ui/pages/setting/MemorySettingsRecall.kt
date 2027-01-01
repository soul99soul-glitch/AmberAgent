package app.amber.feature.ui.pages.setting

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import app.amber.agent.R
import app.amber.core.memory.model.ResidentMemoryBudget
import app.amber.core.memory.recall.ResidentMemoryUsage
import app.amber.core.settings.AgentRuntimeSetting
import app.amber.core.settings.Settings
import app.amber.feature.ui.components.ui.Switch

@Composable
internal fun MemoryRecallSubpage(
    settings: Settings,
    residentUsage: ResidentMemoryUsage?,
    onUpdate: ((AgentRuntimeSetting) -> AgentRuntimeSetting) -> Unit,
) {
    val recall = settings.agentRuntime.memoryRecall
    val budget = recall.effectiveResidentBudget
    val usage = residentUsage?.copy(budget = budget)
    var editing by rememberSaveable { mutableStateOf(false) }
    if (editing) {
        ResidentBudgetDialog(budget, onDismiss = { editing = false }) { chars ->
            onUpdate { it.copy(memoryRecall = it.memoryRecall.copy(residentBudget = chars)) }
            editing = false
        }
    }
    SettingCardGroup(title = stringResource(R.string.chat_message_tool_kind_memory)) {
        item(
            headlineContent = { Text(stringResource(R.string.setting_agent_memory_core_title)) },
            supportingContent = { MemoryRowSubtitle(stringResource(R.string.setting_agent_memory_core_desc)) },
            trailingContent = {
                Switch(
                    checked = settings.agentRuntime.enableCoreMemory,
                    onCheckedChange = { enabled -> onUpdate { it.copy(enableCoreMemory = enabled) } },
                )
            },
        )
        item(
            onClick = { editing = true },
            headlineContent = { Text(stringResource(R.string.memory_resident_budget)) },
            supportingContent = {
                Column {
                    if (usage == null) {
                        MemoryRowSubtitle(stringResource(R.string.memory_resident_pending))
                    } else {
                        MemoryRowSubtitle(stringResource(R.string.memory_resident_last, usage.chars))
                        if (usage.overBudget) Text(stringResource(R.string.memory_resident_over))
                        if (usage.truncated) Text(stringResource(R.string.memory_resident_truncated))
                    }
                }
            },
            trailingContent = { Text(stringResource(R.string.memory_resident_chars, budget)) },
        )
        item(
            headlineContent = { Text(stringResource(R.string.memory_resident_lock)) },
            trailingContent = {
                Switch(
                    checked = recall.residentBudgetLocked,
                    onCheckedChange = { locked ->
                        onUpdate { it.copy(memoryRecall = it.memoryRecall.copy(residentBudgetLocked = locked)) }
                    },
                )
            },
        )
        item(
            headlineContent = { Text(stringResource(R.string.setting_agent_memory_short_term_title)) },
            supportingContent = { MemoryRowSubtitle(stringResource(R.string.setting_agent_memory_short_term_desc)) },
            trailingContent = {
                Switch(
                    checked = settings.agentRuntime.enableShortTermMemory,
                    onCheckedChange = { enabled -> onUpdate { it.copy(enableShortTermMemory = enabled) } },
                )
            },
        )
        item(
            headlineContent = { Text(stringResource(R.string.setting_agent_memory_long_term_title)) },
            supportingContent = { MemoryRowSubtitle(stringResource(R.string.setting_agent_memory_long_term_desc)) },
            trailingContent = {
                Switch(
                    checked = settings.agentRuntime.enableLongTermMemory,
                    onCheckedChange = { enabled -> onUpdate { it.copy(enableLongTermMemory = enabled) } },
                )
            },
        )
        item(
            headlineContent = { Text(stringResource(R.string.setting_agent_memory_recent_chats_title)) },
            supportingContent = { MemoryRowSubtitle(stringResource(R.string.setting_agent_memory_recent_chats_desc)) },
            trailingContent = {
                Switch(
                    checked = settings.agentRuntime.enableRecentChatsReference,
                    onCheckedChange = { enabled -> onUpdate { it.copy(enableRecentChatsReference = enabled) } },
                )
            },
        )
        item(
            headlineContent = { Text(stringResource(R.string.setting_agent_memory_inject_current_time_title)) },
            supportingContent = { MemoryRowSubtitle(stringResource(R.string.setting_agent_memory_inject_current_time_desc)) },
            trailingContent = {
                Switch(
                    checked = settings.agentRuntime.injectCurrentTimePerTurn,
                    onCheckedChange = { enabled -> onUpdate { it.copy(injectCurrentTimePerTurn = enabled) } },
                )
            },
        )
        item(
            headlineContent = { Text(stringResource(R.string.setting_agent_memory_time_reminder_title)) },
            supportingContent = { MemoryRowSubtitle(stringResource(R.string.setting_agent_memory_time_reminder_desc)) },
            trailingContent = {
                Switch(
                    checked = settings.agentRuntime.enableTimeReminder,
                    onCheckedChange = { enabled -> onUpdate { it.copy(enableTimeReminder = enabled) } },
                )
            },
        )
        item(
            headlineContent = { Text(stringResource(R.string.memory_selective_recall_title)) },
            supportingContent = {
                MemoryRowSubtitle(
                    stringResource(
                        R.string.memory_selective_recall_desc,
                        settings.agentRuntime.memoryRecall.maxItems,
                        settings.agentRuntime.memoryRecall.maxPromptChars,
                    )
                )
            },
            trailingContent = {
                Switch(
                    checked = settings.agentRuntime.memoryRecall.debug,
                    onCheckedChange = { enabled ->
                        onUpdate { it.copy(memoryRecall = it.memoryRecall.copy(debug = enabled)) }
                    },
                )
            },
        )
    }
}

@Composable
private fun ResidentBudgetDialog(budget: Int, onDismiss: () -> Unit, onSave: (Int) -> Unit) {
    var draft by rememberSaveable { mutableStateOf(budget.toString()) }
    val range = ResidentMemoryBudget.range
    val chars = draft.toIntOrNull()?.takeIf { it in range }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.memory_resident_budget)) },
        text = {
            Column {
                OutlinedTextField(
                    value = draft,
                    onValueChange = { draft = it },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    singleLine = true,
                    isError = chars == null,
                    label = { Text(stringResource(R.string.memory_resident_range, range.first, range.last)) },
                    supportingText = { Text(stringResource(R.string.memory_resident_hint)) },
                )
                Row(Modifier.fillMaxWidth()) {
                    ResidentMemoryBudget.presets.forEach { preset ->
                        TextButton(onClick = { draft = preset.toString() }, modifier = Modifier.weight(1f)) {
                            Text(preset.toString())
                        }
                    }
                }
                TextButton(onClick = { onSave(ResidentMemoryBudget.DEFAULT) }) {
                    Text(stringResource(R.string.setting_model_page_reset_to_default))
                }
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) } },
        confirmButton = {
            TextButton(enabled = chars != null, onClick = { chars?.let(onSave) }) {
                Text(stringResource(R.string.common_save))
            }
        },
    )
}
