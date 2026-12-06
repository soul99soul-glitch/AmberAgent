package app.amber.feature.ui.pages.setting

import android.content.Context
import android.text.format.Formatter
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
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
import app.amber.core.utils.readClipboardText
import app.amber.core.utils.writeClipboardText
import app.amber.feature.macgateway.CloudDeviceToolConnectionState
import app.amber.feature.macgateway.DeviceCapabilitiesSnapshot
import app.amber.feature.macgateway.DeviceToolConsentState
import app.amber.feature.macgateway.MacGatewayException
import app.amber.feature.macgateway.MacGatewayRepository
import app.amber.feature.macgateway.RelayContract
import app.amber.feature.macgateway.RelayItemCreateRequest
import app.amber.feature.macgateway.RelayItemDetail
import app.amber.feature.macgateway.RelayItemMeta
import app.amber.feature.macgateway.sortedByPresence
import app.amber.feature.tools.MediaExportTarget
import app.amber.feature.tools.MediaStoreExporter
import app.amber.feature.tools.SafeMediaSourceResolver
import app.amber.feature.ui.components.ui.Switch
import app.amber.feature.ui.components.ui.workspaceColors
import java.io.File
import java.io.FileOutputStream
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Cloud `DeviceToolMailbox` capability consent toggles & paired online device overview.
 * Strictly reuses Amber's existing `ExperimentSectionCard` and `Switch` components with plain language.
 */
@Composable
internal fun DeviceToolCapabilitySettingsSection(
    repository: MacGatewayRepository,
    state: MacGatewayRepository.State,
) {
    val connection = state.connection ?: return
    val consent by repository.deviceToolConsent.collectAsStateWithLifecycle()
    val loopState by repository.deviceToolLoopState.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    val workspace = workspaceColors()
    val pairedDevices = loopState.pairedDevices
    var busy by remember { mutableStateOf(false) }
    var consentError by remember { mutableStateOf(false) }

    LaunchedEffect(connection.gatewayId, state.generation, state.reachable) {
        if (state.reachable == false) return@LaunchedEffect
        try {
            repository.listPairedDeviceCapabilities(state.generation)
        } catch (_: MacGatewayException) {
            // The mailbox will refresh the list on reconnect.
        }
    }

    fun updateConsent(transform: (DeviceToolConsentState) -> DeviceToolConsentState) {
        if (busy) return
        busy = true
        consentError = false
        scope.launch {
            try {
                repository.updateDeviceToolConsent(transform)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                consentError = true
            } finally {
                busy = false
            }
        }
    }

    val statusText = when {
        !consent.enabled -> "已关闭"
        loopState.connectionState == CloudDeviceToolConnectionState.LIVE -> "在线待命"
        loopState.connectionState == CloudDeviceToolConnectionState.CONNECTING -> "连接中…"
        loopState.connectionState == CloudDeviceToolConnectionState.UNSUPPORTED -> "服务端暂未开启此能力"
        loopState.connectionState == CloudDeviceToolConnectionState.OFFLINE -> "等待网络恢复"
        loopState.connectionState == CloudDeviceToolConnectionState.REVOKED -> "连接已失效"
        else -> "准备中"
    }

    ExperimentSectionCard(title = "本机远程协同") {
        ExperimentStatusRow("协同状态", statusText)
        if (consentError) ExperimentNote("授权设置保存失败，请重试", error = true)
        CapabilityToggleRow(
            title = "允许其他设备调用本机",
            subtitle = "开启后，你在 Mac 或云端与 Amber 对话时，可以使用下方已授权的能力",
            checked = consent.enabled,
            enabled = !busy,
            onCheckedChange = { checked -> updateConsent { it.copy(enabled = checked) } },
        )
        if (consent.enabled) {
            ExperimentDivider(startPadding = 0.dp)
            CapabilityToggleRow(
                title = "设备状态",
                subtitle = "允许查看电量、网络和锁屏状态",
                checked = consent.deviceStatus,
                enabled = !busy,
                onCheckedChange = { checked -> updateConsent { it.copy(deviceStatus = checked) } },
            )
            CapabilityToggleRow(
                title = "剪贴板互通",
                subtitle = "允许读取或写入本机剪贴板文字",
                checked = consent.clipboard,
                enabled = !busy,
                onCheckedChange = { checked -> updateConsent { it.copy(clipboard = checked) } },
            )
            CapabilityToggleRow(
                title = "相册与截图",
                subtitle = "允许查找和读取本机最近的照片与截图",
                checked = consent.mediaBridge,
                enabled = !busy,
                onCheckedChange = { checked -> updateConsent { it.copy(mediaBridge = checked) } },
            )
            CapabilityToggleRow(
                title = "虚拟屏协助",
                subtitle = "允许远程查看虚拟屏画面并在允许的应用内协助操作",
                checked = consent.virtualScreen,
                enabled = !busy,
                onCheckedChange = { checked -> updateConsent { it.copy(virtualScreen = checked) } },
            )
        }
        if (pairedDevices.isNotEmpty()) {
            ExperimentDivider(startPadding = 0.dp)
            Text(
                text = "已配对设备",
                style = MaterialTheme.typography.labelMedium,
                color = workspace.faint,
            )
            pairedDevices.sortedByPresence().forEach { device ->
                PairedDeviceStatusRow(device)
            }
        }
    }
}

