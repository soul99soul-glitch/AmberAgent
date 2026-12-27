package app.amber.core.di

import com.google.firebase.Firebase
import com.google.firebase.analytics.analytics
import com.google.firebase.crashlytics.crashlytics
import com.google.firebase.remoteconfig.remoteConfig
import kotlinx.serialization.json.Json
import app.amber.highlight.Highlighter
import app.amber.agent.AppScope
import app.amber.core.ai.AILoggingManager
import app.amber.core.event.AppEventBus
import app.amber.core.utils.EmojiData
import app.amber.core.utils.EmojiUtils
import app.amber.core.utils.JsonInstant
import android.content.Context
import app.amber.agent.data.db.dao.ProactiveCardDao
import app.amber.core.memory.store.MemoryRepository
import app.amber.core.service.ConversationPresentationRevealTracker
import app.amber.core.settings.secret.SecretStore
import app.amber.feature.macgateway.AndroidDeviceNameResolver
import app.amber.feature.macgateway.CloudProactiveRepository
import app.amber.feature.macgateway.ConversationStoreCloudDialogueSink
import app.amber.feature.macgateway.CrossDeviceHandoffCoordinator
import app.amber.feature.macgateway.MacGatewayRepository
import app.amber.feature.macgateway.ProactiveDeliveryReceipts
import app.amber.feature.macgateway.ProactiveDeepLinkInbox
import app.amber.feature.macgateway.ProactiveFeedbackExecutor
import app.amber.feature.macgateway.ProactiveNotificationPresenter
import app.amber.feature.bot.SpecialistBotStore
import app.amber.feature.notes.AgentNotesStore
import app.amber.feature.prompts.AgentPersonaAvatarStore
import app.amber.feature.prompts.AgentSoulStore
import app.amber.feature.todo.PersonalTodoStore
import app.amber.feature.voice.AmberTtsPlayer
import app.amber.feature.voice.CloudTtsClient
import app.amber.feature.voice.CloudTtsSynthesizer
import app.amber.feature.voice.VoiceCallSessionManager
import app.amber.feature.voice.VoiceSettingsStore
import okhttp3.OkHttpClient
import org.koin.dsl.module

