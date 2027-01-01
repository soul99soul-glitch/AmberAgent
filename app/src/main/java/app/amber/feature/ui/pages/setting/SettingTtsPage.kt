package app.amber.feature.ui.pages.setting

import androidx.annotation.StringRes
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.BottomSheetDefaults
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.dropShadow
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.shadow.Shadow
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.DpOffset
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.amber.agent.R
import app.amber.ai.provider.providers.openai.OpenAIChatGptSiwcAuthStore
import app.amber.ai.provider.providers.openai.OpenAICodexAuthStore
import app.amber.ai.provider.providers.openai.OpenAICodexOAuthClient
import app.amber.core.infra.AppScope
import app.amber.core.settings.prefs.SettingsAggregator
import app.amber.core.utils.openUrl
import app.amber.core.utils.plus
import app.amber.core.utils.writeClipboardText
import app.amber.feature.ui.components.ds.amberCanvas
import app.amber.feature.ui.components.nav.BackButton
import app.amber.feature.ui.components.ui.Switch
import app.amber.feature.ui.components.ui.WorkspaceTopBar
import app.amber.feature.ui.components.ui.workspaceColors
import app.amber.feature.ui.context.LocalToaster
import app.amber.feature.ui.theme.LocalAmberTokens
import app.amber.feature.ui.theme.LocalAmberType
import app.amber.feature.ui.theme.LocalThemeDesign
import app.amber.feature.voice.AmberTtsPlayer
import app.amber.feature.voice.CODEX_VOICE_AUTH_SLOT_ID
import app.amber.feature.voice.CloudTtsClient
import app.amber.feature.voice.CodexRealtimeVoice
import app.amber.feature.voice.CodexVoiceAccountResolver
import app.amber.feature.voice.CodexVoiceAccountSummary
import app.amber.feature.voice.DashScopeVoiceOptions
import app.amber.feature.voice.withRealtimeOption
import app.amber.feature.voice.GeminiLiveCredentialResolver
import app.amber.feature.voice.GeminiLiveModel
import app.amber.feature.voice.GeminiLiveVoice
import app.amber.feature.voice.OpenAICompatibleProviderSummary
import app.amber.feature.voice.TtsEngineProfile
import app.amber.feature.voice.TtsProviderKind
import app.amber.feature.voice.QwenAudio4AsrProtocol
import app.amber.feature.voice.MediaAsrMode
import app.amber.feature.voice.VoiceAsrMode
import app.amber.feature.voice.VoiceCallEngineMode
import app.amber.feature.voice.VoiceCallInterruptMode
import app.amber.feature.voice.VoiceSettingsStore
import app.amber.feature.voice.canReuseKeyFor
import app.amber.feature.voice.sameTtsOrigin
import app.amber.feature.voice.resolveTtsNameAfterProviderSwitch
import com.composables.icons.lucide.Check
import com.composables.icons.lucide.ChevronRight
import com.composables.icons.lucide.Lucide
import com.composables.icons.lucide.Pencil
import com.composables.icons.lucide.Plus
import com.composables.icons.lucide.Volume2
import com.composables.icons.lucide.VolumeX
import com.composables.icons.lucide.X
import com.dokar.sonner.ToastType
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import org.koin.compose.koinInject
import java.util.Locale
import java.util.UUID
import kotlin.math.abs

private val SpeechSpeedOptions = listOf(0.5, 0.75, 1.0, 1.25, 1.5, 2.0)

