package app.amber.feature.ui.pages.setting

import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.horizontalScroll
import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.BitmapFactory
import android.os.Build
import android.provider.Settings
import android.text.format.DateUtils
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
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
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import app.amber.agent.BuildConfig
import app.amber.agent.Screen
import app.amber.core.automation.AmberAccessibilityService
import app.amber.core.automation.display.EmbeddedAdbDisplayBridge
import app.amber.core.automation.display.ShizukuDisplayBridge
import app.amber.core.automation.display.VirtualDisplayCompatibility
import app.amber.core.automation.display.VirtualDisplayProbeStore
import app.amber.core.automation.display.VirtualDisplayRunRegistry
import app.amber.core.automation.display.isPhoneUseVirtualDisplayEnabled
import app.amber.feature.macgateway.AndroidDeviceNameResolver
import app.amber.feature.macgateway.CloudDeviceToolConnectionState
import app.amber.feature.macgateway.CrossDeviceActivityItem
import app.amber.feature.macgateway.CrossDeviceActivityKind
import app.amber.feature.macgateway.CrossDeviceFeatureAvailability
import app.amber.feature.macgateway.CrossDeviceWave2Contract
import app.amber.feature.macgateway.DeviceCapabilitiesSnapshot
import app.amber.feature.macgateway.DevicePresenceState
import app.amber.feature.macgateway.DeviceScreenPeekRequest
import app.amber.feature.macgateway.DeviceToolConsentState
import app.amber.feature.macgateway.DeviceToolContract
import app.amber.feature.macgateway.LanAccelClient
import app.amber.feature.macgateway.LanAccelScope
import app.amber.feature.macgateway.LanTicketRequest
import app.amber.feature.macgateway.MacGatewayException
import app.amber.feature.macgateway.MacGatewayRepository
import app.amber.feature.macgateway.PeerDirectFileRouteResult
import app.amber.feature.macgateway.PeerDirectRouter
import app.amber.feature.macgateway.PeerDirectWire
import app.amber.feature.macgateway.RelayContract
import app.amber.feature.macgateway.RelayItemCreateRequest
import app.amber.feature.macgateway.isOtherDevice
import app.amber.feature.macgateway.sortedByPresence
import app.amber.feature.ui.components.ai.VirtualDisplayOperationPreviewThumbnail
import app.amber.feature.ui.components.ai.formatDockedVirtualDisplayAppLabel
import app.amber.feature.ui.components.ui.Switch
import app.amber.feature.ui.components.ui.workspaceColors
import app.amber.feature.ui.context.LocalNavController
import app.amber.feature.ui.theme.LocalAmberTokens
import com.composables.icons.lucide.ArrowRightLeft
import com.composables.icons.lucide.ChevronDown
import com.composables.icons.lucide.ChevronRight
import com.composables.icons.lucide.ChevronUp
import com.composables.icons.lucide.CircleAlert
import com.composables.icons.lucide.Cloud
import com.composables.icons.lucide.FileText
import com.composables.icons.lucide.Laptop
import com.composables.icons.lucide.Lucide
import com.composables.icons.lucide.ShieldCheck
import com.composables.icons.lucide.Smartphone
import java.util.Base64
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.koin.compose.koinInject

private val MultiDeviceCardShape = RoundedCornerShape(14.dp)
private val VirtualScreenPreviewShape = RoundedCornerShape(10.dp)
private val VirtualScreenDarkBg = Color(0xFF141416)

internal enum class ConnectionDotTone {
    ONLINE,
    WARNING,
    NEUTRAL,
}

@Composable
internal fun MultiDeviceCardSurface(
    modifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit,
) {
    val workspace = workspaceColors()
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = MultiDeviceCardShape,
        color = workspace.paper,
        contentColor = workspace.ink,
        border = BorderStroke(0.75.dp, workspace.hairline.copy(alpha = 0.72f)),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
            content = content,
        )
    }
}

@Composable
internal fun MultiDeviceSectionCard(
    title: String,
    modifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit,
) {
    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        SettingSectionTitle(title, modifier = Modifier.padding(top = 4.dp))
        MultiDeviceCardSurface(content = content)
    }
}

@Composable
internal fun MultiDevicePillButton(
    text: String,
    enabled: Boolean = true,
    primary: Boolean = false,
    danger: Boolean = false,
    onClick: () -> Unit,
) {
    val tokens = LocalAmberTokens.current
    val workspace = workspaceColors()
    val primaryInk = if (tokens.accent.luminance() < 0.45f) Color.White else tokens.accentInk
    val bgColor = when {
        danger -> workspace.redContainer
        primary -> tokens.accent
        else -> workspace.row
    }
    val fgColor = when {
        danger -> workspace.red
        primary -> primaryInk
        else -> workspace.ink
    }
    val border = when {
        danger -> BorderStroke(0.5.dp, workspace.red.copy(alpha = 0.28f))
        primary -> null
        else -> BorderStroke(0.5.dp, workspace.hairline.copy(alpha = 0.72f))
    }
    Surface(
        shape = RoundedCornerShape(999.dp),
        color = bgColor,
        border = border,
        modifier = Modifier
            .alpha(if (enabled) 1f else 0.45f)
            .heightIn(min = 34.dp)
            .clip(RoundedCornerShape(999.dp))
            .clickable(enabled = enabled, onClick = onClick),
    ) {
        Box(
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 7.dp),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = text,
                color = fgColor,
                fontSize = 12.5.sp,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
internal fun MultiDeviceInlineBanner(
    text: String,
    icon: ImageVector = Lucide.CircleAlert,
    error: Boolean = false,
    actionLabel: String? = null,
    actionPrimary: Boolean = !error,
    busy: Boolean = false,
    onAction: (() -> Unit)? = null,
) {
    val tokens = LocalAmberTokens.current
    val workspace = workspaceColors()
    val bgColor = if (error) workspace.redContainer else workspace.paper
    val borderColor = if (error) workspace.red.copy(alpha = 0.30f) else workspace.hairline.copy(alpha = 0.72f)
    val iconTint = if (error) workspace.red else tokens.accent
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = MultiDeviceCardShape,
        color = bgColor,
        border = BorderStroke(0.75.dp, borderColor),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 11.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = iconTint,
                modifier = Modifier.size(18.dp),
            )
            Text(
                text = text,
                style = MaterialTheme.typography.bodySmall.copy(lineHeight = 18.sp),
                color = workspace.ink,
                modifier = Modifier.weight(1f),
            )
            if (!actionLabel.isNullOrBlank() && onAction != null) {
                MultiDevicePillButton(
                    text = actionLabel,
                    enabled = !busy,
                    primary = actionPrimary,
                    onClick = onAction,
                )
            }
        }
    }
}

