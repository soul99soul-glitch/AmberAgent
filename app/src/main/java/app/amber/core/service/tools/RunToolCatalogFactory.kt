package app.amber.core.service.tools

import android.content.Context
import app.amber.agent.R
import app.amber.ai.core.Tool
import app.amber.ai.provider.ProviderCatalog
import app.amber.ai.provider.providers.GoogleProvider
import app.amber.ai.provider.providers.google.AntigravityAuthStore
import app.amber.ai.provider.providers.grok.GrokAuthStore
import app.amber.ai.provider.providers.openai.OpenAIChatGptSiwcAuthStore
import app.amber.ai.provider.providers.openai.OpenAICodexAuthStore
import app.amber.ai.ui.UIMessagePart
import app.amber.core.ai.mcp.McpManager
import app.amber.core.ai.mcp.createMcpTools
import app.amber.core.ai.tools.LocalTools
import app.amber.core.ai.tools.TOOL_THEME_PACK_IMPORT
import app.amber.core.ai.tools.TOOL_THEME_PACK_STATUS
import app.amber.core.ai.tools.createMcpManagementTools
import app.amber.core.ai.tools.createProviderConfigTools
import app.amber.core.ai.tools.createSearchTools
import app.amber.core.ai.tools.createSkillTools
import app.amber.core.ai.tools.AGENT_SOUL_UPDATE_TOOL_NAME
import app.amber.core.ai.tools.QUOTE_REPLY_TOOL_NAME
import app.amber.core.ai.tools.REACT_TO_MESSAGE_TOOL_NAME
import app.amber.feature.bot.BOT_COLLABORATION_TOOL_NAMES
import app.amber.feature.notes.LEAVE_NOTE_TOOL_NAME
import app.amber.feature.todo.PERSONAL_TODO_TOOL_NAMES
import app.amber.core.ai.tools.createAgentSoulTools
import app.amber.core.ai.tools.createSoulTools
import app.amber.core.ai.tools.createThemePackTools
import app.amber.core.context.ConversationContextEngine
import app.amber.core.files.SkillManager
import app.amber.core.jev.JevToolSemanticSearch
import app.amber.core.model.AMBER_AGENT_ID
import app.amber.core.model.Conversation
import app.amber.core.repository.ConversationRepository
import app.amber.core.settings.AMBER_AGENT_LOCAL_TOOLS
import app.amber.core.settings.AMBER_AGENT_TOOL_PROFILE
import app.amber.core.settings.CapabilityFlags
import app.amber.core.settings.Settings
import app.amber.core.settings.getCurrentChatModel
import app.amber.core.settings.prefs.SettingsAggregator
import app.amber.core.settings.secret.SecretStore
import app.amber.core.utils.appLocale
import app.amber.feature.history.SessionAccessGrantStore
import app.amber.feature.jscell.JsCellRuntime
import app.amber.feature.modelcouncil.ModelCouncilManager
import app.amber.feature.recipe.RecipeRegistry
import app.amber.feature.runtime.AgentToolActivityStore
import app.amber.feature.runtime.AgentToolDispatcher
import app.amber.feature.runtime.CapabilityPermissionStore
import app.amber.feature.runtime.ToolEffectLedger
import app.amber.feature.subagent.SubAgentManager
import app.amber.feature.task.AgentTaskScheduler
import app.amber.feature.tools.AgentTaskTools
import app.amber.feature.tools.ConversationContextTools
import app.amber.feature.tools.ConversationHistoryTools
import app.amber.feature.tools.ModelCouncilTools
import app.amber.feature.tools.SSH_PROFILE_WRITE_TOOL_NAMES
import app.amber.feature.tools.TOOL_SEND_TO_CHAT
import app.amber.feature.tools.SubAgentTools
import app.amber.feature.tools.ToolProfileFilter
import app.amber.feature.tools.ToolRegistry
import app.amber.feature.tools.VOICE_CALL_TOOL_NAME
import app.amber.feature.tools.VOICE_COMPANION_TOOLS
import app.amber.feature.tools.createToolSearchTool
import app.amber.feature.ui.subagent.AppSubAgentDisplayLocalizer
import app.amber.feature.ui.theme.ThemePackageManager
import app.amber.feature.voice.VoiceCallSessionManager
import app.amber.feature.workspace.WorkspaceManager
import kotlinx.coroutines.flow.first
import kotlinx.serialization.json.Json
import kotlin.uuid.Uuid

