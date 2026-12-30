package app.amber.core.settings

import android.content.Context
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.map
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient
import app.amber.ai.core.MessageRole
import app.amber.ai.core.ReasoningLevel
import app.amber.ai.provider.CustomBody
import app.amber.ai.provider.CustomHeader
import app.amber.ai.provider.Model
import app.amber.ai.provider.ModelAbility
import app.amber.ai.provider.ModelType
import app.amber.ai.provider.magpie.MagpieRoute
import app.amber.ai.provider.ProviderSetting
import app.amber.ai.provider.hasUsableAuth
import app.amber.ai.registry.ModelRegistry
import app.amber.ai.registry.ReasoningProfile
import app.amber.core.ai.mcp.McpServerConfig
import app.amber.core.ai.prompts.DEFAULT_COMPRESS_PROMPT
import app.amber.core.ai.prompts.DEFAULT_OCR_PROMPT
import app.amber.core.ai.prompts.DEFAULT_SUGGESTION_PROMPT
import app.amber.core.ai.prompts.DEFAULT_TITLE_PROMPT
import app.amber.core.ai.prompts.LEARNING_MODE_PROMPT
import app.amber.core.model.LocalToolOption
import app.amber.core.model.MainAgentToolProfile
import app.amber.core.model.AssistantRegex
import app.amber.ai.ui.UIMessage
import app.amber.feature.live.LiveModeSetting
import app.amber.feature.modelcouncil.ModelCouncilRuntimeSetting
import app.amber.feature.board.TodayBoardSetting
import app.amber.feature.subagent.SubAgentRuntimeSetting
import app.amber.feature.terminal.TerminalRuntimeKind
import app.amber.core.ai.GenerationRetrySetting
import app.amber.core.context.CompactPolicy
import app.amber.core.memory.model.MemoryRecallSetting
import app.amber.core.memory.model.MemoryWorkerSetting
import app.amber.core.model.Avatar
import app.amber.core.model.AMBER_AGENT_ID
import app.amber.core.model.InjectionPosition
import app.amber.core.model.Lorebook
import app.amber.core.model.PromptInjection
import app.amber.core.model.QuickMessage
import app.amber.core.sync.core.SyncSettings
import app.amber.core.sync.s3.S3Config
import app.amber.core.agent.utils.JsonInstant
import app.amber.core.jev.JevSetting
import app.amber.search.SearchCommonOptions
import app.amber.search.SearchServiceOptions
import kotlin.uuid.Uuid


// Exact previous factory text, backed by frozen independent literal snapshots.
internal val PREVIOUS_DEFAULT_AMBER_SYSTEM_PROMPT: String = FROZEN_FACTORY_SYSTEM_PROMPT_V1

val DEFAULT_AMBER_SYSTEM_PROMPT: String = FROZEN_FACTORY_SYSTEM_PROMPT_V2

val Context.settingsStore by preferencesDataStore(
    name = "settings",
    produceMigrations = { emptyList() }
)


