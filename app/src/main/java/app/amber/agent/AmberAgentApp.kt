package app.amber.agent
import app.amber.agent.R

import android.app.Application
import android.util.Log
import androidx.core.content.edit
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.ProcessLifecycleOwner
import androidx.work.WorkManager
import com.google.firebase.Firebase
import com.google.firebase.FirebaseApp
import com.google.firebase.FirebaseOptions
import com.google.firebase.crashlytics.crashlytics
import com.google.firebase.remoteconfig.FirebaseRemoteConfig
import com.google.firebase.remoteconfig.remoteConfigSettings
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.filterNot
import kotlinx.coroutines.flow.first
import java.util.concurrent.atomic.AtomicBoolean
import app.amber.common.android.appTempFolder
import app.amber.core.di.agentInfraModule
import app.amber.core.di.agentRuntimeModule
import app.amber.core.di.appModule
import app.amber.core.di.chatModule
import app.amber.core.di.dataSourceModule
import app.amber.core.di.generationModule
import app.amber.core.di.toolExecutionModule
import app.amber.core.di.iCloudModule
import app.amber.core.di.jevModule
import app.amber.core.di.memoryModule
import app.amber.core.di.repositoryModule
import app.amber.core.di.webMountModule
import app.amber.core.di.viewModelModule
import app.amber.core.di.workspaceModule
import app.amber.core.files.FilesManager
import app.amber.core.files.SkillManager
import app.amber.feature.cron.AgentCronManager
import app.amber.feature.plugin.PluginEventRuntime
import app.amber.feature.plugin.observeSchedule
import app.amber.feature.macgateway.MacGatewayRepository
import app.amber.feature.proactive.heartbeat.LocalHeartbeatScheduler
import app.amber.feature.reminder.ReminderScheduler
import app.amber.feature.chat.impl.ChatEventProjector
import app.amber.feature.runtime.ColdStartRuntimeRecoveryGate
import app.amber.core.settings.prefs.SettingsAggregator
import app.amber.core.settings.prefs.SettingsProviderRescue
import app.amber.core.settings.secret.SettingsSecretMigrator
import app.amber.core.nativepath.NativePathBootstrap
import app.amber.core.memory.dream.MemoryDreamScheduler
import app.amber.core.sync.core.SyncArchiveManager
import app.amber.core.service.ChatService
import app.amber.feature.ui.components.ai.SubAgentDockState
import app.amber.core.utils.CrashHandler
import app.amber.core.utils.DatabaseUtil
import org.koin.android.ext.android.get
import org.koin.android.ext.koin.androidContext
import org.koin.android.ext.koin.androidLogger
import org.koin.androidx.workmanager.koin.workManagerFactory
import org.koin.core.context.startKoin

private const val TAG = "AmberAgentApp"
private const val DEFERRED_STARTUP_FALLBACK_DELAY_MS = 1_500L
private const val RETIRED_WORK_CLEANUP_DONE_PREF = "retired_work_cleanup_v1_done"
private val RETIRED_WORK_TAGS = listOf(
    "today_board_anchor",
    "today_board_incremental",
    "today_board_manual",
    "today_board_hot_list_periodic",
    "today_board_hot_list_manual",
    "deep_read_generate",
    "novel_workspace_ghostwrite",
)

class AmberAgentApp : Application() {
    private val postFirstFrameInitStarted = AtomicBoolean(false)

    private val backgroundSchedulers by lazy {
        AppBackgroundSchedulers(
            scope = get<AppScope>(),
            settings = { get<SettingsAggregator>() },
            cron = { get<AgentCronManager>() },
            reminders = { get<ReminderScheduler>() },
            memory = { get<MemoryDreamScheduler>() },
            localHeartbeat = { get<LocalHeartbeatScheduler>() },
        )
    }