private enum class VoiceOptionSheetKind {
    REALTIME_ENGINE,
    CODEX_VOICE,
    GEMINI_MODEL,
    GEMINI_VOICE,
    GEMINI_PROVIDER,
    DASH_MODEL,
    DASH_VOICE,
    DASH_REGION,
    SPEECH_SPEED,
    INTERRUPT_MODE,
    ASR_MODE,
    MEDIA_ASR_MODE,
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingTtsPage() {
    val context = LocalContext.current
    val toaster = LocalToaster.current
    val colors = workspaceColors()
    val type = LocalAmberType.current
    val scrollBehavior = TopAppBarDefaults.exitUntilCollapsedScrollBehavior()

    val settingsStore: SettingsAggregator = koinInject()
    val voiceSettingsStore: VoiceSettingsStore = koinInject()
    val ttsPlayer: AmberTtsPlayer = koinInject()
    val okHttpClient: OkHttpClient = koinInject()

    val appSettings by settingsStore.settingsFlow.collectAsStateWithLifecycle()
    val voiceSettings by voiceSettingsStore.settings.collectAsStateWithLifecycle()
    val geminiVoiceKeyRevision by voiceSettingsStore.geminiVoiceKeyRevision.collectAsStateWithLifecycle()
    val playbackState by ttsPlayer.state.collectAsStateWithLifecycle()

    val codexAuthStore = remember(context) { OpenAICodexAuthStore(context) }
    val siwcAuthStore = remember(context) { OpenAIChatGptSiwcAuthStore(context) }

    var signedInCodexAccount by remember { mutableStateOf<CodexVoiceAccountSummary?>(null) }
    var signedInSiwcEmail by remember { mutableStateOf<String?>(null) }
    var authRefreshNonce by remember { mutableStateOf(0) }
    var showCodexVoiceLoginSheet by remember { mutableStateOf(false) }
    var editingProfile by remember { mutableStateOf<TtsEngineProfile?>(null) }
    var creatingProfile by remember { mutableStateOf(false) }
    var activePickerSheet by remember { mutableStateOf<VoiceOptionSheetKind?>(null) }
    var asrGeminiKeyFocused by remember { mutableStateOf(false) }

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

    val activeProfile = remember(voiceSettings) { voiceSettings.activeTtsProfile() }
    val openAIProviders = remember(appSettings.providers) {
        voiceSettingsStore.availableOpenAICompatibleProviders(appSettings.providers)
    }
    val geminiProviders = remember(appSettings.providers) {
        GeminiLiveCredentialResolver.availableProviders(appSettings.providers)
    }
    val resolvedGeminiProvider = remember(appSettings.providers, voiceSettings.geminiLiveLinkedProviderId) {
        GeminiLiveCredentialResolver.resolve(appSettings.providers, voiceSettings.geminiLiveLinkedProviderId)
    }
    val resolvedGeminiVoiceCredential = remember(
        appSettings.providers,
        voiceSettings.geminiLiveLinkedProviderId,
        voiceSettings.geminiVoiceBaseUrl,
        geminiVoiceKeyRevision,
    ) {
        voiceSettingsStore.resolvedGeminiVoiceCredential(appSettings.providers)
    }
    val dash = voiceSettings.dashScopeVoice
    fun setOption(key: String, value: String) = voiceSettingsStore.update { it.withRealtimeOption(key, value) }
    val dedicatedGeminiKey = resolvedGeminiVoiceCredential?.takeIf { it.isDedicatedVoiceSlot }?.apiKey.orEmpty()
    val activeSpeechSpeed = activeProfile.clampedSpeed
    val selectedSpeed = remember(activeSpeechSpeed) {
        SpeechSpeedOptions.minByOrNull { abs(it - activeSpeechSpeed) } ?: 1.0
    }
    val previewSampleText = stringResource(R.string.voice_settings_preview_sample)

    Scaffold(
        topBar = {
            WorkspaceTopBar(
                title = stringResource(R.string.setting_page_tts),
                navigationIcon = { BackButton() },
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
            contentPadding = padding + PaddingValues(
                start = SettingPageHorizontalInset,
                end = SettingPageHorizontalInset,
                top = 8.dp,
                bottom = 32.dp,
            ),
            verticalArrangement = Arrangement.spacedBy(20.dp),
        ) {
            item(key = "automatic_readout") {
                VoiceSettingGroup(title = stringResource(R.string.voice_readout_group)) {
                    VoiceSwitchRow(stringResource(R.string.voice_auto_readout), voiceSettings.autoReadout) { enabled ->
                        voiceSettingsStore.update { it.copy(autoReadout = enabled) }
                    }
                    if (voiceSettings.autoReadout) {
                        VoiceRowDivider()
                        VoiceSwitchRow(stringResource(R.string.voice_speaker_privacy), voiceSettings.speakerPrivacy) { privacy ->
                            voiceSettingsStore.update { it.copy(speakerPrivacy = privacy) }
                        }
                    }
                }
            }
            // Section 1: 语音通话
            item(key = "voice_call") {
                val isRealtime = voiceSettings.callEngineMode.isRealtime
                val isGeminiLive = voiceSettings.callEngineMode == VoiceCallEngineMode.GEMINI_LIVE
                val codexAccount = signedInCodexAccount
                val accountValue = codexAccount?.shortAccountLabel()
                    ?: stringResource(R.string.voice_settings_account_sign_in)
                val accountValueColor = if (codexAccount == null) {
                    MaterialTheme.colorScheme.primary
                } else {
                    colors.muted
                }
                val geminiProviderValue = resolvedGeminiProvider?.name
                    ?: stringResource(R.string.voice_settings_gemini_provider_missing)
                val geminiProviderColor = if (resolvedGeminiVoiceCredential == null) {
                    colors.amber
                } else {
                    colors.muted
                }

                VoiceSettingGroup(title = stringResource(R.string.voice_settings_section_call)) {
                    Column(modifier = Modifier.selectableGroup()) {
                        VoiceChoiceRow(
                            title = stringResource(R.string.voice_settings_mode_realtime_title),
                            subtitle = stringResource(R.string.voice_settings_mode_realtime_subtitle),
                            selected = isRealtime,
                            onClick = {
                                voiceSettingsStore.update { current ->
                                    val target = if (current.lastRealtimeEngineMode.isRealtime) {
                                        current.lastRealtimeEngineMode
                                    } else {
                                        VoiceCallEngineMode.CODEX_REALTIME
                                    }
                                    current.copy(callEngineMode = target)
                                }
                            },
                        )
                        VoiceRowDivider()
                        VoiceChoiceRow(
                            title = stringResource(R.string.voice_settings_mode_standard_title),
                            subtitle = stringResource(R.string.voice_settings_mode_standard_subtitle),
                            selected = !isRealtime,
                            onClick = {
                                voiceSettingsStore.update { it.copy(callEngineMode = VoiceCallEngineMode.CASCADED) }
                            },
                        )
                    }

                    if (isRealtime) {
                        VoiceRowDivider()
                        VoiceValueRow(
                            title = stringResource(R.string.voice_settings_realtime_engine_label),
                            value = stringResource(voiceSettings.callEngineMode.realtimeEngineLabelRes()),
                            onClick = { activePickerSheet = VoiceOptionSheetKind.REALTIME_ENGINE },
                        )
                        if (isGeminiLive) {
                            VoiceRowDivider()
                            VoiceValueRow(
                                title = stringResource(R.string.voice_settings_gemini_model_label),
                                value = stringResource(voiceSettings.geminiLiveModel.shortLabelRes()),
                                onClick = { activePickerSheet = VoiceOptionSheetKind.GEMINI_MODEL },
                            )
                            VoiceRowDivider()
                            VoiceValueRow(
                                title = stringResource(R.string.voice_settings_voice_label),
                                value = voiceSettings.geminiLiveVoice.wireId,
                                onClick = { activePickerSheet = VoiceOptionSheetKind.GEMINI_VOICE },
                            )
                            if (dedicatedGeminiKey.isEmpty() && voiceSettings.geminiVoiceBaseUrl.isBlank() && geminiProviders.isNotEmpty()) {
                                VoiceRowDivider()
                                VoiceValueRow(
                                    title = stringResource(R.string.voice_settings_gemini_provider_label),
                                    value = geminiProviderValue,
                                    valueColor = geminiProviderColor,
                                    onClick = { activePickerSheet = VoiceOptionSheetKind.GEMINI_PROVIDER },
                                )
                            }
                            if (!appSettings.init) {
                                RealtimeField("接口地址", voiceSettings.geminiVoiceBaseUrl, GeminiLiveCredentialResolver.DEFAULT_BASE_URL) {
                                    setOption("geminiVoiceBaseUrl", it)
                                }
                                GeminiApiKeyField(dedicatedGeminiKey, voiceSettingsStore)
                                val custom = remember(geminiVoiceKeyRevision, voiceSettings.geminiVoiceBaseUrl) {
                                    voiceSettingsStore.geminiCustomVoice()
                                }
                                GeminiApiKeyField(custom, voiceSettingsStore, customVoice = true,
                                    label = if (voiceSettings.geminiLiveModel == GeminiLiveModel.DUPLEX)
                                        "自定义音色（复刻 ID 回退 Fola）" else "自定义音色名或复刻 ID")
                            }
                        } else if (voiceSettings.callEngineMode == VoiceCallEngineMode.DASHSCOPE_REALTIME) {
                            VoiceRowDivider()
                            VoiceValueRow("模型", if (dash.live) "Qwen-Audio-4-Live" else dash.model) {
                                activePickerSheet = VoiceOptionSheetKind.DASH_MODEL
                            }
                            VoiceRowDivider()
                            VoiceValueRow("音色", dash.effectiveVoice) { activePickerSheet = VoiceOptionSheetKind.DASH_VOICE }
                            RealtimeField("自定义 voice_id", dash.voice.takeUnless { it in dash.voices }.orEmpty(), dash.voices.first()) {
                                setOption("dashScopeVoice", it)
                            }
                            if (dash.live || dash.omni) {
                                RealtimeField("业务空间 ID", dash.workspaceId, "已填专属地址可留空") {
                                    setOption("dashScopeWorkspaceId", it)
                                }
                                VoiceValueRow("地域", if (dash.region == "cn-beijing") "北京" else "新加坡") {
                                    activePickerSheet = VoiceOptionSheetKind.DASH_REGION
                                }
                            }
                            if (!dash.live) VoiceSwitchRow("语义优先断句", checked = dash.semanticVad,
                                onCheckedChange = { setOption("dashScopeSemanticVad", it.toString()) })
                            RealtimeField("接口地址", dash.baseUrl, DashScopeVoiceOptions.DEFAULT_BASE) {
                                setOption("dashScopeBaseUrl", it)
                            }
                            val target = remember(dash) { runCatching { dash.socketTarget() }.getOrNull() }
                            if (!appSettings.init && target != null) {
                                val slot = voiceSettingsStore.dashScopeSlot(target)
                                val saved = remember(geminiVoiceKeyRevision, slot) { voiceSettingsStore.realtimeSecret(slot) }
                                val reuse = remember(saved, appSettings.providers, target, voiceSettings.profiles) {
                                    saved.isBlank() && voiceSettingsStore.resolveDashScopeKey(appSettings.providers, target) != null
                                }
                                androidx.compose.runtime.key(slot) {
                                    val label = if (reuse) "百炼 API Key（已复用）" else "百炼 API Key"
                                    RealtimeSecretField(saved, label, {}) { voiceSettingsStore.saveRealtimeSecret(it, slot) }
                                }
                            }
                        } else {
                            VoiceRowDivider()
                            VoiceValueRow(
                                title = stringResource(R.string.voice_settings_voice_label),
                                value = voiceSettings.codexRealtimeVoice.shortName(),
                                onClick = { activePickerSheet = VoiceOptionSheetKind.CODEX_VOICE },
                            )
                            VoiceRowDivider()
                            VoiceValueRow(
                                title = stringResource(R.string.voice_settings_account_label),
                                value = accountValue,
                                valueColor = accountValueColor,
                                onClick = { showCodexVoiceLoginSheet = true },
                            )
                            VoiceRowDivider()
                            VoiceSwitchRow(
                                title = "实时看屏探针（虚拟屏）",
                                checked = voiceSettings.codexRealtimeVideoProbeEnabled,
                                onCheckedChange = { enabled ->
                                    voiceSettingsStore.update { it.copy(codexRealtimeVideoProbeEnabled = enabled) }
                                },
                            )
                        }
                    }
                }
            }

            // Section 2: 朗读声音
            item(key = "reading_voice") {
                val isSystemActive = activeProfile.provider == TtsProviderKind.SYSTEM
                val editCd = stringResource(R.string.voice_settings_edit_voice_cd)

                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    VoiceSettingGroup(title = stringResource(R.string.voice_settings_section_reading)) {
                        Column(modifier = Modifier.selectableGroup()) {
                            VoiceChoiceRow(
                                title = stringResource(R.string.voice_settings_system_voice_title),
                                subtitle = stringResource(R.string.voice_settings_system_voice_subtitle),
                                selected = isSystemActive,
                                onClick = {
                                    voiceSettingsStore.selectActiveTtsProfile(TtsEngineProfile.SYSTEM_PROFILE_ID)
                                },
                            )

                            voiceSettings.profiles.forEach { profile ->
                                val isSelected = voiceSettings.activeTtsProfileId == profile.id
                                val hasKey = voiceSettingsStore.hasStoredTtsApiKey(profile, appSettings.providers)
                                val providerLabel = stringResource(profile.provider.shortLabelRes())
                                val shortVoice = profile.voiceId
                                    .ifBlank { profile.provider.defaultVoiceId }
                                    .substringAfterLast(':')
                                val subtitleText = if (!hasKey) {
                                    stringResource(R.string.voice_settings_cloud_voice_missing_key)
                                } else if (shortVoice.isNotBlank()) {
                                    "$providerLabel · $shortVoice"
                                } else {
                                    providerLabel
                                }

                                VoiceRowDivider()
                                VoiceChoiceRow(
                                    title = profile.name.ifBlank { providerLabel },
                                    subtitle = subtitleText,
                                    subtitleColor = if (hasKey) colors.muted else colors.amber,
                                    selected = isSelected,
                                    onClick = { voiceSettingsStore.selectActiveTtsProfile(profile.id) },
                                    secondaryAction = {
                                        Box(
                                            modifier = Modifier
                                                .size(32.dp)
                                                .clip(CircleShape)
                                                .clickable(role = Role.Button) { editingProfile = profile }
                                                .semantics { contentDescription = editCd },
                                            contentAlignment = Alignment.Center,
                                        ) {
                                            Icon(
                                                imageVector = Lucide.Pencil,
                                                contentDescription = null,
                                                modifier = Modifier.size(16.dp),
                                                tint = colors.muted,
                                            )
                                        }
                                    },
                                )
                            }
                        }

                        VoiceRowDivider()
                        VoiceValueRow(
                            title = stringResource(R.string.voice_settings_speed_label),
                            value = formatSpeechSpeed(activeSpeechSpeed),
                            valueStyle = type.meta,
                            onClick = { activePickerSheet = VoiceOptionSheetKind.SPEECH_SPEED },
                        )

                        VoiceRowDivider()
                        VoiceActionRow(
                            title = stringResource(
                                if (playbackState.isSpeaking) {
                                    R.string.voice_settings_preview_stop
                                } else {
                                    R.string.voice_settings_preview_start
                                },
                            ),
                            titleColor = if (playbackState.isSpeaking) {
                                MaterialTheme.colorScheme.primary
                            } else {
                                colors.ink
                            },
                            trailingLabel = if (playbackState.isSpeaking) {
                                stringResource(R.string.voice_settings_preview_playing)
                            } else {
                                null
                            },
                            trailingIcon = if (playbackState.isSpeaking) Lucide.VolumeX else Lucide.Volume2,
                            trailingIconTint = if (playbackState.isSpeaking) {
                                MaterialTheme.colorScheme.primary
                            } else {
                                colors.muted
                            },
                            onClick = {
                                if (playbackState.isSpeaking) {
                                    ttsPlayer.stop()
                                } else {
                                    val profile = voiceSettingsStore.activeTtsProfile()
                                    val key = voiceSettingsStore.resolvedTtsApiKey(profile, appSettings.providers)
                                    val baseUrl = voiceSettingsStore.resolvedTtsBaseUrl(profile, appSettings.providers)
                                    ttsPlayer.speak(
                                        text = previewSampleText,
                                        profile = profile,
                                        apiKey = key,
                                        baseUrl = baseUrl,
                                    )
                                }
                            },
                        )

                        VoiceRowDivider()
                        VoiceActionRow(
                            title = stringResource(R.string.voice_settings_add_voice),
                            titleColor = MaterialTheme.colorScheme.primary,
                            trailingIcon = Lucide.Plus,
                            trailingIconTint = MaterialTheme.colorScheme.primary,
                            onClick = { creatingProfile = true },
                        )
                    }

                    val playbackNotice = playbackState.fallbackNotice ?: playbackState.lastError
                    if (!playbackNotice.isNullOrBlank()) {
                        Text(
                            text = playbackNotice,
                            style = type.secondary,
                            color = colors.red,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.padding(horizontal = 4.dp),
                        )
                    }
                }
            }

            // Section 3: 通话偏好
            item(key = "call_preferences") {
                val isGeminiTranscribeAsr = voiceSettings.asrMode == VoiceAsrMode.GEMINI_TRANSCRIBE_LIVE
                val showingTopGeminiKeyField =
                    voiceSettings.callEngineMode == VoiceCallEngineMode.GEMINI_LIVE && !appSettings.init
                LaunchedEffect(isGeminiTranscribeAsr, showingTopGeminiKeyField) {
                    if (!isGeminiTranscribeAsr || showingTopGeminiKeyField) {
                        asrGeminiKeyFocused = false
                    }
                }
                VoiceSettingGroup(title = stringResource(R.string.voice_settings_section_preferences)) {
                    VoiceValueRow(
                        title = stringResource(R.string.voice_settings_interrupt_label),
                        value = stringResource(voiceSettings.callInterruptMode.shortLabelRes()),
                        onClick = { activePickerSheet = VoiceOptionSheetKind.INTERRUPT_MODE },
                    )
                    VoiceRowDivider()
                    VoiceValueRow(
                        title = stringResource(R.string.voice_settings_asr_label),
                        value = stringResource(voiceSettings.asrMode.shortLabelRes()),
                        onClick = { activePickerSheet = VoiceOptionSheetKind.ASR_MODE },
                    )
                    if (voiceSettings.asrMode == VoiceAsrMode.QWEN_AUDIO_4_ASR && !appSettings.init) {
                        val hint = remember(dash, geminiVoiceKeyRevision, appSettings.providers, voiceSettings.profiles) {
                            val target = runCatching { QwenAudio4AsrProtocol.target(dash) }.getOrNull()
                            when {
                                target == null -> R.string.voice_settings_asr_qwen_invalid
                                voiceSettingsStore.resolveDashScopeKey(appSettings.providers, target) == null ->
                                    R.string.voice_settings_asr_qwen_missing
                                else -> R.string.voice_settings_asr_qwen_reused
                            }
                        }
                        Text(
                            text = stringResource(hint),
                            style = type.secondary,
                            color = colors.muted,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.padding(start = 16.dp, end = 16.dp, bottom = 10.dp),
                        )
                    }
                    if (isGeminiTranscribeAsr) {
                        val showInlineAsrKeyField = !showingTopGeminiKeyField &&
                            !appSettings.init &&
                            (resolvedGeminiVoiceCredential == null || asrGeminiKeyFocused)
                        if (showInlineAsrKeyField) {
                            GeminiApiKeyField(dedicatedGeminiKey, voiceSettingsStore) {
                                asrGeminiKeyFocused = it
                            }
                        } else if (resolvedGeminiVoiceCredential != null) {
                            val reuseHint = resolvedGeminiVoiceCredential.sourceProviderName
                                ?.takeIf { it.isNotBlank() }
                                ?.let { stringResource(R.string.voice_settings_asr_gemini_key_reused_provider, it) }
                                ?: stringResource(R.string.voice_settings_asr_gemini_key_reused)
                            Text(
                                text = reuseHint,
                                style = type.secondary,
                                color = colors.muted,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.padding(start = 16.dp, end = 16.dp, bottom = 10.dp),
                            )
                        }
                    }
                    VoiceRowDivider()
                    VoiceValueRow(
                        title = stringResource(R.string.voice_settings_media_asr),
                        value = stringResource(voiceSettings.mediaAsrMode.shortLabelRes()),
                        onClick = { activePickerSheet = VoiceOptionSheetKind.MEDIA_ASR_MODE },
                    )
                    VoiceRowDivider()
                    VoiceSwitchRow(
                        title = stringResource(R.string.voice_settings_live_captions),
                        checked = voiceSettings.showLiveTranscriptInCall,
                        onCheckedChange = { enabled ->
                            voiceSettingsStore.update { it.copy(showLiveTranscriptInCall = enabled) }
                        },
                    )
                }
            }
        }
    }

    when (activePickerSheet) {
        VoiceOptionSheetKind.REALTIME_ENGINE -> {
            VoiceOptionPickerSheet(
                title = stringResource(R.string.voice_settings_realtime_engine_picker_title),
                options = VoiceCallEngineMode.entries.filter { it.isRealtime },
                selected = voiceSettings.callEngineMode,
                optionTitle = { stringResource(it.realtimeEngineLabelRes()) },
                optionSubtitle = { stringResource(it.realtimeEngineDescRes()) },
                onSelect = { engine ->
                    voiceSettingsStore.update {
                        it.copy(
                            callEngineMode = engine,
                            lastRealtimeEngineMode = engine,
                        )
                    }
                    activePickerSheet = null
                },
                onDismiss = { activePickerSheet = null },
            )
        }

        VoiceOptionSheetKind.DASH_MODEL -> VoiceOptionPickerSheet(
            title = "百炼模型", options = DashScopeVoiceOptions.models,
            selected = if (dash.live) DashScopeVoiceOptions.LIVE else dash.model,
            optionTitle = { if (it == DashScopeVoiceOptions.LIVE) "Qwen-Audio-4-Live · 原生全双工" else it },
            onSelect = { setOption("dashScopeModel", it); activePickerSheet = null },
            onDismiss = { activePickerSheet = null },
        )
        VoiceOptionSheetKind.DASH_VOICE -> VoiceOptionPickerSheet(
            title = "音色", options = dash.voices, selected = dash.effectiveVoice, optionTitle = { it },
            onSelect = { setOption("dashScopeVoice", it); activePickerSheet = null },
            onDismiss = { activePickerSheet = null },
        )
        VoiceOptionSheetKind.DASH_REGION -> VoiceOptionPickerSheet(
            title = "地域", options = DashScopeVoiceOptions.regions, selected = dash.region,
            optionTitle = { if (it == "cn-beijing") "北京" else "新加坡" },
            onSelect = { setOption("dashScopeRegion", it); activePickerSheet = null },
            onDismiss = { activePickerSheet = null },
        )
        VoiceOptionSheetKind.CODEX_VOICE -> {
            VoiceOptionPickerSheet(
                title = stringResource(R.string.voice_settings_voice_picker_title),
                options = CodexRealtimeVoice.entries,
                selected = voiceSettings.codexRealtimeVoice,
                optionTitle = { it.shortName() },
                optionSubtitle = { stringResource(it.descriptionRes()) },
                onSelect = { voice ->
                    voiceSettingsStore.update { it.copy(codexRealtimeVoice = voice) }
                    activePickerSheet = null
                },
                onDismiss = { activePickerSheet = null },
            )
        }

        VoiceOptionSheetKind.GEMINI_MODEL -> {
            VoiceOptionPickerSheet(
                title = stringResource(R.string.voice_settings_gemini_model_picker_title),
                options = GeminiLiveModel.entries,
                selected = voiceSettings.geminiLiveModel,
                optionTitle = { stringResource(it.shortLabelRes()) },
                optionSubtitle = { stringResource(it.descriptionRes()) },
                onSelect = { model ->
                    voiceSettingsStore.update { it.copy(geminiLiveModel = model) }
                    activePickerSheet = null
                },
                onDismiss = { activePickerSheet = null },
            )
        }

        VoiceOptionSheetKind.GEMINI_VOICE -> {
            VoiceOptionPickerSheet(
                title = stringResource(R.string.voice_settings_voice_picker_title),
                options = GeminiLiveVoice.entries,
                selected = voiceSettings.geminiLiveVoice,
                optionTitle = { it.wireId },
                optionSubtitle = { stringResource(it.descriptionRes()) },
                onSelect = { voice ->
                    voiceSettingsStore.update { it.copy(geminiLiveVoice = voice) }
                    activePickerSheet = null
                },
                onDismiss = { activePickerSheet = null },
            )
        }

        VoiceOptionSheetKind.GEMINI_PROVIDER -> if (geminiProviders.isNotEmpty()) {
            VoiceOptionPickerSheet(
                title = stringResource(R.string.voice_settings_gemini_provider_picker_title),
                options = geminiProviders,
                selected = resolvedGeminiProvider ?: geminiProviders.first(),
                optionTitle = { it.name },
                optionSubtitle = { it.baseUrl },
                onSelect = { provider ->
                    voiceSettingsStore.update { it.copy(geminiLiveLinkedProviderId = provider.id) }
                    activePickerSheet = null
                },
                onDismiss = { activePickerSheet = null },
            )
        }

        VoiceOptionSheetKind.SPEECH_SPEED -> {
            val normalLabel = stringResource(R.string.voice_settings_speed_normal)
            VoiceOptionPickerSheet(
                title = stringResource(R.string.voice_settings_speed_picker_title),
                options = SpeechSpeedOptions,
                selected = selectedSpeed,
                optionTitle = { formatSpeechSpeed(it) },
                optionTitleStyle = type.meta,
                optionSubtitle = { speed -> if (speed == 1.0) normalLabel else null },
                onSelect = { speed ->
                    voiceSettingsStore.setActiveSpeechSpeed(speed)
                    activePickerSheet = null
                },
                onDismiss = { activePickerSheet = null },
            )
        }

        VoiceOptionSheetKind.INTERRUPT_MODE -> {
            VoiceOptionPickerSheet(
                title = stringResource(R.string.voice_settings_interrupt_picker_title),
                options = VoiceCallInterruptMode.entries,
                selected = voiceSettings.callInterruptMode,
                optionTitle = { stringResource(it.shortLabelRes()) },
                optionSubtitle = { stringResource(it.descriptionRes()) },
                onSelect = { mode ->
                    voiceSettingsStore.update { it.copy(callInterruptMode = mode) }
                    activePickerSheet = null
                },
                onDismiss = { activePickerSheet = null },
            )
        }

        VoiceOptionSheetKind.MEDIA_ASR_MODE -> VoiceOptionPickerSheet(
            title = stringResource(R.string.voice_settings_media_asr),
            options = MediaAsrMode.entries,
            selected = voiceSettings.mediaAsrMode,
            optionTitle = { stringResource(it.shortLabelRes()) },
            onSelect = { mode ->
                voiceSettingsStore.update { it.copy(mediaAsrMode = mode) }
                activePickerSheet = null
            },
            onDismiss = { activePickerSheet = null },
        )

        VoiceOptionSheetKind.ASR_MODE -> {
            VoiceOptionPickerSheet(
                title = stringResource(R.string.voice_settings_asr_picker_title),
                options = VoiceAsrMode.selectableModes,
                selected = voiceSettings.asrMode,
                optionTitle = { stringResource(it.shortLabelRes()) },
                optionSubtitle = { stringResource(it.descriptionRes()) },
                onSelect = { mode ->
                    voiceSettingsStore.update { it.copy(asrMode = mode) }
                    activePickerSheet = null
                },
                onDismiss = { activePickerSheet = null },
            )
        }

        null -> Unit
    }

    if (showCodexVoiceLoginSheet) {
        CodexVoiceLoginSheet(
            okHttpClient = okHttpClient,
            authStore = codexAuthStore,
            currentAccount = signedInCodexAccount,
            signedInSiwcEmail = signedInSiwcEmail,
            onDismiss = {
                showCodexVoiceLoginSheet = false
                authRefreshNonce += 1
            },
            onAuthChanged = { authRefreshNonce += 1 },
        )
    }

    if (creatingProfile || editingProfile != null) {
        val scope = rememberCoroutineScope()
        var saving by remember { mutableStateOf(false) }
        fun submit(change: suspend () -> Unit) {
            if (saving) return
            saving = true
            scope.launch {
                try {
                    change()
                } finally {
                    saving = false
                }
            }
        }
        TtsEngineEditorSheet(
            initialProfile = editingProfile,
            saving = saving,
            openAIProviders = openAIProviders,
            onDismiss = {
                creatingProfile = false
                editingProfile = null
            },
            onDelete = editingProfile?.let { target ->
                {
                    submit {
                        if (voiceSettingsStore.deleteTtsProfile(target.id)) {
                            editingProfile = null
                            toaster.show(context.getString(R.string.voice_settings_editor_deleted_toast), type = ToastType.Info)
                        } else {
                            toaster.show(context.getString(R.string.workspace_save_failed), type = ToastType.Error)
                        }
                    }
                }
            },
            onSave = { profile, apiKey ->
                submit {
                    val saved = voiceSettingsStore.upsertTtsProfile(
                        profile = profile,
                        apiKey = apiKey,
                        activate = creatingProfile,
                        providers = appSettings.providers,
                    )
                    if (saved == null) {
                        val message = if (profile.linkedChatProviderId != null) {
                            R.string.voice_settings_editor_invalid_toast
                        } else R.string.workspace_save_failed
                        toaster.show(context.getString(message), type = ToastType.Error)
                    } else {
                        creatingProfile = false
                        editingProfile = null
                        toaster.show(
                            context.getString(R.string.voice_settings_editor_saved_toast, saved.name),
                            type = ToastType.Success,
                        )
                    }
                }
            },
        )
    }
}

@Composable
private fun VoiceSettingGroup(
    title: String,
    modifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit,
) {
    val colors = workspaceColors()
    val components = LocalThemeDesign.current?.components
    val cardShape = RoundedCornerShape(components?.cardRadius?.toFloat()?.dp ?: 16.dp)
    val borderWidth = components?.borderWidth?.toFloat()?.dp ?: 1.dp
    val shadowRadius = components?.shadowRadius?.toFloat()?.dp ?: 0.dp
    val shadowOpacity = components?.shadowOpacity?.toFloat() ?: 0f
    val shadowModifier = if (shadowOpacity > 0f) {
        Modifier.dropShadow(
            cardShape,
            Shadow(
                radius = shadowRadius,
                color = Color.Black.copy(alpha = shadowOpacity),
                offset = DpOffset(0.dp, shadowRadius * 0.5f),
            ),
        )
    } else {
        Modifier
    }

    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        SettingSectionTitle(text = title)
        Surface(
            modifier = shadowModifier.fillMaxWidth(),
            shape = cardShape,
            color = colors.paper,
            contentColor = colors.ink,
            border = borderWidth.takeIf { it > 0.dp }?.let { BorderStroke(it, colors.hairline) },
        ) {
            Column(content = content)
        }
    }
}

