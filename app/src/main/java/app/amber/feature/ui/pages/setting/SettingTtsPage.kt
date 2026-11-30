package app.amber.feature.ui.pages.setting

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.amber.ai.provider.providers.openai.OpenAIChatGptSiwcAuthStore
import app.amber.ai.provider.providers.openai.OpenAICodexAuthStore
import app.amber.ai.provider.providers.openai.OpenAICodexOAuthClient
import app.amber.core.settings.prefs.SettingsAggregator
import app.amber.core.utils.openUrl
import app.amber.core.utils.plus
import app.amber.core.utils.writeClipboardText
import app.amber.feature.ui.components.ds.amberCanvas
import app.amber.feature.ui.components.nav.BackButton
import app.amber.feature.ui.components.ui.WorkspaceStatusPill
import app.amber.feature.ui.components.ui.WorkspaceTone
import app.amber.feature.ui.components.ui.WorkspaceTopBar
import app.amber.feature.ui.components.ui.workspaceColors
import app.amber.feature.ui.context.LocalToaster
import app.amber.feature.ui.theme.LocalAmberType
import app.amber.feature.voice.AmberTtsPlayer
import app.amber.feature.voice.CODEX_VOICE_AUTH_SLOT_ID
import app.amber.feature.voice.CodexRealtimeVoice
import app.amber.feature.voice.CodexVoiceAccountResolver
import app.amber.feature.voice.CodexVoiceAccountSummary
import app.amber.feature.voice.OpenAICompatibleProviderSummary
import app.amber.feature.voice.TtsEngineProfile
import app.amber.feature.voice.TtsProviderKind
import app.amber.feature.voice.VoiceAsrMode
import app.amber.feature.voice.VoiceCallEngineMode
import app.amber.feature.voice.VoiceCallInterruptMode
import app.amber.feature.voice.VoiceSettingsStore
import com.composables.icons.lucide.AudioLines
import com.composables.icons.lucide.Check
import com.composables.icons.lucide.ChevronRight
import com.composables.icons.lucide.KeyRound
import com.composables.icons.lucide.Lucide
import com.composables.icons.lucide.Pencil
import com.composables.icons.lucide.Plus
import com.composables.icons.lucide.Trash2
import com.composables.icons.lucide.Volume2
import com.composables.icons.lucide.VolumeX
import com.dokar.sonner.ToastType
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import org.koin.compose.koinInject
import java.util.UUID

