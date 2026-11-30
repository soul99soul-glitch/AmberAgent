package app.amber.feature.ui.pages.chat

import android.app.Application
import android.content.ContextWrapper
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewModelScope
import java.util.concurrent.atomic.AtomicInteger
import app.amber.agent.data.db.fts.MessageFtsManager
import app.amber.core.agent.runtime.AgentRunId
import app.amber.core.context.CompactLifecycleState
import app.amber.core.context.ConversationContextEngine
import app.amber.core.context.ConversationContextRepository
import app.amber.core.files.FilesManager
import app.amber.core.infra.AppScope
import app.amber.core.repository.ConversationRepository
import app.amber.core.repository.FavoriteRepository
import app.amber.core.repository.FilesRepository
import app.amber.core.service.ChatError
import app.amber.core.service.ChatErrorStore
import app.amber.core.service.ChatRunCoordinator
import app.amber.core.service.ChatRunHooksFactory
import app.amber.core.service.ChatService
import app.amber.core.service.ChatStartSuggestionGenerator
import app.amber.core.service.ConversationStore
import app.amber.core.service.PendingMessageQueue
import app.amber.core.service.PendingMessageStore
import app.amber.core.settings.Settings
import app.amber.core.settings.prefs.SettingsAggregator
import app.amber.core.sync.core.SyncRestoreWriteGate
import app.amber.feature.miniapp.ConversationDraftStore
import app.amber.feature.runtime.DurableRuntimeTestBase
import app.amber.feature.runtime.OutcomeUnknownPrompt
import app.amber.review.ReflectionFixture
import com.google.firebase.analytics.FirebaseAnalytics
import kotlin.uuid.Uuid
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.serialization.json.Json
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class ChatVMLifecycleReferenceTest : DurableRuntimeTestBase() {
    @get:Rule val directory = TemporaryFolder()
    private val models = ViewModelStore()
    private var cleanup: (() -> Unit)? = null

    @Before
    fun pauseMainDispatcher() = Dispatchers.setMain(StandardTestDispatcher())

    @After
    fun closeOwners() {
        models.clear()
        cleanup?.invoke()
        Dispatchers.resetMain()
    }

    @Test
    fun conversationReferenceIsDrivenByPageAcquireReleaseAndUiFlowsUseWhileSubscribed() = runTest {
        val gate = SyncRestoreWriteGate()
        val appScope = AppScope()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val files = FilesManager(context, FilesRepository(database.managedFileDao()), appScope, gate)
        val repo = ConversationRepository(
            database.conversationDao(),
            database.messageNodeDao(),
            database.messageStatsDao(),
            database.favoriteDao(),
            database,
            files,
            MessageFtsManager(database),
            gate,
        )
        val settingsFlow = MutableStateFlow(Settings(enableWebSearch = false))
        val settings = ReflectionFixture.allocate<SettingsAggregator>()
        ReflectionFixture.set(settings, "_settingsFlow", settingsFlow)
        val queue = PendingMessageQueue(
            scope,
            PendingMessageStore(
                object : ContextWrapper(context) {
                    override fun getFilesDir() = directory.root
                },
                Json,
            ),
            gate,
        )
        val store = ConversationStore(repo, settings, scope, files, queue, ChatErrorStore(), gate)
        cleanup = {
            store.cleanup()
            queue.cleanup()
            scope.cancel()
            appScope.cancel()
        }

        val convId = Uuid.random()
        val errorsFlow = MutableStateFlow<List<ChatError>>(emptyList())
        val coordinator = ReflectionFixture.allocate<ChatRunCoordinator>()
        ReflectionFixture.set(coordinator, "conversationStore", store)
        ReflectionFixture.set(coordinator, "activeKernelRuns", MutableStateFlow(emptyMap<Uuid, AgentRunId>()))
        val engine = ReflectionFixture.allocate<ConversationContextEngine>()
        ReflectionFixture.set(engine, "compactLifecycleStates", MutableStateFlow(emptyMap<String, CompactLifecycleState>()))
        val service = ReflectionFixture.allocate<ChatService>()
        ReflectionFixture.set(service, "conversationStore", store)
        ReflectionFixture.set(service, "runCoordinator", coordinator)
        ReflectionFixture.set(service, "approvalActions", app.amber.core.service.ChatApprovalActions(context, Json, store))
        ReflectionFixture.set(service, "contextEngine", engine)
        ReflectionFixture.set(service, "hooksFactory", ReflectionFixture.allocate<ChatRunHooksFactory>())
        ReflectionFixture.set(service, "errors", errorsFlow)
        ReflectionFixture.set(service, "generationDoneFlow", MutableSharedFlow<Uuid>())
        ReflectionFixture.set(service, "outcomeUnknownFlow", MutableStateFlow(emptyMap<String, List<OutcomeUnknownPrompt>>()))

        val vm = ChatVM(
            convId.toString(),
            context as Application,
            settings,
            repo,
            service,
            ReflectionFixture.allocate<FirebaseAnalytics>(),
            files,
            FavoriteRepository(database.favoriteDao()),
            ConversationContextRepository(database.conversationCompactDao(), database.conversationContextEventDao(), repo),
            ConversationDraftStore(database.conversationDraftDao(), database.conversationDao()),
            ReflectionFixture.allocate<ChatStartSuggestionGenerator>(),
        )
        models.put("chat:$convId", vm)

        fun currentRefCount(): Int {
            val session = store.session(convId)
            val field = session::class.java.getDeclaredField("refCount").apply { isAccessible = true }
            return (field.get(session) as AtomicInteger).get()
        }

        // Constructing ChatVM does not eagerly pin a ConversationStore reference or collect UI-only flows.
        assertEquals(0, currentRefCount())
        assertEquals(0, errorsFlow.subscriptionCount.value)

        // ChatPage's DisposableEffect acquires on entry and releases cleanly on switch/dispose.
        vm.acquireConversationReference()
        assertEquals(1, currentRefCount())
        vm.releaseConversationReference()
        assertEquals(0, currentRefCount())

        // Subscribing to UI flows starts upstream collection; unsubscribing stops it after 5s timeout.
        val collectedWebSearch = mutableListOf<Boolean>()
        val collectorJob = backgroundScope.launch {
            vm.enableWebSearch.collect { collectedWebSearch += it }
        }
        val errorsCollectorJob = backgroundScope.launch {
            vm.errors.collect {}
        }
        runCurrent()
        assertTrue(errorsFlow.subscriptionCount.value >= 1)
        settingsFlow.value = Settings(enableWebSearch = true)
        runCurrent()
        assertTrue(vm.enableWebSearch.value)
        assertTrue(collectedWebSearch.last())

        collectorJob.cancel()
        errorsCollectorJob.cancel()
        advanceTimeBy(6_000L)
        runCurrent()
        assertEquals(0, errorsFlow.subscriptionCount.value)
        assertFalse(vm.viewModelScope.coroutineContext[Job]!!.isCancelled)
    }
}