@Composable
private fun VoiceRowDivider() {
    val colors = workspaceColors()
    HorizontalDivider(
        modifier = Modifier.padding(start = 16.dp),
        thickness = 0.5.dp,
        color = colors.hairline.copy(alpha = 0.36f),
    )
}

@Composable
private fun VoiceChoiceRow(
    title: String,
    subtitle: String? = null,
    subtitleColor: Color? = null,
    titleStyle: TextStyle? = null,
    selected: Boolean,
    onClick: () -> Unit,
    secondaryAction: (@Composable () -> Unit)? = null,
) {
    val colors = workspaceColors()
    val type = LocalAmberType.current
    val resolvedSubtitleColor = subtitleColor ?: colors.muted
    val resolvedTitleStyle = titleStyle ?: type.body.copy(fontWeight = FontWeight.Medium)

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = if (subtitle != null) 56.dp else 48.dp)
            .selectable(
                selected = selected,
                role = Role.RadioButton,
                onClick = onClick,
            )
            .padding(horizontal = 16.dp, vertical = 12.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Text(
                text = title,
                style = resolvedTitleStyle,
                color = colors.ink,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (!subtitle.isNullOrBlank()) {
                Text(
                    text = subtitle,
                    style = type.secondary,
                    color = resolvedSubtitleColor,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        if (secondaryAction != null) {
            secondaryAction()
        }
        Box(
            modifier = Modifier.size(20.dp),
            contentAlignment = Alignment.Center,
        ) {
            if (selected) {
                Icon(
                    imageVector = Lucide.Check,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp),
                    tint = MaterialTheme.colorScheme.primary,
                )
            }
        }
    }
}

@Composable
private fun RealtimeField(label: String, saved: String, hint: String, save: (String) -> Unit) {
    var draft by remember(saved) { mutableStateOf(saved) }
    var invalid by remember(saved) { mutableStateOf(false) }
    OutlinedTextField(
        value = draft,
        onValueChange = { input ->
            draft = input
            invalid = try {
                save(input)
                false
            } catch (_: IllegalArgumentException) { true }
        },
        label = { Text(if (invalid) "$label（无效，未保存）" else label) },
        placeholder = { Text(hint) },
        isError = invalid,
        singleLine = true,
        shape = RoundedCornerShape(12.dp),
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp),
    )
}