private const val WEBVIEW_SEARCH_OPEN_TOOL_NAME = "webview_search_open"

/** Composes each run's tool surface without owning conversation or execution state. */
class RunToolCatalogFactory(
    private val voiceMessages: app.amber.feature.voice.VoiceMessageService? = null,
    private val context: Context,
    private val settingsStore: SettingsAggregator,
    private val conversationRepo: ConversationRepository,
    private val json: Json,
    private val localTools: LocalTools,
    private val mcpManager: McpManager,
    private val activityStore: AgentToolActivityStore,
    private val skillManager: SkillManager,
    private val workspaceManager: WorkspaceManager,
    private val contextEngine: ConversationContextEngine,
    private val subAgentManager: SubAgentManager,
    private val modelCouncilManager: ModelCouncilManager,
    private val agentTaskScheduler: AgentTaskScheduler,
    private val sessionAccessGrantStore: SessionAccessGrantStore,
    private val memoryToolFactory: MemoryRunToolFactory,
    private val providerCatalog: ProviderCatalog,
    private val googleProvider: GoogleProvider,
    private val openAICodexAuthStore: OpenAICodexAuthStore,
    private val grokAuthStore: GrokAuthStore,
    private val antigravityAuthStore: AntigravityAuthStore,
    private val openAIChatGptSiwcAuthStore: OpenAIChatGptSiwcAuthStore? = null,
    private val capabilityFlags: CapabilityFlags? = null,
    private val capabilityPermissionStore: CapabilityPermissionStore? = null,
    private val toolEffectLedger: ToolEffectLedger? = null,
    private val toolDispatcher: AgentToolDispatcher? = null,
    private val recipeRegistry: RecipeRegistry? = null,
    private val jsCellRuntime: JsCellRuntime? = null,
    private val secretStore: SecretStore? = null,
    private val themePackageManager: ThemePackageManager? = null,
    private val jevToolSemanticSearch: JevToolSemanticSearch? = null,
    private val agentSoulStore: app.amber.feature.prompts.AgentSoulStore? = null,
    private val pluginToolFactory: app.amber.feature.plugin.PluginToolFactory? = null,
    private val observabilityStore: app.amber.feature.plugin.PluginObservabilityStore? = null,
    private val controlTools: (String, List<Tool>) -> List<Tool> = { _, _ -> emptyList() },
    private val voiceCallManager: () -> VoiceCallSessionManager,
) {
    fun createDebugRunTools(settings: Settings): List<Tool> =
        createRunTools(settings, null, casAuditEnabled = false)

    internal suspend fun createKernelRunTools(
        settings: Settings,
        conversationId: Uuid,
        runId: String?,
        conversation: Conversation,
        screenRunId: String? = runId,
        durablePath: Boolean,
        conversationProvider: () -> Conversation,
        conversationQueueTools: List<Tool>,
        autoApprovedToolNames: Set<String>,
        events: app.amber.core.agent.runtime.AgentEventWriter? = null,
        executionPolicy: app.amber.feature.runtime.ExecutionPolicy =
            app.amber.feature.runtime.ExecutionPolicy.permissive(),
        crossDeviceRoundtrip: Boolean = false,
        isVoiceTask: Boolean = false,
        isSpecialistVoice: Boolean = false,
        miniApps: app.amber.feature.miniapp.MiniAppTools? = null,
        excluded: Set<String> = emptySet(),
        storylineTool: Tool? = null,
        memoryConversationId: String = conversationId.toString(),
        enableControls: Boolean = false,
    ): List<Tool> = createRunTools(
        settings,
        conversationId,
        runId,
        screenRunId = screenRunId,
        miniApps = miniApps,
        excludedToolNames = excluded + if (crossDeviceRoundtrip) app.amber.core.service.ROUNDTRIP_EXCLUDED_TOOL_NAMES else emptySet(),
        casAuditEnabled = capabilityFlags?.isEnabled(
            app.amber.core.settings.Capability.CapabilityPermissions
        ) == true,
        conversationProvider = conversationProvider,
        conversationQueueTools = conversationQueueTools,
        storylineTool = storylineTool,
        memoryConversationId = memoryConversationId,
        enableControls = enableControls,
        isVoiceTask = isVoiceTask,
        isSpecialistVoice = isSpecialistVoice,
        recipeContext = buildRecipeRunContext(
            conversationId = conversationId,
            runId = runId,
            settings = settings,
            conversation = conversation,
            durablePath = durablePath,
            events = events,
            autoApprovedToolNames = autoApprovedToolNames,
            executionPolicy = executionPolicy,
            crossDeviceRoundtrip = crossDeviceRoundtrip,
        ),
        // P1-7: the same run policy the recipe context carries is handed to
        // the subagent tools, so children start under the parent's sandbox.
        executionPolicy = executionPolicy,
        threadGraphEnabled = capabilityFlags?.isEnabled(
            app.amber.core.settings.Capability.ThreadGraphV2
        ) == true,
        jsCellEnabled = capabilityFlags?.isEnabled(
            app.amber.core.settings.Capability.JSCellRuntime
        ) == true,
    )

    private suspend fun buildRecipeRunContext(
        conversationId: Uuid,
        runId: String?,
        settings: Settings,
        conversation: Conversation,
        durablePath: Boolean,
        events: app.amber.core.agent.runtime.AgentEventWriter? = null,
        autoApprovedToolNames: Set<String>,
        executionPolicy: app.amber.feature.runtime.ExecutionPolicy =
            app.amber.feature.runtime.ExecutionPolicy.permissive(),
        crossDeviceRoundtrip: Boolean = false,
    ): app.amber.feature.recipe.RecipeRunContext? {
        if (toolDispatcher == null || recipeRegistry == null) return null
        if (capabilityFlags?.isEnabled(app.amber.core.settings.Capability.RecipeRuntime) != true) {
            return null
        }
        val recipeCapabilityState = if (
            capabilityFlags.isEnabled(app.amber.core.settings.Capability.CapabilityPermissions) == true &&
            capabilityPermissionStore != null
        ) {
            capabilityPermissionStore.state()
        } else {
            null
        }
        return app.amber.feature.recipe.RecipeRunContext(
            installed = recipeRegistry.installed(),
            smartRiskReviewEnabled = settings.agentRuntime.smartRiskReviewEnabled,
            dispatcher = toolDispatcher,
            runId = runId,
            conversationId = conversationId.toString(),
            ledger = if (durablePath) toolEffectLedger else null,
            events = events.takeIf { durablePath },
            autoApproveTools = settings.agentRuntime.autoApproveAllToolCalls ||
                conversation.autoApproveToolCalls ||
                crossDeviceRoundtrip,
            autoApproveHighRiskTools = settings.agentRuntime.autoApproveHighRiskToolCalls,
            autoApprovedToolNames = autoApprovedToolNames,
            capabilityPermissions = recipeCapabilityState,
            approvalHistory = capabilityPermissionStore?.takeIf { recipeCapabilityState != null },
            permissionContext = app.amber.feature.runtime.CapabilityPermissionContext(
                assistantId = AMBER_AGENT_ID.toString(),
                conversationId = conversationId.toString(),
                sessionId = runId,
            ),
            executionPolicy = executionPolicy,
            installedProvider = { recipeRegistry.installedSnapshot() },
        )
    }

    private fun createRunTools(
        settings: Settings,
        conversationId: Uuid?,
        runId: String? = null,
        screenRunId: String? = runId,
        excludedToolNames: Set<String> = emptySet(),
        miniApps: app.amber.feature.miniapp.MiniAppTools? = null,
        casAuditEnabled: Boolean = false,
        conversationProvider: (() -> Conversation)? = null,
        conversationQueueTools: List<Tool> = emptyList(),
        storylineTool: Tool? = null,
        memoryConversationId: String? = conversationId?.toString(),
        enableControls: Boolean = false,
        isVoiceTask: Boolean = false,
        isSpecialistVoice: Boolean = false,
        recipeContext: app.amber.feature.recipe.RecipeRunContext? = null,
        // P1-7: the parent run's sandbox policy — handed to SubAgentTools so
        // the children a (possibly narrowed) run starts stay under its sandbox.
        executionPolicy: app.amber.feature.runtime.ExecutionPolicy =
            app.amber.feature.runtime.ExecutionPolicy.permissive(),
        // P4-02: thread_graph_v2 gate, computed at the (suspend) call site.
        threadGraphEnabled: Boolean = false,
        // P4-03: js_cell_runtime gate, computed at the (suspend) call site.
        jsCellEnabled: Boolean = false,
    ): List<Tool> {
        // P2-04/P2-06/P2-07 audit sink: approval-history entries are recorded
        // only when the capability_permissions flag is on (same gate as the
        // P2-01 approval records). The flows still work flag-off — only the
        // audit trail is skipped (rollback rules §17.2 keep old entries).
        val casLedger = capabilityPermissionStore?.takeIf { casAuditEnabled }
            ?.let { app.amber.feature.runtime.CapabilityBackedCasLedger(it) }
        val soulTransaction = app.amber.feature.prompts.SoulImportTransaction(
            settingsStore = settingsStore,
            ledger = casLedger,
            previousStore = app.amber.feature.prompts.SoulPreviousStore(context),
        )
        val assistantLocalTools = localTools.getTools(
            options = AMBER_AGENT_LOCAL_TOOLS,
            conversationId = conversationId,
            screenRunId = screenRunId,
            runId = runId,
        )
        val themePackTools = themePackageManager?.let(::createThemePackTools).orEmpty()
        val mcpManagementTools = if (conversationId != null) {
            createMcpManagementTools(
                settingsStore = settingsStore,
                mcpManager = mcpManager,
                skillManager = skillManager,
                approvalLedger = capabilityPermissionStore
                    ?.let { app.amber.feature.runtime.CapabilityBackedCasLedger(it) },
            )
        } else {
            emptyList()
        }
        val includeWebViewFallbackGuidance = ToolProfileFilter
            .filter(assistantLocalTools, AMBER_AGENT_TOOL_PROFILE)
            .tools
            .any { it.name == WEBVIEW_SEARCH_OPEN_TOOL_NAME }
        val rawTools = buildList {
            if (!isVoiceTask && conversationId != null) voiceMessages?.let { service ->
                add(service.tool(conversationId))
                if (conversationProvider != null) add(service.playbackTool { conversationProvider().currentMessages })
            }
            if (miniApps != null) addAll(miniApps.tools())
            if (settings.enableWebSearch) {
                addAll(
                    createSearchTools(
                        settings = settings,
                        includeWebViewFallbackGuidance = includeWebViewFallbackGuidance,
                        locale = context.appLocale(),
                    )
                )
            }
            addAll(assistantLocalTools.filterNot { isVoiceTask && it.name == TOOL_SEND_TO_CHAT })
            // Status is read-only and may be used for diagnosis; keep the
            // mutating import tool out of the raw/SubAgent catalog below.
            addAll(themePackTools.filter { it.name == TOOL_THEME_PACK_STATUS })
            addAll(
                createSkillTools(
                    enabledSkills = settings.enabledSkills,
                    allSkills = skillManager.listSkills(),
                    skillManager = skillManager,
                    settingsStore = settingsStore,
                    workspaceManager = workspaceManager,
                    casLedger = casLedger,
                    runId = runId,
                )
            )
            addAll(
                createMcpTools(
                    refs = mcpManager.getAllAvailableToolRefs(),
                    call = { ref, input ->
                        val toolCallId = activityStore.startTool(
                            toolName = "mcp__${ref.serverName}__${ref.toolName}",
                            title = context.getString(R.string.tool_activity_mcp_call),
                            inputPreview = input.toString(),
                            runtime = "MCP",
                        )
                        try {
                            val result = mcpManager.callToolByRef(ref, input)
                            activityStore.complete(toolCallId, result.toolOutputPreview())
                            observabilityStore?.recordEvent(
                                kind = "mcp",
                                target = ref.serverName,
                                outcome = "delivered",
                                code = null,
                            )
                            result
                        } catch (error: Throwable) {
                            activityStore.fail(toolCallId, error)
                            observabilityStore?.recordEvent(
                                kind = "mcp",
                                target = ref.serverName,
                                outcome = "failed",
                                code = error::class.simpleName,
                            )
                            throw error
                        }
                    },
                )
            )
            addAll(memoryToolFactory.createTools(settings, runId, casAuditEnabled, memoryConversationId))
            addAll(
                createSoulTools(
                    workspaceManager = workspaceManager,
                    transaction = soulTransaction,
                    runId = runId,
                )
            )
            if (!isSpecialistVoice) {
                addAll(
                    createAgentSoulTools(
                        store = agentSoulStore ?: app.amber.feature.prompts.AgentSoulStore(context),
                    )
                )
            }
            if (conversationId != null) {
                addAll(
                    ConversationContextTools(
                        contextEngine = contextEngine,
                        conversationProvider = requireNotNull(conversationProvider),
                        settingsProvider = { settingsStore.settingsFlow.first() },
                        modelProvider = { settingsStore.settingsFlow.first().getCurrentChatModel() },
                    ).tools()
                )
                addAll(
                    ConversationHistoryTools(
                        conversationRepo = conversationRepo,
                        grantStore = sessionAccessGrantStore,
                    ).tools()
                )
                addAll(conversationQueueTools)
                add(voiceCallManager().toolForConversation(conversationId))
                if (isVoiceTask) addAll(voiceCallManager().companionTools(conversationId))
            }
            // P4-03: persistent JS cells (default OFF; first-version scope is
            // debug/advanced users). The tools are only exposed when the
            // js_cell_runtime capability flag is on; all sandbox limits,
            // whitelist enforcement and persistence live in JsCellRuntime.
            if (jsCellEnabled && jsCellRuntime != null) {
                addAll(app.amber.feature.jscell.createJsCellTools(jsCellRuntime, runId))
            }
            addAll(AgentTaskTools(agentTaskScheduler).tools())
        }
        // Apply turn exclusions before capturing the primitive registry for plugins and tool_search.
        val profileFilter = ToolProfileFilter.filter(rawTools.filterNot { it.name in excludedToolNames }, AMBER_AGENT_TOOL_PROFILE)
        val profiledRawTools = profileFilter.tools
        val baseRegistry = ToolRegistry.from(profiledRawTools)
        val baseTools = baseRegistry.tools() +
            localTools.registryIntrospectionTools(baseRegistry)
        // SSH profile writers change the credentials behind every remote shell,
        // so they stay main-conversation-only. A subagent inherits the parent
        // catalog through parentToolsForRun, which is why the writers have to
        // leave the subagent's own catalog too — otherwise a child run could
        // still reach them through its parent list. The read-only listing stays
        // available to subagents.
        // The parent still needs the voice tool. Only the inherited list loses its call-bound closure.
        val subAgentParentTools = baseTools.forSubAgentRun(inheritedFromVoiceTask = isVoiceTask)
        val subAgentRawTools = if (conversationId != null && settings.agentRuntime.subAgent.enabled) {
            profiledRawTools.forParentWithSubAgents() + SubAgentTools(
                subAgentManager = subAgentManager,
                miniApps = miniApps?.let { scoped ->
                    app.amber.feature.subagent.MiniAppDelegation(scoped.owner) { id ->
                        scoped.forChild(id).filter { baseRegistry.metadataFor(it.name) != null }
                    }
                },
                parentConversationId = conversationId,
                parentRunId = runId,
                parentPolicy = executionPolicy,
                parentToolsProvider = { subAgentParentTools },
                // A subagent receives the same logical catalog, but WebMount tools must bind
                // their lease to the internally assigned child generation scope. Rebuild only
                // the local-tool entries through the existing scoped factory; all other parent
                // tool closures keep their current identity and no model-supplied identity is trusted.
                parentToolsForRun = { childScopeId ->
                    val childScopedLocalTools = localTools.getTools(
                        options = AMBER_AGENT_LOCAL_TOOLS,
                        conversationId = conversationId,
                        runId = childScopeId,
                    ).associateBy { it.name }
                    subAgentParentTools.map { childScopedLocalTools[it.name] ?: it }
                },
                onRunFinished = { childScopeId, reason, preservePendingHandoff ->
                    localTools.endWebMountRun(
                        runId = childScopeId,
                        conversationId = conversationId.toString(),
                        reason = reason,
                        preservePendingHandoff = preservePendingHandoff,
                    )
                },
                // P4-02: thread_graph_v2 gate — off keeps the legacy tool set
                // (no subagent_followup / send_message / interrupt).
                threadGraphEnabled = threadGraphEnabled,
                displayLocalizer = AppSubAgentDisplayLocalizer(context),
            ).tools()
        } else {
            profiledRawTools
        }
        val augmentedRawTools = if (settings.agentRuntime.modelCouncil.enabled) {
            subAgentRawTools + ModelCouncilTools(
                manager = modelCouncilManager,
                workspaceManager = workspaceManager,
            ).tools()
        } else {
            subAgentRawTools
        }
        val finalRawTools = ToolProfileFilter.filter(augmentedRawTools, AMBER_AGENT_TOOL_PROFILE).tools
        val registry = ToolRegistry.from(finalRawTools)
        // P4-01: dynamically registered declarative recipes. The installed
        // snapshot comes from the round context; recipe run tools capture
        // their definition at creation, so mid-round updates never change the
        // current round. Without the recipe_runtime flag the context is null
        // and no recipe tools / import entries exist (existing behavior).
        lateinit var visibleCatalog: () -> ToolRegistry
        val pluginManagementTools = if (pluginToolFactory != null) {
            ToolProfileFilter.filter(
                pluginToolFactory.createManagementTools(
                    runId = runId,
                    catalogProvider = { visibleCatalog() },
                    primitivesProvider = { registry },
                ),
                AMBER_AGENT_TOOL_PROFILE,
            ).tools
        } else {
            emptyList()
        }
        val dynamicPluginToolsProvider: () -> List<Tool> = if (pluginToolFactory != null) {
            {
                ToolProfileFilter.filter(
                    pluginToolFactory.createDynamicPluginTools(
                        runId = runId,
                        catalogProvider = { visibleCatalog() },
                        primitivesProvider = { registry },
                    ),
                    AMBER_AGENT_TOOL_PROFILE,
                ).tools.filterNot { it.name in excludedToolNames }
            }
        } else {
            { emptyList() }
        }
        val dynamicPluginTools = dynamicPluginToolsProvider()
        fun recipeToolsFor(plugins: List<Tool>): List<Tool> {
            if (recipeContext == null || recipeRegistry == null) return emptyList()
            val leaves = if (plugins.isEmpty()) registry else ToolRegistry.from(finalRawTools + plugins)
            return app.amber.feature.recipe.RecipeToolFactory(recipeRegistry, json).createTools(
                context = recipeContext.copy(excludedToolNames = excludedToolNames),
                casLedger = casLedger,
                jsEnabled = jsCellEnabled,
                primitivesProvider = { leaves },
            ).filterNot { it.name in excludedToolNames }
        }
        val recipeTools = recipeToolsFor(dynamicPluginTools)

        // Provider 配置工具（provider_config_status / apply / refresh_models /
        // settings_set_model_slot）：仅前台 Chat 注册 —— conversationId != null
        // （createDebugRunTools 走 conversationId=null，smoke receiver 等后台路径
        // 拿不到）；且不进入基础工具目录及 profiledRawTools，
        // 因此 SubAgent 的 parentTools（来自 profiledRawTools）与 allowlist
        // 校验都不可达这四把工具。但受限 toolProfile（MINIMAL / WEB_READ 等）
        // 同样会过滤这四把工具 —— provider_config_apply 等写工具不得绕过
        // ToolProfileFilter 出现在受限 profile 的会话里。
        val providerConfigTools = if (conversationId != null && secretStore != null) {
            createProviderConfigTools(
                settingsStore = settingsStore,
                secretStore = secretStore,
                providerCatalog = providerCatalog,
                googleProvider = googleProvider,
                openAICodexAuthStore = openAICodexAuthStore,
                grokAuthStore = grokAuthStore,
                antigravityAuthStore = antigravityAuthStore,
                openAIChatGptSiwcAuthStore = openAIChatGptSiwcAuthStore,
            )
        } else {
            emptyList()
        }
        val profiledProviderConfigTools = ToolProfileFilter
            .filter(providerConfigTools, AMBER_AGENT_TOOL_PROFILE)
            .tools
        // Keep theme tools at the same foreground-only boundary as provider
        // config tools: they must not enter profiledRawTools or SubAgent tools.
        val profiledThemePackTools = if (conversationId != null) {
            ToolProfileFilter
                .filter(themePackTools.filter { it.name == TOOL_THEME_PACK_IMPORT }, AMBER_AGENT_TOOL_PROFILE)
                .tools
        } else {
            emptyList()
        }
        val profiledMcpManagementTools = ToolProfileFilter
            .filter(mcpManagementTools, AMBER_AGENT_TOOL_PROFILE)
            .tools
        val genUiForegroundTools = if (
            conversationId != null &&
            settings.agentRuntime.generativeUi.enabled &&
            settings.agentRuntime.generativeUi.enableSemanticGeneration
        ) {
            buildList {
                add(app.amber.core.ai.generative.GenUiCatalog.renderNativeUiToolDeclaration())
                if (settings.agentRuntime.generativeUi.enableLiveWidgets) {
                    add(app.amber.core.ai.generative.GenUiCatalog.renderLiveWidgetToolDeclaration())
                }
            }
        } else {
            emptyList()
        }
        val profiledGenUiTools = ToolProfileFilter
            .filter(genUiForegroundTools, AMBER_AGENT_TOOL_PROFILE)
            .tools
        val controls = if (enableControls && conversationId != null) {
            val delegates = (profiledProviderConfigTools + pluginManagementTools + recipeTools + finalRawTools)
                .filterNot { it.name in excludedToolNames }
            ToolProfileFilter.filter(controlTools(conversationId.toString(), delegates), AMBER_AGENT_TOOL_PROFILE)
                .tools.filterNot { it.name in excludedToolNames }
        } else emptyList()
        val foregroundOnlyTools = profiledProviderConfigTools + controls +
            profiledThemePackTools +
            profiledMcpManagementTools +
            profiledGenUiTools +
            listOfNotNull(storylineTool?.takeUnless { it.name in excludedToolNames })
        fun catalogTools(recipes: List<Tool>, plugins: List<Tool>) =
            finalRawTools + recipes + pluginManagementTools + plugins + foregroundOnlyTools
        val foregroundRegistry = ToolRegistry.from(catalogTools(recipeTools, dynamicPluginTools))
        val combinedDynamicToolsProvider: (() -> List<Tool>)? =
            if (recipeContext != null || pluginToolFactory != null) {
                {
                    val plugins = ToolRegistry.from(dynamicPluginToolsProvider()).tools().scopedToConversation(conversationId)
                    recipeToolsFor(plugins) + plugins
                }
            } else {
                null
            }
        fun currentTools() = dynamicPluginToolsProvider().let { catalogTools(recipeToolsFor(it), it) }
        val toolSearch = createToolSearchTool(
            foregroundRegistry,
            profile = AMBER_AGENT_TOOL_PROFILE,
            registryProvider = { ToolRegistry.from(currentTools()) },
            semanticSearch = jevToolSemanticSearch?.forRun(runId),
        ).copy(dynamicToolsProvider = combinedDynamicToolsProvider)
        val discovery = listOf(toolSearch) + localTools.registryIntrospectionTools(foregroundRegistry)
        visibleCatalog = { ToolRegistry.from(currentTools() + discovery) }
        val tools = foregroundRegistry.tools() + discovery
        return tools.scopedToConversation(conversationId)
    }

    private fun List<Tool>.scopedToConversation(conversationId: Uuid?): List<Tool> {
        val scopeId = conversationId?.toString() ?: return this
        return map { tool ->
            tool.copy(
                execute = { input ->
                    activityStore.withConversation(scopeId) {
                        tool.execute(input)
                    }
                }
            )
        }
    }

}

