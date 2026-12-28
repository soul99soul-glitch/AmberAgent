package app.amber.feature.ui.pages.personalagent

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.amber.agent.Screen
import app.amber.core.utils.base64Encode
import app.amber.feature.macgateway.*
import app.amber.feature.ui.components.ds.AmberSegmentedTrack
import app.amber.feature.ui.context.LocalNavController
import app.amber.feature.ui.pages.setting.MultiDeviceCardSurface
import app.amber.feature.ui.theme.LocalAmberTokens
import com.composables.icons.lucide.CircleAlert
import com.composables.icons.lucide.CircleCheck
import com.composables.icons.lucide.CircleDot
import com.composables.icons.lucide.CircleMinus
import com.composables.icons.lucide.CircleX
import com.composables.icons.lucide.Lucide
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

internal val LocalCollaborationEntries = compositionLocalOf<State<List<CenterEntry>>> { mutableStateOf(emptyList()) }

@Composable
internal fun CollaborationCenter(
    root: MacGatewayRepository,
    modifier: Modifier,
    isActive: Boolean,
    inbox: @Composable (Modifier) -> Unit,
) {
    val ledger = root.collab?.ledger ?: return inbox(modifier)
    val cloudState by root.state.collectAsStateWithLifecycle()
    val macState by root.slot(GatewayEndpointRole.MAC).state.collectAsStateWithLifecycle()
    val connections = listOfNotNull(cloudState.connection, macState.connection)
    val tokens = LocalAmberTokens.current
    var showActivity by remember { mutableStateOf(false) }
    val entries by LocalCollaborationEntries.current
    var refresh by remember { mutableIntStateOf(0) }
    var offline by remember(cloudState.connection) { mutableStateOf(false) }

    LaunchedEffect(cloudState.connection, cloudState.generation, refresh) {
        val device = cloudState.connection?.deviceId ?: return@LaunchedEffect
        offline = false
        try {
            val client = root.deliveryClient(cloudState.generation)
            if (client.negotiateDelivery()) ledger.sync(client, device)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            offline = e !is MacGatewayException.NotFound
        }
    }
    Column(modifier) {
        val count = remember(entries) { entries.count { it.needsAttention } }
        AmberSegmentedTrack(
            selectedIndex = if (showActivity) 1 else 0, optionCount = 2, onSelect = { showActivity = it == 1 },
            shape = CircleShape, trackColor = tokens.surface2, thumbColor = tokens.raised,
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 6.dp),
        ) { index, active ->
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(if (index == 0) "待办" else "跨端动态", color = if (active) tokens.ink else tokens.ink3,
                    style = MaterialTheme.typography.labelLarge)
                if (index == 1 && count > 0) {
                    Text(if (count > 99) "99+" else count.toString(),
                        Modifier.background(tokens.accent.copy(alpha = 0.12f), CircleShape)
                            .padding(horizontal = 6.dp, vertical = 1.dp),
                        color = tokens.accentLabel, style = MaterialTheme.typography.labelSmall)
                }
            }
        }
        if (!showActivity) inbox(Modifier.weight(1f))
        else key(connections, cloudState.generation) {
            ActivityContent(root, ledger, entries, connections, cloudState.generation, isActive, offline, refresh, { refresh++ },
                Modifier.weight(1f).padding(horizontal = 14.dp)) { showActivity = false }
        }
    }
}

