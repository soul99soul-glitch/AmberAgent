package app.amber.core.di

import android.content.Context
import app.amber.core.conversation.exchange.ConversationExchangeFileHandler
import app.amber.core.conversation.exchange.ConversationExchangeService
import app.amber.feature.miniapp.MiniAppRepository
import app.amber.feature.prompts.AgentPromptConfigRepository
import app.amber.core.files.FilesManager
import app.amber.core.files.SkillManager
import app.amber.core.repository.ConversationRepository
import app.amber.core.repository.FavoriteRepository
import app.amber.core.repository.FilesRepository
import app.amber.core.repository.ImageGenerationRepository
import app.amber.core.memory.store.MemoryRepository
import app.amber.core.memory.recall.MemoryRecallStore
import app.amber.core.sync.core.SyncRestoreWriteGate
import org.koin.dsl.module

val repositoryModule = module {
    single {
        ConversationRepository(
            conversationDAO = get(),
            messageNodeDAO = get(),
            messageStatsDAO = get(),
            favoriteDAO = get(),
            database = get(),
            filesManager = get(),
            messageFtsManager = get(),
            restoreWriteGate = get(),
            recapStore = get(),
        )
    }

    single { ConversationExchangeService(get(), get()) }

    single {
        ConversationExchangeFileHandler(
            contentResolver = get<Context>().contentResolver,
            service = get(),
        )
    }

    single {
        MemoryRepository(get(), get(), get(), get(), get(), specialistBots = get())
    }

    single {
        MemoryRecallStore(get(), get(), get())
    }

    single {
        AgentPromptConfigRepository(get())
    }

    single {
        ImageGenerationRepository(
            settingsStore = get(),
            providerCatalog = get(),
            filesManager = get(),
            promptConfigRepository = get(),
            context = get(),
            workspaceManager = get(),
            personaImage = { id ->
                val bot = get<app.amber.feature.bot.SpecialistBotStore>().findByConversationId(id.toString())
                if (bot != null) bot.avatarPath?.let { java.io.File(it).readBytes() }
                else get<app.amber.feature.prompts.AgentPersonaAvatarStore>().run {
                    awaitLoaded()
                    avatar.value
                }
            },
        )
    }

    single {
        FilesRepository(get())
    }

    single {
        FavoriteRepository(get(), get<SyncRestoreWriteGate>())
    }

    single {
        FilesManager(get(), get(), get(), get<SyncRestoreWriteGate>())
    }

    single {
        SkillManager(get(), get())
    }

    single {
        MiniAppRepository(
            context = get(),
            database = get(),
            dao = get(),
            grantDao = get(),
            versionDao = get(),
            auditLogDao = get(),
            sharedDataDao = get(),
            bots = get(),
            setting = { get<app.amber.core.settings.prefs.SettingsAggregator>().settingsFlow.value.agentRuntime.miniApp },
            json = get(),
            restoreWriteGate = get(),
        )
    }
}
