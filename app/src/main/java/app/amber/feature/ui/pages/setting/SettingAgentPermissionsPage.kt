package app.amber.feature.ui.pages.setting

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.StringRes
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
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
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.amber.agent.R
import app.amber.agent.Screen
import app.amber.core.ai.mcp.McpManager
import app.amber.core.ai.mcp.McpServerConfig
import app.amber.core.ai.mcp.McpStatus
import app.amber.core.automation.ScreenCaptureManager
import app.amber.core.automation.display.ShizukuDisplayBridge
import app.amber.core.jev.JevMode
import app.amber.core.jev.JevPurpose
import app.amber.core.settings.AgentApprovalMode
import app.amber.core.settings.Capability
import app.amber.core.settings.CapabilityFlags
import app.amber.core.settings.ssh.SshProfileStore
import app.amber.core.settings.themeContrast
import app.amber.core.utils.plus
import app.amber.feature.health.HealthAdapterState
import app.amber.feature.health.HealthSummaryReader
import app.amber.feature.system.AgentPermissionBroker
import app.amber.feature.system.AgentPermissionStatus
import app.amber.feature.terminal.SshProfilesState
import app.amber.feature.ui.components.ds.amberCanvas
import app.amber.feature.ui.components.nav.BackButton
import app.amber.feature.ui.components.ui.Switch
import app.amber.feature.ui.components.ui.WorkspaceTopBar
import app.amber.feature.ui.components.ui.workspaceColors
import app.amber.feature.ui.context.LocalNavController
import app.amber.feature.ui.theme.LocalAmberTokens
import app.amber.feature.ui.theme.LocalAmberType
import app.amber.feature.ui.theme.LocalThemeDesign
import app.amber.feature.webmount.core.WebMountManager
import app.amber.feature.webmount.usersites.UserSite
import app.amber.feature.webmount.usersites.UserSiteRegistry
import com.composables.icons.lucide.AlarmClock
import com.composables.icons.lucide.AppWindow
import com.composables.icons.lucide.Bell
import com.composables.icons.lucide.Calendar
import com.composables.icons.lucide.Camera
import com.composables.icons.lucide.ChartColumn
import com.composables.icons.lucide.ChevronRight
import com.composables.icons.lucide.FolderOpen
import com.composables.icons.lucide.Globe
import com.composables.icons.lucide.Heart
import com.composables.icons.lucide.Images
import com.composables.icons.lucide.Layers
import com.composables.icons.lucide.Lucide
import com.composables.icons.lucide.MapPin
import com.composables.icons.lucide.MessageSquare
import com.composables.icons.lucide.Mic
import com.composables.icons.lucide.MonitorSmartphone
import com.composables.icons.lucide.Phone
import com.composables.icons.lucide.Plug
import com.composables.icons.lucide.Settings
import com.composables.icons.lucide.ShieldCheck
import com.composables.icons.lucide.Smartphone
import com.composables.icons.lucide.Terminal
import com.composables.icons.lucide.TriangleAlert
import com.composables.icons.lucide.Users
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.koin.androidx.compose.koinViewModel
import org.koin.compose.koinInject
import java.net.URI

private enum class PermissionsCenterTab {
    DEVICE,
    CONNECTORS,
}

private enum class DeviceCapabilityPillState {
    ALLOWED,
    ALLOW_RUNTIME,
    OPEN_SETTINGS,
    UNSUPPORTED,
}

private data class DeviceCapabilityRowModel(
    val id: String,
    @StringRes val titleRes: Int,
    @StringRes val descRes: Int,
    val icon: ImageVector,
    val pillState: DeviceCapabilityPillState,
    val onAction: () -> Unit,
)

private data class DevicePermissionSnapshot(
    val brokerStatuses: Map<String, AgentPermissionStatus>,
    val screenCaptureActive: Boolean,
    val shizukuAuthorized: Boolean,
    val healthState: HealthAdapterState,
)

