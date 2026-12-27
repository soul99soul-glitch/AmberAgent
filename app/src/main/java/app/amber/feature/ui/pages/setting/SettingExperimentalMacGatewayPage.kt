package app.amber.feature.ui.pages.setting

import app.amber.feature.macgateway.CrossDeviceApprovalEntry
import android.app.KeyguardManager
import android.content.ClipboardManager
import android.content.Context
import android.os.Build
import android.text.format.DateUtils
import android.text.format.Formatter
import androidx.activity.compose.LocalActivity
import androidx.biometric.BiometricPrompt
import androidx.core.content.ContextCompat
import androidx.fragment.app.FragmentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import app.amber.agent.R
import app.amber.agent.Screen
import app.amber.feature.macgateway.ApprovalResolveResponse
import app.amber.feature.macgateway.CrossDeviceUnifiedContract
import app.amber.feature.macgateway.CrossDeviceWave2Contract
import app.amber.feature.macgateway.GatewayEndpointRole
import app.amber.feature.macgateway.MacGatewayClient
import app.amber.feature.macgateway.MacGatewayException
import app.amber.feature.macgateway.MacGatewayPairingPayload
import app.amber.feature.macgateway.MacGatewayRepository
import app.amber.feature.macgateway.MacGatewaySessionOrdering
import app.amber.feature.macgateway.MacGatewayStatus
import app.amber.feature.ui.components.ui.Switch
import app.amber.feature.ui.components.ui.permission.PermissionManager
import app.amber.feature.ui.components.ui.permission.PermissionNotification
import app.amber.feature.ui.components.ui.permission.rememberPermissionState
import app.amber.feature.ui.components.ui.workspaceColors
import app.amber.feature.ui.context.LocalNavController
import com.composables.icons.lucide.ChevronRight
import com.composables.icons.lucide.Cloud
import com.composables.icons.lucide.Laptop
import com.composables.icons.lucide.Lucide
import com.composables.icons.lucide.ShieldAlert
import com.composables.icons.lucide.Sparkles
import io.github.g00fy2.quickie.QRResult
import io.github.g00fy2.quickie.ScanQRCode
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.koin.compose.koinInject

private data class Notice(
    val text: String,
    val error: Boolean,
    val retry: (() -> Unit)? = null,
)

private enum class MultiDeviceTab(val label: String) {
    CLOUD("云端"),
    MAC("Mac"),
    LOCAL("本机"),
}

private const val REFRESH_INTERVAL_MS = 10_000L
private const val VISIBLE_TASK_LIMIT = 20

@Composable
fun SettingExperimentalMacGatewayPage(
    repository: MacGatewayRepository = koinInject(),
) {
    val cloud by repository.slot(GatewayEndpointRole.CLOUD).state.collectAsStateWithLifecycle()
    val mac by repository.slot(GatewayEndpointRole.MAC).state.collectAsStateWithLifecycle()
    val selectedHost by repository.selectedDialogueRole.collectAsStateWithLifecycle()
    var selectedTab by rememberSaveable { mutableStateOf<MultiDeviceTab?>(null) }
    val initialTab = if (cloud.loaded && mac.loaded) {
        when (selectedHost) {
            GatewayEndpointRole.MAC -> MultiDeviceTab.MAC
            GatewayEndpointRole.CLOUD -> MultiDeviceTab.CLOUD
            null -> if (mac.connection != null && cloud.connection == null) MultiDeviceTab.MAC else MultiDeviceTab.CLOUD
        }
    } else null
    LaunchedEffect(initialTab) {
        if (selectedTab == null && initialTab != null) selectedTab = initialTab
    }
    val tab = selectedTab ?: initialTab ?: MultiDeviceTab.CLOUD
    ExperimentalSettingsScaffold(title = stringResource(R.string.setting_home_multi_device_title)) { innerPadding ->
        Column(Modifier.fillMaxSize().padding(innerPadding)) {
            SettingSegmentedChoice(
                options = MultiDeviceTab.entries,
                selected = tab,
                onSelected = { selectedTab = it },
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 8.dp),
            ) { item ->
                Text(
                    text = item.label,
                    style = MaterialTheme.typography.labelLarge.copy(
                        fontWeight = if (tab == item) FontWeight.SemiBold else FontWeight.Medium,
                    ),
                    maxLines = 1,
                )
            }
            Crossfade(targetState = tab, animationSpec = tween(160), label = "multi_device_tab") { current ->
                when (current) {
                    MultiDeviceTab.CLOUD -> GatewayEndpointSettings(
                        role = GatewayEndpointRole.CLOUD,
                        repository = repository.slot(GatewayEndpointRole.CLOUD),
                        cloudConnected = cloud.connection != null,
                        active = tab == MultiDeviceTab.CLOUD,
                        onSwitchToCloudTab = { selectedTab = MultiDeviceTab.CLOUD },
                    )
                    MultiDeviceTab.MAC -> GatewayEndpointSettings(
                        role = GatewayEndpointRole.MAC,
                        repository = repository.slot(GatewayEndpointRole.MAC),
                        cloudConnected = cloud.connection != null,
                        active = tab == MultiDeviceTab.MAC,
                        onSwitchToCloudTab = { selectedTab = MultiDeviceTab.CLOUD },
                    )
                    MultiDeviceTab.LOCAL -> LocalDeviceMultiDeviceTab(
                        repository = repository,
                        cloudState = cloud,
                        onSwitchToCloudTab = { selectedTab = MultiDeviceTab.CLOUD },
                    )
                }
            }
        }
    }
}

internal val GatewayEndpointRole.labelRes: Int
    get() = if (this == GatewayEndpointRole.CLOUD) R.string.personal_agent_host_cloud else R.string.amber_multi_device_mac

