package app.amber.feature.ui.pages.setting

import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.fragment.app.FragmentActivity
import app.amber.feature.macgateway.ConversationHandoffItem
import app.amber.feature.macgateway.CrossDeviceApprovalEntry
import app.amber.feature.macgateway.CrossDeviceHandoffEntry
import app.amber.feature.macgateway.CrossDeviceWave2Contract
import app.amber.feature.macgateway.GatewayEndpointRole
import app.amber.feature.macgateway.MacGatewayRepository
import app.amber.feature.macgateway.PendingApprovalItem
import app.amber.feature.ui.components.ui.Switch
import app.amber.feature.ui.components.ui.workspaceColors
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

/**
 * #3 Approve Anywhere: Pending cross-device approvals & ask_user prompts card in "Amber 多终端".
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun CrossDeviceApprovalsSettingsSection(
    repository: MacGatewayRepository,
    role: GatewayEndpointRole,
    state: MacGatewayRepository.State,
) {
    val connection = state.connection ?: return
    val approvals by repository.pendingApprovals.collectAsStateWithLifecycle()
    val supported by repository.approvalsSupported.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val activity = LocalActivity.current as? FragmentActivity
    val scope = rememberCoroutineScope()
    val workspace = workspaceColors()
    var busy by remember { mutableStateOf(false) }
    var feedback by remember(connection.gatewayId, state.generation) { mutableStateOf<Pair<String, Boolean>?>(null) }

    LaunchedEffect(connection.gatewayId, state.generation, state.reachable) {
        if (state.reachable == false) return@LaunchedEffect
        repository.refreshPendingApprovals(state.generation)
    }

    if (!supported && approvals.isEmpty()) return

    ExperimentSectionCard(title = "待处理审批") {
        ExperimentNote("其他设备或云端有需要你确认的操作和提问时，可以直接在这里一键处理。")
        feedback?.let { (message, isError) ->
            ExperimentNote(text = message, error = isError)
        }
        ExperimentActionRow {
            ExperimentActionButton("刷新待处理", enabled = !busy) {
                busy = true
                feedback = null
                scope.launch {
                    try {
                        repository.refreshPendingApprovals(state.generation)
                    } finally {
                        busy = false
                    }
                }
            }
        }
        if (approvals.isEmpty()) {
            Text(
                text = "当前没有等待确认的操作或提问。",
                style = MaterialTheme.typography.bodySmall,
                color = workspace.muted,
            )
        } else {
            ExperimentDivider(startPadding = 0.dp)
            approvals.take(6).forEach { item ->
                PendingApprovalSettingCard(
                    item = item,
                    busy = busy,
                    onResolve = { decision, answer ->
                        busy = true
                        feedback = null
                        scope.launch {
                            try {
                                val response = repository.resolveCrossDeviceApproval(
                                    entry = CrossDeviceApprovalEntry(role, connection.name, item, state.generation),
                                    decision = decision,
                                    answer = answer,
                                    reason = if (decision == CrossDeviceWave2Contract.DECISION_DENY) "用户在手机上拒绝" else null,
                                    verifyForeground = activity?.let { host -> { host.verifyGatewayApproval(item.riskLevel, item.toolName) } },
                                )
                                val fb = response.toApprovalFeedback()
                                feedback = fb.message to fb.isError
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (error: Exception) {
                                val fb = error.toApprovalFeedback(context)
                                feedback = fb.message to fb.isError
                            } finally {
                                busy = false
                            }
                        }
                    },
                )
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun PendingApprovalSettingCard(
    item: PendingApprovalItem,
    busy: Boolean,
    onResolve: (decision: String, answer: String?) -> Unit,
) {
    val workspace = workspaceColors()
    var answerText by remember(item) { mutableStateOf("") }
    var confirmingHighRisk by remember(item) { mutableStateOf(false) }
    val sourceLabel = CrossDeviceWave2Contract.formatPlatformLabel(item.sourcePlatform)
    val heading = if (item.isAskUser) "来自 $sourceLabel 的提问" else "来自 $sourceLabel 的操作确认"
    val body = if (item.isAskUser) {
        item.question?.takeIf { it.isNotBlank() } ?: item.detail.ifBlank { "等待你的回答" }
    } else {
        item.detail.takeIf { it.isNotBlank() } ?: item.toolName.ifBlank { "请求执行操作" }
    }

    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(12.dp),
        color = workspace.paper,
        border = BorderStroke(1.dp, workspace.hairline),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = heading,
                style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                color = workspace.faint,
            )
            Text(
                text = body,
                style = MaterialTheme.typography.bodyMedium,
                color = workspace.ink,
                maxLines = 4,
                overflow = TextOverflow.Ellipsis,
            )
            if (item.isAskUser) {
                val options = item.options.orEmpty().filter { it.isNotBlank() }
                if (options.isNotEmpty()) {
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        options.take(6).forEach { option ->
                            ExperimentActionButton(option, enabled = !busy) {
                                onResolve(CrossDeviceWave2Contract.DECISION_ANSWER, option)
                            }
                        }
                    }
                }
                OutlinedTextField(
                    value = answerText,
                    onValueChange = { answerText = it },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                    placeholder = { Text("输入回复内容…") },
                )
                ExperimentActionRow {
                    ExperimentActionButton(
                        text = "发送回答",
                        enabled = !busy && answerText.isNotBlank(),
                        primary = true,
                    ) {
                        onResolve(CrossDeviceWave2Contract.DECISION_ANSWER, answerText.trim())
                    }
                    ExperimentActionButton("忽略", enabled = !busy, danger = true) {
                        onResolve(CrossDeviceWave2Contract.DECISION_DENY, null)
                    }
                }
            } else {
                val needsBiometric = item.requiresBiometricApproval
                if (needsBiometric) {
                    ExperimentNote(
                        if (confirmingHighRisk) "再次点击后将进行生物识别确认。" else "此操作风险较高，批准需本机生物识别确认。",
                        error = true,
                    )
                }
                ExperimentActionRow {
                    ExperimentActionButton(
                        text = if (needsBiometric && confirmingHighRisk) "确认批准" else "批准",
                        enabled = !busy,
                        primary = true,
                    ) {
                        if (needsBiometric && !confirmingHighRisk) {
                            confirmingHighRisk = true
                        } else {
                            onResolve(CrossDeviceWave2Contract.DECISION_APPROVE, null)
                        }
                    }
                    ExperimentActionButton("拒绝", enabled = !busy, danger = true) {
                        confirmingHighRisk = false
                        onResolve(CrossDeviceWave2Contract.DECISION_DENY, null)
                    }
                }
            }
        }
    }
}

/**
 * #4 Live DeviceContextSnapshot toggle & status card in "Amber 多终端".
 */