private val parentExcludedTools = SSH_PROFILE_WRITE_TOOL_NAMES + setOf("app_config", "data_manage") +
    AGENT_SOUL_UPDATE_TOOL_NAME +
    PERSONAL_TODO_TOOL_NAMES +
    LEAVE_NOTE_TOOL_NAME

private val subAgentExcludedTools = parentExcludedTools + app.amber.feature.tools.SEND_VOICE_MESSAGE + app.amber.feature.tools.MEDIA_PLAYBACK + BOT_COLLABORATION_TOOL_NAMES +
    REACT_TO_MESSAGE_TOOL_NAME + QUOTE_REPLY_TOOL_NAME

internal fun List<Tool>.forParentWithSubAgents(): List<Tool> = filterNot { it.name in parentExcludedTools }

internal fun List<Tool>.forSubAgentRun(inheritedFromVoiceTask: Boolean): List<Tool> = filterNot {
    it.name.startsWith("miniapp_") || it.name in subAgentExcludedTools || it.name == VOICE_CALL_TOOL_NAME || it.name in VOICE_COMPANION_TOOLS ||
        (inheritedFromVoiceTask && it.name == TOOL_SEND_TO_CHAT)
}

private fun List<UIMessagePart>.toolOutputPreview(): String =
    joinToString("\n") { part ->
        when (part) {
            is UIMessagePart.Text -> part.text
            else -> part.toString()
        }
    }.takeLast(1_600)