@Composable
private fun GatewayEndpointSettings(
    role: GatewayEndpointRole,
    repository: MacGatewayRepository,
    cloudConnected: Boolean,
    active: Boolean,
    onSwitchToCloudTab: () -> Unit,
) {
    val state by repository.state.collectAsStateWithLifecycle()
    val cloud = remember(repository) { repository.slot(GatewayEndpointRole.CLOUD) }
    val crossDeviceState by cloud.state.collectAsStateWithLifecycle()
    val features by cloud.crossDeviceFeatures.collectAsStateWithLifecycle()
    val recentActivities by repository.recentCrossDeviceActivities.collectAsStateWithLifecycle()
    val approvals by repository.crossDeviceApprovals.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var pending by remember { mutableStateOf<MacGatewayPairingPayload?>(null) }
    var showPairOptions by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var notice by remember { mutableStateOf<Notice?>(null) }
    var unpairGeneration by remember { mutableStateOf<Long?>(null) }

    val notificationPermission = rememberPermissionState(
        permissions = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) setOf(PermissionNotification) else emptySet(),
    )
    PermissionManager(permissionState = notificationPermission)

    fun perform(block: suspend () -> Unit) {
        if (!active || busy) return
        busy = true
        scope.launch {
            try {
                block()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                notice = Notice(error.describe(context), error = true, retry = { perform(block) })
            } finally {
                busy = false
            }
        }
    }

    fun receiveLink(text: String) {
        val payload = MacGatewayPairingPayload.parse(text)
        pending = payload?.takeIf { it.role == null || it.role == role }
        notice = when {
            payload == null -> Notice(context.getString(R.string.mac_gateway_invalid_link), error = true)
            pending == null -> Notice(context.getString(R.string.amber_multi_device_wrong_role), error = true)
            else -> null
        }
    }

    fun enablePush() {
        if (!notificationPermission.allPermissionsGranted) notificationPermission.requestPermissions()
        perform {
            val registered = repository.uploadPushToken(state.generation)
            if (!registered) {
                notice = Notice("当前安装包未配置推送服务，实时通道仍可正常使用", error = false)
            }
        }
    }

    val scanLauncher = rememberLauncherForActivityResult(ScanQRCode()) { result ->
        when (result) {
            is QRResult.QRSuccess -> receiveLink(result.content.rawValue.orEmpty())
            QRResult.QRMissingPermission ->
                notice = Notice(context.getString(R.string.amber_multi_device_camera_permission), error = true)
            is QRResult.QRError ->
                notice = Notice("扫码失败，请重试", error = true)
            QRResult.QRUserCanceled -> Unit
        }
    }

    val connection = state.connection
    val lifecycleOwner = LocalLifecycleOwner.current
    LaunchedEffect(connection, state.generation, lifecycleOwner, active) {
        if (!active || connection == null) return@LaunchedEffect
        lifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
            var firstTick = true
            while (true) {
                repository.refresh(state.generation)
                if (firstTick || cloud.shouldFallbackInboxPoll()) {
                    firstTick = false
                    cloud.pollCrossDeviceInbox()
                }
                if (role == GatewayEndpointRole.MAC) repository.refreshMacTasks(state.generation)
                delay(REFRESH_INTERVAL_MS)
            }
        }
    }
    val errorText = state.error?.describe(context)
    val shownNotice = notice ?: errorText?.let {
        Notice(
            text = it,
            error = true,
            retry = {
                perform {
                    notice = null
                    repository.refresh(state.generation)
                    repository.pollCrossDeviceInbox(state.generation)
                }
            },
        )
    }

    val roleIcon = if (role == GatewayEndpointRole.CLOUD) Lucide.Cloud else Lucide.Laptop

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        // Phase 2 D4 §3.4: Pure-Mac legacy user -> "升级到 Amber 云端" migration banner.
        if (role == GatewayEndpointRole.MAC && connection != null && !cloudConnected) {
            item("mac_needs_cloud") {
                MultiDeviceInlineBanner(
                    text = "升级到 Amber 云端：Mac 网关正在并入云端，连接云端后可实时接力、看屏与统一审批",
                    icon = Lucide.Cloud,
                    error = false,
                    actionLabel = "升级到云端",
                    actionPrimary = true,
                    busy = busy,
                    onAction = onSwitchToCloudTab,
                )
            }
        }
        // Phase 2 D4 §3.4: Dual-paired user with online Cloud Mac -> auto-route via Cloud and offer retiring legacy slot.
        if (role == GatewayEndpointRole.MAC && connection != null && cloudConnected && repository.shouldPreferCloudForMac()) {
            item("mac_dual_paired_cloud_preferred") {
                MultiDeviceInlineBanner(
                    text = "已通过 Amber 云端协同，可停用旧版 Mac 本机网关",
                    icon = Lucide.Cloud,
                    error = false,
                    actionLabel = "停用旧网关",
                    actionPrimary = false,
                    busy = busy,
                    onAction = { unpairGeneration = state.generation },
                )
            }
        }

        shownNotice?.let { currentNotice ->
            item("notice") {
                MultiDeviceInlineBanner(
                    text = currentNotice.text,
                    error = currentNotice.error,
                    actionLabel = if (currentNotice.error && currentNotice.retry != null) "重试" else null,
                    actionPrimary = false,
                    busy = busy,
                    onAction = currentNotice.retry,
                )
            }
        }

        if (!state.loaded) {
            item { ExperimentNote(stringResource(R.string.mac_gateway_connecting)) }
            return@LazyColumn
        }

        val payload = pending
        when {
            payload != null -> item("pair_confirm") {
                MultiDeviceSectionCard(title = stringResource(R.string.mac_gateway_section_confirm)) {
                    ExperimentStatusRow(stringResource(R.string.mac_gateway_name), payload.name)
                    StackedValueRow(stringResource(R.string.mac_gateway_addresses), payload.addrs.joinToString("\n") { "$it:${payload.port}" })
                    StackedValueRow(stringResource(R.string.mac_gateway_fingerprint), payload.fp, monospace = true)
                    ExperimentNote(stringResource(R.string.amber_multi_device_fingerprint_hint))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        MultiDevicePillButton(stringResource(R.string.mac_gateway_pair), enabled = !busy, primary = true) {
                            perform {
                                repository.pair(payload)
                                pending = null
                                showPairOptions = false
                                notice = if (role == GatewayEndpointRole.CLOUD && repository.state.value.cloudFullMemorySyncEnabled) {
                                    Notice(context.getString(R.string.memory_cloud_sync_desc), error = false)
                                } else null
                                if (!notificationPermission.allPermissionsGranted) notificationPermission.requestPermissions()
                            }
                        }
                        MultiDevicePillButton(stringResource(R.string.mac_gateway_cancel), enabled = !busy) {
                            pending = null
                            notice = null
                        }
                    }
                }
            }

            connection == null -> {
                if (role == GatewayEndpointRole.MAC) {
                    // Phase 2 D4 §3.4: close new standalone pure-Mac pairing entry; Mac now joins via Amber Cloud.
                    val cloudMac = repository.onlineCloudMacDevice()
                    item("mac_cloud_unified_status") {
                        SingleRowConnectionStatusCard(
                            title = cloudMac?.deviceName?.takeIf { it.isNotBlank() } ?: stringResource(role.labelRes),
                            statusText = when {
                                cloudMac != null -> "已通过 Amber 云端在线协同"
                                cloudConnected -> "在 Mac 端登录同一云端即可自动上线"
                                else -> "Mac 协同已并入 Amber 云端"
                            },
                            connected = cloudMac != null,
                            icon = roleIcon,
                            statusTone = when {
                                cloudMac != null -> ConnectionDotTone.ONLINE
                                cloudConnected -> ConnectionDotTone.WARNING
                                else -> ConnectionDotTone.NEUTRAL
                            },
                            actionLabel = if (!cloudConnected) "连接云端" else "刷新设备",
                            busy = busy,
                            onAction = {
                                if (!cloudConnected) {
                                    onSwitchToCloudTab()
                                } else {
                                    perform {
                                        notice = null
                                        cloud.listPairedDeviceCapabilities(crossDeviceState.generation)
                                    }
                                }
                            },
                        )
                    }
                } else {
                    // 1. Single-row Status Card (unpaired -> 「连接」)
                    item("status_unpaired") {
                        SingleRowConnectionStatusCard(
                            title = stringResource(role.labelRes),
                            statusText = "未连接",
                            connected = false,
                            icon = roleIcon,
                            statusTone = ConnectionDotTone.NEUTRAL,
                            actionLabel = "连接",
                            busy = busy,
                            onAction = { showPairOptions = !showPairOptions },
                        )
                    }
                    if (showPairOptions) {
                        item("pair_options") {
                            MultiDeviceSectionCard(title = stringResource(R.string.mac_gateway_section_pair)) {
                                ExperimentNote(stringResource(R.string.amber_multi_device_cloud_pair_hint))
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    MultiDevicePillButton(stringResource(R.string.mac_gateway_scan), enabled = !busy, primary = true) {
                                        scanLauncher.launch(null)
                                    }
                                    MultiDevicePillButton(stringResource(R.string.mac_gateway_paste), enabled = !busy) {
                                        receiveLink(context.clipboardText())
                                    }
                                }
                            }
                        }
                    }
                }
                // 2. Online Devices List (consistent Contract §1 section structure)
                item("online_devices_unpaired") {
                    OnlineDevicesListCard(
                        repository = cloud,
                        state = crossDeviceState,
                        features = features,
                        macOnly = role == GatewayEndpointRole.MAC,
                        onNotice = { text, isError, retry -> notice = Notice(text, isError, retry) },
                    )
                }
                // 3. Recent Cross-Device Activity (collapsed by default)
                item("recent_activities_unpaired") {
                    RecentCrossDeviceActivitiesCard(activities = recentActivities)
                }
                // 4. Advanced (collapsed by default)
                item("advanced_unpaired") {
                    CollapsibleSettingsCard(title = "高级", defaultExpanded = false) {
                        Text(
                            text = if (role == GatewayEndpointRole.MAC) {
                                "在 Mac 端「设置 › 云端」完成连接后，Mac 会自动出现在线设备列表中，无需单独配对本机网关。"
                            } else {
                                "连接 Amber 云端后，可管理云端对话、记忆同步与多设备协同设置。"
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = workspaceColors().muted,
                        )
                        if (role == GatewayEndpointRole.CLOUD) {
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                MultiDevicePillButton(stringResource(R.string.mac_gateway_paste), enabled = !busy) {
                                    receiveLink(context.clipboardText())
                                }
                            }
                        }
                    }
                }
            }

            else -> {
                val status = state.status
                val pushRegistered = status?.device?.pushRegistered == true
                val pushOn = pushRegistered && notificationPermission.allPermissionsGranted
                val isReachable = state.reachable == true
                val isOffline = state.reachable == false
                val statusTone = when (state.reachable) {
                    true -> ConnectionDotTone.ONLINE
                    null, false -> ConnectionDotTone.WARNING
                }

                // 1. Single-row Status Card (connected -> 「断开」, unreachable -> 「重新连接」)
                item("status_connected") {
                    SingleRowConnectionStatusCard(
                        title = connection.name.ifBlank { stringResource(role.labelRes) },
                        statusText = reachabilityText(state),
                        connected = isReachable,
                        icon = roleIcon,
                        statusTone = statusTone,
                        actionLabel = if (isOffline) "重新连接" else "断开",
                        actionDanger = !isOffline,
                        busy = busy,
                        onAction = {
                            if (!isOffline) {
                                unpairGeneration = state.generation
                            } else {
                                perform {
                                    notice = null
                                    repository.refresh(state.generation)
                                    cloud.pollCrossDeviceInbox()
                                }
                            }
                        },
                    )
                }

                if (approvals.any { it.slotRole == role }) {
                    item("pending_approvals") {
                        CrossDeviceApprovalsSettingsSection(repository, role, state)
                    }
                }

                // 2. Online Devices List (expandable per device: capabilities + 看屏幕/发文件/接力到这台)
                item("online_devices") {
                    OnlineDevicesListCard(
                        repository = cloud,
                        state = crossDeviceState,
                        features = features,
                        macOnly = role == GatewayEndpointRole.MAC,
                        onNotice = { text, isError, retry -> notice = Notice(text, isError, retry) },
                    )
                }

                if (role == GatewayEndpointRole.CLOUD) {
                    item("cloud_full_sync") {
                        ExperimentSectionCard(title = stringResource(R.string.cloud_full_sync_title)) {
                            CloudSyncSwitch(R.string.cloud_chat_sync_title, R.string.cloud_chat_sync_desc,
                                state.cloudChatSyncEnabled, busy) { checked ->
                                perform { repository.setCloudChatSyncEnabled(checked, state.generation) }
                            }
                            ExperimentDivider(startPadding = 0.dp)
                            CloudSyncSwitch(R.string.memory_cloud_sync_title, R.string.memory_cloud_sync_desc,
                                state.cloudFullMemorySyncEnabled, busy) { checked ->
                                perform { repository.setCloudFullMemorySyncEnabled(checked, state.generation) }
                            }
                        }
                    }
                }

                // 3. Recent Cross-Device Activity (collapsed by default, max 5 items)
                item("recent_activities") {
                    RecentCrossDeviceActivitiesCard(activities = recentActivities)
                }

                // 4. Advanced (collapsed by default: all secondary switches & diagnostics folded here)
                item("advanced") {
                    CollapsibleSettingsCard(title = "高级", defaultExpanded = false, recessedBody = true) {
                        CloudDialogueSection(
                            enabled = state.cloudDialogueEnabled,
                            paired = true,
                            role = role,
                            busy = busy,
                            supported = state.cloudDialogueSupported != false,
                            onEnabledChange = { checked ->
                                perform {
                                    notice = null
                                    if (!repository.setCloudDialogueEnabled(checked, state.generation)) {
                                        notice = Notice(context.getString(R.string.amber_multi_device_dialogue_unavailable), error = true)
                                    }
                                }
                            },
                            // Contract §1: remove duplicate 3rd proactive center entry from Multi-Device settings.
                            onOpenProactiveCenter = null,
                        )

                        if (active && role == GatewayEndpointRole.CLOUD) {
                            CrossDeviceUnifiedSyncSettingsSection(repository, state)
                            DeviceContextSnapshotSettingsSection(repository, state)
                            CloudGatewayHeartbeatSettingsHost(repository, state)
                            CloudEndpointDetail(repository, state, MacGatewayClient::requestCloudDetail)
                        }

                        if (isReachable) {
                            status?.health?.let { health ->
                                val hasMacMetrics = role == GatewayEndpointRole.MAC &&
                                    listOf(health.batteryPercent, health.memoryPressure, health.thermal).any { it != null }
                                if (health.diskFreeBytes != null || hasMacMetrics) {
                                    HealthSection(health, role)
                                }
                            }
                        }

                        ExperimentSectionCard(title = "连接与诊断") {
                            ExperimentStatusRow(
                                stringResource(R.string.mac_gateway_notifications),
                                if (!isReachable || status == null) "—" else stringResource(
                                    when {
                                        pushOn -> R.string.mac_gateway_push_on
                                        pushRegistered -> R.string.mac_gateway_push_blocked
                                        else -> R.string.mac_gateway_push_off
                                    },
                                ),
                            )
                            StackedValueRow(
                                stringResource(R.string.mac_gateway_addresses),
                                connection.addrs.joinToString("\n") { "$it:${connection.port}" },
                            )
                            StackedValueRow(stringResource(R.string.mac_gateway_fingerprint), connection.fingerprint, monospace = true)
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                MultiDevicePillButton(stringResource(R.string.mac_gateway_refresh), enabled = !busy) {
                                    perform {
                                        notice = null
                                        repository.refresh(state.generation)
                                        cloud.pollCrossDeviceInbox()
                                    }
                                }
                                if (pushOn && isReachable) {
                                    MultiDevicePillButton(stringResource(R.string.mac_gateway_test_push), enabled = !busy) {
                                        perform {
                                            repository.testPush(state.generation)
                                            notice = Notice(context.getString(R.string.mac_gateway_test_push_sent), error = false)
                                        }
                                    }
                                } else if (isReachable) {
                                    MultiDevicePillButton(stringResource(R.string.mac_gateway_enable_push), enabled = !busy, primary = true) {
                                        enablePush()
                                    }
                                }
                                MultiDevicePillButton(stringResource(R.string.mac_gateway_unpair), enabled = !busy, danger = true) {
                                    unpairGeneration = state.generation
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    unpairGeneration?.let { generation ->
        AlertDialog(
            onDismissRequest = { unpairGeneration = null },
            title = { Text(stringResource(R.string.amber_multi_device_unpair_title, stringResource(role.labelRes))) },
            text = { Text(stringResource(R.string.amber_multi_device_unpair_message)) },
            confirmButton = {
                TextButton(onClick = {
                    unpairGeneration = null
                    perform {
                        val acknowledged = repository.unpair(generation)
                        notice = if (acknowledged) null else Notice(context.getString(R.string.amber_multi_device_unpaired_offline), error = false)
                    }
                }) {
                    Text(stringResource(R.string.mac_gateway_unpair), color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                TextButton(onClick = { unpairGeneration = null }) { Text(stringResource(R.string.mac_gateway_keep)) }
            },
        )
    }
}

@Composable
private fun CloudSyncSwitch(title: Int, description: Int, checked: Boolean, busy: Boolean, onChange: (Boolean) -> Unit) {
    val workspace = workspaceColors()
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Text(stringResource(title), style = MaterialTheme.typography.bodyLarge, color = workspace.ink)
            Text(stringResource(description), style = MaterialTheme.typography.bodySmall, color = workspace.muted)
        }
        Switch(checked = checked, enabled = !busy, onCheckedChange = onChange)
    }
}

@Composable
internal fun CloudDialogueSection(
    enabled: Boolean,
    paired: Boolean,
    onEnabledChange: (Boolean) -> Unit,
    onOpenProactiveCenter: (() -> Unit)? = null,
    supported: Boolean = true,
    role: GatewayEndpointRole = GatewayEndpointRole.CLOUD,
    busy: Boolean = false,
) {
    val workspace = workspaceColors()
    ExperimentSectionCard(title = stringResource(R.string.amber_multi_device_dialogue_section)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(3.dp),
            ) {
                Text(
                    text = stringResource(R.string.amber_multi_device_dialogue_select, stringResource(role.labelRes)),
                    style = MaterialTheme.typography.bodyLarge,
                    color = workspace.ink,
                )
                Text(
                    text = stringResource(
                        when {
                            !paired -> R.string.mac_gateway_cloud_dialogue_unpaired_hint
                            !supported -> R.string.amber_multi_device_dialogue_unavailable
                            else -> R.string.amber_multi_device_dialogue_hint
                        },
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = workspace.muted,
                )
            }
            Switch(
                checked = enabled && paired && supported,
                enabled = paired && supported && !busy,
                onCheckedChange = onEnabledChange,
            )
        }
        if (onOpenProactiveCenter != null) {
            ExperimentDivider(startPadding = 0.dp)
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 48.dp)
                    .clickable(onClick = onOpenProactiveCenter)
                    .padding(vertical = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(
                    imageVector = Lucide.Sparkles,
                    contentDescription = null,
                    tint = workspace.muted,
                    modifier = Modifier.size(18.dp),
                )
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    Text(
                        text = stringResource(R.string.proactive_center_title),
                        style = MaterialTheme.typography.bodyLarge,
                        color = workspace.ink,
                    )
                    Text(
                        text = stringResource(
                            if (paired) R.string.proactive_center_entry_desc
                            else R.string.proactive_center_entry_unpaired_desc,
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = workspace.muted,
                    )
                }
                Icon(
                    imageVector = Lucide.ChevronRight,
                    contentDescription = null,
                    tint = workspace.faint,
                    modifier = Modifier.size(16.dp),
                )
            }
        }
    }
}

@Composable
private fun HealthSection(health: MacGatewayStatus.Health, role: GatewayEndpointRole) {
    val context = LocalContext.current
    ExperimentSectionCard(title = stringResource(
        if (role == GatewayEndpointRole.MAC) R.string.mac_gateway_section_health else R.string.amber_multi_device_host_health,
    )) {
        health.diskFreeBytes?.let {
            ExperimentStatusRow(stringResource(R.string.mac_gateway_disk_free), Formatter.formatShortFileSize(context, it))
        }
        if (role == GatewayEndpointRole.MAC) {
            health.batteryPercent?.let {
                ExperimentStatusRow(
                    stringResource(R.string.mac_gateway_battery),
                    if (health.onBattery == false) stringResource(R.string.mac_gateway_battery_value_charging, it)
                    else stringResource(R.string.mac_gateway_battery_value, it),
                )
            }
            health.memoryPressure?.let { ExperimentStatusRow(stringResource(R.string.mac_gateway_memory), levelLabel(it)) }
            health.thermal?.let { ExperimentStatusRow(stringResource(R.string.mac_gateway_thermal), levelLabel(it)) }
        }
    }
}

@Composable
internal fun TasksSection(
    sessions: List<MacGatewayStatus.Session>,
    busy: Boolean = false,
    onMonitoredChange: (MacGatewayStatus.Session, Boolean) -> Unit,
    onDecision: (MacGatewayStatus.Session, MacGatewayStatus.PendingApproval, Boolean) -> Unit = { _, _, _ -> },
) {
    val workspace = workspaceColors()
    ExperimentSectionCard(title = stringResource(R.string.mac_gateway_section_tasks)) {
        if (sessions.isEmpty()) {
            ExperimentNote(stringResource(R.string.mac_gateway_no_tasks))
            return@ExperimentSectionCard
        }
        sessions.forEach { session ->
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(
                        modifier = Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(3.dp),
                    ) {
                        Text(
                            text = session.subject,
                            style = MaterialTheme.typography.bodyLarge,
                            color = workspace.ink,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            text = taskDetail(session),
                            style = MaterialTheme.typography.bodySmall,
                            color = workspace.muted,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                        session.summary?.takeIf { it.isNotBlank() }?.let { summary ->
                            Text(
                                text = summary,
                                style = MaterialTheme.typography.bodySmall,
                                color = workspace.faint,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                    Switch(checked = session.monitored, enabled = !busy, onCheckedChange = { onMonitoredChange(session, it) })
                }
                session.pendingApproval?.let { approval ->
                    PendingApprovalCard(
                        approval = approval,
                        busy = busy,
                        onDecision = { allow -> onDecision(session, approval, allow) },
                    )
                }
            }
        }
        ExperimentNote(stringResource(R.string.mac_gateway_tasks_hint))
    }
}

@Composable
internal fun PendingApprovalCard(
    approval: MacGatewayStatus.PendingApproval,
    busy: Boolean,
    onDecision: (Boolean) -> Unit,
) {
    val workspace = workspaceColors()
    val scheme = MaterialTheme.colorScheme
    val localApprovalOnly = approval.effectiveRequiresLocalApproval
    val isL2Biometric = !localApprovalOnly && approval.riskLevel.equals("L2", ignoreCase = true)
    val riskTag = approval.riskLevel?.takeIf { it.isNotBlank() }
        ?: if (localApprovalOnly) "L3" else null
    val deviceAndTool = listOfNotNull(
        approval.targetDevice?.takeIf { it.isNotBlank() },
        approval.tool.takeIf { it.isNotBlank() },
    ).joinToString(" · ")
    val detailSummary = approval.targetSummary?.takeIf { it.isNotBlank() }
        ?: approval.detail?.takeIf { it.isNotBlank() }

    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(12.dp),
        color = if (localApprovalOnly) scheme.errorContainer.copy(alpha = 0.45f) else workspace.row,
        contentColor = workspace.ink,
        border = BorderStroke(
            width = 1.dp,
            color = if (localApprovalOnly) scheme.error.copy(alpha = 0.45f) else workspace.hairline,
        ),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (localApprovalOnly) {
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(8.dp),
                    color = scheme.errorContainer,
                    contentColor = scheme.onErrorContainer,
                    border = BorderStroke(1.dp, scheme.error.copy(alpha = 0.4f)),
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 10.dp, vertical = 8.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.Top,
                    ) {
                        Icon(
                            imageVector = Lucide.ShieldAlert,
                            contentDescription = null,
                            tint = scheme.onErrorContainer,
                            modifier = Modifier
                                .padding(top = 1.dp)
                                .size(15.dp),
                        )
                        Text(
                            text = stringResource(R.string.mac_gateway_approval_high_risk_hint),
                            style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                            color = scheme.onErrorContainer,
                            modifier = Modifier.weight(1f),
                        )
                    }
                }
            }
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                if (riskTag != null) {
                    val (badgeBg, badgeFg) = when {
                        localApprovalOnly -> scheme.errorContainer to scheme.onErrorContainer
                        isL2Biometric -> scheme.primaryContainer to scheme.onPrimaryContainer
                        else -> workspace.paper to workspace.muted
                    }
                    Surface(
                        shape = RoundedCornerShape(6.dp),
                        color = badgeBg,
                        contentColor = badgeFg,
                    ) {
                        Text(
                            text = riskTag,
                            style = MaterialTheme.typography.labelSmall.copy(
                                fontFamily = FontFamily.Monospace,
                                fontWeight = FontWeight.SemiBold,
                            ),
                            color = badgeFg,
                            maxLines = 1,
                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                        )
                    }
                }
                if (deviceAndTool.isNotBlank()) {
                    Text(
                        text = deviceAndTool,
                        style = MaterialTheme.typography.bodySmall.copy(
                            fontFamily = FontFamily.Monospace,
                            fontWeight = FontWeight.Medium,
                        ),
                        color = workspace.ink,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            if (detailSummary != null) {
                Text(
                    text = detailSummary,
                    style = MaterialTheme.typography.bodySmall,
                    color = workspace.muted,
                    maxLines = 3,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (isL2Biometric) {
                Text(
                    text = stringResource(R.string.mac_gateway_approval_biometric_hint),
                    style = MaterialTheme.typography.labelSmall,
                    color = workspace.muted,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            approval.diffPreview?.takeIf { it.isNotBlank() }?.let { diff ->
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Text(
                        text = stringResource(R.string.mac_gateway_approval_diff_preview),
                        style = MaterialTheme.typography.labelSmall,
                        color = workspace.muted,
                    )
                    Surface(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(8.dp),
                        color = workspace.paper,
                        border = BorderStroke(1.dp, workspace.hairline),
                    ) {
                        Text(
                            text = diff,
                            style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                            color = workspace.ink,
                            maxLines = 8,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 6.dp),
                        )
                    }
                }
            }
            ExperimentActionRow {
                ExperimentActionButton(
                    text = stringResource(R.string.mac_gateway_approval_deny),
                    enabled = !busy,
                    primary = false,
                    danger = localApprovalOnly,
                ) {
                    onDecision(false)
                }
                if (!localApprovalOnly) {
                    ExperimentActionButton(
                        text = stringResource(R.string.mac_gateway_approval_approve),
                        enabled = !busy,
                        primary = true,
                    ) {
                        onDecision(true)
                    }
                }
            }
        }
    }
}

@Composable
private fun reachabilityText(state: MacGatewayRepository.State): String = when (state.reachable) {
    null -> stringResource(R.string.mac_gateway_connecting)
    false -> stringResource(R.string.mac_gateway_offline)
    true -> state.status?.health?.sampledAt
        ?.let { stringResource(R.string.mac_gateway_online_heartbeat, relativeTime(it)) }
        ?: stringResource(R.string.mac_gateway_online)
}

@Composable
private fun taskDetail(session: MacGatewayStatus.Session): String {
    val agent = when (session.agent) {
        "claude" -> "Claude Code"
        "codex" -> "Codex"
        else -> stringResource(R.string.mac_gateway_agent_task)
    }
    val state = stringResource(
        when (session.state) {
            "running" -> R.string.mac_gateway_state_running
            "waiting" -> if (session.waitReason == "permission") R.string.mac_gateway_state_waiting_permission else R.string.mac_gateway_state_waiting
            "stalled" -> R.string.mac_gateway_state_stalled
            "completed" -> R.string.mac_gateway_state_completed
            else -> if (session.abnormal) R.string.mac_gateway_state_abnormal else R.string.mac_gateway_state_stopped
        },
    )
    return listOfNotNull(agent, session.host, state, relativeTime(session.updatedAt)).joinToString(" · ")
}

@Composable
private fun levelLabel(level: String): String = stringResource(
    when (level) {
        "normal", "nominal" -> R.string.mac_gateway_level_normal
        "warning", "fair" -> R.string.mac_gateway_level_elevated
        "serious" -> R.string.mac_gateway_level_high
        else -> R.string.mac_gateway_level_critical
    },
)

/** Label above an unclipped value: the fingerprint must be readable in full to compare with the terminal. */
@Composable
private fun StackedValueRow(label: String, value: String, monospace: Boolean = false) {
    val workspace = workspaceColors()
    Column(modifier = Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(3.dp)) {
        Text(text = label, style = MaterialTheme.typography.bodySmall, color = workspace.faint)
        Text(
            text = value,
            style = MaterialTheme.typography.bodySmall,
            color = workspace.muted,
            fontFamily = if (monospace) FontFamily.Monospace else null,
        )
    }
}

@Composable
private fun relativeTime(secondsSince1970: Double): String {
    val now = System.currentTimeMillis()
    // Heartbeats land every 60 s and clocks drift slightly: avoid "0 minutes ago" and "in 1 minute".
    val then = minOf((secondsSince1970 * 1000).toLong(), now)
    if (now - then < DateUtils.MINUTE_IN_MILLIS) return stringResource(R.string.workspace_time_just_now)
    return DateUtils.getRelativeTimeSpanString(then, now, DateUtils.MINUTE_IN_MILLIS).toString()
}

internal suspend fun FragmentActivity.verifyGatewayApproval(entry: CrossDeviceApprovalEntry): Boolean {
    val keyguard = getSystemService(KeyguardManager::class.java)
    fun isUnlockedForeground() = lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) &&
        keyguard != null && !keyguard.isDeviceLocked && !keyguard.isKeyguardLocked
    if (!isUnlockedForeground()) return false
    val hint = getString(R.string.mac_gateway_approval_biometric_hint)
    return suspendCancellableCoroutine { continuation ->
        val prompt = BiometricPrompt(this, ContextCompat.getMainExecutor(this), object : BiometricPrompt.AuthenticationCallback() {
            override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                if (continuation.isActive) continuation.resume(isUnlockedForeground())
            }

            override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
                if (continuation.isActive) continuation.resume(false)
            }
        })
        continuation.invokeOnCancellation { prompt.cancelAuthentication() }
        prompt.authenticate(BiometricPrompt.PromptInfo.Builder()
            .setTitle(getString(R.string.mac_gateway_approval_approve))
            .setSubtitle(entry.riskAndTool)
            .setDescription("${entry.sourceSummary}\n$hint")
            .setNegativeButtonText(getString(R.string.cancel))
            .build())
    }
}

private fun Context.clipboardText(): String =
    getSystemService(ClipboardManager::class.java)?.primaryClip
        ?.takeIf { it.itemCount > 0 }
        ?.getItemAt(0)?.coerceToText(this)?.toString().orEmpty()

private const val REMOTE_L3_SUSPENDED_FEEDBACK =
    "云端已暂挂高风险远程批准，当前处于等待状态，请前往原设备确认，也可在此拒绝。"
private const val APPROVAL_DENIED_FEEDBACK = "该操作已被拒绝，不会继续执行。"
private const val FOREGROUND_BIOMETRIC_WAITING_FEEDBACK =
    "未完成手机前台生物识别验证，该操作仍处于等待确认状态。"

private val SUSPENDED_REMOTE_APPROVAL_CODES = setOf(
    "local_approval_required",
    "remote_approval_forbidden",
    "remote_l3_suspended",
    "remote_l3_approval_suspended",
    "remote_approval_suspended",
    "l3_remote_approval_suspended",
    "high_risk_remote_approval_suspended",
    "approval_suspended",
    "remote_approval_disabled",
    "awaiting_local_approval",
)

private val DENIED_APPROVAL_CODES = setOf(
    "denied",
    "rejected",
    "approval_denied",
    "approval_rejected",
)

internal data class CrossDeviceApprovalFeedback(
    val message: String,
    val isError: Boolean,
    val cardStatus: String,
)

internal fun ApprovalResolveResponse.toApprovalFeedback(): CrossDeviceApprovalFeedback = when {
    isAwaitingOrSuspended -> CrossDeviceApprovalFeedback(
        message = REMOTE_L3_SUSPENDED_FEEDBACK,
        isError = false,
        cardStatus = CrossDeviceUnifiedContract.CARD_STATUS_PENDING,
    )
    isDeniedOrRejected -> CrossDeviceApprovalFeedback(
        message = APPROVAL_DENIED_FEEDBACK,
        isError = false,
        cardStatus = CrossDeviceUnifiedContract.CARD_STATUS_FAILED,
    )
    normalizedStatus == CrossDeviceWave2Contract.STATUS_APPROVED -> CrossDeviceApprovalFeedback(
        message = "已批准操作",
        isError = false,
        cardStatus = CrossDeviceUnifiedContract.CARD_STATUS_DONE,
    )
    normalizedStatus == CrossDeviceWave2Contract.STATUS_ANSWERED -> CrossDeviceApprovalFeedback(
        message = "已提交你的回答",
        isError = false,
        cardStatus = CrossDeviceUnifiedContract.CARD_STATUS_DONE,
    )
    normalizedStatus == CrossDeviceWave2Contract.STATUS_ALREADY_RESOLVED -> CrossDeviceApprovalFeedback(
        message = "这项确认已在其他设备处理",
        isError = false,
        cardStatus = CrossDeviceUnifiedContract.CARD_STATUS_DONE,
    )
    normalizedStatus == CrossDeviceWave2Contract.STATUS_EXPIRED -> CrossDeviceApprovalFeedback(
        message = "这项确认已过期，需要重新发起",
        isError = false,
        cardStatus = CrossDeviceUnifiedContract.CARD_STATUS_EXPIRED,
    )
    else -> CrossDeviceApprovalFeedback(
        message = "这项审批处理失败，请刷新查看。",
        isError = true,
        cardStatus = CrossDeviceUnifiedContract.CARD_STATUS_FAILED,
    )
}

private fun String?.isRemoteL3SuspendedCode(): Boolean {
    val norm = this?.trim()?.lowercase().orEmpty()
    return norm in SUSPENDED_REMOTE_APPROVAL_CODES
}

private fun String?.isApprovalDeniedCode(): Boolean {
    val norm = this?.trim()?.lowercase().orEmpty()
    return norm in DENIED_APPROVAL_CODES
}

private fun MacGatewayException.Forbidden.verificationMessage(): String? = when (code) {
    "local_approval_required", "awaiting_local_approval" -> "需在原设备上批准，也可在这里拒绝。"
    "foreground_biometric_required" -> FOREGROUND_BIOMETRIC_WAITING_FEEDBACK
    "foreground_required" -> "请回到应用前台，再试一次。"
    "biometric_required" -> "请通过生物识别验证后重试。"
    "native_app_required" -> "请在已配对的原生应用中批准。"
    "approval_actor_mismatch" -> "审批设备与当前配对不一致，请检查配对。"
    else -> null
}

internal fun Throwable.toApprovalFeedback(context: Context? = null): CrossDeviceApprovalFeedback = when (this) {
    is MacGatewayException.Forbidden -> verificationMessage()?.let {
        CrossDeviceApprovalFeedback(
            message = it,
            isError = false,
            cardStatus = CrossDeviceUnifiedContract.CARD_STATUS_PENDING,
        )
    } ?: when {
        code.isApprovalDeniedCode() -> CrossDeviceApprovalFeedback(
            message = APPROVAL_DENIED_FEEDBACK,
            isError = false,
            cardStatus = CrossDeviceUnifiedContract.CARD_STATUS_FAILED,
        )
        code.isRemoteL3SuspendedCode() || requiresLocalApproval ->
            CrossDeviceApprovalFeedback(
                message = REMOTE_L3_SUSPENDED_FEEDBACK,
                isError = false,
                cardStatus = CrossDeviceUnifiedContract.CARD_STATUS_PENDING,
            )
        else -> CrossDeviceApprovalFeedback(
            message = "对方设备未允许这次审批请求，请检查权限后重试。",
            isError = true,
            cardStatus = CrossDeviceUnifiedContract.CARD_STATUS_PENDING,
        )
    }
    is MacGatewayException.NotFound -> if (code == "approval_not_found") {
        CrossDeviceApprovalFeedback("这项确认已不存在或已处理", false, CrossDeviceUnifiedContract.CARD_STATUS_EXPIRED)
    } else {
        CrossDeviceApprovalFeedback("当前服务端不支持此项审批", true, CrossDeviceUnifiedContract.CARD_STATUS_PENDING)
    }
    is MacGatewayException.Conflict -> when {
        code.isApprovalDeniedCode() -> CrossDeviceApprovalFeedback(
            message = APPROVAL_DENIED_FEEDBACK,
            isError = false,
            cardStatus = CrossDeviceUnifiedContract.CARD_STATUS_FAILED,
        )
        code.isRemoteL3SuspendedCode() -> CrossDeviceApprovalFeedback(
            message = REMOTE_L3_SUSPENDED_FEEDBACK,
            isError = false,
            cardStatus = CrossDeviceUnifiedContract.CARD_STATUS_PENDING,
        )
        else -> CrossDeviceApprovalFeedback(
            message = context?.let { describe(it) } ?: "状态已变化，请刷新后重试",
            isError = true,
            cardStatus = CrossDeviceUnifiedContract.CARD_STATUS_PENDING,
        )
    }
    is MacGatewayException.Server -> when {
        message.isRemoteL3SuspendedCode() -> CrossDeviceApprovalFeedback(
            message = REMOTE_L3_SUSPENDED_FEEDBACK,
            isError = false,
            cardStatus = CrossDeviceUnifiedContract.CARD_STATUS_PENDING,
        )
        message.isApprovalDeniedCode() -> CrossDeviceApprovalFeedback(
            message = APPROVAL_DENIED_FEEDBACK,
            isError = false,
            cardStatus = CrossDeviceUnifiedContract.CARD_STATUS_FAILED,
        )
        else -> CrossDeviceApprovalFeedback(
            message = context?.let { describe(it) } ?: "服务暂时不可用，请稍后重试",
            isError = true,
            cardStatus = CrossDeviceUnifiedContract.CARD_STATUS_PENDING,
        )
    }
    else -> CrossDeviceApprovalFeedback(
        message = context?.let { describe(it) } ?: "操作未能完成，请稍后重试",
        isError = true,
        cardStatus = CrossDeviceUnifiedContract.CARD_STATUS_PENDING,
    )
}

internal fun Throwable.describe(context: Context): String = when (this) {
    is MacGatewayException.Unreachable -> context.getString(R.string.amber_multi_device_unreachable)
    is MacGatewayException.CertificateMismatch -> context.getString(R.string.amber_multi_device_certificate)
    is MacGatewayException.Unauthorized -> context.getString(R.string.amber_multi_device_unauthorized)
    is MacGatewayException.Conflict -> when {
        code == "wrong_endpoint_role" -> context.getString(R.string.amber_multi_device_wrong_role)
        code == "gateway_in_other_slot" -> context.getString(R.string.amber_multi_device_already_paired)
        code == "gateway_pairing_changed" -> context.getString(R.string.amber_multi_device_pairing_changed)
        code == "schedule_changed" || code == "gateway_approval_changed" -> context.getString(R.string.mac_gateway_task_changed)
        code.isRemoteL3SuspendedCode() -> REMOTE_L3_SUSPENDED_FEEDBACK
        code.isApprovalDeniedCode() -> APPROVAL_DENIED_FEEDBACK
        else -> "状态已变化，请刷新后重试"
    }
    is MacGatewayException.Forbidden -> verificationMessage() ?: when {
        code.isApprovalDeniedCode() -> APPROVAL_DENIED_FEEDBACK
        code.isRemoteL3SuspendedCode() || requiresLocalApproval ->
            REMOTE_L3_SUSPENDED_FEEDBACK
        else -> "对方设备未允许这项操作"
    }
    is MacGatewayException.NotFound -> "当前服务端暂不支持此功能"
    is MacGatewayException.InvalidResponse -> "返回的数据格式异常，请稍后重试"
    is MacGatewayException.MutationUnconfirmed -> context.getString(R.string.mac_gateway_schedule_unconfirmed)
    is MacGatewayException.Server -> {
        val raw = message.orEmpty().trim()
        if (raw.isRemoteL3SuspendedCode()) {
            return REMOTE_L3_SUSPENDED_FEEDBACK
        }
        if (raw.isApprovalDeniedCode()) {
            return APPROVAL_DENIED_FEEDBACK
        }
        if (raw == "push_provider_not_configured" || statusCode == 503 && raw.contains("push", ignoreCase = true)) {
            return "云端尚未配置该平台推送凭据"
        }
        val looksTechnical = raw.isBlank() ||
            raw.contains("HTTP", ignoreCase = true) ||
            raw.contains("Exception", ignoreCase = true) ||
            raw.contains("status=", ignoreCase = true) ||
            raw.startsWith("{") ||
            raw.contains('_') ||
            Regex("\\b[45]\\d{2}\\b").containsMatchIn(raw)
        if (looksTechnical) "服务暂时不可用，请稍后重试" else raw
    }
    else -> "操作未能完成，请稍后重试"
}