@Serializable
data class Settings(
    @Transient
    val init: Boolean = false,
    val developerMode: Boolean = false,
    val displaySetting: DisplaySetting = DisplaySetting(),
    val enableWebSearch: Boolean = true,
    val favoriteModels: List<Uuid> = emptyList(),
    val taskModels: TaskModels = TaskModels(),
    val chatModelId: Uuid = Uuid.random(),
    val titleModelId: Uuid = Uuid.random(),
    val imageGenerationModelId: Uuid = Uuid.random(),
    val titlePrompt: String = DEFAULT_TITLE_PROMPT,
    val suggestionModelId: Uuid = Uuid.random(),
    val suggestionPrompt: String = DEFAULT_SUGGESTION_PROMPT,
    val ocrModelId: Uuid = Uuid.random(),
    val ocrPrompt: String = DEFAULT_OCR_PROMPT,
    val compressModelId: Uuid = Uuid.random(),
    val compressPrompt: String = DEFAULT_COMPRESS_PROMPT,
    val modelGroupSessionDefaults: List<ModelGroupSessionDefault> = emptyList(),
    val providers: List<ProviderSetting> = DEFAULT_PROVIDERS,
    val magpieRoutes: Map<String, MagpieRoute> = emptyMap(),
    val hiddenModelIds: Map<String, Set<String>> = emptyMap(),
    // The single Amber runtime configuration is persisted as direct Settings
    // fields. LegacyAssistantProfile remains a legacy decoder only for one-time migration.
    val systemPrompt: String = DEFAULT_AMBER_SYSTEM_PROMPT,
    val temperature: Float? = null,
    val topP: Float? = null,
    val contextMessageSize: Int = 0,
    val streamOutput: Boolean = true,
    val messageTemplate: String = "{{ message }}",
    val presetMessages: List<UIMessage> = emptyList(),
    val regexes: List<AssistantRegex> = emptyList(),
    val reasoningLevel: ReasoningLevel = ReasoningLevel.AUTO,
    val maxTokens: Int? = null,
    val customHeaders: List<CustomHeader> = emptyList(),
    val customBodies: List<CustomBody> = emptyList(),
    val rememberedReasoningLevelsByModelId: Map<String, ReasoningLevel> = emptyMap(),
    val enabledSkills: Set<String> = AMBER_AGENT_REQUIRED_SKILLS,
    val enabledMcpServerIds: Set<Uuid> = emptySet(),
    val enabledModeInjectionIds: Set<Uuid> = emptySet(),
    val enabledLorebookIds: Set<Uuid> = emptySet(),
    val searchServices: List<SearchServiceOptions> = listOf(SearchServiceOptions.DEFAULT),
    val searchCommonOptions: SearchCommonOptions = SearchCommonOptions(),
    val searchServiceSelected: Int = 0,
    val searchEnabledServiceIds: List<Uuid> = searchServices.take(1).map { it.id },
    val searchBuiltinDuckDuckGoEnabled: Boolean = true,
    val searchBuiltinBingEnabled: Boolean = true,
    val searchBuiltinJinaEnabled: Boolean = true,
    val searchBuiltinWikipediaEnabled: Boolean = true,
    val searchBuiltinHackerNewsEnabled: Boolean = true,
    val searchGoogleWebViewFallbackEnabled: Boolean = true,
    val mcpServers: List<McpServerConfig> = emptyList(),
    val webDavConfig: WebDavConfig = WebDavConfig(),
    val s3Config: S3Config = S3Config(),
    val modeInjections: List<PromptInjection.ModeInjection> = DEFAULT_MODE_INJECTIONS,
    val lorebooks: List<Lorebook> = emptyList(),
    val quickMessages: List<QuickMessage> = emptyList(),
    val agentRuntime: AgentRuntimeSetting = AgentRuntimeSetting(),
    /** Jev 判断服务（独立于聊天 provider；真实 Key 只存 SecretStore）。 */
    val jev: JevSetting = JevSetting(),
    val backupReminderConfig: BackupReminderConfig = BackupReminderConfig(),
    val syncSettings: SyncSettings = SyncSettings(),
    val launchCount: Int = 0,
    val sponsorAlertDismissedAt: Int = 0,
    /**
     * [Review fix #3] Bumped once after the per-load image-model backfill
     * (gpt-image-2 into OpenAI provider, gemini-3.1-flash-image-preview into
     * Gemini provider) runs successfully. Without this, deleting the seeded
     * model would resurrect it on the next save. Persisted as
     * [PreferencesStore.SEEDED_IMAGE_MODELS_V1]; not user-facing.
     */
    val imageModelsSeededVersion: Int = 0,
    /**
     * Same one-shot pattern, for the visual-routing slash commands
     * (/draw / /svg / /diagram / /slide). Bumped as QuickMessages are
     * appended to settings.quickMessages and subscribed by the Amber profile.
     * Persisted as [PreferencesStore.SEEDED_ROUTING_QUICK_MESSAGES_V1].
     */
    val routingQuickMessagesSeededVersion: Int = 0,
) {
    companion object {
        // 构造一个用于初始化的settings, 但它不能用于保存，防止使用初始值存储
        fun dummy() = Settings(init = true)
    }
}

@Serializable
data class ModelGroupSessionDefault(
    val groupId: String,
    val reasoningLevel: ReasoningLevel = ReasoningLevel.AUTO,
    val contextMessageSize: Int = 0,
    val maxTokens: Int? = null,
)

data class ResolvedSessionDefaults(
    val reasoningLevel: ReasoningLevel,
    val contextMessageSize: Int,
    val maxTokens: Int?,
)

