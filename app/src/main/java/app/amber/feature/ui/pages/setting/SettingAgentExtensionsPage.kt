package app.amber.feature.ui.pages.setting

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Icon
import androidx.compose.material3.Scaffold
import app.amber.feature.ui.components.ui.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.composables.icons.lucide.Lucide
import com.composables.icons.lucide.AlarmClock
import com.composables.icons.lucide.ChevronRight
import com.composables.icons.lucide.Cloud
import com.composables.icons.lucide.ServerCog
import com.composables.icons.lucide.Package
import com.composables.icons.lucide.FileCode2
import com.composables.icons.lucide.Type
import app.amber.agent.R
import app.amber.agent.Screen
import app.amber.feature.ui.components.ds.amberCanvas
import app.amber.feature.ui.components.ui.CardGroup
import app.amber.feature.task.AgentTaskScheduler
import app.amber.feature.task.AgentTaskSnapshot
import app.amber.feature.ui.components.nav.BackButton
import app.amber.feature.ui.components.ui.WorkspaceTopBar
import app.amber.feature.ui.context.LocalNavController
import app.amber.feature.ui.pages.proactive.localProactiveTasksItems
import app.amber.core.utils.plus
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import org.koin.androidx.compose.koinViewModel
import org.koin.compose.koinInject
import java.text.DateFormat
import java.util.Date

@Composable
fun SettingAgentExtensionsPage() {
    val scrollBehavior = TopAppBarDefaults.exitUntilCollapsedScrollBehavior()
    val navController = LocalNavController.current

    Scaffold(
        topBar = {
            WorkspaceTopBar(
                title = stringResource(R.string.setting_agent_extensions_page_title),
                navigationIcon = { BackButton() },
                scrollBehavior = scrollBehavior,
            )
        },
        modifier = Modifier
            .nestedScroll(scrollBehavior.nestedScrollConnection)
            .amberCanvas(),
        containerColor = androidx.compose.ui.graphics.Color.Transparent,
    ) { innerPadding ->
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = innerPadding + PaddingValues(horizontal = SettingPageHorizontalInset, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            item {
                SettingCardGroup(
                    title = stringResource(R.string.setting_agent_extensions_page_title),
                ) {
                    item(
                        onClick = { navController.navigate(Screen.Skills) },
                        leadingContent = { SettingTileIcon(Lucide.Package) },
                        supportingContent = { Text(stringResource(R.string.setting_page_agent_skills_desc)) },
                        headlineContent = { Text(stringResource(R.string.setting_page_agent_skills)) },
                    )
                    item(
                        onClick = { navController.navigate(Screen.Extensions) },
                        leadingContent = { SettingTileIcon(Lucide.FileCode2) },
                        supportingContent = { Text(stringResource(R.string.setting_page_extensions_desc)) },
                        headlineContent = { Text(stringResource(R.string.setting_page_extensions)) },
                    )
                    item(
                        onClick = { navController.navigate(Screen.SettingMcp) },
                        leadingContent = { SettingTileIcon(Lucide.ServerCog) },
                        supportingContent = { Text(stringResource(R.string.setting_page_mcp_desc)) },
                        headlineContent = { Text(stringResource(R.string.setting_page_mcp)) },
                    )
                    item(
                        onClick = { navController.navigate(Screen.SettingCronTasks) },
                        leadingContent = { SettingTileIcon(Lucide.AlarmClock) },
                        supportingContent = { Text(stringResource(R.string.setting_page_cron_tasks_desc)) },
                        headlineContent = { Text(stringResource(R.string.setting_page_cron_tasks)) },
                    )
                    item(
                        onClick = { navController.navigate(Screen.SettingSlidesFonts) },
                        leadingContent = { SettingTileIcon(Lucide.Type) },
                        supportingContent = { Text(stringResource(R.string.setting_slides_fonts_desc)) },
                        headlineContent = { Text(stringResource(R.string.setting_slides_fonts_title)) },
                    )
                    // "Agent 运行时任务" entry intentionally hidden from end users — that page
                    // is a developer-facing harness debug view (审批原因 / 并发批次 / 能力快照
                    // / 提前执行只读工具 / 完整生成历史). The page itself is kept and reachable
                    // by route in case we want to surface it again later behind a hidden gesture.
                }
            }
        }
    }
}