@Composable
fun SettingAgentPermissionsPage(vm: SettingVM = koinViewModel()) {
    val scrollBehavior = TopAppBarDefaults.exitUntilCollapsedScrollBehavior()
    val navController = LocalNavController.current
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val scope = rememberCoroutineScope()

    val settings by vm.settings.collectAsStateWithLifecycle()
    val permissionBroker: AgentPermissionBroker = koinInject()
    val screenCaptureManager: ScreenCaptureManager = koinInject()
    val shizukuBridge: ShizukuDisplayBridge = koinInject()
    val healthReader: HealthSummaryReader = koinInject()
    val mcpManager: McpManager = koinInject()
    val userSiteRegistry: UserSiteRegistry = koinInject()
    val webMountManager: WebMountManager = koinInject()
    val sshProfileStore: SshProfileStore = koinInject()
    val capabilityFlags: CapabilityFlags = koinInject()

    val capabilityPermissionsEnabled by remember(capabilityFlags) {
        capabilityFlags.flow.map { Capability.CapabilityPermissions in it.enabled }
    }.collectAsStateWithLifecycle(initialValue = false)

    val mcpStatuses by mcpManager.syncingStatus.collectAsStateWithLifecycle()
    val webMountSites by userSiteRegistry.sites.collectAsStateWithLifecycle()
    val webMountEnabled by webMountManager.globalEnabledFlow.collectAsStateWithLifecycle()
    val sshState by remember(sshProfileStore) {
        sshProfileStore.state.catch { emit(SshProfilesState()) }
    }.collectAsStateWithLifecycle(initialValue = SshProfilesState())

    var activeTab by rememberSaveable { mutableStateOf(PermissionsCenterTab.DEVICE) }
    var showFullAutonomousDialog by remember { mutableStateOf(false) }
    var refreshToken by remember { mutableIntStateOf(0) }

    val runtimePermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) {
        refreshToken++
    }

    DisposableEffect(lifecycleOwner) {
        var skipInitialResume = true
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                if (skipInitialResume) {
                    skipInitialResume = false
                } else {
                    refreshToken++
                }
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    val embeddedAdbBridge = koinInject<app.amber.core.automation.display.EmbeddedAdbDisplayBridge>()
    val embeddedAdbReady by embeddedAdbBridge.ready.collectAsStateWithLifecycle()
    var snapshot by remember { mutableStateOf<DevicePermissionSnapshot?>(null) }
    LaunchedEffect(refreshToken, permissionBroker, screenCaptureManager, shizukuBridge, embeddedAdbReady, healthReader) {
        snapshot = withContext(Dispatchers.IO) {
            DevicePermissionSnapshot(
                brokerStatuses = permissionBroker.capabilities.associate { cap ->
                    cap.id to permissionBroker.getStatus(cap)
                },
                screenCaptureActive = screenCaptureManager.hasActiveSession,
                shizukuAuthorized = shizukuBridge.hasShizukuPermission() || embeddedAdbReady,
                healthState = healthReader.status().state,
            )
        }
    }

    fun requestRuntimeIds(vararg ids: String) {
        val perms = ids.flatMap { id ->
            runCatching { permissionBroker.runtimePermissionsFor(permissionBroker.getCapability(id)) }
                .getOrDefault(emptyList())
        }.distinct()
        if (perms.isNotEmpty()) {
            runtimePermissionLauncher.launch(perms.toTypedArray())
        }
    }

    fun openSpecialId(id: String) {
        val intent = runCatching { permissionBroker.createSpecialAccessIntent(id) }.getOrNull() ?: return
        launchSettingsIntent(context, intent)
    }

    fun openHealthConnect() {
        val intent = HealthSummaryReader.authorizationIntent(context)
        if (intent != null) {
            launchSettingsIntent(context, intent)
        } else {
            showSettingsLaunchFailure(context)
        }
    }

    fun requestScreenCapture() {
        if (screenCaptureManager.hasActiveSession) return
        scope.launch {
            try {
                screenCaptureManager.capture()
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                showSettingsLaunchFailure(context)
            } finally {
                refreshToken++
            }
        }
    }

    fun updateApprovalMode(mode: AgentApprovalMode) {
        vm.updateSettings { current ->
            current.copy(agentRuntime = current.agentRuntime.withApprovalMode(mode))
        }
    }

    fun updateSmartRiskReview(enabled: Boolean) {
        vm.updateSettings { current ->
            val updatedPurposes = if (enabled) {
                if (current.jev.purposes[JevPurpose.APPROVAL_TRIAGE] == JevMode.ACTIVE) {
                    current.jev.purposes
                } else {
                    current.jev.purposes + (JevPurpose.AUTO_APPROVAL_GATE to JevMode.ACTIVE)
                }
            } else {
                current.jev.purposes - JevPurpose.AUTO_APPROVAL_GATE - JevPurpose.APPROVAL_TRIAGE
            }
            current.copy(
                agentRuntime = current.agentRuntime.copy(smartRiskReviewEnabled = enabled),
                jev = current.jev.copy(purposes = updatedPurposes),
            )
        }
    }

    if (showFullAutonomousDialog) {
        AlertDialog(
            onDismissRequest = { showFullAutonomousDialog = false },
            icon = { Icon(Lucide.TriangleAlert, contentDescription = null) },
            title = { Text(stringResource(R.string.setting_permissions_mode_full_confirm_title)) },
            text = { Text(stringResource(R.string.setting_permissions_mode_full_confirm_desc)) },
            confirmButton = {
                Button(
                    onClick = {
                        showFullAutonomousDialog = false
                        updateApprovalMode(AgentApprovalMode.FULL_AUTONOMOUS)
                    },
                ) {
                    Text(stringResource(R.string.confirm))
                }
            },
            dismissButton = {
                TextButton(onClick = { showFullAutonomousDialog = false }) {
                    Text(stringResource(R.string.cancel))
                }
            },
        )
    }

    val currentMode = settings.agentRuntime.approvalMode
    val smartRiskEnabled = settings.agentRuntime.smartRiskReviewEnabled
    val riskReviewMode = listOf(JevPurpose.AUTO_APPROVAL_GATE, JevPurpose.APPROVAL_TRIAGE)
        .filter { settings.jev.dataScopes.containsAll(it.requiredScopes) }
        .map(settings.jev::modeFor)
        .maxOrNull() ?: JevMode.OFF

    Scaffold(
        topBar = {
            WorkspaceTopBar(
                title = stringResource(R.string.setting_agent_permissions_page_title),
                navigationIcon = { BackButton() },
                scrollBehavior = scrollBehavior,
            )
        },
        modifier = Modifier
            .nestedScroll(scrollBehavior.nestedScrollConnection)
            .amberCanvas(),
        containerColor = Color.Transparent,
    ) { innerPadding ->
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = innerPadding + PaddingValues(
                start = SettingPageHorizontalInset,
                end = SettingPageHorizontalInset,
                top = 8.dp,
                bottom = 32.dp,
            ),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            // 1. 顶部极简 3 档执行模式卡片 + 独立透明「智能风控复核（默认关闭）」开关
            item("execution_mode_card") {
                ExecutionModeCard(
                    mode = currentMode,
                    enabled = !settings.init,
                    smartRiskReviewEnabled = smartRiskEnabled,
                    riskReviewMode = riskReviewMode,
                    onSelectMode = { target ->
                        if (target == AgentApprovalMode.FULL_AUTONOMOUS && currentMode != AgentApprovalMode.FULL_AUTONOMOUS) {
                            showFullAutonomousDialog = true
                        } else if (target != currentMode) {
                            updateApprovalMode(target)
                        }
                    },
                    onToggleSmartRiskReview = ::updateSmartRiskReview,
                    onOpenJevSettings = { navController.navigate(Screen.SettingJev) },
                )
            }

            // 2. 横向胶囊分段切换：本机能力 / 连接器
            item("center_tabs") {
                SettingSegmentedChoice(
                    options = PermissionsCenterTab.entries,
                    selected = activeTab,
                    onSelected = { activeTab = it },
                    modifier = Modifier.fillMaxWidth(),
                ) { tab ->
                    Text(
                        text = stringResource(
                            when (tab) {
                                PermissionsCenterTab.DEVICE -> R.string.setting_permissions_tab_device
                                PermissionsCenterTab.CONNECTORS -> R.string.setting_permissions_tab_connectors
                            },
                        ),
                        style = LocalAmberType.current.body.copy(
                            fontSize = 14.sp,
                            fontWeight = if (tab == activeTab) FontWeight.SemiBold else FontWeight.Medium,
                        ),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }

            // 3. 分段内容
            when (activeTab) {
                PermissionsCenterTab.DEVICE -> {
                    item("device_intro") {
                        Column(
                            modifier = Modifier.padding(horizontal = 4.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Text(
                                text = stringResource(R.string.setting_permissions_device_header),
                                style = LocalAmberType.current.body.copy(
                                    fontSize = 16.sp,
                                    fontWeight = FontWeight.SemiBold,
                                ),
                                color = MaterialTheme.colorScheme.onSurface,
                            )
                            Text(
                                text = stringResource(R.string.setting_permissions_device_subtitle),
                                style = LocalAmberType.current.secondary.copy(fontSize = 13.sp, lineHeight = 18.sp),
                                color = workspaceColors().muted,
                            )
                        }
                    }

                    val currentSnapshot = snapshot
                    if (currentSnapshot == null) {
                        item("device_loading") {
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(vertical = 24.dp),
                                contentAlignment = Alignment.Center,
                            ) {
                                CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.dp)
                            }
                        }
                    } else {
                        val rows = buildDeviceCapabilityRows(
                            snapshot = currentSnapshot,
                            onRequestRuntime = ::requestRuntimeIds,
                            onOpenSpecial = ::openSpecialId,
                            onRequestScreenCapture = ::requestScreenCapture,
                            onShizukuAction = { navController.navigate(Screen.SettingPhoneUseDisplay) },
                            onOpenHealth = ::openHealthConnect,
                        )
                        item("device_capabilities_card") {
                            PermissionsGroupedCard {
                                rows.forEachIndexed { index, row ->
                                    DeviceCapabilityRow(row = row)
                                    if (index < rows.lastIndex) {
                                        PermissionsInsetDivider()
                                    }
                                }
                            }
                        }
                    }

                    item("more_options") {
                        PermissionsGroupedCard {
                            NavigationSummaryRow(
                                icon = Lucide.Settings,
                                title = stringResource(R.string.setting_permissions_more_system_title),
                                subtitle = stringResource(R.string.setting_permissions_more_system_desc),
                                onClick = { navController.navigate(Screen.SettingSystemAccess) },
                            )
                            if (capabilityPermissionsEnabled) {
                                PermissionsInsetDivider()
                                NavigationSummaryRow(
                                    icon = Lucide.Layers,
                                    title = stringResource(R.string.setting_permissions_more_capability_title),
                                    subtitle = stringResource(R.string.setting_permissions_more_capability_desc),
                                    onClick = { navController.navigate(Screen.SettingCapabilityPermissions) },
                                )
                            }
                        }
                    }
                }

                PermissionsCenterTab.CONNECTORS -> {
                    item("connectors_intro") {
                        Text(
                            text = stringResource(R.string.setting_permissions_connectors_subtitle),
                            modifier = Modifier.padding(horizontal = 4.dp),
                            style = LocalAmberType.current.secondary.copy(fontSize = 13.sp, lineHeight = 18.sp),
                            color = workspaceColors().muted,
                        )
                    }

                    item("connector_mcp") {
                        McpConnectorCard(
                            servers = settings.mcpServers,
                            statuses = mcpStatuses,
                            onManage = { navController.navigate(Screen.SettingMcp) },
                        )
                    }

                    item("connector_webmount") {
                        WebMountConnectorCard(
                            enabled = webMountEnabled,
                            sites = webMountSites,
                            onManage = { navController.navigate(Screen.SettingExperimentalWebMount) },
                        )
                    }

                    item("connector_ssh") {
                        SshConnectorCard(
                            state = sshState,
                            onManage = { navController.navigate(Screen.SettingSandbox) },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun ExecutionModeCard(
    mode: AgentApprovalMode,
    enabled: Boolean,
    smartRiskReviewEnabled: Boolean,
    riskReviewMode: JevMode,
    onSelectMode: (AgentApprovalMode) -> Unit,
    onToggleSmartRiskReview: (Boolean) -> Unit,
    onOpenJevSettings: () -> Unit,
) {
    val workspace = workspaceColors()
    val type = LocalAmberType.current
    val modeDescRes = when (mode) {
        AgentApprovalMode.CAUTIOUS -> R.string.setting_permissions_mode_cautious_desc
        AgentApprovalMode.STANDARD_AUTO -> R.string.setting_permissions_mode_standard_desc
        AgentApprovalMode.FULL_AUTONOMOUS -> R.string.setting_permissions_mode_full_desc
    }

    PermissionsGroupedCard {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(
                text = stringResource(R.string.setting_permissions_mode_section),
                style = type.body.copy(fontSize = 15.sp, fontWeight = FontWeight.SemiBold),
                color = workspace.ink,
            )

            SettingSegmentedChoice(
                options = AgentApprovalMode.entries,
                selected = mode,
                onSelected = { if (enabled) onSelectMode(it) },
                modifier = Modifier.fillMaxWidth(),
            ) { option ->
                Text(
                    text = stringResource(
                        when (option) {
                            AgentApprovalMode.CAUTIOUS -> R.string.setting_permissions_mode_cautious
                            AgentApprovalMode.STANDARD_AUTO -> R.string.setting_permissions_mode_standard
                            AgentApprovalMode.FULL_AUTONOMOUS -> R.string.setting_permissions_mode_full
                        },
                    ),
                    style = type.secondary.copy(
                        fontSize = 13.sp,
                        fontWeight = if (option == mode) FontWeight.SemiBold else FontWeight.Medium,
                    ),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }

            Text(
                text = stringResource(modeDescRes),
                style = type.secondary.copy(fontSize = 12.5.sp, lineHeight = 18.sp),
                color = workspace.muted,
            )
        }

        HorizontalDivider(
            modifier = Modifier.padding(horizontal = 16.dp),
            thickness = 0.5.dp,
            color = workspace.hairline.copy(alpha = 0.45f),
        )

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .then(
                    if (smartRiskReviewEnabled && riskReviewMode != JevMode.ACTIVE) {
                        Modifier.clickable(role = Role.Button, onClick = onOpenJevSettings)
                    } else {
                        Modifier
                    },
                )
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            CapabilityIconTile(icon = Lucide.ShieldCheck)
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(
                        text = stringResource(R.string.setting_permissions_smart_risk_title),
                        style = type.body.copy(fontSize = 15.sp, fontWeight = FontWeight.Medium),
                        color = workspace.ink,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (!smartRiskReviewEnabled) {
                        Text(
                            text = stringResource(R.string.setting_permissions_smart_risk_default_off),
                            style = type.meta.copy(fontSize = 11.sp),
                            color = workspace.muted,
                            maxLines = 1,
                        )
                    }
                }
                Text(
                    text = stringResource(
                        when {
                            !smartRiskReviewEnabled -> R.string.setting_permissions_smart_risk_desc_off
                            riskReviewMode == JevMode.ACTIVE -> R.string.setting_permissions_smart_risk_desc_on
                            riskReviewMode == JevMode.SHADOW -> R.string.setting_permissions_smart_risk_desc_test
                            else -> R.string.setting_permissions_smart_risk_desc_need_jev
                        },
                    ),
                    style = type.secondary.copy(fontSize = 12.5.sp, lineHeight = 17.sp),
                    color = workspace.muted,
                )
            }
            Switch(
                checked = smartRiskReviewEnabled,
                enabled = enabled,
                onCheckedChange = onToggleSmartRiskReview,
            )
        }
    }
}

@Composable
private fun DeviceCapabilityRow(row: DeviceCapabilityRowModel) {
    val workspace = workspaceColors()
    val type = LocalAmberType.current
    val actionable = row.pillState == DeviceCapabilityPillState.ALLOW_RUNTIME ||
        row.pillState == DeviceCapabilityPillState.OPEN_SETTINGS
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 64.dp)
            .then(
                if (actionable) {
                    Modifier.clickable(role = Role.Button, onClick = row.onAction)
                } else {
                    Modifier
                },
            )
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        CapabilityIconTile(icon = row.icon)
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Text(
                text = stringResource(row.titleRes),
                style = type.body.copy(fontSize = 15.sp, fontWeight = FontWeight.Medium),
                color = workspace.ink,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = stringResource(row.descRes),
                style = type.secondary.copy(fontSize = 12.5.sp, lineHeight = 17.sp),
                color = workspace.muted,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
        StatusCapsule(
            text = stringResource(
                when (row.pillState) {
                    DeviceCapabilityPillState.ALLOWED -> R.string.setting_permissions_pill_allowed
                    DeviceCapabilityPillState.ALLOW_RUNTIME -> R.string.setting_permissions_pill_allow
                    DeviceCapabilityPillState.OPEN_SETTINGS -> R.string.setting_permissions_pill_open
                    DeviceCapabilityPillState.UNSUPPORTED -> R.string.setting_permissions_pill_unsupported
                },
            ),
            prominent = actionable,
            onClick = if (actionable) row.onAction else null,
        )
    }
}

@Composable
private fun McpConnectorCard(
    servers: List<McpServerConfig>,
    statuses: Map<kotlin.uuid.Uuid, McpStatus>,
    onManage: () -> Unit,
) {
    PermissionsGroupedCard {
        ConnectorHeaderRow(
            icon = Lucide.Plug,
            title = stringResource(R.string.setting_permissions_connector_mcp_title),
            subtitle = if (servers.isEmpty()) {
                stringResource(R.string.setting_permissions_connector_mcp_empty)
            } else {
                stringResource(R.string.setting_permissions_connector_mcp_count, servers.size)
            },
            onManage = onManage,
        )
        servers.forEach { server ->
            PermissionsInsetDivider()
            val status = statuses[server.id] ?: McpStatus.Idle
            val (pillTextRes, prominent) = when {
                !server.commonOptions.enable -> R.string.setting_permissions_pill_disabled to false
                status is McpStatus.Connected -> R.string.setting_permissions_pill_connected to false
                status is McpStatus.Connecting || status is McpStatus.Reconnecting ->
                    R.string.setting_permissions_pill_connecting to true
                status is McpStatus.Error -> R.string.setting_mcp_status_error to false
                else -> R.string.setting_permissions_pill_configured to false
            }
            ConnectorChildRow(
                title = server.commonOptions.name.ifBlank { server.id.toString().take(8) },
                subtitle = null,
                pillText = stringResource(pillTextRes),
                prominent = prominent,
                onClick = onManage,
            )
        }
    }
}

@Composable
private fun WebMountConnectorCard(
    enabled: Boolean,
    sites: List<UserSite>,
    onManage: () -> Unit,
) {
    PermissionsGroupedCard {
        ConnectorHeaderRow(
            icon = Lucide.Globe,
            title = stringResource(R.string.setting_permissions_connector_webmount_title),
            subtitle = if (sites.isEmpty()) {
                stringResource(R.string.setting_permissions_connector_webmount_empty)
            } else {
                stringResource(R.string.setting_permissions_connector_webmount_count, sites.size)
            },
            onManage = onManage,
        )
        sites.forEach { site ->
            PermissionsInsetDivider()
            val host = remember(site.homepageUrl) {
                runCatching { URI(site.homepageUrl).host }.getOrNull()?.takeIf { it.isNotBlank() }
                    ?: site.homepageUrl
            }
            ConnectorChildRow(
                title = site.displayName.ifBlank { host },
                subtitle = host,
                pillText = stringResource(
                    if (enabled) R.string.setting_permissions_pill_configured
                    else R.string.setting_permissions_pill_disabled,
                ),
                prominent = false,
                onClick = onManage,
            )
        }
    }
}

@Composable
private fun SshConnectorCard(
    state: SshProfilesState,
    onManage: () -> Unit,
) {
    val profiles = state.profiles
    PermissionsGroupedCard {
        ConnectorHeaderRow(
            icon = Lucide.Terminal,
            title = stringResource(R.string.setting_permissions_connector_ssh_title),
            subtitle = if (profiles.isEmpty()) {
                stringResource(R.string.setting_permissions_connector_ssh_empty)
            } else {
                stringResource(R.string.setting_permissions_connector_ssh_count, profiles.size)
            },
            onManage = onManage,
        )
        profiles.forEach { profile ->
            PermissionsInsetDivider()
            val endpoint = buildString {
                if (profile.username.isNotBlank()) {
                    append(profile.username)
                    append('@')
                }
                append(profile.host)
                if (profile.port != 22) {
                    append(':')
                    append(profile.port)
                }
            }
            val isDefault = profile.id == state.defaultProfileId
            ConnectorChildRow(
                title = profile.name.ifBlank { profile.host },
                subtitle = endpoint,
                pillText = stringResource(
                    if (isDefault) R.string.setting_permissions_pill_default
                    else R.string.setting_permissions_pill_configured,
                ),
                prominent = isDefault,
                onClick = onManage,
            )
        }
    }
}

@Composable
private fun ConnectorHeaderRow(
    icon: ImageVector,
    title: String,
    subtitle: String,
    onManage: () -> Unit,
) {
    val workspace = workspaceColors()
    val type = LocalAmberType.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 64.dp)
            .clickable(role = Role.Button, onClick = onManage)
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        CapabilityIconTile(icon = icon)
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Text(
                text = title,
                style = type.body.copy(fontSize = 15.sp, fontWeight = FontWeight.SemiBold),
                color = workspace.ink,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = subtitle,
                style = type.secondary.copy(fontSize = 12.5.sp, lineHeight = 17.sp),
                color = workspace.muted,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
        StatusCapsule(
            text = stringResource(R.string.setting_permissions_pill_manage),
            prominent = true,
            onClick = onManage,
        )
    }
}

@Composable
private fun ConnectorChildRow(
    title: String,
    subtitle: String?,
    pillText: String,
    prominent: Boolean,
    onClick: () -> Unit,
) {
    val workspace = workspaceColors()
    val type = LocalAmberType.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 52.dp)
            .clickable(role = Role.Button, onClick = onClick)
            .padding(start = 66.dp, end = 16.dp, top = 10.dp, bottom = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Text(
                text = title,
                style = type.body.copy(fontSize = 14.5.sp, fontWeight = FontWeight.Medium),
                color = workspace.ink,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (!subtitle.isNullOrBlank()) {
                Text(
                    text = subtitle,
                    style = type.meta.copy(fontSize = 12.sp),
                    color = workspace.muted,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        StatusCapsule(text = pillText, prominent = prominent)
        Icon(
            imageVector = Lucide.ChevronRight,
            contentDescription = null,
            modifier = Modifier.size(16.dp),
            tint = workspace.muted,
        )
    }
}

@Composable
private fun NavigationSummaryRow(
    icon: ImageVector,
    title: String,
    subtitle: String,
    onClick: () -> Unit,
) {
    val workspace = workspaceColors()
    val type = LocalAmberType.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 60.dp)
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        CapabilityIconTile(icon = icon)
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Text(
                text = title,
                style = type.body.copy(fontSize = 15.sp, fontWeight = FontWeight.Medium),
                color = workspace.ink,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = subtitle,
                style = type.secondary.copy(fontSize = 12.5.sp, lineHeight = 17.sp),
                color = workspace.muted,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Icon(
            imageVector = Lucide.ChevronRight,
            contentDescription = null,
            modifier = Modifier.size(16.dp),
            tint = workspace.muted,
        )
    }
}

@Composable
private fun PermissionsGroupedCard(
    content: @Composable () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val workspace = workspaceColors()
    val radius = LocalThemeDesign.current?.components?.cardRadius?.toFloat()?.dp ?: 18.dp
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(radius),
        color = workspace.paper,
        contentColor = colors.onSurface,
        border = BorderStroke(1.dp, workspace.hairline),
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            content()
        }
    }
}

@Composable
private fun PermissionsInsetDivider() {
    HorizontalDivider(
        modifier = Modifier.padding(start = 66.dp, end = 16.dp),
        thickness = 0.5.dp,
        color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.08f),
    )
}

@Composable
private fun CapabilityIconTile(icon: ImageVector) {
    val colors = MaterialTheme.colorScheme
    val tokens = LocalAmberTokens.current
    val container = colors.primaryContainer
    val tint = when {
        themeContrast(colors.primary.toArgb(), container.toArgb()) >= 3.0 -> colors.primary
        themeContrast(tokens.accentLabel.toArgb(), container.toArgb()) >= 3.0 -> tokens.accentLabel
        else -> colors.onSurface
    }
    Box(
        modifier = Modifier
            .size(38.dp)
            .clip(RoundedCornerShape(10.dp))
            .background(container),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            modifier = Modifier.size(19.dp),
            tint = tint,
        )
    }
}