/**
 * 统一三档执行模式（Wave 3 方案 A）：
 * - [CAUTIOUS] 谨慎确认：仅 L0 免审批操作自动放行，L1/L2/L3 均询问。
 * - [STANDARD_AUTO] 日常自动：L0 + L1 常规本地写入自动放行，L2/L3 询问。
 * - [FULL_AUTONOMOUS] 完全托管：L0 + L1 + L2 均自动放行（向下兼容 L1 + L2），
 *   仅 L3 真正人机交互与显式禁用拦截。
 */
enum class AgentApprovalMode {
    CAUTIOUS,
    STANDARD_AUTO,
    FULL_AUTONOMOUS,
}

@Serializable
data class AgentRuntimeSetting(
    val enableCoreMemory: Boolean = true,
    val enableShortTermMemory: Boolean = true,
    val enableLongTermMemory: Boolean = true,
    val enableRecentChatsReference: Boolean = true,
    val enableTimeReminder: Boolean = false,
    val injectCurrentTimePerTurn: Boolean = true,
    val agentSoulMarkdown: String = DEFAULT_AGENT_SOUL_MARKDOWN,
    val operationPreviewMode: AgentOperationPreviewMode = AgentOperationPreviewMode.ALWAYS,
    val virtualDisplayWindowMode: VirtualDisplayWindowMode = VirtualDisplayWindowMode.FLOATING,
    val generativeUi: GenerativeUiSetting = GenerativeUiSetting(),
    val enableLiveStatusNotification: Boolean = true,
    val hideSensitiveLiveStatus: Boolean = true,
    val agentTaskBubbleEnabled: Boolean = true,
    val autoReturnToHostOnScreenGoalComplete: Boolean = true,
    val liveMode: LiveModeSetting = LiveModeSetting(),
    val maxToolLoopSteps: Int = DEFAULT_AGENT_MAX_TOOL_LOOP_STEPS,
    val autoApproveAllToolCalls: Boolean = false,
    val autoApproveHighRiskToolCalls: Boolean = false,
    /**
     * 独立透明的「智能风控复核」开关（默认关闭）。
     * 仅在用户显式开启时才允许 Jev 风控拦截（AUTO_APPROVAL_GATE / APPROVAL_TRIAGE）
     * 收紧自动批准的工具调用；默认关闭以确保「完全托管」零打扰。
     */
    val smartRiskReviewEnabled: Boolean = false,
    val terminalDefaultRuntime: TerminalRuntimeKind = TerminalRuntimeKind.BUILTIN_ALPINE,
    val terminalMaxConcurrentJobs: Int = 1,
    val terminalOutputTailChars: Int = 256 * 1024,
    val terminalInstallTimeoutMs: Long = 15 * 60_000L,
    val todayBoard: TodayBoardSetting = TodayBoardSetting(),
    val miniApp: MiniAppSetting = MiniAppSetting(),
    val contextCompaction: ContextCompactionSetting = ContextCompactionSetting(),
    val memoryRecall: MemoryRecallSetting = MemoryRecallSetting(),
    val memoryWorker: MemoryWorkerSetting = MemoryWorkerSetting(),
    val subAgent: SubAgentRuntimeSetting = SubAgentRuntimeSetting(),
    val modelCouncil: ModelCouncilRuntimeSetting = ModelCouncilRuntimeSetting(),
    val externalFileAccess: ExternalFileAccessSetting = ExternalFileAccessSetting(),
    val harnessDebug: HarnessDebugSetting = HarnessDebugSetting(),
    val speculativeToolExecution: SpeculativeToolExecutionSetting = SpeculativeToolExecutionSetting(),
    val generationRetry: GenerationRetrySetting = GenerationRetrySetting(),
    val screenAutomation: ScreenAutomationSetting = ScreenAutomationSetting(),
    val keepGenerationAliveInBackground: Boolean = true,
) {
    val approvalMode: AgentApprovalMode
        get() = when {
            autoApproveHighRiskToolCalls -> AgentApprovalMode.FULL_AUTONOMOUS
            autoApproveAllToolCalls -> AgentApprovalMode.STANDARD_AUTO
            else -> AgentApprovalMode.CAUTIOUS
        }

    fun withApprovalMode(mode: AgentApprovalMode): AgentRuntimeSetting = when (mode) {
        AgentApprovalMode.CAUTIOUS -> copy(
            autoApproveAllToolCalls = false,
            autoApproveHighRiskToolCalls = false,
        )
        AgentApprovalMode.STANDARD_AUTO -> copy(
            autoApproveAllToolCalls = true,
            autoApproveHighRiskToolCalls = false,
        )
        AgentApprovalMode.FULL_AUTONOMOUS -> copy(
            autoApproveAllToolCalls = true,
            autoApproveHighRiskToolCalls = true,
        )
    }

    companion object {
        /**
         * Fresh-install default trust tier (`dailyAuto` / [AgentApprovalMode.STANDARD_AUTO]).
         * Kept distinct from the dataclass/serialization default (`false`) so existing persisted
         * installs are never silently migrated.
         */
        fun freshInstallDefault(): AgentRuntimeSetting = AgentRuntimeSetting(
            autoApproveAllToolCalls = true,
            autoApproveHighRiskToolCalls = false,
        )
    }
}