@Composable
fun SettingAgentRuntimeTasksPage(
    taskScheduler: AgentTaskScheduler = koinInject(),
    showHarnessSettings: Boolean = true,
) {
    val scrollBehavior = TopAppBarDefaults.exitUntilCollapsedScrollBehavior()
    val tasks by taskScheduler.tasksFlow.collectAsStateWithLifecycle()
    val title = stringResource(
        if (showHarnessSettings) R.string.setting_agent_runtime_tasks_page_title
        else R.string.personal_agent_tab_tasks,
    )

    Scaffold(
        topBar = {
            WorkspaceTopBar(
                title = title,
                navigationIcon = { BackButton() },
                scrollBehavior = scrollBehavior,
            )
        },
        modifier = Modifier
            .nestedScroll(scrollBehavior.nestedScrollConnection)
            .amberCanvas(),
        containerColor = androidx.compose.ui.graphics.Color.Transparent,
    ) { innerPadding ->
        AgentRuntimeTasksListBody(
            tasks = tasks,
            showHarnessSettings = showHarnessSettings,
            contentPadding = innerPadding + PaddingValues(horizontal = SettingPageHorizontalInset, vertical = 8.dp),
            modifier = Modifier.fillMaxSize(),
        )
    }
}

@Composable
internal fun AgentRuntimeTasksListBody(
    tasks: List<AgentTaskSnapshot>,
    showHarnessSettings: Boolean,
    contentPadding: PaddingValues,
    modifier: Modifier = Modifier,
    leadingItems: (androidx.compose.foundation.lazy.LazyListScope.() -> Unit)? = null,
    showEmptyStateWhenNoTasks: Boolean = true,
) {
    LazyColumn(
        modifier = modifier,
        contentPadding = contentPadding,
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        if (leadingItems != null) {
            leadingItems()
        }
        if (showHarnessSettings) item {
            val vm: SettingVM = koinViewModel()
            val settings by vm.settings.collectAsStateWithLifecycle()
            val debug = settings.agentRuntime.harnessDebug
            val speculative = settings.agentRuntime.speculativeToolExecution
            SettingCardGroup(
                title = stringResource(R.string.setting_agent_runtime_tasks_page_title),
            ) {
                item(
                    headlineContent = { Text(stringResource(R.string.setting_agent_runtime_tasks_scope_title)) },
                    supportingContent = { Text(stringResource(R.string.setting_agent_runtime_tasks_scope_desc)) },
                )
                item(
                    headlineContent = { Text(stringResource(R.string.setting_agent_runtime_debug_permission_title)) },
                    supportingContent = { Text(stringResource(R.string.setting_agent_runtime_debug_permission_desc)) },
                    trailingContent = {
                        Switch(
                            checked = debug.showPermissionReasons,
                            onCheckedChange = { checked ->
                                vm.updateSettings { current ->
                                    current.copy(
                                        agentRuntime = current.agentRuntime.copy(
                                            harnessDebug = current.agentRuntime.harnessDebug.copy(showPermissionReasons = checked)
                                        )
                                    )
                                }
                            },
                        )
                    },
                )
                item(
                    headlineContent = { Text(stringResource(R.string.setting_agent_runtime_debug_parallel_title)) },
                    supportingContent = { Text(stringResource(R.string.setting_agent_runtime_debug_parallel_desc)) },
                    trailingContent = {
                        Switch(
                            checked = debug.showParallelBatches,
                            onCheckedChange = { checked ->
                                vm.updateSettings { current ->
                                    current.copy(
                                        agentRuntime = current.agentRuntime.copy(
                                            harnessDebug = current.agentRuntime.harnessDebug.copy(showParallelBatches = checked)
                                        )
                                    )
                                }
                            },
                        )
                    },
                )
                item(
                    headlineContent = { Text(stringResource(R.string.setting_agent_runtime_debug_snapshot_title)) },
                    supportingContent = { Text(stringResource(R.string.setting_agent_runtime_debug_snapshot_desc)) },
                    trailingContent = {
                        Switch(
                            checked = debug.showCapabilitySnapshotSummary,
                            onCheckedChange = { checked ->
                                vm.updateSettings { current ->
                                    current.copy(
                                        agentRuntime = current.agentRuntime.copy(
                                            harnessDebug = current.agentRuntime.harnessDebug.copy(showCapabilitySnapshotSummary = checked)
                                        )
                                    )
                                }
                            },
                        )
                    },
                )
                item(
                    headlineContent = { Text(stringResource(R.string.setting_agent_runtime_speculative_title)) },
                    supportingContent = { Text(stringResource(R.string.setting_agent_runtime_speculative_desc)) },
                    trailingContent = {
                        Switch(
                            checked = speculative.enabled,
                            onCheckedChange = { checked ->
                                vm.updateSettings { current ->
                                    current.copy(
                                        agentRuntime = current.agentRuntime.copy(
                                            speculativeToolExecution = current.agentRuntime.speculativeToolExecution.copy(enabled = checked)
                                        )
                                    )
                                }
                            },
                        )
                    },
                )
            }
        }
        if (tasks.isEmpty()) {
            if (showEmptyStateWhenNoTasks) {
                item {
                    CardGroup {
                        item(
                            leadingContent = { SettingTileIcon(Lucide.AlarmClock) },
                            headlineContent = { Text(stringResource(R.string.setting_agent_runtime_tasks_empty_title)) },
                            supportingContent = { Text(stringResource(R.string.setting_agent_runtime_tasks_empty_desc)) },
                        )
                    }
                }
            }
        } else {
            items(tasks, key = { it.taskId }) { task ->
                CardGroup {
                    item(
                        leadingContent = { SettingTileIcon(Lucide.AlarmClock) },
                        headlineContent = { Text(task.title) },
                        supportingContent = { AgentTaskSummary(task) },
                    )
                }
            }
        }
    }
}