val appModule = module {
    single { app.amber.core.automation.ScreenProcessCaptures(get<Context>()) }
    single<Json> { JsonInstant }

    single {
        Highlighter(get())
    }

    single {
        AppEventBus()
    }


    single {
        AppScope()
    }

    // AppScope is a `class AppScope : CoroutineScope`, so it registers under AppScope, not
    // Components that ask for a bare CoroutineScope share the app scope.
    single<kotlinx.coroutines.CoroutineScope> { get<AppScope>() }

    single {
        AgentSoulStore(context = get<Context>())
    }

    single {
        SpecialistBotStore(context = get<Context>())
    }

    single {
        PersonalTodoStore(context = get<Context>())
    }

    single {
        AgentNotesStore(context = get<Context>())
    }

    single { AgentPersonaAvatarStore(get(), get<AppScope>()) }

    single {
        ProactiveDeliveryReceipts(
            dao = get<ProactiveCardDao>(),
            pending = get<Context>().getSharedPreferences("pending_proactive_receipts", Context.MODE_PRIVATE),
        )
    }

    single {
        app.amber.feature.tools.VirtualScreenRemoteBridge(
            context = get(),
            screenAutomationTools = get(),
            settingsStore = getOrNull(),
            probeStore = getOrNull(),
        )
    }

    single {
        val receipts = get<ProactiveDeliveryReceipts>()
        val context: Context = get()
        val delegate = app.amber.feature.macgateway.SystemAndroidDeviceToolDelegate(
            context = context,
            mediaResolver = app.amber.feature.tools.SafeMediaSourceResolver(
                context = context,
                workspaceManager = null,
            ),
            virtualScreenBridgeProvider = { getOrNull<app.amber.feature.tools.VirtualScreenRemoteBridge>() },
        )
        MacGatewayRepository(
            context = context,
            appScope = get<AppScope>(),
            timelineSink = ConversationStoreCloudDialogueSink(get()),
            voiceMessages = get(),
            chatSync = app.amber.feature.macgateway.ChatSyncConversations(get(), get(), get(), get()),
            agentSoulStore = get<AgentSoulStore>(),
            memoryRepository = get<MemoryRepository>(),
            secretStore = get<SecretStore>(),
            onProactiveCard = receipts::insertEvent,
            deviceToolDelegate = delegate,
            blockRecords = {
                if (get<app.amber.core.settings.CapabilityFlags>().isEnabled(app.amber.core.settings.Capability.RecipeRuntime))
                    get<app.amber.feature.recipe.RecipeRegistry>().installed() else emptyList()
            },
            blockJsEnabled = {
                get<app.amber.core.settings.CapabilityFlags>().isEnabled(app.amber.core.settings.Capability.JSCellRuntime)
            },
            filesManager = get(),
            personalTodoStore = get(),
        ).also { gateway ->
            gateway.receipts.voice = { receipt ->
                app.amber.feature.voice.VoiceCallRuntimeRegistry.isActive(receipt.conversationId.toString()) &&
                    get<VoiceCallSessionManager>().enqueueReceipt(receipt)
            }
            gateway.receipts.continueChat = { receipt ->
                get<app.amber.core.service.ChatRunCoordinator>().continueReceipt(receipt.conversationId, receipt.summary)
            }
        }
    }

    single {
        ConversationPresentationRevealTracker()
    }

    single {
        val context = get<Context>()
        CrossDeviceHandoffCoordinator(
            context = context,
            appScope = get<AppScope>(),
            macGatewayRepository = get<MacGatewayRepository>(),
            conversationStore = get(),
            filesManager = get(),
            mainSessionStore = get(),
            chatServiceProvider = { get() },
            localDeviceNameProvider = { AndroidDeviceNameResolver.resolve(context) },
            revealTracker = get(),
        )
    }

    single {
        ProactiveDeepLinkInbox()
    }

    single {
        CloudProactiveRepository(
            dao = get<ProactiveCardDao>(),
            gateway = get<MacGatewayRepository>(),
            receipts = get(),
        )
    }

    single {
        ProactiveNotificationPresenter(
            context = get<Context>(),
            gatewayRepository = get<MacGatewayRepository>(),
            receipts = get<ProactiveDeliveryReceipts>(),
        )
    }

    single {
        ProactiveFeedbackExecutor(
            gatewayRepository = get<MacGatewayRepository>(),
            receipts = get<ProactiveDeliveryReceipts>(),
            presenter = get<ProactiveNotificationPresenter>(),
        )
    }

    single<EmojiData> {
        EmojiUtils.loadEmoji(get())
    }

    single {
        Firebase.crashlytics
    }

    single {
        Firebase.remoteConfig
    }

    single {
        Firebase.analytics
    }

    single {
        AILoggingManager()
    }

    single {
        VoiceSettingsStore(
            context = get<Context>(),
            secretStore = get<SecretStore>(),
        )
    }

    single { app.amber.feature.voice.VoiceReadout(get(), get(), get(), get(), get()) }
    single { app.amber.feature.voice.VoiceMessageService(get(), get(), get(), get(), get(), get()) }

    single<CloudTtsSynthesizer> {
        CloudTtsClient(baseClient = get<OkHttpClient>())
    }

    single {
        app.amber.core.service.ThermalPowerAdvisor(
            context = get<Context>(),
        )
    }

    single {
        AmberTtsPlayer(
            context = get<Context>(),
            cloudTtsClient = get<CloudTtsSynthesizer>(),
        )
    }

    single {
        VoiceCallSessionManager(
            pluginEvents = get(),
            context = get<Context>(),
            okHttpClient = get<OkHttpClient>(),
            settingsStore = get(),
            voiceSettingsStore = get(),
            ttsPlayer = get(),
            chatService = get(),
            macGatewayRepository = get(),
            agentSoulStore = get(),
            specialistBotStore = get(),
            memoryRepository = getOrNull(),
            memoryProfileStore = getOrNull(),
            todoStore = getOrNull(),
            digestLlmClient = app.amber.feature.voice.ProviderVoiceCallDigestLlmClient(
                settingsStore = get(),
                providerCatalog = get(),
            ),
        )
    }
}