    override fun onCreate() {
        super.onCreate()
        ensureFirebaseInitialized()
        startKoin {
            if (BuildConfig.DEBUG) {
                androidLogger()
            }
            androidContext(this@AmberAgentApp)
            modules(appModule, chatModule, memoryModule, iCloudModule, webMountModule, agentRuntimeModule, agentInfraModule, workspaceModule, viewModelModule, dataSourceModule, generationModule, toolExecutionModule, repositoryModule, jevModule)
            if (SyncArchiveManager.hasInterruptedFileRestore(this@AmberAgentApp)) {
                // Eager singletons start after this block; workers must also wait
                // until files match the last committed database snapshot.
                runBlocking(Dispatchers.IO) {
                    koin.get<SyncArchiveManager>().recoverInterruptedRestore()
                }
                // Archive restore may have replaced persisted theme settings; force
                // the next cold start to re-probe the minimal appearance snapshot.
                clearStartupThemeSnapshotCache()
            }
            workManagerFactory()
        }
        this.createNotificationChannel()

        // set cursor window size to 32MB
        DatabaseUtil.setCursorWindowSize(32 * 1024 * 1024)

        // install crash handler
        CrashHandler.install(this)

        // Keep the cold-start runtime recovery barrier eager so agent run admission
        // never waits for UI first-frame callbacks.
        recoverInterruptedAgentRuns()

        // Move Remote Config + NativePath switch installation off the main thread;
        // every native switch falls back safely to JVM until installed.
        initRemoteConfigAndNativePathsAsync()

        // Warm up MacGatewayRepository off the main thread on cold start so AgentSoulStore's
        // local mutation listener is bound even if the user edits persona before opening chat.
        warmupMacGatewayRepositoryAsync()

        // Attach best-effort app-level cleanup for singleton services that own process lifecycle observers.
        registerChatServiceCleanup()
        get<AppScope>().launch(Dispatchers.IO) {
            get<PluginEventRuntime>().observeSchedule(this@AmberAgentApp)
        }

        // Non-first-frame warmups and background schedulers run once after the first
        // drawn frame, with a bounded fallback so non-Activity process launches
        // (FCM, WorkManager, services) still execute them reliably.
        scheduleDeferredStartupFallback()

        // Composer.setDiagnosticStackTraceMode(ComposeStackTraceMode.Auto)
    }

    /**
     * Called once after [RouteActivity] draws its first frame to kick off
     * non-critical background warmups without competing with cold-start rendering.
     */
    internal fun notifyFirstFrameRendered() {
        runDeferredStartupOnce()
    }

    private fun scheduleDeferredStartupFallback() {
        get<AppScope>().launch(Dispatchers.Default) {
            delay(DEFERRED_STARTUP_FALLBACK_DELAY_MS)
            runDeferredStartupOnce()
        }
    }

    private fun runDeferredStartupOnce() {
        if (!postFirstFrameInitStarted.compareAndSet(false, true)) return

        // delete temp files
        deleteTempFiles()
        app.amber.core.automation.ScreenCaptureExpiryWorker.schedule(this)

        // sync upload files to DB
        syncManagedFiles()

        // Resolve the heavy ChatService/bubble dependency graph off the main thread,
        // then start the bubble controller loop on Main.immediate.
        startTaskBubbleControllerDeferred()

        // Activate SubAgentDockState after first frame so startKoin stays free of
        // synchronous Room/SubAgentManager construction on the main thread.
        activateSubAgentDockDeferred()

        // Cancel retired WorkManager tags once off the main thread.
        cancelRetiredWorkOnceDeferred()

        // install bundled agent skills
        installBuiltinSkills()

        // Reschedule persisted mobile proactive tasks & L1 local heartbeat after app startup.
        backgroundSchedulers.rescheduleCronTasks()
        backgroundSchedulers.rescheduleLocalHeartbeat()
        // Reminder owner is durable and must be reattached after every process start.
        backgroundSchedulers.rescheduleReminders()

        // Migrate the persisted shape before cached-settings rescue can write it back.
        migrateAndRescueSettings()

        // Keep Daydream background review aligned with memory settings.
        backgroundSchedulers.syncMemoryDreamTasks()

        // Increment launch count after first frame so its DataStore write does not
        // trigger an immediate second full-settings decode during cold start.
        incrementLaunchCount()
    }

    private fun initRemoteConfigAndNativePathsAsync() {
        get<AppScope>().launch(Dispatchers.IO) {
            runCatching {
                get<FirebaseRemoteConfig>().apply {
                    setConfigSettingsAsync(remoteConfigSettings {
                        minimumFetchIntervalInSeconds = 1800
                    })
                    setDefaultsAsync(R.xml.remote_config_defaults)
                    fetchAndActivate()
                }
            }.onFailure { Log.w(TAG, "FirebaseRemoteConfig init failed", it) }

            // Install the existing user-pref and Remote Config switches off the main thread.
            // Report installation failures so packaged JNI availability is not mistaken for activation.
            runCatching { get<NativePathBootstrap>().install() }
                .onFailure {
                    Log.e(TAG, "NativePathBootstrap.install failed; native path stays disabled", it)
                    runCatching { Firebase.crashlytics.recordException(it) }
                }
        }
    }

    private fun warmupMacGatewayRepositoryAsync() {
        warmupMacGatewayRepository(
            scope = get<AppScope>(),
            resolve = {
                get<MacGatewayRepository>()
                get<app.amber.feature.macgateway.CrossDeviceHandoffCoordinator>().start()
            },
            onFailure = { Log.w(TAG, "MacGatewayRepository warmup failed", it) },
        )
    }

