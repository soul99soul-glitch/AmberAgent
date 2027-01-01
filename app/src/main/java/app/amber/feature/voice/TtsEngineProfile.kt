package app.amber.feature.voice

import android.content.Context
import android.content.SharedPreferences
import app.amber.ai.provider.GoogleAuthMode
import app.amber.ai.provider.OpenAIAuthMode
import app.amber.ai.provider.ProviderSetting
import app.amber.ai.provider.providers.openai.OpenAIChatGptSiwcAuthStore
import app.amber.ai.provider.providers.openai.OpenAICodexAuthStore
import app.amber.ai.provider.providers.openai.OpenAICodexAuthTokens
import app.amber.core.settings.secret.SecretDescriptor
import app.amber.core.settings.secret.SecretStore
import okhttp3.HttpUrl
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/**
 * Dedicated Keystore-backed OAuth slot for ChatGPT / Codex Realtime voice authorization,
 * strictly isolated from chat providers (especially official SIWC chat providers).
 */
const val CODEX_VOICE_AUTH_SLOT_ID = "__amber_codex_voice__"

@Serializable
enum class TtsProviderKind(
    val displayName: String,
    val subtitle: String,
    val defaultBaseUrl: String,
    val defaultModel: String,
    val modelPresets: List<String>,
    val voicePresets: List<Pair<String, String>>,
) {
    @SerialName("system")
    SYSTEM(
        displayName = "系统语音",
        subtitle = "离线零延迟兜底，无需网络和 Key",
        defaultBaseUrl = "",
        defaultModel = "system",
        modelPresets = listOf("system"),
        voicePresets = listOf("system" to "跟随系统语言"),
    ),

    @SerialName("openai_compatible")
    OPENAI_COMPATIBLE(
        displayName = "OpenAI 兼容",
        subtitle = "复用 OpenAI / 中转站 /v1/audio/speech",
        defaultBaseUrl = "https://api.openai.com/v1",
        defaultModel = "gpt-4o-mini-tts",
        modelPresets = listOf("gpt-4o-mini-tts", "tts-1", "tts-1-hd"),
        voicePresets = listOf(
            "coral" to "Coral（自然温暖）",
            "alloy" to "Alloy（中性清晰）",
            "nova" to "Nova（轻快女声）",
            "shimmer" to "Shimmer（柔和女声）",
            "echo" to "Echo（沉稳男声）",
            "sage" to "Sage（知性沉静）",
        ),
    ),

    @SerialName("minimax")
    MINIMAX(
        displayName = "MiniMax Speech",
        subtitle = "中文情感与呼吸韵律顶配（T2A v2）",
        defaultBaseUrl = "https://api.minimaxi.com/v1",
        defaultModel = "speech-2.6-turbo",
        modelPresets = listOf("speech-2.6-turbo", "speech-2.8-hd", "speech-2.6-hd"),
        voicePresets = listOf(
            "female-shaonv" to "少女音色",
            "female-yujie" to "御姐音色",
            "female-tianmei" to "甜美女声",
            "male-qn-qingse" to "青涩青年",
            "male-qn-jingying" to "精英青年",
            "presenter_female" to "播报女声",
        ),
    ),

    @SerialName("cosyvoice")
    COSYVOICE(
        displayName = "CosyVoice",
        subtitle = "阿里云 DashScope / 硅基流动高性价比流式",
        defaultBaseUrl = "https://api.siliconflow.cn/v1",
        defaultModel = "FunAudioLLM/CosyVoice2-0.5B",
        modelPresets = listOf("FunAudioLLM/CosyVoice2-0.5B", "cosyvoice-v2", "cosyvoice-v3-flash"),
        voicePresets = listOf(
            "FunAudioLLM/CosyVoice2-0.5B:alex" to "Alex（硅基流动）",
            "FunAudioLLM/CosyVoice2-0.5B:anna" to "Anna（硅基流动）",
            "FunAudioLLM/CosyVoice2-0.5B:bella" to "Bella（硅基流动）",
            "longxiaochun_v2" to "龙小淳（DashScope v2）",
            "longanyang" to "龙安洋（DashScope v3）",
        ),
    );

    val defaultVoiceId: String
        get() = voicePresets.firstOrNull()?.first.orEmpty()
}

/**
 * Unified TTS engine profile persisted without plaintext secrets.
 * API keys are stored exclusively in [SecretStore] or reused live from an existing OpenAI-compatible provider.
 */
@Serializable
data class TtsEngineProfile(
    val id: String,
    val name: String,
    val provider: TtsProviderKind,
    val baseUrl: String = "",
    val apiKeyRef: String? = null,
    val linkedChatProviderId: String? = null,
    val groupId: String? = null,
    val model: String = "",
    val voiceId: String = "",
    val speed: Double = 1.0,
    val instructions: String = "",
    val streaming: Boolean = true,
) {
    val clampedSpeed: Double
        get() = speed.coerceIn(0.5, 2.0)

    companion object {
        const val SYSTEM_PROFILE_ID = "system"

        fun systemDefault(speed: Double = 1.0): TtsEngineProfile = TtsEngineProfile(
            id = SYSTEM_PROFILE_ID,
            name = "系统语音",
            provider = TtsProviderKind.SYSTEM,
            baseUrl = "",
            apiKeyRef = null,
            linkedChatProviderId = null,
            groupId = null,
            model = "system",
            voiceId = "system",
            speed = speed.coerceIn(0.5, 2.0),
            instructions = "",
            streaming = false,
        )
    }
}