/**
 * 手机自控的持久授权范围。
 *
 * [allowedPackages] 是唯一的多步自控入口（screen_run_goal）可以进入的应用集合；
 * 空集合 = 未授权任何应用（no_scope），必须先用 screen_add_app 显式添加。
 * 与每次调用的 package_name 不同：这里是跨任务持久、且由用户显式授权的白名单。
 */
@Serializable
data class ScreenAutomationSetting(
    val allowedPackages: List<String> = emptyList(),
) {
    fun allows(packageName: String): Boolean = packageName in allowedPackages
}

@Serializable
data class MiniAppSetting(
    val enabled: Boolean = true,
    val networkEnabled: Boolean = true,
    val externalImagesEnabled: Boolean = true,
    val searchEnabled: Boolean = true,
    val clipboardCopyEnabled: Boolean = true,
    val boardSummaryUpdateEnabled: Boolean = true,
    val hostContextEnabled: Boolean = false,
    val hostWriteEnabled: Boolean = false,
    val aiEnabled: Boolean = true,
    val sharedStoreEnabled: Boolean = true,
    val eventBusEnabled: Boolean = true,
    val launchEnabled: Boolean = true,
    val sensorEnabled: Boolean = true,
    val locationEnabled: Boolean = false,
    val clipboardReadEnabled: Boolean = false,
    /** P4 W10: global gate for the system-capability methods (haptics/device/screen/speech/share/openURL/qrcode.generate). */
    val systemCapabilitiesEnabled: Boolean = true,
    val webViewDebugEnabled: Boolean = false,
    val showSourceButton: Boolean = true,
)

@Serializable
data class GenerativeUiSetting(
    val enabled: Boolean = true,
    val maxWidgetCodeChars: Int = 20_000,
    val maxWidgetHeightDp: Int = 720,
    val enableActions: Boolean = true,
    val enableStructuredRenderers: Boolean = true,
    val enableInteractiveCharts: Boolean = true,
    val slidesMagazineFontPack: String = "source-han-serif-sc-regular",
    val slidesSwissFontPack: String = "source-han-sans-sc-regular",
    val enableSemanticGeneration: Boolean = true,
    val enableToolDirectBinding: Boolean = true,
    val enableLiveWidgets: Boolean = true,
)

@Serializable
data class HarnessDebugSetting(
    val showPermissionReasons: Boolean = false,
    val showParallelBatches: Boolean = false,
    val showCapabilitySnapshotSummary: Boolean = false,
)

@Serializable
data class SpeculativeToolExecutionSetting(
    val enabled: Boolean = false,
    val maxConcurrentTools: Int = 4,
)

@Serializable
data class ExternalFileAccessSetting(
    val enabled: Boolean = false,
    val roots: List<String> = emptyList(),
)

@Serializable
data class ContextCompactionSetting(
    val enabled: Boolean = true,
    val notifyOnly: Boolean = false,
    val precompactRatio: Float = 0.70f,
    val forceRatio: Float = 0.85f,
    val keepRecentTurns: Int = 8,
    val maxSummaryTokens: Int = 2_000,
)

fun ContextCompactionSetting.toCompactPolicy() = CompactPolicy(
    enabled = enabled,
    notifyOnly = notifyOnly,
    precompactRatio = precompactRatio,
    forceRatio = forceRatio,
    keepRecentTurns = keepRecentTurns,
    maxSummaryTokens = maxSummaryTokens,
)

@Serializable
enum class AgentOperationPreviewMode {
    @SerialName("always")
    ALWAYS,

    @SerialName("auto")
    AUTO,

    @SerialName("hidden")
    HIDDEN,
}

@Serializable
enum class VirtualDisplayWindowMode {
    @SerialName("floating")
    FLOATING,

    @SerialName("docked")
    DOCKED,
}

