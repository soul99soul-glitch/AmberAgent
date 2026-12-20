package app.amber.core.di

import app.amber.feature.tools.ExternalFileTools
import app.amber.feature.tools.WorkspaceArtifactTools
import app.amber.feature.tools.WorkspaceTools
import app.amber.feature.workspace.WorkspaceManager
import app.amber.core.context.AgentCapabilitySnapshotBuilder
import app.amber.core.context.ConversationContextEngine
import app.amber.core.context.ConversationContextRepository
import app.amber.core.font.SlidesFontRepository
import app.amber.core.infra.AppScope
import org.koin.dsl.module

/**
 * Workspace + conversation-context domain Koin module.
 *
 * Bundles:
 *  - Workspace lifecycle (WorkspaceManager / WorkspaceTools /
 *    WorkspaceArtifactTools / SlidesFontRepository) — the per-conversation
 *    sandbox + slide composition support.
 *  - Conversation context engine (ConversationContextRepository /
 *    AgentCapabilitySnapshotBuilder / ConversationContextEngine) — the
 *    M1.3.3 "ContextPlanner" layer (already in main, only DI wired here).
 *  - Generic external file tools (ExternalFileTools).
 *
 * Extracted from AppModule in M1.5 continuation.
 */
val workspaceModule = module {
    single { WorkspaceManager(get()) }

    single { WorkspaceTools(get(), get()) }

    single { ConversationContextRepository(get(), get(), get(), get()) }

    single { AgentCapabilitySnapshotBuilder(get()) }

    single { ConversationContextEngine(get(), get(), get(), get(), get(), get(), get(), get(), pluginEvents = get()) }

    single { WorkspaceArtifactTools(get(), get(), get()) }

    single {
        SlidesFontRepository(
            context = get(),
            client = get(),
            json = get(),
            appScope = get<AppScope>(),
        )
    }

    single { ExternalFileTools(get(), get(), get()) }
}