@Composable
private fun GeminiApiKeyField(
    savedKey: String,
    voiceSettingsStore: VoiceSettingsStore,
    customVoice: Boolean = false,
    label: String = stringResource(R.string.voice_settings_gemini_api_key),
    onFocusChange: (Boolean) -> Unit = {},
) {
    val slot = voiceSettingsStore.geminiSlot(voiceSettingsStore.current.geminiVoiceBaseUrl, customVoice)
    androidx.compose.runtime.key(slot) {
        RealtimeSecretField(savedKey, label, onFocusChange) { voiceSettingsStore.saveRealtimeSecret(it, slot) }
    }
}

@Composable
private fun RealtimeSecretField(savedKey: String, label: String, onFocusChange: (Boolean) -> Unit, persist: (String) -> Unit) {
    val appScope: AppScope = koinInject()
    val toaster = LocalToaster.current
    val context = LocalContext.current
    val colors = workspaceColors()
    val type = LocalAmberType.current
    var draft by remember { mutableStateOf<String?>(null) }
    var pendingWrite by remember { mutableStateOf<String?>(null) }
    var focused by remember { mutableStateOf(false) }

    fun save() {
        val key = draft?.trim() ?: return
        if (key == pendingWrite) return
        if (pendingWrite == null && key == savedKey) {
            draft = null
            return
        }
        pendingWrite = key
        appScope.launch {
            try {
                withContext(Dispatchers.IO) { persist(key) }
                if (draft?.trim() == key) draft = null
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                toaster.show(context.getString(R.string.workspace_save_failed), type = ToastType.Error)
            } finally {
                if (pendingWrite == key) pendingWrite = null
            }
        }
    }

    LaunchedEffect(draft) {
        delay(350)
        save()
    }
    LifecycleEventEffect(Lifecycle.Event.ON_STOP) { save() }
    val saveLatest by rememberUpdatedState { save() }
    DisposableEffect(Unit) { onDispose { saveLatest() } }

    OutlinedTextField(
        value = draft ?: savedKey,
        onValueChange = { draft = it },
        label = { Text(label) },
        visualTransformation = androidx.compose.ui.text.input.PasswordVisualTransformation(),
        singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
        textStyle = type.body,
        shape = RoundedCornerShape(12.dp),
        colors = OutlinedTextFieldDefaults.colors(
            focusedTextColor = colors.ink,
            unfocusedTextColor = colors.ink,
            unfocusedLabelColor = colors.muted,
        ),
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 8.dp)
            .onFocusChanged {
                if (focused && !it.isFocused) save()
                focused = it.isFocused
                onFocusChange(it.isFocused)
            },
    )
}