@Composable
internal fun DeviceContextSnapshotSettingsSection(
    repository: MacGatewayRepository,
    state: MacGatewayRepository.State,
) {
    if (state.connection == null) return
    val reportState by repository.deviceContextState.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    val workspace = workspaceColors()
    var busy by remember { mutableStateOf(false) }

    val statusSummary = when {
        !reportState.enabled && reportState.lastError != null -> "已停止上报，等待清除云端快照"
        !reportState.enabled -> "已关闭"
        reportState.unsupported -> "服务端暂未开启此能力"
        reportState.lastUploadedAtMs != null -> {
            val snap = reportState.lastSnapshot
            val parts = buildList {
                snap?.batteryPercent?.let { pct ->
                    add(if (snap.charging == true) "电量 $pct%（充电中）" else "电量 $pct%")
                }
                snap?.networkType?.let { net ->
                    add(
                        when (net) {
                            CrossDeviceWave2Contract.NETWORK_WIFI -> "Wi-Fi"
                            CrossDeviceWave2Contract.NETWORK_CELLULAR -> "移动网络"
                            CrossDeviceWave2Contract.NETWORK_ETHERNET -> "有线网络"
                            else -> "离线"
                        },
                    )
                }
                add(formatShortTime(reportState.lastUploadedAtMs!!))
            }
            parts.joinToString(" · ")
        }
        else -> "等待同步"
    }

    ExperimentSectionCard(title = "设备活跃状态") {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(
                    text = "同步本机活跃状态",
                    style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium),
                    color = workspace.ink,
                )
                Text(
                    text = "同步电量、网络与前后台状态，方便多设备智能提醒",
                    style = MaterialTheme.typography.bodySmall,
                    color = workspace.muted,
                )
            }
            Switch(
                checked = reportState.enabled,
                enabled = !busy,
                onCheckedChange = { checked ->
                    if (busy) return@Switch
                    busy = true
                    scope.launch {
                        try {
                            repository.setDeviceContextSnapshotEnabled(checked)
                        } finally {
                            busy = false
                        }
                    }
                },
            )
        }
        ExperimentStatusRow("当前状态", statusSummary)
        val context = LocalContext.current
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text("通知用于云端洞察", style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium), color = workspace.ink)
                Text(
                    "新通知的脱敏摘要会发送给云端模型，生成的留言在配对设备上可见。",
                    style = MaterialTheme.typography.bodySmall,
                    color = workspace.muted,
                )
            }
            Switch(
                checked = reportState.notificationEnabled,
                enabled = !busy && reportState.enabled && (reportState.notificationEnabled ||
                    (!reportState.notificationUnsupported && !reportState.unsupported)),
                onCheckedChange = { checked ->
                    if (checked && !reportState.notificationAccess) {
                        context.startActivity(android.content.Intent(android.provider.Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
                        return@Switch
                    }
                    busy = true
                    scope.launch {
                        try {
                            repository.setNotificationInsightEnabled(checked)
                        } finally {
                            busy = false
                        }
                    }
                },
            )
        }
        if (reportState.enabled && reportState.notificationUnsupported) {
            ExperimentNote("云端暂不支持通知洞察")
        }
    }
}

