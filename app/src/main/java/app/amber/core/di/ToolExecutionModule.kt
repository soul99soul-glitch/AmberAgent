package app.amber.core.di

import android.content.Context
import app.amber.core.ai.tools.LocalTools
import app.amber.core.ai.tools.ImageGenerationLocalTools
import app.amber.feature.tools.AmberDropTools
import app.amber.feature.tools.CrossDeviceTools
import app.amber.feature.tools.MediaBridgeTools
import app.amber.feature.tools.SshKeyTools
import app.amber.feature.tools.SshProfileTools
import app.amber.feature.webmount.tools.WebMountLocalTools
import app.amber.feature.runtime.AgentToolDispatcher
import app.amber.feature.runtime.PermissionDecisionResolver
import app.amber.feature.runtime.SshApprovalTargetGuard
import app.amber.core.settings.prefs.SettingsAggregator
import app.amber.feature.runtime.defaultToolInvocationHooks
import org.koin.dsl.module

/** Local tool composition and the common permission/dispatch boundary. */
val toolExecutionModule = module {
    single {
        WebMountLocalTools(
            primitiveTools = get(),
            manager = get(),
            userSiteRegistry = get(),
        )
    }
    single {
        ImageGenerationLocalTools(
            settingsStore = get(),
            imageGenerationRepository = get(),
            conversationRepository = get(),
            activeMessages = { id ->
                get<app.amber.core.service.ConversationStore>().getConversationFlowOrNull(id)?.value?.currentMessages
            },
        )
    }
    single { SshProfileTools(sshProfileStore = get()) }
    single { SshKeyTools(sshProfileStore = get()) }
    single {
        MediaBridgeTools(
            context = get(),
            workspaceManager = get(),
            filesManager = get(),
            activityStore = get(),
        )
    }
    single {
        AmberDropTools(
            context = get(),
            macGatewayRepository = get(),
            workspaceManager = get(),
            filesManager = get(),
            activityStore = get(),
        )
    }
    single {
        CrossDeviceTools(
            context = get(),
            macGatewayRepository = get(),
            conversationStore = get(),
            workspaceManager = get(),
            filesManager = get(),
            screenAutomationTools = get(),
            activityStore = get(),
            voiceSettings = get(),
            settings = get(),
        )
    }

    single<app.amber.core.ai.tools.CloudHealthSyncReader> {
        val repo: app.amber.feature.macgateway.MacGatewayRepository = get()
        object : app.amber.core.ai.tools.CloudHealthSyncReader {
            override suspend fun getHealthSummary(
                days: Int?,
                startDate: String?,
                endDate: String?,
                deviceId: String?,
                includeWorkouts: Boolean,
            ) = repo.getCloudHealthSummary(
                days = days,
                startDate = startDate,
                endDate = endDate,
                deviceId = deviceId,
                includeWorkouts = includeWorkouts,
            )

            override suspend fun getHealthDetail(
                domain: String,
                date: String?,
                startDate: String?,
                endDate: String?,
                workoutId: String?,
                deviceId: String?,
            ) = repo.getCloudHealthDetail(
                domain = domain,
                date = date,
                startDate = startDate,
                endDate = endDate,
                workoutId = workoutId,
                deviceId = deviceId,
            )
        }
    }

    single {
        LocalTools(
            context = get(),
            workspaceTools = get(),
            terminalTools = get(),
            screenAutomationTools = get(),
            systemAccessTools = get(),
            workspaceArtifactTools = get(),
            externalFileTools = get(),
            permissionBroker = get(),
            webViewOperationStore = get(),
            iCloudDriveTools = get(),
            agentCronTools = get(),
            localHeartbeatTools = get(),
            webMountTools = get(),
            settingsStore = get(),
            imageGenerationTools = get(),
            promptConfigRepository = get(),
            healthSummaryReader = get(),
            reminderTools = get(),
            jevDecisionCoordinator = get(),
            sshProfileTools = get(),
            sshKeyTools = get(),
            mediaBridgeTools = get(),
            amberDropTools = get(),
            crossDeviceTools = get(),
            cloudHealthSyncReader = get(),
        )
    }

    single { PermissionDecisionResolver(appContext = get<Context>()) }
    single {
        val settings = get<SettingsAggregator>()
        SshApprovalTargetGuard(profiles = get(), defaultRuntime = {
            settings.settingsFlow.value.agentRuntime.terminalDefaultRuntime
        })
    }

    single {
        AgentToolDispatcher(
            json = get(),
            permissionDecisionResolver = get(),
            hooks = defaultToolInvocationHooks(),
            sshApprovalTargetGuard = get(),
            recipeRegistry = get(),
            observabilityStore = get(),
        )
    }

}