@Composable
private fun VoiceValueRow(
    title: String,
    value: String,
    valueColor: Color? = null,
    valueStyle: TextStyle? = null,
    onClick: () -> Unit,
) {
    val colors = workspaceColors()
    val type = LocalAmberType.current

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 12.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = title,
            style = type.body.copy(fontWeight = FontWeight.Medium),
            color = colors.ink,
            maxLines = 1,
        )
        Text(
            text = value,
            modifier = Modifier.weight(1f),
            style = valueStyle ?: type.secondary,
            color = valueColor ?: colors.muted,
            textAlign = TextAlign.End,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Box(
            modifier = Modifier.size(20.dp),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = Lucide.ChevronRight,
                contentDescription = null,
                modifier = Modifier.size(16.dp),
                tint = colors.muted,
            )
        }
    }
}

@Composable
private fun VoiceActionRow(
    title: String,
    titleColor: Color,
    trailingLabel: String? = null,
    trailingIcon: ImageVector,
    trailingIconTint: Color,
    onClick: () -> Unit,
) {
    val type = LocalAmberType.current

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 12.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = title,
            modifier = Modifier.weight(1f),
            style = type.body.copy(fontWeight = FontWeight.Medium),
            color = titleColor,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        if (!trailingLabel.isNullOrBlank()) {
            Text(
                text = trailingLabel,
                style = type.secondary,
                color = trailingIconTint,
                maxLines = 1,
            )
        }
        Box(
            modifier = Modifier.size(20.dp),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = trailingIcon,
                contentDescription = null,
                modifier = Modifier.size(16.dp),
                tint = trailingIconTint,
            )
        }
    }
}

@Composable
private fun VoiceSwitchRow(
    title: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    val colors = workspaceColors()
    val type = LocalAmberType.current

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .toggleable(
                value = checked,
                role = Role.Switch,
                onValueChange = onCheckedChange,
            )
            .padding(horizontal = 16.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = title,
            modifier = Modifier.weight(1f),
            style = type.body.copy(fontWeight = FontWeight.Medium),
            color = colors.ink,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun <T> VoiceOptionPickerSheet(
    title: String,
    options: List<T>,
    selected: T,
    optionTitle: @Composable (T) -> String,
    optionTitleStyle: TextStyle? = null,
    optionSubtitle: @Composable (T) -> String? = { null },
    onSelect: (T) -> Unit,
    onDismiss: () -> Unit,
) {
    val colors = workspaceColors()
    val tokens = LocalAmberTokens.current
    val type = LocalAmberType.current
    val cardShape = RoundedCornerShape(LocalThemeDesign.current?.components?.cardRadius?.toFloat()?.dp ?: 16.dp)

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = tokens.raised,
        contentColor = colors.ink,
        dragHandle = { BottomSheetDefaults.DragHandle() },
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(horizontal = 16.dp)
                .padding(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Text(
                text = title,
                style = type.screenTitle,
                color = colors.ink,
                modifier = Modifier.padding(horizontal = 4.dp),
            )
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = cardShape,
                color = colors.paper,
                contentColor = colors.ink,
                border = BorderStroke(1.dp, colors.hairline),
            ) {
                Column(
                    modifier = Modifier
                        .selectableGroup()
                        .verticalScroll(rememberScrollState()),
                ) {
                    options.forEachIndexed { index, option ->
                        if (index > 0) VoiceRowDivider()
                        VoiceChoiceRow(
                            title = optionTitle(option),
                            titleStyle = optionTitleStyle,
                            subtitle = optionSubtitle(option),
                            selected = option == selected,
                            onClick = { onSelect(option) },
                        )
                    }
                }
            }
        }
    }
}