/**
 * Amber Drop (`/v2/relay/items`) quick send & inbox panel inside "Amber 多终端".
 */
@Composable
internal fun AmberDropRelaySettingsSection(
    repository: MacGatewayRepository,
    state: MacGatewayRepository.State,
) {
    val connection = state.connection ?: return
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val workspace = workspaceColors()
    var items by remember(connection.gatewayId, state.generation) { mutableStateOf<List<RelayItemMeta>>(emptyList()) }
    var unsupported by remember(connection.gatewayId, state.generation) { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var feedback by remember(connection.gatewayId, state.generation) { mutableStateOf<Pair<String, Boolean>?>(null) }

    suspend fun loadInbox() {
        try {
            val response = repository.listRelayItems(targetSelf = true, expectedGeneration = state.generation)
            unsupported = false
            items = response.items.sortedByDescending { it.createdAtMs }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: MacGatewayException.NotFound) {
            unsupported = true
            items = emptyList()
        } catch (server: MacGatewayException.Server) {
            if (server.statusCode == 404 || server.statusCode == 501) {
                unsupported = true
                items = emptyList()
            } else {
                feedback = (server.message ?: "刷新接力收件箱失败") to true
            }
        } catch (error: Exception) {
            feedback = error.describe(context) to true
        }
    }

    LaunchedEffect(connection.gatewayId, state.generation, state.reachable) {
        if (state.reachable == false) return@LaunchedEffect
        loadInbox()
    }

    if (unsupported) return

    ExperimentSectionCard(title = "跨端接力") {
        ExperimentNote("在手机、Mac 和其他已配对设备间快速互传剪贴板文字、图片与文件。")
        feedback?.let { (message, isError) ->
            ExperimentNote(text = message, error = isError)
        }
        ExperimentActionRow {
            ExperimentActionButton("发送当前剪贴板", enabled = !busy, primary = true) {
                busy = true
                feedback = null
                scope.launch {
                    try {
                        val text = context.readClipboardText()
                        if (text.isBlank()) {
                            feedback = "当前剪贴板为空，请先复制文字" to true
                        } else {
                            repository.createRelayItem(
                                RelayItemCreateRequest(
                                    kind = RelayContract.KIND_CLIPBOARD,
                                    mimeType = "text/plain",
                                    text = text,
                                ),
                                expectedGeneration = state.generation,
                            )
                            feedback = "已将剪贴板内容发到其他设备" to false
                            loadInbox()
                        }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: Exception) {
                        feedback = error.describe(context) to true
                    } finally {
                        busy = false
                    }
                }
            }
            ExperimentActionButton("刷新收件箱", enabled = !busy) {
                busy = true
                feedback = null
                scope.launch {
                    try {
                        loadInbox()
                    } finally {
                        busy = false
                    }
                }
            }
        }
        if (items.isEmpty()) {
            Text(
                text = "收件箱暂时为空，在其他设备发送内容后点刷新即可接收。",
                style = MaterialTheme.typography.bodySmall,
                color = workspace.muted,
            )
        } else {
            ExperimentDivider(startPadding = 0.dp)
            items.take(8).forEach { item ->
                RelayInboxItemCard(
                    item = item,
                    context = context,
                    busy = busy,
                    onReceive = {
                        busy = true
                        feedback = null
                        scope.launch {
                            try {
                                val detail = repository.getRelayItem(item.id, expectedGeneration = state.generation)
                                feedback = applyReceivedRelayItem(context, detail) to false
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (error: Exception) {
                                feedback = (error.message ?: "接收失败") to true
                            } finally {
                                busy = false
                            }
                        }
                    },
                    onDelete = {
                        busy = true
                        feedback = null
                        scope.launch {
                            try {
                                if (repository.deleteRelayItem(item.id, expectedGeneration = state.generation).deleted) {
                                    items = items.filterNot { it.id == item.id }
                                } else {
                                    feedback = "接力内容移除失败" to true
                                }
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (error: Exception) {
                                feedback = error.describe(context) to true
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
private fun CapabilityToggleRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    enabled: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    val workspace = workspaceColors()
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
                text = title,
                style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium),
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
            enabled = enabled,
            onCheckedChange = onCheckedChange,
        )
    }
}

@Composable
private fun PairedDeviceStatusRow(device: DeviceCapabilitiesSnapshot) {
    val platformLabel = when (device.platform.lowercase()) {
        "macos" -> "Mac"
        "ios" -> "iPhone"
        "android" -> "Android"
        "harmony" -> "鸿蒙"
        else -> device.platform
    }
    val statusLabel = device.presenceState.label
    ExperimentStatusRow(
        label = device.deviceName.ifBlank { platformLabel },
        value = "$platformLabel · $statusLabel",
    )
}

@Composable
private fun RelayInboxItemCard(
    item: RelayItemMeta,
    context: Context,
    busy: Boolean,
    onReceive: () -> Unit,
    onDelete: () -> Unit,
) {
    val workspace = workspaceColors()
    val kindLabel = when (item.kind) {
        RelayContract.KIND_CLIPBOARD -> "剪贴板"
        RelayContract.KIND_IMAGE -> "图片"
        else -> "文件"
    }
    val title = item.filename?.takeIf { it.isNotBlank() }
        ?: item.textPreview?.takeIf { it.isNotBlank() }
        ?: kindLabel
    val source = listOfNotNull(
        item.sourceDeviceName.takeIf { it.isNotBlank() },
        kindLabel,
        item.byteSize.takeIf { it > 0L }?.let { Formatter.formatShortFileSize(context, it) },
    ).joinToString(" · ")
    val actionLabel = when (item.kind) {
        RelayContract.KIND_CLIPBOARD -> "复制"
        RelayContract.KIND_IMAGE -> "存到相册"
        else -> if (item.mimeType.startsWith("video/", true)) "存到相册" else "存到下载"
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
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text(
                text = title,
                style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium),
                color = workspace.ink,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            if (source.isNotBlank()) {
                Text(
                    text = source,
                    style = MaterialTheme.typography.labelSmall,
                    color = workspace.muted,
                )
            }
            ExperimentActionRow {
                ExperimentActionButton(actionLabel, enabled = !busy, primary = true, onClick = onReceive)
                ExperimentActionButton("移除", enabled = !busy, onClick = onDelete)
            }
        }
    }
}

private suspend fun applyReceivedRelayItem(
    context: Context,
    detail: RelayItemDetail,
): String {
    if (detail.kind == RelayContract.KIND_CLIPBOARD && detail.dataBase64.isNullOrBlank()) {
        val text = detail.text.orEmpty()
        require(text.isNotEmpty()) { "接力文本为空" }
        withContext(Dispatchers.Main.immediate) {
            check(context.writeClipboardText(text)) { "写入剪贴板失败" }
        }
        return "已复制到本机剪贴板"
    }
    val base64 = detail.dataBase64?.takeIf { it.isNotBlank() } ?: error("接力项不含可保存的文件内容")
    val safeName = SafeMediaSourceResolver.ensureExtension(
        SafeMediaSourceResolver.sanitizeDisplayName(
            detail.filename?.takeIf { it.isNotBlank() } ?: "amber-drop-${detail.id.take(8)}",
        ),
        detail.mimeType,
    )
    return withContext(Dispatchers.IO) {
        val bytes = RelayContract.decodeBase64Capped(base64)
        val uploadDir = File(context.filesDir, "upload").apply { mkdirs() }
        val tempFile = File(uploadDir, "${UUID.randomUUID()}_$safeName")
        try {
            FileOutputStream(tempFile).use { it.write(bytes) }
            val resolver = SafeMediaSourceResolver(context, workspaceManager = null)
            val exporter = MediaStoreExporter(context)
            val source = resolver.resolve(tempFile.absolutePath)
            val target = if (source.isImage || source.isVideo) MediaExportTarget.GALLERY else MediaExportTarget.DOWNLOADS
            val exported = exporter.export(source, target, safeName, "Amber")
            if (target == MediaExportTarget.GALLERY) {
                "已保存到相册（${exported.displayName}）"
            } else {
                "已保存到下载目录（${exported.displayName}）"
            }
        } finally {
            tempFile.delete()
        }
    }
}