/**
 * #5 Unified four-platform sync card (Soul / Memory / PersonalTodo / Rules) in "Amber 多终端".
 */
@Composable
internal fun CrossDeviceUnifiedSyncSettingsSection(
    repository: MacGatewayRepository,
    state: MacGatewayRepository.State,
) {
    if (state.connection == null) return
    val syncSummary by repository.crossDeviceSyncSummary.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()

    val lastSyncLabel = when {
        syncSummary.syncing -> "同步中…"
        syncSummary.lastError != null -> "同步未完成"
        syncSummary.lastSyncAtMs != null -> "上次同步 ${formatShortTime(syncSummary.lastSyncAtMs!!)}"
        else -> "自动同步已开启"
    }
    val detailLabel = buildList {
        add("人设" + syncMark(syncSummary.soulSynced))
        add(if (state.cloudFullMemorySyncEnabled) "记忆" + syncMark(syncSummary.memorySynced) else "记忆（已关闭）")
        add(
            if (!syncSummary.todoSupported) "待办（服务端暂未开启）"
            else "待办" + syncMark(syncSummary.todoSynced),
        )
        add(
            when {
                !syncSummary.rulesSupported -> "规则（服务端暂未开启）"
                syncSummary.rulesCount != null -> "规则（${syncSummary.activeRulesCount ?: syncSummary.rulesCount} 条）"
                else -> "规则" + syncMark(syncSummary.rulesSynced)
            },
        )
    }.joinToString(" · ")

    ExperimentSectionCard(title = "四端数据同步") {
        ExperimentNote("自动在手机、Mac、iPhone 与鸿蒙之间同步形象人设、个人记忆、待办清单与协作规则。")
        ExperimentStatusRow("同步状态", lastSyncLabel)
        ExperimentStatusRow("同步内容", detailLabel)
        syncSummary.lastError?.let { err ->
            ExperimentNote(err, error = true)
        }
        ExperimentActionRow {
            ExperimentActionButton(
                text = if (syncSummary.syncing) "正在同步…" else "立即同步",
                enabled = !syncSummary.syncing && state.reachable != false,
                primary = true,
            ) {
                scope.launch {
                    repository.syncAllCrossDeviceData(state.generation)
                }
            }
        }
    }
}