/**
 * 语音与朗读设置页（对齐 iOS TTSSettingsView）：
 * - 顶部「通话模式」分区（全能模式 / ChatGPT 极速语音 + 独立 `__amber_codex_voice__` 登录弹窗）
 * - 当前激活引擎（系统语音 + 语速）
 * - 试听当前引擎（走统一流式 [AmberTtsPlayer]，云端失败无感降级系统语音）
 * - 云端流式 TTS 引擎管理（OpenAI 兼容 / MiniMax Speech / CosyVoice，API Key 仅存 SecretStore）
 * - 通话偏好（打断策略 / 识别方式 / 实时字幕）
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingTtsPage() {
    val context = LocalContext.current
    val toaster = LocalToaster.current
    val scope = rememberCoroutineScope()
    val colors = workspaceColors()
    val scrollBehavior = TopAppBarDefaults.exitUntilCollapsedScrollBehavior()

    val settingsStore: SettingsAggregator = koinInject()
    val voiceSettingsStore: VoiceSettingsStore = koinInject()
    val ttsPlayer: AmberTtsPlayer = koinInject()
    val okHttpClient: OkHttpClient = koinInject()

    val appSettings by settingsStore.settingsFlow.collectAsStateWithLifecycle()
    val voiceSettings by voiceSettingsStore.settings.collectAsStateWithLifecycle()
    val playbackState by ttsPlayer.state.collectAsStateWithLifecycle()

    val codexAuthStore = remember(context) { OpenAICodexAuthStore(context) }
    val siwcAuthStore = remember(context) { OpenAIChatGptSiwcAuthStore(context) }

    var signedInCodexAccount by remember { mutableStateOf<CodexVoiceAccountSummary?>(null) }
    var signedInSiwcEmail by remember { mutableStateOf<String?>(null) }
    var authRefreshNonce by remember { mutableStateOf(0) }
    var showCodexVoiceLoginSheet by remember { mutableStateOf(false) }
    var editingProfile by remember { mutableStateOf<TtsEngineProfile?>(null) }
    var creatingProfile by remember { mutableStateOf(false) }
    var showVoiceMenu by remember { mutableStateOf(false) }

    LaunchedEffect(appSettings.providers, authRefreshNonce) {
        val (codex, siwc) = withContext(Dispatchers.IO) {
            CodexVoiceAccountResolver.resolveSignedInCodexAccount(appSettings.providers, codexAuthStore) to
                CodexVoiceAccountResolver.resolveSignedInSiwcEmail(appSettings.providers, siwcAuthStore)
        }
        signedInCodexAccount = codex
        signedInSiwcEmail = siwc
    }

    DisposableEffect(Unit) {
        onDispose { ttsPlayer.stop() }
    }

    val activeProfile = remember(voiceSettings) { voiceSettingsStore.activeTtsProfile() }
    val openAIProviders = remember(appSettings.providers) {
        voiceSettingsStore.availableOpenAICompatibleProviders(appSettings.providers)
    }
    val speeds = remember { listOf(0.5 to "0.5×", 1.0 to "1×", 1.25 to "1.25×", 1.5 to "1.5×", 2.0 to "2×") }
    val selectedSpeedIdx = remember(voiceSettings.systemSpeechSpeed) {
        speeds.indices.minByOrNull { kotlin.math.abs(speeds[it].first - voiceSettings.systemSpeechSpeed) } ?: 1
    }

    Scaffold(
        topBar = {
            WorkspaceTopBar(
                title = "语音与朗读",
                navigationIcon = { BackButton() },
                actions = {
                    IconButton(onClick = { creatingProfile = true }) {
                        Icon(
                            imageVector = Lucide.Plus,
                            contentDescription = "新增云端语音引擎",
                            tint = colors.ink,
                        )
                    }
                },
                scrollBehavior = scrollBehavior,
            )
        },
        modifier = Modifier
            .nestedScroll(scrollBehavior.nestedScrollConnection)
            .amberCanvas(),
        containerColor = Color.Transparent,
    ) { padding ->
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = padding + PaddingValues(horizontal = SettingPageHorizontalInset, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            // Intro
            item {
                Surface(
                    shape = RoundedCornerShape(14.dp),
                    color = colors.paper,
                    border = BorderStroke(1.dp, colors.hairline),
                ) {
                    Text(
                        text = "统一管理聊天朗读与「给 Agent 打电话」的语音引擎。云端 TTS 异常或离线时会自动无感降级到系统语音，API Key 仅保存在本机加密存储。",
                        modifier = Modifier.padding(14.dp),
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.muted,
                    )
                }
            }

            // Section 1: 通话模式
            item {
                val isCodexSelected = voiceSettings.callEngineMode == VoiceCallEngineMode.CODEX_REALTIME
                val codexAccount = signedInCodexAccount
                SettingCardGroup(title = "通话模式") {
                    item(
                        modifier = Modifier.clickable {
                            voiceSettingsStore.update { it.copy(callEngineMode = VoiceCallEngineMode.CASCADED) }
                        },
                        headlineContent = { Text(VoiceCallEngineMode.CASCADED.title) },
                        supportingContent = {
                            Text("兼容任意已配置模型与下方流式 TTS，直接沿用当前对话与完整工具链")
                        },
                        trailingContent = {
                            if (!isCodexSelected) {
                                WorkspaceStatusPill(text = "使用中", tone = WorkspaceTone.Success)
                            }
                        },
                    )

                    item(
                        modifier = Modifier.clickable {
                            voiceSettingsStore.update { it.copy(callEngineMode = VoiceCallEngineMode.CODEX_REALTIME) }
                        },
                        headlineContent = {
                            Text(
                                text = VoiceCallEngineMode.CODEX_REALTIME.title,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        },
                        supportingContent = {
                            Text(
                                codexAccount?.let {
                                    "已连接（${it.displayLabel}）· WebRTC 直连 gpt-live-1.1-codex，低延迟全双工，遇工具自动委派 Amber 主脑"
                                } ?: "WebRTC 直连 gpt-live-1.1-codex，低延迟全双工；在下方授权 ChatGPT 语音通道即可使用"
                            )
                        },
                        trailingContent = {
                            WorkspaceStatusPill(
                                text = when {
                                    isCodexSelected -> "使用中"
                                    codexAccount != null -> "已就绪"
                                    else -> "未登录"
                                },
                                tone = when {
                                    isCodexSelected && codexAccount != null -> WorkspaceTone.Success
                                    codexAccount != null -> WorkspaceTone.Neutral
                                    else -> WorkspaceTone.Warning
                                },
                            )
                        },
                    )

                    if (isCodexSelected || codexAccount != null) {
                        item(
                            modifier = Modifier.clickable { showVoiceMenu = true },
                            headlineContent = { Text("ChatGPT 极速音色") },
                            supportingContent = { Text(voiceSettings.codexRealtimeVoice.displayName) },
                            trailingContent = {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Icon(Lucide.ChevronRight, contentDescription = null, modifier = Modifier.size(16.dp), tint = colors.muted)
                                    DropdownMenu(
                                        expanded = showVoiceMenu,
                                        onDismissRequest = { showVoiceMenu = false },
                                    ) {
                                        CodexRealtimeVoice.entries.forEach { voice ->
                                            DropdownMenuItem(
                                                text = { Text(voice.displayName) },
                                                trailingIcon = if (voice == voiceSettings.codexRealtimeVoice) {
                                                    { Icon(Lucide.Check, contentDescription = null, modifier = Modifier.size(16.dp)) }
                                                } else null,
                                                onClick = {
                                                    showVoiceMenu = false
                                                    voiceSettingsStore.update { it.copy(codexRealtimeVoice = voice) }
                                                },
                                            )
                                        }
                                    }
                                }
                            },
                        )
                    }

                    if (codexAccount == null) {
                        item(
                            modifier = Modifier.clickable { showCodexVoiceLoginSheet = true },
                            leadingContent = { SettingTileIcon(Lucide.KeyRound) },
                            headlineContent = {
                                Text(
                                    text = "登录 ChatGPT 语音通道 (Codex)",
                                    color = MaterialTheme.colorScheme.primary,
                                    fontWeight = FontWeight.SemiBold,
                                )
                            },
                            trailingContent = {
                                Icon(Lucide.ChevronRight, contentDescription = null, modifier = Modifier.size(16.dp), tint = colors.muted)
                            },
                        )
                    } else if (codexAccount.isDedicatedVoiceSlot) {
                        item(
                            modifier = Modifier.clickable { showCodexVoiceLoginSheet = true },
                            leadingContent = { SettingTileIcon(Lucide.KeyRound) },
                            headlineContent = { Text("管理语音账号") },
                            supportingContent = { Text(codexAccount.displayLabel, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                            trailingContent = {
                                Icon(Lucide.ChevronRight, contentDescription = null, modifier = Modifier.size(16.dp), tint = colors.muted)
                            },
                        )
                    }
                }

                if (isCodexSelected && codexAccount == null) {
                    val noteText = if (!signedInSiwcEmail.isNullOrBlank()) {
                        "已检测到官方 SIWC 聊天登录（$signedInSiwcEmail），极速语音走 Codex 实时通道，点上方按钮单独授权即可（不影响现有 SIWC 聊天）。"
                    } else {
                        "尚未授权 Codex 语音通道；点上方按钮登录或随时切回全能模式。"
                    }
                    Text(
                        text = noteText,
                        style = MaterialTheme.typography.bodySmall,
                        color = if (!signedInSiwcEmail.isNullOrBlank()) Color(0xFFD97706) else colors.red,
                        modifier = Modifier.padding(horizontal = 4.dp, vertical = 6.dp),
                    )
                }
            }

            // Section 2: 当前激活引擎
            item {
                val isSystemActive = activeProfile.provider == TtsProviderKind.SYSTEM
                SettingCardGroup(title = "当前激活引擎") {
                    item(
                        modifier = Modifier.clickable {
                            voiceSettingsStore.selectActiveTtsProfile(TtsEngineProfile.SYSTEM_PROFILE_ID)
                        },
                        headlineContent = { Text("系统语音（离线兜底）") },
                        supportingContent = { Text("Android TextToSpeech · 零延迟零费用") },
                        trailingContent = {
                            if (isSystemActive) {
                                WorkspaceStatusPill(text = "使用中", tone = WorkspaceTone.Success)
                            }
                        },
                    )
                    item(
                        headlineContent = { Text("系统语速") },
                        supportingContent = { Text("调整本机朗读倍率") },
                        trailingContent = {
                            SettingSegmentedChoice(
                                options = speeds.indices.toList(),
                                selected = selectedSpeedIdx,
                                onSelected = { idx -> voiceSettingsStore.setSystemSpeechSpeed(speeds[idx].first) },
                                equalWeight = false,
                                label = { idx ->
                                    Text(speeds[idx].second, style = LocalAmberType.current.meta)
                                },
                            )
                        },
                    )
                }
            }

            // Section 3: 试听当前引擎
            item {
                val engineLabel = if (activeProfile.provider == TtsProviderKind.SYSTEM) {
                    "系统语音"
                } else {
                    "${activeProfile.name} · ${activeProfile.model.ifBlank { activeProfile.provider.defaultModel }}"
                }
                SettingCardGroup(title = "试听当前引擎") {
                    rawItem {
                        Button(
                            onClick = {
                                if (playbackState.isSpeaking) {
                                    ttsPlayer.stop()
                                } else {
                                    val profile = voiceSettingsStore.activeTtsProfile()
                                    val key = voiceSettingsStore.resolvedTtsApiKey(profile, appSettings.providers)
                                    val baseUrl = voiceSettingsStore.resolvedTtsBaseUrl(profile, appSettings.providers)
                                    ttsPlayer.speak(
                                        text = "你好，这是 Amber 的语音试听。现在聊天朗读和语音通话都会使用这套流式引擎。",
                                        profile = profile,
                                        apiKey = key,
                                        baseUrl = baseUrl,
                                    )
                                }
                            },
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Icon(
                                imageVector = if (playbackState.isSpeaking) Lucide.VolumeX else Lucide.Volume2,
                                contentDescription = null,
                                modifier = Modifier.size(18.dp),
                            )
                            Spacer(Modifier.size(8.dp))
                            Text(if (playbackState.isSpeaking) "停止试听（$engineLabel）" else "试听：$engineLabel")
                        }
                    }
                }
                val notice = playbackState.fallbackNotice ?: playbackState.lastError
                if (!notice.isNullOrBlank()) {
                    Text(
                        text = notice,
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.red,
                        modifier = Modifier.padding(horizontal = 4.dp, vertical = 4.dp),
                    )
                }
            }

            // Section 4: 云端流式 TTS
            item {
                SettingCardGroup(
                    title = "云端流式 TTS",
                    headerTrailing = {
                        TextButton(onClick = { creatingProfile = true }) {
                            Text("添加")
                        }
                    },
                ) {
                    if (voiceSettings.profiles.isEmpty()) {
                        item(
                            modifier = Modifier.clickable { creatingProfile = true },
                            leadingContent = { SettingTileIcon(Lucide.AudioLines) },
                            headlineContent = { Text("添加云端语音引擎") },
                            supportingContent = {
                                Text("支持 OpenAI 兼容（可复用聊天 Key）、MiniMax Speech 与 CosyVoice")
                            },
                            trailingContent = {
                                Icon(Lucide.ChevronRight, contentDescription = null, modifier = Modifier.size(16.dp), tint = colors.muted)
                            },
                        )
                    } else {
                        voiceSettings.profiles.forEach { profile ->
                            val isSelected = voiceSettings.activeTtsProfileId == profile.id
                            val hasKey = voiceSettingsStore.hasStoredTtsApiKey(profile, appSettings.providers)
                            item(
                                modifier = Modifier.clickable {
                                    voiceSettingsStore.selectActiveTtsProfile(profile.id)
                                },
                                headlineContent = {
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    ) {
                                        Text(profile.name.ifBlank { profile.provider.displayName })
                                        if (isSelected) {
                                            WorkspaceStatusPill(text = "使用中", tone = WorkspaceTone.Success)
                                        }
                                    }
                                },
                                supportingContent = {
                                    val keyNote = if (hasKey) "Key 已就绪" else "未配置 Key（将降级系统语音）"
                                    Text("${profile.provider.displayName} · ${profile.model.ifBlank { profile.provider.defaultModel }} · $keyNote")
                                },
                                trailingContent = {
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        IconButton(onClick = { editingProfile = profile }) {
                                            Icon(Lucide.Pencil, contentDescription = "编辑", modifier = Modifier.size(16.dp))
                                        }
                                        IconButton(onClick = { voiceSettingsStore.deleteTtsProfile(profile.id) }) {
                                            Icon(Lucide.Trash2, contentDescription = "删除", modifier = Modifier.size(16.dp), tint = colors.red)
                                        }
                                    }
                                },
                            )
                        }
                    }
                }
            }

            // Section 5: 通话偏好
            item {
                val interruptOptions = VoiceCallInterruptMode.entries
                val asrOptions = VoiceAsrMode.entries
                SettingCardGroup(title = "通话偏好") {
                    item(
                        headlineContent = { Text("打断策略") },
                        supportingContent = { Text(voiceSettings.callInterruptMode.detail) },
                        trailingContent = {
                            SettingSegmentedChoice(
                                options = interruptOptions,
                                selected = voiceSettings.callInterruptMode,
                                onSelected = { mode ->
                                    voiceSettingsStore.update { it.copy(callInterruptMode = mode) }
                                },
                                equalWeight = false,
                                label = { mode ->
                                    val short = when (mode) {
                                        VoiceCallInterruptMode.AUTO -> "自动"
                                        VoiceCallInterruptMode.HEADPHONES_ONLY -> "仅耳机"
                                        VoiceCallInterruptMode.PUSH_TO_TALK -> "点按"
                                    }
                                    Text(short, style = LocalAmberType.current.meta)
                                },
                            )
                        },
                    )
                    item(
                        headlineContent = { Text("语音识别") },
                        supportingContent = { Text(voiceSettings.asrMode.detail) },
                        trailingContent = {
                            SettingSegmentedChoice(
                                options = asrOptions,
                                selected = voiceSettings.asrMode,
                                onSelected = { mode ->
                                    voiceSettingsStore.update { it.copy(asrMode = mode) }
                                },
                                equalWeight = false,
                                label = { mode ->
                                    val short = when (mode) {
                                        VoiceAsrMode.ON_DEVICE_PREFERRED -> "系统"
                                        VoiceAsrMode.CLOUD_OPENAI -> "云端"
                                    }
                                    Text(short, style = LocalAmberType.current.meta)
                                },
                            )
                        },
                    )
                    item(
                        headlineContent = { Text("通话时显示实时字幕") },
                        supportingContent = { Text("在 TalkBar 上方显示你说的话与 Agent 实时播报文字") },
                        trailingContent = {
                            Switch(
                                checked = voiceSettings.showLiveTranscriptInCall,
                                onCheckedChange = { enabled ->
                                    voiceSettingsStore.update { it.copy(showLiveTranscriptInCall = enabled) }
                                },
                            )
                        },
                    )
                }
            }
        }
    }

    if (showCodexVoiceLoginSheet) {
        CodexVoiceLoginSheet(
            okHttpClient = okHttpClient,
            authStore = codexAuthStore,
            onDismiss = {
                showCodexVoiceLoginSheet = false
                authRefreshNonce += 1
            },
            onAuthChanged = { authRefreshNonce += 1 },
        )
    }

    if (creatingProfile || editingProfile != null) {
        TtsEngineEditorSheet(
            initialProfile = editingProfile,
            openAIProviders = openAIProviders,
            onDismiss = {
                creatingProfile = false
                editingProfile = null
            },
            onSave = { profile, apiKey ->
                val saved = voiceSettingsStore.upsertTtsProfile(
                    profile = profile,
                    apiKey = apiKey,
                    activate = creatingProfile,
                    providers = appSettings.providers,
                )
                if (saved == null) {
                    toaster.show("请确认所选服务商或 API Key 有效", type = ToastType.Error)
                } else {
                    creatingProfile = false
                    editingProfile = null
                    toaster.show("已保存语音引擎：${saved.name}", type = ToastType.Success)
                }
            },
        )
    }
}

/**
 * Dedicated Codex voice channel login sheet (`__amber_codex_voice__`),
 * reusing [OpenAICodexOAuthClient] without interfering with any SIWC chat provider.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun CodexVoiceLoginSheet(
    okHttpClient: OkHttpClient,
    authStore: OpenAICodexAuthStore,
    onDismiss: () -> Unit,
    onAuthChanged: () -> Unit,
) {
    val context = LocalContext.current
    val toaster = LocalToaster.current
    val scope = rememberCoroutineScope()
    val colors = workspaceColors()
    val oauthClient = remember(okHttpClient, authStore) { OpenAICodexOAuthClient(okHttpClient, authStore) }

    var tokens by remember { mutableStateOf(authStore.get(CODEX_VOICE_AUTH_SLOT_ID)) }
    var busy by remember { mutableStateOf(false) }
    var deviceCode by remember { mutableStateOf<String?>(null) }
    var verificationUrl by remember { mutableStateOf<String?>(null) }
    var errorMessage by remember { mutableStateOf<String?>(null) }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp, vertical = 8.dp)
                .padding(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                text = "登录 ChatGPT 语音通道 (Codex)",
                style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
                color = colors.ink,
            )
            Text(
                text = "独立授权极速实时语音通道（WebRTC · gpt-live-1.1-codex），凭据保存在独立语音槽位，不影响你现有的官方 SIWC 或其他聊天服务商配置。",
                style = MaterialTheme.typography.bodySmall,
                color = colors.muted,
            )

            Surface(
                shape = RoundedCornerShape(12.dp),
                color = colors.paper,
                border = BorderStroke(1.dp, colors.hairline),
                modifier = Modifier.fillMaxWidth(),
            ) {
                val statusText = tokens?.let { t ->
                    val label = listOfNotNull(t.email, t.planType).filter { it.isNotBlank() }.joinToString(" · ")
                    if (label.isNotEmpty()) "已登录：$label" else "已登录 ChatGPT 语音通道"
                } ?: "尚未登录独立语音通道"
                Text(
                    text = statusText,
                    style = MaterialTheme.typography.bodyMedium,
                    color = colors.ink,
                    modifier = Modifier.padding(14.dp),
                )
            }

            if (deviceCode != null) {
                OutlinedTextField(
                    value = deviceCode.orEmpty(),
                    onValueChange = {},
                    readOnly = true,
                    label = { Text("设备验证码（已自动复制）") },
                    modifier = Modifier.fillMaxWidth(),
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                    OutlinedButton(
                        onClick = {
                            context.writeClipboardText(deviceCode.orEmpty())
                            toaster.show("已重新复制验证码", type = ToastType.Success)
                        },
                        modifier = Modifier.weight(1f),
                    ) { Text("复制验证码") }
                    OutlinedButton(
                        onClick = { verificationUrl?.let(context::openUrl) },
                        modifier = Modifier.weight(1f),
                    ) { Text("打开授权页") }
                }
            }

            if (!errorMessage.isNullOrBlank()) {
                Text(
                    text = errorMessage.orEmpty(),
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.red,
                )
            }

            Button(
                onClick = {
                    if (busy) return@Button
                    scope.launch {
                        busy = true
                        errorMessage = null
                        try {
                            val auth = withContext(Dispatchers.IO) { oauthClient.requestDeviceCode() }
                            deviceCode = auth.userCode
                            verificationUrl = auth.verificationUrl
                            context.writeClipboardText(auth.userCode)
                            context.openUrl(auth.verificationUrl)
                            toaster.show("已复制验证码 ${auth.userCode}，请在浏览器完成授权", type = ToastType.Info)
                            val result = withContext(Dispatchers.IO) {
                                oauthClient.pollDeviceCode(CODEX_VOICE_AUTH_SLOT_ID, auth)
                            }
                            tokens = result
                            deviceCode = null
                            verificationUrl = null
                            onAuthChanged()
                            toaster.show("ChatGPT 语音通道登录成功", type = ToastType.Success)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Throwable) {
                            errorMessage = e.message ?: "登录失败，请稍后重试"
                        } finally {
                            busy = false
                        }
                    }
                },
                enabled = !busy,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(if (busy) "等待浏览器完成授权…" else if (tokens == null) "开始登录 ChatGPT 语音通道" else "重新登录")
            }

            if (tokens != null) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                    OutlinedButton(
                        onClick = {
                            if (busy) return@OutlinedButton
                            scope.launch {
                                busy = true
                                errorMessage = null
                                try {
                                    val refreshed = withContext(Dispatchers.IO) {
                                        oauthClient.refresh(CODEX_VOICE_AUTH_SLOT_ID)
                                    }
                                    tokens = refreshed
                                    onAuthChanged()
                                    toaster.show("语音凭据已刷新", type = ToastType.Success)
                                } catch (e: CancellationException) {
                                    throw e
                                } catch (e: Throwable) {
                                    errorMessage = e.message ?: "刷新失败"
                                } finally {
                                    busy = false
                                }
                            }
                        },
                        enabled = !busy,
                        modifier = Modifier.weight(1f),
                    ) { Text("刷新凭据") }

                    OutlinedButton(
                        onClick = {
                            oauthClient.logout(CODEX_VOICE_AUTH_SLOT_ID)
                            tokens = null
                            deviceCode = null
                            verificationUrl = null
                            onAuthChanged()
                            toaster.show("已退出独立语音通道", type = ToastType.Info)
                        },
                        modifier = Modifier.weight(1f),
                    ) { Text("退出语音通道") }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun TtsEngineEditorSheet(
    initialProfile: TtsEngineProfile?,
    openAIProviders: List<OpenAICompatibleProviderSummary>,
    onDismiss: () -> Unit,
    onSave: (TtsEngineProfile, String?) -> Unit,
) {
    val cloudKinds = remember {
        listOf(TtsProviderKind.OPENAI_COMPATIBLE, TtsProviderKind.MINIMAX, TtsProviderKind.COSYVOICE)
    }
    var kind by remember(initialProfile) {
        mutableStateOf(initialProfile?.provider?.takeIf { it != TtsProviderKind.SYSTEM } ?: TtsProviderKind.OPENAI_COMPATIBLE)
    }
    var name by remember(initialProfile) { mutableStateOf(initialProfile?.name ?: kind.displayName) }
    var baseUrl by remember(initialProfile) { mutableStateOf(initialProfile?.baseUrl ?: kind.defaultBaseUrl) }
    var model by remember(initialProfile) { mutableStateOf(initialProfile?.model ?: kind.defaultModel) }
    var voiceId by remember(initialProfile) { mutableStateOf(initialProfile?.voiceId ?: kind.defaultVoiceId) }
    var groupId by remember(initialProfile) { mutableStateOf(initialProfile?.groupId.orEmpty()) }
    var instructions by remember(initialProfile) { mutableStateOf(initialProfile?.instructions.orEmpty()) }
    var apiKey by remember(initialProfile) { mutableStateOf("") }
    var linkedProviderId by remember(initialProfile) { mutableStateOf(initialProfile?.linkedChatProviderId) }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp, vertical = 8.dp)
                .padding(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                text = if (initialProfile == null) "新增云端语音引擎" else "编辑云端语音引擎",
                style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
            )

            SettingSegmentedChoice(
                options = cloudKinds,
                selected = kind,
                onSelected = { next ->
                    kind = next
                    if (initialProfile == null) {
                        name = next.displayName
                        baseUrl = next.defaultBaseUrl
                        model = next.defaultModel
                        voiceId = next.defaultVoiceId
                        linkedProviderId = null
                    }
                },
                label = { item ->
                    val short = when (item) {
                        TtsProviderKind.OPENAI_COMPATIBLE -> "OpenAI"
                        TtsProviderKind.MINIMAX -> "MiniMax"
                        TtsProviderKind.COSYVOICE -> "CosyVoice"
                        TtsProviderKind.SYSTEM -> "系统"
                    }
                    Text(short, style = LocalAmberType.current.meta)
                },
            )

            OutlinedTextField(
                value = name,
                onValueChange = { name = it },
                label = { Text("名称") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )

            if (kind == TtsProviderKind.OPENAI_COMPATIBLE && openAIProviders.isNotEmpty()) {
                Text("复用已有 OpenAI 兼容服务商（可选）", style = MaterialTheme.typography.labelMedium)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(
                        onClick = { linkedProviderId = null },
                    ) { Text(if (linkedProviderId == null) "✓ 自定义" else "自定义") }
                    openAIProviders.take(2).forEach { prov ->
                        OutlinedButton(
                            onClick = {
                                linkedProviderId = prov.id
                                baseUrl = prov.baseUrl
                                if (name.isBlank() || name == kind.displayName) {
                                    name = "${prov.name} TTS"
                                }
                            },
                        ) {
                            Text(if (linkedProviderId == prov.id) "✓ ${prov.name}" else prov.name, maxLines = 1)
                        }
                    }
                }
            }

            if (linkedProviderId == null) {
                OutlinedTextField(
                    value = baseUrl,
                    onValueChange = { baseUrl = it },
                    label = { Text("Base URL") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = apiKey,
                    onValueChange = { apiKey = it },
                    label = {
                        Text(if (initialProfile?.apiKeyRef != null) "API Key（留空保持现有加密凭据）" else "API Key")
                    },
                    visualTransformation = PasswordVisualTransformation(),
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
            }

            OutlinedTextField(
                value = model,
                onValueChange = { model = it },
                label = { Text("模型（如 ${kind.defaultModel}）") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )

            OutlinedTextField(
                value = voiceId,
                onValueChange = { voiceId = it },
                label = { Text("音色 ID（如 ${kind.defaultVoiceId}）") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )

            if (kind == TtsProviderKind.MINIMAX) {
                OutlinedTextField(
                    value = groupId,
                    onValueChange = { groupId = it },
                    label = { Text("GroupId（可选）") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
            }

            OutlinedTextField(
                value = instructions,
                onValueChange = { instructions = it },
                label = {
                    Text(if (kind == TtsProviderKind.MINIMAX) "情绪标签（可选，如 happy / neutral）" else "风格指令（可选，gpt-4o-mini-tts）")
                },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )

            Spacer(Modifier.height(4.dp))
            Button(
                onClick = {
                    val profile = TtsEngineProfile(
                        id = initialProfile?.id ?: UUID.randomUUID().toString(),
                        name = name.trim().ifEmpty { kind.displayName },
                        provider = kind,
                        baseUrl = baseUrl.trim(),
                        apiKeyRef = initialProfile?.apiKeyRef,
                        linkedChatProviderId = if (kind == TtsProviderKind.OPENAI_COMPATIBLE) linkedProviderId else null,
                        groupId = groupId.trim().takeIf { it.isNotEmpty() },
                        model = model.trim().ifEmpty { kind.defaultModel },
                        voiceId = voiceId.trim().ifEmpty { kind.defaultVoiceId },
                        speed = initialProfile?.speed ?: 1.0,
                        instructions = instructions.trim(),
                        streaming = true,
                    )
                    onSave(profile, apiKey.trim().takeIf { it.isNotEmpty() })
                },
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text("保存语音引擎")
            }
        }
    }
}