@Composable
private fun ActivityContent(
    root: MacGatewayRepository, ledger: CollabLedger, entries: List<CenterEntry>,
    connections: List<MacGatewayConnection>, generation: Long, isActive: Boolean,
    offline: Boolean, refresh: Int, reload: () -> Unit,
    modifier: Modifier, close: () -> Unit,
) {
    val nav = LocalNavController.current
    val tokens = LocalAmberTokens.current
    val scope = rememberCoroutineScope()
    val devices by root.deviceToolLoopState.collectAsStateWithLifecycle()
    val connected by root.peerDirectConnectedPeerIds.collectAsStateWithLifecycle()
    val names = remember(devices.pairedDevices, connected, connections) {
        buildMap {
            connections.filter { it.role == GatewayEndpointRole.MAC }.forEach { put(it.gatewayId, it.name) }
            root.projectPairedDevices(devices.pairedDevices).forEach { put(it.deviceId, it.deviceName) }
        }
    }
    var filter by remember { mutableStateOf(ActivityFilter.ACTIVE) }
    var selected by remember { mutableStateOf<Pair<String, String>?>(null) }
    var notice by remember(selected, refresh) { mutableStateOf<String?>(null) }
    val entry = entries.firstOrNull { (it.realm to it.taskId) == selected }
    BackHandler(enabled = isActive) { if (entry != null) selected = null else close() }
    Column(modifier) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            if (entry == null) {
                Row(Modifier.weight(1f).horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    ActivityFilter.entries.forEach { option ->
                        val count = remember(entries, option) { option.attentionCount(entries) }
                        FilterChip(filter == option, { filter = option }, {
                            Text(if (count > 0) "${option.label} · $count" else option.label)
                        })
                    }
                }
            } else {
                TextButton(onClick = { selected = null }) { Text("返回") }
                Text("任务详情", Modifier.weight(1f), style = MaterialTheme.typography.titleMedium, color = tokens.ink)
            }
            TextButton(onClick = reload) { Text("刷新") }
        }
        (notice ?: "暂时只能查看本机记录".takeIf { offline })?.let {
            Text(it, color = tokens.ink3, style = MaterialTheme.typography.bodySmall)
        }
        if (entry == null) {
            val time = remember(entries, filter, refresh) { ActivityTime(System.currentTimeMillis()) }
            val groups = remember(entries, time) {
                if (filter == ActivityFilter.ALL) time.groups(entries)
                else entries.filter(filter::includes).groupBy { "" }
            }
            key(filter) {
                LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (groups.isEmpty()) item {
                        Text(when (filter) {
                            ActivityFilter.ACTIVE -> "暂无进行中或待处理的任务"
                            ActivityFilter.SILENT -> "暂无静默交付"
                            ActivityFilter.ALL -> "暂无跨端记录"
                        }, Modifier.padding(16.dp), color = tokens.ink3)
                    }
                    groups.forEach { (group, rows) ->
                        if (group.isNotEmpty()) item { Text(group, color = tokens.ink3, style = MaterialTheme.typography.labelMedium) }
                        items(rows, key = { "${it.realm.length}:${it.realm}:${it.taskId}" }) { row ->
                            val device = row.participantId
                            val role = row.roleText(device, names)
                            val title = row.activityTitle(role)
                            MultiDeviceCardSurface(Modifier.clickable { selected = row.realm to row.taskId }) {
                                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    if (filter.showsUnread(row)) Box(Modifier.size(7.dp)
                                        .background(MaterialTheme.colorScheme.error, CircleShape)
                                        .semantics { contentDescription = "未读" })
                                    Text(title, Modifier.weight(1f), maxLines = 2, overflow = TextOverflow.Ellipsis,
                                        color = tokens.ink, style = MaterialTheme.typography.titleSmall)
                                    Text(time.label(row.activityAtMs), color = tokens.ink3, style = MaterialTheme.typography.labelSmall)
                                }
                                Text(if (title == role) row.statusText() else "$role · ${row.statusText()}",
                                    color = tokens.ink3, style = MaterialTheme.typography.bodySmall)
                            }
                        }
                    }
                }
            }
            return@Column
        }
        val device = entry.participantId
        val remote = entry.realm == "cloud" && entry.deliveryId?.startsWith("local:") == false
        fun sameDelivery(item: CenterEntry) = item.valid(device) && item.taskId == entry.taskId &&
            item.deliveryId == entry.deliveryId && item.resultVersion == entry.resultVersion &&
            item.owner == entry.owner && item.executor == entry.executor
        var detail by remember(selected, entry.deliveryId, entry.resultVersion, entry.prunedAtMs) { mutableStateOf<CenterEntry?>(null) }
        LaunchedEffect(selected, refresh, entry.deliveryId, entry.resultVersion, entry.state, entry.prunedAtMs) {
            if (!remote) return@LaunchedEffect
            try {
                val item = root.deliveryClient(generation).centerDetail(entry.taskId)
                if (sameDelivery(item)) {
                    detail = item.copy(branches = item.branches.map { branch ->
                        val saved = entry.branches.singleOrNull { it.callId == branch.callId && it.workItemId == branch.workItemId }
                            ?: entry.branches.singleOrNull()?.takeIf { item.branches.size == 1 }
                        branch.copy(request = branch.request ?: saved?.request, result = branch.result ?: saved?.result,
                            timeline = branch.timeline.ifEmpty { saved?.timeline.orEmpty() },
                            attachmentRefs = branch.attachmentRefs.ifEmpty { saved?.attachmentRefs.orEmpty() })
                    })
                }
            } catch (_: MacGatewayException) {
                notice = "暂时只能查看本机记录"
            }
        }
        fun action(block: suspend () -> Unit) {
            scope.launch {
                notice = null
                try {
                    block()
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    notice = "暂时未能完成，请稍后重试"
                }
            }
        }
        suspend fun syncView(unread: Boolean? = null, archive: Boolean? = null) {
            val item = root.deliveryClient(generation).centerView(entry.taskId, unread, archive)
            check(sameDelivery(item))
            ledger.saveCenterEntry(device, item)
        }
        fun view(unread: Boolean? = null, archive: Boolean? = null) = action {
            if (!remote || unread == false) ledger.changeView(device, entry, unread, archive)
            if (remote) syncView(unread, archive)
        }
        LaunchedEffect(selected, entry.deliveryId, entry.resultVersion, entry.silentDelivery, isActive) {
            if (!isActive || !entry.silentDelivery || !entry.unread) return@LaunchedEffect
            try {
                ledger.changeView(device, entry, unread = false)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                notice = "暂时无法更新已读状态"
                return@LaunchedEffect
            }
            if (!remote) return@LaunchedEffect
            try {
                syncView(unread = false)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                notice = "暂时只能查看本机记录"
            }
        }
        fun open(quote: String? = null) = action {
            val node = ledger.anchor(entry, device)
            if (node == null) notice = "原对话或对应消息已不可用"
            else nav.navigate(Screen.Chat(entry.origin.conversationId, nodeId = node, text = quote?.base64Encode()))
        }
        val full = detail?.takeIf { it.branches.isNotEmpty() } ?: entry
        var expanded by remember(selected) { mutableStateOf(false) }
        LazyColumn(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            item {
                Text("${entry.roleText(device, names)} · ${entry.statusText()}", color = tokens.ink2)
            }
            itemsIndexed(full.branches) { index, branch ->
                MultiDeviceCardSurface {
                    val request = branch.prompt?.takeIf { it.isNotBlank() } ?: entry.requestPreview?.takeIf { index == 0 }
                    request?.takeIf { it.isNotBlank() }?.let {
                        Text("请求", color = tokens.ink3)
                        Text(it)
                    }
                    Text("进展", color = tokens.ink3)
                    branch.progressSteps(entry).forEach { step ->
                        val (icon, tint) = when (step.state) {
                            CollabProgressStepState.DONE -> Lucide.CircleCheck to Color(0xFF22A06B)
                            CollabProgressStepState.ACTIVE -> Lucide.CircleDot to tokens.accent
                            CollabProgressStepState.WAITING_APPROVAL -> Lucide.CircleAlert to Color(0xFFD97706)
                            CollabProgressStepState.FAILED -> Lucide.CircleX to MaterialTheme.colorScheme.error
                            CollabProgressStepState.CANCELLED -> Lucide.CircleMinus to tokens.ink3
                        }
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Icon(icon, contentDescription = null, modifier = Modifier.size(16.dp), tint = tint)
                            Text(step.label, style = MaterialTheme.typography.bodySmall)
                        }
                    }
                    val result = branch.text?.takeIf { it.isNotBlank() }
                    (result ?: entry.resultPreview?.takeIf { full.branches.size == 1 && it.isNotBlank() })?.let {
                        Text("结果", color = tokens.ink3)
                        SelectionContainer { Text(it) }
                    }
                    if (branch.attachmentRefs.isNotEmpty()) Text("附件 · ${branch.attachmentRefs.size} 个", color = tokens.ink3)
                    if (entry.owner == device && result != null) TextButton(onClick = {
                        full.quote(branch)?.let { quote -> open(quote) }
                    }) { Text("引用结果继续讨论") }
                }
            }
            if (device == entry.owner) item {
                Row {
                    TextButton(onClick = { open() }) { Text("跳回原对话") }
                    if (entry.canRetrySummary) TextButton(onClick = {
                        action { root.retrySummary(entry); reload() }
                    }) { Text("重试汇总") }
                }
            }
            item {
                TextButton(onClick = { expanded = !expanded }) { Text(if (expanded) "收起任务信息" else "更多任务信息") }
                if (expanded) {
                    Text("第 ${entry.resultVersion} 版 · ${deliveryLabels[entry.deliveryMode]}", color = tokens.ink3)
                    full.branches.forEach { branch ->
                        listOfNotNull(branch.workItemId, branch.callId).forEach { Text(it, color = tokens.ink3) }
                        branch.attachmentRefs.forEach { Text("附件 · $it", color = tokens.ink3) }
                    }
                    Row {
                        if (entry.silentDelivery) TextButton(onClick = { view(unread = !entry.unread) }) {
                            Text(if (entry.unread) "标记已读" else "标记未读")
                        }
                        TextButton(onClick = { view(archive = entry.archivedAtMs == null) }) {
                            Text(if (entry.archivedAtMs == null) "归档" else "取消归档")
                        }
                    }
                }
            }
        }
    }
}