@Composable
private fun AgentTaskSummary(task: AgentTaskSnapshot) {
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(
            text = "${task.type} · ${task.status.name.lowercase()} · ${task.queueState.name.lowercase()} · ${task.recoveryState.name.lowercase()}",
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        if (task.retryPolicy.retryable || task.outputRef?.exists == true) {
            Text(
                text = buildString {
                    if (task.retryPolicy.retryable) append(stringResource(R.string.setting_agent_runtime_tasks_retryable))
                    if (task.retryPolicy.retryable && task.outputRef?.exists == true) append(" · ")
                    if (task.outputRef?.exists == true) append(stringResource(R.string.setting_agent_runtime_tasks_output_readable))
                },
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        task.sourceConversationId?.let {
            Text(
                text = stringResource(R.string.setting_agent_runtime_tasks_source_value, it),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        task.outputPath?.let {
            Text(
                text = stringResource(R.string.setting_agent_runtime_tasks_output_value, it),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Text(
            text = stringResource(R.string.setting_agent_runtime_tasks_updated_value, formatEpochMillis(task.updatedAtMs)),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Text(
            text = stringResource(
                R.string.setting_agent_runtime_tasks_cancel_value,
                if (task.cancelCapability) "yes" else "no",
            ),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        task.error?.takeIf { it.isNotBlank() }?.let { error ->
            Text(
                text = stringResource(R.string.setting_agent_runtime_tasks_error_value, error),
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
fun SettingCronTasksPage() {
    val scrollBehavior = TopAppBarDefaults.exitUntilCollapsedScrollBehavior()
    val navController = LocalNavController.current

    Scaffold(
        topBar = {
            WorkspaceTopBar(
                title = stringResource(R.string.setting_cron_tasks_page_title),
                navigationIcon = { BackButton() },
                scrollBehavior = scrollBehavior,
            )
        },
        modifier = Modifier
            .nestedScroll(scrollBehavior.nestedScrollConnection)
            .amberCanvas(),
        containerColor = androidx.compose.ui.graphics.Color.Transparent,
    ) { innerPadding ->
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = innerPadding + PaddingValues(horizontal = SettingPageHorizontalInset, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            localProactiveTasksItems(
                onOpenConversation = { conversationId ->
                    navController.navigate(Screen.Chat(conversationId))
                },
            )
            item(key = "proactive_center_shortcut") {
                SettingCardGroup(
                    title = stringResource(R.string.proactive_section_cloud_group),
                ) {
                    item(
                        onClick = { navController.navigate(Screen.CloudProactiveCenter) },
                        modifier = Modifier.settingTwoLine(),
                        leadingContent = { SettingTileIcon(Lucide.Cloud) },
                        headlineContent = { Text(stringResource(R.string.local_proactive_open_center)) },
                        supportingContent = { Text(stringResource(R.string.proactive_center_unpaired_body)) },
                        trailingContent = {
                            Icon(
                                imageVector = Lucide.ChevronRight,
                                contentDescription = null,
                                modifier = Modifier.size(16.dp),
                            )
                        },
                    )
                }
            }
        }
    }
}

private fun formatEpochMillis(value: Long?): String {
    if (value == null) return "-"
    return DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(value))
}
