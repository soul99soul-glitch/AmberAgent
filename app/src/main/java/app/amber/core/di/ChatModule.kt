package app.amber.core.di

import android.content.Context
import app.amber.core.recap.ConversationRecapGenerator
import app.amber.core.recap.ConversationRecapStore
import app.amber.core.service.ChatService
import app.amber.core.service.ChatRunPresenter
import app.amber.core.service.ChatRunCoordinator
import app.amber.core.service.ChatApprovalActions
import app.amber.core.service.ChatRunHooksFactory
import app.amber.core.service.AiAuxiliaryGenerator
import app.amber.core.service.tools.RunToolCatalogFactory
import app.amber.core.service.tools.MemoryRunToolFactory
import app.amber.core.service.ChatStartSuggestionGenerator
import app.amber.core.service.ConversationAccess
import app.amber.core.service.ConversationStore
import app.amber.core.service.ConversationEditor
import app.amber.core.service.ChatErrorStore
import app.amber.core.service.LiveInterjectionTriager
import app.amber.core.service.LocalAsyncTaskCoordinator
import app.amber.core.service.PendingMessageQueue
import app.amber.core.infra.AppScope
import app.amber.core.service.PendingMessageStore
import app.amber.core.service.PersonaLivingStatusGenerator
import app.amber.core.service.ProviderLiveInterjectionAuxiliaryClient
import app.amber.core.service.ProviderPersonaLivingStatusClient
import app.amber.core.service.UserInputPreprocessor
import java.io.File
import org.koin.dsl.module

/**
 * Conversation data, input commands, and chat run collaborators.
 * Generation and tool execution bindings live in their dedicated modules.
 */