@Composable
private fun StatusCapsule(
    text: String,
    prominent: Boolean,
    onClick: (() -> Unit)? = null,
) {
    val colors = MaterialTheme.colorScheme
    val workspace = workspaceColors()
    val tokens = LocalAmberTokens.current
    val container = if (prominent) colors.primaryContainer else workspace.row
    val contentColor = if (prominent) {
        when {
            themeContrast(colors.primary.toArgb(), container.toArgb()) >= 3.0 -> colors.primary
            themeContrast(tokens.accentLabel.toArgb(), container.toArgb()) >= 3.0 -> tokens.accentLabel
            else -> colors.onSurface
        }
    } else {
        workspace.muted
    }
    Surface(
        shape = CircleShape,
        color = container,
        contentColor = contentColor,
        modifier = if (onClick != null) {
            Modifier
                .clip(CircleShape)
                .clickable(role = Role.Button, onClick = onClick)
        } else {
            Modifier
        },
    ) {
        Text(
            text = text,
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
            style = LocalAmberType.current.secondary.copy(
                fontSize = 12.5.sp,
                fontWeight = if (prominent) FontWeight.SemiBold else FontWeight.Medium,
            ),
            maxLines = 1,
        )
    }
}

private fun buildDeviceCapabilityRows(
    snapshot: DevicePermissionSnapshot,
    onRequestRuntime: (Array<out String>) -> Unit,
    onOpenSpecial: (String) -> Unit,
    onRequestScreenCapture: () -> Unit,
    onShizukuAction: () -> Unit,
    onOpenHealth: () -> Unit,
): List<DeviceCapabilityRowModel> {
    fun brokerStatus(id: String): AgentPermissionStatus =
        snapshot.brokerStatuses[id] ?: AgentPermissionStatus.Denied

    fun runtimeState(vararg ids: String): DeviceCapabilityPillState {
        val statuses = ids.map(::brokerStatus)
        return when {
            statuses.all { it == AgentPermissionStatus.Unsupported } -> DeviceCapabilityPillState.UNSUPPORTED
            statuses.all { it == AgentPermissionStatus.Granted || it == AgentPermissionStatus.Unsupported } ->
                DeviceCapabilityPillState.ALLOWED
            else -> DeviceCapabilityPillState.ALLOW_RUNTIME
        }
    }

    fun specialState(vararg ids: String): DeviceCapabilityPillState {
        val statuses = ids.map(::brokerStatus)
        return when {
            statuses.all { it == AgentPermissionStatus.Unsupported } -> DeviceCapabilityPillState.UNSUPPORTED
            statuses.all { it == AgentPermissionStatus.Granted || it == AgentPermissionStatus.Unsupported } ->
                DeviceCapabilityPillState.ALLOWED
            else -> DeviceCapabilityPillState.OPEN_SETTINGS
        }
    }

    val shizukuState = if (snapshot.shizukuAuthorized) DeviceCapabilityPillState.ALLOWED else DeviceCapabilityPillState.OPEN_SETTINGS

    val healthState = when (snapshot.healthState) {
        HealthAdapterState.READY -> DeviceCapabilityPillState.ALLOWED
        HealthAdapterState.UNSUPPORTED, HealthAdapterState.SERVICE_UNAVAILABLE,
        -> DeviceCapabilityPillState.UNSUPPORTED
        else -> DeviceCapabilityPillState.OPEN_SETTINGS
    }

    val backgroundIds = arrayOf("battery_optimization", "exact_alarm")
    val firstUnmetBackground = backgroundIds.firstOrNull { brokerStatus(it) == AgentPermissionStatus.SpecialNeeded }
        ?: "battery_optimization"

    return listOf(
        DeviceCapabilityRowModel(
            id = "accessibility_service",
            titleRes = R.string.setting_permissions_item_accessibility_title,
            descRes = R.string.setting_permissions_item_accessibility_desc,
            icon = Lucide.Smartphone,
            pillState = specialState("accessibility_service"),
            onAction = { onOpenSpecial("accessibility_service") },
        ),
        DeviceCapabilityRowModel(
            id = "overlay",
            titleRes = R.string.setting_permissions_item_overlay_title,
            descRes = R.string.setting_permissions_item_overlay_desc,
            icon = Lucide.AppWindow,
            pillState = specialState("overlay"),
            onAction = { onOpenSpecial("overlay") },
        ),
        DeviceCapabilityRowModel(
            id = "screen_capture",
            titleRes = R.string.setting_permissions_item_screen_capture_title,
            descRes = R.string.setting_permissions_item_screen_capture_desc,
            icon = Lucide.Camera,
            pillState = if (snapshot.screenCaptureActive) {
                DeviceCapabilityPillState.ALLOWED
            } else {
                DeviceCapabilityPillState.OPEN_SETTINGS
            },
            onAction = onRequestScreenCapture,
        ),
        DeviceCapabilityRowModel(
            id = "shizuku",
            titleRes = R.string.setting_permissions_item_shizuku_title,
            descRes = R.string.setting_permissions_item_shizuku_desc,
            icon = Lucide.MonitorSmartphone,
            pillState = shizukuState,
            onAction = onShizukuAction,
        ),
        DeviceCapabilityRowModel(
            id = "notification_access",
            titleRes = R.string.setting_permissions_item_notifications_title,
            descRes = R.string.setting_permissions_item_notifications_desc,
            icon = Lucide.Bell,
            pillState = specialState("notification_access"),
            onAction = { onOpenSpecial("notification_access") },
        ),
        DeviceCapabilityRowModel(
            id = "calendar",
            titleRes = R.string.setting_permissions_item_calendar_title,
            descRes = R.string.setting_permissions_item_calendar_desc,
            icon = Lucide.Calendar,
            pillState = runtimeState("calendar_read", "calendar_write"),
            onAction = { onRequestRuntime(arrayOf("calendar_read", "calendar_write")) },
        ),
        DeviceCapabilityRowModel(
            id = "location_current",
            titleRes = R.string.setting_permissions_item_location_title,
            descRes = R.string.setting_permissions_item_location_desc,
            icon = Lucide.MapPin,
            pillState = runtimeState("location_current"),
            onAction = { onRequestRuntime(arrayOf("location_current")) },
        ),
        DeviceCapabilityRowModel(
            id = "contacts",
            titleRes = R.string.setting_permissions_item_contacts_title,
            descRes = R.string.setting_permissions_item_contacts_desc,
            icon = Lucide.Users,
            pillState = runtimeState("contacts_read", "contacts_write"),
            onAction = { onRequestRuntime(arrayOf("contacts_read", "contacts_write")) },
        ),
        DeviceCapabilityRowModel(
            id = "sms",
            titleRes = R.string.setting_permissions_item_sms_title,
            descRes = R.string.setting_permissions_item_sms_desc,
            icon = Lucide.MessageSquare,
            pillState = runtimeState("sms_read", "sms_send"),
            onAction = { onRequestRuntime(arrayOf("sms_read", "sms_send")) },
        ),
        DeviceCapabilityRowModel(
            id = "phone",
            titleRes = R.string.setting_permissions_item_phone_title,
            descRes = R.string.setting_permissions_item_phone_desc,
            icon = Lucide.Phone,
            pillState = runtimeState("call_log_read", "call_phone"),
            onAction = { onRequestRuntime(arrayOf("call_log_read", "call_phone")) },
        ),
        DeviceCapabilityRowModel(
            id = "audio_record",
            titleRes = R.string.setting_permissions_item_microphone_title,
            descRes = R.string.setting_permissions_item_microphone_desc,
            icon = Lucide.Mic,
            pillState = runtimeState("audio_record"),
            onAction = { onRequestRuntime(arrayOf("audio_record")) },
        ),
        DeviceCapabilityRowModel(
            id = "media",
            titleRes = R.string.setting_permissions_item_media_title,
            descRes = R.string.setting_permissions_item_media_desc,
            icon = Lucide.Images,
            pillState = runtimeState("media_images", "media_video", "media_audio"),
            onAction = { onRequestRuntime(arrayOf("media_images", "media_video", "media_audio")) },
        ),
        DeviceCapabilityRowModel(
            id = "health",
            titleRes = R.string.setting_permissions_item_health_title,
            descRes = R.string.setting_permissions_item_health_desc,
            icon = Lucide.Heart,
            pillState = healthState,
            onAction = onOpenHealth,
        ),
        DeviceCapabilityRowModel(
            id = "background",
            titleRes = R.string.setting_permissions_item_background_title,
            descRes = R.string.setting_permissions_item_background_desc,
            icon = Lucide.AlarmClock,
            pillState = specialState(*backgroundIds),
            onAction = { onOpenSpecial(firstUnmetBackground) },
        ),
        DeviceCapabilityRowModel(
            id = "manage_all_files",
            titleRes = R.string.setting_permissions_item_files_title,
            descRes = R.string.setting_permissions_item_files_desc,
            icon = Lucide.FolderOpen,
            pillState = specialState("manage_all_files"),
            onAction = { onOpenSpecial("manage_all_files") },
        ),
        DeviceCapabilityRowModel(
            id = "usage_access",
            titleRes = R.string.setting_permissions_item_usage_title,
            descRes = R.string.setting_permissions_item_usage_desc,
            icon = Lucide.ChartColumn,
            pillState = specialState("usage_access"),
            onAction = { onOpenSpecial("usage_access") },
        ),
    )
}

private fun launchSettingsIntent(context: Context, intent: Intent) {
    try {
        context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    } catch (_: ActivityNotFoundException) {
        showSettingsLaunchFailure(context)
    } catch (_: SecurityException) {
        showSettingsLaunchFailure(context)
    }
}

private fun showSettingsLaunchFailure(context: Context) {
    Toast.makeText(context, R.string.setting_system_access_open_failed, Toast.LENGTH_SHORT).show()
}