const val MIN_AGENT_TOOL_LOOP_STEPS = 16
const val DEFAULT_AGENT_MAX_TOOL_LOOP_STEPS = 256

/** 上限与 iOS 对齐：长任务的单轮工具循环可达数千次。 */
const val MAX_AGENT_TOOL_LOOP_STEPS = 8192

internal const val PREVIOUS_DEFAULT_AGENT_SOUL_MARKDOWN: String = FROZEN_FACTORY_AGENT_SOUL_V1

const val PREVIOUS_DEFAULT_AGENT_SOUL_MARKDOWN_V2: String = FROZEN_FACTORY_AGENT_SOUL_V2

const val DEFAULT_AGENT_SOUL_MARKDOWN: String = FROZEN_FACTORY_AGENT_SOUL_V4

internal const val PREVIOUS_DEFAULT_AGENT_SOUL_MARKDOWN_V3: String = FROZEN_FACTORY_AGENT_SOUL_V3

@Serializable
enum class ChatFontFamily {
    @SerialName("default")
    DEFAULT,
    @SerialName("serif")
    SERIF,
    @SerialName("monospace")
    MONOSPACE,
}

@Serializable
enum class TextWeight {
    @SerialName("system")
    SYSTEM,
    @SerialName("lighter")
    LIGHTER,
    @SerialName("heavier")
    HEAVIER,
}

@Serializable
enum class ReplyDeliveryMode {
    @SerialName("live")
    LIVE_STREAMING,
    @SerialName("segmented")
    SEGMENTED_BLOCKS,
}

@Serializable
enum class AgentBubbleWidthMode {
    @SerialName("standard")
    STANDARD,
    @SerialName("full_width")
    FULL_WIDTH,
}

@Serializable
data class DisplaySetting(
    val userAvatar: Avatar = Avatar.Dummy,
    val userNickname: String = "",
    val showUserAvatar: Boolean = true,
    val showAssistantBubble: Boolean = false,
    val agentBubbleWidthMode: AgentBubbleWidthMode = AgentBubbleWidthMode.STANDARD,
    val replyDeliveryMode: ReplyDeliveryMode = ReplyDeliveryMode.LIVE_STREAMING,
    val showModelName: Boolean = true,
    val showThinkingContent: Boolean = true,
    val autoCloseThinking: Boolean = true,
    val showMessageJumper: Boolean = true,
    val messageJumperOnLeft: Boolean = false,
    val fontSizeRatio: Float = 1.0f,
    val enableMessageGenerationHapticEffect: Boolean = false,
    val skipCropImage: Boolean = false,
    val enableNotificationOnMessageGeneration: Boolean = false,
    val codeBlockAutoWrap: Boolean = false,
    val codeBlockAutoCollapse: Boolean = false,
    val showLineNumbers: Boolean = false,
    val pasteLongTextAsFile: Boolean = false,
    val pasteLongTextThreshold: Int = 1000,
    val sendOnEnter: Boolean = false,
    val enableAutoScroll: Boolean = true,
    val showBottomFollowAnimation: Boolean = true,
    val enableLatexRendering: Boolean = true,
    val chatFontFamily: ChatFontFamily = ChatFontFamily.DEFAULT,
    val enableVolumeKeyScroll: Boolean = false,
    val volumeKeyScrollRatio: Float = 1.0f,
    // Graphite redesign: base family (WARM | SAGE); light/dark resolved by system mode.
    val amberBaseFamily: String = "WARM",
    // Graphite redesign: accent color (independent of base), one of the curated 5. Hex string.
    val accentColor: String = "#B8623A",
    // P8-09 主题库：当前生效的导入主题包 id（null = 未应用导入包 / 内置主题）。
    val appliedThemePackageId: String? = null,
    /** Portable iOS/Android theme recipe; absent for settings written before amber.theme.pack. */
    val themePack: ThemePackDocument? = null,
    val textWeight: TextWeight = TextWeight.SYSTEM,
) {
    /** Segmented reply delivery always keeps thinking collapsed by default, matching iOS. */
    fun effectiveShowThinkingContent(): Boolean =
        replyDeliveryMode != ReplyDeliveryMode.SEGMENTED_BLOCKS && showThinkingContent
}

