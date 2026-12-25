package app.amber.feature.ui.pages.proactive

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.material3.pulltorefresh.rememberPullToRefreshState
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.amber.agent.R
import app.amber.agent.Screen
import app.amber.core.utils.plus
import app.amber.feature.macgateway.CloudProactiveMonitorRecord
import app.amber.feature.macgateway.CloudProactiveMutedTopic
import app.amber.feature.macgateway.CloudProactiveRestraintSnapshot
import app.amber.feature.macgateway.CloudProactiveRunHistoryEntry
import app.amber.feature.macgateway.CloudProactiveWakeupRecord
import app.amber.feature.macgateway.CloudProactiveWebhookRecord
import app.amber.feature.macgateway.ProactiveContract
import app.amber.feature.ui.components.ds.amberCanvas
import app.amber.feature.ui.components.nav.BackButton
import app.amber.feature.ui.components.ui.Switch
import app.amber.feature.ui.components.ui.WorkspaceTopBar
import app.amber.feature.ui.components.ui.workspaceColors
import app.amber.feature.ui.context.LocalNavController
import app.amber.feature.ui.pages.setting.CloudHeartbeatSettingsCard
import app.amber.feature.ui.pages.setting.SettingCardGroup
import app.amber.feature.ui.pages.setting.SettingPageHorizontalInset
import app.amber.feature.ui.pages.setting.SettingTileIcon
import app.amber.feature.ui.pages.setting.settingSingleLine
import app.amber.feature.ui.pages.setting.settingTwoLine
import app.amber.feature.ui.theme.LocalAmberTokens
import app.amber.feature.ui.theme.LocalAmberType
import com.composables.icons.lucide.ChevronDown
import com.composables.icons.lucide.ChevronRight
import com.composables.icons.lucide.ChevronUp
import com.composables.icons.lucide.Cloud
import com.composables.icons.lucide.Github
import com.composables.icons.lucide.Lucide
import com.composables.icons.lucide.RefreshCw
import com.composables.icons.lucide.SlidersHorizontal
import com.composables.icons.lucide.Trash2
import com.composables.icons.lucide.X
import org.koin.androidx.compose.koinViewModel
import java.text.DateFormat
import java.util.Date

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun CloudProactiveCenterPage(
    vm: CloudProactiveCenterVM = koinViewModel(),
) {
    val session by vm.session.collectAsStateWithLifecycle()
    key(session) { CloudProactiveCenterContent(session) }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun CloudProactiveCenterContent(vm: ProactiveCenterSession) {
    val state by vm.uiState.collectAsStateWithLifecycle()
    val scrollBehavior = TopAppBarDefaults.exitUntilCollapsedScrollBehavior()

    Scaffold(
        topBar = {
            WorkspaceTopBar(
                title = stringResource(R.string.proactive_center_title),
                navigationIcon = { BackButton() },
                actions = {
                    if (state.isPaired) {
                        IconButton(
                            onClick = { vm.refresh() },
                            enabled = !state.loading && !state.refreshing,
                            modifier = Modifier
                                .defaultMinSize(minWidth = 48.dp, minHeight = 48.dp)
                                .testTag("proactive-center-refresh"),
                        ) {
                            Icon(
                                imageVector = Lucide.RefreshCw,
                                contentDescription = stringResource(R.string.proactive_center_refresh),
                                modifier = Modifier.size(18.dp),
                            )
                        }
                    }
                },
                scrollBehavior = scrollBehavior,
            )
        },
        modifier = Modifier
            .nestedScroll(scrollBehavior.nestedScrollConnection)
            .amberCanvas(),
        containerColor = Color.Transparent,
    ) { innerPadding ->
        CloudProactiveCenterBody(
            vm = vm,
            contentPadding = innerPadding,
            modifier = Modifier.fillMaxSize(),
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun CloudProactiveCenterBody(
    vm: ProactiveCenterSession,
    contentPadding: PaddingValues = PaddingValues(0.dp),
    modifier: Modifier = Modifier,
) {
    val state by vm.uiState.collectAsStateWithLifecycle()
    val navController = LocalNavController.current
    val pullState = rememberPullToRefreshState()

    var pendingDeleteMonitor by remember { mutableStateOf<CloudProactiveMonitorRecord?>(null) }
    var pendingDeleteWebhook by remember { mutableStateOf<CloudProactiveWebhookRecord?>(null) }
    var showCloudSettingsSheet by remember { mutableStateOf(false) }

    Box(modifier = modifier) {
        val listContent: @Composable () -> Unit = {
            LazyColumn(
                modifier = Modifier
                    .fillMaxSize()
                    .testTag("proactive-center-list"),
                contentPadding = contentPadding + PaddingValues(
                    horizontal = SettingPageHorizontalInset,
                    vertical = 8.dp,
                ),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                // Part 1: On-device Scheduled Tasks & Auto Check-in
                localProactiveTasksItems(
                    onOpenConversation = { conversationId ->
                        navController.navigate(Screen.Chat(conversationId))
                    },
                )

                // Part 2: Cloud Proactive Follow-Ups
                if (!state.isPaired) {
                    item("cloud_unpaired") {
                        CloudUnpairedEntryCard(
                            onPair = { navController.navigate(Screen.SettingExperimentalMacGateway) },
                        )
                    }
                    return@LazyColumn
                }

                state.notice?.let { notice ->
                    item("notice") {
                        NoticeBanner(notice = notice)
                    }
                }

                val summary = state.summary
                val stories = state.stories ?: summary?.storylines.orEmpty()
                if (stories.isNotEmpty()) item("storylines") {
                    SettingCardGroup(title = "替你挂着的事") {
                        stories.forEach { line ->
                            item(
                                modifier = Modifier.settingTwoLine(),
                                headlineContent = { Text(line.title, maxLines = 2, overflow = TextOverflow.Ellipsis) },
                                supportingContent = { Text(line.detail, maxLines = 2, overflow = TextOverflow.Ellipsis) },
                                trailingContent = {
                                    if (line.canManage) StorylineMenu(line, "story:${line.id}" in state.mutatingKeys, vm::stopStory)
                                },
                            )
                        }
                    }
                }
                if (state.loading && summary == null) {
                    item("loading") {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 28.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            CircularProgressIndicator(modifier = Modifier.size(24.dp), strokeWidth = 2.dp)
                        }
                    }
                    return@LazyColumn
                }

                val loadError = state.loadError
                if (summary == null && loadError != null) {
                    item("load_error") {
                        SettingCardGroup(title = stringResource(R.string.proactive_section_cloud_group)) {
                            rawItem {
                                val workspace = workspaceColors()
                                val type = LocalAmberType.current
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(vertical = 4.dp),
                                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Text(
                                        text = describeProactiveError(loadError),
                                        style = type.secondary,
                                        color = workspace.red,
                                        modifier = Modifier.weight(1f),
                                    )
                                    TextButton(onClick = { vm.loadSummary(isRefresh = false) }) {
                                        Text(stringResource(R.string.proactive_detail_retry))
                                    }
                                }
                            }
                        }
                    }
                    return@LazyColumn
                }

                if (summary == null) return@LazyColumn

                if (summary.wakeups.isNotEmpty()) {
                    item("wakeups") {
                        WakeupsSection(
                            wakeups = summary.wakeups,
                            unsupported = ProactiveFeature.WAKEUPS in state.unsupportedFeatures,
                            mutatingKeys = state.mutatingKeys,
                            onCancelWakeup = vm::cancelWakeup,
                        )
                    }
                }

                item("cloud_settings_entry") {
                    CloudProactiveSettingsEntryCard(
                        summary = summary,
                        onOpen = { showCloudSettingsSheet = true },
                    )
                }

                item("chat_hint") {
                    val workspace = workspaceColors()
                    val type = LocalAmberType.current
                    Text(
                        text = stringResource(R.string.proactive_center_chat_hint),
                        style = type.meta,
                        color = workspace.faint,
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 4.dp, vertical = 6.dp),
                    )
                }
            }
        }

        if (state.isPaired) {
            PullToRefreshBox(
                isRefreshing = state.refreshing,
                onRefresh = { vm.refresh() },
                state = pullState,
                modifier = Modifier.fillMaxSize(),
            ) {
                listContent()
            }
        } else {
            listContent()
        }
    }

    val activeSummary = state.summary
    if (showCloudSettingsSheet && activeSummary != null) {
        CloudProactiveSettingsSheet(
            state = state,
            summary = activeSummary,
            vm = vm,
            onRequestDeleteMonitor = { pendingDeleteMonitor = it },
            onRequestDeleteWebhook = { pendingDeleteWebhook = it },
            onDismiss = { showCloudSettingsSheet = false },
        )
    }

    pendingDeleteMonitor?.let { monitor ->
        AlertDialog(
            onDismissRequest = { pendingDeleteMonitor = null },
            title = { Text(stringResource(R.string.proactive_center_confirm_delete_title)) },
            text = {
                Text(
                    stringResource(
                        R.string.proactive_center_confirm_delete_monitor,
                        monitor.title.ifBlank { monitor.id },
                    ),
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        pendingDeleteMonitor = null
                        vm.deleteMonitor(monitor.id)
                    },
                    modifier = Modifier.heightIn(min = 44.dp),
                ) {
                    Text(
                        text = stringResource(R.string.proactive_center_monitor_delete),
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            },
            dismissButton = {
                TextButton(
                    onClick = { pendingDeleteMonitor = null },
                    modifier = Modifier.heightIn(min = 44.dp),
                ) {
                    Text(stringResource(R.string.proactive_center_cancel))
                }
            },
        )
    }

    pendingDeleteWebhook?.let { webhook ->
        AlertDialog(
            onDismissRequest = { pendingDeleteWebhook = null },
            title = { Text(stringResource(R.string.proactive_center_confirm_delete_title)) },
            text = {
                Text(
                    stringResource(
                        R.string.proactive_center_confirm_delete_webhook,
                        webhook.name.ifBlank { webhook.id },
                    ),
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        pendingDeleteWebhook = null
                        vm.deleteWebhook(webhook.id)
                    },
                    modifier = Modifier.heightIn(min = 44.dp),
                ) {
                    Text(
                        text = stringResource(R.string.proactive_center_monitor_delete),
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            },
            dismissButton = {
                TextButton(
                    onClick = { pendingDeleteWebhook = null },
                    modifier = Modifier.heightIn(min = 44.dp),
                ) {
                    Text(stringResource(R.string.proactive_center_cancel))
                }
            },
        )
    }
}

@Composable
private fun CloudUnpairedEntryCard(onPair: () -> Unit) {
    val workspace = workspaceColors()
    val tokens = LocalAmberTokens.current
    val type = LocalAmberType.current

    SettingCardGroup(title = stringResource(R.string.proactive_section_cloud_group)) {
        item(
            onClick = onPair,
            modifier = Modifier.settingTwoLine(),
            leadingContent = { SettingTileIcon(Lucide.Cloud) },
            headlineContent = { Text(stringResource(R.string.proactive_center_unpaired_title)) },
            supportingContent = {
                Text(
                    text = stringResource(R.string.proactive_center_unpaired_body),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            },
            trailingContent = {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(2.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = stringResource(R.string.proactive_center_go_pair),
                        style = type.meta.copy(fontWeight = FontWeight.Medium),
                        color = tokens.accentLabel,
                    )
                    Icon(
                        imageVector = Lucide.ChevronRight,
                        contentDescription = null,
                        tint = workspace.faint,
                        modifier = Modifier.size(16.dp),
                    )
                }
            },
        )
    }
}

@Composable
private fun NoticeBanner(notice: ProactiveCenterNotice) {
    val workspace = workspaceColors()
    val type = LocalAmberType.current
    val isError = notice is ProactiveCenterNotice.Error || notice is ProactiveCenterNotice.UnsupportedFeature
    val text = when (notice) {
        ProactiveCenterNotice.Saved -> stringResource(R.string.proactive_center_saved)
        ProactiveCenterNotice.WakeupCancelled -> stringResource(R.string.proactive_center_wakeup_cancelled)
        ProactiveCenterNotice.MonitorDeleted -> stringResource(R.string.proactive_center_monitor_deleted)
        ProactiveCenterNotice.WebhookDeleted -> stringResource(R.string.proactive_center_webhook_deleted)
        ProactiveCenterNotice.TopicUnmuted -> stringResource(R.string.proactive_center_unmuted)
        is ProactiveCenterNotice.GithubSubscribed ->
            stringResource(R.string.proactive_center_github_subscribed, notice.slug)
        is ProactiveCenterNotice.UnsupportedFeature ->
            stringResource(R.string.proactive_center_error_unsupported)
        is ProactiveCenterNotice.Error -> describeProactiveError(notice.error)
    }
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(12.dp),
        color = if (isError) workspace.redContainer else workspace.greenContainer,
    ) {
        Text(
            text = text,
            style = type.secondary,
            color = if (isError) workspace.red else workspace.green,
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
        )
    }
}

@Composable
private fun WakeupsSection(
    wakeups: List<CloudProactiveWakeupRecord>,
    unsupported: Boolean,
    mutatingKeys: Set<String>,
    onCancelWakeup: (String) -> Unit,
) {
    val workspace = workspaceColors()
    val type = LocalAmberType.current
    SettingCardGroup(title = stringResource(R.string.proactive_center_section_wakeups)) {
        if (unsupported) {
            rawItem {
                Text(
                    text = stringResource(R.string.proactive_center_error_unsupported),
                    style = type.secondary,
                    color = workspace.red,
                )
            }
        }
        if (wakeups.isEmpty()) {
            rawItem {
                Text(
                    text = stringResource(R.string.proactive_center_wakeups_empty),
                    style = type.secondary,
                    color = workspace.muted,
                    modifier = Modifier.padding(vertical = 8.dp),
                )
            }
            return@SettingCardGroup
        }
        wakeups.forEach { wakeup ->
            val busy = "wakeup:${wakeup.id}" in mutatingKeys
            val sourceLabel = when (ProactiveCenterSession.classifyWakeupSource(wakeup.kind)) {
                WakeupSourceKind.COMMITMENT -> stringResource(R.string.proactive_center_wakeup_source_commitment)
                WakeupSourceKind.SNOOZE -> stringResource(R.string.proactive_center_wakeup_source_snooze)
                WakeupSourceKind.AGENT -> stringResource(R.string.proactive_center_wakeup_source_agent)
                WakeupSourceKind.UNKNOWN -> wakeup.kind.ifBlank {
                    stringResource(R.string.proactive_center_wakeup_source_agent)
                }
            }
            item(
                modifier = Modifier.settingTwoLine(),
                headlineContent = {
                    Text(
                        text = wakeup.title.ifBlank { wakeup.id },
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                },
                supportingContent = {
                    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(
                            text = buildString {
                                append(sourceLabel)
                                if (wakeup.triggerAtEpochMs > 0L) {
                                    append(" · ")
                                    append(formatDateTime(wakeup.triggerAtEpochMs))
                                }
                            },
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        if (wakeup.detail.isNotBlank()) {
                            Text(
                                text = wakeup.detail,
                                style = type.meta,
                                color = workspace.faint,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                },
                trailingContent = {
                    TextButton(
                        onClick = { onCancelWakeup(wakeup.id) },
                        enabled = !busy,
                        modifier = Modifier
                            .heightIn(min = 40.dp)
                            .testTag("proactive-wakeup-cancel-${wakeup.id}"),
                    ) {
                        Text(stringResource(R.string.proactive_center_wakeup_cancel))
                    }
                },
            )
        }
    }
}

@Composable
private fun RestraintAndPulseSection(
    restraint: CloudProactiveRestraintSnapshot,
    quietStartDraft: String,
    quietEndDraft: String,
    pulseTimeDraft: String,
    scheduleValidationError: Boolean,
    restraintUnsupported: Boolean,
    p2Unsupported: Boolean,
    mutatingKeys: Set<String>,
    onQuietHoursToggle: (Boolean) -> Unit,
    onQuietStartChanged: (String) -> Unit,
    onQuietEndChanged: (String) -> Unit,
    onDailyMaxPushesChanged: (Int) -> Unit,
    onPulseToggle: (Boolean) -> Unit,
    onPulseTimeChanged: (String) -> Unit,
    onCommitmentToggle: (Boolean) -> Unit,
    onSaveTimes: () -> Unit,
) {
    val workspace = workspaceColors()
    val type = LocalAmberType.current
    SettingCardGroup(title = stringResource(R.string.proactive_center_section_restraint)) {
        if (restraintUnsupported || p2Unsupported) {
            rawItem {
                Text(
                    text = stringResource(R.string.proactive_center_error_unsupported),
                    style = type.secondary,
                    color = workspace.red,
                )
            }
        }

        item(
            modifier = Modifier.settingTwoLine(),
            headlineContent = { Text(stringResource(R.string.proactive_center_quiet_hours)) },
            supportingContent = { Text(stringResource(R.string.proactive_center_quiet_hours_desc)) },
            trailingContent = {
                Switch(
                    checked = restraint.quietHoursEnabled,
                    onCheckedChange = {
                        if ("restraint:quietHoursEnabled" !in mutatingKeys) onQuietHoursToggle(it)
                    },
                )
            },
        )

        AnimatedVisibility(visible = restraint.quietHoursEnabled) {
            this@SettingCardGroup.rawItem {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 4.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    OutlinedTextField(
                        value = quietStartDraft,
                        onValueChange = onQuietStartChanged,
                        label = { Text(stringResource(R.string.proactive_center_quiet_start)) },
                        singleLine = true,
                        modifier = Modifier.weight(1f),
                    )
                    OutlinedTextField(
                        value = quietEndDraft,
                        onValueChange = onQuietEndChanged,
                        label = { Text(stringResource(R.string.proactive_center_quiet_end)) },
                        singleLine = true,
                        modifier = Modifier.weight(1f),
                    )
                }
            }
        }

        item(
            modifier = Modifier.settingTwoLine(),
            headlineContent = { Text(stringResource(R.string.proactive_center_daily_cap)) },
            supportingContent = {
                Text(
                    stringResource(
                        R.string.proactive_center_daily_cap_usage,
                        restraint.pushesToday,
                        restraint.dailyMaxPushes,
                        restraint.remainingToday,
                    ),
                )
            },
            trailingContent = {
                val capBusy = "restraint:dailyMaxPushes" in mutatingKeys
                CompactStepper(
                    value = restraint.dailyMaxPushes,
                    canDecrease = !capBusy && restraint.dailyMaxPushes > ProactiveCenterSession.MIN_DAILY_MAX_PUSHES,
                    canIncrease = !capBusy && restraint.dailyMaxPushes < ProactiveCenterSession.MAX_DAILY_MAX_PUSHES,
                    onDecrease = { onDailyMaxPushesChanged(restraint.dailyMaxPushes - 1) },
                    onIncrease = { onDailyMaxPushesChanged(restraint.dailyMaxPushes + 1) },
                )
            },
        )

        item(
            modifier = Modifier.settingTwoLine(),
            headlineContent = { Text(stringResource(R.string.proactive_center_pulse)) },
            supportingContent = {
                Text(
                    if (restraint.bufferedPulseCount > 0) {
                        stringResource(R.string.proactive_center_pulse_desc) + " · " +
                            stringResource(R.string.proactive_center_pulse_buffered, restraint.bufferedPulseCount)
                    } else {
                        stringResource(R.string.proactive_center_pulse_desc)
                    },
                )
            },
            trailingContent = {
                Switch(
                    checked = restraint.pulseEnabled,
                    onCheckedChange = {
                        if ("restraint:pulseEnabled" !in mutatingKeys) onPulseToggle(it)
                    },
                )
            },
        )

        AnimatedVisibility(visible = restraint.pulseEnabled) {
            this@SettingCardGroup.rawItem {
                OutlinedTextField(
                    value = pulseTimeDraft,
                    onValueChange = onPulseTimeChanged,
                    label = { Text(stringResource(R.string.proactive_center_pulse_time)) },
                    singleLine = true,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 4.dp),
                )
            }
        }

        if (restraint.quietHoursEnabled || restraint.pulseEnabled) {
            rawItem {
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    if (scheduleValidationError) {
                        Text(
                            text = stringResource(R.string.proactive_center_invalid_time),
                            style = type.meta,
                            color = workspace.red,
                        )
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.End,
                    ) {
                        TextButton(
                            onClick = onSaveTimes,
                            enabled = "restraint:schedule" !in mutatingKeys,
                            modifier = Modifier.heightIn(min = 40.dp),
                        ) {
                            Text(stringResource(R.string.proactive_center_save_schedule))
                        }
                    }
                }
            }
        }

        item(
            modifier = Modifier.settingTwoLine(),
            headlineContent = { Text(stringResource(R.string.proactive_center_commitment)) },
            supportingContent = { Text(stringResource(R.string.proactive_center_commitment_desc)) },
            trailingContent = {
                Switch(
                    checked = restraint.commitmentExtractionEnabled,
                    onCheckedChange = {
                        if ("restraint:commitmentExtractionEnabled" !in mutatingKeys) onCommitmentToggle(it)
                    },
                )
            },
        )
    }
}

@Composable
private fun MonitorsSection(
    monitors: List<CloudProactiveMonitorRecord>,
    deliveryModeUnsupported: Boolean,
    githubCreateUnsupported: Boolean,
    mutatingKeys: Set<String>,
    githubRepoInput: String,
    githubDeliveryMode: String,
    githubValidationError: GithubRepoValidationError?,
    creatingGithubMonitor: Boolean,
    onGithubRepoInputChanged: (String) -> Unit,
    onGithubDeliveryModeChanged: (String) -> Unit,
    onSubmitGithubMonitor: () -> Unit,
    onToggleMonitor: (String, Boolean) -> Unit,
    onChangeDeliveryMode: (String, String) -> Unit,
    onRequestDeleteMonitor: (CloudProactiveMonitorRecord) -> Unit,
) {
    val workspace = workspaceColors()
    val type = LocalAmberType.current
    SettingCardGroup(title = stringResource(R.string.proactive_center_section_monitors)) {
        if (deliveryModeUnsupported || githubCreateUnsupported) {
            rawItem {
                Text(
                    text = stringResource(R.string.proactive_center_error_unsupported),
                    style = type.secondary,
                    color = workspace.red,
                )
            }
        }

        rawItem {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 4.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(
                        imageVector = Lucide.Github,
                        contentDescription = null,
                        tint = workspace.ink,
                        modifier = Modifier.size(15.dp),
                    )
                    Text(
                        text = stringResource(R.string.proactive_center_github_title),
                        style = type.body.copy(fontWeight = FontWeight.Medium),
                        color = workspace.ink,
                    )
                }
                OutlinedTextField(
                    value = githubRepoInput,
                    onValueChange = onGithubRepoInputChanged,
                    placeholder = { Text(stringResource(R.string.proactive_center_github_placeholder)) },
                    singleLine = true,
                    isError = githubValidationError != null,
                    supportingText = githubValidationError?.let { err ->
                        {
                            Text(
                                when (err) {
                                    GithubRepoValidationError.EMPTY,
                                    GithubRepoValidationError.INVALID_FORMAT,
                                    -> stringResource(R.string.proactive_center_github_err_format)
                                    GithubRepoValidationError.INVALID_OWNER ->
                                        stringResource(R.string.proactive_center_github_err_owner)
                                    GithubRepoValidationError.INVALID_REPO ->
                                        stringResource(R.string.proactive_center_github_err_repo)
                                },
                            )
                        }
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("proactive-github-repo-input"),
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        FilterChip(
                            selected = githubDeliveryMode == ProactiveContract.DELIVERY_MODE_IMMEDIATE,
                            onClick = { onGithubDeliveryModeChanged(ProactiveContract.DELIVERY_MODE_IMMEDIATE) },
                            label = { Text(stringResource(R.string.proactive_center_monitor_delivery_immediate)) },
                        )
                        FilterChip(
                            selected = githubDeliveryMode == ProactiveContract.DELIVERY_MODE_DIGEST,
                            onClick = { onGithubDeliveryModeChanged(ProactiveContract.DELIVERY_MODE_DIGEST) },
                            label = { Text(stringResource(R.string.proactive_center_monitor_delivery_digest)) },
                        )
                    }
                    Button(
                        onClick = onSubmitGithubMonitor,
                        enabled = !creatingGithubMonitor && githubRepoInput.isNotBlank() && githubValidationError == null,
                        modifier = Modifier
                            .heightIn(min = 40.dp)
                            .testTag("proactive-github-subscribe-btn"),
                    ) {
                        if (creatingGithubMonitor) {
                            CircularProgressIndicator(
                                modifier = Modifier
                                    .padding(end = 6.dp)
                                    .size(14.dp),
                                strokeWidth = 2.dp,
                            )
                        }
                        Text(stringResource(R.string.proactive_center_github_subscribe))
                    }
                }
            }
        }

        if (monitors.isEmpty()) {
            rawItem {
                Text(
                    text = stringResource(R.string.proactive_center_monitors_empty),
                    style = type.secondary,
                    color = workspace.muted,
                    modifier = Modifier.padding(vertical = 8.dp),
                )
            }
            return@SettingCardGroup
        }

        monitors.forEach { monitor ->
            val toggleBusy = "monitor:toggle:${monitor.id}" in mutatingKeys
            val deliveryBusy = "monitor:delivery:${monitor.id}" in mutatingKeys
            val deleteBusy = "monitor:delete:${monitor.id}" in mutatingKeys
            val isDigest = monitor.deliveryMode.equals(ProactiveContract.DELIVERY_MODE_DIGEST, ignoreCase = true)

            rawItem {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 4.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(
                            modifier = Modifier.weight(1f),
                            verticalArrangement = Arrangement.spacedBy(2.dp),
                        ) {
                            Text(
                                text = monitor.title.ifBlank { monitor.url.ifBlank { monitor.id } },
                                style = type.body,
                                color = workspace.ink,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            if (monitor.url.isNotBlank()) {
                                Text(
                                    text = monitor.url,
                                    style = type.secondary,
                                    color = workspace.muted,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            Text(
                                text = buildString {
                                    append(stringResource(R.string.proactive_center_monitor_interval, monitor.intervalMinutes))
                                    monitor.lastOutcome?.takeIf { it.isNotBlank() }?.let {
                                        append(" · ")
                                        append(it)
                                    }
                                },
                                style = type.meta,
                                color = workspace.faint,
                            )
                        }
                        Switch(
                            checked = monitor.enabled,
                            onCheckedChange = { if (!toggleBusy) onToggleMonitor(monitor.id, it) },
                        )
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            FilterChip(
                                selected = !isDigest,
                                enabled = !deliveryBusy,
                                onClick = {
                                    if (isDigest) {
                                        onChangeDeliveryMode(monitor.id, ProactiveContract.DELIVERY_MODE_IMMEDIATE)
                                    }
                                },
                                label = { Text(stringResource(R.string.proactive_center_monitor_delivery_immediate)) },
                            )
                            FilterChip(
                                selected = isDigest,
                                enabled = !deliveryBusy,
                                onClick = {
                                    if (!isDigest) {
                                        onChangeDeliveryMode(monitor.id, ProactiveContract.DELIVERY_MODE_DIGEST)
                                    }
                                },
                                label = { Text(stringResource(R.string.proactive_center_monitor_delivery_digest)) },
                            )
                        }
                        TextButton(
                            onClick = { onRequestDeleteMonitor(monitor) },
                            enabled = !deleteBusy,
                        ) {
                            Icon(
                                imageVector = Lucide.Trash2,
                                contentDescription = null,
                                tint = workspace.red,
                                modifier = Modifier
                                    .padding(end = 4.dp)
                                    .size(14.dp),
                            )
                            Text(
                                text = stringResource(R.string.proactive_center_monitor_delete),
                                color = workspace.red,
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun WebhooksSection(
    webhooks: List<CloudProactiveWebhookRecord>,
    unsupported: Boolean,
    mutatingKeys: Set<String>,
    onToggleWebhook: (String, Boolean) -> Unit,
    onRequestDeleteWebhook: (CloudProactiveWebhookRecord) -> Unit,
) {
    val workspace = workspaceColors()
    val type = LocalAmberType.current
    SettingCardGroup(title = stringResource(R.string.proactive_center_section_webhooks)) {
        if (unsupported) {
            rawItem {
                Text(
                    text = stringResource(R.string.proactive_center_error_unsupported),
                    style = type.secondary,
                    color = workspace.red,
                )
            }
        }
        if (webhooks.isEmpty()) {
            rawItem {
                Text(
                    text = stringResource(R.string.proactive_center_webhooks_empty),
                    style = type.secondary,
                    color = workspace.muted,
                    modifier = Modifier.padding(vertical = 8.dp),
                )
            }
            return@SettingCardGroup
        }
        webhooks.forEach { webhook ->
            val toggleBusy = "webhook:toggle:${webhook.id}" in mutatingKeys
            val deleteBusy = "webhook:delete:${webhook.id}" in mutatingKeys
            rawItem {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 4.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(
                            modifier = Modifier.weight(1f),
                            verticalArrangement = Arrangement.spacedBy(2.dp),
                        ) {
                            Text(
                                text = webhook.name.ifBlank { webhook.id },
                                style = type.body,
                                color = workspace.ink,
                            )
                            if (webhook.instruction.isNotBlank()) {
                                Text(
                                    text = webhook.instruction,
                                    style = type.secondary,
                                    color = workspace.muted,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            Text(
                                text = stringResource(R.string.proactive_center_webhook_triggers, webhook.triggerCount),
                                style = type.meta,
                                color = workspace.faint,
                            )
                        }
                        Switch(
                            checked = webhook.enabled,
                            onCheckedChange = { if (!toggleBusy) onToggleWebhook(webhook.id, it) },
                        )
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.End,
                    ) {
                        TextButton(
                            onClick = { onRequestDeleteWebhook(webhook) },
                            enabled = !deleteBusy,
                        ) {
                            Text(
                                text = stringResource(R.string.proactive_center_monitor_delete),
                                color = workspace.red,
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun MutedTopicsSection(
    mutedTopics: List<CloudProactiveMutedTopic>,
    unsupported: Boolean,
    mutatingKeys: Set<String>,
    onUnmute: (String) -> Unit,
) {
    val workspace = workspaceColors()
    val type = LocalAmberType.current
    SettingCardGroup(title = stringResource(R.string.proactive_center_section_muted)) {
        if (unsupported) {
            rawItem {
                Text(
                    text = stringResource(R.string.proactive_center_error_unsupported),
                    style = type.secondary,
                    color = workspace.red,
                )
            }
        }
        if (mutedTopics.isEmpty()) {
            rawItem {
                Text(
                    text = stringResource(R.string.proactive_center_muted_empty),
                    style = type.secondary,
                    color = workspace.muted,
                    modifier = Modifier.padding(vertical = 8.dp),
                )
            }
            return@SettingCardGroup
        }
        mutedTopics.forEach { muted ->
            val busy = "unmute:${muted.topicKey}" in mutatingKeys
            item(
                modifier = Modifier.settingSingleLine(),
                headlineContent = {
                    Text(
                        text = muted.topicKey,
                        style = type.body.copy(fontFamily = FontFamily.Monospace),
                    )
                },
                supportingContent = if (muted.untilEpochMs > 0L) {
                    {
                        Text(
                            stringResource(
                                R.string.proactive_center_muted_until,
                                formatDateTime(muted.untilEpochMs),
                            ),
                        )
                    }
                } else null,
                trailingContent = {
                    TextButton(
                        onClick = { onUnmute(muted.topicKey) },
                        enabled = !busy,
                    ) {
                        Text(stringResource(R.string.proactive_center_unmute))
                    }
                },
            )
        }
    }
}

@Composable
private fun CloudProactiveSettingsEntryCard(
    summary: app.amber.feature.macgateway.CloudProactiveSummary,
    onOpen: () -> Unit,
) {
    val workspace = workspaceColors()
    val parts = buildList {
        if (summary.restraint.quietHoursEnabled) {
            add(
                stringResource(
                    R.string.proactive_center_summary_quiet,
                    summary.restraint.quietHoursStart,
                    summary.restraint.quietHoursEnd,
                ),
            )
        }
        add(stringResource(R.string.proactive_center_summary_cap, summary.restraint.dailyMaxPushes))
        if (summary.monitors.isNotEmpty()) {
            add(stringResource(R.string.proactive_center_summary_monitors, summary.monitors.size))
        }
        if (summary.webhooks.isNotEmpty()) {
            add(stringResource(R.string.proactive_center_summary_webhooks, summary.webhooks.size))
        }
    }
    SettingCardGroup(title = stringResource(R.string.proactive_section_cloud_group)) {
        item(
            onClick = onOpen,
            modifier = Modifier
                .settingTwoLine()
                .testTag("proactive-cloud-settings-entry"),
            leadingContent = { SettingTileIcon(Lucide.SlidersHorizontal) },
            headlineContent = { Text(stringResource(R.string.proactive_center_cloud_settings_title)) },
            supportingContent = {
                Text(
                    text = parts.joinToString(" · "),
                    maxLines = 1,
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
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun CloudProactiveSettingsSheet(
    state: CloudProactiveCenterUiState,
    summary: app.amber.feature.macgateway.CloudProactiveSummary,
    vm: ProactiveCenterSession,
    onRequestDeleteMonitor: (CloudProactiveMonitorRecord) -> Unit,
    onRequestDeleteWebhook: (CloudProactiveWebhookRecord) -> Unit,
    onDismiss: () -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val tokens = LocalAmberTokens.current

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = tokens.bg,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding(),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = SettingPageHorizontalInset, vertical = 4.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = stringResource(R.string.proactive_center_cloud_settings_title),
                    style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
                    color = tokens.ink,
                )
                IconButton(
                    onClick = onDismiss,
                    modifier = Modifier.defaultMinSize(minWidth = 44.dp, minHeight = 44.dp),
                ) {
                    Icon(
                        imageVector = Lucide.X,
                        contentDescription = stringResource(R.string.proactive_detail_close),
                        modifier = Modifier.size(18.dp),
                    )
                }
            }

            LazyColumn(
                modifier = Modifier.fillMaxWidth(),
                contentPadding = PaddingValues(
                    horizontal = SettingPageHorizontalInset,
                    vertical = 8.dp,
                ),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                state.notice?.let { notice ->
                    item("sheet_notice") {
                        NoticeBanner(notice = notice)
                    }
                }

                item("sheet_restraint") {
                    RestraintAndPulseSection(
                        restraint = summary.restraint,
                        quietStartDraft = state.quietStartDraft,
                        quietEndDraft = state.quietEndDraft,
                        pulseTimeDraft = state.pulseTimeDraft,
                        scheduleValidationError = state.scheduleValidationError,
                        restraintUnsupported = ProactiveFeature.RESTRAINT in state.unsupportedFeatures,
                        p2Unsupported = ProactiveFeature.RESTRAINT_P2 in state.unsupportedFeatures,
                        mutatingKeys = state.mutatingKeys,
                        onQuietHoursToggle = vm::setQuietHoursEnabled,
                        onQuietStartChanged = vm::onQuietStartChanged,
                        onQuietEndChanged = vm::onQuietEndChanged,
                        onDailyMaxPushesChanged = vm::setDailyMaxPushes,
                        onPulseToggle = vm::setPulseEnabled,
                        onPulseTimeChanged = vm::onPulseTimeChanged,
                        onCommitmentToggle = vm::setCommitmentExtractionEnabled,
                        onSaveTimes = vm::saveScheduleTimes,
                    )
                }

                item("sheet_heartbeat") {
                    CloudHeartbeatSettingsCard(
                        restraint = summary.restraint,
                        heartbeatAvailable = ProactiveFeature.HEARTBEAT !in state.unsupportedFeatures,
                        autoReactionAvailable = ProactiveFeature.AUTO_REACTION !in state.unsupportedFeatures,
                        customIntervalDraft = state.heartbeatCustomIntervalDraft,
                        digsDraft = state.heartbeatDigsDraft,
                        tokensDraft = state.heartbeatTokensDraft,
                        deliveriesDraft = state.heartbeatDeliveriesDraft,
                        intervalValidationError = state.heartbeatIntervalValidationError,
                        limitsValidationError = state.heartbeatLimitsValidationError,
                        busy = state.mutatingKeys.any {
                            it == "restraint:heartbeatInterval" ||
                                it == "restraint:heartbeatLimits" ||
                                it == "restraint:autoReactionsEnabled"
                        },
                        onSelectPresetInterval = vm::setHeartbeatIntervalMinutes,
                        onCustomIntervalChanged = vm::onHeartbeatCustomIntervalChanged,
                        onApplyCustomInterval = vm::applyCustomHeartbeatInterval,
                        onDigsChanged = vm::onHeartbeatDigsChanged,
                        onTokensChanged = vm::onHeartbeatTokensChanged,
                        onDeliveriesChanged = vm::onHeartbeatDeliveriesChanged,
                        onSaveLimits = vm::saveHeartbeatLimits,
                        onAutoReactionToggle = vm::setAutoReactionEnabled,
                    )
                }

                item("sheet_monitors") {
                    MonitorsSection(
                        monitors = summary.monitors,
                        deliveryModeUnsupported = ProactiveFeature.MONITOR_DELIVERY_MODE in state.unsupportedFeatures,
                        githubCreateUnsupported = ProactiveFeature.CREATE_GITHUB_MONITOR in state.unsupportedFeatures,
                        mutatingKeys = state.mutatingKeys,
                        githubRepoInput = state.githubRepoInput,
                        githubDeliveryMode = state.githubDeliveryMode,
                        githubValidationError = state.githubValidationError,
                        creatingGithubMonitor = state.creatingGithubMonitor,
                        onGithubRepoInputChanged = vm::onGithubRepoInputChanged,
                        onGithubDeliveryModeChanged = vm::onGithubDeliveryModeChanged,
                        onSubmitGithubMonitor = vm::submitGithubReleaseMonitor,
                        onToggleMonitor = vm::setMonitorEnabled,
                        onChangeDeliveryMode = vm::setMonitorDeliveryMode,
                        onRequestDeleteMonitor = onRequestDeleteMonitor,
                    )
                }

                item("sheet_webhooks") {
                    WebhooksSection(
                        webhooks = summary.webhooks,
                        unsupported = ProactiveFeature.WEBHOOKS in state.unsupportedFeatures,
                        mutatingKeys = state.mutatingKeys,
                        onToggleWebhook = vm::setWebhookEnabled,
                        onRequestDeleteWebhook = onRequestDeleteWebhook,
                    )
                }

                if (summary.restraint.mutedTopics.isNotEmpty()) {
                    item("sheet_muted_topics") {
                        MutedTopicsSection(
                            mutedTopics = summary.restraint.mutedTopics,
                            unsupported = ProactiveFeature.UNMUTE in state.unsupportedFeatures,
                            mutatingKeys = state.mutatingKeys,
                            onUnmute = vm::unmuteTopic,
                        )
                    }
                }

                if (summary.recentRuns.isNotEmpty()) {
                    item("sheet_recent_runs") {
                        RecentRunsSection(runs = summary.recentRuns)
                    }
                }
            }
        }
    }
}

@Composable
private fun RecentRunsSection(
    runs: List<CloudProactiveRunHistoryEntry>,
) {
    val workspace = workspaceColors()
    val type = LocalAmberType.current
    var expanded by remember { mutableStateOf(false) }
    val previewRuns = remember(runs) { runs.take(8) }

    SettingCardGroup(title = "") {
        item(
            onClick = { expanded = !expanded },
            modifier = Modifier.settingSingleLine(),
            headlineContent = {
                Text(stringResource(R.string.proactive_center_runs_collapsed_title, runs.size))
            },
            trailingContent = {
                Icon(
                    imageVector = if (expanded) Lucide.ChevronUp else Lucide.ChevronDown,
                    contentDescription = null,
                    tint = workspace.faint,
                    modifier = Modifier.size(16.dp),
                )
            },
        )
        if (expanded) {
            previewRuns.forEach { run ->
                item(
                    modifier = Modifier.settingTwoLine(),
                    headlineContent = {
                        Text(
                            text = run.title.ifBlank { stringResource(R.string.proactive_card_source_agent) },
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    },
                    supportingContent = {
                        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            if (run.summary.isNotBlank()) {
                                Text(
                                    text = run.summary,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            val outcomeLabel = humanizeRunOutcome(run.outcome)
                            val meta = buildString {
                                if (run.timestampEpochMs > 0L) append(formatDateTime(run.timestampEpochMs))
                                if (outcomeLabel.isNotBlank()) {
                                    if (isNotEmpty()) append(" · ")
                                    append(outcomeLabel)
                                }
                            }
                            if (meta.isNotBlank()) {
                                Text(
                                    text = meta,
                                    style = type.meta,
                                    color = workspace.faint,
                                )
                            }
                        }
                    },
                )
            }
        }
    }
}

@Composable
private fun humanizeRunOutcome(outcome: String): String = when (outcome.trim().lowercase()) {
    "" -> ""
    "delivered", "sent", "notified", "pushed" -> stringResource(R.string.proactive_run_outcome_delivered)
    "buffered", "digest", "digested" -> stringResource(R.string.proactive_run_outcome_buffered)
    "suppressed", "skipped", "silent", "noop", "no_change", "unchanged", "ok" ->
        stringResource(R.string.proactive_run_outcome_quiet)
    "failed", "error" -> stringResource(R.string.proactive_run_outcome_failed)
    else -> stringResource(R.string.proactive_run_outcome_done)
}

@Composable
private fun describeProactiveError(error: ProactiveCenterError): String = when (error) {
    ProactiveCenterError.UnsupportedOnServer -> stringResource(R.string.proactive_center_error_unsupported)
    ProactiveCenterError.Unreachable -> stringResource(R.string.proactive_center_error_unreachable)
    ProactiveCenterError.Unauthorized -> stringResource(R.string.proactive_center_error_unauthorized)
    is ProactiveCenterError.Generic -> stringResource(R.string.proactive_center_error_generic, error.message)
}

private fun formatDateTime(epochMs: Long): String =
    DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(epochMs))