@Serializable
enum class VoiceCallInterruptMode(val title: String, val detail: String) {
    @SerialName("auto")
    AUTO(
        title = "自动打断（推荐）",
        detail = "开口约 0.22 秒即平滑掐断播报，外放依赖硬件回声消除",
    ),

    @SerialName("headphones_only")
    HEADPHONES_ONLY(
        title = "仅耳机自动打断",
        detail = "佩戴耳机自动插话打断；外放时点击按钮即可打断",
    ),

    @SerialName("push_to_talk")
    PUSH_TO_TALK(
        title = "点按说话",
        detail = "嘈杂环境防误触，点按按钮开始或结束说话",
    ),
}

@Serializable
enum class MediaAsrMode {
    @SerialName("online_first") ONLINE_FIRST,
    @SerialName("local_first") LOCAL_FIRST,
    @SerialName("local_only") LOCAL_ONLY,
}

@Serializable
enum class VoiceAsrMode(val title: String, val detail: String) {
    @SerialName("on_device_preferred")
    ON_DEVICE_PREFERRED(
        title = "系统识别",
        detail = "本机实时识别，默认",
    ),

    @SerialName("gemini_transcribe_live")
    GEMINI_TRANSCRIBE_LIVE(
        title = "Gemini Transcribe Live 1",
        detail = "高精度多语种流式识别",
    ),

    @SerialName("qwen_audio_4_asr")
    QWEN_AUDIO_4_ASR(
        title = "Qwen-Audio-4-ASR",
        detail = "百炼流式高精度识别（153 语种）",
    ),

    @SerialName("cloud_openai")
    CLOUD_OPENAI(
        title = "云端高精度转写（Whisper）",
        detail = "停顿切段后上传 /v1/audio/transcriptions，中英混读更准",
    );

    companion object {
        val selectableModes: List<VoiceAsrMode> = listOf(
            ON_DEVICE_PREFERRED,
            GEMINI_TRANSCRIBE_LIVE,
            QWEN_AUDIO_4_ASR,
        )
    }
}

@Serializable
enum class VoiceCallEngineMode(
    val title: String,
    val shortBadge: String,
    val detail: String,
) {
    @SerialName("cascaded")
    CASCADED(
        title = "全能模式（任意模型 + 流式 TTS）",
        shortBadge = "全能",
        detail = "兼容任意已配置聊天模型与云端流式 TTS，直接沿用当前对话与本地/Mac/云端完整能力",
    ),

    @SerialName("codex_realtime")
    CODEX_REALTIME(
        title = "ChatGPT 极速语音",
        shortBadge = "极速",
        detail = "WebRTC 直连 ChatGPT 语音通道（gpt-live-1.2-codex），超低延迟全双工真人语音，遇工具自动委派给 Amber 主脑",
    ),

    @SerialName("gemini_live")
    GEMINI_LIVE(
        title = "Gemini Live 极速语音",
        shortBadge = "Gemini 极速",
        detail = "Gemini Live 1 与 Duplex 1 实验档",
    ),

    @SerialName("dashscope_realtime")
    DASHSCOPE_REALTIME("阿里云百炼", "百炼", "Qwen Audio 与 Omni 实时通话");

    val isRealtime: Boolean get() = this != CASCADED
}

@OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
@Serializable
enum class GeminiLiveModel(val id: String) {
    @kotlinx.serialization.json.JsonNames("gemini-3.8-live")
    @SerialName("gemini-live-1")
    STANDARD("gemini-live-1"),

    @kotlinx.serialization.json.JsonNames("gemini-3.8-live-extended-thinking")
    @SerialName("gemini-live-1-extended-thinking")
    THINKING("gemini-live-1-extended-thinking"),

    @SerialName("gemini-live-duplex-1")
    DUPLEX("gemini-live-duplex-1");

    val wireId get() = if (this == DUPLEX) id else STANDARD.id
    val supportsThinkingLevel get() = this == THINKING

    fun voiceName(preset: GeminiLiveVoice, custom: String): String {
        val name = custom.trim().ifBlank { preset.wireId }
        return if (this == DUPLEX && isReplica(name)) GeminiLiveVoice.DEFAULT.wireId else name
    }

    companion object {
        val DEFAULT = STANDARD
        fun isReplica(name: String) = name.startsWith("voice_", true) || name.startsWith("voicekey_", true)
    }
}

@Serializable
enum class GeminiLiveVoice(val wireId: String, val displayName: String) {
    @SerialName("Fola")
    FOLA("Fola", "Fola（默认）"),

    @SerialName("Kore")
    KORE("Kore", "Kore（坚定清晰）"),

    @SerialName("Puck")
    PUCK("Puck", "Puck（轻快活泼）"),

    @SerialName("Charon")
    CHARON("Charon", "Charon（沉稳知性）"),

    @SerialName("Fenrir")
    FENRIR("Fenrir", "Fenrir（饱满有力）"),

    @SerialName("Aoede")
    AOEDE("Aoede", "Aoede（柔和清亮）"),

    @SerialName("Leda")
    LEDA("Leda", "Leda（年轻明朗）"),