@Serializable
data class WebDavConfig(
    val url: String = "",
    val username: String = "",
    val password: String = "",
    val path: String = "amber_agent_backups",
    val items: List<BackupItem> = listOf(
        BackupItem.DATABASE,
        BackupItem.FILES
    ),
) {
    @Serializable
    enum class BackupItem {
        DATABASE,
        FILES,
    }
}

@Serializable
data class BackupReminderConfig(
    val enabled: Boolean = false,
    val intervalDays: Int = 7,
    val lastBackupTime: Long = 0L,
)

fun Settings.isNotConfigured() = providers.all { it.models.isEmpty() }

fun Settings.findModelById(uuid: Uuid): Model? {
    return this.providers.findModelById(uuid)
}

fun List<ProviderSetting>.findModelById(uuid: Uuid): Model? {
    this.forEach { setting ->
        setting.models.forEach { model ->
            if (model.id == uuid) {
                return model
            }
        }
    }
    return null
}

fun Settings.getModelGroupSessionDefault(model: Model): ModelGroupSessionDefault? {
    val groupId = ModelRegistry.sessionDefaultGroupForModel(model.modelId)?.id ?: return null
    return modelGroupSessionDefaults.firstOrNull { it.groupId == groupId }
}

fun Settings.defaultReasoningLevelForModel(model: Model): ReasoningLevel {
    val groupDefault = getModelGroupSessionDefault(model)?.reasoningLevel
    return if (groupDefault != null && groupDefault != ReasoningLevel.AUTO) {
        groupDefault
    } else {
        model.defaultReasoningLevel()
    }
}

fun Model.defaultReasoningLevel(): ReasoningLevel {
    if (abilitiesExplicit && ModelAbility.REASONING !in abilities) return ReasoningLevel.OFF
    ModelRegistry.reasoningProfile(modelId)?.let { profile ->
        if (profile == ReasoningProfile.KIMI_32_FLASH) return profile.default
        return profile.default.takeIf { supportedReasoningLevels.isEmpty() || it in supportedReasoningLevels }
            ?: supportedReasoningLevels.first()
    }
    val id = modelId.lowercase()
    return when {
        id.contains("gpt") ||
            id.contains("codex") ||
            Regex("\\bo\\d+").containsMatchIn(id) -> ReasoningLevel.MEDIUM
        id.contains("deepseek") -> ReasoningLevel.HIGH
        else -> ReasoningLevel.AUTO
    }
}

fun Settings.resolveSessionDefaults(
    model: Model,
): ResolvedSessionDefaults {
    val groupDefault = getModelGroupSessionDefault(model)
    return ResolvedSessionDefaults(
        reasoningLevel = if (reasoningLevel == ReasoningLevel.AUTO) {
            defaultReasoningLevelForModel(model)
        } else {
            reasoningLevel
        },
        contextMessageSize = if (contextMessageSize == 0) {
            groupDefault?.contextMessageSize ?: contextMessageSize
        } else {
            contextMessageSize
        },
        maxTokens = maxTokens ?: groupDefault?.maxTokens,
    )
}

fun Settings.reasoningLevelForModel(
    modelId: Uuid?,
    defaultReasoningLevel: ReasoningLevel,
): ReasoningLevel {
    val remembered = modelId?.let { rememberedReasoningLevelsByModelId[it.toString()] }
    return remembered ?: if (reasoningLevel == ReasoningLevel.AUTO) {
        defaultReasoningLevel
    } else {
        reasoningLevel
    }
}

fun Settings.withReasoningLevelForModel(
    modelId: Uuid?,
    level: ReasoningLevel,
): Settings = copy(
    reasoningLevel = level,
    rememberedReasoningLevelsByModelId = if (modelId == null) {
        rememberedReasoningLevelsByModelId
    } else {
        rememberedReasoningLevelsByModelId + (modelId.toString() to level)
    },
)

fun Settings.withChatModelReasoningMemory(
    currentModelId: Uuid?,
    currentDefaultReasoningLevel: ReasoningLevel,
    selectedModelId: Uuid,
    selectedDefaultReasoningLevel: ReasoningLevel,
): Settings {
    val currentLevel = reasoningLevelForModel(currentModelId, currentDefaultReasoningLevel)
    val remembered = if (currentModelId == null) {
        rememberedReasoningLevelsByModelId
    } else {
        rememberedReasoningLevelsByModelId + (currentModelId.toString() to currentLevel)
    }
    return copy(
        chatModelId = selectedModelId,
        reasoningLevel = remembered[selectedModelId.toString()] ?: selectedDefaultReasoningLevel,
        rememberedReasoningLevelsByModelId = remembered,
    )
}