/**
 * Dedicated voice account login sheet (`__amber_codex_voice__`),
 * reusing [OpenAICodexOAuthClient] without interfering with any chat provider.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun CodexVoiceLoginSheet(
    okHttpClient: OkHttpClient,
    authStore: OpenAICodexAuthStore,
    currentAccount: CodexVoiceAccountSummary?,
    signedInSiwcEmail: String?,
    onDismiss: () -> Unit,
    onAuthChanged: () -> Unit,
) {
    val context = LocalContext.current
    val toaster = LocalToaster.current
    val scope = rememberCoroutineScope()
    val colors = workspaceColors()
    val tokens = LocalAmberTokens.current
    val type = LocalAmberType.current
    val oauthClient = remember(okHttpClient, authStore) { OpenAICodexOAuthClient(okHttpClient, authStore) }

    var tokensState by remember { mutableStateOf(authStore.get(CODEX_VOICE_AUTH_SLOT_ID)) }
    var busy by remember { mutableStateOf(false) }
    var deviceCode by remember { mutableStateOf<String?>(null) }
    var verificationUrl by remember { mutableStateOf<String?>(null) }
    var errorMessage by remember { mutableStateOf<String?>(null) }

    val cardShape = RoundedCornerShape(LocalThemeDesign.current?.components?.cardRadius?.toFloat()?.dp ?: 14.dp)

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = tokens.raised,
        contentColor = colors.ink,
        dragHandle = { BottomSheetDefaults.DragHandle() },
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(horizontal = 20.dp)
                .padding(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                text = stringResource(R.string.voice_settings_account_sheet_title),
                style = type.screenTitle,
                color = colors.ink,
            )
            Text(
                text = stringResource(R.string.voice_settings_account_sheet_desc),
                style = type.secondary,
                color = colors.muted,
            )

            Surface(
                shape = cardShape,
                color = colors.paper,
                border = BorderStroke(1.dp, colors.hairline),
                modifier = Modifier.fillMaxWidth(),
            ) {
                val primaryStatus = when {
                    tokensState != null -> {
                        val email = tokensState?.email?.trim().orEmpty()
                        if (email.isNotEmpty()) email else stringResource(R.string.voice_settings_account_status_signed_in)
                    }

                    currentAccount != null -> {
                        currentAccount.shortAccountLabel()
                    }

                    else -> stringResource(R.string.voice_settings_account_status_signed_out)
                }
                val secondaryStatus = when {
                    tokensState != null -> tokensState?.planType?.trim()?.takeIf { it.isNotEmpty() }
                    currentAccount != null -> stringResource(
                        R.string.voice_settings_account_status_shared,
                        currentAccount.providerName,
                    )
                    !signedInSiwcEmail.isNullOrBlank() -> stringResource(R.string.voice_settings_account_separate_hint)
                    else -> null
                }

                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Text(
                        text = primaryStatus,
                        style = type.body.copy(fontWeight = FontWeight.Medium),
                        color = colors.ink,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (!secondaryStatus.isNullOrBlank()) {
                        Text(
                            text = secondaryStatus,
                            style = type.secondary,
                            color = colors.muted,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }

            if (deviceCode != null) {
                OutlinedTextField(
                    value = deviceCode.orEmpty(),
                    onValueChange = {},
                    readOnly = true,
                    label = { Text(stringResource(R.string.voice_settings_account_code_label)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    OutlinedButton(
                        onClick = {
                            context.writeClipboardText(deviceCode.orEmpty())
                            toaster.show(
                                context.getString(R.string.voice_settings_account_code_copied),
                                type = ToastType.Success,
                            )
                        },
                        modifier = Modifier.weight(1f),
                    ) {
                        Text(stringResource(R.string.voice_settings_account_copy_code), maxLines = 1)
                    }
                    OutlinedButton(
                        onClick = { verificationUrl?.let(context::openUrl) },
                        modifier = Modifier.weight(1f),
                    ) {
                        Text(stringResource(R.string.voice_settings_account_open_browser), maxLines = 1)
                    }
                }
            }

            if (!errorMessage.isNullOrBlank()) {
                Text(
                    text = errorMessage.orEmpty(),
                    style = type.secondary,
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
                            toaster.show(
                                context.getString(
                                    R.string.voice_settings_account_code_copied_browser,
                                    auth.userCode,
                                ),
                                type = ToastType.Info,
                            )
                            val result = withContext(Dispatchers.IO) {
                                oauthClient.pollDeviceCode(CODEX_VOICE_AUTH_SLOT_ID, auth)
                            }
                            tokensState = result
                            deviceCode = null
                            verificationUrl = null
                            onAuthChanged()
                            toaster.show(
                                context.getString(R.string.voice_settings_account_sign_in_success),
                                type = ToastType.Success,
                            )
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Throwable) {
                            errorMessage = e.message?.takeIf { it.isNotBlank() }
                                ?: context.getString(R.string.voice_settings_account_sign_in_failed)
                        } finally {
                            busy = false
                        }
                    }
                },
                enabled = !busy,
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 48.dp),
            ) {
                Text(
                    text = stringResource(
                        when {
                            busy -> R.string.voice_settings_account_waiting
                            tokensState == null -> R.string.voice_settings_account_sign_in_action
                            else -> R.string.voice_settings_account_re_sign_in_action
                        },
                    ),
                    maxLines = 1,
                )
            }

            if (tokensState != null) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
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
                                    tokensState = refreshed
                                    onAuthChanged()
                                    toaster.show(
                                        context.getString(R.string.voice_settings_account_refreshed),
                                        type = ToastType.Success,
                                    )
                                } catch (e: CancellationException) {
                                    throw e
                                } catch (e: Throwable) {
                                    errorMessage = e.message?.takeIf { it.isNotBlank() }
                                        ?: context.getString(R.string.voice_settings_account_refresh_failed)
                                } finally {
                                    busy = false
                                }
                            }
                        },
                        enabled = !busy,
                        modifier = Modifier.weight(1f),
                    ) {
                        Text(stringResource(R.string.voice_settings_account_refresh), maxLines = 1)
                    }

                    OutlinedButton(
                        onClick = {
                            oauthClient.logout(CODEX_VOICE_AUTH_SLOT_ID)
                            tokensState = null
                            deviceCode = null
                            verificationUrl = null
                            onAuthChanged()
                            toaster.show(
                                context.getString(R.string.voice_settings_account_signed_out),
                                type = ToastType.Info,
                            )
                        },
                        modifier = Modifier.weight(1f),
                    ) {
                        Text(
                            text = stringResource(R.string.voice_settings_account_sign_out),
                            color = colors.red,
                            maxLines = 1,
                        )
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun TtsEngineEditorSheet(
    initialProfile: TtsEngineProfile?,
    saving: Boolean,
    openAIProviders: List<OpenAICompatibleProviderSummary>,
    onDismiss: () -> Unit,
    onDelete: (() -> Unit)?,
    onSave: (TtsEngineProfile, String?) -> Unit,
) {
    val context = LocalContext.current
    val colors = workspaceColors()
    val tokens = LocalAmberTokens.current
    val type = LocalAmberType.current
    val cloudKinds = remember {
        listOf(TtsProviderKind.OPENAI_COMPATIBLE, TtsProviderKind.MINIMAX, TtsProviderKind.COSYVOICE)
    }
    var kind by remember(initialProfile) {
        mutableStateOf(
            initialProfile?.provider?.takeIf { it != TtsProviderKind.SYSTEM }
                ?: TtsProviderKind.OPENAI_COMPATIBLE,
        )
    }
    var name by remember(initialProfile) {
        mutableStateOf(initialProfile?.name ?: context.getString(kind.shortLabelRes()))
    }
    var baseUrl by remember(initialProfile) { mutableStateOf(initialProfile?.baseUrl ?: kind.defaultBaseUrl) }
    var model by remember(initialProfile) { mutableStateOf(initialProfile?.model ?: kind.defaultModel) }
    var voiceId by remember(initialProfile) { mutableStateOf(initialProfile?.voiceId ?: kind.defaultVoiceId) }
    var groupId by remember(initialProfile) { mutableStateOf(initialProfile?.groupId.orEmpty()) }
    var instructions by remember(initialProfile) { mutableStateOf(initialProfile?.instructions.orEmpty()) }
    var apiKey by remember(initialProfile) { mutableStateOf("") }
    var apiKeyMissing by remember(initialProfile) { mutableStateOf(false) }
    var linkedProviderId by remember(initialProfile) { mutableStateOf(initialProfile?.linkedChatProviderId) }
    var nameError by remember(initialProfile) { mutableStateOf<String?>(null) }
    var baseUrlError by remember(initialProfile) { mutableStateOf<String?>(null) }

    ModalBottomSheet(
        onDismissRequest = { if (!saving) onDismiss() },
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = tokens.raised,
        contentColor = colors.ink,
        dragHandle = { BottomSheetDefaults.DragHandle() },
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .imePadding()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp)
                .padding(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                text = stringResource(
                    if (initialProfile == null) {
                        R.string.voice_settings_editor_add_title
                    } else {
                        R.string.voice_settings_editor_edit_title
                    },
                ),
                style = type.screenTitle,
                color = colors.ink,
            )

            SettingSegmentedChoice(
                options = cloudKinds,
                selected = kind,
                onSelected = { next ->
                    if (next == kind) return@SettingSegmentedChoice
                    val prev = kind
                    val wasLinked = linkedProviderId != null
                    apiKey = ""
                    apiKeyMissing = false
                    kind = next
                    name = resolveTtsNameAfterProviderSwitch(
                        currentName = name,
                        previousDefaultName = context.getString(prev.shortLabelRes()),
                        nextDefaultName = context.getString(next.shortLabelRes()),
                    )
                    val trimmedUrl = baseUrl.trim()
                    if (trimmedUrl.isEmpty() || trimmedUrl == prev.defaultBaseUrl || wasLinked) {
                        baseUrl = next.defaultBaseUrl
                    }
                    val trimmedModel = model.trim()
                    if (trimmedModel.isEmpty() || trimmedModel == prev.defaultModel || trimmedModel in prev.modelPresets) {
                        model = next.defaultModel
                    }
                    val trimmedVoice = voiceId.trim()
                    if (trimmedVoice.isEmpty() ||
                        trimmedVoice == prev.defaultVoiceId ||
                        prev.voicePresets.any { it.first == trimmedVoice }
                    ) {
                        voiceId = next.defaultVoiceId
                    }
                    if (next != TtsProviderKind.OPENAI_COMPATIBLE) {
                        linkedProviderId = null
                    }
                    nameError = null
                    baseUrlError = null
                },
                label = { item ->
                    Text(
                        text = stringResource(item.shortLabelRes()),
                        modifier = Modifier.padding(vertical = 6.dp),
                        style = type.secondary,
                        maxLines = 1,
                    )
                },
            )

            OutlinedTextField(
                value = name,
                onValueChange = {
                    name = it
                    if (nameError != null) nameError = null
                },
                label = { Text(stringResource(R.string.voice_settings_editor_name)) },
                isError = nameError != null,
                supportingText = nameError?.let { msg ->
                    { Text(text = msg, style = type.secondary, color = colors.red) }
                },
                trailingIcon = {
                    ClearFieldIconButton(visible = name.isNotEmpty()) {
                        name = ""
                        nameError = null
                    }
                },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )

            if (kind == TtsProviderKind.OPENAI_COMPATIBLE && openAIProviders.isNotEmpty()) {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = stringResource(R.string.voice_settings_editor_reuse_provider),
                        style = type.secondary,
                        color = colors.muted,
                    )
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        ProviderChoiceChip(
                            label = stringResource(R.string.voice_settings_editor_custom),
                            selected = linkedProviderId == null,
                            onClick = {
                                linkedProviderId = null
                                if (baseUrl.isBlank()) baseUrl = kind.defaultBaseUrl
                                baseUrlError = null
                            },
                        )
                        openAIProviders.forEach { prov ->
                            ProviderChoiceChip(
                                label = prov.name,
                                selected = linkedProviderId == prov.id,
                                onClick = {
                                    apiKey = ""
                                    apiKeyMissing = false
                                    linkedProviderId = prov.id
                                    baseUrl = prov.baseUrl
                                    baseUrlError = null
                                    if (name.isBlank() || name.trim() == context.getString(kind.shortLabelRes())) {
                                        name = prov.name
                                        nameError = null
                                    }
                                },
                            )
                        }
                    }
                }
            }

            if (linkedProviderId == null) {
                OutlinedTextField(
                    value = baseUrl,
                    onValueChange = {
                        apiKeyMissing = false
                        if (!sameTtsOrigin(baseUrl, it)) apiKey = ""
                        baseUrl = it
                        if (baseUrlError != null) baseUrlError = null
                    },
                    label = { Text(stringResource(R.string.voice_settings_editor_base_url)) },
                    placeholder = { Text(kind.defaultBaseUrl, color = colors.faint) },
                    isError = baseUrlError != null,
                    supportingText = baseUrlError?.let { msg ->
                        { Text(text = msg, style = type.secondary, color = colors.red) }
                    },
                    trailingIcon = {
                        ClearFieldIconButton(visible = baseUrl.isNotEmpty()) {
                            apiKey = ""
                            baseUrl = ""
                            baseUrlError = null
                        }
                    },
                    keyboardOptions = KeyboardOptions(
                        autoCorrectEnabled = false,
                        keyboardType = KeyboardType.Uri,
                    ),
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = apiKey,
                    onValueChange = {
                        apiKey = it
                        apiKeyMissing = false
                    },
                    isError = apiKeyMissing,
                    supportingText = if (apiKeyMissing) {
                        { Text(stringResource(R.string.voice_settings_cloud_voice_missing_key)) }
                    } else null,
                    label = {
                        Text(
                            stringResource(
                                if (initialProfile?.apiKeyRef != null && initialProfile.canReuseKeyFor(kind, baseUrl)) {
                                    R.string.voice_settings_editor_api_key_keep
                                } else {
                                    R.string.voice_settings_editor_api_key
                                },
                            ),
                        )
                    },
                    trailingIcon = {
                        ClearFieldIconButton(visible = apiKey.isNotEmpty()) {
                            apiKey = ""
                        }
                    },
                    keyboardOptions = KeyboardOptions(
                        autoCorrectEnabled = false,
                        keyboardType = KeyboardType.Ascii,
                    ),
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
            }

            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = model,
                    onValueChange = { model = it },
                    label = { Text(stringResource(R.string.voice_settings_editor_model)) },
                    placeholder = { Text(kind.defaultModel, color = colors.faint) },
                    trailingIcon = {
                        ClearFieldIconButton(visible = model.isNotEmpty()) {
                            model = ""
                        }
                    },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                if (kind.modelPresets.isNotEmpty()) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        kind.modelPresets.forEach { presetModel ->
                            ProviderChoiceChip(
                                label = presetModel,
                                selected = model.trim() == presetModel,
                                onClick = { model = presetModel },
                            )
                        }
                    }
                }
            }

            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = voiceId,
                    onValueChange = { voiceId = it },
                    label = { Text(stringResource(R.string.voice_settings_editor_voice_id)) },
                    placeholder = { Text(kind.defaultVoiceId.substringAfterLast(':'), color = colors.faint) },
                    supportingText = {
                        Text(
                            text = stringResource(R.string.voice_settings_editor_voice_id_hint),
                            style = type.secondary,
                            color = colors.muted,
                        )
                    },
                    trailingIcon = {
                        ClearFieldIconButton(visible = voiceId.isNotEmpty()) {
                            voiceId = ""
                        }
                    },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                if (kind.voicePresets.isNotEmpty()) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        kind.voicePresets.forEach { (presetId, presetLabel) ->
                            ProviderChoiceChip(
                                label = presetLabel,
                                selected = voiceId.trim() == presetId,
                                onClick = { voiceId = presetId },
                            )
                        }
                    }
                }
            }

            if (kind == TtsProviderKind.MINIMAX) {
                OutlinedTextField(
                    value = groupId,
                    onValueChange = { groupId = it },
                    label = { Text(stringResource(R.string.voice_settings_editor_group_id)) },
                    trailingIcon = {
                        ClearFieldIconButton(visible = groupId.isNotEmpty()) {
                            groupId = ""
                        }
                    },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
            }

            OutlinedTextField(
                value = instructions,
                onValueChange = { instructions = it },
                label = { Text(stringResource(R.string.voice_settings_editor_style)) },
                trailingIcon = {
                    ClearFieldIconButton(visible = instructions.isNotEmpty()) {
                        instructions = ""
                    }
                },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )

            Spacer(Modifier.height(4.dp))
            Button(
                enabled = !saving,
                onClick = {
                    val trimmedName = name.trim()
                    val trimmedBaseUrl = baseUrl.trim()
                    val hasNameError = trimmedName.isEmpty()
                    val hasBaseUrlError = linkedProviderId == null && !CloudTtsClient.isValidBaseUrl(kind, trimmedBaseUrl)
                    nameError = if (hasNameError) {
                        context.getString(R.string.voice_settings_editor_error_empty_name)
                    } else {
                        null
                    }
                    baseUrlError = if (hasBaseUrlError) {
                        context.getString(R.string.voice_settings_editor_error_invalid_url)
                    } else {
                        null
                    }
                    if (hasNameError || hasBaseUrlError) return@Button

                    if (linkedProviderId == null && initialProfile != null &&
                        !initialProfile.canReuseKeyFor(kind, trimmedBaseUrl) && apiKey.isBlank()
                    ) {
                        apiKeyMissing = true
                        return@Button
                    }
                    val profile = TtsEngineProfile(
                        id = initialProfile?.id ?: UUID.randomUUID().toString(),
                        name = trimmedName,
                        provider = kind,
                        baseUrl = trimmedBaseUrl,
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
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 48.dp),
            ) {
                Text(stringResource(R.string.voice_settings_editor_save))
            }

            if (onDelete != null) {
                TextButton(
                    enabled = !saving,
                    onClick = onDelete,
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 44.dp),
                ) {
                    Text(
                        text = stringResource(R.string.voice_settings_editor_delete),
                        color = colors.red,
                    )
                }
            }
        }
    }
}

@Composable
private fun ClearFieldIconButton(
    visible: Boolean,
    onClick: () -> Unit,
) {
    if (!visible) return
    val colors = workspaceColors()
    IconButton(
        onClick = onClick,
        modifier = Modifier.size(36.dp),
    ) {
        Icon(
            imageVector = Lucide.X,
            contentDescription = stringResource(R.string.voice_settings_editor_clear_field_cd),
            modifier = Modifier.size(16.dp),
            tint = colors.muted,
        )
    }
}

@Composable
private fun ProviderChoiceChip(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
) {
    val colors = workspaceColors()
    val type = LocalAmberType.current
    val scheme = MaterialTheme.colorScheme
    val container = if (selected) scheme.primaryContainer else colors.paper
    val content = if (selected) scheme.primary else colors.muted
    val border = if (selected) scheme.primary.copy(alpha = 0.28f) else colors.hairline

    Surface(
        modifier = Modifier
            .clip(RoundedCornerShape(10.dp))
            .selectable(
                selected = selected,
                role = Role.RadioButton,
                onClick = onClick,
            ),
        shape = RoundedCornerShape(10.dp),
        color = container,
        contentColor = content,
        border = BorderStroke(1.dp, border),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (selected) {
                Icon(
                    imageVector = Lucide.Check,
                    contentDescription = null,
                    modifier = Modifier.size(14.dp),
                )
            }
            Text(
                text = label,
                style = type.secondary.copy(fontWeight = if (selected) FontWeight.Medium else FontWeight.Normal),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

private fun CodexVoiceAccountSummary.shortAccountLabel(): String =
    email?.trim()?.takeIf { it.isNotEmpty() } ?: providerName

@Composable
private fun CodexRealtimeVoice.shortName(): String = when (this) {
    CodexRealtimeVoice.WUTONG -> stringResource(R.string.voice_settings_codex_voice_wutong)
    CodexRealtimeVoice.YULAN -> stringResource(R.string.voice_settings_codex_voice_yulan)
    else -> wireId.replaceFirstChar { it.uppercaseChar() }
}

@StringRes
private fun VoiceCallEngineMode.realtimeEngineLabelRes(): Int = when (this) {
    VoiceCallEngineMode.DASHSCOPE_REALTIME -> R.string.voice_settings_engine_dashscope
    VoiceCallEngineMode.GEMINI_LIVE -> R.string.voice_settings_engine_gemini_live
    VoiceCallEngineMode.CODEX_REALTIME,
    VoiceCallEngineMode.CASCADED,
    -> R.string.voice_settings_engine_codex_realtime
}

@StringRes
private fun VoiceCallEngineMode.realtimeEngineDescRes(): Int = when (this) {
    VoiceCallEngineMode.DASHSCOPE_REALTIME -> R.string.voice_settings_engine_dashscope_desc
    VoiceCallEngineMode.GEMINI_LIVE -> R.string.voice_settings_engine_gemini_live_desc
    VoiceCallEngineMode.CODEX_REALTIME,
    VoiceCallEngineMode.CASCADED,
    -> R.string.voice_settings_engine_codex_realtime_desc
}

@StringRes
private fun GeminiLiveModel.shortLabelRes(): Int = when (this) {
    GeminiLiveModel.DUPLEX -> R.string.voice_settings_gemini_model_duplex
    GeminiLiveModel.STANDARD -> R.string.voice_settings_gemini_model_standard
    GeminiLiveModel.THINKING -> R.string.voice_settings_gemini_model_thinking
}

@StringRes
private fun GeminiLiveModel.descriptionRes(): Int = when (this) {
    GeminiLiveModel.DUPLEX -> R.string.voice_settings_gemini_model_duplex_desc
    GeminiLiveModel.STANDARD -> R.string.voice_settings_gemini_model_standard_desc
    GeminiLiveModel.THINKING -> R.string.voice_settings_gemini_model_thinking_desc
}

@StringRes
private fun GeminiLiveVoice.descriptionRes(): Int = when (this) {
    GeminiLiveVoice.FOLA -> R.string.voice_settings_gemini_voice_fola_desc
    GeminiLiveVoice.KORE -> R.string.voice_settings_gemini_voice_kore_desc
    GeminiLiveVoice.PUCK -> R.string.voice_settings_gemini_voice_puck_desc
    GeminiLiveVoice.CHARON -> R.string.voice_settings_gemini_voice_charon_desc
    GeminiLiveVoice.FENRIR -> R.string.voice_settings_gemini_voice_fenrir_desc
    GeminiLiveVoice.AOEDE -> R.string.voice_settings_gemini_voice_aoede_desc
    GeminiLiveVoice.LEDA -> R.string.voice_settings_gemini_voice_leda_desc
    GeminiLiveVoice.ZEPHYR -> R.string.voice_settings_gemini_voice_zephyr_desc
    GeminiLiveVoice.ORUS -> R.string.voice_settings_gemini_voice_orus_desc
}

@StringRes
private fun CodexRealtimeVoice.descriptionRes(): Int = when (this) {
    CodexRealtimeVoice.WUTONG -> R.string.voice_settings_codex_voice_mandarin_desc
    CodexRealtimeVoice.YULAN -> R.string.voice_settings_codex_voice_mandarin_desc
    CodexRealtimeVoice.BREEZE -> R.string.voice_settings_codex_voice_breeze_desc
    CodexRealtimeVoice.EMBER -> R.string.voice_settings_codex_voice_ember_desc
    CodexRealtimeVoice.JUNIPER -> R.string.voice_settings_codex_voice_juniper_desc
    CodexRealtimeVoice.COVE -> R.string.voice_settings_codex_voice_cove_desc
    CodexRealtimeVoice.SOL -> R.string.voice_settings_codex_voice_sol_desc
    CodexRealtimeVoice.SPRUCE -> R.string.voice_settings_codex_voice_spruce_desc
    CodexRealtimeVoice.BUBBIE -> R.string.voice_settings_codex_voice_bubbie_desc
    CodexRealtimeVoice.MAPLE -> R.string.voice_settings_codex_voice_maple_desc
    CodexRealtimeVoice.ARBOR -> R.string.voice_settings_codex_voice_arbor_desc
    CodexRealtimeVoice.VALE -> R.string.voice_settings_codex_voice_vale_desc
    CodexRealtimeVoice.BAILIN -> R.string.voice_settings_codex_voice_bailin_desc
    CodexRealtimeVoice.TANYANG -> R.string.voice_settings_codex_voice_tanyang_desc
    CodexRealtimeVoice.HALO -> R.string.voice_settings_codex_voice_halo_desc
    CodexRealtimeVoice.VESPER -> R.string.voice_settings_codex_voice_vesper_desc
    CodexRealtimeVoice.PEARL -> R.string.voice_settings_codex_voice_pearl_desc
    CodexRealtimeVoice.QUARTZ -> R.string.voice_settings_codex_voice_quartz_desc
    CodexRealtimeVoice.RIPPLE -> R.string.voice_settings_codex_voice_ripple_desc
    CodexRealtimeVoice.WILLOW -> R.string.voice_settings_codex_voice_willow_desc
    CodexRealtimeVoice.STONE -> R.string.voice_settings_codex_voice_stone_desc
    CodexRealtimeVoice.AABHA -> R.string.voice_settings_codex_voice_aabha_desc
}

@StringRes
private fun TtsProviderKind.shortLabelRes(): Int = when (this) {
    TtsProviderKind.OPENAI_COMPATIBLE -> R.string.voice_settings_provider_openai
    TtsProviderKind.MINIMAX -> R.string.voice_settings_provider_minimax
    TtsProviderKind.COSYVOICE -> R.string.voice_settings_provider_cosyvoice
    TtsProviderKind.SYSTEM -> R.string.voice_settings_system_voice_title
}

@StringRes
private fun VoiceCallInterruptMode.shortLabelRes(): Int = when (this) {
    VoiceCallInterruptMode.AUTO -> R.string.voice_settings_interrupt_auto
    VoiceCallInterruptMode.HEADPHONES_ONLY -> R.string.voice_settings_interrupt_headphones
    VoiceCallInterruptMode.PUSH_TO_TALK -> R.string.voice_settings_interrupt_ptt
}

@StringRes
private fun VoiceCallInterruptMode.descriptionRes(): Int = when (this) {
    VoiceCallInterruptMode.AUTO -> R.string.voice_settings_interrupt_auto_desc
    VoiceCallInterruptMode.HEADPHONES_ONLY -> R.string.voice_settings_interrupt_headphones_desc
    VoiceCallInterruptMode.PUSH_TO_TALK -> R.string.voice_settings_interrupt_ptt_desc
}

@StringRes
private fun MediaAsrMode.shortLabelRes(): Int = when (this) {
    MediaAsrMode.ONLINE_FIRST -> R.string.voice_settings_media_asr_online_first
    MediaAsrMode.LOCAL_FIRST -> R.string.voice_settings_media_asr_local_first
    MediaAsrMode.LOCAL_ONLY -> R.string.voice_settings_media_asr_local_only
}

@StringRes
private fun VoiceAsrMode.shortLabelRes(): Int = when (this) {
    VoiceAsrMode.ON_DEVICE_PREFERRED -> R.string.voice_settings_asr_system
    VoiceAsrMode.GEMINI_TRANSCRIBE_LIVE -> R.string.voice_settings_asr_gemini_transcribe
    VoiceAsrMode.QWEN_AUDIO_4_ASR -> R.string.voice_settings_asr_qwen
    VoiceAsrMode.CLOUD_OPENAI -> R.string.voice_settings_asr_cloud
}

@StringRes
private fun VoiceAsrMode.descriptionRes(): Int = when (this) {
    VoiceAsrMode.ON_DEVICE_PREFERRED -> R.string.voice_settings_asr_system_desc
    VoiceAsrMode.GEMINI_TRANSCRIBE_LIVE -> R.string.voice_settings_asr_gemini_transcribe_desc
    VoiceAsrMode.QWEN_AUDIO_4_ASR -> R.string.voice_settings_asr_qwen_desc
    VoiceAsrMode.CLOUD_OPENAI -> R.string.voice_settings_asr_cloud_desc
}

private fun formatSpeechSpeed(speed: Double): String = when {
    abs(speed - 0.5) < 0.01 -> "0.5×"
    abs(speed - 0.75) < 0.01 -> "0.75×"
    abs(speed - 1.0) < 0.01 -> "1.0×"
    abs(speed - 1.25) < 0.01 -> "1.25×"
    abs(speed - 1.5) < 0.01 -> "1.5×"
    abs(speed - 2.0) < 0.01 -> "2.0×"
    else -> String.format(Locale.US, "%.2f×", speed).replace(".00×", ".0×")
}