    private fun startTaskBubbleControllerDeferred() {
        get<AppScope>().launch(Dispatchers.IO) {
            runCatching {
                val controller = get<app.amber.feature.bubble.AgentTaskBubbleController>()
                withContext(Dispatchers.Main.immediate) {
                    controller.start()
                }
            }.onFailure { Log.w(TAG, "start task bubble controller failed", it) }
        }
    }

    private fun clearStartupThemeSnapshotCache() {
        getSharedPreferences(STARTUP_THEME_PREFS_NAME, MODE_PRIVATE).edit {
            remove(STARTUP_THEME_SNAPSHOT_KNOWN_PREF)
            remove(STARTUP_THEME_REQUIRES_CUSTOM_DISPLAY_PREF)
        }
    }

    private fun activateSubAgentDockDeferred() {
        get<AppScope>().launch(Dispatchers.IO) {
            runCatching { get<SubAgentDockState>() }
                .onFailure { Log.w(TAG, "activate SubAgentDockState failed", it) }
        }
    }

    private fun cancelRetiredWorkOnceDeferred() {
        get<AppScope>().launch(Dispatchers.IO) {
            val prefs = getSharedPreferences(STARTUP_THEME_PREFS_NAME, MODE_PRIVATE)
            if (prefs.getBoolean(RETIRED_WORK_CLEANUP_DONE_PREF, false)) return@launch
            runCatching {
                // These tags were persisted by older app versions.
                val workManager = WorkManager.getInstance(this@AmberAgentApp)
                RETIRED_WORK_TAGS.forEach { tag ->
                    workManager.cancelAllWorkByTag(tag).result.get()
                }
                prefs.edit { putBoolean(RETIRED_WORK_CLEANUP_DONE_PREF, true) }
            }.onFailure { Log.w(TAG, "cancelRetiredWork failed; will retry on next launch", it) }
        }
    }

    private fun registerChatServiceCleanup() {
        ProcessLifecycleOwner.get().lifecycle.addObserver(
            LifecycleEventObserver { _, event ->
                if (event == Lifecycle.Event.ON_START) {
                    get<AppScope>().launch(Dispatchers.IO) {
                        runCatching {
                            val events = get<PluginEventRuntime>()
                            events.dispatch("on_foreground")
                            events.dispatch()
                        }.onFailure { Log.w(TAG, "Plugin foreground dispatch failed", it) }
                    }
                }
                if (event == Lifecycle.Event.ON_DESTROY) {
                    cleanupChatService()
                }
            }
        )
    }

    private fun recoverInterruptedAgentRuns() {
        val recoveryGate = get<ColdStartRuntimeRecoveryGate>()
        get<AppScope>().launch(Dispatchers.IO) {
            AppRuntimeRecovery(
                gate = recoveryGate,
                recoverDurableRuns = {
                    val flags = get<app.amber.core.settings.CapabilityFlags>()
                    if (
                        flags.isEnabled(app.amber.core.settings.Capability.DurableToolEffects) &&
                        flags.isEnabled(app.amber.core.settings.Capability.TypedRunTerminal)
                    ) {
                        get<app.amber.feature.runtime.RunRecoveryService>().recover()
                    }
                },
                replayChatEvents = {
                    get<ChatEventProjector>().replayUnfinished()
                    get<app.amber.core.service.LocalAsyncTaskCoordinator>().recoverInterruptedTasks()
                },
                recoverJsCells = {
                    val flags = get<app.amber.core.settings.CapabilityFlags>()
                    if (flags.isEnabled(app.amber.core.settings.Capability.JSCellRuntime)) {
                        get<app.amber.feature.jscell.JsCellRuntime>().recoverFromColdStart()
                    }
                },
                reportFailure = { message, error -> Log.w(TAG, message, error) },
            ).recover()
        }
    }

    private fun cleanupChatService() {
        runCatching { get<ChatService>().cleanup() }
            .onFailure { Log.w(TAG, "cleanupChatService failed", it) }
    }

    private fun incrementLaunchCount() {
        get<AppScope>().launch {
            runCatching {
                val store = get<SettingsAggregator>()
                // [M1.1.8d-3-fix] filterNot { init } 等价于 SettingsStore.settingsFlowRaw.first()
                // 的冷流挂起语义；Aggregator 的 settingsFlow 是 MutableStateFlow(dummy()) ，
                // 不过滤会立刻拿到 dummy 然后 update() 被 dummy guard 拒绝（launchCount 永 0）。
                val current = store.settingsFlow.filterNot { it.init }.first()
                store.updateLaunchCount(current.launchCount + 1)
                Log.i(TAG, "incrementLaunchCount: ${store.settingsFlow.filterNot { it.init }.first().launchCount}")
            }.onFailure {
                Log.e(TAG, "incrementLaunchCount failed", it)
            }
        }
    }