/**
 * #7 Conversation Handoff inbox card in "Amber 多终端".
 */
@Composable
internal fun ConversationHandoffSettingsSection(
    repository: MacGatewayRepository,
    role: GatewayEndpointRole,
    state: MacGatewayRepository.State,
    onContinueHandoff: (CrossDeviceHandoffEntry) -> Unit,
) {
    val connection = state.connection ?: return
    val handoffs by repository.latestHandoffs.collectAsStateWithLifecycle()
    val supported by repository.handoffSupported.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    val workspace = workspaceColors()
    var busy by remember { mutableStateOf(false) }

    LaunchedEffect(connection.gatewayId, state.generation, state.reachable) {
        if (state.reachable == false) return@LaunchedEffect
        repository.refreshLatestHandoffs(expectedGeneration = state.generation)
    }

    if (!supported && handoffs.isEmpty()) return

    ExperimentSectionCard(title = "对话接力") {
        ExperimentNote("在其他设备发起「接力到其他设备」后，可以在这里或对话页顶部一键接着聊。")
        ExperimentActionRow {
            ExperimentActionButton("刷新接力", enabled = !busy) {
                busy = true
                scope.launch {
                    try {
                        repository.refreshLatestHandoffs(expectedGeneration = state.generation)
                    } finally {
                        busy = false
                    }
                }
            }
        }
        if (handoffs.isEmpty()) {
            Text(
                text = "暂时没有来自其他设备的接力对话。",
                style = MaterialTheme.typography.bodySmall,
                color = workspace.muted,
            )
        } else {
            ExperimentDivider(startPadding = 0.dp)
            handoffs.take(4).forEach { item ->
                val entry = CrossDeviceHandoffEntry(
                    slotRole = role,
                    gatewayName = connection.name,
                    item = item,
                    connectionGeneration = state.generation,
                )
                HandoffInboxItemCard(
                    item = item,
                    busy = busy,
                    onContinue = { onContinueHandoff(entry) },
                    onDismiss = {
                        busy = true
                        scope.launch {
                            try {
                                repository.dismissHandoff(entry)
                            } finally {
                                busy = false
                            }
                        }
                    },
                )
            }
        }
    }
}

@Composable
private fun HandoffInboxItemCard(
    item: ConversationHandoffItem,
    busy: Boolean,
    onContinue: () -> Unit,
    onDismiss: () -> Unit,
) {
    val workspace = workspaceColors()
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(12.dp),
        color = workspace.paper,
        border = BorderStroke(1.dp, workspace.hairline),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text(
                text = "继续来自 ${item.sourceLabel()} 的对话",
                style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                color = workspace.faint,
            )
            Text(
                text = item.title?.takeIf { it.isNotBlank() } ?: item.summary.take(60),
                style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium),
                color = workspace.ink,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (item.summary.isNotBlank()) {
                Text(
                    text = item.summary,
                    style = MaterialTheme.typography.bodySmall,
                    color = workspace.muted,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            ExperimentActionRow {
                ExperimentActionButton("继续对话", enabled = !busy, primary = true, onClick = onContinue)
                ExperimentActionButton("忽略", enabled = !busy, onClick = onDismiss)
            }
        }
    }
}

private fun syncMark(status: Boolean?): String = when (status) {
    true -> "（已同步）"
    false -> "（待重试）"
    null -> ""
}

private fun formatShortTime(epochMs: Long): String =
    SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(epochMs))