fun Settings.getCurrentChatModel(): Model? {
    return findModelById(chatModelId)
}

/**
 * Resolve the image-generation model from its single global setting owner.
 * Returns null when no usable image model is configured, in which case the
 * generate_image tool is not exposed to the main chat model.
 *
 * V3 修: 全局 imageGenerationModelId 是 non-null Uuid (默认 Uuid.random()), 用户从未设置时
 * 落到一个永远查不到 model 的随机 id 上, 然后 generate_image 工具一律抛 "not configured".
 * 同时 SettingModelPage 的 onClear 把它重置为 DEFAULT_AUTO_MODEL_ID (sentinel uuid).
 * 这两种情形 (随机 init uuid / DEFAULT_AUTO_MODEL_ID) 都视为"未配置", 显式返回 null,
 * 让 ImageGenTool 走兜底: 找第一个 IMAGE-type 模型, 否则才报错.
 */
fun Settings.getCurrentImageGenerationModel(): Model? {
    // The global setting may contain DEFAULT_AUTO_MODEL_ID or a stale Uuid.
    // 关键: resolveValid 必须 `type == IMAGE` 验证 — 用户在 picker 之外 (如手加 model 默认 CHAT)
    // 选了 chat-type id 时不要返回, 让兜底找内置 IMAGE-type (如 Codex OAuth 自带的 image model).
    // 这是用户报"deepseek/gpt5.5 都调不来 gpt-image-2"的根因 — 手加的 gpt-image-2 type=CHAT,
    // 命中第一/二级 → 当成"已配置"返回 → 但调 image API 失败.
    fun Uuid?.resolveValid(): Model? {
        if (this == null || this == DEFAULT_AUTO_MODEL_ID) return null
        return findModelById(this)?.takeIf { it.type == ModelType.IMAGE }
    }
    val globalPick = this.imageGenerationModelId.resolveValid()
    if (globalPick != null) return globalPick
    // 兜底: 全局任一有可用 auth 的 provider 暴露的 IMAGE 类型模型. 跟 SettingModelPage
    // picker 同一份 hasUsableAuth 判定 (Codex review P2 修复: 之前只看 enabled 会把
    // seed 的 gpt-image-2 暴露给没配 OpenAI key 的 user, 触发 401).
    return this.providers
        .asSequence()
        .filter { it.hasUsableAuth() }
        .flatMap { it.models.asSequence() }
        .firstOrNull { it.type == ModelType.IMAGE }
}

fun Settings.enabledModel(id: Uuid): Model? = providers.asSequence()
    .filter { it.enabled }
    .flatMap { it.models.asSequence() }
    .firstOrNull { it.id == id && it.providerOverwrite?.enabled != false }

fun Settings.resolveTaskChatModel(modelId: Uuid): Model? =
    enabledModel(modelId)?.takeIf { it.type == ModelType.CHAT }
        ?: enabledModel(chatModelId)?.takeIf { it.type == ModelType.CHAT }

/** Quick messages are global for the single Amber product. */
fun Settings.getAmberQuickMessages() = quickMessages

fun Model.findProvider(providers: List<ProviderSetting>, checkOverwrite: Boolean = true): ProviderSetting? {
    val provider = findModelProviderFromList(providers) ?: return null
    val providerOverwrite = this.providerOverwrite
    if (checkOverwrite && providerOverwrite != null) {
        return providerOverwrite.copyProvider(models = emptyList())
    }
    return provider
}

private fun Model.findModelProviderFromList(providers: List<ProviderSetting>): ProviderSetting? {
    providers.forEach { setting ->
        setting.models.forEach { model ->
            if (model.id == this.id) {
                return setting
            }
        }
    }
    return null
}

/** Legacy-only decoder defaults; production Settings never exposes this object. */
internal val DEFAULT_LEGACY_ASSISTANT_PROFILE = LegacyAssistantProfile(
    id = AMBER_AGENT_ID,
    systemPrompt = FROZEN_FACTORY_SYSTEM_PROMPT_LEGACY_V0,
    localTools = listOf(
        LocalToolOption.JavascriptEngine,
        LocalToolOption.TimeInfo,
        LocalToolOption.Clipboard,
        LocalToolOption.AskUser,
        LocalToolOption.WorkspaceFiles,
        LocalToolOption.Terminal,
        LocalToolOption.ScreenAutomation,
        LocalToolOption.SystemAccess,
        LocalToolOption.WebView,
        LocalToolOption.ICloudDrive,
    )
)