    @SerialName("Zephyr")
    ZEPHYR("Zephyr", "Zephyr（清澈自然）"),

    @SerialName("Orus")
    ORUS("Orus", "Orus（从容低沉）");

    companion object {
        val DEFAULT: GeminiLiveVoice = FOLA
    }
}

data class GeminiLiveProviderSummary(
    val id: String,
    val name: String,
    val baseUrl: String,
    val apiKey: String,
    val enabled: Boolean,
)

data class ResolvedGeminiVoiceCredential(
    val apiKey: String,
    val baseUrl: String,
    val sourceProviderName: String? = null,
    val isDedicatedVoiceSlot: Boolean = false,
)

/**
 * Resolves a reusable Gemini API Key & Base URL from the user's configured [ProviderSetting.Google]
 * providers (supporting official Google endpoint and custom proxies).
 */
object GeminiLiveCredentialResolver {
    const val DEFAULT_BASE_URL = "https://generativelanguage.googleapis.com/v1beta"

    private fun apiKeyProviders(providers: List<ProviderSetting>): List<ProviderSetting.Google> =
        providers.filterIsInstance<ProviderSetting.Google>()
            .filter { it.authMode == GoogleAuthMode.API_KEY && !it.vertexAI }

    fun availableProviders(providers: List<ProviderSetting>): List<GeminiLiveProviderSummary> =
        apiKeyProviders(providers)
            .mapNotNull { google ->
                val resolvedKey = firstUsableApiKey(google.apiKey) ?: return@mapNotNull null
                GeminiLiveProviderSummary(
                    id = google.id.toString(),
                    name = google.name.trim().ifEmpty { "Google" },
                    baseUrl = google.baseUrl.trim().ifEmpty { DEFAULT_BASE_URL },
                    apiKey = resolvedKey,
                    enabled = google.enabled,
                )
            }
            .sortedByDescending { it.enabled }

    fun resolve(
        providers: List<ProviderSetting>,
        preferredProviderId: String? = null,
    ): GeminiLiveProviderSummary? {
        val candidates = availableProviders(providers)
        if (candidates.isEmpty()) return null
        val preferred = preferredProviderId?.trim()?.takeIf { it.isNotEmpty() }
        if (preferred != null) {
            candidates.firstOrNull { it.id.equals(preferred, ignoreCase = true) }?.let { return it }
        }
        return candidates.firstOrNull { it.enabled } ?: candidates.first()
    }

    internal fun editableProvider(
        providers: List<ProviderSetting>,
        preferredProviderId: String?,
    ): ProviderSetting.Google? {
        val eligible = apiKeyProviders(providers)
        val id = preferredProviderId?.trim()
        val usableId = resolve(providers, id)?.id
        return eligible.firstOrNull { it.id.toString().equals(id, ignoreCase = true) }
            ?: eligible.firstOrNull { it.id.toString() == usableId }
            ?: eligible.firstOrNull { it.enabled }
            ?: eligible.firstOrNull()
    }

    internal fun updateApiKey(
        providers: List<ProviderSetting>,
        target: ProviderSetting.Google,
        input: String,
        createIfMissing: Boolean,
    ): List<ProviderSetting> {
        val key = input.trim()
        val existing = apiKeyProviders(providers).firstOrNull { it.id == target.id }
        if (existing != null) {
            return providers.map { if (it.id == existing.id) existing.copy(apiKey = key) else it }
        }
        if (createIfMissing && key.isNotEmpty() && providers.none { it.id == target.id }) {
            return providers + target.copy(apiKey = key)
        }
        return providers
    }

    internal fun firstUsableApiKey(raw: String): String? =
        raw.split(',', '\n', ';')
            .map { it.trim() }
            .firstOrNull { it.isNotEmpty() && !it.startsWith("••") && !it.startsWith("***") }

    /**
     * Resolves Gemini voice credentials (shared by Gemini Live & Gemini Transcribe Live 1):
     * 1. Dedicated voice SecretStore slot (`voice_tts/gemini_live/api_key`) if present.
     * 2. Fallback to configured Google API-key chat provider (skipping Vertex AI / OAuth).
     */
    fun resolveVoiceCredential(
        dedicatedApiKey: String?,
        dedicatedBaseUrl: String?,
        providers: List<ProviderSetting>,
        preferredProviderId: String? = null,
    ): ResolvedGeminiVoiceCredential? {
        val cleanDedicatedKey = dedicatedApiKey?.let(::firstUsableApiKey)
        if (cleanDedicatedKey != null) {
            val baseUrl = dedicatedBaseUrl?.trim().orEmpty().ifEmpty { DEFAULT_BASE_URL }
            return ResolvedGeminiVoiceCredential(
                apiKey = cleanDedicatedKey,
                baseUrl = baseUrl,
                sourceProviderName = null,
                isDedicatedVoiceSlot = true,
            )
        }
        return resolve(providers, preferredProviderId)?.let { provider ->
            ResolvedGeminiVoiceCredential(
                apiKey = provider.apiKey,
                baseUrl = provider.baseUrl,
                sourceProviderName = provider.name,
                isDedicatedVoiceSlot = false,
            )
        }
    }
}