    private fun migrateAndRescueSettings() {
        get<AppScope>().launch(Dispatchers.IO) {
            val migrationVersion = runCatching { get<SettingsSecretMigrator>().migrateIfNeeded() }
                .onFailure {
                    Log.e(TAG, "Secret migration failed; legacy plaintext kept (rerunnable)", it)
                }
                .getOrNull()
            if (migrationVersion == SettingsSecretMigrator.MIGRATION_FAILED) {
                Log.w(TAG, "Secret migration deferred; checking cached provider rescue without altering legacy data")
            }
            runCatching { get<SettingsProviderRescue>().rescueIfNeeded() }
                .onFailure { Log.e(TAG, "Settings rescue failed", it) }
        }
    }

    private fun deleteTempFiles() {
        get<AppScope>().launch(Dispatchers.IO) {
            val dir = appTempFolder
            if (dir.exists()) {
                dir.deleteRecursively()
            }
        }
    }

    private fun syncManagedFiles() {
        get<AppScope>().launch(Dispatchers.IO) {
            runCatching {
                get<FilesManager>().syncFolder()
            }.onFailure {
                Log.e(TAG, "syncManagedFiles failed", it)
            }
        }
    }

    private fun installBuiltinSkills() {
        get<AppScope>().launch(Dispatchers.IO) {
            runCatching {
                get<SkillManager>().installBuiltinSkillsIfMissing()
            }.onFailure {
                Log.e(TAG, "installBuiltinSkills failed", it)
            }
        }
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        // Android ComponentCallbacks2 levels:
        // RUNNING_LOW(10) / RUNNING_CRITICAL(15) < UI_HIDDEN(20) < BACKGROUND(40)..COMPLETE(80).
        val isForegroundLowMemory = level in TRIM_MEMORY_RUNNING_LOW until TRIM_MEMORY_UI_HIDDEN
        val isBackgroundPressure = level >= TRIM_MEMORY_BACKGROUND
        if (level >= TRIM_MEMORY_UI_HIDDEN || isForegroundLowMemory) {
            app.amber.feature.ui.pages.personalagent.PersonaAvatarFrame0Cache.trimMemory()
            app.amber.ai.util.FileEncoderCache.trimMemory()
            runCatching {
                coil3.SingletonImageLoader.get(this).memoryCache?.clear()
            }
            val koin = org.koin.core.context.GlobalContext.getOrNull()
            runCatching { koin?.getOrNull<app.amber.core.ai.AILoggingManager>()?.trimMemory() }
        }
        if (isForegroundLowMemory || isBackgroundPressure) {
            app.amber.feature.ui.components.message.GenUiLivePool.coordinator.onMemoryPressure()
            val koin = org.koin.core.context.GlobalContext.getOrNull()
            koin?.getOrNull<AppScope>()?.launch(Dispatchers.Default) {
                runCatching {
                    app.amber.feature.webmount.primitives.WebViewPool.trimAllActiveIdleSessions(
                        reason = "onTrimMemory($level)",
                    )
                }
            }
        }
    }

    override fun onTerminate() {
        cleanupChatService()
        super.onTerminate()
        get<AppScope>().cancel()
    }

    private fun ensureFirebaseInitialized() {
        if (FirebaseApp.getApps(this).isNotEmpty()) return
        if (!BuildConfig.FIREBASE_LOCAL_FALLBACK_ALLOWED) {
            val message = "Firebase config is missing for ${BuildConfig.APPLICATION_ID}; release builds require a real google-services client."
            Log.e(TAG, message)
            error(message)
        }
        val options = FirebaseOptions.Builder()
            .setApplicationId("1:000000000000:android:0000000000000000000000")
            .setApiKey("local-firebase-disabled")
            .setProjectId("amberagent-local")
            .build()
        FirebaseApp.initializeApp(this, options)
        Log.w(TAG, "FirebaseApp initialized with local fallback options; google-services config is missing for this package.")
    }
}

typealias AppScope = app.amber.core.infra.AppScope

internal fun warmupMacGatewayRepository(
    scope: CoroutineScope,
    resolve: () -> Any,
    dispatcher: CoroutineDispatcher = Dispatchers.IO,
    onFailure: (Throwable) -> Unit = {},
) = scope.launch(dispatcher) {
    runCatching { resolve() }.onFailure(onFailure)
}