internal fun LegacyAssistantProfile.canonicalizedForAmberAgent(): LegacyAssistantProfile = copy(
    id = AMBER_AGENT_ID,
    systemPrompt = systemPrompt.replace("Amberagent", "AmberAgent"),
    localTools = (
        localTools.filterNot {
            it == LocalToolOption.WebMount || it == LocalToolOption.WebMountEval
        } + AMBER_AGENT_LOCAL_TOOLS
    ).distinct(),
    enabledSkills = enabledSkills + AMBER_AGENT_REQUIRED_SKILLS,
)

val AMBER_AGENT_LOCAL_TOOLS = listOf(
    LocalToolOption.JavascriptEngine,
    LocalToolOption.TimeInfo,
    LocalToolOption.Clipboard,
    LocalToolOption.AskUser,
    LocalToolOption.WorkspaceFiles,
    LocalToolOption.Terminal,
    LocalToolOption.ScreenAutomation,
    LocalToolOption.SystemAccess,
    LocalToolOption.WebView,
    LocalToolOption.ICloudDrive,
)

const val AMBER_MANUAL = "amber-manual"
val AMBER_AGENT_REQUIRED_SKILLS = setOf(AMBER_MANUAL, "skill-creator", "amber-ui-design", "会议准备", "监控文档")

val AMBER_AGENT_TOOL_PROFILE = MainAgentToolProfile.FULL

/** Upgrade known factory text only; custom prompts and deliberate blanks stay intact. */
internal fun Settings.withMigratedPromptDefaults(): Settings {
    val prompt = when (systemPrompt) {
        PREVIOUS_DEFAULT_AMBER_SYSTEM_PROMPT,
        DEFAULT_LEGACY_ASSISTANT_PROFILE.systemPrompt -> DEFAULT_AMBER_SYSTEM_PROMPT
        else -> systemPrompt
    }
    val soul = when (agentRuntime.agentSoulMarkdown) {
        PREVIOUS_DEFAULT_AGENT_SOUL_MARKDOWN,
        PREVIOUS_DEFAULT_AGENT_SOUL_MARKDOWN.trim(),
        PREVIOUS_DEFAULT_AGENT_SOUL_MARKDOWN_V2,
        PREVIOUS_DEFAULT_AGENT_SOUL_MARKDOWN_V2.trim(),
        PREVIOUS_DEFAULT_AGENT_SOUL_MARKDOWN_V3,
        PREVIOUS_DEFAULT_AGENT_SOUL_MARKDOWN_V3.trim() -> DEFAULT_AGENT_SOUL_MARKDOWN
        else -> agentRuntime.agentSoulMarkdown
    }
    if (prompt == systemPrompt && soul == agentRuntime.agentSoulMarkdown) return this
    return copy(systemPrompt = prompt, agentRuntime = agentRuntime.copy(agentSoulMarkdown = soul))
}

@OptIn(kotlin.uuid.ExperimentalUuidApi::class)
private val LEGACY_DEFAULT_ASSISTANT_ID =
    Uuid.parse("0950e2dc-9bd5-4801-afa3-aa887aa36b4e")

/**
 * Selects one profile from the pre-2.5 assistant list without merging fields
 * from any other entry. The selected entry wins, followed by the historical
 * Amber id, the first legacy entry, and finally the new default profile.
 */
internal fun selectLegacyAssistantProfile(
    selectedAssistantId: Uuid?,
    legacyAssistants: List<LegacyAssistantProfile>,
): LegacyAssistantProfile = (
    selectedAssistantId?.let { id -> legacyAssistants.firstOrNull { it.id == id } }
        ?: legacyAssistants.firstOrNull { it.id == LEGACY_DEFAULT_ASSISTANT_ID }
        ?: legacyAssistants.firstOrNull()
        ?: DEFAULT_LEGACY_ASSISTANT_PROFILE
    ).canonicalizedForAmberAgent()

val DEFAULT_MODE_INJECTIONS = listOf(
    PromptInjection.ModeInjection(
        id = Uuid.parse("b87eaf16-f5cd-4ac1-9e4f-b11ae3a61d74"),
        content = LEARNING_MODE_PROMPT,
        position = InjectionPosition.AFTER_SYSTEM_PROMPT,
        name = "Learning Mode"
    )
)