@Serializable
enum class CodexRealtimeVoice(
    val wireId: String,
    val displayName: String,
    val requiresLive12: Boolean = false,
) {
    @SerialName("wutong")
    WUTONG("wutong", "梧桐（普通话）", requiresLive12 = true),

    @SerialName("yulan")
    YULAN("yulan", "玉兰（普通话）", requiresLive12 = true),

    @SerialName("breeze")
    BREEZE("breeze", "Breeze（轻快灵动）"),

    @SerialName("ember")
    EMBER("ember", "Ember（明亮热情）"),

    @SerialName("juniper")
    JUNIPER("juniper", "Juniper（清亮开朗）"),

    @SerialName("cove")
    COVE("cove", "Cove（沉稳自然）"),

    @SerialName("sol")
    SOL("sol", "Sol（阳光清晰）"),

    @SerialName("spruce")
    SPRUCE("spruce", "Spruce（温和低沉）"),

    @SerialName("bubbie")
    BUBBIE("bubbie", "Bubbie（美式英语）"),

    @SerialName("maple")
    MAPLE("maple", "Maple（温暖亲切）"),

    @SerialName("arbor")
    ARBOR("arbor", "Arbor（从容稳重）"),

    @SerialName("vale")
    VALE("vale", "Vale（柔和细腻）"),

    @SerialName("bailin")
    BAILIN("bailin", "Bailin（中文女声 · 自然）", requiresLive12 = true),

    @SerialName("tanyang")
    TANYANG("tanyang", "Tanyang（中文男声 · 自然）", requiresLive12 = true),

    @SerialName("halo")
    HALO("halo", "Halo（英式英语 · 女声）", requiresLive12 = true),

    @SerialName("vesper")
    VESPER("vesper", "Vesper（英式英语 · 男声）", requiresLive12 = true),

    @SerialName("pearl")
    PEARL("pearl", "Pearl（澳式英语 · 女声）", requiresLive12 = true),

    @SerialName("quartz")
    QUARTZ("quartz", "Quartz（澳式英语 · 清亮女声）", requiresLive12 = true),

    @SerialName("ripple")
    RIPPLE("ripple", "Ripple（澳式英语 · 男声）", requiresLive12 = true),

    @SerialName("willow")
    WILLOW("willow", "Willow（爱尔兰英语 · 女声）", requiresLive12 = true),

    @SerialName("stone")
    STONE("stone", "Stone（爱尔兰英语 · 男声）", requiresLive12 = true),

    @SerialName("aabha")
    AABHA("aabha", "Aabha（印式英语 · 女声）", requiresLive12 = true);

    companion object {
        val DEFAULT: CodexRealtimeVoice = COVE
    }
}

data class CodexVoiceAccountSummary(
    val slotKey: String,
    val providerName: String,
    val email: String?,
    val planType: String?,
    val accountId: String?,
    val isDedicatedVoiceSlot: Boolean,
) {
    val displayLabel: String
        get() {
            val cleanEmail = email?.trim().orEmpty()
            val cleanPlan = planType?.trim().orEmpty()
            return when {
                cleanEmail.isNotEmpty() && cleanPlan.isNotEmpty() -> "$cleanEmail · $cleanPlan"
                cleanEmail.isNotEmpty() -> cleanEmail
                else -> providerName
            }
        }
}

data class OpenAICompatibleProviderSummary(
    val id: String,
    val name: String,
    val baseUrl: String,
    val hasApiKey: Boolean,
)

@Serializable
data class AndroidVoiceSettings(
    val autoReadout: Boolean = true,
    val speakerPrivacy: Boolean = false,
    val activeTtsProfileId: String = TtsEngineProfile.SYSTEM_PROFILE_ID,
    val systemSpeechSpeed: Double = 1.0,
    val profiles: List<TtsEngineProfile> = emptyList(),
    val callEngineMode: VoiceCallEngineMode = VoiceCallEngineMode.CASCADED,
    val lastRealtimeEngineMode: VoiceCallEngineMode = VoiceCallEngineMode.CODEX_REALTIME,
    val codexRealtimeVoice: CodexRealtimeVoice = CodexRealtimeVoice.COVE,
    val geminiLiveModel: GeminiLiveModel = GeminiLiveModel.DEFAULT,
    val geminiLiveVoice: GeminiLiveVoice = GeminiLiveVoice.DEFAULT,
    val dashScopeVoice: DashScopeVoiceOptions = DashScopeVoiceOptions(),
    val geminiLiveLinkedProviderId: String? = null,
    val geminiVoiceBaseUrl: String = "",
    val callInterruptMode: VoiceCallInterruptMode = VoiceCallInterruptMode.AUTO,
    val mediaAsrMode: MediaAsrMode = MediaAsrMode.ONLINE_FIRST,
    val asrMode: VoiceAsrMode = VoiceAsrMode.ON_DEVICE_PREFERRED,
    val customVocabulary: List<String> = emptyList(),
    val cloudAsrBaseUrl: String = "",
    val cloudAsrModel: String = "whisper-1",
    val cloudAsrLinkedProviderId: String? = null,
    val cloudAsrApiKeyRef: String? = null,
    val showLiveTranscriptInCall: Boolean = true,
    val codexRealtimeVideoProbeEnabled: Boolean = false,
) {
    fun activeTtsProfile(): TtsEngineProfile {
        if (activeTtsProfileId != TtsEngineProfile.SYSTEM_PROFILE_ID) {
            profiles.firstOrNull { it.id == activeTtsProfileId }?.let { return it }
        }
        return TtsEngineProfile.systemDefault(speed = systemSpeechSpeed)
    }

    val activeSpeechSpeed: Double
        get() = activeTtsProfile().clampedSpeed

    fun withActiveSpeechSpeed(speed: Double): AndroidVoiceSettings {
        val clamped = speed.coerceIn(0.5, 2.0)
        if (activeTtsProfileId != TtsEngineProfile.SYSTEM_PROFILE_ID &&
            profiles.any { it.id == activeTtsProfileId }
        ) {
            return copy(
                profiles = profiles.map { profile ->
                    if (profile.id == activeTtsProfileId) profile.copy(speed = clamped) else profile
                },
            )
        }
        return copy(systemSpeechSpeed = clamped)
    }
}