@Composable
internal fun CollapsibleSettingsCard(
    title: String,
    badge: String? = null,
    defaultExpanded: Boolean = false,
    recessedBody: Boolean = false,
    content: @Composable () -> Unit,
) {
    val workspace = workspaceColors()
    val tokens = LocalAmberTokens.current
    var expanded by rememberSaveable(title) { mutableStateOf(defaultExpanded) }
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = MultiDeviceCardShape,
        color = workspace.paper,
        border = BorderStroke(0.75.dp, workspace.hairline.copy(alpha = 0.72f)),
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { expanded = !expanded }
                    .padding(horizontal = 14.dp, vertical = 13.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.bodyLarge.copy(
                        fontSize = 14.5.sp,
                        fontWeight = FontWeight.SemiBold,
                    ),
                    color = workspace.ink,
                    modifier = Modifier.weight(1f),
                )
                if (!badge.isNullOrBlank()) {
                    Surface(
                        shape = RoundedCornerShape(999.dp),
                        color = workspace.row,
                    ) {
                        Text(
                            text = badge,
                            style = MaterialTheme.typography.labelSmall,
                            color = workspace.muted,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
                        )
                    }
                }
                Icon(
                    imageVector = if (expanded) Lucide.ChevronUp else Lucide.ChevronDown,
                    contentDescription = if (expanded) "收起" else "展开",
                    tint = workspace.muted,
                    modifier = Modifier.size(16.dp),
                )
            }
            AnimatedVisibility(visible = expanded) {
                if (recessedBody) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(start = 10.dp, end = 10.dp, bottom = 12.dp)
                            .clip(RoundedCornerShape(11.dp))
                            .background(tokens.bg)
                            .border(0.5.dp, workspace.hairline.copy(alpha = 0.55f), RoundedCornerShape(11.dp))
                            .padding(horizontal = 10.dp, vertical = 10.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        content()
                    }
                } else {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(start = 14.dp, end = 14.dp, bottom = 12.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        ExperimentDivider(startPadding = 0.dp)
                        content()
                    }
                }
            }
        }
    }
}

@Composable
internal fun SingleRowConnectionStatusCard(
    title: String,
    statusText: String,
    connected: Boolean,
    actionLabel: String,
    actionDanger: Boolean = false,
    busy: Boolean = false,
    icon: ImageVector = Lucide.Cloud,
    statusTone: ConnectionDotTone = if (connected) ConnectionDotTone.ONLINE else ConnectionDotTone.NEUTRAL,
    onAction: () -> Unit,
) {
    val workspace = workspaceColors()
    val tokens = LocalAmberTokens.current
    val dotColor = when (statusTone) {
        ConnectionDotTone.ONLINE -> workspace.green
        ConnectionDotTone.WARNING -> workspace.amber
        ConnectionDotTone.NEUTRAL -> workspace.faint
    }
    val plateBg = when (statusTone) {
        ConnectionDotTone.ONLINE -> tokens.accent.copy(alpha = if (tokens.isDark) 0.18f else 0.11f)
        ConnectionDotTone.WARNING -> workspace.amberContainer
        ConnectionDotTone.NEUTRAL -> workspace.row
    }
    val plateTint = when (statusTone) {
        ConnectionDotTone.ONLINE -> tokens.accent
        ConnectionDotTone.WARNING -> workspace.amber
        ConnectionDotTone.NEUTRAL -> workspace.muted
    }
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = MultiDeviceCardShape,
        color = workspace.paper,
        border = BorderStroke(0.75.dp, workspace.hairline.copy(alpha = 0.72f)),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Surface(
                modifier = Modifier.size(36.dp),
                shape = RoundedCornerShape(10.dp),
                color = plateBg,
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(
                        imageVector = icon,
                        contentDescription = null,
                        tint = plateTint,
                        modifier = Modifier.size(18.dp),
                    )
                }
            }
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(3.dp),
            ) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.bodyLarge.copy(
                        fontSize = 15.sp,
                        fontWeight = FontWeight.SemiBold,
                    ),
                    color = workspace.ink,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Box(
                        modifier = Modifier
                            .size(7.dp)
                            .clip(CircleShape)
                            .background(dotColor),
                    )
                    Text(
                        text = statusText,
                        style = MaterialTheme.typography.bodySmall,
                        color = workspace.muted,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            MultiDevicePillButton(
                text = actionLabel,
                enabled = !busy,
                primary = !actionDanger,
                danger = actionDanger,
                onClick = onAction,
            )
        }
    }
}

internal fun deviceRemovalError(error: Exception): String? = when {
    error is MacGatewayException.NotFound ||
        error is MacGatewayException.Server && error.statusCode == 405 -> "当前云端暂不支持移除设备"
    error is MacGatewayException.Server && error.statusCode == 400 && error.message == "cannot_remove_self" ->
        "请用「断开连接」解绑本机"
    error is MacGatewayException.MutationUnconfirmed -> "未确认移除结果，请刷新设备列表"
    else -> null
}