val chatModule = module {
    single { ChatStartSuggestionGenerator(get(), get(), get()) }

    single {
        PendingMessageStore(
            context = get(),
            json = get(),
        )
    }

    single { UserInputPreprocessor(settingsStore = get()) }

    single {
        ChatRunPresenter(
            context = get(),
            appScope = get(),
            activityStore = get(),
            liveStatusNotifier = get(),
            agentTaskScheduler = get(),
        )
    }

    single { ChatErrorStore() }
    single {
        PendingMessageQueue(
            appScope = get<AppScope>(),
            pendingMessageStore = get(),
            restoreWriteGate = get(),
        )
    }
    single {
        ConversationStore(
            conversationRepo = get(),
            settingsStore = get(),
            appScope = get<AppScope>(),
            filesManager = get(),
            pendingMessageQueue = get(),
            errorStore = get(),
            restoreWriteGate = get(),
            isMainConversation = get<app.amber.agent.PersonalAgentMainSessionStore>()::ownsMainConversation,
        )
    }
    single {
        ConversationEditor(
            context = get(),
            conversationStore = get(),
            contextRepository = get(),
            userInputPreprocessor = get(),
            filesManager = get(),
            restoreWriteGate = get(),
        )
    }

    single {
        ConversationRecapStore(
            rootDir = File(get<Context>().filesDir, ConversationRecapStore.DIRECTORY),
        )
    }

    single {
        ConversationRecapGenerator(
            context = get(),
            settingsStore = get(),
            providerCatalog = get(),
            conversationRepo = get(),
            store = get(),
        )
    }

    single {
        AiAuxiliaryGenerator(
            context = get(),
            settingsStore = get(),
            providerCatalog = get(),
            conversationStore = get(),
            restoreWriteGate = get(),
        )
    }
    single {
        ChatApprovalActions(
            context = get(),
            json = get(),
            conversationStore = get(),
            toolEffectLedger = get(),
            runTerminalStore = get(),
            runRecovery = get(),
            capabilityFlags = get(),
            capabilityPermissionStore = get(),
            restoreWriteGate = get(),
        )
    }
    single {
        ChatRunHooksFactory(
            voiceReadout = get(),
            cloudGateway = get(),
            context = get(),
            appScope = get(),
            settingsStore = get(),
            conversationStore = get(),
            pendingMessageQueue = get(),
            errorStore = get(),
            runPresenter = get(),
            approvalActions = get(),
            localTools = get(),
            subAgentManager = get(),
            screenCaptureManager = get(),
            aiAuxiliaryGenerator = get(),
            memoryExtractor = get(),
            contextEngine = get(),
            agentEventStore = get(),
            runTerminalStore = get(),
            runRecovery = get(),
            runOwnershipRegistry = get(),
            toolEffectLedger = get(),
            capabilityFlags = get(),
            responsesResumeStore = get(),
            storedResponseStopCancel = get(),
            restoreWriteGate = get(),
            recapGenerator = get(),
            recapStore = get(),
            specialistBotStore = get(),
        )
    }

    single {
        MemoryRunToolFactory(
            syncEnabled = { get<app.amber.feature.macgateway.MacGatewayRepository>().state.value.cloudFullMemorySyncEnabled },
            context = get(),
            json = get(),
            memoryRepository = get(),
            capabilityPermissionStore = get(),
        )
    }
    single {
        RunToolCatalogFactory(
            voiceMessages = get(),
            context = get(),
            settingsStore = get(),
            conversationRepo = get(),
            json = get(),
            localTools = get(),
            mcpManager = get(),
            activityStore = get(),
            skillManager = get(),
            workspaceManager = get(),
            contextEngine = get(),
            subAgentManager = get(),
            modelCouncilManager = get(),
            agentTaskScheduler = get(),
            sessionAccessGrantStore = get(),
            memoryToolFactory = get(),
            providerCatalog = get(),
            googleProvider = get(),
            openAICodexAuthStore = get(),
            grokAuthStore = get(),
            antigravityAuthStore = get(),
            openAIChatGptSiwcAuthStore = get(),
            capabilityFlags = get(),
            capabilityPermissionStore = get(),
            toolEffectLedger = get(),
            toolDispatcher = get(),
            recipeRegistry = get(),
            jsCellRuntime = get(),
            secretStore = get(),
            themePackageManager = get(),
            jevToolSemanticSearch = get(),
            agentSoulStore = get(),
            pluginToolFactory = get(),
            observabilityStore = get(),
            controlTools = { mainId, delegates ->
                val settings = get<app.amber.core.settings.prefs.SettingsAggregator>()
                val bots = get<app.amber.feature.bot.SpecialistBotStore>()
                val gateway = get<app.amber.feature.macgateway.MacGatewayRepository>()
                listOf(
                    app.amber.core.ai.tools.AppConfigTool(get(), settings, get(), bots,
                        delegates.filter { it.name in app.amber.core.ai.tools.PROVIDER_CONFIG_TOOL_NAMES }, get(), gateway,
                        delegates.filter { it.name in setOf("plugins_list", "plugin_enable", "plugin_disable") }).tool(),
                    app.amber.core.ai.tools.DataManageTool(get(), get(), bots, { settings.settingsFlow.value }, mainId,
                        gateway, get(), delegates, app.amber.core.ai.tools.ManagedRecords(get(), { get<ChatService>() },
                            get(), get(), get(), get())).tool(),
                )
            },
            voiceCallManager = { get<app.amber.feature.voice.VoiceCallSessionManager>() },
        )
    }

    single {
        PersonaLivingStatusGenerator(
            client = ProviderPersonaLivingStatusClient(
                settingsStore = get(),
                providerCatalog = get(),
            ),
        )
    }

    single {
        app.amber.core.service.ImmediateAckGenerator(
            client = app.amber.core.service.ProviderImmediateAckClient(
                settingsStore = get(),
                providerCatalog = get(),
            ),
        )
    }

    single {
        ChatRunCoordinator(
            pluginEvents = get(),
            mainSession = get(),
            context = get(),
            appScope = get(),
            settingsStore = get(),
            conversationStore = get(),
            pendingMessageQueue = get(),
            errorStore = get(),
            runPresenter = get(),
            approvalActions = get(),
            conversationEditor = get(),
            contextEngine = get(),
            screenCaptureManager = get(),
            userInputPreprocessor = get(),
            mcpManager = get(),
            agentRunner = get(),
            agentEventStore = get(),
            capabilityFlags = get(),
            toolEffectLedger = get(),
            runTerminalStore = get(),
            runRecovery = get(),
            coldStartRecoveryGate = get(),
            runOwnershipRegistry = get(),
            notificationApprovalTokens = get(),
            responsesResumeStore = get(),
            storedResponseGateway = get(),
            storedResponseStopCancel = get(),
            restoreWriteGate = get(),
            personaLivingStatusGenerator = get(),
            immediateAckGenerator = get(),
            agentSoulStore = get(),
        )
    }

    single {
        LiveInterjectionTriager(
            auxiliaryClient = ProviderLiveInterjectionAuxiliaryClient(
                settingsStore = get(),
                providerCatalog = get(),
            ),
        )
    }

    single {
        LocalAsyncTaskCoordinator(
            context = get(),
            appScope = get<AppScope>(),
            settingsStore = get(),
            conversationStore = get(),
            userInputPreprocessor = get(),
            runPresenter = get(),
            agentRunner = get(),
            agentEventStore = get(),
            runTerminalStore = get(),
            runOwnershipRegistry = get(),
            liveInterjectionTriager = get(),
            personaLivingStatusGenerator = get(),
            agentSoulStore = get(),
        ).also { coordinator ->
            get<ChatRunHooksFactory>().bindLocalAsyncTaskCoordinator(coordinator)
            val runCoordinator = get<ChatRunCoordinator>()
            runCoordinator.localScreenTasks = coordinator
            coordinator.onConversationIdle = runCoordinator::drainPendingAutoGreetIfIdle
        }
    }

    single<app.amber.feature.bot.BotMessageDispatcher> {
        app.amber.feature.bot.ChatServiceBotMessageDispatcher(
            chatServiceProvider = { get<ChatService>() },
            conversationRepository = get(),
            conversationStore = get(),
            recoveryGate = get(),
            appScope = get<AppScope>(),
        )
    }

    single {
        val media = app.amber.feature.tools.SafeMediaSourceResolver(get<Context>(), get())
        val avatars = get<app.amber.feature.prompts.AgentPersonaAvatarStore>()
        app.amber.feature.bot.BotCollaborationCoordinator(
            specialistBotStore = get(),
            mainSessionStore = get(),
            agentSoulStore = get(),
            dispatcher = get(),
            importAvatar = { path, conversationId ->
                val bytes = media.resolve(path, conversationId)
                    .readBytesCapped(app.amber.feature.prompts.MaxAnimatedImportBytes)
                avatars.importSlotBytes(bytes).bytes
            },
        )
    }

    single {
        ChatService(
            context = get(),
            runCoordinator = get(),
            settingsStore = get(),
            toolCatalogFactory = get(),
            runPresenter = get(),
            approvalActions = get(),
            hooksFactory = get(),
            aiAuxiliaryGenerator = get(),
            mcpManager = get(),
            conversationEditor = get(),
            contextEngine = get(),
            conversationStore = get(),
            pendingMessageQueue = get(),
            errorStore = get(),
            restoreWriteGate = get(),
            localAsyncTaskCoordinator = get(),
            botCollaborationCoordinator = get(),
            personalTodoStore = get(),
            agentNotesStore = get(),
        )
    }
    single<ConversationAccess> { get<ConversationStore>() }
}