internal fun resolveTtsNameAfterProviderSwitch(
    currentName: String,
    previousDefaultName: String,
    nextDefaultName: String,
): String {
    val trimmed = currentName.trim()
    return if (trimmed.isEmpty() || trimmed == previousDefaultName.trim()) {
        nextDefaultName
    } else {
        currentName
    }
}

/**
 * Pure helper resolving Codex voice accounts & distinguishing official SIWC chat accounts.
 * Priority: existing signed-in CODEX_OAUTH provider (enabled first) -> dedicated `__amber_codex_voice__` slot.
 * Strictly never touches or uses `OpenAIAuthMode.CHATGPT_SIWC`.
 */
object CodexVoiceAccountResolver {
    fun resolveSignedInCodexAccount(
        providers: List<ProviderSetting>,
        loadTokens: (slotKey: String) -> OpenAICodexAuthTokens?,
    ): CodexVoiceAccountSummary? {
        val codexProviders = providers
            .filterIsInstance<ProviderSetting.OpenAI>()
            .filter { it.authMode == OpenAIAuthMode.CODEX_OAUTH }
            .sortedByDescending { it.enabled }

        for (openAI in codexProviders) {
            val key = openAI.id.toString()
            val tokens = loadTokens(key)
            if (tokens != null && tokens.accessToken.isNotBlank()) {
                return CodexVoiceAccountSummary(
                    slotKey = key,
                    providerName = openAI.name.trim().ifEmpty { "ChatGPT / Codex" },
                    email = tokens.email,
                    planType = tokens.planType,
                    accountId = tokens.accountId,
                    isDedicatedVoiceSlot = false,
                )
            }
        }

        val dedicated = loadTokens(CODEX_VOICE_AUTH_SLOT_ID)
        if (dedicated != null && dedicated.accessToken.isNotBlank()) {
            return CodexVoiceAccountSummary(
                slotKey = CODEX_VOICE_AUTH_SLOT_ID,
                providerName = "ChatGPT 语音通道",
                email = dedicated.email,
                planType = dedicated.planType,
                accountId = dedicated.accountId,
                isDedicatedVoiceSlot = true,
            )
        }
        return null
    }

    fun resolveSignedInCodexAccount(
        providers: List<ProviderSetting>,
        authStore: OpenAICodexAuthStore,
    ): CodexVoiceAccountSummary? = resolveSignedInCodexAccount(providers) { slotKey ->
        authStore.get(slotKey)
    }

    fun resolveSignedInSiwcEmail(
        providers: List<ProviderSetting>,
        loadSiwcEmail: (providerId: kotlin.uuid.Uuid) -> String?,
    ): String? {
        val siwcProviders = providers
            .filterIsInstance<ProviderSetting.OpenAI>()
            .filter { it.authMode == OpenAIAuthMode.CHATGPT_SIWC }
            .sortedByDescending { it.enabled }

        for (openAI in siwcProviders) {
            val email = loadSiwcEmail(openAI.id)?.trim()
            if (!email.isNullOrEmpty()) return email
        }
        return null
    }

    fun resolveSignedInSiwcEmail(
        providers: List<ProviderSetting>,
        siwcAuthStore: OpenAIChatGptSiwcAuthStore,
    ): String? = resolveSignedInSiwcEmail(providers) { providerId ->
        val tokens = siwcAuthStore.get(providerId) ?: return@resolveSignedInSiwcEmail null
        tokens.email?.trim()?.takeIf { it.isNotEmpty() }
            ?: providers.filterIsInstance<ProviderSetting.OpenAI>()
                .firstOrNull { it.id == providerId }
                ?.name?.trim()?.takeIf { it.isNotEmpty() }
            ?: "ChatGPT"
    }
}

internal fun sameTtsOrigin(first: String, second: String): Boolean {
    val a = CloudTtsClient.httpEndpoint(first, "") ?: return false
    val b = CloudTtsClient.httpEndpoint(second, "") ?: return false
    return a.scheme == b.scheme && a.host == b.host && a.port == b.port
}

internal fun TtsEngineProfile.canReuseKeyFor(kind: TtsProviderKind, url: String): Boolean =
    linkedChatProviderId == null && provider == kind && sameTtsOrigin(baseUrl.ifBlank { provider.defaultBaseUrl }, url)