@OptIn(ExperimentalLayoutApi::class, ExperimentalFoundationApi::class)
@Composable
internal fun OnlineDevicesListCard(
    repository: MacGatewayRepository,
    state: MacGatewayRepository.State,
    features: CrossDeviceFeatureAvailability,
    macOnly: Boolean,
    onNotice: (text: String, isError: Boolean, retry: (() -> Unit)?) -> Unit,
) {
    val connection = state.connection
    val context = LocalContext.current
    val haptics = LocalHapticFeedback.current
    val scope = rememberCoroutineScope()
    val workspace = workspaceColors()
    val tokens = LocalAmberTokens.current
    val loopState by repository.deviceToolLoopState.collectAsStateWithLifecycle()
    val peerDirectIds by repository.peerDirectConnectedPeerIds.collectAsStateWithLifecycle()
    var devices by remember(connection?.gatewayId, state.generation) {
        mutableStateOf(repository.projectPairedDevices(loopState.pairedDevices))
    }
    var localNetworkPermissionRequested by rememberSaveable { mutableStateOf(false) }
    val localNetworkPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { _ ->
        repository.onLocalNetworkPermissionChanged()
    }
    LaunchedEffect(connection?.gatewayId) {
        if (connection != null &&
            Build.VERSION.SDK_INT >= 37 &&
            !PeerDirectRouter.hasLocalNetworkPermission(context) &&
            !localNetworkPermissionRequested
        ) {
            localNetworkPermissionRequested = true
            localNetworkPermissionLauncher.launch("android.permission.ACCESS_LOCAL_NETWORK")
        }
    }
    var expandedDeviceId by remember(connection?.gatewayId) { mutableStateOf<String?>(null) }
    var busyDeviceId by remember { mutableStateOf<String?>(null) }
    var fileTargetDevice by remember { mutableStateOf<DeviceCapabilitiesSnapshot?>(null) }
    var screenPreviewDialog by remember { mutableStateOf<Pair<String, ImageBitmap>?>(null) }
    var renameTarget by remember(connection?.gatewayId) { mutableStateOf<DeviceCapabilitiesSnapshot?>(null) }
    var renameDraft by remember { mutableStateOf("") }
    var renameSubmitting by remember { mutableStateOf(false) }
    var removalTarget by remember(connection?.gatewayId, state.generation) {
        mutableStateOf<DeviceCapabilitiesSnapshot?>(null)
    }
    var removing by remember(state.generation) { mutableStateOf(false) }

    fun submitRemoval(target: DeviceCapabilitiesSnapshot) {
        if (removing || connection?.isOtherDevice(target.deviceId) != true) return
        removing = true
        scope.launch {
            try {
                val refreshed = repository.removeDevice(target.deviceId, state.generation)
                if (repository.connectionGeneration.value != state.generation) return@launch
                devices = refreshed
                expandedDeviceId = null
                onNotice("已移除设备", false, null)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                onNotice(deviceRemovalError(error) ?: error.describe(context), true, null)
            } finally {
                removing = false
                removalTarget = null
            }
        }
    }

    fun openRenameDialog(target: DeviceCapabilitiesSnapshot) {
        val currentName = target.deviceName.ifBlank {
            CrossDeviceWave2Contract.formatPlatformLabel(target.platform)
        }
        renameTarget = target
        renameDraft = (AndroidDeviceNameResolver.normalize(currentName) ?: currentName.trim())
            .take(AndroidDeviceNameResolver.MAX_LENGTH)
    }

    fun submitRename(target: DeviceCapabilitiesSnapshot, rawName: String) {
        val normalized = AndroidDeviceNameResolver.normalize(rawName) ?: return
        renameSubmitting = true
        busyDeviceId = target.deviceId
        scope.launch {
            try {
                devices = repository.renameDevice(
                    deviceId = target.deviceId,
                    name = normalized,
                    expectedGeneration = state.generation,
                )
                renameTarget = null
                onNotice("已将设备重命名为「$normalized」", false, null)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: MacGatewayException.NotFound) {
                renameTarget = null
                onNotice("当前服务端暂不支持重命名设备，或该设备已移除", true, null)
            } catch (_: IllegalArgumentException) {
                onNotice("设备名称不能为空", true, null)
            } catch (error: Exception) {
                renameTarget = null
                onNotice(error.describe(context), true) { submitRename(target, normalized) }
            } finally {
                renameSubmitting = false
                busyDeviceId = null
            }
        }
    }

    LaunchedEffect(loopState.pairedDevices, peerDirectIds) {
        devices = repository.projectPairedDevices(loopState.pairedDevices)
    }
    LaunchedEffect(connection?.gatewayId, state.generation, state.reachable) {
        if (connection == null || state.reachable == false) return@LaunchedEffect
        runCatching {
            devices = repository.listPairedDeviceCapabilities(state.generation)
        }
    }

    val conversationRepository = koinInject<app.amber.core.repository.ConversationRepository>()
    val conversationStore = koinInject<app.amber.core.service.ConversationStore>()
    val crossDeviceTools = koinInject<app.amber.feature.tools.CrossDeviceTools>()
    var handoffTarget by remember { mutableStateOf<DeviceCapabilitiesSnapshot?>(null) }
    var handoffChoices by remember { mutableStateOf<List<app.amber.core.model.Conversation>>(emptyList()) }

    fun sendHandoff(target: DeviceCapabilitiesSnapshot, conversationId: kotlin.uuid.Uuid) {
        busyDeviceId = target.deviceId
        scope.launch {
            try {
                val conversation = requireNotNull(conversationRepository.getConversationTailById(conversationId, 30)?.conversation)
                crossDeviceTools.sendHandoff(
                    conversation = conversation,
                    deviceId = target.deviceId,
                    targetDeviceName = target.deviceName,
                    authorization = app.amber.feature.tools.CrossDeviceOutboundAuthorization.forUserHandoff(
                        conversationId = conversation.id.toString(),
                        targetDeviceId = target.deviceId,
                    ),
                )
                onNotice("已发起对话接力", false, null)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: MacGatewayException.NotFound) {
                // The repository hides the action when the endpoint is unavailable.
            } catch (error: Exception) {
                onNotice(error.describe(context), true) { sendHandoff(target, conversationId) }
            } finally {
                busyDeviceId = null
            }
        }
    }

    fun sendFile(target: DeviceCapabilitiesSnapshot, uri: android.net.Uri) {
        busyDeviceId = target.deviceId
        scope.launch {
            try {
                val media = app.amber.feature.tools.SafeMediaSourceResolver(context, null).resolve(uri.toString())
                val fileName = media.displayName
                val mimeType = media.mimeType
                val fileSize = media.sizeBytes ?: 0L
                val targetLabel = target.deviceName.ifBlank { "目标设备" }

                // Contract §1, §4.4, §5.1: Try Peer Direct streaming transfer BEFORE Cloud or 8 MiB limits.
                if (fileSize in 1L..PeerDirectWire.MAX_TRANSFER_SIZE_BYTES) {
                    val directOutcome = repository.routeFileTransfer(
                        targetDeviceId = target.deviceId,
                        filename = fileName,
                        mimeType = mimeType,
                        sizeBytes = fileSize,
                        streamProvider = media::openInputStream,
                    )
                    when (directOutcome) {
                        is PeerDirectFileRouteResult.DeliveredDirect -> {
                            onNotice("已通过直连将「$fileName」发往 $targetLabel", false, null)
                            return@launch
                        }
                        is PeerDirectFileRouteResult.CommitUnconfirmed -> {
                            onNotice("暂时无法确认对方是否已收到文件，请连接同一网络后核对", true, null)
                            return@launch
                        }
                        is PeerDirectFileRouteResult.FailedTerminal -> {
                            onNotice(directOutcome.message, true) { sendFile(target, uri) }
                            return@launch
                        }
                        is PeerDirectFileRouteResult.FallbackToCloudAllowed -> Unit
                    }
                }

                // Phase 2 §3.3: stream > 8 MiB files directly over LAN when advertised (1.5s connect timeout).
                if (fileSize > RelayContract.MAX_DECODED_BYTES) {
                    if (target.lanAccel?.isUsable() == true) {
                        val lanFile = withContext(Dispatchers.IO) {
                            media.localFile?.takeIf { it.isFile } ?: java.io.File.createTempFile("lan-send-", ".bin", context.cacheDir).also { tmp ->
                                java.io.FileOutputStream(tmp).use { out ->
                                    media.copyTo(out, LanAccelScope.MAX_LAN_FILE_BYTES)
                                }
                            }
                        }
                        val uploaded = try {
                            val ticket = repository.requestLanTicket(
                                targetDeviceId = target.deviceId,
                                request = LanTicketRequest(
                                    scope = LanAccelScope.FILE_UPLOAD,
                                    sizeBytes = lanFile.length(),
                                    mimeType = mimeType,
                                    filename = fileName,
                                ),
                                expectedGeneration = state.generation,
                            )
                            ticket != null && LanAccelClient().uploadFile(ticket, lanFile, mimeType)
                        } finally {
                            if (lanFile != media.localFile) runCatching { lanFile.delete() }
                        }
                        if (uploaded) {
                            onNotice("已通过局域网将「$fileName」发往 $targetLabel", false, null)
                            return@launch
                        }
                    }
                    onNotice("请连接同一网络后重试", true) { sendFile(target, uri) }
                    return@launch
                }

                val bytes = media.readBytesCapped(RelayContract.MAX_DECODED_BYTES)
                val kind = if (mimeType.startsWith("image/", true)) RelayContract.KIND_IMAGE else RelayContract.KIND_FILE
                repository.createRelayItem(
                    RelayItemCreateRequest(
                        kind = kind,
                        targetDeviceId = target.deviceId,
                        mimeType = mimeType,
                        filename = fileName,
                        dataBase64 = Base64.getEncoder().encodeToString(bytes),
                    ),
                    expectedGeneration = state.generation,
                )
                onNotice("已将「$fileName」发往 $targetLabel", false, null)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: MacGatewayException.NotFound) {
                // The repository hides the action when the endpoint is unavailable.
            } catch (error: Exception) {
                onNotice(error.describe(context), true) { sendFile(target, uri) }
            } finally {
                busyDeviceId = null
            }
        }
    }

    val filePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        val target = fileTargetDevice
        fileTargetDevice = null
        if (uri != null && target != null) sendFile(target, uri)
    }

    MultiDeviceSectionCard(title = "我的设备") {
        if (connection == null) {
            Text(
                text = "连接后可查看已配对设备并远程看屏、发文件或接力对话。",
                style = MaterialTheme.typography.bodySmall,
                color = workspace.muted,
            )
            return@MultiDeviceSectionCard
        }
        val visibleDevices = devices.filter { device ->
            connection.isOtherDevice(device.deviceId) &&
                (!macOnly || device.platform.lowercase() in setOf("mac", "macos"))
        }.sortedByPresence()
        if (visibleDevices.isEmpty()) {
            Text(
                text = "暂无其他已配对设备。",
                style = MaterialTheme.typography.bodySmall,
                color = workspace.muted,
            )
        } else {
            visibleDevices.forEachIndexed { idx, device ->
                if (idx > 0) ExperimentDivider(startPadding = 0.dp)
                val isExpanded = expandedDeviceId == device.deviceId
                val busy = busyDeviceId == device.deviceId
                val presence = device.presenceState
                val isDirect = device.peerDirectConnected
                val statusLabel = device.displayPresenceLabel
                val statusDotColor = when {
                    isDirect -> workspace.green
                    presence == DevicePresenceState.ONLINE -> workspace.green
                    presence == DevicePresenceState.STANDBY_PUSH_REACHABLE -> workspace.amber
                    else -> workspace.faint
                }
                val statusTextColor = when {
                    isDirect -> workspace.green
                    presence == DevicePresenceState.ONLINE -> workspace.green
                    presence == DevicePresenceState.STANDBY_PUSH_REACHABLE -> workspace.amber
                    else -> workspace.muted
                }
                val displayName = device.deviceName.ifBlank {
                    CrossDeviceWave2Contract.formatPlatformLabel(device.platform)
                }
                val platformIcon = when (device.platform.lowercase()) {
                    "macos", "mac" -> Lucide.Laptop
                    "cloud" -> Lucide.Cloud
                    else -> Lucide.Smartphone
                }
                val lastActiveText = remember(device.updatedAtMs) {
                    if (device.updatedAtMs > 0L) {
                        DateUtils.getRelativeTimeSpanString(
                            minOf(device.updatedAtMs, System.currentTimeMillis()),
                            System.currentTimeMillis(),
                            DateUtils.MINUTE_IN_MILLIS,
                        ).toString()
                    } else ""
                }
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .combinedClickable(
                                onClick = {
                                    expandedDeviceId = if (isExpanded) null else device.deviceId
                                },
                                onLongClick = {
                                    if (!busy) {
                                        haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                                        openRenameDialog(device)
                                    }
                                },
                            )
                            .padding(vertical = 2.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Surface(
                            modifier = Modifier.size(34.dp),
                            shape = RoundedCornerShape(9.dp),
                            color = when {
                                isDirect || presence == DevicePresenceState.ONLINE ->
                                    tokens.accent.copy(alpha = if (tokens.isDark) 0.18f else 0.10f)
                                presence == DevicePresenceState.STANDBY_PUSH_REACHABLE ->
                                    workspace.amber.copy(alpha = if (tokens.isDark) 0.18f else 0.12f)
                                else -> workspace.row
                            },
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                Icon(
                                    imageVector = platformIcon,
                                    contentDescription = null,
                                    tint = when {
                                        isDirect || presence == DevicePresenceState.ONLINE -> tokens.accent
                                        presence == DevicePresenceState.STANDBY_PUSH_REACHABLE -> workspace.amber
                                        else -> workspace.muted
                                    },
                                    modifier = Modifier.size(17.dp),
                                )
                            }
                        }
                        Column(
                            modifier = Modifier.weight(1f),
                            verticalArrangement = Arrangement.spacedBy(2.dp),
                        ) {
                            Text(
                                text = displayName,
                                style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium),
                                color = workspace.ink,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(5.dp),
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(6.dp)
                                        .clip(CircleShape)
                                        .background(statusDotColor),
                                )
                                Text(
                                    text = statusLabel,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = statusTextColor,
                                    maxLines = 1,
                                    softWrap = false,
                                )
                                if (lastActiveText.isNotBlank()) {
                                    Text(
                                        text = "· $lastActiveText",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = workspace.muted,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            }
                        }
                        Icon(
                            imageVector = if (isExpanded) Lucide.ChevronUp else Lucide.ChevronDown,
                            contentDescription = null,
                            tint = workspace.faint,
                            modifier = Modifier.size(16.dp),
                        )
                    }
                    AnimatedVisibility(visible = isExpanded) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(top = 2.dp, bottom = 2.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                Text(
                                    text = "状态：",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = workspace.muted,
                                )
                                Box(
                                    modifier = Modifier
                                        .size(6.dp)
                                        .clip(CircleShape)
                                        .background(statusDotColor),
                                )
                                Text(
                                    text = statusLabel,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = statusTextColor,
                                )
                            }
                            val capLabels = humanDeviceCapabilityLabels(device.tools)
                            if (capLabels.isNotEmpty()) {
                                Text(
                                    text = "支持能力：${capLabels.joinToString("、")}",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = workspace.muted,
                                )
                            }
                            val supportsScreen = (features.screenPeekSupported || isDirect) &&
                                device.isDirectlyOrCloudReachable &&
                                (DeviceToolContract.TOOL_SCREEN_SNAPSHOT in device.tools &&
                                    (device.consent["screen.snapshot"] == true || device.consent["screenSnapshot"] == true) ||
                                    DeviceToolContract.TOOL_VIRTUAL_SCREEN_SCREENSHOT in device.tools &&
                                    device.consent[DeviceToolContract.CONSENT_VIRTUAL_SCREEN] == true)
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                if (supportsScreen) {
                                    MultiDevicePillButton("看屏幕", enabled = !busy, primary = false) {
                                        fun performPeek() {
                                            busyDeviceId = device.deviceId
                                            scope.launch {
                                                try {
                                                    val directBytes = if (isDirect) {
                                                        repository.requestPeerScreenImage(device.deviceId, state.generation)
                                                    } else null
                                                    // Phase 2 §3.3: try LAN screen frame first (<= 1.5s connect timeout), auto-fallback to Cloud.
                                                    val lanBytes = if (!isDirect && device.lanAccel?.isUsable() == true) {
                                                        runCatching {
                                                            val ticket = repository.requestLanTicket(
                                                                targetDeviceId = device.deviceId,
                                                                request = LanTicketRequest(scope = LanAccelScope.SCREEN_PEEK),
                                                                expectedGeneration = state.generation,
                                                            )
                                                            ticket?.let { LanAccelClient().fetchScreenFrame(it, 1280) }
                                                        }.getOrNull()
                                                    } else null
                                                    val bytes = if (isDirect) directBytes else lanBytes ?: run {
                                                        val resp = repository.screenPeek(
                                                            DeviceScreenPeekRequest(
                                                                deviceId = device.deviceId,
                                                                maxEdgePx = 1280,
                                                                uploadToRelay = true,
                                                            ),
                                                            expectedGeneration = state.generation,
                                                        )
                                                        when {
                                                            !resp.relayId.isNullOrBlank() -> {
                                                                val detail = repository.getRelayItem(resp.relayId, state.generation)
                                                                detail.dataBase64?.let(RelayContract::decodeBase64Capped)
                                                            }
                                                            !resp.dataBase64.isNullOrBlank() ->
                                                                RelayContract.decodeBase64Capped(resp.dataBase64)
                                                            else -> null
                                                        }
                                                    }
                                                    val bmp = bytes?.let {
                                                        withContext(Dispatchers.Default) {
                                                            BitmapFactory.decodeByteArray(it, 0, it.size)?.asImageBitmap()
                                                        }
                                                    }
                                                    if (bmp != null) {
                                                        screenPreviewDialog = displayName to bmp
                                                    } else {
                                                        onNotice("未能获取对方屏幕画面，请稍后重试", true, ::performPeek)
                                                    }
                                                } catch (cancelled: CancellationException) {
                                                    throw cancelled
                                                } catch (_: MacGatewayException.NotFound) {
                                                    // 404 degradation: button hides automatically, no error shown.
                                                } catch (error: Exception) {
                                                    onNotice(error.describe(context), true, ::performPeek)
                                                } finally {
                                                    busyDeviceId = null
                                                }
                                            }
                                        }
                                        performPeek()
                                    }
                                }
                                if (features.relaySupported || isDirect) {
                                    MultiDevicePillButton("发文件", enabled = !busy, primary = false) {
                                        fileTargetDevice = device
                                        filePicker.launch(arrayOf("*/*"))
                                    }
                                }
                                if (features.handoffsSupported) {
                                    MultiDevicePillButton("接力到这台", enabled = !busy, primary = true) {
                                        scope.launch {
                                            handoffChoices = conversationRepository.getRecentConversationSummaries(limit = 5)
                                            if (handoffChoices.isEmpty()) {
                                                onNotice("请先开始一段对话，再接力到其他设备", false, null)
                                            } else {
                                                handoffTarget = device
                                            }
                                        }
                                    }
                                }
                                MultiDevicePillButton("重命名", enabled = !busy, primary = false) {
                                    openRenameDialog(device)
                                }
                                MultiDevicePillButton("移除设备", enabled = !busy && !removing, danger = true) {
                                    removalTarget = device
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    handoffTarget?.let { target ->
        AlertDialog(
            onDismissRequest = { handoffTarget = null },
            title = { Text("选择要接力的对话") },
            text = {
                Column {
                    handoffChoices.forEach { conversation ->
                        TextButton(onClick = {
                            handoffTarget = null
                            sendHandoff(target, conversation.id)
                        }) {
                            Text(conversation.title.ifBlank { "未命名对话" }, maxLines = 1)
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { handoffTarget = null }) { Text("取消") }
            },
        )
    }

    screenPreviewDialog?.let { (name, bitmap) ->
        AlertDialog(
            onDismissRequest = { screenPreviewDialog = null },
            title = { Text("${name}的屏幕画面") },
            text = {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 160.dp, max = 360.dp)
                        .clip(VirtualScreenPreviewShape)
                        .background(VirtualScreenDarkBg),
                    contentAlignment = Alignment.Center,
                ) {
                    Image(
                        bitmap = bitmap,
                        contentDescription = "${name}的屏幕画面",
                        contentScale = ContentScale.Fit,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = { screenPreviewDialog = null }) { Text("关闭") }
            },
        )
    }

    removalTarget?.let { target ->
        val name = target.deviceName.ifBlank { CrossDeviceWave2Contract.formatPlatformLabel(target.platform) }
        AlertDialog(
            onDismissRequest = { if (!removing) removalTarget = null },
            title = { Text("移除「$name」？") },
            text = { Text("移除后该设备将断开连接，需要重新扫码配对。") },
            confirmButton = {
                TextButton(enabled = !removing, onClick = { submitRemoval(target) }) {
                    Text(if (removing) "移除中…" else "移除", color = workspace.red)
                }
            },
            dismissButton = {
                TextButton(enabled = !removing, onClick = { removalTarget = null }) { Text("取消") }
            },
        )
    }

    renameTarget?.let { target ->
        val trimmedDraft = renameDraft.trim()
        AlertDialog(
            onDismissRequest = { if (!renameSubmitting) renameTarget = null },
            title = { Text("重命名设备") },
            text = {
                OutlinedTextField(
                    value = renameDraft,
                    onValueChange = { next ->
                        renameDraft = next
                            .replace('\n', ' ')
                            .replace('\r', ' ')
                            .take(AndroidDeviceNameResolver.MAX_LENGTH)
                    },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                    enabled = !renameSubmitting,
                    placeholder = { Text("输入设备名称") },
                    supportingText = {
                        Text("${trimmedDraft.length}/${AndroidDeviceNameResolver.MAX_LENGTH}")
                    },
                )
            },
            confirmButton = {
                TextButton(
                    onClick = { submitRename(target, renameDraft) },
                    enabled = !renameSubmitting && trimmedDraft.isNotEmpty(),
                ) {
                    Text(if (renameSubmitting) "保存中…" else "确定")
                }
            },
            dismissButton = {
                TextButton(
                    onClick = { renameTarget = null },
                    enabled = !renameSubmitting,
                ) {
                    Text("取消")
                }
            },
        )
    }
}

@Composable
internal fun RecentCrossDeviceActivitiesCard(
    activities: List<CrossDeviceActivityItem>,
    defaultExpanded: Boolean = false,
) {
    val workspace = workspaceColors()
    val tokens = LocalAmberTokens.current
    val shown = activities.take(5)
    CollapsibleSettingsCard(
        title = "最近跨设备活动",
        badge = shown.size.takeIf { it > 0 }?.toString(),
        defaultExpanded = defaultExpanded,
    ) {
        if (shown.isEmpty()) {
            Text(
                text = "最近暂无跨设备审批、接力、快传或调用记录。",
                style = MaterialTheme.typography.bodySmall,
                color = workspace.muted,
            )
        } else {
            shown.forEachIndexed { idx, item ->
                if (idx > 0) ExperimentDivider(startPadding = 0.dp)
                val kindIcon = when (item.kind) {
                    CrossDeviceActivityKind.APPROVAL -> Lucide.ShieldCheck
                    CrossDeviceActivityKind.HANDOFF -> Lucide.ArrowRightLeft
                    CrossDeviceActivityKind.RELAY -> Lucide.FileText
                    CrossDeviceActivityKind.CALL_RECEIPT -> Lucide.Smartphone
                }
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 2.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Surface(
                        modifier = Modifier.size(28.dp),
                        shape = RoundedCornerShape(8.dp),
                        color = tokens.accent.copy(alpha = if (tokens.isDark) 0.16f else 0.10f),
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Icon(
                                imageVector = kindIcon,
                                contentDescription = null,
                                tint = tokens.accent,
                                modifier = Modifier.size(14.dp),
                            )
                        }
                    }
                    Column(
                        modifier = Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(2.dp),
                    ) {
                        Text(
                            text = item.title,
                            style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium),
                            color = workspace.ink,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            text = "${item.sourceLabel} · ${item.subtitle}",
                            style = MaterialTheme.typography.bodySmall,
                            color = workspace.muted,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    Surface(
                        shape = RoundedCornerShape(999.dp),
                        color = workspace.row,
                    ) {
                        Text(
                            text = item.statusLabel,
                            style = MaterialTheme.typography.labelSmall,
                            color = workspace.muted,
                            maxLines = 1,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
                        )
                    }
                }
            }
        }
    }
}

/**
 * 「本机」tab inside 「设置 › Amber 多终端」 (contract §1 & virtual screen ①):
 * 1. Single-row status card
 * 2. Embedded live virtual screen card (<= 5 fps preview + auto-refreshing status)
 * 3. Merged local capability permission toggles (runtime permission check + revert on deny)
 * 4. Collapsed recent cross-device activities (<= 5)
 * 5. Collapsed advanced options
 */
@Composable
internal fun LocalDeviceMultiDeviceTab(
    repository: MacGatewayRepository,
    cloudState: MacGatewayRepository.State,
    onSwitchToCloudTab: () -> Unit,
) {
    val context = LocalContext.current
    val navController = LocalNavController.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val scope = rememberCoroutineScope()
    val workspace = workspaceColors()

    val consent by repository.deviceToolConsent.collectAsStateWithLifecycle()
    val loopState by repository.deviceToolLoopState.collectAsStateWithLifecycle()
    val recentActivities by repository.recentCrossDeviceActivities.collectAsStateWithLifecycle()
    val activeRuns by VirtualDisplayRunRegistry.activeRuns.collectAsStateWithLifecycle()
    val activeService by AmberAccessibilityService.connectedService.collectAsStateWithLifecycle()
    val probeStore = koinInject<VirtualDisplayProbeStore>()
    val adbBridge = koinInject<EmbeddedAdbDisplayBridge>()
    val shizukuBridge = koinInject<ShizukuDisplayBridge>()
    val adbReady by adbBridge.ready.collectAsStateWithLifecycle()

    // Auto-refresh virtual screen readiness & status every 2s while visible (never stuck on ON_RESUME).
    var refreshTick by remember { mutableIntStateOf(0) }
    LaunchedEffect(lifecycleOwner, adbReady, activeRuns.size) {
        lifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (isActive) {
                refreshTick++
                delay(2_000L)
            }
        }
    }

    val compatibility = remember(refreshTick) { probeStore.compatibility() }
    val virtualDisplayEnabled = remember(refreshTick) { isPhoneUseVirtualDisplayEnabled(context) }
    val accessibilityReady = activeService != null
    val bridgeReady = remember(refreshTick, adbReady) { adbReady || shizukuBridge.hasShizukuPermission() }
    val virtualDisplayReady = BuildConfig.PHONE_USE_VIRTUAL_DISPLAY_ALLOWED &&
        compatibility == VirtualDisplayCompatibility.VERIFIED &&
        virtualDisplayEnabled &&
        accessibilityReady &&
        bridgeReady

    var busy by remember { mutableStateOf(false) }
    var feedback by remember { mutableStateOf<Pair<String, Boolean>?>(null) }

    fun updateConsent(transform: (DeviceToolConsentState) -> DeviceToolConsentState) {
        if (busy) return
        busy = true
        feedback = null
        scope.launch {
            try {
                repository.updateDeviceToolConsent(transform)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                feedback = "设置保存失败，请重试" to true
            } finally {
                busy = false
            }
        }
    }

    val mediaPermission = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        Manifest.permission.READ_MEDIA_IMAGES
    } else {
        Manifest.permission.READ_EXTERNAL_STORAGE
    }
    val mediaPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        if (granted) {
            updateConsent { it.copy(enabled = true, mediaBridge = true) }
        } else {
            // Contract §1 (iOS F-09): revert toggle back to OFF and explain why when denied.
            updateConsent { it.copy(mediaBridge = false) }
            feedback = "未授予相册读取权限，已关闭「相册与截图」授权" to true
        }
    }
    val localNetPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { _ ->
        repository.onLocalNetworkPermissionChanged()
    }

    val cloudConnected = cloudState.connection != null
    val collabStatusText = when {
        !cloudConnected -> "尚未连接 Amber 云端"
        !consent.enabled -> "已关闭，其他设备无法调用本机"
        loopState.connectionState == CloudDeviceToolConnectionState.LIVE -> "在线待命，可被其他设备调用"
        loopState.connectionState == CloudDeviceToolConnectionState.CONNECTING -> "正在连接协同通道…"
        loopState.connectionState == CloudDeviceToolConnectionState.OFFLINE -> "等待网络恢复"
        else -> "已开启"
    }
    val localStatusTone = when {
        !cloudConnected || !consent.enabled -> ConnectionDotTone.NEUTRAL
        loopState.connectionState == CloudDeviceToolConnectionState.LIVE -> ConnectionDotTone.ONLINE
        else -> ConnectionDotTone.WARNING
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        feedback?.let { (message, isError) ->
            item("local_feedback") {
                MultiDeviceInlineBanner(text = message, error = isError)
            }
        }

        // 1. Single-row Status Card
        item("local_status") {
            val localDeviceTitle = remember(context) {
                AndroidDeviceNameResolver.resolve(context)
            }
            SingleRowConnectionStatusCard(
                title = localDeviceTitle,
                statusText = collabStatusText,
                connected = localStatusTone == ConnectionDotTone.ONLINE,
                icon = Lucide.Smartphone,
                statusTone = localStatusTone,
                actionLabel = when {
                    !cloudConnected -> "连接云端"
                    consent.enabled -> "关闭协同"
                    else -> "开启协同"
                },
                actionDanger = cloudConnected && consent.enabled,
                busy = busy,
                onAction = {
                    if (!cloudConnected) {
                        onSwitchToCloudTab()
                    } else {
                        val enabling = !consent.enabled
                        if (enabling && Build.VERSION.SDK_INT >= 37 && !PeerDirectRouter.hasLocalNetworkPermission(context)) {
                            localNetPermissionLauncher.launch("android.permission.ACCESS_LOCAL_NETWORK")
                        }
                        updateConsent { it.copy(enabled = enabling) }
                    }
                },
            )
        }
        item("collaboration_preferences") {
            val prefs = remember(context) { app.amber.feature.macgateway.CollabPreferences(context) }
            var silent by remember(prefs) { mutableStateOf(prefs.mode == "silent") }
            var days by remember { mutableStateOf(prefs.days) }
            MultiDeviceSectionCard("协作交付") {
                LocalCapabilitySwitchRow(
                    title = "默认静默交付",
                    subtitle = "开启后，结果留在「静默与来信」，不打断主对话",
                    checked = silent,
                    enabled = true,
                    onCheckedChange = { checked ->
                        prefs.mode = if (checked) "silent" else "raw"
                        silent = checked
                    },
                )
                Text("已确认的协作正文保留期")
                Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    listOf(7, 30, 90, 180).forEach { count ->
                        MultiDevicePillButton("$count 天", primary = days == count) {
                            prefs.days = count
                            days = count
                        }
                    }
                }
            }
        }

        // 2. Virtual Screen Live Preview Card (Brief ①: <= 5 fps preview + auto-refreshing status)
        item("local_virtual_screen") {
            val activeRun = activeRuns.values.firstOrNull()
            val activeAppLabel = remember(activeRun?.packageName, context) {
                activeRun?.packageName?.let { resolveHumanAppLabel(context, it) }
            }
            val vdStatusSummary = when {
                activeRun != null -> if (!activeAppLabel.isNullOrBlank()) "运行中 · $activeAppLabel" else "运行中"
                virtualDisplayReady -> "已就绪，Agent 或其他设备可随时使用"
                !BuildConfig.PHONE_USE_VIRTUAL_DISPLAY_ALLOWED -> "当前版本不支持虚拟屏"
                !accessibilityReady -> "需要开启无障碍服务"
                !bridgeReady -> "需要开启本机无线调试"
                compatibility != VirtualDisplayCompatibility.VERIFIED -> "尚未完成虚拟屏自检"
                !virtualDisplayEnabled -> "虚拟屏开关未开启"
                else -> "准备中"
            }
            MultiDeviceSectionCard(title = "本机虚拟屏") {
                ExperimentStatusRow("当前状态", vdStatusSummary)
                if (activeRun != null) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(210.dp)
                            .clip(VirtualScreenPreviewShape)
                            .background(VirtualScreenDarkBg)
                            .border(0.5.dp, workspace.hairline.copy(alpha = 0.5f), VirtualScreenPreviewShape)
                            .clickable { navController.navigate(Screen.PhoneUseLive(activeRun.runId)) },
                    ) {
                        VirtualDisplayOperationPreviewThumbnail(
                            activeRun = activeRun,
                            badgeText = "",
                            showBadge = false,
                        )
                        Surface(
                            modifier = Modifier
                                .align(Alignment.BottomCenter)
                                .padding(bottom = 10.dp),
                            shape = RoundedCornerShape(999.dp),
                            color = Color.Black.copy(alpha = 0.62f),
                            border = BorderStroke(0.5.dp, Color.White.copy(alpha = 0.14f)),
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(6.dp)
                                        .clip(CircleShape)
                                        .background(workspace.green),
                                )
                                Text(
                                    text = "实时画面 · 点击全屏",
                                    color = Color.White.copy(alpha = 0.94f),
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.Medium,
                                    maxLines = 1,
                                )
                            }
                        }
                    }
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        MultiDevicePillButton("全屏查看", enabled = true, primary = true) {
                            navController.navigate(Screen.PhoneUseLive(activeRun.runId))
                        }
                        MultiDevicePillButton("停止虚拟屏", enabled = true, danger = true) {
                            scope.launch { activeRun.emergencyStop() }
                        }
                    }
                } else {
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        MultiDevicePillButton("虚拟屏设置", enabled = true, primary = !virtualDisplayReady) {
                            navController.navigate(Screen.SettingPhoneUseDisplay)
                        }
                    }
                }
            }
        }

        // 3. Merged Local Permission Toggles Card (Contract §1)
        item("local_permissions") {
            MultiDeviceSectionCard(title = "允许其他设备调用本机") {
                Text(
                    text = if (cloudConnected) {
                        "选择这台手机允许 Mac、iPhone 或云端使用的能力。"
                    } else {
                        "连接 Amber 云端后，可在这里管理允许其他设备调用的本机能力。"
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = workspace.muted,
                )
                LocalCapabilitySwitchRow(
                    title = "设备状态",
                    subtitle = "电量、网络与锁屏状态",
                    checked = consent.enabled && consent.deviceStatus,
                    enabled = !busy && cloudConnected,
                    onCheckedChange = { checked ->
                        updateConsent { it.copy(enabled = it.enabled || checked, deviceStatus = checked) }
                    },
                )
                ExperimentDivider(startPadding = 0.dp)
                LocalCapabilitySwitchRow(
                    title = "剪贴板互通",
                    subtitle = "读取或写入本机剪贴板文字",
                    checked = consent.enabled && consent.clipboard,
                    enabled = !busy && cloudConnected,
                    onCheckedChange = { checked ->
                        updateConsent { it.copy(enabled = it.enabled || checked, clipboard = checked) }
                    },
                )
                ExperimentDivider(startPadding = 0.dp)
                LocalCapabilitySwitchRow(
                    title = "相册与截图",
                    subtitle = "查找和读取本机最近的照片与截图",
                    checked = consent.enabled && consent.mediaBridge,
                    enabled = !busy && cloudConnected,
                    onCheckedChange = { checked ->
                        if (checked) {
                            val hasPerm = ContextCompat.checkSelfPermission(context, mediaPermission) ==
                                PackageManager.PERMISSION_GRANTED
                            if (hasPerm) {
                                updateConsent { it.copy(enabled = true, mediaBridge = true) }
                            } else {
                                mediaPermissionLauncher.launch(mediaPermission)
                            }
                        } else {
                            updateConsent { it.copy(mediaBridge = false) }
                        }
                    },
                )
                ExperimentDivider(startPadding = 0.dp)
                LocalCapabilitySwitchRow(
                    title = "虚拟屏协助",
                    subtitle = "查看虚拟屏画面并在允许的应用内协助操作",
                    checked = consent.enabled && consent.virtualScreen,
                    enabled = !busy && cloudConnected,
                    onCheckedChange = { checked ->
                        if (checked && !virtualDisplayReady) {
                            feedback = when {
                                !accessibilityReady -> "请先在系统设置中开启 Amber 无障碍服务，再开启虚拟屏协助" to true
                                !bridgeReady -> "请先在「虚拟屏设置」中开启无线调试后再开启" to true
                                else -> "请先在「虚拟屏设置」中完成自检并开启虚拟屏" to true
                            }
                            if (!accessibilityReady) {
                                context.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                            } else if (BuildConfig.PHONE_USE_VIRTUAL_DISPLAY_ALLOWED) {
                                navController.navigate(Screen.SettingPhoneUseDisplay)
                            }
                        } else {
                            updateConsent { it.copy(enabled = it.enabled || checked, virtualScreen = checked) }
                        }
                    },
                )
                ExperimentDivider(startPadding = 0.dp)
                LocalCapabilitySwitchRow(
                    title = "虚拟屏录屏",
                    subtitle = "允许其他设备录制本机虚拟屏短视频（单段不超过 8 MB）",
                    checked = consent.enabled && consent.screenRecord,
                    enabled = !busy && cloudConnected,
                    onCheckedChange = { checked ->
                        if (checked && !virtualDisplayReady) {
                            feedback = when {
                                !accessibilityReady -> "请先在系统设置中开启 Amber 无障碍服务，再开启虚拟屏录屏" to true
                                !bridgeReady -> "请先在「虚拟屏设置」中开启无线调试后再开启" to true
                                else -> "请先在「虚拟屏设置」中完成自检并开启虚拟屏" to true
                            }
                            if (!accessibilityReady) {
                                context.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                            } else if (BuildConfig.PHONE_USE_VIRTUAL_DISPLAY_ALLOWED) {
                                navController.navigate(Screen.SettingPhoneUseDisplay)
                            }
                        } else {
                            updateConsent { it.copy(enabled = it.enabled || checked, screenRecord = checked) }
                        }
                    },
                )
                ExperimentDivider(startPadding = 0.dp)
                LocalCapabilitySwitchRow(
                    title = "命名积木",
                    subtitle = "允许配对设备和云端运行已开放的配方或 JS 脚本，每项设备操作仍需本机授权",
                    checked = consent.enabled && consent.blocks,
                    enabled = !busy && cloudConnected,
                    onCheckedChange = { checked ->
                        updateConsent { it.copy(enabled = it.enabled || checked, blocks = checked) }
                    },
                )
                ExperimentDivider(startPadding = 0.dp)
                LocalCapabilitySwitchRow(
                    title = "远端唤醒无密码锁屏",
                    subtitle = "仅未设锁屏密码时生效，允许其他设备远程点亮并解锁",
                    checked = consent.enabled && consent.remoteWake,
                    enabled = !busy && cloudConnected,
                    onCheckedChange = { checked ->
                        updateConsent { it.copy(enabled = it.enabled || checked, remoteWake = checked) }
                    },
                )
            }
        }

        // 4. Recent Cross-Device Activity (collapsed by default)
        item("local_recent") {
            RecentCrossDeviceActivitiesCard(activities = recentActivities)
        }

        // 5. Advanced (collapsed by default)
        item("local_advanced") {
            CollapsibleSettingsCard(title = "高级", defaultExpanded = false) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 44.dp)
                        .clickable { navController.navigate(Screen.SettingAgentPermissions) }
                        .padding(vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "权限与连接器总览",
                        style = MaterialTheme.typography.bodyMedium,
                        color = workspace.ink,
                        modifier = Modifier.weight(1f),
                    )
                    Icon(
                        imageVector = Lucide.ChevronRight,
                        contentDescription = null,
                        tint = workspace.faint,
                        modifier = Modifier.size(16.dp),
                    )
                }
                ExperimentDivider(startPadding = 0.dp)
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 44.dp)
                        .clickable { navController.navigate(Screen.SettingPhoneUseDisplay) }
                        .padding(vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "虚拟屏与无线调试详细设置",
                        style = MaterialTheme.typography.bodyMedium,
                        color = workspace.ink,
                        modifier = Modifier.weight(1f),
                    )
                    Icon(
                        imageVector = Lucide.ChevronRight,
                        contentDescription = null,
                        tint = workspace.faint,
                        modifier = Modifier.size(16.dp),
                    )
                }
                if (!accessibilityReady) {
                    ExperimentDivider(startPadding = 0.dp)
                    MultiDevicePillButton("前往系统无障碍设置", enabled = true) {
                        context.startActivity(
                            Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun LocalCapabilitySwitchRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    enabled: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    val workspace = workspaceColors()
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .alpha(if (enabled) 1f else 0.55f),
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

internal fun resolveHumanAppLabel(context: Context, packageName: String): String {
    val trimmed = packageName.trim()
    if (trimmed.isEmpty()) return ""
    val rawLabel = runCatching {
        val info = context.packageManager.getApplicationInfo(trimmed, 0)
        context.packageManager.getApplicationLabel(info).toString().trim()
    }.getOrNull()?.takeIf { it.isNotEmpty() && it != trimmed }
    val formatted = formatDockedVirtualDisplayAppLabel(rawLabel, fallback = "")
    return formatted.ifBlank { "" }
}

private fun humanDeviceCapabilityLabels(tools: List<String>): List<String> {
    val labels = linkedSetOf<String>()
    tools.forEach { tool ->
        when {
            tool == DeviceToolContract.TOOL_SCREEN_SNAPSHOT ||
                tool == DeviceToolContract.TOOL_VIRTUAL_SCREEN_SCREENSHOT -> labels += "看屏幕"
            tool == DeviceToolContract.TOOL_SCREEN_RECORD -> labels += "录屏"
            tool == DeviceToolContract.TOOL_VIRTUAL_SCREEN_RUN -> labels += "虚拟屏协助"
            tool.contains("clipboard") -> labels += "剪贴板"
            tool.contains("media") -> labels += "相册与文件"
            tool == DeviceToolContract.TOOL_DEVICE_STATUS -> labels += "设备状态"
            tool == DeviceToolContract.TOOL_BLOCK_RUN -> labels += "命名积木"
            tool == DeviceToolContract.TOOL_DEVICE_WAKE -> labels += "远端唤醒"
            tool.startsWith("mac_") -> labels += "Mac 远程执行"
        }
    }
    return labels.toList()
}
