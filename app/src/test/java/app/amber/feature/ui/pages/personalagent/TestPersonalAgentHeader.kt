package app.amber.feature.ui.pages.personalagent

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import androidx.test.core.app.ApplicationProvider
import app.amber.feature.prompts.AgentPersonaAvatarStore
import org.koin.compose.KoinIsolatedContext
import org.koin.dsl.koinApplication
import org.koin.dsl.module

@Composable
internal fun TestPersonalAgentHeader(topicLabel: String, onOpenWorkspace: () -> Unit) {
    val di = remember {
        koinApplication {
            modules(module { single { AgentPersonaAvatarStore(ApplicationProvider.getApplicationContext()) } })
        }
    }
    DisposableEffect(di) { onDispose { di.close() } }
    KoinIsolatedContext(di) {
        PersonalAgentTopChrome(
            topicLabel = topicLabel,
            generating = false,
            shelfOpen = false,
            shelfItemCount = 0,
            onOpenWorkspace = onOpenWorkspace,
            onOpenAgentSoul = {},
            onTopicClick = {},
            onStop = {},
            onToggleShelf = {},
        )
    }
}