class VoiceSettingsStore(
    context: Context,
    private val secretStore: SecretStore,
) {
    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        coerceInputValues = true
    }

    private val _settings = MutableStateFlow(loadFromPrefs())
    val settings: StateFlow<AndroidVoiceSettings> = _settings.asStateFlow()

    private val _geminiVoiceKeyRevision = MutableStateFlow(0)
    val geminiVoiceKeyRevision: StateFlow<Int> = _geminiVoiceKeyRevision.asStateFlow()

    val current: AndroidVoiceSettings
        get() = _settings.value

    @Synchronized
    fun update(transform: (AndroidVoiceSettings) -> AndroidVoiceSettings) {
        val next = transform(_settings.value)
        persist(next)
        _settings.value = next
    }

    fun activeTtsProfile(): TtsEngineProfile = _settings.value.activeTtsProfile()

    fun selectActiveTtsProfile(id: String) {
        update { s ->
            if (id == TtsEngineProfile.SYSTEM_PROFILE_ID || s.profiles.any { it.id == id }) {
                s.copy(activeTtsProfileId = id)
            } else {
                s
            }
        }
    }

    fun setSystemSpeechSpeed(speed: Double) {
        update { it.copy(systemSpeechSpeed = speed.coerceIn(0.5, 2.0)) }
    }

    fun setActiveSpeechSpeed(speed: Double) {
        update { it.withActiveSpeechSpeed(speed) }
    }

    // Serialize profile changes across editor lifetimes. Once started, complete the short disk commit.
    private val profileIo = Dispatchers.IO.limitedParallelism(1)

    private suspend fun <T> commitProfile(change: () -> T?): T? = withContext(profileIo + NonCancellable) {
        try {
            change()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            null
        }
    }

    @Synchronized
    private fun publishProfiles(retire: SecretDescriptor?, transform: (AndroidVoiceSettings) -> AndroidVoiceSettings) {
        val previous = current
        val next = transform(previous)
        try {
            // apply() cannot tell us whether the new reference reached disk.
            check(prefs.edit().putString(SETTINGS_KEY, json.encodeToString(next)).commit())
            if (retire != null) secretStore.delete(retire)
        } catch (error: Exception) {
            persist(previous)
            throw error
        }
        _settings.value = next
    }

    suspend fun upsertTtsProfile(
        profile: TtsEngineProfile,
        apiKey: String?,
        activate: Boolean = false,
        providers: List<ProviderSetting> = emptyList(),
    ): TtsEngineProfile? = commitProfile {
        val name = profile.name.trim()
        val url = profile.baseUrl.trim()
        if (name.isEmpty()) return@commitProfile null
        val linked = profile.linkedChatProviderId != null
        if (linked) {
            if (profile.provider != TtsProviderKind.OPENAI_COMPATIBLE || resolvedTtsApiKey(profile, providers) == null) {
                return@commitProfile null
            }
        } else if (profile.provider != TtsProviderKind.SYSTEM && !CloudTtsClient.isValidBaseUrl(profile.provider, url)) {
            return@commitProfile null
        }

        val existing = current.profiles.firstOrNull { it.id == profile.id }
        val oldKey = existing?.takeIf { it.linkedChatProviderId == null }?.let {
            it.apiKeyRef?.let(SecretDescriptor::fromKey) ?: ttsSecretDescriptor(it.id)
        }
        val rawKey = if (linked) "" else apiKey?.trim().orEmpty()
        if (!linked && existing != null && !existing.canReuseKeyFor(profile.provider, url) && rawKey.isEmpty()) {
            return@commitProfile null
        }
        // Stage replacements separately so the original profile stays usable until commit.
        val newKey = if (rawKey.isEmpty()) null else {
            ttsSecretDescriptor(if (existing == null) profile.id else UUID.randomUUID().toString())
        }
        val key = when {
            linked -> null
            newKey != null -> newKey
            else -> oldKey?.takeIf(secretStore::has)
        }
        val updated = profile.copy(name = name, baseUrl = url, speed = profile.clampedSpeed, apiKeyRef = key?.key)
        try {
            if (newKey != null) secretStore.update(newKey, rawKey)
            publishProfiles(oldKey?.takeUnless { it == key }) { s ->
                val list = s.profiles.toMutableList()
                val index = list.indexOfFirst { it.id == updated.id }
                if (index >= 0) list[index] = updated else list.add(updated)
                s.copy(profiles = list, activeTtsProfileId = if (activate) updated.id else s.activeTtsProfileId)
            }
        } catch (error: Exception) {
            if (newKey != null) secretStore.delete(newKey)
            throw error
        }
        updated
    }

    suspend fun deleteTtsProfile(id: String): Boolean = commitProfile {
        val existing = current.profiles.firstOrNull { it.id == id } ?: return@commitProfile false
        val descriptor = existing.apiKeyRef?.let(SecretDescriptor::fromKey) ?: ttsSecretDescriptor(existing.id)
        publishProfiles(descriptor) { s ->
            s.copy(
                profiles = s.profiles.filterNot { it.id == id },
                activeTtsProfileId = if (s.activeTtsProfileId == id) TtsEngineProfile.SYSTEM_PROFILE_ID else s.activeTtsProfileId,
            )
        }
        true
    } ?: false

    fun hasStoredTtsApiKey(profile: TtsEngineProfile, providers: List<ProviderSetting>): Boolean =
        !resolvedTtsApiKey(profile, providers).isNullOrBlank()

    fun resolvedTtsApiKey(profile: TtsEngineProfile, providers: List<ProviderSetting>): String? {
        val linkedId = profile.linkedChatProviderId
        if (linkedId != null) {
            if (profile.provider != TtsProviderKind.OPENAI_COMPATIBLE) return null
            val openAI = findOpenAICompatibleProvider(linkedId, providers) ?: return null
            if (CloudTtsClient.httpEndpoint(openAI.baseUrl, "/audio/speech") == null) return null
            val key = openAI.apiKey.trim()
            return key.takeIf { it.isNotEmpty() && !isMaskedSecret(it) }
        }
        val saved = current.profiles.firstOrNull { it.id == profile.id } ?: return null
        if (!saved.canReuseKeyFor(profile.provider, profile.baseUrl.ifBlank { profile.provider.defaultBaseUrl })) return null
        val descriptor = saved.apiKeyRef?.let(SecretDescriptor::fromKey) ?: ttsSecretDescriptor(saved.id)
        val loaded = secretStore.read(descriptor)?.trim()
        return loaded?.takeIf { it.isNotEmpty() && !isMaskedSecret(it) }
    }

    fun resolvedTtsBaseUrl(profile: TtsEngineProfile, providers: List<ProviderSetting>): String {
        val linkedId = profile.linkedChatProviderId
        if (linkedId != null && profile.provider == TtsProviderKind.OPENAI_COMPATIBLE) {
            findOpenAICompatibleProvider(linkedId, providers)?.let { return it.baseUrl.trim() }
        }
        val explicit = profile.baseUrl.trim()
        return explicit.ifEmpty { profile.provider.defaultBaseUrl }
    }

    // Changing a proxy through settings or app_config must not forward an existing key to another origin.
    internal fun geminiSlot(address: String, customVoice: Boolean = false): SecretDescriptor {
        val base = realtimeBase(address, GeminiLiveCredentialResolver.DEFAULT_BASE_URL)
        val suffix = if (base.isHttps && base.port == 443 && base.host == "generativelanguage.googleapis.com") ""
            else "_${base.scheme}_${base.host}_${base.port}"
        return SecretDescriptor(SECRET_SCOPE_VOICE, "gemini_live$suffix", if (customVoice) "custom_voice" else "api_key")
    }

    // The legacy shared slot has no origin information, so it cannot safely be reused.
    internal fun dashScopeSlot(target: HttpUrl) = SecretDescriptor(
        SECRET_SCOPE_VOICE, "dashscope_realtime_${target.scheme}_${target.host}_${target.port}", "api_key",
    )

    internal fun realtimeSecret(slot: SecretDescriptor) = secretStore.read(slot).orEmpty()

    internal fun geminiCustomVoice() = realtimeSecret(geminiSlot(current.geminiVoiceBaseUrl, true))

    internal fun saveRealtimeSecret(value: String, slot: SecretDescriptor) {
        if (value.isBlank()) secretStore.delete(slot) else secretStore.update(slot, value.trim())
        _geminiVoiceKeyRevision.value += 1
    }

    internal fun resolveDashScopeKey(providers: List<ProviderSetting>, target: HttpUrl): String? {
        GeminiLiveCredentialResolver.firstUsableApiKey(realtimeSecret(dashScopeSlot(target)))?.let { return it }
        fun matches(address: String, host: String): Boolean {
            if (address.isBlank()) return false
            val base = runCatching { realtimeBase(address, DashScopeVoiceOptions.DEFAULT_BASE) }.getOrNull() ?: return false
            return base.isHttps && base.port == 443 && base.host == host
        }
        for (host in DashScopeVoiceOptions.credentialHosts(target)) {
            for (provider in providers.filterIsInstance<ProviderSetting.OpenAI>()) {
                if (provider.enabled && provider.authMode == OpenAIAuthMode.API_KEY && matches(provider.baseUrl, host)) {
                    GeminiLiveCredentialResolver.firstUsableApiKey(provider.apiKey)?.let { return it }
                }
            }
            for (profile in current.profiles) {
                if (profile.provider == TtsProviderKind.COSYVOICE && matches(resolvedTtsBaseUrl(profile, providers), host)) {
                    resolvedTtsApiKey(profile, providers)?.let { return it }
                }
            }
        }
        return null
    }

    fun storedGeminiVoiceApiKey(): String? {
        val loaded = secretStore.read(geminiSlot(current.geminiVoiceBaseUrl))?.trim()
        return loaded?.takeIf { it.isNotEmpty() && !isMaskedSecret(it) }
    }

    fun setGeminiVoiceApiKey(apiKey: String?, baseUrl: String? = null) {
        val descriptor = geminiSlot(baseUrl ?: current.geminiVoiceBaseUrl)
        val trimmed = apiKey?.trim().orEmpty()
        if (trimmed.isNotEmpty()) {
            secretStore.update(descriptor, trimmed)
        } else {
            secretStore.delete(descriptor)
        }
        if (baseUrl != null) {
            update { it.copy(geminiVoiceBaseUrl = baseUrl.trim()) }
        }
        _geminiVoiceKeyRevision.value += 1
    }

    fun resolvedGeminiVoiceCredential(providers: List<ProviderSetting>): ResolvedGeminiVoiceCredential? {
        val s = _settings.value
        if (runCatching { realtimeBase(s.geminiVoiceBaseUrl, GeminiLiveCredentialResolver.DEFAULT_BASE_URL) }.isFailure) return null
        return GeminiLiveCredentialResolver.resolveVoiceCredential(
            dedicatedApiKey = storedGeminiVoiceApiKey(),
            dedicatedBaseUrl = s.geminiVoiceBaseUrl,
            providers = if (s.geminiVoiceBaseUrl.isBlank()) providers else emptyList(),
            preferredProviderId = s.geminiLiveLinkedProviderId,
        )
    }

    fun setCloudAsrApiKey(apiKey: String?) {
        val descriptor = asrSecretDescriptor()
        val trimmed = apiKey?.trim().orEmpty()
        if (trimmed.isNotEmpty()) {
            secretStore.update(descriptor, trimmed)
            update { it.copy(cloudAsrApiKeyRef = descriptor.key) }
        } else {
            secretStore.delete(descriptor)
            update { it.copy(cloudAsrApiKeyRef = null) }
        }
    }

    fun resolvedCloudAsrConfiguration(providers: List<ProviderSetting>): Triple<String, String?, String> {
        val s = _settings.value
        val model = s.cloudAsrModel.trim().ifEmpty { "whisper-1" }

        val linkedId = s.cloudAsrLinkedProviderId?.trim()?.takeIf { it.isNotEmpty() }
        if (linkedId != null) {
            val openAI = findOpenAICompatibleProvider(linkedId, providers)
                ?: return Triple("", null, model)
            val key = openAI.apiKey.trim().takeIf { it.isNotEmpty() && !isMaskedSecret(it) }
            return Triple(openAI.baseUrl.trim(), key, model)
        }

        val keyRef = s.cloudAsrApiKeyRef?.let(SecretDescriptor::fromKey) ?: asrSecretDescriptor()
        val storedKey = secretStore.read(keyRef)?.trim()?.takeIf { it.isNotEmpty() && !isMaskedSecret(it) }
        if (storedKey != null) {
            val url = s.cloudAsrBaseUrl.trim().ifEmpty { "https://api.openai.com/v1" }
            return Triple(url, storedKey, model)
        }

        val url = s.cloudAsrBaseUrl.trim()
        if (url.isEmpty()) {
            val fallback = providers
                .filterIsInstance<ProviderSetting.OpenAI>()
                .firstOrNull {
                    it.enabled &&
                        it.authMode == OpenAIAuthMode.API_KEY &&
                        it.apiKey.trim().isNotEmpty() &&
                        !isMaskedSecret(it.apiKey.trim())
                }
            if (fallback != null) {
                return Triple(fallback.baseUrl.trim(), fallback.apiKey.trim(), model)
            }
        }
        return Triple(url.ifEmpty { "https://api.openai.com/v1" }, null, model)
    }

    fun availableOpenAICompatibleProviders(providers: List<ProviderSetting>): List<OpenAICompatibleProviderSummary> =
        providers
            .filterIsInstance<ProviderSetting.OpenAI>()
            .filter { it.authMode == OpenAIAuthMode.API_KEY }
            .map { openAI ->
                val key = openAI.apiKey.trim()
                OpenAICompatibleProviderSummary(
                    id = openAI.id.toString(),
                    name = openAI.name.trim().ifEmpty { "OpenAI" },
                    baseUrl = openAI.baseUrl.trim(),
                    hasApiKey = key.isNotEmpty() && !isMaskedSecret(key),
                )
            }

    private fun findOpenAICompatibleProvider(id: String, providers: List<ProviderSetting>): ProviderSetting.OpenAI? =
        providers
            .filterIsInstance<ProviderSetting.OpenAI>()
            .firstOrNull { it.authMode == OpenAIAuthMode.API_KEY && it.id.toString().equals(id, ignoreCase = true) }

    private fun loadFromPrefs(): AndroidVoiceSettings {
        val raw = prefs.getString(SETTINGS_KEY, null) ?: return AndroidVoiceSettings()
        return runCatching { json.decodeFromString<AndroidVoiceSettings>(raw) }
            .getOrDefault(AndroidVoiceSettings())
    }

    private fun persist(settings: AndroidVoiceSettings) {
        prefs.edit().putString(SETTINGS_KEY, json.encodeToString(settings)).apply()
    }

    private fun isMaskedSecret(value: String): Boolean =
        value.startsWith("••") || value.startsWith("***")

    companion object {
        private const val PREFS_NAME = "amber_voice_settings_v1"
        private const val SETTINGS_KEY = "voice_settings_json"
        private const val SECRET_SCOPE_VOICE = "voice_tts"

        fun ttsSecretDescriptor(profileId: String): SecretDescriptor =
            SecretDescriptor(scope = SECRET_SCOPE_VOICE, ownerId = profileId, fieldName = "api_key")

        fun asrSecretDescriptor(): SecretDescriptor =
            SecretDescriptor(scope = SECRET_SCOPE_VOICE, ownerId = "cloud_asr", fieldName = "api_key")

        fun geminiVoiceSecretDescriptor(): SecretDescriptor =
            SecretDescriptor(scope = SECRET_SCOPE_VOICE, ownerId = "gemini_live", fieldName = "api_key")
    }
}
