package app.amber.feature.ui.pages.personalagent

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.amber.agent.Screen
import app.amber.core.utils.base64Encode
import app.amber.feature.macgateway.*
import app.amber.feature.ui.context.LocalNavController
import app.amber.feature.ui.pages.setting.MultiDeviceCardSurface
import app.amber.feature.ui.theme.LocalAmberTokens
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

private fun CenterEntry.statusText() = when {
    aliasConflict -> "来源待核对"
    missingAttachment -> "等待补齐附件"
    summaryFailed -> "汇总失败，可重试"
    state == "orphaned" -> "仅供查阅"
    phase == "failed" -> "执行失败"
    phase == "waiting_approval" -> "等待审批"
    phase == "cancelled" -> "已取消"
    state in setOf("claimed", "prepared", "ready") -> "正在交付"
    phase == "completed" -> "已完成"
    phase == "queued" -> "等待接手"
    else -> "执行中"
}

@Composable
internal fun CollaborationCenter(root: MacGatewayRepository, modifier: Modifier, close: () -> Unit) {
    val mac = root.slot(GatewayEndpointRole.MAC)
    val cloudState by root.state.collectAsStateWithLifecycle()
    val macState by mac.state.collectAsStateWithLifecycle()
    val connections = listOfNotNull(cloudState.connection, macState.connection)
    val nav = LocalNavController.current
    val tokens = LocalAmberTokens.current
    val ledger = root.collab?.ledger ?: return
    val scope = rememberCoroutineScope()
    var entries by remember(connections) { mutableStateOf(emptyList<CenterEntry>()) }
    var folder by remember { mutableStateOf("inbox") }
    var selected by remember(connections) { mutableStateOf<Pair<String, String>?>(null) }
    var notice by remember(selected) { mutableStateOf<String?>(null) }
    var refresh by remember { mutableIntStateOf(0) }
    fun back() {
        if (selected != null) selected = null else close()
    }
    BackHandler { back() }
    LaunchedEffect(connections) {
        ledger.db.invalidationTracker.createFlow("collab_event_receipt", "collab_task_alias",
            "collab_delivery_projection", "collab_participant_view_state").collect {
            entries = connections.flatMap { ledger.center(it.collabRealm, it.deviceId) }.sortedByDescending { it.updatedAtMs }
        }
    }
    LaunchedEffect(cloudState.connection, refresh) {
        val device = cloudState.connection?.deviceId ?: return@LaunchedEffect
        try {
            val client = root.deliveryClient(root.connectionGeneration.value)
            if (client.negotiateDelivery()) ledger.sync(client, device)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (e !is MacGatewayException.NotFound) notice = "暂时只能查看本机记录"
        }
    }
    Column(modifier.padding(horizontal = 14.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = ::back) { Text(if (selected == null) "任务" else "返回") }
            Text(if (selected == null) "协作中心" else "任务详情", Modifier.weight(1f),
                style = MaterialTheme.typography.titleMedium, color = tokens.ink)
            TextButton(onClick = { notice = null; refresh++ }) { Text("刷新") }
        }
        notice?.let { Text(it, color = tokens.ink3, style = MaterialTheme.typography.bodySmall) }
        val entry = entries.firstOrNull { (it.realm to it.taskId) == selected }
        if (entry == null) {
            Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                centerLabels.forEach { (key, label) ->
                    FilterChip(folder == key, { folder = key }, { Text(label) })
                }
            }
            val visible = entries.filter { row ->
                connections.any { it.collabRealm == row.realm && folder in row.folders(it.deviceId) }
            }
            LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (visible.isEmpty()) item { Text("这里还没有协作记录", Modifier.padding(16.dp), color = tokens.ink3) }
                items(visible, key = { "${it.realm.length}:${it.realm}:${it.taskId}" }) { row ->
                    MultiDeviceCardSurface(Modifier.clickable { selected = row.realm to row.taskId }) {
                        Text((if (row.unread) "●  " else "") +
                            (row.branches.firstOrNull()?.prompt ?: "${row.owner} → ${row.executor}"),
                            maxLines = 2, overflow = TextOverflow.Ellipsis, color = tokens.ink)
                        Text("${row.statusText()} · ${deliveryLabels[row.deliveryMode]}",
                            color = tokens.ink3, style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
            return@Column
        }
        val connection = connections.single { it.collabRealm == entry.realm }
        val device = connection.deviceId
        val remote = entry.realm == "cloud" && entry.deliveryId?.startsWith("local:") == false
        var detail by remember(selected) { mutableStateOf<CenterEntry?>(null) }
        LaunchedEffect(selected, refresh, entry.deliveryId, entry.state) {
            if (!remote) return@LaunchedEffect
            try {
                val item = root.deliveryClient(root.connectionGeneration.value).centerDetail(entry.taskId)
                if (item.valid(device) && item.taskId == entry.taskId && item.deliveryId == entry.deliveryId &&
                    item.resultVersion == entry.resultVersion && item.owner == entry.owner && item.executor == entry.executor) {
                    detail = item.copy(branches = item.branches.map { branch ->
                        val saved = entry.branches.singleOrNull { it.callId == branch.callId && it.workItemId == branch.workItemId }
                            ?: entry.branches.singleOrNull()?.takeIf { item.branches.size == 1 }
                        branch.copy(result = branch.result ?: saved?.result,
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
        fun view(unread: Boolean? = null, archive: Boolean? = null) = action {
            if (remote) {
                val item = root.deliveryClient(root.connectionGeneration.value).centerView(entry.taskId, unread, archive)
                check(item.deliveryId == entry.deliveryId && item.taskId == entry.taskId)
                ledger.saveCenterEntry(device, item)
            } else ledger.changeView(device, entry, unread, archive)
        }
        fun open(quote: String? = null) = action {
            val node = ledger.anchor(entry, device)
            if (node == null) notice = "原对话或对应消息已不可用"
            else nav.navigate(Screen.Chat(entry.origin.conversationId, nodeId = node, text = quote?.base64Encode()))
        }
        LazyColumn(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            item {
                Text("${entry.owner} → ${entry.executor}", color = tokens.ink)
                Text("${entry.statusText()} · 第 ${entry.resultVersion} 版 · ${deliveryLabels[entry.deliveryMode]}", color = tokens.ink3)
                Row(Modifier.horizontalScroll(rememberScrollState())) {
                    TextButton(onClick = { view(unread = !entry.unread) }) { Text(if (entry.unread) "标记已读" else "标记未读") }
                    TextButton(onClick = { view(archive = entry.archivedAtMs == null) }) {
                        Text(if (entry.archivedAtMs == null) "归档" else "取消归档")
                    }
                    if (device == entry.owner) TextButton(onClick = { open() }) { Text("跳回原对话") }
                    if (device == entry.owner && entry.summaryFailed) TextButton(onClick = {
                        action { root.retrySummary(entry); refresh++ }
                    }) { Text("重试汇总") }
                }
            }
            val full = detail?.takeIf { it.branches.isNotEmpty() } ?: entry
            items(full.branches) { branch ->
                MultiDeviceCardSurface {
                    listOfNotNull(branch.workItemId, branch.callId).forEach { Text(it, color = tokens.ink3) }
                    (branch.prompt ?: entry.branches.firstOrNull()?.prompt)?.let { Text("请求 · $it") }
                    branch.timeline.forEach { step ->
                        step.prose()?.let { Text(it, color = tokens.ink3, style = MaterialTheme.typography.bodySmall) }
                    }
                    (branch.approvalStatus ?: entry.approvalStatus)?.let { Text("审批 · $it") }
                    branch.text?.takeIf { it.isNotBlank() }?.let {
                        Text("原始结果", style = MaterialTheme.typography.labelLarge, color = tokens.ink3)
                        SelectionContainer { Text(it) }
                        if (entry.owner == device) TextButton(onClick = {
                            full.quote(branch)?.let { quote -> open(quote) }
                        }) { Text("引用结果继续讨论") }
                    }
                    branch.attachmentRefs.forEach { Text("附件 · $it", color = tokens.ink3) }
                }
            }
        }
    }
}
