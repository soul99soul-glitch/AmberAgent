package app.amber.feature.macgateway

import app.amber.core.service.DialogueNodeAppendResult
import java.io.IOException
import android.content.Context
import android.database.ContentObserver
import android.os.Handler
import android.os.Looper
import android.provider.Settings as AndroidSettings
import android.net.ConnectivityManager
import android.net.Network
import android.os.Build
import android.util.Log
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.ProcessLifecycleOwner
import app.amber.agent.BuildConfig
import app.amber.agent.data.db.entity.ProactiveCardEntity
import app.amber.ai.ui.MessageOriginRef
import app.amber.ai.ui.MessageReplyTo
import app.amber.ai.ui.UIMessagePart
import app.amber.core.files.FilesManager
import app.amber.core.memory.store.MemoryRepository
import app.amber.core.model.Conversation
import app.amber.core.settings.secret.SecretStore
import app.amber.core.settings.secret.createAndroidSecretStore
import app.amber.feature.prompts.AgentSoulState
import app.amber.feature.prompts.AgentSoulStore
import app.amber.feature.todo.PersonalTodoStore
import com.google.firebase.FirebaseApp
import com.google.firebase.messaging.FirebaseMessaging
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.ContinuationInterceptor
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.uuid.Uuid
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainCoroutineDispatcher
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.longOrNull

private val Context.macGatewayDataStore by preferencesDataStore(name = "mac_gateway")


/**
 * The paired Mac/Cloud Gateway. Device tokens are encrypted in [SecretStore] via [GatewayTokenVault]
 * (with idempotent migration from legacy plaintext DataStore `token` entries).
 */
class MacGatewayRepository(
    private val context: Context,
    private val appScope: CoroutineScope,
    private val timelineSink: CloudDialogueTimelineSink = CloudDialogueTimelineSink.NoOp,
    private val agentSoulStore: AgentSoulStore? = null,
    private val memoryRepository: MemoryRepository? = null,
    secretStore: SecretStore = createAndroidSecretStore(context),
    private val dataStore: DataStore<Preferences> = context.macGatewayDataStore,
    foregroundFlow: StateFlow<Boolean>? = null,
    private val clientFactory: (MacGatewayConnection, String?) -> MacGatewayClient = { conn, token ->
        MacGatewayClient(conn.addrs, conn.port, conn.fingerprint, token, endpointRole = conn.role)
    },
    private val nowMs: () -> Long = { System.currentTimeMillis() },
    onProactiveCard: (suspend (ProactiveCardEntity) -> Unit)? = null,
    private val endpointRole: GatewayEndpointRole = GatewayEndpointRole.CLOUD,
    private val root: MacGatewayRepository? = null,
    private val backgroundDispatcher: CoroutineDispatcher? = null,
    deviceToolConsentStore: DeviceToolConsentStore? = null,
    private val deviceToolDelegate: AndroidDeviceToolDelegate? = null,
    private val appVersion: String = BuildConfig.VERSION_NAME,
    private val filesManager: FilesManager? = null,
    private val voiceMessages: app.amber.feature.voice.VoiceMessageService? = null,
    private val personalTodoStore: PersonalTodoStore? = null,
    deviceContextCollector: DeviceContextPresenceCollector? = null,
    deviceContextPrefStore: DeviceContextPreferenceStore? = null,
    todoSyncStateStore: TodoSyncStateStore? = null,
    private val chatSync: ChatSyncConversations? = null,
    private val blockRecords: suspend () -> List<app.amber.feature.recipe.RecipeRecord> = { emptyList() },
    private val blockJsEnabled: suspend () -> Boolean = { false },
    private val localDeviceNameProvider: () -> String = { AndroidDeviceNameResolver.resolve(context) },
) {
    internal val receipts: CrossDeviceReceipts = root?.receipts ?: CrossDeviceReceipts(nowMs)

    internal var summarizeDelivery: suspend (String) -> String? = { null }
    internal val collab = (timelineSink as? ConversationStoreCloudDialogueSink)?.let {
        CollabSession(it.ledger, receipts, CollabPreferences(context)) { input -> summarizeDelivery(input) }
    }

    internal suspend fun deliveryClient(generation: Long) = requireClient(generation)

    data class State(
        val loaded: Boolean = false,
        val generation: Long = 0L,
        val connection: MacGatewayConnection? = null,
        val status: MacGatewayStatus? = null,
        /** null until the first refresh after pairing/launch. */
        val reachable: Boolean? = null,
        val error: MacGatewayException? = null,
        /** Explicit toggle for routing main chat messages to the paired cloud `/v2/dialogue` API. */
        val cloudDialogueEnabled: Boolean = false,
        /** Capability of this pairing's /v2/dialogue/events endpoint, unknown until it answers. */
        val cloudDialogueSupported: Boolean? = null,
        /** Negotiated optional features from `X-Amber-Dialogue-Features` response header. */
        val negotiatedDialogueFeatures: Set<String>? = null,
        val cloudChatSyncEnabled: Boolean = false,
        val cloudFullMemorySyncEnabled: Boolean = false,
        val macTasks: MacTaskSnapshot = MacTaskSnapshot(),
    ) {
        val canSelectCloud: Boolean get() = connection != null && cloudDialogueSupported != false
        val isCloudDialogueActive: Boolean get() = cloudDialogueEnabled && canSelectCloud
        val supportsReplyRef: Boolean
            get() = negotiatedDialogueFeatures?.contains(CloudDialogueContract.FEATURE_REPLY_REF_V1) == true
        val supportsReaction: Boolean
            get() = negotiatedDialogueFeatures?.contains(CloudDialogueContract.FEATURE_REACTION_V1) == true
        val supportsAttachments: Boolean
            get() = negotiatedDialogueFeatures?.contains(CloudDialogueContract.FEATURE_ATTACHMENTS_V1) == true
    }

    private val tokenVault = GatewayTokenVault(secretStore)
    private val pairingMutex: Mutex = root?.pairingMutex ?: Mutex()
    private val composerMacReceiptMutex = Mutex()
    internal val deliveryGate = CollabTaskGate()
    private val pairRequestMutex: Mutex = root?.pairRequestMutex ?: Mutex()
    private val macTasksMutex = Mutex()
    private val prefix = if (endpointRole == GatewayEndpointRole.MAC) "mac_" else ""
    private val connectionKey = stringPreferencesKey("${prefix}connection")
    private val legacyTokenKey = stringPreferencesKey("${prefix}token")
    private val credentialKey = stringPreferencesKey("${prefix}credential")
    private val dialogueEnabledKey = booleanPreferencesKey("${prefix}cloud_dialogue_enabled")
    private val dialogueStateKey = stringPreferencesKey("${prefix}cloud_dialogue_state")

    private val _selectedDialogueRole: MutableStateFlow<GatewayEndpointRole?> = root?._selectedDialogueRole ?: MutableStateFlow<GatewayEndpointRole?>(null)
    val selectedDialogueRole = _selectedDialogueRole.asStateFlow()

    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state.asStateFlow()

    private val _cloudDialogueState = MutableStateFlow(CloudDialogueUiState())
    val cloudDialogueState: StateFlow<CloudDialogueUiState> = _cloudDialogueState.asStateFlow()

    private val _cloudConfigurationState = MutableStateFlow(CloudConfigurationUiState())
    val cloudConfigurationState: StateFlow<CloudConfigurationUiState> = _cloudConfigurationState.asStateFlow()

    private val _connectionGeneration = MutableStateFlow(0L)
    val connectionGeneration: StateFlow<Long> = _connectionGeneration.asStateFlow()

    private val effectiveBackgroundDispatcher: CoroutineDispatcher =
        backgroundDispatcher ?: resolveBackgroundDispatcher(appScope)
    private val backgroundScope: CoroutineScope = CoroutineScope(
        appScope.coroutineContext + SupervisorJob(appScope.coroutineContext[Job]) + effectiveBackgroundDispatcher,
    )

    private val legacyMigrationDone = CompletableDeferred<Unit>()
    private val ready = CompletableDeferred<Unit>()

    @Volatile
    private var client: MacGatewayClient? = null

    internal val storylines = CloudStorylines { client }

    private fun refreshStories(source: MacGatewayClient?, poll: Boolean = false) {
        if (source == null || client !== source || endpointRole != GatewayEndpointRole.CLOUD) return
        backgroundScope.launch {
            ready.await()
            if (client !== source) return@launch
            if (poll) requestImmediatePoll("storylines")
            storylines.refresh(source)
        }
    }

    internal suspend fun submitStoryline(generation: Long, request: StorylineRequest) {
        val source = requireClient(generation)
        check(endpointRole == GatewayEndpointRole.CLOUD && state.value.connection?.deviceId == request.localDeviceId)
        source.createStoryline(request)
        check(client === source)
        refreshStories(source)
    }

    private val pollLock = Any()
    private var cloudPollJob: Job? = null
    private val pollWakeup = Channel<Unit>(Channel.CONFLATED)
    private val immediatePollRequested = AtomicBoolean(false)
    private val immediatePollForceWhenDisabled = AtomicBoolean(false)
    private val pollExecutionMutex = Mutex()

    private val ownedForegroundFlow: MutableStateFlow<Boolean>? =
        if (foregroundFlow == null) MutableStateFlow(false) else null
    private val isForeground: StateFlow<Boolean> = foregroundFlow ?: ownedForegroundFlow!!.asStateFlow()
    val foregroundState: StateFlow<Boolean> get() = isForeground

    private val macSlot: MacGatewayRepository by lazy {
        MacGatewayRepository(
            context = context,
            appScope = appScope,
            timelineSink = timelineSink,
            secretStore = secretStore,
            dataStore = dataStore,
            foregroundFlow = isForeground,
            clientFactory = clientFactory,
            nowMs = nowMs,
            onProactiveCard = onProactiveCard,
            endpointRole = GatewayEndpointRole.MAC,
            root = this,
            backgroundDispatcher = backgroundDispatcher,
            filesManager = filesManager,
            voiceMessages = voiceMessages,
            localDeviceNameProvider = localDeviceNameProvider,
        )
    }

    fun slot(role: GatewayEndpointRole): MacGatewayRepository =
        if (role == endpointRole) this else root?.slot(role) ?: macSlot

    // Pairing changes and the pending -> replying CAS must not cross each other.
    internal suspend fun withRoundtripPairing(
        record: PendingRoundtripReply, action: suspend (MacGatewayConnection) -> Boolean,
    ): Boolean {
        val role = GatewayEndpointRole.entries.firstOrNull { it.name.equals(record.endpointRole, true) } ?: return false
        val source = slot(role)
        source.awaitReady()
        return pairingMutex.withLock {
            val connection = source.state.value.connection ?: return@withLock false
            if (source.client == null || connection.deviceId != record.pairingDeviceId ||
                connection.role != null && connection.role != role || record.sourceDeviceId == connection.deviceId
            ) return@withLock false
            action(connection)
        }
    }

    fun resolveLocalDeviceName(): String =
        AndroidDeviceNameResolver.normalize(localDeviceNameProvider())
            ?: AndroidDeviceNameResolver.DEFAULT_FALLBACK

    private val lifecycleObserver = LifecycleEventObserver { _, event ->
        when (event) {
            Lifecycle.Event.ON_START -> ownedForegroundFlow?.value = true
            Lifecycle.Event.ON_STOP -> ownedForegroundFlow?.value = false
            else -> Unit
        }
    }

    private val memorySyncStateStore: MemorySyncStateStore = DataStoreMemorySyncStateStore(dataStore)

    private val effectiveDeviceToolConsentStore: DeviceToolConsentStore =
        root?.effectiveDeviceToolConsentStore
            ?: deviceToolConsentStore
            ?: DataStoreDeviceToolConsentStore(dataStore)

    val deviceToolConsent: StateFlow<DeviceToolConsentState>
        get() = effectiveDeviceToolConsentStore.state

    private val deviceToolExecutor: AndroidDeviceToolExecutor? =
        if (endpointRole == GatewayEndpointRole.CLOUD && deviceToolDelegate != null) {
            AndroidDeviceToolExecutor(
                consentProvider = { effectiveDeviceToolConsentStore.state.value },
                delegate = deviceToolDelegate,
                isForegroundProvider = { isForeground.value },
                deviceNameProvider = { resolveLocalDeviceName() },
                nowMs = nowMs,
                peerDirectInfoProvider = { peerDirectRouter?.currentLocalPeerDirectInfo() },
                blockRecords = blockRecords,
                blockJsEnabled = blockJsEnabled,
            )
        } else {
            null
        }

    @Volatile
    private var peerDirectServiceActive: Boolean = false

    private val peerDirectTrustStore: PeerDirectTrustStore? =
        if (endpointRole == GatewayEndpointRole.CLOUD) {
            val trustFile = runCatching {
                java.io.File(context.noBackupFilesDir, "peer-direct-trust.json")
            }.getOrNull()
            PeerDirectTrustStore(storageFile = trustFile)
        } else {
            null
        }

    internal val peerDirectRouter: PeerDirectRouter? =
        if (endpointRole == GatewayEndpointRole.CLOUD && peerDirectTrustStore != null) {
            val baseDir = runCatching { context.noBackupFilesDir }.getOrNull()
                ?: runCatching { context.filesDir }.getOrNull()
                ?: java.io.File(System.getProperty("java.io.tmpdir", "/tmp"), "amber-peer-direct-fallback")
            val identityProvider: PeerDirectIdentityProvider =
                if (runCatching { java.security.KeyStore.getInstance("AndroidKeyStore") }.isSuccess &&
                    runCatching { context.noBackupFilesDir }.getOrNull() != null
                ) {
                    AndroidPeerDirectIdentityProvider(context, nowMs)
                } else {
                    InMemoryPeerDirectIdentityProvider(nowMs)
                }
            val systemDelegate = deviceToolDelegate as? SystemAndroidDeviceToolDelegate
            val bridgeProvider: () -> app.amber.feature.tools.VirtualScreenRemoteBridge? = {
                systemDelegate?.virtualScreenBridgeOrNull()
            }
            val transferManager = PeerDirectTransferManager(
                baseDir = baseDir,
                nowMs = nowMs,
                isFileReceiptAllowed = { peerId -> isPeerDirectConnected(peerId) },
                isScreenshotExpected = { session, invId ->
                    peerDirectRouter?.isExpectingScreenshot(session.sessionId, invId) == true
                },
                onTransferCommitted = { committed ->
                    if (committed.kind == "file") {
                        onPeerDirectFileReceived(committed)
                    }
                },
            )
            val invocationArbiter = PeerDirectInvocationArbiter(
                storageFile = java.io.File(baseDir, "peer-direct-invocations.json"),
                artifactCacheDir = java.io.File(baseDir, "peer-direct-exec-cache"),
                consentProvider = { effectiveDeviceToolConsentStore.state.value },
                nowMs = nowMs,
                onRemoteRunAuthorized = { domainKey, requesterId, invocationId, runId ->
                    bridgeProvider()?.takeIf { it.currentParkedRemoteRunId == runId }
                        ?.authorizeRemoteRun(domainKey, requesterId, invocationId, runId)
                },
                remoteStopValidator = { domainKey, requesterId, runId ->
                    val bridge = bridgeProvider()
                    if (bridge == null) {
                        "virtual_screen_bridge_unavailable"
                    } else if (runId == null) {
                        "run_id_required"
                    } else if (bridge.currentParkedRemoteRunId != runId) {
                        "not_remote_screen_run"
                    } else if (!bridge.isRemoteRunOwnedByPeer(domainKey, requesterId, runId)) {
                        "not_remote_screen_owner"
                    } else {
                        null
                    }
                },
            )
            val screenPublisher = PeerScreenPublisher(
                scope = backgroundScope,
                ownershipValidator = { domainKey, peerId, invocationId, runId ->
                    bridgeProvider()?.isRemoteRunOwnedBy(domainKey, peerId, invocationId, runId) == true
                },
                allowedPackagesProvider = {
                    runCatching {
                        org.koin.core.context.GlobalContext.getOrNull()
                            ?.getOrNull<app.amber.core.settings.prefs.SettingsAggregator>()
                            ?.settingsFlow?.value?.agentRuntime?.screenAutomation?.allowedPackages.orEmpty()
                    }.getOrDefault(emptyList())
                },
                consentProvider = { effectiveDeviceToolConsentStore.state.value },
                isDeviceLockedProvider = {
                    val kg = runCatching { context.getSystemService(android.app.KeyguardManager::class.java) }.getOrNull()
                    kg?.isDeviceLocked == true || kg?.isKeyguardLocked == true
                },
            )
            PeerDirectRouter(
                scope = backgroundScope,
                identityProvider = identityProvider,
                trustStore = peerDirectTrustStore,
                transferManager = transferManager,
                invocationArbiter = invocationArbiter,
                screenPublisher = screenPublisher,
                consentProvider = { effectiveDeviceToolConsentStore.state.value },
                localDeviceNameProvider = { resolveLocalDeviceName() },
                virtualScreenCapableProvider = {
                    app.amber.agent.BuildConfig.PHONE_USE_VIRTUAL_DISPLAY_ALLOWED &&
                        effectiveDeviceToolConsentStore.state.value.isAllowed(DeviceToolContract.CONSENT_VIRTUAL_SCREEN)
                },
                localNetworkPermissionGrantedProvider = { PeerDirectRouter.hasLocalNetworkPermission(context) },
                inboundToolExecutor = { item, uploader ->
                    val exec = deviceToolExecutor
                    if (exec != null) {
                        exec.executeWithArtifact(item, relayUploader = uploader)
                    } else {
                        ExecutedToolWithArtifact(
                            DeviceCallResultRequest(
                                status = DeviceToolContract.STATUS_UNSUPPORTED,
                                result = buildJsonObject { put("error", "executor_unavailable") },
                                durationMs = 0L,
                            ),
                        )
                    }
                },
                nowMs = nowMs,
            )
        } else {
            null
        }

    private val peerDirectPlatformMonitor: AndroidPeerDirectPlatformMonitor? =
        peerDirectRouter?.let { router ->
            runCatching { AndroidPeerDirectPlatformMonitor(context, router) }.getOrNull()
        }

    private val emptyPeerDirectIds = MutableStateFlow<Set<String>>(emptySet())
    val peerDirectConnectedPeerIds: StateFlow<Set<String>>
        get() = peerDirectRouter?.connectedPeerIds ?: root?.peerDirectConnectedPeerIds ?: emptyPeerDirectIds

    private val deviceToolLoop: CloudDeviceToolLoop? =
        if (endpointRole == GatewayEndpointRole.CLOUD && deviceToolExecutor != null) {
            CloudDeviceToolLoop(
                scope = backgroundScope,
                executor = deviceToolExecutor,
                consentStore = effectiveDeviceToolConsentStore,
                appVersion = appVersion,
                onUnauthorized = { transport ->
                    val rejectedClient = (transport as? MacGatewayClientDeviceToolTransport)?.client
                    if (rejectedClient != null) {
                        forget(rejectedClient, MacGatewayException.Unauthorized())
                    }
                },
                nowMs = nowMs,
                inboundCallHandler = { activeTransport, call ->
                    val router = peerDirectRouter
                    val conn = _state.value.connection
                    if (router != null && conn != null) {
                        if ((activeTransport as? MacGatewayClientDeviceToolTransport)?.client !== client) {
                            throw CancellationException("Pairing changed")
                        }
                        router.executeCloudInboundCall(
                            call = call,
                            domain = PeerDirectDomainKey.fromConnection(conn),
                            relayUploader = { req -> activeTransport.createRelayItem(req) },
                        )
                    } else {
                        deviceToolExecutor.execute(
                            item = call,
                            relayUploader = { req -> activeTransport.createRelayItem(req) },
                        )
                    }
                },
                onFullCapabilitiesSynced = { activeTransport, listResult ->
                    val sourceClient = (activeTransport as? MacGatewayClientDeviceToolTransport)?.client
                    if (sourceClient != null) applyDeviceTrust(sourceClient, listResult)
                },
                shouldPreserveRemoteVirtualScreen = {
                    val router = peerDirectRouter
                    router != null && (
                        router.invocationArbiter.hasActiveVirtualScreenOperation() ||
                            router.connectedPeerIds.value.isNotEmpty()
                        )
                },
            )
        } else {
            null
        }

    private val emptyDeviceToolLoopState = MutableStateFlow(CloudDeviceToolLoopState())
    val deviceToolLoopState: StateFlow<CloudDeviceToolLoopState>
        get() = deviceToolLoop?.state ?: root?.deviceToolLoopState ?: emptyDeviceToolLoopState

    private val soulSyncCoordinator: AgentSoulCloudSyncCoordinator? =
        agentSoulStore?.let { store ->
            AgentSoulCloudSyncCoordinator(
                store = store,
                scope = backgroundScope,
                targetProvider = { activeSoulSyncTarget() },
                onAuthFailure = { rejectedClient, error ->
                    forget(rejectedClient, error)
                },
            )
        }

    private val memorySyncCoordinator: MemoryCloudSyncCoordinator? =
        memoryRepository?.let { repo ->
            MemoryCloudSyncCoordinator(
                repository = repo,
                stateStore = memorySyncStateStore,
                scope = backgroundScope,
                targetProvider = { activeMemorySyncTarget() },
                onAuthFailure = { rejectedClient, error ->
                    forget(rejectedClient, error)
                },
                nowMs = nowMs,
            )
        }

    // -----------------------------------------------------------------------
    // Cross-Device Wave 2 state & coordinators (#3 Approvals, #4 Context, #5 Sync, #7 Handoff)
    // -----------------------------------------------------------------------

    private val approvalMutex = Mutex()
    private val taskRefreshMutex = Mutex()
    private val _deviceTasks = MutableStateFlow<Map<String, CrossDeviceTask>>(emptyMap())
    val deviceTasks = _deviceTasks.asStateFlow()
    private var approvalClockOffsetMs = 0L
    private val _pendingApprovals = MutableStateFlow<List<PendingApprovalItem>>(emptyList())
    val pendingApprovals: StateFlow<List<PendingApprovalItem>> = _pendingApprovals.asStateFlow()

    private val _approvalsSupported = MutableStateFlow(true)
    val approvalsSupported: StateFlow<Boolean> = _approvalsSupported.asStateFlow()

    @Volatile
    private var deviceApprovalReportingSupported = true

    private val _crossDeviceApprovals: MutableStateFlow<List<CrossDeviceApprovalEntry>> =
        root?._crossDeviceApprovals ?: MutableStateFlow(emptyList())
    val crossDeviceApprovals: StateFlow<List<CrossDeviceApprovalEntry>> = _crossDeviceApprovals.asStateFlow()

    private val handoffRefreshMutex = Mutex()
    private var handoffClockOffsetMs = 0L
    private val _latestHandoffs = MutableStateFlow<List<ConversationHandoffItem>>(emptyList())
    val latestHandoffs: StateFlow<List<ConversationHandoffItem>> = _latestHandoffs.asStateFlow()

    private val _handoffSupported = MutableStateFlow(true)
    val handoffSupported: StateFlow<Boolean> = _handoffSupported.asStateFlow()

    private val _crossDeviceHandoffs: MutableStateFlow<List<CrossDeviceHandoffEntry>> =
        root?._crossDeviceHandoffs ?: MutableStateFlow(emptyList())
    val crossDeviceHandoffs: StateFlow<List<CrossDeviceHandoffEntry>> = _crossDeviceHandoffs.asStateFlow()

    private val _incomingReturnResultHandoffs: MutableStateFlow<List<CrossDeviceHandoffEntry>> =
        root?._incomingReturnResultHandoffs ?: MutableStateFlow(emptyList())
    val incomingReturnResultHandoffs: StateFlow<List<CrossDeviceHandoffEntry>> =
        _incomingReturnResultHandoffs.asStateFlow()

    private val _resolvedApprovalEvents: MutableSharedFlow<ApprovalResolvedEventPayload> =
        root?._resolvedApprovalEvents ?: MutableSharedFlow(
            extraBufferCapacity = 32,
            onBufferOverflow = BufferOverflow.DROP_OLDEST,
        )
    val resolvedApprovalEvents: SharedFlow<ApprovalResolvedEventPayload> =
        _resolvedApprovalEvents.asSharedFlow()

    private val eventStreamCoordinator: CrossDeviceEventStreamCoordinator? =
        if (endpointRole == GatewayEndpointRole.CLOUD) {
            CrossDeviceEventStreamCoordinator(
                scope = backgroundScope,
                onEvent = { source, envelope ->
                    val sourceClient = (source as? MacGatewayClientEventStreamTransport)?.client ?: return@CrossDeviceEventStreamCoordinator
                    handleStreamEvent(sourceClient, envelope)
                },
                onConnected = { source ->
                    val sourceClient = (source as? MacGatewayClientEventStreamTransport)?.client ?: return@CrossDeviceEventStreamCoordinator
                    if (client === sourceClient) {
                        _crossDeviceFeatures.update { it.copy(eventStreamSupported = true) }
                        deviceToolLoop?.setEventStreamLive(true)
                        backgroundScope.launch { refreshDeviceTasks(sourceClient) }
                        reconcileCloudPolling()
                    }
                },
                onUnsupported = { source ->
                    val sourceClient = (source as? MacGatewayClientEventStreamTransport)?.client ?: return@CrossDeviceEventStreamCoordinator
                    if (client === sourceClient) {
                        _crossDeviceFeatures.update { it.copy(eventStreamSupported = false) }
                        deviceToolLoop?.setEventStreamLive(false)
                        reconcileCloudPolling()
                        reconcileWave2ForegroundWatcher()
                    }
                },
                onUnauthorized = { source ->
                    val sourceClient = (source as? MacGatewayClientEventStreamTransport)?.client ?: return@CrossDeviceEventStreamCoordinator
                    forget(sourceClient, MacGatewayException.Unauthorized())
                },
                nowMs = nowMs,
            )
        } else {
            null
        }

    private val disconnectedStreamStatus = MutableStateFlow(CrossDeviceStreamStatus())
    val eventStreamStatus: StateFlow<CrossDeviceStreamStatus>
        get() = eventStreamCoordinator?.status ?: root?.eventStreamStatus ?: disconnectedStreamStatus

    private val _remoteCheckpoints: MutableStateFlow<List<DeviceSessionCheckpoint>> =
        root?._remoteCheckpoints ?: MutableStateFlow(emptyList())
    val remoteCheckpoints: StateFlow<List<DeviceSessionCheckpoint>> = _remoteCheckpoints.asStateFlow()

    private val _latestWhisper: MutableStateFlow<ProactiveWhisperEvent?> =
        root?._latestWhisper ?: MutableStateFlow(null)
    val latestWhisper: StateFlow<ProactiveWhisperEvent?> = _latestWhisper.asStateFlow()


    private val deviceEventsCoordinator: DeviceEventsLongPollCoordinator? =
        if (endpointRole == GatewayEndpointRole.CLOUD) {
            DeviceEventsLongPollCoordinator(
                scope = backgroundScope,
                onEvent = { source, event ->
                    val sourceClient = (source as? MacGatewayClientDeviceEventsTransport)?.client
                        ?: return@DeviceEventsLongPollCoordinator
                    handleDeviceEvent(sourceClient, event)
                },
                onForegroundResume = { source ->
                    val sourceClient = (source as? MacGatewayClientDeviceEventsTransport)?.client
                        ?: return@DeviceEventsLongPollCoordinator
                    val generation = pairingMutex.withLock {
                        if (client !== sourceClient) return@DeviceEventsLongPollCoordinator
                        _connectionGeneration.value
                    }
                    refreshDeviceCheckpoints(expectedGeneration = generation)
                },
                onUnsupported = { source ->
                    val sourceClient = (source as? MacGatewayClientDeviceEventsTransport)?.client
                        ?: return@DeviceEventsLongPollCoordinator
                    pairingMutex.withLock {
                        if (client === sourceClient) {
                            _crossDeviceFeatures.update { it.copy(deviceEventsSupported = false) }
                        }
                    }
                },
                onUnauthorized = { source ->
                    val sourceClient = (source as? MacGatewayClientDeviceEventsTransport)?.client
                        ?: return@DeviceEventsLongPollCoordinator
                    forget(sourceClient, MacGatewayException.Unauthorized())
                },
                nowMs = nowMs,
            )
        } else {
            null
        }

    private val idleDeviceEventsStatus = MutableStateFlow(DeviceEventsPollStatus())
    val deviceEventsStatus: StateFlow<DeviceEventsPollStatus>
        get() = deviceEventsCoordinator?.status ?: root?.deviceEventsStatus ?: idleDeviceEventsStatus

    fun dismissLatestWhisper(whisperId: String? = null) {
        val target = root ?: this
        target._latestWhisper.update { current ->
            if (current == null || whisperId == null || current.id == whisperId) null else current
        }
    }

    fun isEventStreamConnected(): Boolean =
        eventStreamStatus.value.isConnected || deviceEventsStatus.value.isLive

    fun shouldFallbackInboxPoll(): Boolean = eventStreamStatus.value.shouldFallbackPoll(nowMs())

    private val inboxPollMutex = Mutex()
    private var lastInboxSinceMs: Long = 0L
    private val _crossDeviceFeatures = MutableStateFlow(CrossDeviceFeatureAvailability())
    val crossDeviceFeatures: StateFlow<CrossDeviceFeatureAvailability> = _crossDeviceFeatures.asStateFlow()

    private val _incomingRelayItems: MutableStateFlow<List<RelayItemMeta>> =
        root?._incomingRelayItems ?: MutableStateFlow(emptyList())
    val incomingRelayItems: StateFlow<List<RelayItemMeta>> = _incomingRelayItems.asStateFlow()

    private val _incomingCallReceipts: MutableStateFlow<List<CrossDeviceCallReceipt>> =
        root?._incomingCallReceipts ?: MutableStateFlow(emptyList())
    val incomingCallReceipts: StateFlow<List<CrossDeviceCallReceipt>> = _incomingCallReceipts.asStateFlow()

    private val _recentCrossDeviceActivities: MutableStateFlow<List<CrossDeviceActivityItem>> =
        root?._recentCrossDeviceActivities ?: MutableStateFlow(emptyList())
    val recentCrossDeviceActivities: StateFlow<List<CrossDeviceActivityItem>> = _recentCrossDeviceActivities.asStateFlow()

    private val directInbox = MutableStateFlow<List<RelayItemMeta>>(emptyList())
    private val _slotRelayItems = MutableStateFlow<List<RelayItemMeta>>(emptyList())
    private val _slotCallReceipts = MutableStateFlow<List<CrossDeviceCallReceipt>>(emptyList())
    private val screenPeekRelayIds = MutableStateFlow<Set<String>>(emptySet())
    private val activeScreenPeekTargets = MutableStateFlow<List<String?>>(emptyList())

    internal fun isToolScreenRelay(
        id: String,
        kind: String,
        mimeType: String,
        filename: String?,
        textPreview: String?,
    ): Boolean =
        RelayContract.isToolScreenImage(kind, mimeType, filename, textPreview) || id in screenPeekRelayIds.value ||
            _slotCallReceipts.value.any { it.screenRelayId() == id }

    private fun isVisibleRelayInboxItem(item: RelayItemMeta): Boolean {
        if (isToolScreenRelay(item.id, item.kind, item.mimeType, item.filename, item.textPreview)) return false
        // Old screen-peek gateways create a nameless, targeted relay before returning its ID.
        val targets = activeScreenPeekTargets.value
        return !(item.kind == RelayContract.KIND_IMAGE && item.filename.isNullOrBlank() &&
            item.targetDeviceId != null && (null in targets || item.sourceDeviceId in targets))
    }

    private val crossDeviceSyncMutex = Mutex()
    private val _crossDeviceSyncSummary = MutableStateFlow(CrossDeviceSyncSummary())
    val crossDeviceSyncSummary: StateFlow<CrossDeviceSyncSummary> = _crossDeviceSyncSummary.asStateFlow()

    private val effectiveTodoSyncStateStore: TodoSyncStateStore =
        todoSyncStateStore ?: DataStoreTodoSyncStateStore(dataStore)

    private val todoSyncCoordinator: PersonalTodoCloudSyncCoordinator? =
        if (endpointRole == GatewayEndpointRole.CLOUD && personalTodoStore != null) {
            PersonalTodoCloudSyncCoordinator(
                store = personalTodoStore,
                stateStore = effectiveTodoSyncStateStore,
                scope = backgroundScope,
                targetProvider = { activeTodoSyncTarget() },
                applyForTarget = { target, apply ->
                    // A re-pair must finish either before or after applying the old gateway's response.
                    pairingMutex.withLock {
                        val source = (target.transport as? MacGatewayClientTodoSyncTransport)?.client ?: return@withLock false
                        if (client !== source) return@withLock false
                        apply()
                        true
                    }
                },
                onAuthFailure = { rejectedTransport, error ->
                    val rejectedClient = (rejectedTransport as? MacGatewayClientTodoSyncTransport)?.client
                    if (rejectedClient != null) forget(rejectedClient, error)
                },
                nowMs = nowMs,
            )
        } else {
            null
        }

    private val deviceContextReporter: DeviceContextSnapshotReporter? =
        if (endpointRole == GatewayEndpointRole.CLOUD) {
            DeviceContextSnapshotReporter(
                collector = deviceContextCollector ?: AndroidDeviceContextPresenceCollector(context),
                prefStore = deviceContextPrefStore ?: DataStoreDeviceContextPreferenceStore(dataStore),
                notificationSource = AndroidInsightNotificationSource(context),
                scope = backgroundScope,
                transportProvider = {
                    ready.await()
                    pairingMutex.withLock { client?.let(::MacGatewayClientDeviceContextTransport) }
                },
                isForegroundProvider = { isForeground.value },
                onUnauthorized = { rejectedTransport ->
                    val rejectedClient = (rejectedTransport as? MacGatewayClientDeviceContextTransport)?.client
                    if (rejectedClient != null) forget(rejectedClient, MacGatewayException.Unauthorized())
                },
                nowMs = nowMs,
            )
        } else {
            null
        }

    private val emptyDeviceContextState = MutableStateFlow(DeviceContextReportState())
    val deviceContextState: StateFlow<DeviceContextReportState>
        get() = deviceContextReporter?.state ?: root?.deviceContextState ?: emptyDeviceContextState

    private val wave2ForegroundLock = Any()
    private var wave2ForegroundLoopJob: Job? = null
    private val deviceCallTargetsLock = Any()
    private val composerCallsKey = stringPreferencesKey("${prefix}composer_mac_calls")
    @kotlinx.serialization.Serializable
    private data class DeviceCallTarget(
        val conversationId: String, val label: String, val deviceId: String, val requestAnchor: String? = null,
    )
    private val deviceCallTargets = LinkedHashMap<String, DeviceCallTarget>()
    private val deferredComposerMacRepliesLock = Any()
    private val deferredComposerMacReplies = HashMap<String, LinkedHashMap<String, PendingComposerMacReply>>()
    private val deferredComposerMacFlushJobs = HashMap<String, Job>()

    private data class PendingComposerMacReply(
        val source: MacGatewayClient,
        val raw: DeviceReceipt,
        val target: String,
        val legacyCard: UIMessagePart.CrossDeviceCard?,
        val attachmentParts: List<UIMessagePart>,
    )

    private val cloudCoordinator: CloudDialogueCoordinator = CloudDialogueCoordinator(
        clientProvider = { activeClient() },
        timelineSink = timelineSink.scopedToHost(endpointRole),
        persistState = { persisted ->
            pairingMutex.withLock {
                if (persisted.connectionGeneration == _connectionGeneration.value) {
                    dataStore.edit { prefs ->
                        prefs[dialogueStateKey] = MacGatewayJson.encodeToString(
                            CloudDialoguePersistedState.serializer(),
                            persisted,
                        )
                    }
                }
            }
        },
        onUnauthorized = { rejectedClient -> forget(rejectedClient, MacGatewayException.Unauthorized()) },
        onProactiveCard = onProactiveCard,
        onStoryline = { refreshStories(client) },
        onDialogueSupport = ::recordDialogueSupport,
        onDialogueFeatures = ::recordDialogueFeatures,
        defaultOriginLedgerId = endpointRole.defaultOriginLedgerId,
        connectionGenerationProvider = { _connectionGeneration.value },
        onStateChanged = { uiState ->
            _cloudDialogueState.value = uiState
            reconcileCloudPolling()
        },
        onSoulRevision = { rev, source ->
            soulSyncCoordinator?.onRemoteSoulRevision(rev, source)
        },
        onMemoryRev = { rev, source ->
            memorySyncCoordinator?.onRemoteMemoryRev(rev, source)
        },
        persistScope = backgroundScope,
        voiceMessages = voiceMessages,
        loadAttachments = { source, conversationId, gatewayId, attachments ->
            filesManager?.let {
                receiveCloudDialogueAttachments(source, it, conversationId, gatewayId, attachments)
            }.orEmpty()
        },
    )

    init {
        chatSync?.store?.onChatMessagePersisted = { id, node -> requestChatSync(client, id, node) }
        if (ownedForegroundFlow != null) {
            appScope.launch(Dispatchers.Main.immediate) {
                runCatching {
                    val lifecycle = ProcessLifecycleOwner.get().lifecycle
                    ownedForegroundFlow.value = lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)
                    lifecycle.addObserver(lifecycleObserver)
                }.onFailure {
                    Log.w(TAG, "failed to observe ProcessLifecycleOwner")
                }
            }
        }

        if (endpointRole == GatewayEndpointRole.CLOUD) {
            backgroundScope.launch { pollForegroundHandoffsWhenEventStreamUnavailable() }
        }

        backgroundScope.launch {
            var previousForeground = isForeground.value
            isForeground.collect { foreground ->
                if (foreground == previousForeground) return@collect
                previousForeground = foreground
                eventStreamCoordinator?.setForeground(foreground)
                deviceEventsCoordinator?.setForeground(foreground)
                if (endpointRole == GatewayEndpointRole.CLOUD) {
                    peerDirectRouter?.setLifecycle(foreground, peerDirectServiceActive)
                    if (foreground) {
                        if (_state.value.connection != null) {
                            peerDirectPlatformMonitor?.start()
                            reconcilePeerDirectForegroundService(fromForeground = true)
                        }
                    } else if (!peerDirectServiceActive) {
                        peerDirectPlatformMonitor?.stop()
                    }
                }
                if (foreground) {
                    refreshStories(client)
                    requestChatSync(client)
                    requestImmediatePoll(REASON_FOREGROUND)
                    client?.let { source -> backgroundScope.launch { refreshDeviceTasks(source) } }
                    deviceToolLoop?.onForeground()
                    if (soulSyncCoordinator != null) {
                        backgroundScope.launch {
                            ready.await()
                            soulSyncCoordinator.reconcile(AgentSoulCloudSyncCoordinator.TRIGGER_FOREGROUND)
                        }
                    }
                    if (memorySyncCoordinator != null) {
                        backgroundScope.launch {
                            ready.await()
                            memorySyncCoordinator.syncMemory(MemoryCloudSyncCoordinator.TRIGGER_FOREGROUND)
                        }
                    }
                    if (todoSyncCoordinator != null) {
                        backgroundScope.launch {
                            ready.await()
                            todoSyncCoordinator.syncTodos(PersonalTodoCloudSyncCoordinator.TRIGGER_FOREGROUND)
                        }
                    }
                    backgroundScope.launch {
                        ready.await()
                        deviceContextReporter?.refreshNotificationAccess()
                        deviceContextReporter?.reportIfNeeded(stateTransition = true)
                        refreshPendingApprovals()
                        refreshLatestHandoffs()
                        refreshDeviceCheckpoints()
                    }
                    reconcileWave2ForegroundWatcher()
                } else {
                    deviceToolLoop?.setEventStreamLive(false)
                    reconcileCloudPolling()
                    reconcileWave2ForegroundWatcher()
                    backgroundScope.launch {
                        ready.await()
                        deviceContextReporter?.reportIfNeeded(stateTransition = true)
                    }
                }
            }
        }

        if (deviceEventsCoordinator != null) {
            backgroundScope.launch {
                deviceEventsCoordinator.status.collect {
                }
            }
        }

        if (eventStreamCoordinator != null) {
            backgroundScope.launch {
                var wasConnected = false
                eventStreamCoordinator.status.collect { streamStatus ->
                    val nowConnected = streamStatus.isConnected
                    if (wasConnected && !nowConnected) {
                        deviceToolLoop?.setEventStreamLive(false)
                        reconcileCloudPolling()
                        reconcileWave2ForegroundWatcher()
                    }
                    wasConnected = nowConnected
                }
            }
        }

        if (deviceContextReporter != null || soulSyncCoordinator != null || memorySyncCoordinator != null || todoSyncCoordinator != null) {
            registerSoulNetworkRecoveryObserver()
        }

        backgroundScope.launch {
            val prefs = if (root == null) {
                val initialPrefs = dataStore.data.first()
                val migrated = migrateLegacyConnectionIfNeeded(initialPrefs)
                legacyMigrationDone.complete(Unit)
                // Launch MAC slot initialization in parallel with CLOUD token/coordinator restore.
                slot(GatewayEndpointRole.MAC)
                if (migrated) dataStore.data.first() else initialPrefs
            } else {
                root.legacyMigrationDone.await()
                dataStore.data.first()
            }
            val connection = decodeConnection(prefs[connectionKey])?.copy(role = endpointRole)
            val legacyToken = prefs[legacyTokenKey]?.takeIf { it.isNotBlank() }
            val token = connection?.let {
                resolveAndMigrateToken(prefs[credentialKey] ?: it.gatewayId, legacyToken)
            }
            val cloudEnabled = prefs[dialogueEnabledKey] == true
            val persistedDialogue = prefs[dialogueStateKey]?.let {
                runCatching { MacGatewayJson.decodeFromString<CloudDialoguePersistedState>(it) }.getOrNull()
            }
            if (connection != null && token != null) client = clientFactory(connection, token)
            val activeConnection = connection.takeIf { client != null }
            if (deviceToolLoop != null) {
                try {
                    effectiveDeviceToolConsentStore.load()
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: IOException) {
                    Log.w(TAG, "failed to load device tool consent")
                }
            }
            if (deviceContextReporter != null) {
                try {
                    deviceContextReporter.loadPreference(activeConnection?.let { PeerDirectDomainKey.fromConnection(it).storageKey })
                    observeNotificationAccess(deviceContextReporter)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: IOException) {
                    Log.w(TAG, "failed to load device context preference")
                }
            }
            agentSoulStore?.bindActiveGateway(activeConnection?.gatewayId, restoreLegacyPairing = true)
            cloudCoordinator.restore(
                enabled = cloudEnabled && activeConnection != null,
                connection = activeConnection,
                persisted = persistedDialogue,
            )
            val memorySyncEnabled = activeConnection?.let {
                memorySyncStateStore.isEnabledFor(it.gatewayId)
            } ?: false
            val chatEnabled = activeConnection?.let { dataStore.data.first()[chatEnabledKey(it.gatewayId)] } == true
            if (cloudEnabled && activeConnection != null) _selectedDialogueRole.value = endpointRole
            _state.value = State(
                loaded = true,
                connection = activeConnection,
                cloudDialogueEnabled = cloudEnabled && activeConnection != null,
                cloudFullMemorySyncEnabled = memorySyncEnabled,
                cloudChatSyncEnabled = chatEnabled,
            )
            if (activeConnection != null && collab != null) {
                backgroundScope.launch {
                    collab.ledger.prune(activeConnection.collabRealm, activeConnection.deviceId,
                        CollabPreferences(context).days, nowMs())
                }
            }
            client?.let { activeClient ->
                if (endpointRole == GatewayEndpointRole.CLOUD && activeConnection != null) {
                    peerDirectRouter?.bindDomain(
                        domain = PeerDirectDomainKey.fromConnection(activeConnection),
                        generation = _connectionGeneration.value,
                    )
                    prefs[composerCallsKey]?.let { raw ->
                        val saved = runCatching { MacGatewayJson.decodeFromString<Map<String, DeviceCallTarget>>(raw) }
                        synchronized(deviceCallTargetsLock) { deviceCallTargets.putAll(saved.getOrDefault(emptyMap())) }
                    }
                    val macSink = timelineSink.scopedToHost(GatewayEndpointRole.MAC) as? ConversationStoreCloudDialogueSink
                    if (collab != null && macSink != null) {
                        val calls = synchronized(deviceCallTargetsLock) { deviceCallTargets.toMap() }
                        val history = withContext(Dispatchers.IO) { CrossDeviceRoundtripReplyStore.historical(context) }
                        collab.ledger.reconcile(activeConnection, history, calls.map { (id, target) ->
                            CollabEnvelope(id, "result:$id", CollabOrigin(activeConnection.deviceId,
                                target.conversationId, target.requestAnchor), target.deviceId, CollabAliases(callId = id),
                                messageKind = "raw_result") to macSink.deterministicEventMessageId(
                                    "remote-assistant", "device-call:$id").toString()
                        })
                    }
                    restorePeerInbox(activeConnection)
                    peerDirectRouter?.setLifecycle(isForeground.value, peerDirectServiceActive)
                    if (isForeground.value) {
                        peerDirectPlatformMonitor?.start()
                        reconcilePeerDirectForegroundService(fromForeground = true)
                    }
                }
                deviceToolLoop?.attach(MacGatewayClientDeviceToolTransport(activeClient))
                eventStreamCoordinator?.attach(MacGatewayClientEventStreamTransport(activeClient), isForeground.value)
                deviceEventsCoordinator?.attach(MacGatewayClientDeviceEventsTransport(activeClient), isForeground.value)
            }
            ready.complete(Unit)
            reconcileCloudPolling()
            reconcileWave2ForegroundWatcher()
            if (activeConnection != null) {
                if (isForeground.value) {
                    client?.let { source -> backgroundScope.launch { refreshDeviceTasks(source) } }
                    backgroundScope.launch {
                        deviceContextReporter?.reportIfNeeded()
                        refreshPendingApprovals()
                        refreshLatestHandoffs()
                        refreshDeviceCheckpoints()
                    }
                }
                refreshStories(client)
                requestChatSync(client)
                soulSyncCoordinator?.reconcile(AgentSoulCloudSyncCoordinator.TRIGGER_COLD_START)
                memorySyncCoordinator?.syncMemory(MemoryCloudSyncCoordinator.TRIGGER_COLD_START)
                todoSyncCoordinator?.syncTodos(PersonalTodoCloudSyncCoordinator.TRIGGER_COLD_START)
            }
        }.invokeOnCompletion { failure ->
            if (failure != null) {
                legacyMigrationDone.completeExceptionally(failure)
                ready.completeExceptionally(failure)
            }
        }
    }

    private suspend fun migrateLegacyConnectionIfNeeded(prefs: Preferences): Boolean {
        val connection = decodeConnection(prefs[connectionKey]) ?: return false
        val role = connection.role ?: GatewayEndpointRole.inferLegacy(connection.name, connection.addrs)
        if (role == GatewayEndpointRole.CLOUD) return false
        val mac = slot(GatewayEndpointRole.MAC)
        var migrated = false
        dataStore.edit {
            if (it[mac.connectionKey] != null) return@edit
            it[mac.connectionKey] = encodeConnection(connection.copy(role = role))
            it[legacyTokenKey]?.let { token -> it[mac.legacyTokenKey] = token }
            it[credentialKey]?.let { credential -> it[mac.credentialKey] = credential }
            it[dialogueEnabledKey]?.let { enabled -> it[mac.dialogueEnabledKey] = enabled }
            it[dialogueStateKey]?.let { dialogue -> it[mac.dialogueStateKey] = dialogue }
            clearPairing(it)
            migrated = true
        }
        return migrated
    }

    suspend fun pair(payload: MacGatewayPairingPayload) {
        val pairedClient = pairRequestMutex.withLock { establishPairing(payload) }
        reconcileCloudPolling()
        runCatching { uploadPushToken(pairedClient) }.onFailure { Log.w(TAG, "push token upload after pairing failed") }
        refreshStories(pairedClient)
        requestChatSync(pairedClient)
        refresh(pairedClient)
        soulSyncCoordinator?.reconcile(
            trigger = AgentSoulCloudSyncCoordinator.TRIGGER_PAIRING,
            source = pairedClient,
        )
        memorySyncCoordinator?.syncMemory(
            trigger = MemoryCloudSyncCoordinator.TRIGGER_PAIRING,
            source = pairedClient,
        )
        todoSyncCoordinator?.syncTodos(
            trigger = PersonalTodoCloudSyncCoordinator.TRIGGER_PAIRING,
            source = MacGatewayClientTodoSyncTransport(pairedClient),
        )
        deviceContextReporter?.reportIfNeeded(force = true)
        refreshPendingApprovals()
        refreshLatestHandoffs()
        reconcileWave2ForegroundWatcher()
    }

    private suspend fun establishPairing(payload: MacGatewayPairingPayload): MacGatewayClient {
        ready.await()
        val other = slot(if (endpointRole == GatewayEndpointRole.CLOUD) GatewayEndpointRole.MAC else GatewayEndpointRole.CLOUD)
        other.ready.await()
        if (payload.role != null && payload.role != endpointRole) throw MacGatewayException.Conflict("wrong_endpoint_role")
        if (other.state.value.connection?.gatewayId == payload.id) throw MacGatewayException.Conflict("gateway_in_other_slot")

        val generation = _connectionGeneration.value
        val candidate = MacGatewayConnection(payload.id, payload.name, payload.addrs, payload.port, payload.fp, "", endpointRole)
        val deviceName = resolveLocalDeviceName()
        val response = clientFactory(candidate, null).pair(payload.s, deviceName)
        if (response.gatewayId != candidate.gatewayId || response.deviceId.isBlank() || response.token.isBlank()) {
            throw MacGatewayException.InvalidResponse()
        }
        val connection = candidate.copy(name = response.gatewayName, deviceId = response.deviceId)
        val pairedClient = clientFactory(connection, response.token)
        withContext(NonCancellable) {
            pairingMutex.withLock {
                if (generation != _connectionGeneration.value) throw MacGatewayException.Conflict("gateway_pairing_changed")
                val prefs = dataStore.data.first()
                val previousCredential = storedCredential(prefs)
                val credential = "pairing-${Uuid.random()}"
                try {
                    tokenVault.write(credential, response.token)
                    dataStore.edit {
                        it[connectionKey] = encodeConnection(connection)
                        it[credentialKey] = credential
                        it.remove(legacyTokenKey)
                        it.remove(dialogueStateKey)
                        it.remove(composerCallsKey)
                    }
                } catch (failure: Exception) {
                    runCatching { tokenVault.delete(credential) }
                    throw failure
                }
                deviceToolLoop?.detach()
                eventStreamCoordinator?.detach()
                deviceEventsCoordinator?.detach()
                state.value.connection?.takeIf { it.deviceId != connection.deviceId }?.let {
                    CrossDeviceRoundtripReplyStore.retirePending(context, endpointRole, it.deviceId)
                }
                val enabled = _selectedDialogueRole.value == endpointRole
                val memorySyncEnabled = memorySyncStateStore.isEnabledFor(connection.gatewayId)
                val chatEnabled = prefs[chatEnabledKey(connection.gatewayId)] == true
                cloudCoordinator.restore(enabled = enabled, connection = connection, persisted = null) {
                    val next = _connectionGeneration.value + 1L
                    _connectionGeneration.value = next
                    client = pairedClient
                    storylines.clear()
                    agentSoulStore?.bindActiveGateway(connection.gatewayId)
                    soulSyncCoordinator?.resetConnectionSession()
                    memorySyncCoordinator?.resetConnectionSession()
                    todoSyncCoordinator?.resetConnectionSession()
                    deviceContextReporter?.resetConnectionSession(PeerDirectDomainKey.fromConnection(connection).storageKey)
                    _pendingApprovals.value = emptyList()
                    _approvalsSupported.value = true
                    deviceApprovalReportingSupported = true
                    approvalClockOffsetMs = 0L
                    _latestHandoffs.value = emptyList()
                    _handoffSupported.value = true
                    handoffClockOffsetMs = 0L
                    lastInboxSinceMs = 0L
                    directInbox.value = emptyList()
                    _slotRelayItems.value = emptyList()
                    _slotCallReceipts.value = emptyList()
                    _deviceTasks.value = emptyMap()
                    synchronized(deviceCallTargetsLock) { deviceCallTargets.clear() }
                    synchronized(deferredComposerMacRepliesLock) {
                        deferredComposerMacReplies.clear()
                        deferredComposerMacFlushJobs.values.forEach { it.cancel() }
                        deferredComposerMacFlushJobs.clear()
                    }
                    screenPeekRelayIds.value = emptySet()
                    activeScreenPeekTargets.value = emptyList()
                    _crossDeviceFeatures.value = CrossDeviceFeatureAvailability()
                    _crossDeviceSyncSummary.value = CrossDeviceSyncSummary()
                    if (endpointRole == GatewayEndpointRole.CLOUD) {
                        _remoteCheckpoints.value = emptyList()
                        _latestWhisper.value = null
                    }
                    rebuildAggregatedWave2Inboxes()
                    _state.value = State(
                        loaded = true,
                        generation = next,
                        connection = connection,
                        cloudDialogueEnabled = enabled,
                        cloudFullMemorySyncEnabled = memorySyncEnabled,
                        cloudChatSyncEnabled = chatEnabled,
                    )
                }
                if (endpointRole == GatewayEndpointRole.CLOUD) {
                    peerDirectRouter?.bindDomain(
                        domain = PeerDirectDomainKey.fromConnection(connection),
                        generation = _connectionGeneration.value,
                    )
                    restorePeerInbox(connection)
                    peerDirectRouter?.setLifecycle(isForeground.value, peerDirectServiceActive)
                    if (isForeground.value) {
                        peerDirectPlatformMonitor?.start()
                        reconcilePeerDirectForegroundService(fromForeground = true)
                    }
                }
                deviceToolLoop?.attach(MacGatewayClientDeviceToolTransport(pairedClient))
                eventStreamCoordinator?.attach(MacGatewayClientEventStreamTransport(pairedClient), isForeground.value)
                deviceEventsCoordinator?.attach(MacGatewayClientDeviceEventsTransport(pairedClient), isForeground.value)
                previousCredential?.let { runCatching { tokenVault.delete(it) } }
            }
        }
        return pairedClient
    }

    suspend fun setCloudDialogueEnabled(enabled: Boolean, expectedGeneration: Long? = null): Boolean {
        ready.await()
        val other = slot(if (endpointRole == GatewayEndpointRole.CLOUD) GatewayEndpointRole.MAC else GatewayEndpointRole.CLOUD)
        other.ready.await()
        val selected = client ?: return false
        if (expectedGeneration != null && _connectionGeneration.value != expectedGeneration) return false
        if (enabled && _state.value.cloudDialogueSupported != true) {
            pollCloudDialogueOnce()
        }
        val changed = withContext(NonCancellable) {
            pairingMutex.withLock {
                if (selected !== client || (enabled && _state.value.cloudDialogueSupported != true)) return@withLock false
                dataStore.edit {
                    it[dialogueEnabledKey] = enabled
                    if (enabled) it.remove(other.dialogueEnabledKey)
                }
                if (enabled) {
                    other._state.update { it.copy(cloudDialogueEnabled = false) }
                    other.cloudCoordinator.setEnabled(false)
                }
                _state.update { it.copy(cloudDialogueEnabled = enabled) }
                cloudCoordinator.setEnabled(enabled)
                if (enabled) _selectedDialogueRole.value = endpointRole
                else if (_selectedDialogueRole.value == endpointRole) _selectedDialogueRole.value = null
                true
            }
        }
        other.reconcileCloudPolling()
        reconcileCloudPolling()
        return changed
    }

    private suspend fun recordDialogueSupport(source: MacGatewayClient, supported: Boolean) {
        if (_state.value.cloudDialogueSupported == supported) return
        pairingMutex.withLock {
            if (source !== client || _state.value.cloudDialogueSupported == supported) return
            if (!supported) {
                dataStore.edit { it.remove(dialogueEnabledKey) }
                cloudCoordinator.setEnabled(false)
                if (_selectedDialogueRole.value == endpointRole) _selectedDialogueRole.value = null
            }
            _state.update {
                it.copy(cloudDialogueSupported = supported, cloudDialogueEnabled = supported && it.cloudDialogueEnabled)
            }
        }
        reconcileCloudPolling()
    }

    private suspend fun recordDialogueFeatures(source: MacGatewayClient, features: Set<String>) {
        if (_state.value.negotiatedDialogueFeatures == features) return
        pairingMutex.withLock {
            if (source !== client || _state.value.negotiatedDialogueFeatures == features) return
            _state.update { it.copy(negotiatedDialogueFeatures = features) }
        }
    }

    fun requestImmediatePoll(reason: String) {
        if (reason != REASON_FOREGROUND) {
            immediatePollForceWhenDisabled.set(true)
        }
        immediatePollRequested.set(true)
        pollWakeup.trySend(Unit)
        ensurePollLoopRunning()
    }

    fun bindActiveConversation(conversationId: String, expectedConnectionGeneration: Long? = null) {
        backgroundScope.launch {
            ready.await()
            pairingMutex.withLock {
                if (_selectedDialogueRole.value != endpointRole) return@launch
                if (expectedConnectionGeneration != null && expectedConnectionGeneration != _connectionGeneration.value) return@launch
                cloudCoordinator.bindActiveConversation(conversationId)
            }
            reconcileCloudPolling()
        }
    }

    fun selectFollowupTarget(workItemId: String?, expectedConnectionGeneration: Long? = null) {
        backgroundScope.launch {
            ready.await()
            cloudCoordinator.selectFollowupTarget(workItemId, expectedConnectionGeneration)
        }
    }

    internal suspend fun continueInCloud(
        plan: ChatCloudContinuation,
        generation: Long,
        allowed: () -> Boolean,
    ): Boolean {
        if (endpointRole != GatewayEndpointRole.CLOUD || !allowed()) return false
        return try {
            val sub = cloudCoordinator.sendMessage(
                conversationId = plan.conversationId, text = plan.text, requestId = plan.requestId,
                expectedConnectionGeneration = generation, continuationAllowed = allowed,
            )
            sub.state != CloudInputDisposition.CANCELLED
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            false
        } finally {
            if (connectionGeneration.value == generation) requestImmediatePoll("background_continuation")
        }
    }

    suspend fun sendCloudMessage(
        conversationId: String,
        text: String,
        requestId: String = Uuid.random().toString(),
        replyTo: MessageReplyTo? = null,
        expectedConnectionGeneration: Long? = null,
        voiceDelegationItemId: String? = null,
        voiceCallId: String? = null,
        attachments: List<DialogueAttachmentWire> = emptyList(),
        localParts: List<UIMessagePart>? = null,
        bindActiveConversation: Boolean = true,
        onLocalEcho: () -> Unit = {},
    ): CloudDialogueSubmission {
        ready.await()
        soulSyncCoordinator?.reconcileBeforeFirstMessage()
        val sub = cloudCoordinator.sendMessage(
            conversationId = conversationId,
            text = text,
            requestId = requestId,
            replyTo = replyTo,
            expectedConnectionGeneration = expectedConnectionGeneration,
            voiceDelegationItemId = voiceDelegationItemId,
            voiceCallId = voiceCallId,
            attachments = attachments,
            localParts = localParts,
            bindActiveConversation = bindActiveConversation,
            onLocalEcho = onLocalEcho,
        )
        reconcileCloudPolling()
        requestImmediatePoll("send_message")
        return sub
    }

    suspend fun sendCloudFollowup(
        conversationId: String,
        workItemId: String,
        text: String,
        requestId: String = Uuid.random().toString(),
        replyTo: MessageReplyTo? = null,
        expectedConnectionGeneration: Long? = null,
        voiceCallId: String? = null,
        attachments: List<DialogueAttachmentWire> = emptyList(),
        localParts: List<UIMessagePart>? = null,
        onLocalEcho: () -> Unit = {},
    ): CloudDialogueSubmission {
        ready.await()
        soulSyncCoordinator?.reconcileBeforeFirstMessage()
        val sub = cloudCoordinator.sendFollowup(
            conversationId = conversationId,
            workItemId = workItemId,
            text = text,
            requestId = requestId,
            replyTo = replyTo,
            expectedConnectionGeneration = expectedConnectionGeneration,
            voiceCallId = voiceCallId,
            attachments = attachments,
            localParts = localParts,
            onLocalEcho = onLocalEcho,
        )
        reconcileCloudPolling()
        requestImmediatePoll("send_followup")
        return sub
    }

    suspend fun requireCloudDialogueAttachments(conversationId: String, expectedGeneration: Long?) {
        val activeClient = requireClient(expectedGeneration)
        try {
            activeClient.requireDialogueAttachments(conversationId)
        } catch (auth: MacGatewayException.Unauthorized) {
            forget(activeClient, auth)
            throw auth
        }
        if (requireClient(expectedGeneration) !== activeClient) {
            throw MacGatewayException.Conflict("gateway_pairing_changed")
        }
    }

    suspend fun updateDeviceToolConsent(
        transform: (DeviceToolConsentState) -> DeviceToolConsentState,
    ): DeviceToolConsentState {
        val cloudRoot = root ?: this
        cloudRoot.ready.await()
        return withContext(NonCancellable) {
            cloudRoot.effectiveDeviceToolConsentStore.update(transform).also {
                cloudRoot.deviceToolLoop?.onConsentChanged()
                cloudRoot.peerDirectRouter?.onConsentChanged()
                cloudRoot.reconcilePeerDirectForegroundService(fromForeground = cloudRoot.isForeground.value)
            }
        }
    }

    suspend fun listPairedDeviceCapabilities(expectedGeneration: Long? = null): List<DeviceCapabilitiesSnapshot> {
        val activeClient = requireClient(expectedGeneration)
        return try {
            val listResult = activeClient.listDeviceCapabilitiesWithPeerDirect(peerDirectFull = true)
            commitDeviceList(activeClient, listResult)
        } catch (auth: MacGatewayException.Unauthorized) {
            forget(activeClient, auth)
            throw auth
        }
    }

    // Both foreground and mailbox commits call this under the source client's membership mutex.
    private suspend fun applyDeviceTrust(source: MacGatewayClient, result: DeviceCapabilitiesListResult) {
        val current = _state.value
        if (client !== source || current.connection == null) throw MacGatewayException.Conflict("gateway_pairing_changed")
        if (result.peerDirectFullSync) {
            peerDirectRouter?.applyVerifiedFullSync(
                domain = PeerDirectDomainKey.fromConnection(current.connection),
                generation = current.generation,
                snapshots = result.devices,
            )
        }
    }

    internal suspend fun commitDeviceList(
        source: MacGatewayClient,
        result: DeviceCapabilitiesListResult,
    ): List<DeviceCapabilitiesSnapshot> = source.withMembership(result.membershipRevision) {
        applyDeviceTrust(source, result)
        deviceToolLoop?.updatePairedDevices(source, result.devices)
        projectPairedDevices(result.devices)
    }

    /**
     * Unified paired-device projection merging Cloud snapshots with trusted / Peer Direct
     * connected peers without fabricating Cloud `live = true` (Contract §1 & §6).
     */
    fun projectPairedDevices(
        cloudSnapshots: List<DeviceCapabilitiesSnapshot> = deviceToolLoopState.value.pairedDevices,
    ): List<DeviceCapabilitiesSnapshot> {
        val router = peerDirectRouter ?: root?.peerDirectRouter ?: return cloudSnapshots.sortedByPresence()
        return router.projectDevices(cloudSnapshots)
    }

    fun isPeerDirectConnected(deviceId: String): Boolean =
        (peerDirectRouter ?: root?.peerDirectRouter)?.isPeerConnected(deviceId) == true

    /**
     * Routes a remote device tool call via Peer Direct first (1,200 ms budget + single Cloud
     * redelivery with shared `invocationId` & `deadlineAt` per Contract §5.1).
     */
    suspend fun routeDeviceCall(
        targetDeviceId: String,
        request: DeviceCallCreateRequest,
        expectedGeneration: Long? = null,
    ): PeerDirectRoutedCallResult {
        val cloudSlot = slot(GatewayEndpointRole.CLOUD)
        val router = cloudSlot.peerDirectRouter
        val activeClient = try {
            cloudSlot.requireClient(expectedGeneration)
        } catch (_: MacGatewayException.Unreachable) {
            null
        }
        if (router == null) {
            val resp = cloudSlot.createDeviceCall(targetDeviceId, request, expectedGeneration)
            return PeerDirectRoutedCallResult(
                invocationId = resp.callId.ifBlank { PeerDirectWire.generateUuidV4() },
                response = resp,
                viaDirect = false,
            )
        }
        return router.routeDeviceCall(
            targetDeviceId = targetDeviceId,
            request = request,
            cloudInitialCall = activeClient?.let { c ->
                { req ->
                    try {
                        val r = c.createDeviceCall(targetDeviceId, req)
                        cloudSlot.trackDeviceCall(c, targetDeviceId, req, r)
                        cloudSlot._crossDeviceFeatures.update { it.copy(deviceCallsSupported = true) }
                        r
                    } catch (auth: MacGatewayException.Unauthorized) {
                        cloudSlot.forget(c, auth)
                        throw auth
                    } catch (error: Exception) {
                        if (cloudSlot.isEndpointNotFound(error)) {
                            cloudSlot._crossDeviceFeatures.update { it.copy(deviceCallsSupported = false) }
                        }
                        throw error
                    }
                }
            },
            cloudRedeliveryCall = activeClient?.let { c ->
                { redelivery ->
                    try {
                        c.redeliverDeviceCall(targetDeviceId, redelivery).also {
                            cloudSlot.trackDeviceCall(c, targetDeviceId, redelivery.peerRequest, it)
                        }
                    } catch (auth: MacGatewayException.Unauthorized) {
                        cloudSlot.forget(c, auth)
                        throw auth
                    }
                }
            },
        )
    }

    /**
     * Routes an outbound file transfer via Peer Direct BEFORE requiring Cloud or 8 MiB limits
     * (Contract §1, §4.4, §5.1).
     */
    suspend fun routeFileTransfer(
        targetDeviceId: String,
        filename: String,
        mimeType: String,
        sizeBytes: Long,
        streamProvider: () -> java.io.InputStream,
        transferId: String = PeerDirectWire.generateUuidV4(),
    ): PeerDirectFileRouteResult {
        val router = (peerDirectRouter ?: root?.peerDirectRouter)
            ?: return PeerDirectFileRouteResult.FallbackToCloudAllowed("router_unavailable")
        return router.routeFileTransfer(
            targetDeviceId = targetDeviceId,
            filename = filename,
            mimeType = mimeType,
            sizeBytes = sizeBytes,
            streamProvider = streamProvider,
            transferId = transferId,
        )
    }

    fun onLocalNetworkPermissionChanged() {
        val cloudRoot = root ?: this
        if (cloudRoot.endpointRole != GatewayEndpointRole.CLOUD) return
        val granted = PeerDirectRouter.hasLocalNetworkPermission(context)
        if (granted) {
            if (cloudRoot._state.value.connection != null) {
                cloudRoot.peerDirectPlatformMonitor?.start()
                cloudRoot.reconcilePeerDirectForegroundService(fromForeground = cloudRoot.isForeground.value)
                cloudRoot.backgroundScope.launch {
                    cloudRoot.peerDirectRouter?.setLifecycle(cloudRoot.isForeground.value, cloudRoot.peerDirectServiceActive)
                }
            }
        } else {
            cloudRoot.peerDirectPlatformMonitor?.stop()
            cloudRoot.peerDirectServiceActive = false
            PeerDirectService.stop(context)
            cloudRoot.backgroundScope.launch {
                cloudRoot.peerDirectRouter?.setLifecycle(foreground = false, foregroundServiceActive = false)
            }
        }
    }

    fun stopPeerDirectServiceFromNotification() {
        val cloudRoot = root ?: this
        cloudRoot.peerDirectServiceActive = false
        cloudRoot.peerDirectPlatformMonitor?.stop()
        cloudRoot.backgroundScope.launch {
            cloudRoot.peerDirectRouter?.setLifecycle(
                foreground = false,
                foregroundServiceActive = false,
            )
        }
    }

    fun onPeerDirectServiceRejectedStart() {
        val cloudRoot = root ?: this
        cloudRoot.peerDirectServiceActive = false
        val fg = cloudRoot.isForeground.value
        if (!fg) {
            cloudRoot.peerDirectPlatformMonitor?.stop()
        }
        cloudRoot.backgroundScope.launch {
            cloudRoot.peerDirectRouter?.setLifecycle(
                foreground = fg,
                foregroundServiceActive = false,
            )
        }
    }

    internal fun reconcilePeerDirectForegroundService(fromForeground: Boolean) {
        if (endpointRole != GatewayEndpointRole.CLOUD) return
        val shouldRun = _state.value.connection != null &&
            effectiveDeviceToolConsentStore.state.value.enabled &&
            PeerDirectRouter.hasLocalNetworkPermission(context)
        if (shouldRun && fromForeground) {
            if (!peerDirectServiceActive) {
                runCatching {
                    PeerDirectService.startOrUpdate(context)
                    peerDirectServiceActive = true
                }
            }
            backgroundScope.launch {
                peerDirectRouter?.setLifecycle(isForeground.value, peerDirectServiceActive)
            }
        } else if (!shouldRun && peerDirectServiceActive) {
            stopPeerDirectService()
        }
    }

    private fun stopPeerDirectService() {
        peerDirectServiceActive = false
        PeerDirectService.stop(context)
        backgroundScope.launch {
            peerDirectRouter?.setLifecycle(isForeground.value, false)
        }
    }

    private suspend fun restorePeerInbox(connection: MacGatewayConnection) {
        val domain = PeerDirectDomainKey.fromConnection(connection)
        val files = withContext(Dispatchers.IO) { peerDirectRouter?.transferManager?.recentFiles(domain.storageKey) }
        files?.asReversed()?.forEach(::onPeerDirectFileReceived)
    }

    internal suspend fun peerDirectInboxFile(id: String, generation: Long): java.io.File? {
        val connection = _state.value.connection ?: return null
        val domain = PeerDirectDomainKey.fromConnection(connection)
        val file = withContext(Dispatchers.IO) { peerDirectRouter?.transferManager?.localInboxFile(id, domain.storageKey) }
        return file.takeIf { generation == _connectionGeneration.value }
    }

    private fun onPeerDirectFileReceived(committed: PeerDirectTransferManager.CommittedInboundTransfer) {
        val domain = _state.value.connection?.let(PeerDirectDomainKey::fromConnection) ?: return
        if (domain.storageKey != committed.domainKey) return
        val peerName = peerDirectRouter?.trustStore?.findByDeviceId(domain, committed.peerDeviceId)
            ?.name?.ifBlank { null } ?: "直连设备"
        val meta = RelayItemMeta(
            id = committed.inboxId,
            kind = if (committed.mimeType.startsWith("image/", ignoreCase = true)) {
                RelayContract.KIND_IMAGE
            } else {
                RelayContract.KIND_FILE
            },
            sourceDeviceId = committed.peerDeviceId,
            sourceDeviceName = peerName,
            sourcePlatform = "",
            targetDeviceId = _state.value.connection?.deviceId,
            mimeType = committed.mimeType,
            filename = committed.filename,
            byteSize = committed.sizeBytes,
            createdAtMs = committed.committedAtMs,
            expiresAtMs = committed.committedAtMs + 24L * 60L * 60L * 1_000L,
        )
        directInbox.update { list ->
            if (list.any { it.id == meta.id }) list else (listOf(meta) + list).take(50)
        }
        rebuildAggregatedWave2Inboxes()
    }

    suspend fun renameDevice(
        deviceId: String,
        name: String,
        expectedGeneration: Long? = null,
    ): List<DeviceCapabilitiesSnapshot> {
        val activeClient = requireClient(expectedGeneration)
        val resolvedName = try {
            activeClient.renameDevice(deviceId, name)
        } catch (auth: MacGatewayException.Unauthorized) {
            forget(activeClient, auth)
            throw auth
        }
        activeClient.withMembership {
            val updated = deviceToolLoopState.value.pairedDevices.map { device ->
                if (device.deviceId == deviceId) device.copy(deviceName = resolvedName) else device
            }
            deviceToolLoop?.updatePairedDevices(activeClient, updated)
        }
        return refreshAfterDeviceChange(activeClient, peerDirectFull = false)
    }

    internal suspend fun removeDevice(deviceId: String, expectedGeneration: Long): List<DeviceCapabilitiesSnapshot> {
        val id = RelayContract.validateResourceId(deviceId)
        ready.await()
        // Once confirmed, leaving settings cancels only the wait, not the DELETE or its local cleanup.
        return backgroundScope.async {
            val (activeClient, connection) = pairingMutex.withLock {
                requireClientLocked(expectedGeneration) to (_state.value.connection ?: throw MacGatewayException.Unreachable())
            }
            require(connection.isOtherDevice(id))
            try {
                activeClient.removeDevice(id)
            } catch (auth: MacGatewayException.Unauthorized) {
                forget(activeClient, auth)
                throw auth
            }

            withContext(NonCancellable + Dispatchers.IO) {
                activeClient.withMembership {
                    peerDirectRouter?.removePairedPeer(PeerDirectDomainKey.fromConnection(connection), expectedGeneration, id)
                    val devices = deviceToolLoopState.value.pairedDevices.filterNot { it.deviceId == id }
                    deviceToolLoop?.updatePairedDevices(activeClient, devices)
                }
            }
            refreshAfterDeviceChange(activeClient, peerDirectFull = true)
        }.await()
    }

    private suspend fun refreshAfterDeviceChange(
        source: MacGatewayClient,
        peerDirectFull: Boolean,
    ): List<DeviceCapabilitiesSnapshot> = try {
        if (client !== source) throw MacGatewayException.Conflict("gateway_pairing_changed")
        commitDeviceList(source, source.listDeviceCapabilitiesWithPeerDirect(peerDirectFull))
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (auth: MacGatewayException.Unauthorized) {
        forget(source, auth)
        throw auth
    } catch (error: Exception) {
        if (error is MacGatewayException.Conflict && error.code == "gateway_pairing_changed") throw error
        if (client !== source) throw MacGatewayException.Conflict("gateway_pairing_changed")
        // A newer membership update or a failed GET cannot undo an acknowledged mutation.
        projectPairedDevices()
    }

    suspend fun createRelayItem(
        request: RelayItemCreateRequest,
        expectedGeneration: Long? = null,
    ): RelayItemMeta {
        val activeClient = requireClient(expectedGeneration)
        return try {
            activeClient.createRelayItem(request)
        } catch (auth: MacGatewayException.Unauthorized) {
            forget(activeClient, auth)
            throw auth
        } catch (error: MacGatewayException) {
            if (isEndpointNotFound(error)) {
                _crossDeviceFeatures.update { it.copy(relaySupported = false) }
            }
            throw error
        }
    }

    suspend fun listRelayItems(
        sinceMs: Long? = null,
        targetSelf: Boolean = true,
        expectedGeneration: Long? = null,
    ): RelayItemListResponse {
        val activeClient = requireClient(expectedGeneration)
        return try {
            val response = activeClient.listRelayItems(sinceMs = sinceMs, targetSelf = targetSelf)
            response.copy(items = response.items.filter(::isVisibleRelayInboxItem))
        } catch (auth: MacGatewayException.Unauthorized) {
            forget(activeClient, auth)
            throw auth
        }
    }

    suspend fun getRelayItem(
        id: String,
        expectedGeneration: Long? = null,
    ): RelayItemDetail {
        val activeClient = requireClient(expectedGeneration)
        return try {
            activeClient.getRelayItem(id)
        } catch (auth: MacGatewayException.Unauthorized) {
            forget(activeClient, auth)
            throw auth
        }
    }

    suspend fun deleteRelayItem(
        id: String,
        expectedGeneration: Long? = null,
    ): RelayItemDeleteResponse {
        val activeClient = requireClient(expectedGeneration)
        return try {
            activeClient.deleteRelayItem(id)
        } catch (auth: MacGatewayException.Unauthorized) {
            forget(activeClient, auth)
            throw auth
        }
    }

    /**
     * Picks the best paired gateway slot for Amber Drop operations:
     * prefers CLOUD (reaches all paired devices), falling back to MAC when only Mac is paired.
     */
    fun preferredRelaySlot(preferRole: GatewayEndpointRole? = null): MacGatewayRepository? {
        if (preferRole != null) {
            val preferred = slot(preferRole)
            if (preferred.state.value.connection != null) return preferred
        }
        val cloudSlot = slot(GatewayEndpointRole.CLOUD)
        if (cloudSlot.state.value.connection != null) return cloudSlot
        val macSlotRef = slot(GatewayEndpointRole.MAC)
        if (macSlotRef.state.value.connection != null) return macSlotRef
        return null
    }

    // -----------------------------------------------------------------------
    // Cross-Device Wave 2 API (#3 Approvals, #4 Context, #5 Sync, #7 Handoff)
    // -----------------------------------------------------------------------

    suspend fun refreshPendingApprovals(expectedGeneration: Long? = null): List<PendingApprovalItem> {
        ready.await()
        return approvalMutex.withLock {
            val source = pairingMutex.withLock {
                if (expectedGeneration != null && expectedGeneration != _connectionGeneration.value) return _pendingApprovals.value
                client ?: return emptyList()
            }
            val response = try {
                source.getPendingApprovals()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (auth: MacGatewayException.Unauthorized) {
                forget(source, auth)
                return emptyList()
            } catch (error: Exception) {
                pairingMutex.withLock {
                    if (client !== source) return emptyList()
                    if (error is MacGatewayException.NotFound ||
                        (error is MacGatewayException.Server && error.statusCode == 501)
                    ) {
                        _approvalsSupported.value = false
                        _crossDeviceFeatures.update { it.copy(approvalsSupported = false) }
                        _pendingApprovals.value = emptyList()
                    } else {
                        _pendingApprovals.update { items -> items.filterNot { it.isExpiredAt(nowMs() + approvalClockOffsetMs) } }
                    }
                    rebuildAggregatedWave2Inboxes()
                }
                return _pendingApprovals.value
            }
            pairingMutex.withLock {
                if (client !== source) return emptyList()
                val now = nowMs()
                val serverNow = response.serverTimeMs.takeIf { it > 0L } ?: now
                approvalClockOffsetMs = serverNow - now
                val active = response.items.filterNot { it.isExpiredAt(serverNow) }.sortedByDescending { it.createdAtMs }
                _approvalsSupported.value = true
                _pendingApprovals.value = active
                rebuildAggregatedWave2Inboxes()
                active
            }
        }
    }

    suspend fun refreshAllPendingApprovals(): List<CrossDeviceApprovalEntry> = coroutineScope {
        val cloud = async { slot(GatewayEndpointRole.CLOUD).refreshPendingApprovals() }
        val mac = async { slot(GatewayEndpointRole.MAC).refreshPendingApprovals() }
        cloud.await()
        mac.await()
        crossDeviceApprovals.value
    }

    private fun requireCurrentApprovalLocked(entry: CrossDeviceApprovalEntry, task: CrossDeviceTask?): MacGatewayClient {
        val source = requireClientLocked(entry.connectionGeneration)
        if (task != null) {
            val current = _deviceTasks.value[task.id]
            if (current?.conversationId != task.conversationId || current.approval(_crossDeviceApprovals.value) != entry) {
                throw MacGatewayException.Conflict("gateway_approval_changed")
            }
        }
        if (entry.item !in _pendingApprovals.value || entry.item.isExpiredAt(nowMs() + approvalClockOffsetMs)) {
            throw MacGatewayException.Conflict("gateway_approval_changed")
        }
        return source
    }

    suspend fun resolveCrossDeviceApproval(
        entry: CrossDeviceApprovalEntry,
        decision: String,
        answer: String? = null,
        reason: String? = null,
        verifyForeground: (suspend () -> Boolean)? = null,
        task: CrossDeviceTask? = null,
    ): ApprovalResolveResponse {
        val target = slot(entry.slotRole)
        target.ready.await()
        val normalized = decision.trim().lowercase()
        require(normalized == CrossDeviceWave2Contract.DECISION_DENY ||
            (normalized == CrossDeviceWave2Contract.DECISION_ANSWER && entry.item.isAskUser) ||
            (normalized == CrossDeviceWave2Contract.DECISION_APPROVE &&
                entry.item.kind == CrossDeviceWave2Contract.APPROVAL_KIND_TOOL)
        ) { "Invalid decision for this approval" }

        // Phase 2 D6 decision (2026-12-04): allow approving high-risk / L3 / requiresLocalApproval
        // Mac actions remotely when paired native app + unlocked foreground + biometric verification
        // all succeed; reject with Forbidden when any condition is missing.
        val needsBiometric = normalized == CrossDeviceWave2Contract.DECISION_APPROVE && entry.item.requiresBiometricApproval
        if (needsBiometric) {
            pairingMutex.withLock { target.requireCurrentApprovalLocked(entry, task) }
            if (verifyForeground?.invoke() != true) {
                throw MacGatewayException.Forbidden(
                    code = "foreground_biometric_required",
                    requiresLocalApproval = entry.item.mustApproveLocally,
                    riskLevel = entry.item.riskLevel,
                )
            }
        }
        return target.approvalMutex.withLock {
            val (source, deviceId) = pairingMutex.withLock {
                val paired = target.requireCurrentApprovalLocked(entry, task)
                if (needsBiometric && !target.isForeground.value) {
                    throw MacGatewayException.Forbidden(
                        code = "foreground_biometric_required",
                        requiresLocalApproval = entry.item.mustApproveLocally,
                        riskLevel = entry.item.riskLevel,
                    )
                }
                paired to target._state.value.connection?.deviceId
            }
            val response = try {
                source.resolvePendingApproval(
                    id = entry.item.id,
                    request = ApprovalResolveRequest(
                        decision = normalized,
                        answer = answer,
                        reason = reason,
                        actorDeviceId = deviceId,
                    ),
                    trustedForeground = needsBiometric,
                )
            } catch (auth: MacGatewayException.Unauthorized) {
                target.forget(source, auth)
                throw auth
            } catch (missing: MacGatewayException.NotFound) {
                if (missing.code == "approval_not_found") {
                    pairingMutex.withLock { target.removeApprovalLocked(source, entry.item.id) }
                }
                throw missing
            }
            if (!response.isAwaitingOrSuspended && (response.resolved || response.normalizedStatus == "expired")) {
                pairingMutex.withLock {
                    if (target.client === source) target.recordDecisionLocked(entry.item, response.normalizedStatus)
                    target.removeApprovalLocked(source, entry.item.id)
                }
            }
            response
        }
    }

    private fun recordDecisionLocked(item: PendingApprovalItem, status: String) {
        val task = _deviceTasks.value.values.singleOrNull { it.owns(item) } ?: return
        _deviceTasks.value += task.id to task.decided(status)
    }

    private fun applyApprovalEventLocked(source: MacGatewayClient, event: ApprovalResolvedEventPayload) {
        val item = _pendingApprovals.value.singleOrNull { it.id == event.id } ?: return
        if (event.ownerDeviceId != null && item.sourceDeviceId != null && event.ownerDeviceId != item.sourceDeviceId) return
        if (!event.toolCallId.isNullOrBlank() && item.toolCallId.isNotBlank() && event.toolCallId != item.toolCallId) return
        recordDecisionLocked(item, event.status)
        removeApprovalLocked(source, event.id)
    }

    private fun removeApprovalLocked(source: MacGatewayClient, id: String) {
        if (client !== source) return
        _pendingApprovals.update { list -> list.filterNot { it.id == id } }
        rebuildAggregatedWave2Inboxes()
    }

    /** Only a paired Cloud executor with a supported approval endpoint can own a report. */
    fun localApprovalOwnerId(): String? {
        val cloud = slot(GatewayEndpointRole.CLOUD)
        return cloud._state.value.connection?.deviceId?.takeIf { cloud.deviceApprovalReportingSupported && it.isNotBlank() }
    }

    /** Keeps SSE and DeviceEvents streams active in background while local pending approvals await remote decisions. */
    fun setPendingLocalApprovalsActive(active: Boolean) {
        val cloud = slot(GatewayEndpointRole.CLOUD)
        cloud.eventStreamCoordinator?.setBackgroundKeepOpen(active)
        cloud.deviceEventsCoordinator?.setBackgroundKeepOpen(active)
    }

    /**
     * Reports a local Android pending approval / ask_user prompt to Cloud (`POST /v2/devices/self/approvals`)
     * so paired devices (e.g. iPhone) immediately see it and can act on it.
     * Degrades silently on HTTP 404/501 or offline Cloud connections.
     */
    suspend fun reportLocalDeviceApproval(
        request: DeviceApprovalReportRequest,
        ownerId: String,
    ): DeviceApprovalReportResponse? {
        val cloud = slot(GatewayEndpointRole.CLOUD)
        if (cloud !== this) return cloud.reportLocalDeviceApproval(request, ownerId)
        ready.await()
        val source = pairingMutex.withLock {
            if (localApprovalOwnerId() != ownerId) return null
            client ?: return null
        }
        return try {
            source.reportDeviceApproval(request)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (auth: MacGatewayException.Unauthorized) {
            forget(source, auth)
            null
        } catch (error: Exception) {
            if (error is MacGatewayException.NotFound ||
                (error is MacGatewayException.Server && error.statusCode == 501)
            ) {
                pairingMutex.withLock { if (client === source) deviceApprovalReportingSupported = false }
            }
            null
        }
    }

    /**
     * Mirrors a local Android approval decision (`approve` / `deny` / `answer`) back to Cloud
     * (`POST /v2/approvals/{id}/resolve`) so paired devices clear their pending approval card immediately.
     */
    suspend fun syncLocalDeviceApprovalResolved(id: String, receipt: ApprovalResolveRequest): Boolean {
        val cloud = slot(GatewayEndpointRole.CLOUD)
        if (cloud !== this) return cloud.syncLocalDeviceApprovalResolved(id, receipt)
        ready.await()
        val source = pairingMutex.withLock {
            if (receipt.actorDeviceId == null || receipt.actorDeviceId != localApprovalOwnerId()) return false
            client ?: return false
        }
        return try {
            source.resolvePendingApproval(id, receipt, trustedForeground = false).resolved
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (auth: MacGatewayException.Unauthorized) {
            forget(source, auth)
            false
        } catch (missing: MacGatewayException.NotFound) {
            missing.code == "approval_not_found"
        } catch (_: Exception) {
            false
        }
    }

    private fun observeNotificationAccess(reporter: DeviceContextSnapshotReporter) {
        if (Build.VERSION.SDK_INT < 26) return
        val resolver = context.contentResolver
        val observer = object : ContentObserver(Handler(Looper.getMainLooper())) {
            override fun onChange(selfChange: Boolean) {
                backgroundScope.launch { reporter.refreshNotificationAccess() }
            }
        }
        val registered = runCatching {
            resolver.registerContentObserver(AndroidSettings.Secure.getUriFor(LISTENER_ACCESS_SETTING), false, observer)
        }.isSuccess
        backgroundScope.coroutineContext[Job]?.invokeOnCompletion {
            reporter.resetConnectionSession()
            if (registered) resolver.unregisterContentObserver(observer)
        }
    }

    suspend fun setNotificationInsightEnabled(enabled: Boolean) {
        val cloud = slot(GatewayEndpointRole.CLOUD)
        cloud.ready.await()
        cloud.deviceContextReporter?.setNotificationEnabled(enabled)
    }

    suspend fun setDeviceContextSnapshotEnabled(enabled: Boolean) {
        val cloud = slot(GatewayEndpointRole.CLOUD)
        cloud.ready.await()
        cloud.deviceContextReporter?.setEnabled(enabled)
    }

    suspend fun reportDeviceContextSnapshot(
        force: Boolean = false,
        stateTransition: Boolean = false,
    ): Boolean {
        val cloud = slot(GatewayEndpointRole.CLOUD)
        cloud.ready.await()
        return cloud.deviceContextReporter?.reportIfNeeded(force = force, stateTransition = stateTransition) ?: false
    }

    suspend fun refreshDeviceContextSnapshot(): DeviceContextSnapshotResponse? {
        val cloud = slot(GatewayEndpointRole.CLOUD)
        cloud.ready.await()
        return cloud.deviceContextReporter?.refreshSnapshot()
    }

    /** Fetches synced cross-device daily health summaries from the paired Cloud Gateway (Track H-2). */
    suspend fun getCloudHealthSummary(
        days: Int? = null,
        startDate: String? = null,
        endDate: String? = null,
        deviceId: String? = null,
        includeWorkouts: Boolean = true,
    ): Result<kotlinx.serialization.json.JsonObject> {
        val cloud = slot(GatewayEndpointRole.CLOUD)
        cloud.ready.await()
        val source = pairingMutex.withLock { cloud.client }
            ?: return Result.failure(app.amber.core.ai.tools.CloudHealthNotPairedException())
        return try {
            Result.success(
                source.getHealthSummary(
                    days = days,
                    startDate = startDate,
                    endDate = endDate,
                    deviceId = deviceId,
                    includeWorkouts = includeWorkouts,
                ),
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (auth: MacGatewayException.Unauthorized) {
            cloud.forget(source, auth)
            Result.failure(auth)
        } catch (error: Throwable) {
            Result.failure(error)
        }
    }

    /** Fetches synced cross-device domain health details from the paired Cloud Gateway (Track H-2). */
    suspend fun getCloudHealthDetail(
        domain: String,
        date: String? = null,
        startDate: String? = null,
        endDate: String? = null,
        workoutId: String? = null,
        deviceId: String? = null,
    ): Result<kotlinx.serialization.json.JsonObject> {
        val cloud = slot(GatewayEndpointRole.CLOUD)
        cloud.ready.await()
        val source = pairingMutex.withLock { cloud.client }
            ?: return Result.failure(app.amber.core.ai.tools.CloudHealthNotPairedException())
        return try {
            Result.success(
                source.getHealthDetail(
                    domain = domain,
                    date = date,
                    startDate = startDate,
                    endDate = endDate,
                    workoutId = workoutId,
                    deviceId = deviceId,
                ),
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (auth: MacGatewayException.Unauthorized) {
            cloud.forget(source, auth)
            Result.failure(auth)
        } catch (error: Throwable) {
            Result.failure(error)
        }
    }

    /** Triggers an incremental PersonalTodo sync against the paired cloud gateway. */
    fun syncTodosWithCloud() {
        val cloud = slot(GatewayEndpointRole.CLOUD)
        cloud.backgroundScope.launch {
            cloud.ready.await()
            cloud.todoSyncCoordinator?.syncTodos(PersonalTodoCloudSyncCoordinator.TRIGGER_MANUAL)
        }
    }

    /**
     * Runs a unified cross-device sync across Soul (`/v2/soul`), Memory (`/v2/memory/changes` and
     * `/v2/memory/batch`), PersonalTodo (`/v2/todos`), and Rules (`/v2/rules`) on the Cloud slot
     * and updates [crossDeviceSyncSummary] with a human-readable snapshot.
     */
    suspend fun syncAllCrossDeviceData(expectedGeneration: Long? = null): CrossDeviceSyncSummary {
        val cloud = slot(GatewayEndpointRole.CLOUD)
        cloud.ready.await()
        return cloud.crossDeviceSyncMutex.withLock {
            val (activeClient, previous, memoryEnabled) = pairingMutex.withLock {
                val snapshot = cloud._state.value
                if (expectedGeneration != null && expectedGeneration != snapshot.generation) {
                    return cloud._crossDeviceSyncSummary.value
                }
                val source = cloud.client ?: return CrossDeviceSyncSummary(lastError = "未连接到云端")
                val previous = cloud._crossDeviceSyncSummary.value
                cloud._crossDeviceSyncSummary.value = previous.copy(syncing = true, lastError = null)
                Triple(source, previous, snapshot.cloudFullMemorySyncEnabled)
            }

            suspend fun attemptSync(sync: suspend () -> Boolean): Boolean = try {
                sync()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                false
            }

            try {
                val soulOk = cloud.soulSyncCoordinator?.let {
                    attemptSync { it.reconcile(AgentSoulCloudSyncCoordinator.TRIGGER_SYNC_ONCE, source = activeClient) != null }
                }
                val memoryOk = cloud.memorySyncCoordinator?.takeIf { memoryEnabled }?.let {
                    attemptSync { it.syncMemory(MemoryCloudSyncCoordinator.TRIGGER_MANUAL, source = activeClient) }
                }
                val todoOutcome = cloud.todoSyncCoordinator?.syncTodos(
                    trigger = PersonalTodoCloudSyncCoordinator.TRIGGER_MANUAL,
                    source = MacGatewayClientTodoSyncTransport(activeClient),
                )
                var rules: List<CloudDetailRule>? = null
                var rulesOk: Boolean? = null
                var rulesSupported = true
                if (cloud.client === activeClient) {
                    try {
                        rules = activeClient.getRules().rules
                        rulesOk = true
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (auth: MacGatewayException.Unauthorized) {
                        cloud.forget(activeClient, auth)
                    } catch (_: MacGatewayException.NotFound) {
                        rulesSupported = false
                    } catch (server: MacGatewayException.Server) {
                        if (server.statusCode == 501) rulesSupported = false else rulesOk = false
                    } catch (_: Exception) {
                        rulesOk = false
                    }
                }

                val failures = buildList {
                    if (soulOk == false) add("人设")
                    if (memoryOk == false) add("记忆")
                    if (todoOutcome?.synced == false && todoOutcome.supported) add("待办")
                    if (rulesOk == false) add("规则")
                }
                pairingMutex.withLock {
                    if (cloud.client !== activeClient) return CrossDeviceSyncSummary(lastError = "云端连接已变化")
                    val summary = CrossDeviceSyncSummary(
                        lastSyncAtMs = if (failures.isEmpty()) cloud.nowMs() else previous.lastSyncAtMs,
                        soulSynced = soulOk,
                        memorySynced = memoryOk,
                        todoSynced = todoOutcome?.synced,
                        todoSupported = todoOutcome?.supported ?: true,
                        rulesSynced = rulesOk,
                        rulesSupported = rulesSupported,
                        rulesCount = rules?.size,
                        activeRulesCount = rules?.count { it.status.equals("active", ignoreCase = true) },
                        lastError = failures.takeIf { it.isNotEmpty() }?.joinToString("、", prefix = "未能同步", postfix = "，请稍后重试"),
                    )
                    cloud._crossDeviceSyncSummary.value = summary
                    summary
                }
            } finally {
                cloud._crossDeviceSyncSummary.update { if (cloud.client === activeClient) it.copy(syncing = false) else it }
            }
        }
    }

    suspend fun createHandoff(
        request: ConversationHandoffCreateRequest,
        expectedGeneration: Long? = null,
        requestAnchor: String? = null,
    ): ConversationHandoffItem = deliveryGate.run(request.roundtripId.takeIf { request.autoReturn }) {
        val activeClient = requireClient(expectedGeneration)
        try {
            val connection = state.value.connection
            val report = if (connection != null && request.autoReturn && !request.roundtripId.isNullOrBlank() &&
                request.sourceConversationId != null && request.targetDeviceId != null
            ) collab?.prepare(activeClient, connection, request.roundtripId, request.sourceConversationId,
                request.targetDeviceId, requestAnchor, CollabAliases(roundtripId = request.roundtripId,
                    workItemId = request.workItemId), request.pendingTask ?: request.summary) else null
            if (client !== activeClient) throw MacGatewayException.Unreachable()
            postDelivery(report) { activeClient.createHandoff(request, report) }.also { created ->
                if (report != null && (created.taskId != report.taskId || created.roundtripId != report.taskId ||
                        created.deliveryId.isNullOrBlank())) throw MacGatewayException.InvalidResponse()
                if (request.autoReturn && !request.roundtripId.isNullOrBlank() &&
                    request.sourceConversationId != null && request.targetDeviceId != null
                ) {
                    val id = created.roundtripId?.trim()?.takeIf { it.isNotEmpty() } ?: request.roundtripId.trim()
                    if (client !== activeClient) return@also
                    val phase = connection?.let { collab?.ledger?.settledPhase(it.collabRealm, id) }
                    if (connection != null && requestAnchor != null &&
                        collab?.ledger?.recordedMessage(request.sourceConversationId, requestAnchor) == true) {
                        timelineSink.upsertCrossDeviceCard(request.sourceConversationId, UIMessagePart.CrossDeviceCard(
                            kind = CrossDeviceUnifiedContract.CARD_KIND_RESULT, cardId = "collab:${connection.collabRealm}:$id",
                            sourceDeviceId = request.targetDeviceId, title = "跨设备协作", status = "pending", createdAt = nowMs(),
                        ).let { if (phase == null) it else it.terminal(phase) })
                    }
                    if (phase != null) return@also
                    pairingMutex.withLock {
                        if (client !== activeClient) return@withLock
                        receipts.expect(id, request.sourceConversationId, request.targetDeviceId, requestAnchor ?: created.id)
                        applyTaskLocked(CrossDeviceTaskSnapshot(
                            roundtripId = id, conversationId = request.sourceConversationId,
                            targetDeviceId = request.targetDeviceId, phase = "queued", revision = -1,
                        ))
                    }
                }
            }
        } catch (auth: MacGatewayException.Unauthorized) {
            forget(activeClient, auth)
            throw auth
        } catch (error: MacGatewayException) {
            if (isEndpointNotFound(error)) {
                _crossDeviceFeatures.update { it.copy(handoffsSupported = false) }
            }
            throw error
        }
    }

    suspend fun refreshLatestHandoffs(
        sinceMs: Long? = null,
        expectedGeneration: Long? = null,
    ): List<ConversationHandoffItem> {
        ready.await()
        return handoffRefreshMutex.withLock {
            val (source, connection) = pairingMutex.withLock {
                if (expectedGeneration != null && expectedGeneration != _connectionGeneration.value) return _latestHandoffs.value
                val paired = client ?: return emptyList()
                paired to (_state.value.connection ?: return emptyList())
            }
            val response = try {
                source.listLatestHandoffs(sinceMs)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (auth: MacGatewayException.Unauthorized) {
                forget(source, auth)
                return emptyList()
            } catch (error: Exception) {
                pairingMutex.withLock {
                    if (client !== source) return emptyList()
                    if (error is MacGatewayException.NotFound ||
                        (error is MacGatewayException.Server && error.statusCode == 501)
                    ) {
                        _handoffSupported.value = false
                        _crossDeviceFeatures.update { it.copy(handoffsSupported = false) }
                        _latestHandoffs.value = emptyList()
                    } else {
                        _latestHandoffs.update { items -> items.filterNot { it.isExpiredAt(nowMs() + handoffClockOffsetMs) } }
                    }
                    rebuildAggregatedWave2Inboxes()
                }
                return _latestHandoffs.value
            }

            pairingMutex.withLock {
                if (client !== source) return emptyList()
                val now = nowMs()
                val serverNow = response.serverTimeMs.takeIf { it > 0L } ?: now
                handoffClockOffsetMs = serverNow - now
                val dismissed = readHandoffDismissals(dataStore.data.first(), handoffDismissalsKey(connection), serverNow)
                val filtered = response.items
                    .filterNot { it.isExpiredAt(serverNow) || it.sourceDeviceId == connection.deviceId || it.id in dismissed }
                    .sortedByDescending { it.createdAtMs }
                _handoffSupported.value = true
                _latestHandoffs.value = filtered
                rebuildAggregatedWave2Inboxes()
                filtered
            }
        }
    }

    suspend fun refreshAllLatestHandoffs(): List<CrossDeviceHandoffEntry> = coroutineScope {
        val cloud = async { slot(GatewayEndpointRole.CLOUD).refreshLatestHandoffs() }
        val mac = async { slot(GatewayEndpointRole.MAC).refreshLatestHandoffs() }
        cloud.await()
        mac.await()
        crossDeviceHandoffs.value
    }

    /** A received handoff continues in a local conversation, independent of the source host. */
    internal suspend fun isCurrentHandoff(entry: CrossDeviceHandoffEntry): Boolean {
        val source = slot(entry.slotRole)
        source.ready.await()
        return pairingMutex.withLock { source.currentHandoffClientLocked(entry) != null }
    }

    suspend fun prepareHandoffContinuation(entry: CrossDeviceHandoffEntry): Boolean {
        if (!isCurrentHandoff(entry)) return false
        val target = _selectedDialogueRole.value?.let(::slot) ?: return true
        return target.setCloudDialogueEnabled(false, target.state.value.generation)
    }

    internal suspend fun prepareCheckpointContinuation(checkpoint: DeviceSessionCheckpoint): Boolean {
        val cloud = slot(GatewayEndpointRole.CLOUD)
        val current = pairingMutex.withLock {
            cloud.client != null &&
                checkpoint.isFreshAt(cloud.nowMs()) &&
                cloud._remoteCheckpoints.value.any { it == checkpoint }
        }
        if (!current) return false
        val target = _selectedDialogueRole.value?.let(::slot) ?: return true
        return target.setCloudDialogueEnabled(false, target.state.value.generation)
    }

    suspend fun dismissHandoff(entry: CrossDeviceHandoffEntry): Boolean {
        val target = slot(entry.slotRole)
        target.ready.await()
        val source = pairingMutex.withLock {
            val paired = target.currentHandoffClientLocked(entry) ?: return false
            val connection = target._state.value.connection ?: return false
            val key = target.handoffDismissalsKey(connection)
            target.dataStore.edit { prefs ->
                val now = target.nowMs() + target.handoffClockOffsetMs
                val dismissed = target.readHandoffDismissals(prefs, key, now) +
                    (entry.item.id to entry.item.expiresAtMs)
                prefs[key] = JsonObject(dismissed.mapValues { JsonPrimitive(it.value) }).toString()
            }
            target._latestHandoffs.update { list -> list.filterNot { it.id == entry.item.id } }
            target.rebuildAggregatedWave2Inboxes()
            paired
        }

        try {
            source.deleteHandoff(entry.item.id)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (auth: MacGatewayException.Unauthorized) {
            target.forget(source, auth)
        } catch (_: Exception) {
            // Keep the local receipt through the item's TTL if the remote delete could not commit.
        }
        return true
    }

    private fun currentHandoffClientLocked(entry: CrossDeviceHandoffEntry): MacGatewayClient? =
        client?.takeIf {
            entry.connectionGeneration == _connectionGeneration.value &&
                entry.item in _latestHandoffs.value && !entry.item.isExpiredAt(nowMs() + handoffClockOffsetMs)
        }

    private fun handoffDismissalsKey(connection: MacGatewayConnection) =
        stringPreferencesKey("${prefix}handoff_dismissed_${connection.gatewayId}:${connection.deviceId}")

    private fun readHandoffDismissals(
        prefs: Preferences,
        key: Preferences.Key<String>,
        serverNowMs: Long,
    ): Map<String, Long> {
        val raw = prefs[key] ?: return emptyMap()
        val objectValue = runCatching { MacGatewayJson.parseToJsonElement(raw) as? JsonObject }.getOrNull()
            ?: return emptyMap()
        return objectValue.mapNotNull { (id, value) ->
            (value as? JsonPrimitive)?.longOrNull?.takeIf { it > serverNowMs }?.let { id to it }
        }.toMap()
    }

    // Both slots publish under the shared pairingMutex, including connection resets.
    private fun rebuildAggregatedWave2Inboxes() {
        val owner = root ?: this
        val slots = if (root != null) listOf(owner, this)
            else if (_state.value.loaded) listOf(this, slot(GatewayEndpointRole.MAC))
            else listOf(this)

        owner._crossDeviceApprovals.value = slots.flatMap { slot ->
            val connection = slot._state.value.connection ?: return@flatMap emptyList()
            val now = slot.nowMs() + slot.approvalClockOffsetMs
            slot._pendingApprovals.value
                .filterNot { it.isExpiredAt(now) }
                .filterNot {
                    val src = it.sourceDeviceId?.trim()
                    !src.isNullOrEmpty() && src.equals(connection.deviceId, ignoreCase = true)
                }
                .map { CrossDeviceApprovalEntry(slot.endpointRole, connection.name, it, slot._connectionGeneration.value) }
        }.sortedByDescending { it.item.createdAtMs }

        val cloudSlots = slots.filter { it.endpointRole == GatewayEndpointRole.CLOUD }
        val allHandoffs = cloudSlots.flatMap { slot ->
            val connection = slot._state.value.connection ?: return@flatMap emptyList()
            val now = slot.nowMs() + slot.handoffClockOffsetMs
            slot._latestHandoffs.value
                .filterNot { it.isExpiredAt(now) }
                .map { CrossDeviceHandoffEntry(slot.endpointRole, connection.name, it, slot._connectionGeneration.value) }
        }.sortedByDescending { it.item.createdAtMs }
        owner._crossDeviceHandoffs.value = allHandoffs.filter { it.item.canContinue }
        owner._incomingReturnResultHandoffs.value = allHandoffs.filter { it.item.canReturn }
        owner._incomingRelayItems.value = cloudSlots
            .flatMap { slot -> slot.directInbox.value + slot._slotRelayItems.value.filter(slot::isVisibleRelayInboxItem) }
            .distinctBy { it.id }
            .sortedByDescending { it.createdAtMs }

        owner._incomingCallReceipts.value = cloudSlots
            .flatMap { it._slotCallReceipts.value }
            .distinctBy { it.callId.ifBlank { "${it.tool}:${it.createdAtMs}" } }
            .sortedByDescending { it.createdAtMs }

        val activities = buildList {
            owner._crossDeviceApprovals.value.forEach { entry ->
                val item = entry.item
                val source = CrossDeviceWave2Contract.formatPlatformLabel(item.sourcePlatform)
                    .takeIf { it != "其他设备" } ?: entry.gatewayName.ifBlank { "其他设备" }
                add(
                    CrossDeviceActivityItem(
                        id = "approval:${item.id}",
                        kind = CrossDeviceActivityKind.APPROVAL,
                        title = if (item.isAskUser) "待回答提问" else "待处理确认",
                        subtitle = item.question?.takeIf { it.isNotBlank() }
                            ?: item.detail.ifBlank { item.toolName.ifBlank { "等待确认" } },
                        sourceLabel = source,
                        statusLabel = "待处理",
                        createdAtMs = item.createdAtMs,
                    ),
                )
            }
            owner._crossDeviceHandoffs.value.forEach { entry ->
                val item = entry.item
                add(
                    CrossDeviceActivityItem(
                        id = "handoff:${item.id}",
                        kind = CrossDeviceActivityKind.HANDOFF,
                        title = item.title?.takeIf { it.isNotBlank() } ?: "对话接力",
                        subtitle = item.summary.ifBlank { "等待继续对话" },
                        sourceLabel = item.sourceLabel(),
                        statusLabel = "待继续",
                        createdAtMs = item.createdAtMs,
                    ),
                )
            }
            owner._incomingRelayItems.value.forEach { item ->
                val source = item.sourceDeviceName.takeIf { it.isNotBlank() }
                    ?: CrossDeviceWave2Contract.formatPlatformLabel(item.sourcePlatform)
                val title = item.filename?.takeIf { it.isNotBlank() }
                    ?: when (item.kind) {
                        RelayContract.KIND_CLIPBOARD -> "剪贴板文字"
                        RelayContract.KIND_IMAGE -> "图片"
                        else -> "文件"
                    }
                add(
                    CrossDeviceActivityItem(
                        id = "relay:${item.id}",
                        kind = CrossDeviceActivityKind.RELAY,
                        title = title,
                        subtitle = item.textPreview?.takeIf { it.isNotBlank() } ?: "来自 $source 的快传内容",
                        sourceLabel = source,
                        statusLabel = "待接收",
                        createdAtMs = item.createdAtMs,
                    ),
                )
            }
            owner._incomingCallReceipts.value.forEach { receipt ->
                val source = receipt.targetDeviceName?.takeIf { it.isNotBlank() }
                    ?: receipt.sourceDeviceName?.takeIf { it.isNotBlank() }
                    ?: "其他设备"
                val statusLabel = when (receipt.status.lowercase()) {
                    CrossDeviceUnifiedContract.CALL_STATUS_COMPLETED, "ok" -> "已完成"
                    CrossDeviceUnifiedContract.CALL_STATUS_PENDING, "accepted" -> "进行中"
                    else -> "未完成"
                }
                add(
                    CrossDeviceActivityItem(
                        id = "call:${receipt.callId.ifBlank { "${receipt.tool}:${receipt.createdAtMs}" }}",
                        kind = CrossDeviceActivityKind.CALL_RECEIPT,
                        title = receipt.summary?.takeIf { it.isNotBlank() } ?: "跨设备调用",
                        subtitle = receipt.error?.message?.takeIf { it.isNotBlank() } ?: statusLabel,
                        sourceLabel = source,
                        statusLabel = statusLabel,
                        createdAtMs = receipt.createdAtMs,
                    ),
                )
            }
        }.sortedByDescending { it.createdAtMs }.take(20)
        owner._recentCrossDeviceActivities.value = activities
    }

    private fun isEndpointNotFound(error: Throwable): Boolean =
        error is MacGatewayException.NotFound ||
            (error is MacGatewayException.Server && (error.statusCode == 404 || error.statusCode == 501))

    /**
     * Client-initiated cross-device tool call (`POST /v2/devices/{targetDeviceId}/calls`, contract §2.1).
     * Automatically marks `deviceCallsSupported = false` on HTTP 404/501.
     */
    suspend fun createDeviceCall(
        targetDeviceId: String,
        request: DeviceCallCreateRequest,
        expectedGeneration: Long? = null,
    ): DeviceCallStatusResponse = submitDeviceCall(targetDeviceId, request, expectedGeneration, false, null)

    private suspend fun <T> postDelivery(report: CollabEnvelope?, post: suspend () -> T): T = try {
        post()
    } catch (error: MacGatewayException) {
        if (report != null) error.rejectionCode()?.let { collab?.ledger?.reject(report, it) }
        throw error
    }

    private suspend fun submitDeviceCall(
        targetDeviceId: String, request: DeviceCallCreateRequest, expectedGeneration: Long?,
        composer: Boolean, report: CollabEnvelope?,
    ): DeviceCallStatusResponse {
        val activeClient = requireClient(expectedGeneration)
        return try {
            val response = postDelivery(report) { activeClient.createDeviceCall(targetDeviceId, request, report) }
            if (composer && response.callId.isBlank()) {
                val code = response.error?.code ?: "mac_task_not_submitted"
                if (report != null) collab?.ledger?.reject(report, code)
                throw MacGatewayException.Server(response.error?.message?.takeIf { it.isNotBlank() } ?: code)
            }
            if (report != null && report.taskId != response.callId) throw MacGatewayException.InvalidResponse()
            if (!composer) trackDeviceCall(activeClient, targetDeviceId, request, response)
            _crossDeviceFeatures.update { it.copy(deviceCallsSupported = true) }
            response
        } catch (auth: MacGatewayException.Unauthorized) {
            forget(activeClient, auth)
            throw auth
        } catch (error: Exception) {
            if (isEndpointNotFound(error)) {
                _crossDeviceFeatures.update { it.copy(deviceCallsSupported = false) }
            }
            throw error
        }
    }

    internal suspend fun syncCollabCenter(source: MacGatewayClient, device: String) {
        val ledger = collab?.ledger ?: return
        ledger.sync(source, device) { item ->
            if (client !== source || item.owner != device || item.aliasConflict || item.prunedAtMs != null) return@sync
            val tracked = _deviceTasks.value[item.taskId]
            if (tracked?.settled == true || tracked == null &&
                (item.state != "waiting" || ledger.waiting(device, item.taskId) == null)) return@sync
            if (item.branches.isNotEmpty()) {
                applyCenterProgress(source, item)
            } else {
                // Sync pages normally contain summaries only. A detail failure must not block the cursor.
                try {
                    collabDetail(source, item)
                } catch (_: MacGatewayException) {
                    // SSE and the active-task refresh can still catch up.
                }
            }
        }
    }

    internal suspend fun collabDetail(source: MacGatewayClient, entry: CenterEntry): CenterEntry {
        val item = source.centerDetail(entry.taskId)
        val device = state.value.connection?.deviceId
        if (client !== source || device == null || !entry.sameDelivery(item, device))
            throw MacGatewayException.InvalidResponse()
        applyCenterProgress(source, item)
        return item
    }

    private suspend fun applyCenterProgress(source: MacGatewayClient, item: CenterEntry) {
        val ledger = collab?.ledger ?: return
        val device = state.value.connection?.deviceId ?: return
        val snapshot = item.ownerProgress(device) ?: return
        pairingMutex.withLock {
            if (client !== source || state.value.connection?.deviceId != device) return
            val prior = _deviceTasks.value[item.taskId]
            if (prior?.settled == true) return
            val start = ledger.start("cloud", item.taskId) ?: return
            if (!item.matches(start.copy(deliveryId = item.deliveryId)) ||
                start.aliases.callId != snapshot.callId || start.aliases.roundtripId != snapshot.roundtripId) return
            val projection = ledger.dao.latest("cloud", item.taskId)
            if (projection != null) {
                if (prior != null && projection.delivery_id == item.deliveryId &&
                    projection.result_version == item.resultVersion && projection.owner_device_id == device &&
                    projection.target_conversation_id == prior.conversationId && prior.targetDeviceId == item.executor
                ) ledger.settledPhase("cloud", item.taskId)?.let { finishTaskLocked(prior, it) }
                return
            }
            if (prior == null && snapshot.terminal) return
            applyTaskLocked(snapshot)
            val applied = _deviceTasks.value[item.taskId]?.snapshot
            if (snapshot.terminal && applied?.revision == snapshot.revision && applied.phase == snapshot.phase)
                scheduleDelivery(source, item.taskId)
        }
    }

    // All mutations are serialized with pairing changes. Network reads always happen outside the lock.
    private suspend fun applyTaskLocked(snapshot: CrossDeviceTaskSnapshot, now: Long = nowMs(), localCommit: Boolean = false) {
        if (endpointRole != GatewayEndpointRole.CLOUD) return
        val device = state.value.connection?.deviceId ?: return
        val id = snapshot.id ?: return
        val owner = snapshot.callId?.let(::resolveDeviceCallTarget)
        if (owner != null && (snapshot.conversationId != null && !owner.conversationId.equals(snapshot.conversationId, true) ||
                snapshot.targetDeviceId != null && owner.deviceId != snapshot.targetDeviceId)) return
        // A remote execution snapshot can precede its local raw result.
        val prior = _deviceTasks.value[id]
        val registration = collab?.ledger?.dao?.receipt("cloud", "execute:$id")
        if (!localCommit && registration?.status in setOf("rejected", "orphaned")) return
        val raw = prior?.rawDelivery == true || owner != null || (snapshot.callId == null && receipts.expects(id)) ||
            registration?.message_kind == "execute"
        val next = if (snapshot.terminal && raw && !localCommit) snapshot.copy(status = "pending") else snapshot
        val task = next.mergeTask(prior, device, now) ?: return
        if (!localCommit && snapshot.revision >= 0 && collab != null) {
            if (snapshot.messageKind == "raw_result") {
                if (collab.ledger.dao.latest("cloud", id) != null) return
            } else if (!collab.ledger.acceptProgress(task)) return
        }
        _deviceTasks.value += id to task.copy(rawDelivery = raw)
    }

    private suspend fun finishTaskLocked(task: CrossDeviceTask, status: String) {
        val snap = task.snapshot
        val phase = if (snap.phase == "cancelled") "cancelled" else status
        applyTaskLocked(snap.copy(
            phase = phase, status = status, revision = snap.revision + 1, statusLine = null,
            approvalId = null, finishedAtMs = snap.finishedAtMs ?: (nowMs() + task.clockOffsetMs),
        ), localCommit = true)
    }

    internal suspend fun finishReturnResult(entry: CrossDeviceHandoffEntry, phase: String) {
        pairingMutex.withLock {
            if (entry.connectionGeneration != connectionGeneration.value) return
            val item = entry.item
            val task = _deviceTasks.value[item.roundtripKey()] ?: return
            if (!task.settled && task.snapshot.roundtripId == task.id &&
                task.targetDeviceId == item.sourceDeviceId && task.snapshot.originDeviceId == item.targetDeviceId &&
                task.conversationId.equals(item.targetConversationId, true)
            ) finishTaskLocked(task, phase)
        }
    }

    private suspend fun finishCallLocked(receipt: CrossDeviceCallReceipt) {
        val task = _deviceTasks.value[receipt.callId] ?: return
        if (task.settled || task.snapshot.callId == null || task.rawDelivery ||
            !receipt.targetDeviceId.isNullOrBlank() && receipt.targetDeviceId != task.targetDeviceId) return
        when (receipt.status) {
            "completed", "ok" -> finishTaskLocked(task, "completed")
            "failed", "error" -> finishTaskLocked(task, "failed")
        }
    }

    private suspend fun trackDeviceCall(
        source: MacGatewayClient, target: String?, request: DeviceCallCreateRequest?, response: DeviceCallStatusResponse,
        originToolOnly: Boolean = false,
    ) = pairingMutex.withLock {
        // A dedicated read stays local to its tool, including legacy GETs without a flag or request.
        if (originToolOnly || response.originToolOnly == true || request?.tool == VIDEO_WATCH_RPC) return@withLock
        if (client !== source || response.callId.isBlank()) return@withLock
        if (request?.conversationId != null && target != null && response.status == "pending") {
            applyTaskLocked(CrossDeviceTaskSnapshot(
                callId = response.callId, conversationId = request.conversationId, targetDeviceId = target,
                phase = "queued", revision = -1,
            ))
        }
        response.progress?.let { applyTaskLocked(it) }
        finishCallLocked(CrossDeviceCallReceipt(callId = response.callId, status = response.status))
        incomingCallReceipts.value.firstOrNull { it.callId == response.callId }?.let { finishCallLocked(it) }
    }

    internal var recoverHandoff: (suspend (CrossDeviceHandoffEntry, CollabEnvelope) -> Boolean)? = null

    internal suspend fun retrySummary(entry: CenterEntry) {
        val generation = connectionGeneration.value
        val source = requireClient(generation)
        recoverDelivery(source, generation, entry.taskId, entry)
    }

    // Do not hold pairingMutex over a network call. SSE, foreground and explicit retry share one
    // task gate with POST. Only a still-processing row may claim after another caller finishes.
    private suspend fun recoverDelivery(
        source: MacGatewayClient, generation: Long, task: String, retry: CenterEntry? = null,
    ) = deliveryGate.run(task) {
        val session = collab ?: return@run
        val connection = state.value.connection ?: return@run
        fun current() = client === source && generation == connectionGeneration.value
        if (!current()) return@run
        val start = session.ledger.waiting(connection.deviceId, task) ?: return@run
        try {
            val record = session.committed(source, connection.deviceId, start, start.resultVersion, retry)
            if (!current()) return@run
            if (record.state == "orphaned") {
                forgetUnprojectableTask(source, task)
                return@run
            }
            val fields = record.result ?: return@run
            if (start.aliases.callId == task) {
                projectComposerMacReceiptLocked(source, CrossDeviceCallReceipt(callId = task), record)
            } else if (start.aliases.roundtripId == task) {
                val item = MacGatewayJson.decodeFromJsonElement(ConversationHandoffItem.serializer(), fields)
                if (item.roundtripKey() == task) recoverHandoff?.invoke(
                    CrossDeviceHandoffEntry(endpointRole, connection.name, item, generation), record)
            }
        } catch (error: UnsupportedDelivery) {
            forgetUnprojectableTask(source, task)
            unsupportedDelivery(start.origin.conversationId, error)
        } catch (auth: MacGatewayException.Unauthorized) {
            forget(source, auth)
            if (retry != null) throw auth
        } catch (error: MacGatewayException) {
            if (retry != null) throw error
        }
    }

    private fun scheduleDelivery(source: MacGatewayClient, task: String?) {
        if (task.isNullOrBlank() || client !== source || endpointRole != GatewayEndpointRole.CLOUD || collab == null) return
        val generation = connectionGeneration.value
        backgroundScope.launch {
            recoverDelivery(source, generation, task)
        }
    }

    private suspend fun recoverDeliveries(source: MacGatewayClient) {
        val session = collab ?: return
        val connection = state.value.connection ?: return
        val generation = connectionGeneration.value
        for (row in session.ledger.dao.pendingAck(connection.deviceId)) {
            if (client !== source) return
            confirmDelivery(source, row.delivery_id, resume = true)
        }
        for (start in session.ledger.waiting(connection.deviceId)) {
            recoverDelivery(source, generation, start.taskId)
        }
    }

    internal suspend fun confirmReturnDelivery(generation: Long, id: String) {
        val source = client ?: return
        if (connectionGeneration.value == generation) confirmDelivery(source, id)
    }

    private suspend fun confirmDelivery(source: MacGatewayClient, id: String, resume: Boolean = false) {
        if (client !== source) return
        try {
            collab?.confirm(source, id, resume)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (auth: MacGatewayException.Unauthorized) {
            forget(source, auth)
        } catch (_: Exception) {
            // Room owns the projected row. pendingAck resumes it without replaying the answer.
        }
    }

    private suspend fun forgetUnprojectableTask(source: MacGatewayClient, task: String) {
        pairingMutex.withLock {
            if (client !== source) return
            _deviceTasks.value -= task
            if (synchronized(deviceCallTargetsLock) { deviceCallTargets.remove(task) } != null) saveComposerCallsLocked()
        }
    }

    private fun unsupportedDelivery(conversation: String, error: UnsupportedDelivery) {
        (timelineSink as? ConversationStoreCloudDialogueSink)?.reportUnsupported(conversation, error)
    }

    internal suspend fun refreshDeviceTasks(source: MacGatewayClient, reset: Boolean = false) {
        if (endpointRole != GatewayEndpointRole.CLOUD || client !== source) return
        if (reset) taskRefreshMutex.lock() else if (!taskRefreshMutex.tryLock()) return
        try {
            recoverDeliveries(source)
            val before = _deviceTasks.value
            val active = source.activeCrossDeviceTasks()
            val listed = active.items.mapNotNullTo(mutableSetOf()) { it.id }
            val now = nowMs()
            val pending = pairingMutex.withLock {
                if (client !== source) return
                // The list is complete for this origin. A call can disappear after terminal retention
                // while the phone is offline. Never prune a concurrent submission or a newer SSE update.
                _deviceTasks.value = _deviceTasks.value.filterValues {
                    when {
                        it.settled -> (it.snapshot.finishedAtMs ?: 0) >= (active.serverTimeMs ?: now) - 3_600_000
                        it.snapshot.callId == null -> true // confirmed individually by handoffStatus below
                        else -> it.id in listed || before[it.id] != it
                    }
                }
                active.items.forEach { applyTaskLocked(it.copy(serverTimeMs = active.serverTimeMs ?: it.serverTimeMs), now) }
                _deviceTasks.value.values.toList()
            }
            if (!reset && pending.any { it.waiting && it.approval(crossDeviceApprovals.value) == null }) {
                refreshPendingApprovals(_connectionGeneration.value)
            }
            for (task in pending) {
                if (client !== source) return
                try {
                    if (task.snapshot.callId == null && !task.settled) {
                        val snapshot = source.handoffStatus(task.id)
                        if (snapshot.callId == null && snapshot.roundtripId == task.id) pairingMutex.withLock {
                            if (client === source) applyTaskLocked(snapshot)
                        }
                    } else if (task.snapshot.terminal && resolveDeviceCallTarget(task.id) != null) {
                        val result = source.getDeviceCall(task.id)
                        if (result.callId == task.id && result.status != "pending") {
                            projectComposerMacReceipt(source, CrossDeviceCallReceipt(
                                callId = task.id, targetDeviceId = task.targetDeviceId, status = result.status,
                                result = result.result, error = result.error, scope = result.scope, messageKind = result.messageKind,
                            ))
                        }
                    }
                } catch (missing: MacGatewayException.NotFound) {
                    // A retained task can expire between the list and the individual lookup.
                    if (missing.code == "task_not_found") pairingMutex.withLock {
                        if (client === source && _deviceTasks.value[task.id] == task) _deviceTasks.value -= task.id
                    }
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (auth: MacGatewayException.Unauthorized) {
            forget(source, auth)
        } catch (_: Exception) {
            // Older gateways lack the snapshot routes. Keep SSE and legacy receipt handling alive.
        } finally {
            taskRefreshMutex.unlock()
        }
    }

    internal suspend fun cancelDeviceCall(callId: String, generation: Long) =
        requireClient(generation).cancelDeviceCall(callId)

    /** Poll status of a client-initiated device call (`GET /v2/devices/calls/{callId}`, contract §2.1). */
    suspend fun getDeviceCall(
        callId: String,
        expectedGeneration: Long? = null,
        originToolOnly: Boolean = false,
    ): DeviceCallStatusResponse {
        val activeClient = requireClient(expectedGeneration)
        return try {
            activeClient.getDeviceCall(callId).also {
                if (it.callId == callId) trackDeviceCall(activeClient, null, null, it, originToolOnly)
            }
        } catch (auth: MacGatewayException.Unauthorized) {
            forget(activeClient, auth)
            throw auth
        }
    }

    /**
     * Request a short-lived LAN acceleration ticket (`POST /v2/devices/{targetDeviceId}/lan-ticket`, Phase 2 §3.3).
     * Returns `null` on HTTP 404/501 (older cloud daemon) or network failure so callers fall back to cloud.
     */
    suspend fun requestLanTicket(
        targetDeviceId: String,
        request: LanTicketRequest,
        expectedGeneration: Long? = null,
    ): LanTicketResponse? {
        if (!_crossDeviceFeatures.value.lanTicketSupported) return null
        val activeClient = try {
            requireClient(expectedGeneration)
        } catch (_: Exception) {
            return null
        }
        return try {
            val response = activeClient.requestLanTicket(targetDeviceId, request)
            _crossDeviceFeatures.update { it.copy(lanTicketSupported = true) }
            response
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (auth: MacGatewayException.Unauthorized) {
            forget(activeClient, auth)
            null
        } catch (error: Exception) {
            if (isEndpointNotFound(error)) {
                _crossDeviceFeatures.update { it.copy(lanTicketSupported = false) }
            }
            null
        }
    }

    /** Returns an online Mac device visible via Amber Cloud capabilities (Phase 2 §3.4). */
    fun onlineCloudMacDevice(requireTaskConsent: Boolean = false): DeviceCapabilitiesSnapshot? {
        val cloud = slot(GatewayEndpointRole.CLOUD)
        val selfId = cloud.state.value.connection?.deviceId ?: return null
        return cloud.deviceToolLoopState.value.pairedDevices.firstOrNull { device ->
            device.deviceId != selfId &&
                device.live &&
                device.platform.trim().lowercase() in setOf("mac", "macos") &&
                (!requireTaskConsent || ("mac_run_task" in device.tools && device.consent["mac_run_task"] == true))
        }
    }

    /** True when dual-paired users should auto-route Mac actions via Amber Cloud (Phase 2 §3.4). */
    fun shouldPreferCloudForMac(): Boolean = onlineCloudMacDevice(requireTaskConsent = true) != null

    internal suspend fun sendComposerMacTask(
        mac: DeviceCapabilitiesSnapshot,
        conversationId: String,
        parts: List<UIMessagePart>,
        requestId: String,
        replyTo: MessageReplyTo?,
        expectedGeneration: Long,
    ) {
        ready.await()
        val source = requireClient(expectedGeneration)
        val preference = collab?.preference ?: "raw"
        val prepared = CloudDialogueAttachmentUploader.prepare(
            context, conversationId, parts, this, expectedGeneration, targetDeviceId = mac.deviceId,
        )
        val relayIds = prepared.attachments.map {
            it.relayId ?: throw IllegalArgumentException("当前云端暂不支持向 Mac 发送附件")
        }
        val binding = state.value.connection ?: throw MacGatewayException.Unreachable()
        val previous = collab?.ledger?.dao?.alias(binding.collabRealm, "request_id", requestId)
        val id = previous?.task_id ?: Uuid.random().toString()
        val response = deliveryGate.run(id) {
            val report = collab?.prepare(source, binding, id, conversationId, mac.deviceId, requestId,
                CollabAliases(callId = id, requestId = requestId), prepared.effectiveText,
                preference, requireNegotiation = previous == null)
            val response = submitDeviceCall(
                targetDeviceId = mac.deviceId,
                request = DeviceCallCreateRequest(
                    tool = "mac_run_task",
                    arguments = buildJsonObject {
                        put("task", prepared.effectiveText)
                        if (relayIds.isNotEmpty()) put("inputRelayIds", buildJsonArray {
                            relayIds.forEach { add(JsonPrimitive(it)) }
                        })
                    },
                    waitSeconds = 0,
                    conversationId = conversationId,
                ),
                expectedGeneration = expectedGeneration,
                composer = true, report = report,
            )
            val sink = timelineSink.scopedToHost(GatewayEndpointRole.MAC)
            val anchor = (sink as? RichCloudDialogueTimelineSink)?.appendLocalUserMessageWithParts(
                conversationId, prepared.effectiveText, eventId = null, requestId = requestId,
                replyTo = replyTo, parts = prepared.localParts,
            ) ?: run {
                sink.appendLocalUserMessage(conversationId, prepared.effectiveText, null, requestId)
                requestId
            }
            if (client !== source) return@run response
            if (collab != null && collab.ledger.start(binding.collabRealm, response.callId) == null) {
                collab.ledger.register(CollabEnvelope(response.callId, "execute:${response.callId}",
                    CollabOrigin(binding.deviceId, conversationId, anchor), mac.deviceId,
                    CollabAliases(callId = response.callId), binding.collabRealm,
                    deliveryMode = if (preference == "silent") "silent" else "raw"),
                    false, prepared.effectiveText)
            }
            val phase = collab?.ledger?.settledPhase(binding.collabRealm, response.callId)
            if (collab != null) sink.upsertCrossDeviceCard(conversationId, CrossDeviceInboxCardProjector.composerMacTaskCard(
                "mac-task:${binding.gatewayId}:${response.callId}", mac, nowMs()).let {
                if (phase == null) it else it.terminal(phase)
            })
            if (phase != null) return@run response
            pairingMutex.withLock {
                if (client !== source) return@withLock
                receipts.expect("device-call:${response.callId}", conversationId, mac.deviceId, anchor)
                rememberDeviceCallTarget(response.callId, DeviceCallTarget(conversationId, mac.deviceName.ifBlank { "Mac" }, mac.deviceId, anchor))
                applyTaskLocked(CrossDeviceTaskSnapshot(
                    callId = response.callId, conversationId = conversationId, targetDeviceId = mac.deviceId,
                    phase = "queued", revision = -1,
                ))
                response.progress?.let { applyTaskLocked(it) }
                saveComposerCallsLocked()
            }
            response
        }
        val initial = CrossDeviceCallReceipt(
            callId = response.callId, status = response.status, result = response.result, error = response.error,
            scope = response.scope, messageKind = response.messageKind,
        )
        val receipt = incomingCallReceipts.value.firstOrNull { it.callId == response.callId } ?: initial
        try {
            projectComposerMacReceipt(source, receipt)
        } catch (_: MacGatewayException) {
            // Submission is already recorded. The next inbox refresh can retry the result.
            Log.w(TAG, "Could not save the first Mac task receipt")
        }
    }

    // Keep only explicit composer ownership across restarts. Tool calls must never get a second
    // assistant reply just because they carry the same conversationId.
    private suspend fun saveComposerCallsLocked() {
        val saved = synchronized(deviceCallTargetsLock) { deviceCallTargets.toMap() }
        try {
            dataStore.edit { it[composerCallsKey] = MacGatewayJson.encodeToString(saved) }
        } catch (_: IOException) {
            Log.w(TAG, "Could not persist pending Mac task ownership")
        }
    }

    private fun rememberDeviceCallTarget(callId: String, target: DeviceCallTarget) {
        synchronized(deviceCallTargetsLock) {
            deviceCallTargets[callId] = target
            while (deviceCallTargets.size > 64) {
                val oldest = deviceCallTargets.keys.firstOrNull() ?: break
                deviceCallTargets.remove(oldest)
            }
        }
    }

    private fun resolveDeviceCallTarget(callId: String): DeviceCallTarget? =
        synchronized(deviceCallTargetsLock) { deviceCallTargets[callId] }

    private suspend fun projectComposerMacReceipt(
        source: MacGatewayClient,
        incoming: CrossDeviceCallReceipt,
    ) = deliveryGate.run(incoming.callId) {
        if (client !== source) return@run
        try {
            projectComposerMacReceiptLocked(source, incoming)
        } catch (error: UnsupportedDelivery) {
            val start = collab?.ledger?.start("cloud", incoming.callId) ?: return@run
            forgetUnprojectableTask(source, incoming.callId)
            unsupportedDelivery(start.origin.conversationId, error)
        }
    }

    private suspend fun projectComposerMacReceiptLocked(
        source: MacGatewayClient, incoming: CrossDeviceCallReceipt, recovered: CollabEnvelope? = null,
    ): Unit =
        composerMacReceiptMutex.withLock {
            val connection = state.value.connection ?: return
            val start = collab?.ledger?.start(connection.collabRealm, incoming.callId)
            if (start != null && (start.owner != connection.deviceId ||
                collab.ledger.dao.receipt(start.realm, start.eventId)?.status in setOf("rejected", "orphaned"))) return
            val authority = recovered ?: if (start?.state == "waiting" && start.aliases.callId == incoming.callId &&
                incoming.status in setOf("ok", "completed", "failed", "error", "cancelled")
            ) collab.committed(source, connection.deviceId, start, 1) else null
            val receipt = if (authority == null) incoming else {
                val fields = authority.result ?: return
                val sealed = MacGatewayJson.decodeFromJsonElement(CrossDeviceCallReceipt.serializer(), fields)
                if (sealed.callId != incoming.callId) return
                sealed.copy(targetDeviceId = authority.executor, targetDeviceName = incoming.targetDeviceName)
            }
            if (!receipt.isDeviceResult || receipt.callId.isBlank() || client !== source) return
            val pairingId = state.value.connection?.gatewayId ?: return
            val sink = timelineSink.scopedToHost(GatewayEndpointRole.MAC)
            val legacyCard = sink.findCrossDeviceCard("mac-task:$pairingId:${receipt.callId}")
            val tracked = resolveDeviceCallTarget(receipt.callId) ?: authority?.let {
                DeviceCallTarget(it.origin.conversationId, "Mac", it.executor, it.origin.anchorMessageId)
            }
            // Strict gate: only project receipts originating from the composer's explicit "交给 Mac" task
            // (tracked via sendComposerMacTask) or a legacy mac-task card; never fall back to SSE
            // originConversationId for internal CrossDeviceTools calls.
            val result = receipt.result as? JsonObject
            val terminalFailed = when (receipt.status) {
                "failed", "error", "cancelled" -> true
                "ok", "completed" -> {
                    if ((result?.get("accepted") as? JsonPrimitive)?.booleanOrNull == true) return
                    false
                }
                else -> return
            }
            if (tracked == null && legacyCard == null) {
                val prior = _deviceTasks.value[receipt.callId] ?: return
                if (prior.rawDelivery && prior.settled && prior.snapshot.callId == receipt.callId &&
                    (receipt.targetDeviceId.isNullOrBlank() || receipt.targetDeviceId == prior.targetDeviceId)
                ) receipts.record(CrossDeviceReceipts.Event.DUPLICATE_SUPPRESSED)
                return
            }
            val conversationId = tracked?.conversationId ?: legacyCard?.first ?: return
            val target = tracked?.deviceId ?: legacyCard?.second?.sourceDeviceId.orEmpty()
            if (!receipt.targetDeviceId.isNullOrBlank() && target.isNotBlank() && receipt.targetDeviceId != target) return
            val sourceLabel = receipt.targetDeviceName?.trim()?.takeIf { it.isNotEmpty() }
                ?: receipt.sourceDeviceName?.trim()?.takeIf { it.isNotEmpty() }
                ?: tracked?.label
                ?: "Mac"
            val proseText = listOf("detailText", "text", "output", "summary").firstNotNullOfOrNull { field ->
                (result?.get(field) as? JsonPrimitive)?.takeIf { it.isString }?.content.receiptProse()
            } ?: receipt.summary.receiptProse()
                ?: receipt.error?.message.receiptProse()?.takeIf { terminalFailed && !it.contains("HTTP", ignoreCase = true) }
            val attachments = (result?.get("attachments") as? JsonArray).orEmpty().mapNotNull { entry ->
                val fields = entry as? JsonObject ?: return@mapNotNull null
                val mimeType = (fields["mimeType"] as? JsonPrimitive)?.contentOrNull ?: return@mapNotNull null
                DialogueAttachmentWire(
                    mimeType = mimeType,
                    filename = ((fields["name"] ?: fields["filename"]) as? JsonPrimitive)?.contentOrNull,
                    relayId = (fields["relayId"] as? JsonPrimitive)?.contentOrNull,
                    dataBase64 = (fields["dataBase64"] as? JsonPrimitive)?.contentOrNull,
                )
            }
            val mode = authority?.deliveryMode ?: start?.deliveryMode ?: "raw"
            val localParts = if (mode == "raw" && attachments.isNotEmpty() && filesManager != null) {
                receiveCloudDialogueAttachments(source, filesManager, conversationId, pairingId, attachments, allowInline = true)
            } else emptyList()
            if (client !== source) return
            if (mode == "raw" && localParts.size != attachments.size) {
                start?.let { collab.ledger.attachmentFailure(it) }
                return
            }
            if (!terminalFailed && proseText == null && attachments.isEmpty()) return
            val phase = if (receipt.status == "cancelled" || _deviceTasks.value[receipt.callId]?.snapshot?.phase == "cancelled")
                "cancelled" else receipt.status.resultPhase()
            val raw = receipts.prepareRaw(DeviceReceipt(
                conversationId = Uuid.parseOrNull(conversationId) ?: return,
                key = "device-call:${receipt.callId}",
                source = sourceLabel,
                body = authority?.summaryText ?: proseText ?: if (terminalFailed) "${sourceLabel}未能完成操作" else "",
                failed = terminalFailed, phase = phase,
                requestAnchor = tracked?.requestAnchor,
                delivery = (authority ?: CollabEnvelope(receipt.callId, "result:${receipt.callId}",
                    CollabOrigin(connection.deviceId, conversationId, tracked?.requestAnchor), target,
                    CollabAliases(callId = receipt.callId), connection.collabRealm, messageKind = "raw_result",
                    deliveryMode = start?.deliveryMode ?: "raw")).copy(phase = phase,
                    branch = CenterBranch(callId = receipt.callId, result = buildJsonObject {
                        put("text", proseText.orEmpty())
                    }, attachmentRefs = attachments.mapNotNull { it.relayId ?: it.filename })),
            ), target) ?: return
            val card = legacyCard?.takeIf { it.first == conversationId }?.second?.let {
                // Only update the existing card's status. The attributed message owns the body.
                if (phase == "cancelled") it.terminal(phase)
                else CrossDeviceInboxCardProjector.applyComposerMacReceipt(it, CrossDeviceCallReceipt(status = receipt.status))
            }
            val pending = PendingComposerMacReply(source, raw, target, card, localParts)
            val deferred = synchronized(deferredComposerMacRepliesLock) {
                val hasPending = !deferredComposerMacReplies[conversationId].isNullOrEmpty()
                if (sink.isConversationGenerating(conversationId) || hasPending) {
                    val queue = deferredComposerMacReplies.getOrPut(conversationId) { LinkedHashMap() }
                    if (queue.putIfAbsent(raw.key, pending) != null) receipts.record(CrossDeviceReceipts.Event.DUPLICATE_SUPPRESSED)
                    scheduleDeferredComposerMacFlushLocked(conversationId)
                    true
                } else {
                    false
                }
            }
            if (!deferred) {
                // Spec §5.2 & user decision #3: write remote human-readable results directly as a normal
                // attributed assistant message back into the originating conversation.
                persistComposerReply(sink, pending)?.let { confirmDelivery(source, it) }
            }
        }

    private suspend fun persistComposerReply(sink: CloudDialogueTimelineSink, reply: PendingComposerMacReply): String? {
        val raw = reply.raw
        val conversationId = raw.conversationId.toString()
        val connection = state.value.connection ?: return null
        val event = checkNotNull(raw.delivery)
        val outcome = if (sink is ConversationStoreCloudDialogueSink) {
            val target = CollabTarget(connection.collabRealm, connection.deviceId, reply.target, conversationId)
            sink.appendDelivery(conversationId, raw.key, raw.source, raw.body, reply.attachmentParts,
                target, event, reply.legacyCard) { client === reply.source }
        } else sink.appendRemoteAssistantReply(conversationId, raw.key, raw.source, raw.body, reply.attachmentParts)
        if (outcome == DialogueNodeAppendResult.Rejected || client !== reply.source) return null
        receipts.committedRaw(raw, reply.target, outcome)
        pairingMutex.withLock {
            if (client !== reply.source) return null
            val callId = raw.key.removePrefix("device-call:")
            val removed = synchronized(deviceCallTargetsLock) { deviceCallTargets.remove(callId) }
            val task = _deviceTasks.value[callId]
            if (task != null && !task.settled && task.snapshot.callId == callId &&
                task.conversationId.equals(conversationId, true) && task.targetDeviceId == reply.target
            ) finishTaskLocked(task, raw.phase)
            if (removed != null) saveComposerCallsLocked()
        }
        if (sink !is ConversationStoreCloudDialogueSink) reply.legacyCard?.let { sink.upsertCrossDeviceCard(conversationId, it) }
        return event.deliveryId
    }

    private fun scheduleDeferredComposerMacFlushLocked(conversationId: String) {
        if (deferredComposerMacFlushJobs[conversationId]?.isActive == true) return
        deferredComposerMacFlushJobs[conversationId] = backgroundScope.launch {
            try {
                val sink = timelineSink.scopedToHost(GatewayEndpointRole.MAC)
                while (true) {
                    if (sink.isConversationGenerating(conversationId)) {
                        sink.awaitConversationIdle(conversationId)
                        if (sink.isConversationGenerating(conversationId)) {
                            delay(50L)
                            continue
                        }
                    }
                    val next = synchronized(deferredComposerMacRepliesLock) {
                        val queue = deferredComposerMacReplies[conversationId]
                        val firstKey = queue?.keys?.firstOrNull()
                        if (firstKey == null) {
                            deferredComposerMacReplies.remove(conversationId)
                            null
                        } else {
                            queue[firstKey]
                        }
                    } ?: break

                    if (sink.isConversationGenerating(conversationId)) continue

                    val delivery = composerMacReceiptMutex.withLock {
                        if (client === next.source) persistComposerReply(sink, next) else null
                    }
                    synchronized(deferredComposerMacRepliesLock) {
                        val queue = deferredComposerMacReplies[conversationId]
                        queue?.remove(next.raw.key)
                        if (queue.isNullOrEmpty()) {
                            deferredComposerMacReplies.remove(conversationId)
                        }
                    }
                    if (delivery != null) confirmDelivery(next.source, delivery)
                }
            } finally {
                synchronized(deferredComposerMacRepliesLock) {
                    if (deferredComposerMacReplies[conversationId].isNullOrEmpty()) {
                        deferredComposerMacReplies.remove(conversationId)
                    }
                    if (deferredComposerMacFlushJobs[conversationId] === coroutineContext[Job]) {
                        deferredComposerMacFlushJobs.remove(conversationId)
                    }
                }
            }
        }
    }

    /**
     * Dispatches a single real-time SSE event received from `GET /v2/events/stream` (Phase 2 §2.2).
     */
    internal suspend fun handleStreamEvent(
        sourceClient: MacGatewayClient,
        envelope: CrossDeviceEventEnvelope,
    ) {
        when (envelope.type) {
            "chat.sync", "memory.sync" -> {
                val origin = ((envelope.payload as? JsonObject)?.get("originDeviceId") as? JsonPrimitive)?.contentOrNull
                if (!origin.isNullOrBlank() && origin == _state.value.connection?.deviceId) return
                if (envelope.type == "chat.sync") requestChatSync(sourceClient) else requestMemorySync(sourceClient)
            }
            CrossDeviceEventType.APPROVAL_CREATED -> {
                val item = runCatching {
                    MacGatewayJson.decodeFromJsonElement(PendingApprovalItem.serializer(), envelope.payload)
                }.getOrNull() ?: return
                pairingMutex.withLock {
                    if (client !== sourceClient) return
                    _pendingApprovals.update { list ->
                        (list.filterNot { it.id == item.id } + item).sortedByDescending { it.createdAtMs }
                    }
                    rebuildAggregatedWave2Inboxes()
                }
            }

            CrossDeviceEventType.APPROVAL_RESOLVED,
            CrossDeviceEventType.APPROVAL_STATUS_SYNCED,
            -> {
                val parsed = runCatching {
                    MacGatewayJson.decodeFromJsonElement(ApprovalResolvedEventPayload.serializer(), envelope.payload)
                }.getOrNull() ?: return
                if (!parsed.isApprovalEvent) return
                val resolved = if (envelope.type == CrossDeviceEventType.APPROVAL_STATUS_SYNCED) {
                    parsed.copy(statusOnly = true)
                } else {
                    parsed
                }
                if (resolved.id.isNotBlank()) {
                    pairingMutex.withLock {
                        if (client !== sourceClient) return
                        applyApprovalEventLocked(sourceClient, resolved)
                    }
                    (root ?: this)._resolvedApprovalEvents.tryEmit(resolved)
                }
            }

            CrossDeviceEventType.HANDOFF_CREATED -> {
                val originGeneration = pairingMutex.withLock {
                    if (client !== sourceClient) return
                    _connectionGeneration.value
                }
                val item = runCatching {
                    MacGatewayJson.decodeFromJsonElement(ConversationHandoffItem.serializer(), envelope.payload)
                }.getOrNull()
                if (item != null) {
                    pairingMutex.withLock {
                        if (client !== sourceClient) return
                        val connection = _state.value.connection ?: return
                        if (item.sourceDeviceId == connection.deviceId) return
                        val now = nowMs() + handoffClockOffsetMs
                        val dismissed = readHandoffDismissals(dataStore.data.first(), handoffDismissalsKey(connection), now)
                        if (item.isExpiredAt(now) || item.id in dismissed) return
                        _latestHandoffs.update { list ->
                            (list.filterNot { it.id == item.id } + item).sortedByDescending { it.createdAtMs }
                        }
                        rebuildAggregatedWave2Inboxes()
                    }
                } else {
                    refreshLatestHandoffs(expectedGeneration = originGeneration)
                }
            }

            CrossDeviceEventType.HANDOFF_DELETED -> {
                val deleted = runCatching {
                    MacGatewayJson.decodeFromJsonElement(ResourceIdEventPayload.serializer(), envelope.payload)
                }.getOrNull() ?: return
                if (deleted.id.isNotBlank()) {
                    pairingMutex.withLock {
                        if (client !== sourceClient) return
                        _latestHandoffs.update { list -> list.filterNot { it.id == deleted.id } }
                        rebuildAggregatedWave2Inboxes()
                    }
                }
            }

            CrossDeviceEventType.RELAY_CREATED -> {
                val item = runCatching {
                    MacGatewayJson.decodeFromJsonElement(RelayItemMeta.serializer(), envelope.payload)
                }.getOrNull() ?: return
                pairingMutex.withLock {
                    if (client !== sourceClient) return
                    _slotRelayItems.update { list ->
                        (list.filterNot { it.id == item.id } + item).sortedByDescending { it.createdAtMs }.take(50)
                    }
                    rebuildAggregatedWave2Inboxes()
                }
            }

            CrossDeviceEventType.RELAY_DELETED -> {
                val deleted = runCatching {
                    MacGatewayJson.decodeFromJsonElement(ResourceIdEventPayload.serializer(), envelope.payload)
                }.getOrNull() ?: return
                if (deleted.id.isNotBlank()) {
                    pairingMutex.withLock {
                        if (client !== sourceClient) return
                        _slotRelayItems.update { list -> list.filterNot { it.id == deleted.id } }
                        rebuildAggregatedWave2Inboxes()
                    }
                }
            }

            CrossDeviceEventType.DEVICE_CALL_QUEUED -> {
                val call = runCatching {
                    MacGatewayJson.decodeFromJsonElement(DeviceCallPollItem.serializer(), envelope.payload)
                }.getOrNull() ?: return
                pairingMutex.withLock {
                    if (client !== sourceClient) return
                    deviceToolLoop?.dispatchCall(call)
                }
            }

            CrossDeviceEventType.DEVICE_CALL_PROGRESS -> {
                val snapshot = runCatching {
                    MacGatewayJson.decodeFromJsonElement(CrossDeviceTaskSnapshot.serializer(), envelope.payload)
                }.getOrNull() ?: return
                pairingMutex.withLock {
                    if (client !== sourceClient) return
                    applyTaskLocked(snapshot)
                }
                if (snapshot.terminal && snapshot.scope in setOf(null, "collaboration") &&
                    (snapshot.callId == null || snapshot.status != "pending") &&
                    (snapshot.taskId == null || snapshot.taskId == snapshot.id) &&
                    (snapshot.originDeviceId == null || snapshot.originDeviceId == state.value.connection?.deviceId)
                ) scheduleDelivery(sourceClient, snapshot.id)
            }

            CrossDeviceEventType.DEVICE_CALL_COMPLETED -> {
                val receipt = runCatching {
                    MacGatewayJson.decodeFromJsonElement(CrossDeviceCallReceipt.serializer(), envelope.payload)
                }.getOrNull() ?: return
                if (receipt.toolOnly) return
                if (receipt.messageKind == "progress" && (receipt.scope == null || receipt.scope == "collaboration")) {
                    scheduleDelivery(sourceClient, receipt.callId)
                    return
                }
                if (!receipt.isDeviceResult) return
                pairingMutex.withLock {
                    if (client !== sourceClient) return
                    finishCallLocked(receipt)
                    val key = receipt.callId.trim().ifEmpty { "${receipt.tool}:${receipt.createdAtMs}" }
                    _slotCallReceipts.update { list ->
                        (list.filterNot { it.callId.trim().ifEmpty { "${it.tool}:${it.createdAtMs}" } == key } + receipt)
                            .sortedByDescending { it.createdAtMs }
                            .take(50)
                    }
                    rebuildAggregatedWave2Inboxes()
                }
                projectComposerMacReceipt(sourceClient, receipt)
            }

            CrossDeviceEventType.DIALOGUE_EVENT -> {
                val dialogueEvent = runCatching {
                    MacGatewayJson.decodeFromJsonElement(CloudDialogueEvent.serializer(), envelope.payload)
                }.getOrNull() ?: return
                pollExecutionMutex.withLock {
                    cloudCoordinator.applyStreamDialogueEvent(sourceClient, dialogueEvent)
                }
            }

            CrossDeviceEventType.DIALOGUE_PROCESS -> {
                val process = runCatching {
                    MacGatewayJson.decodeFromJsonElement(DialogueProcessEventPayload.serializer(), envelope.payload)
                }.getOrNull() ?: return
                cloudCoordinator.applyStreamProcessEvent(sourceClient, process)
            }

            CrossDeviceEventType.DEVICE_PRESENCE, CrossDeviceEventType.DEVICE_REMOVED -> {
                val generation = pairingMutex.withLock {
                    if (client !== sourceClient) return
                    _connectionGeneration.value
                }
                if (envelope.type == CrossDeviceEventType.DEVICE_REMOVED) {
                    // SSE is a refresh hint. Only a verified full list can revoke another client's direct trust.
                    sourceClient.invalidateMembership()
                } else {
                    val snapshot = runCatching {
                        MacGatewayJson.decodeFromJsonElement(DeviceCapabilitiesSnapshot.serializer(), envelope.payload)
                    }.getOrNull() ?: return
                    if (snapshot.deviceId.isBlank()) return
                    sourceClient.applyPresence(snapshot.deviceId) {
                        val current = deviceToolLoopState.value.pairedDevices
                        // A delayed presence cannot add a missing member. Discover new pairings via the GET.
                        if (current.any { it.deviceId == snapshot.deviceId }) {
                            deviceToolLoop?.updatePairedDevices(sourceClient, current.map {
                                if (it.deviceId == snapshot.deviceId) snapshot else it
                            })
                        }
                    }
                }
                backgroundScope.launch {
                    runCatching { listPairedDeviceCapabilities(generation) }
                }
            }

            CrossDeviceEventType.SYNC_HINT -> {
                val hint = runCatching {
                    MacGatewayJson.decodeFromJsonElement(SyncHintEventPayload.serializer(), envelope.payload)
                }.getOrNull() ?: return
                when (hint.domain.trim().lowercase()) {
                    "soul" -> soulSyncCoordinator?.onRemoteSoulRevision(hint.revision, sourceClient)
                    "proactive" -> refreshStories(sourceClient, poll = true)
                    "memory" -> memorySyncCoordinator?.onRemoteMemoryRev(hint.revision, sourceClient)
                    "todos" -> todoSyncCoordinator?.syncTodos(
                        trigger = PersonalTodoCloudSyncCoordinator.TRIGGER_MANUAL,
                        source = MacGatewayClientTodoSyncTransport(sourceClient),
                    )
                    else -> Unit
                }
            }

            CrossDeviceEventType.ORCHESTRATION_STEP_UPDATED -> {
                val card = runCatching {
                    MacGatewayJson.decodeFromJsonElement(UIMessagePart.CrossDeviceCard.serializer(), envelope.payload)
                }.getOrNull() ?: return
                val conversationId = envelope.conversationId ?: return
                if (client !== sourceClient || card.kind != CrossDeviceUnifiedContract.CARD_KIND_ORCHESTRATION) return
                timelineSink.upsertCrossDeviceCard(conversationId, card)
            }

            CrossDeviceEventType.STREAM_RESET -> {
                refreshStories(sourceClient)
                requestChatSync(sourceClient)
                requestMemorySync(sourceClient)
                val generation = pairingMutex.withLock {
                    if (client !== sourceClient) return
                    _connectionGeneration.value
                }
                // Finish the snapshot before processing newer frames or committing the reset cursor.
                refreshDeviceTasks(sourceClient, reset = true)
                checkNotNull(pollCrossDeviceInbox(generation, fullSnapshot = true))
                if (_state.value.isCloudDialogueActive) {
                    pollExecutionMutex.withLock {
                        try {
                            cloudCoordinator.pollOnce(reportFailure = true, expectedConnectionGeneration = generation)
                        } catch (_: MacGatewayException.NotFound) {
                            // The inbox snapshot still applies when dialogue is unavailable.
                        }
                    }
                }
            }

            else -> Unit
        }
    }

    /**
     * Dispatches a single real-time device event received from `GET /v2/devices/self/events`.
     */
    internal suspend fun handleDeviceEvent(
        sourceClient: MacGatewayClient,
        event: DeviceEvent,
    ) {
        val originGeneration = pairingMutex.withLock {
            if (client !== sourceClient) return
            _connectionGeneration.value
        }
        val localDeviceId = _state.value.connection?.deviceId
        if (!localDeviceId.isNullOrBlank() &&
            event.sourceDeviceId.isNotBlank() &&
            event.sourceDeviceId == localDeviceId &&
            event.type != DeviceEventType.APPROVAL_RESOLVED &&
            event.type != DeviceEventType.PROACTIVE_WHISPER
        ) {
            return
        }
        when (event.type.trim().lowercase()) {
            "chat.sync" -> requestChatSync(sourceClient)
            "memory.sync" -> requestMemorySync(sourceClient)
            DeviceEventType.HANDOFF_CREATED -> {
                val parsed = event.payload?.let { payload ->
                    runCatching {
                        MacGatewayJson.decodeFromJsonElement(ConversationHandoffItem.serializer(), payload)
                    }.getOrNull()
                }
                if (parsed != null) {
                    pairingMutex.withLock {
                        if (client !== sourceClient) return
                        val now = nowMs() + handoffClockOffsetMs
                        val connection = _state.value.connection ?: return
                        val dismissed = readHandoffDismissals(dataStore.data.first(), handoffDismissalsKey(connection), now)
                        if (parsed.isExpiredAt(now) || parsed.id in dismissed) return
                        _latestHandoffs.update { list ->
                            (list.filterNot { it.id == parsed.id } + parsed).sortedByDescending { it.createdAtMs }
                        }
                        rebuildAggregatedWave2Inboxes()
                    }
                } else {
                    refreshLatestHandoffs(expectedGeneration = originGeneration)
                }
            }

            DeviceEventType.HANDOFF_CHECKPOINT -> {
                val parsed = event.payload?.let { payload ->
                    runCatching {
                        MacGatewayJson.decodeFromJsonElement(DeviceSessionCheckpoint.serializer(), payload)
                    }.getOrNull()
                }?.let { cp ->
                    cp.copy(
                        deviceId = cp.deviceId.ifBlank { event.sourceDeviceId },
                        deviceName = cp.deviceName.ifBlank { event.sourceDeviceName },
                        platform = cp.platform.ifBlank { event.sourcePlatform },
                        updatedAtMs = if (cp.updatedAtMs > 0L) cp.updatedAtMs else event.createdAtMs,
                    )
                }
                if (parsed != null && parsed.deviceId.isNotBlank()) {
                    pairingMutex.withLock {
                        if (client !== sourceClient) return
                        val now = nowMs()
                        if (!parsed.isExpiredAt(now)) {
                            val target = root ?: this
                            target._remoteCheckpoints.update { list ->
                                val previous = list.firstOrNull { it.deviceId == parsed.deviceId }
                                if (previous != null && previous.updatedAtMs > parsed.updatedAtMs) return@update list
                                (list.filterNot { it.deviceId == parsed.deviceId } + parsed)
                                    .filterNot { it.isExpiredAt(now) }
                                    .sortedByDescending { it.updatedAtMs }
                            }
                        }
                    }
                } else {
                    refreshDeviceCheckpoints(originGeneration)
                }
            }

            DeviceEventType.RELAY_CREATED -> {
                val parsed = event.payload?.let { payload ->
                    runCatching {
                        MacGatewayJson.decodeFromJsonElement(RelayItemMeta.serializer(), payload)
                    }.getOrNull()
                }
                if (parsed != null) {
                    pairingMutex.withLock {
                        if (client !== sourceClient) return
                        val now = nowMs() + handoffClockOffsetMs
                        if (parsed.isExpiredAt(now)) return
                        _slotRelayItems.update { list ->
                            (list.filterNot { it.id == parsed.id } + parsed)
                                .sortedByDescending { it.createdAtMs }
                                .take(50)
                        }
                        rebuildAggregatedWave2Inboxes()
                    }
                } else {
                    pollCrossDeviceInbox(expectedGeneration = originGeneration)
                }
            }

            DeviceEventType.APPROVAL_PENDING -> {
                val parsed = event.payload?.let { payload ->
                    runCatching {
                        MacGatewayJson.decodeFromJsonElement(PendingApprovalItem.serializer(), payload)
                    }.getOrNull()
                }
                if (parsed != null) {
                    pairingMutex.withLock {
                        if (client !== sourceClient) return
                        _pendingApprovals.update { list ->
                            (list.filterNot { it.id == parsed.id } + parsed).sortedByDescending { it.createdAtMs }
                        }
                        rebuildAggregatedWave2Inboxes()
                    }
                } else {
                    refreshPendingApprovals(originGeneration)
                }
            }

            DeviceEventType.APPROVAL_RESOLVED -> {
                val parsed = event.payload?.let { payload ->
                    runCatching {
                        MacGatewayJson.decodeFromJsonElement(ApprovalResolvedEventPayload.serializer(), payload)
                    }.getOrNull()
                }
                if (parsed?.isApprovalEvent == false) return
                val resolvedId = parsed?.id?.takeIf { it.isNotBlank() } ?: event.entityId.orEmpty()
                if (resolvedId.isNotBlank()) {
                    pairingMutex.withLock {
                        if (client !== sourceClient) return
                        val resolvedEvent = parsed?.copy(id = resolvedId) ?: ApprovalResolvedEventPayload(
                            id = resolvedId,
                            status = CrossDeviceWave2Contract.STATUS_ALREADY_RESOLVED,
                        )
                        applyApprovalEventLocked(sourceClient, resolvedEvent)
                        (root ?: this)._resolvedApprovalEvents.tryEmit(resolvedEvent)
                    }
                }
            }

            DeviceEventType.PROACTIVE_WHISPER -> {
                val whisper = ProactiveWhisperEvent.fromDeviceEvent(event) ?: return
                pairingMutex.withLock {
                    if (client !== sourceClient) return
                    (root ?: this)._latestWhisper.update { previous ->
                        if (previous != null && previous.createdAtMs > whisper.createdAtMs) previous else whisper
                    }
                }
            }

            else -> Unit
        }
    }

    /**
     * Fetches passive session checkpoints from paired devices (`GET /v2/devices/checkpoints`).
     */
    suspend fun refreshDeviceCheckpoints(expectedGeneration: Long? = null): List<DeviceSessionCheckpoint> {
        val cloud = slot(GatewayEndpointRole.CLOUD)
        if (cloud !== this) return cloud.refreshDeviceCheckpoints(expectedGeneration)
        ready.await()
        val (source, beforeFetch) = pairingMutex.withLock {
            if (!_crossDeviceFeatures.value.checkpointsSupported ||
                (expectedGeneration != null && expectedGeneration != _connectionGeneration.value)
            ) return emptyList()
            (client ?: return emptyList()) to _remoteCheckpoints.value
        }
        return try {
            val response = source.getSessionCheckpoints()
            pairingMutex.withLock {
                if (client !== source) return emptyList()
                val selfId = _state.value.connection?.deviceId
                val now = response.serverTimeMs.takeIf { it > 0L } ?: nowMs()
                val merged = response.checkpoints.associateByTo(LinkedHashMap()) { it.deviceId }
                val beforeByDevice = beforeFetch.associateBy { it.deviceId }
                // A fetch that began before a long-poll update must not overwrite it.
                for (event in _remoteCheckpoints.value) {
                    if (event != beforeByDevice[event.deviceId] &&
                        event.updatedAtMs > (merged[event.deviceId]?.updatedAtMs ?: 0L)
                    ) merged[event.deviceId] = event
                }
                merged.values.filter { it.deviceId.isNotBlank() && it.deviceId != selfId && !it.isExpiredAt(now) }
                    .sortedByDescending { it.updatedAtMs }
                    .also { _remoteCheckpoints.value = it }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (auth: MacGatewayException.Unauthorized) {
            forget(source, auth)
            emptyList()
        } catch (error: Exception) {
            disableCheckpointsIfUnsupported(source, error)
            emptyList()
        }
    }

    /** Publishes a passive active-session checkpoint for the current pairing. */
    suspend fun publishSessionCheckpoint(
        checkpoint: DeviceSessionCheckpoint,
        expectedGeneration: Long? = null,
    ): DeviceSessionCheckpoint? {
        val cloud = slot(GatewayEndpointRole.CLOUD)
        if (cloud !== this) return cloud.publishSessionCheckpoint(checkpoint, expectedGeneration)
        ready.await()
        val source = pairingMutex.withLock {
            if (!_crossDeviceFeatures.value.checkpointsSupported ||
                (expectedGeneration != null && expectedGeneration != _connectionGeneration.value)
            ) return null
            client ?: return null
        }
        return try {
            val result = source.putSessionCheckpoint(checkpoint)
            pairingMutex.withLock { result.takeIf { client === source } }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (auth: MacGatewayException.Unauthorized) {
            forget(source, auth)
            null
        } catch (error: Exception) {
            disableCheckpointsIfUnsupported(source, error)
            null
        }
    }

    private suspend fun disableCheckpointsIfUnsupported(source: MacGatewayClient, error: Exception) {
        if (isEndpointNotFound(error)) pairingMutex.withLock {
            if (client === source) _crossDeviceFeatures.update { it.copy(checkpointsSupported = false) }
        }
    }

    /**
     * Collects bounded working memories, open loops, and sync revisions (`memoryRev`, `soulRev`)
     * for outbound handoffs and passive checkpoints without blocking UI.
     */
    suspend fun collectContinuityEnrichment(
        pendingTask: String? = null,
        activeTaskStatus: String? = null,
        activeTaskLabel: String? = null,
        conversationId: String? = null,
    ): ContinuityEnrichment {
        val cloud = slot(GatewayEndpointRole.CLOUD)
        if (cloud !== this) {
            return cloud.collectContinuityEnrichment(pendingTask, activeTaskStatus, activeTaskLabel, conversationId)
        }
        val gatewayId = _state.value.connection?.gatewayId
        val memoryRev = gatewayId?.let { gw ->
            memorySyncStateStore.cursorFor(gw).takeIf { it > 0L }
        }
        val soulRev = agentSoulStore?.let { store ->
            val rev = if (!gatewayId.isNullOrBlank()) store.syncedRevisionFor(gatewayId) else store.syncedRevision
            rev.takeIf { it > 0L }
        }
        val memoryRecords = if (gatewayId != null && memorySyncStateStore.isEnabledFor(gatewayId)) {
            memoryRepository?.getAllActiveRecords().orEmpty()
        } else {
            emptyList()
        }
        val workingMemories = memoryRecords
            .asSequence()
            .filter { !it.localOnly && !app.amber.core.memory.safety.isSensitiveMemoryContent(it.content) }
            .filter { MemoryRepository.isSyncEligibleBucketAndClassification(it.assistantId, it.scope.wireName, it.kind.wireName) }
            .sortedByDescending { it.updatedAt }
            .map { it.content.trim() }
            .filter { it.isNotEmpty() }
            .distinct()
            .take(CrossDeviceContinuityContract.MAX_WORKING_MEMORIES)
            .toList()
        val openLoops = buildList {
            pendingTask?.trim()?.takeIf { it.isNotEmpty() }?.let(::add)
            personalTodoStore?.state?.value?.items
                ?.filter { conversationId != null && it.conversationId == conversationId && !it.archived && !it.isDoneBucket }
                ?.sortedByDescending { it.updatedAtMs }
                ?.map { it.title.trim() }
                ?.filter { it.isNotEmpty() }
                ?.take(CrossDeviceContinuityContract.MAX_OPEN_LOOPS)
                ?.let(::addAll)
        }.distinct().take(CrossDeviceContinuityContract.MAX_OPEN_LOOPS)

        return ContinuityEnrichment(
            workingMemories = workingMemories,
            openLoops = openLoops,
            memoryRev = memoryRev,
            soulRev = soulRev,
            activeTaskStatus = activeTaskStatus,
            activeTaskLabel = activeTaskLabel,
        )
    }

    internal suspend fun requestPeerScreenImage(deviceId: String, generation: Long): ByteArray? {
        val routed = routeDeviceCall(
            deviceId,
            DeviceCallCreateRequest(DeviceToolContract.TOOL_SCREEN_SNAPSHOT, buildJsonObject { put("maxEdgePx", 1280) }),
            generation,
        )
        var response = routed.response
        if (!routed.viaDirect && response.status == CrossDeviceUnifiedContract.CALL_STATUS_PENDING &&
            response.callId.isNotBlank()
        ) {
            withTimeoutOrNull(60_000L) {
                while (response.status == CrossDeviceUnifiedContract.CALL_STATUS_PENDING) {
                    delay(1_500L)
                    response = getDeviceCall(response.callId, generation, routed.response.originToolOnly == true)
                }
            }
        }
        if (response.status != CrossDeviceUnifiedContract.CALL_STATUS_COMPLETED) return null
        routed.directScreenshotFile?.let { return withContext(Dispatchers.IO) { it.readBytes() } }
        val obj = response.result as? JsonObject ?: return null
        val relayId = (obj["relayId"] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
        val encoded = if (relayId != null) getRelayItem(relayId, generation).dataBase64
            else (obj["dataBase64"] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
        return encoded?.let(RelayContract::decodeBase64Capped)
    }

    /**
     * Request a remote device screen snapshot (`POST /v2/devices/screen-peek`, contract §2.2).
     * Automatically marks `screenPeekSupported = false` on HTTP 404/501.
     */
    suspend fun screenPeek(
        request: DeviceScreenPeekRequest,
        expectedGeneration: Long? = null,
    ): DeviceScreenPeekResponse {
        val activeClient = requireClient(expectedGeneration)
        val target = request.deviceId?.trim()?.takeIf { it.isNotEmpty() }
        pairingMutex.withLock {
            if (client === activeClient) activeScreenPeekTargets.update { it + target }
        }
        var screenRelayId: String? = null
        return try {
            val response = activeClient.screenPeek(request)
            screenRelayId = response.relayId?.trim()?.takeIf { it.isNotEmpty() && response.error == null }
            _crossDeviceFeatures.update { it.copy(screenPeekSupported = true) }
            response
        } catch (auth: MacGatewayException.Unauthorized) {
            forget(activeClient, auth)
            throw auth
        } catch (error: Exception) {
            if (isEndpointNotFound(error)) {
                _crossDeviceFeatures.update { it.copy(screenPeekSupported = false) }
            }
            throw error
        } finally {
            withContext(NonCancellable) {
                pairingMutex.withLock {
                    if (client === activeClient) {
                        screenRelayId?.let { id ->
                            screenPeekRelayIds.update { (it.toList() - id + id).takeLast(64).toSet() }
                        }
                        activeScreenPeekTargets.update { it - target }
                        rebuildAggregatedWave2Inboxes()
                    }
                }
            }
        }
    }

    /**
     * Single-call foreground inbox poll (`GET /v2/cross-device/inbox?since=<epochMs>`, contract §2.4).
     * On HTTP 404/501 (older cloud daemon), silently marks `inboxSupported = false` and falls back to
     * existing `/v2/approvals/pending`, `/v2/handoff/latest`, and `/v2/relay/items` endpoints.
     */
    suspend fun pollCrossDeviceInbox(
        expectedGeneration: Long? = null,
        fullSnapshot: Boolean = false,
        fallbackOnly: Boolean = false,
    ): CrossDeviceInboxResponse? {
        ready.await()
        return inboxPollMutex.withLock {
            if (fallbackOnly && !shouldFallbackInboxPoll()) return null
            val (source, connection) = pairingMutex.withLock {
                if (expectedGeneration != null && expectedGeneration != _connectionGeneration.value) return null
                val paired = client ?: return null
                paired to (_state.value.connection ?: return null)
            }
            val tryUnifiedInbox = _crossDeviceFeatures.value.inboxSupported
            if (tryUnifiedInbox) {
                val response = try {
                    source.getCrossDeviceInbox(sinceMs = lastInboxSinceMs.takeIf { !fullSnapshot && it > 0L })
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (auth: MacGatewayException.Unauthorized) {
                    forget(source, auth)
                    return null
                } catch (error: Exception) {
                    if (isEndpointNotFound(error)) {
                        _crossDeviceFeatures.update { it.copy(inboxSupported = false) }
                        null
                    } else {
                        return null
                    }
                }
                if (response != null) {
                    val callReceipts = response.callReceipts.filter { it.isDeviceResult }
                    val dismissalsKey = handoffDismissalsKey(connection)
                    val prefs = dataStore.data.first()
                    val now = nowMs()
                    val serverNow = response.now.takeIf { it > 0L } ?: now
                    val dismissed = readHandoffDismissals(prefs, dismissalsKey, serverNow)
                    pairingMutex.withLock {
                        if (client !== source || (fallbackOnly && eventStreamStatus.value.isConnected)) return null
                        if (response.now > 0L) {
                            approvalClockOffsetMs = serverNow - now
                            handoffClockOffsetMs = serverNow - now
                        }
                        _crossDeviceFeatures.update {
                            it.copy(
                                inboxSupported = true,
                                approvalsSupported = true,
                            )
                        }
                        _approvalsSupported.value = true
                        _handoffSupported.value = true
                        val prevHandoffs = _latestHandoffs.value.takeUnless { fullSnapshot }.orEmpty()
                            .filterNot { it.isExpiredAt(serverNow) || it.id in dismissed || it.sourceDeviceId == connection.deviceId }
                            .associateBy { it.id }
                        val mergedHandoffs = LinkedHashMap<String, ConversationHandoffItem>(prevHandoffs)
                        response.handoffs
                            .distinctBy { it.id }
                            .filterNot { it.isExpiredAt(serverNow) || it.id in dismissed || it.sourceDeviceId == connection.deviceId }
                            .forEach { mergedHandoffs[it.id] = it }

                        val prevRelay = _slotRelayItems.value.takeUnless { fullSnapshot }.orEmpty()
                            .filterNot { it.expiresAtMs > 0L && serverNow >= it.expiresAtMs }
                            .associateBy { it.id }
                        val mergedRelay = LinkedHashMap<String, RelayItemMeta>(prevRelay)
                        response.relayItems
                            .distinctBy { it.id }
                            .filterNot { it.expiresAtMs > 0L && serverNow >= it.expiresAtMs }
                            .forEach { mergedRelay[it.id] = it }

                        fun receiptKey(r: CrossDeviceCallReceipt): String =
                            r.callId.trim().ifEmpty { "${r.tool}:${r.createdAtMs}" }
                        val mergedReceipts = LinkedHashMap<String, CrossDeviceCallReceipt>(
                            _slotCallReceipts.value.associateBy(::receiptKey),
                        )
                        callReceipts
                            .distinctBy(::receiptKey)
                            .forEach { mergedReceipts[receiptKey(it)] = it }

                        // Approvals are a full snapshot, unlike the three cursor-based lists.
                        _pendingApprovals.value = response.approvals.distinctBy { it.id }
                            .filterNot { it.isExpiredAt(serverNow) }
                            .sortedByDescending { it.createdAtMs }
                        _latestHandoffs.value = mergedHandoffs.values
                            .sortedByDescending { it.createdAtMs }
                        _slotRelayItems.value = mergedRelay.values
                            .sortedByDescending { it.createdAtMs }
                            .take(50)
                        callReceipts.forEach { finishCallLocked(it) }
                        _slotCallReceipts.value = mergedReceipts.values
                            .sortedByDescending { it.createdAtMs }
                            .take(50)
                        rebuildAggregatedWave2Inboxes()
                    }
                    // Publish receipts before projection so a concurrent composer send can find
                    // its terminal receipt even if the result arrived before its card existed.
                    callReceipts.forEach { projectComposerMacReceipt(source, it) }
                    pairingMutex.withLock {
                        if (client === source && response.now > 0L) {
                            lastInboxSinceMs = if (fullSnapshot) response.now else maxOf(lastInboxSinceMs, response.now)
                        }
                    }
                    return response.copy(
                        approvals = response.approvals.distinctBy { it.id },
                        handoffs = response.handoffs.distinctBy { it.id },
                        relayItems = response.relayItems.filter(::isVisibleRelayInboxItem).distinctBy { it.id },
                        callReceipts = callReceipts.distinctBy { it.callId.trim().ifEmpty { "${it.tool}:${it.createdAtMs}" } },
                    )
                }
            }
            // Fallback when cloud daemon returns 404 for /v2/cross-device/inbox:
            // quietly reuse existing endpoints without surfacing errors.
            refreshPendingApprovals(expectedGeneration)
            refreshLatestHandoffs(expectedGeneration = expectedGeneration)
            if (_crossDeviceFeatures.value.relaySupported) {
                try {
                    val relayResp = source.listRelayItems(targetSelf = true)
                    pairingMutex.withLock {
                        if (client === source) {
                            _slotRelayItems.value = relayResp.items.sortedByDescending { it.createdAtMs }
                            rebuildAggregatedWave2Inboxes()
                        }
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (auth: MacGatewayException.Unauthorized) {
                    forget(source, auth)
                } catch (error: Exception) {
                    if (isEndpointNotFound(error)) {
                        _crossDeviceFeatures.update { it.copy(relaySupported = false) }
                    }
                }
            }
            CrossDeviceInboxResponse(
                now = nowMs(),
                approvals = _pendingApprovals.value,
                handoffs = _latestHandoffs.value,
                relayItems = _slotRelayItems.value.filter(::isVisibleRelayInboxItem),
                callReceipts = _slotCallReceipts.value,
            )
        }
    }

    /** Unified cross-device inbox is Cloud-owned. Direct Mac dialogue keeps its existing approval inbox. */
    suspend fun pollAllCrossDeviceInboxes(fallbackOnly: Boolean = false): CrossDeviceInboxResponse = coroutineScope {
        val cloud = async { slot(GatewayEndpointRole.CLOUD).pollCrossDeviceInbox(fallbackOnly = fallbackOnly) }
        val mac = async { slot(GatewayEndpointRole.MAC).refreshPendingApprovals() }
        cloud.await()
        mac.await()
        CrossDeviceInboxResponse(
            now = nowMs(),
            approvals = crossDeviceApprovals.value.map { it.item },
            handoffs = crossDeviceHandoffs.value.map { it.item },
            relayItems = incomingRelayItems.value,
            callReceipts = incomingCallReceipts.value,
        )
    }

    private fun reconcileWave2ForegroundWatcher() {
        synchronized(wave2ForegroundLock) {
            val shouldRun = isForeground.value && _state.value.connection != null
            if (!shouldRun) {
                wave2ForegroundLoopJob?.cancel()
                wave2ForegroundLoopJob = null
                return
            }
            if (wave2ForegroundLoopJob?.isActive == true) return
            wave2ForegroundLoopJob = backgroundScope.launch {
                while (isActive && isForeground.value && _state.value.connection != null) {
                    delay(WAVE2_FOREGROUND_POLL_INTERVAL_MS)
                    if (!isForeground.value || _state.value.connection == null) break
                    // Finish an in-flight PUT before a lifecycle transition issues its next PUT.
                    withContext(NonCancellable) { deviceContextReporter?.reportIfNeeded() }
                    // Phase 2 §2.2: pause periodic approval/handoff polling while SSE stream is connected.
                    if (eventStreamCoordinator?.status?.value?.isConnected != true) {
                        refreshPendingApprovals()
                        refreshLatestHandoffs()
                        if (_deviceTasks.value.values.any { !it.settled }) client?.let { refreshDeviceTasks(it) }
                    }
                }
            }
        }
    }

    suspend fun setCloudMessageReaction(
        target: MessageOriginRef,
        emoji: String?,
        requestId: String = Uuid.random().toString(),
        expectedConnectionGeneration: Long? = null,
    ): CloudDialogueReactionOutcome {
        ready.await()
        return cloudCoordinator.setReaction(
            target = target,
            emoji = emoji,
            requestId = requestId,
            expectedConnectionGeneration = expectedConnectionGeneration,
        )
    }

    suspend fun reconcileFoldedReactions(conversationId: String) {
        ready.await()
        cloudCoordinator.reconcileLoadedConversation(conversationId)
    }

    suspend fun stopCloudWorkItem(
        workItemId: String,
        requestId: String = Uuid.random().toString(),
        expectedConnectionGeneration: Long? = null,
    ): CloudDialogueSubmission {
        ready.await()
        val sub = cloudCoordinator.stopWorkItem(
            workItemId = workItemId,
            requestId = requestId,
            expectedConnectionGeneration = expectedConnectionGeneration,
        )
        reconcileCloudPolling()
        requestImmediatePoll("stop_work_item")
        return sub
    }

    suspend fun pollCloudDialogueOnce() {
        ready.await()
        pollExecutionMutex.withLock {
            cloudCoordinator.pollOnce()
        }
    }

    suspend fun recheckCloudOutcomeUnknown(workItemId: String, expectedConnectionGeneration: Long? = null): Boolean {
        ready.await()
        return cloudCoordinator.recheckOutcomeUnknownTask(workItemId, expectedConnectionGeneration)
    }

    suspend fun retryCloudOutcomeUnknown(
        conversationId: String,
        workItemId: String,
        requestId: String = Uuid.random().toString(),
        expectedConnectionGeneration: Long? = null,
    ): CloudDialogueSubmission {
        ready.await()
        val sub = cloudCoordinator.retryOutcomeUnknownTask(
            conversationId = conversationId,
            workItemId = workItemId,
            requestId = requestId,
            expectedConnectionGeneration = expectedConnectionGeneration,
        )
        reconcileCloudPolling()
        requestImmediatePoll("retry_outcome_unknown")
        return sub
    }

    suspend fun abandonCloudOutcomeUnknown(workItemId: String, expectedConnectionGeneration: Long? = null) {
        ready.await()
        cloudCoordinator.abandonOutcomeUnknownTask(workItemId, expectedConnectionGeneration)
    }

    /** Never throws; the outcome is reflected in [state]. A revoked device is forgotten locally. */
    suspend fun refresh(expectedGeneration: Long? = null) {
        ready.await()
        val client = pairingMutex.withLock {
            if (expectedGeneration != null && expectedGeneration != _connectionGeneration.value) return
            client
        } ?: return
        refresh(client)
    }

    private suspend fun refresh(client: MacGatewayClient) {
        try {
            val status = client.status()
            pairingMutex.withLock {
                if (client !== this.client) return
                val connection = _state.value.connection
                if (connection == null || connection.gatewayId != status.gateway.id || connection.deviceId != status.device.id) {
                    throw MacGatewayException.InvalidResponse()
                }
                _state.update { it.copy(status = status, reachable = true, error = null) }
            }
            soulSyncCoordinator?.reconcile(
                trigger = AgentSoulCloudSyncCoordinator.TRIGGER_STATUS,
                hint = status.soulRevision,
                source = client,
            )
            memorySyncCoordinator?.onRemoteMemoryRev(
                serverMemoryRev = status.memoryRev,
                source = client,
            )
            backgroundScope.launch {
                refreshPendingApprovals()
                refreshLatestHandoffs()
            }
        } catch (error: MacGatewayException.Unauthorized) {
            forget(client, error)
        } catch (error: MacGatewayException) {
            pairingMutex.withLock {
                if (client === this.client) _state.update { it.copy(reachable = false, error = error) }
            }
        }
    }

    suspend fun refreshMacTasks(expectedGeneration: Long) {
        require(endpointRole == GatewayEndpointRole.MAC)
        ready.await()
        macTasksMutex.withLock {
            val source = pairingMutex.withLock {
                val state = _state.value
                if (state.generation != expectedGeneration || state.reachable != true) return
                client
            } ?: return
            readMacTasks(source)
        }
    }

    suspend fun createMacSchedule(draft: MacScheduleDraft, expectedGeneration: Long) =
        changeMacSchedule(expectedGeneration) { source, _ -> source.createMacSchedule(draft) }

    suspend fun setMacScheduleEnabled(id: String, enabled: Boolean, expectedGeneration: Long) =
        changeMacSchedule(expectedGeneration) { source, schedules ->
            if (schedules.none { it.id == id }) throw MacGatewayException.Conflict("schedule_changed")
            source.setMacScheduleEnabled(id, enabled)
        }

    suspend fun runMacSchedule(id: String, expectedGeneration: Long) =
        changeMacSchedule(expectedGeneration) { source, schedules ->
            if (schedules.none { it.id == id && !it.running }) throw MacGatewayException.Conflict("schedule_changed")
            source.runMacSchedule(id)
        }

    private suspend fun changeMacSchedule(
        expectedGeneration: Long,
        action: suspend (MacGatewayClient, List<MacGatewaySchedule>) -> Unit,
    ) {
        require(endpointRole == GatewayEndpointRole.MAC)
        ready.await()
        macTasksMutex.withLock {
            val (source, schedules) = pairingMutex.withLock {
                val source = requireClientLocked(expectedGeneration)
                val state = _state.value
                if (state.reachable != true) throw MacGatewayException.Unreachable()
                val schedules = state.macTasks.schedules?.getOrThrow() ?: throw MacGatewayException.Unreachable()
                source to schedules
            }
            try {
                action(source, schedules)
            } catch (failure: MacGatewayException.Unauthorized) {
                forget(source, failure)
                throw failure
            } catch (failure: MacGatewayException) {
                // Read again after a rejected request or a lost response. A mutation is never retried here.
                readMacTasks(source)
                throw failure
            }
            readMacTasks(source)
        }
    }

    private suspend fun readMacTasks(source: MacGatewayClient) = coroutineScope {
        if (source !== client) return@coroutineScope
        val board = async { readMacCapability { source.macBoard() } }
        val schedules = async { readMacCapability { source.macSchedules() } }
        val snapshot = MacTaskSnapshot(board.await(), schedules.await())
        if (snapshot.board?.exceptionOrNull() is MacGatewayException.Unauthorized ||
            snapshot.schedules?.exceptionOrNull() is MacGatewayException.Unauthorized
        ) {
            forget(source, MacGatewayException.Unauthorized())
        } else {
            updateStateFor(source) { it.copy(macTasks = snapshot) }
        }
    }

    private suspend fun <T> readMacCapability(read: suspend () -> T): Result<T> = try {
        Result.success(read())
    } catch (failure: MacGatewayException) {
        Result.failure(failure)
    }

    /** Reconciles `/v2/soul` (e.g. on foreground connect or opening the「形象人设」panel). */
    fun syncSoulWithCloud() {
        backgroundScope.launch {
            ready.await()
            soulSyncCoordinator?.reconcile(AgentSoulCloudSyncCoordinator.TRIGGER_SYNC_ONCE)
        }
    }

    /** Triggers a C-MEM-V1 bidirectional memory sync against the paired cloud gateway. */
    fun syncMemoryWithCloud() {
        backgroundScope.launch {
            ready.await()
            memorySyncCoordinator?.syncMemory(MemoryCloudSyncCoordinator.TRIGGER_MANUAL)
        }
    }

    private fun requestMemorySync(source: MacGatewayClient) {
        if (!_state.value.cloudFullMemorySyncEnabled || client !== source) return
        backgroundScope.launch { memorySyncCoordinator?.syncMemory(source = source) }
    }

    private fun requestChatSync(
        source: MacGatewayClient?,
        id: Uuid? = null,
        node: app.amber.core.model.MessageNode? = null,
    ) {
        val sync = chatSync ?: return
        if (source == null || client !== source || !_state.value.cloudChatSyncEnabled) return
        backgroundScope.launch {
            try {
                val target = activeMemorySyncTarget() ?: return@launch
                if (target.client !== source || !_state.value.cloudChatSyncEnabled) return@launch
                if (id != null && node != null) sync.enqueue(dataStore, target, id, node)
                sync.sync(dataStore, target, nowMs()) { client === source && _state.value.cloudChatSyncEnabled }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                when (error) {
                    is MacGatewayException.Unauthorized, is MacGatewayException.Forbidden ->
                        forget(source, error as MacGatewayException)
                    else -> Log.w(TAG, "Chat sync deferred: ${error::class.java.simpleName}")
                }
            }
        }
    }

    suspend fun setCloudChatSyncEnabled(enabled: Boolean, expectedGeneration: Long? = null): Boolean {
        ready.await()
        val source = pairingMutex.withLock {
            if (expectedGeneration != null && expectedGeneration != _connectionGeneration.value) return false
            val conn = _state.value.connection ?: return false
            if (endpointRole != GatewayEndpointRole.CLOUD) return false
            dataStore.edit { it[chatEnabledKey(conn.gatewayId)] = enabled }
            _state.update { it.copy(cloudChatSyncEnabled = enabled) }
            client
        }
        if (enabled) requestChatSync(source)
        return true
    }

    suspend fun setCloudFullMemorySyncEnabled(enabled: Boolean, expectedGeneration: Long? = null): Boolean {
        ready.await()
        if (endpointRole != GatewayEndpointRole.CLOUD) return false
        val gatewayId = pairingMutex.withLock {
            if (expectedGeneration != null && _connectionGeneration.value != expectedGeneration) {
                return@withLock null
            }
            val conn = _state.value.connection ?: return@withLock null
            memorySyncStateStore.setEnabledFor(conn.gatewayId, enabled)
            _state.update { it.copy(cloudFullMemorySyncEnabled = enabled) }
            conn.gatewayId
        } ?: return false
        if (enabled && _state.value.connection?.gatewayId == gatewayId) {
            backgroundScope.launch {
                memorySyncCoordinator?.syncMemory(MemoryCloudSyncCoordinator.TRIGGER_TOGGLE_ENABLED)
            }
        }
        return true
    }

    /** Restores the local `conflictBackup` slot and immediately reconciles against the cloud gateway. */
    fun restoreSoulConflictBackup(source: String = AgentSoulStore.SOURCE_ANDROID_UI): Boolean {
        val coordinator = soulSyncCoordinator
        return if (coordinator != null) {
            coordinator.restoreConflictBackup(source = source)
        } else {
            agentSoulStore?.restoreConflictBackup(source = source) ?: false
        }
    }

    internal fun onNetworkAvailableForSoulSync() {
        val coordinator = soulSyncCoordinator
        if (coordinator != null && coordinator.hasPendingPush()) {
            backgroundScope.launch {
                ready.await()
                coordinator.reconcile(AgentSoulCloudSyncCoordinator.TRIGGER_NETWORK_RECOVERED)
            }
        }
        onNetworkAvailableForMemorySync()
    }

    internal fun onNetworkAvailableForMemorySync() {
        requestChatSync(client)
        val coordinator = memorySyncCoordinator
        if (coordinator != null) {
            backgroundScope.launch {
                ready.await()
                coordinator.syncMemory(MemoryCloudSyncCoordinator.TRIGGER_NETWORK_RECOVERED)
            }
        }
        val todos = todoSyncCoordinator
        if (todos != null) {
            backgroundScope.launch {
                ready.await()
                todos.syncTodos(PersonalTodoCloudSyncCoordinator.TRIGGER_NETWORK_RECOVERED)
            }
        }
    }

    private fun registerSoulNetworkRecoveryObserver() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) return
        runCatching {
            val connectivity = context.getSystemService(ConnectivityManager::class.java) ?: return
            connectivity.registerDefaultNetworkCallback(
                object : ConnectivityManager.NetworkCallback() {
                    override fun onAvailable(network: Network) {
                        onNetworkAvailableForSoulSync()
                        deviceContextReporter?.let { reporter ->
                            backgroundScope.launch {
                                ready.await()
                                reporter.networkRecovered()
                            }
                        }
                    }
                },
            )
        }.onFailure {
            Log.w(TAG, "failed to register ConnectivityManager callback for soul sync")
        }
    }

    suspend fun setMonitored(taskKey: String, monitored: Boolean, expectedGeneration: Long? = null) {
        val client = requireClient(expectedGeneration)
        suspend fun apply(value: Boolean) = updateStateFor(client) { state ->
            state.copy(status = state.status?.copy(sessions = state.status.sessions.map {
                if (it.key == taskKey) it.copy(monitored = value) else it
            }))
        }
        apply(monitored)
        try {
            client.setMonitored(taskKey, monitored)
        } catch (error: MacGatewayException) {
            apply(!monitored)
            throw error
        }
    }

    suspend fun decide(
        sessionKey: String,
        toolCallId: String,
        allow: Boolean,
        highRisk: Boolean = false,
        requiresLocalApproval: Boolean = false,
        riskLevel: String? = null,
        verifyForeground: (suspend () -> Boolean)? = null,
        expectedGeneration: Long? = null,
        fromMacBoard: Boolean = false,
    ) {
        ready.await()
        val (client, snapshot) = pairingMutex.withLock {
            val source = requireClientLocked(expectedGeneration)
            source to _state.value
        }
        val boardApproval = snapshot.macTasks.board?.getOrNull()
            ?.firstNotNullOfOrNull { item ->
                item.approval?.takeIf { it.sessionKey == sessionKey && it.toolCallId == toolCallId }
            }?.asPendingApproval()
        if (fromMacBoard && (endpointRole != GatewayEndpointRole.MAC || boardApproval == null || snapshot.reachable != true)) {
            throw MacGatewayException.Conflict("gateway_approval_changed")
        }
        val sessionApproval = snapshot.status?.sessions
            ?.firstOrNull { it.key == sessionKey && it.pendingApproval?.toolCallId == toolCallId }
            ?.pendingApproval
        val effectiveHighRisk = highRisk || sessionApproval?.highRisk == true || boardApproval?.highRisk == true
        val effectiveRiskLevel = riskLevel ?: boardApproval?.riskLevel ?: sessionApproval?.riskLevel
        val effectiveLocalOnly = requiresLocalApproval ||
            sessionApproval?.effectiveRequiresLocalApproval == true ||
            boardApproval?.effectiveRequiresLocalApproval == true ||
            effectiveHighRisk ||
            effectiveRiskLevel.equals("L3", ignoreCase = true)
        if (effectiveLocalOnly && allow) {
            throw MacGatewayException.Forbidden(
                code = "high-risk actions must be approved on Mac",
                requiresLocalApproval = true,
                riskLevel = effectiveRiskLevel ?: if (effectiveHighRisk) "L3" else null,
                targetDevice = sessionApproval?.targetDevice,
                targetSummary = sessionApproval?.targetSummary,
                diffPreview = sessionApproval?.diffPreview,
            )
        }
        try {
            client.decide(
                sessionKey = sessionKey,
                toolCallId = toolCallId,
                allow = allow,
                verifyForeground = verifyForeground?.let { verify ->
                    suspend { verify() && client === this.client }
                },
                highRisk = effectiveHighRisk,
                requiresLocalApproval = effectiveLocalOnly,
                riskLevel = effectiveRiskLevel,
                targetDevice = sessionApproval?.targetDevice,
                targetSummary = sessionApproval?.targetSummary,
                diffPreview = sessionApproval?.diffPreview,
            )
        } catch (forbidden: MacGatewayException.Forbidden) {
            // A foreground challenge leaves the remote approval available.
            if (forbidden.code in setOf("foreground_required", "biometric_required", "native_app_required", "approval_actor_mismatch") ||
                !forbidden.requiresLocalApproval && !forbidden.riskLevel.equals("L3", ignoreCase = true)) throw forbidden
            updateStateFor(client) { current ->
                current.copy(
                    status = current.status?.copy(
                        sessions = current.status.sessions.map { session ->
                            val pending = session.pendingApproval
                            if (session.key == sessionKey && pending?.toolCallId == toolCallId) {
                                session.copy(
                                    pendingApproval = pending.copy(
                                        requiresLocalApproval = true,
                                        riskLevel = forbidden.riskLevel ?: pending.riskLevel,
                                        targetDevice = forbidden.targetDevice ?: pending.targetDevice,
                                        targetSummary = forbidden.targetSummary ?: pending.targetSummary,
                                        diffPreview = forbidden.diffPreview ?: pending.diffPreview,
                                    ),
                                )
                            } else {
                                session
                            }
                        },
                    ),
                )
            }
            throw forbidden
        }
        updateStateFor(client) { current ->
            current.copy(
                status = current.status?.copy(
                    sessions = current.status.sessions.map { session ->
                        if (session.key == sessionKey && session.pendingApproval?.toolCallId == toolCallId) {
                            session.copy(pendingApproval = null)
                        } else {
                            session
                        }
                    },
                ),
            )
        }
        refresh(client)
        if (endpointRole == GatewayEndpointRole.MAC && snapshot.macTasks.board != null) {
            refreshMacTasks(snapshot.generation)
        }
    }

    suspend fun uploadPushToken(expectedGeneration: Long? = null): Boolean {
        return uploadPushToken(requireClient(expectedGeneration))
    }

    private suspend fun uploadPushToken(client: MacGatewayClient): Boolean {
        val pushToken = fetchFcmTokenOrNull() ?: return false
        if (this.client !== client) throw MacGatewayException.Conflict("gateway_pairing_changed")
        client.registerPushToken(
            pushToken = pushToken,
            provider = "fcm",
            appId = runCatching { context.packageName }.getOrNull(),
        )
        updateStateFor(client) { state ->
            state.copy(status = state.status?.copy(device = state.status.device.copy(pushRegistered = true)))
        }
        return true
    }

    /** `DELETE /v1/push-token` — explicitly unregister push token (Phase 2 §2.3); ignores 404. */
    suspend fun unregisterPushToken(expectedGeneration: Long? = null) {
        val activeClient = requireClient(expectedGeneration)
        try {
            activeClient.unregisterPushToken()
        } catch (_: MacGatewayException.NotFound) {
            // Older gateway without DELETE /v1/push-token.
        } catch (auth: MacGatewayException.Unauthorized) {
            forget(activeClient, auth)
            throw auth
        }
        updateStateFor(activeClient) { state ->
            state.copy(status = state.status?.copy(device = state.status.device.copy(pushRegistered = false)))
        }
    }

    fun isFirebaseMessagingConfigured(): Boolean = runCatching {
        val app = FirebaseApp.getApps(context).firstOrNull() ?: return@runCatching false
        val apiKey = app.options.apiKey.orEmpty().trim()
        apiKey.isNotEmpty() && apiKey != "local-firebase-disabled"
    }.getOrDefault(false)

    suspend fun testPush(expectedGeneration: Long? = null) {
        requireClient(expectedGeneration).testPush()
    }

    /** Returns whether the server acknowledged unpairing. The local pairing is removed either way. */
    suspend fun unpair(expectedGeneration: Long? = null): Boolean {
        ready.await()
        val client = pairingMutex.withLock {
            if (expectedGeneration != null && expectedGeneration != _connectionGeneration.value) {
                throw MacGatewayException.Conflict("gateway_pairing_changed")
            }
            client.also {
                deviceToolLoop?.detach()
                eventStreamCoordinator?.detach()
                deviceEventsCoordinator?.detach()
            }
        }
        val acknowledged = try {
            client?.unpair()
            true
        } catch (cancelled: CancellationException) {
            withContext(NonCancellable) {
                pairingMutex.withLock {
                    if (client != null && this@MacGatewayRepository.client === client) {
                        deviceToolLoop?.attach(MacGatewayClientDeviceToolTransport(client))
                        eventStreamCoordinator?.attach(MacGatewayClientEventStreamTransport(client), isForeground.value)
                        deviceEventsCoordinator?.attach(MacGatewayClientDeviceEventsTransport(client), isForeground.value)
                    }
                }
            }
            throw cancelled
        } catch (_: MacGatewayException) {
            false
        }
        forget(client)
        return acknowledged
    }

    fun onNewPushToken() {
        GatewayEndpointRole.entries.forEach { role ->
            val slot = slot(role)
            backgroundScope.launch {
                val client = slot.activeClient() ?: return@launch
                runCatching { slot.uploadPushToken(client) }
                    .onFailure { Log.w(TAG, "push token refresh upload failed") }
            }
        }
    }

    private suspend fun resolveAndMigrateToken(
        credential: String,
        legacyToken: String?,
    ): String? {
        val vaultToken = runCatching { tokenVault.read(credential) }
            .getOrNull()
            ?.takeIf { it.isNotBlank() }
        if (vaultToken != null) {
            if (legacyToken != null) {
                runCatching {
                    dataStore.edit { it.remove(legacyTokenKey) }
                }.onFailure {
                    Log.w(TAG, "failed to clean up legacy gateway token key after vault hit")
                }
            }
            return vaultToken
        }
        if (legacyToken == null) return null
        val migrated = runCatching {
            tokenVault.write(credential, legacyToken)
        }.isSuccess
        if (migrated) {
            runCatching {
                dataStore.edit { it.remove(legacyTokenKey) }
            }.onFailure {
                Log.w(TAG, "failed to remove legacy gateway token key after migration")
            }
        } else {
            Log.w(TAG, "gateway token migration to SecretStore failed; keeping legacy fallback")
        }
        return legacyToken
    }

    private fun computePeriodicDelayMs(): Long? {
        val state = _state.value
        if (state.connection == null || state.cloudDialogueSupported == false) return null
        // Phase 2 §2.2: pause periodic /v2/dialogue/events polling while SSE stream is live.
        if (eventStreamCoordinator?.status?.value?.isConnected == true) return null
        val ui = _cloudDialogueState.value
        val hasActive = ui.hasActiveTasks()
        val hasPending = ui.hasPendingSubmissions()
        if (!state.isCloudDialogueActive && !hasActive && !hasPending) return null
        return cloudPollDelayMs(
            foreground = isForeground.value,
            hasActiveTask = hasActive,
            hasPendingSubmission = hasPending,
        )
    }

    private fun reconcileCloudPolling() {
        pollWakeup.trySend(Unit)
        if (computePeriodicDelayMs() != null || immediatePollRequested.get()) {
            ensurePollLoopRunning()
        }
    }

    private fun ensurePollLoopRunning() {
        synchronized(pollLock) {
            if (cloudPollJob?.isActive == true) return
            lateinit var launched: Job
            launched = backgroundScope.launch {
                try {
                    ready.await()
                    runPollLoop()
                } finally {
                    var shouldRestart = false
                    synchronized(pollLock) {
                        if (cloudPollJob === launched) {
                            cloudPollJob = null
                        }
                        if (immediatePollRequested.get() || computePeriodicDelayMs() != null) {
                            shouldRestart = true
                        }
                    }
                    if (shouldRestart) {
                        ensurePollLoopRunning()
                    }
                }
            }
            cloudPollJob = launched
        }
    }

    private suspend fun runPollLoop() {
        var lastPollAtMs: Long? = null
        while (backgroundScope.isActive) {
            val requestedImmediate = immediatePollRequested.getAndSet(false)
            val forceWhenDisabled = immediatePollForceWhenDisabled.getAndSet(false)
            val state = _state.value
            if (state.connection == null) break

            val ui = _cloudDialogueState.value
            val hasActive = ui.hasActiveTasks()
            val hasPending = ui.hasPendingSubmissions()
            val periodicEnabled = state.cloudDialogueSupported != false &&
                eventStreamCoordinator?.status?.value?.isConnected != true &&
                (state.isCloudDialogueActive || hasActive || hasPending)
            val delayMs = if (periodicEnabled) {
                cloudPollDelayMs(
                    foreground = isForeground.value,
                    hasActiveTask = hasActive,
                    hasPendingSubmission = hasPending,
                )
            } else {
                null
            }

            val allowImmediate = requestedImmediate && (periodicEnabled || forceWhenDisabled)
            if (!allowImmediate && delayMs == null) {
                break
            }

            val elapsedMs = lastPollAtMs?.let { (nowMs() - it).coerceAtLeast(0L) }
            val shouldPollNow = allowImmediate ||
                elapsedMs == null ||
                (delayMs != null && elapsedMs >= delayMs)

            if (shouldPollNow) {
                val pollGen = _connectionGeneration.value
                pollExecutionMutex.withLock {
                    if (_connectionGeneration.value != pollGen || _state.value.connection == null ||
                        (!forceWhenDisabled && eventStreamCoordinator?.status?.value?.isConnected == true)
                    ) {
                        return@withLock
                    }
                    cloudCoordinator.pollOnce()
                }
                lastPollAtMs = nowMs()
                continue
            }

            val remainingMs = (delayMs!! - elapsedMs!!).coerceAtLeast(1L)
            withTimeoutOrNull(remainingMs) {
                pollWakeup.receive()
            }
        }
    }

    private suspend fun activeClient(): MacGatewayClient? {
        ready.await()
        return client
    }

    private suspend fun activeSoulSyncTarget(): SoulSyncTarget? {
        ready.await()
        return pairingMutex.withLock {
            val activeClient = client ?: return@withLock null
            val gatewayId = _state.value.connection?.gatewayId ?: return@withLock null
            SoulSyncTarget(gatewayId, activeClient)
        }
    }

    private suspend fun activeMemorySyncTarget(): MemorySyncTarget? {
        ready.await()
        return pairingMutex.withLock {
            val activeClient = client ?: return@withLock null
            val connection = _state.value.connection ?: return@withLock null
            MemorySyncTarget(connection.gatewayId, connection.deviceId, activeClient, resolveLocalDeviceName())
        }
    }

    private suspend fun activeTodoSyncTarget(): TodoSyncTarget? {
        ready.await()
        return pairingMutex.withLock {
            val activeClient = client ?: return@withLock null
            val connection = _state.value.connection ?: return@withLock null
            TodoSyncTarget(
                gatewayId = connection.gatewayId,
                deviceId = connection.deviceId,
                transport = MacGatewayClientTodoSyncTransport(activeClient),
            )
        }
    }

    private suspend fun updateStateFor(source: MacGatewayClient, change: (State) -> State) {
        pairingMutex.withLock {
            if (client === source) _state.update(change)
        }
    }

    internal suspend fun clientForPairing(
        gatewayId: String,
        deviceId: String,
        generation: Long,
        expectedConnection: MacGatewayConnection? = null,
    ): MacGatewayClient? {
        ready.await()
        return pairingMutex.withLock {
            val connection = _state.value.connection
            if (connection == null || generation != _connectionGeneration.value ||
                connection.gatewayId != gatewayId || connection.deviceId != deviceId ||
                (expectedConnection != null && connection != expectedConnection)
            ) return@withLock null
            client
        }
    }

    private suspend fun requireClient(expectedGeneration: Long?): MacGatewayClient {
        ready.await()
        return pairingMutex.withLock { requireClientLocked(expectedGeneration) }
    }

    private fun requireClientLocked(expectedGeneration: Long?): MacGatewayClient {
        if (expectedGeneration != null && expectedGeneration != _connectionGeneration.value) {
            throw MacGatewayException.Conflict("gateway_pairing_changed")
        }
        return client ?: throw MacGatewayException.Unreachable()
    }

    private fun storedCredential(prefs: Preferences): String? =
        prefs[credentialKey] ?: decodeConnection(prefs[connectionKey])?.gatewayId

    private fun clearPairing(prefs: MutablePreferences) {
        prefs.remove(connectionKey)
        prefs.remove(legacyTokenKey)
        prefs.remove(credentialKey)
        prefs.remove(dialogueEnabledKey)
        prefs.remove(dialogueStateKey)
        prefs.remove(composerCallsKey)
    }

    private suspend fun forget(expectedClient: MacGatewayClient?, reason: MacGatewayException? = null): Unit =
        withContext(NonCancellable) {
            pairingMutex.withLock {
                if (client !== expectedClient) return@withLock
                if (endpointRole == GatewayEndpointRole.CLOUD) {
                    peerDirectPlatformMonitor?.stop()
                    stopPeerDirectService()
                    peerDirectRouter?.unbindDomainAndClearTrust()
                }
                deviceToolLoop?.detach()
                eventStreamCoordinator?.detach()
                deviceEventsCoordinator?.detach()
                val credential = storedCredential(dataStore.data.first())
                dataStore.edit { clearPairing(it) }
                state.value.connection?.let {
                    CrossDeviceRoundtripReplyStore.retirePending(context, endpointRole, it.deviceId)
                }
                cloudCoordinator.restore(enabled = false, connection = null, persisted = null) {
                    val next = _connectionGeneration.value + 1L
                    _connectionGeneration.value = next
                    client = null
                    storylines.clear()
                    immediatePollRequested.set(false)
                    immediatePollForceWhenDisabled.set(false)
                    agentSoulStore?.bindActiveGateway(null)
                    soulSyncCoordinator?.resetConnectionSession()
                    memorySyncCoordinator?.resetConnectionSession()
                    todoSyncCoordinator?.resetConnectionSession()
                    deviceContextReporter?.resetConnectionSession()
                    _pendingApprovals.value = emptyList()
                    _approvalsSupported.value = true
                    deviceApprovalReportingSupported = true
                    approvalClockOffsetMs = 0L
                    _latestHandoffs.value = emptyList()
                    _handoffSupported.value = true
                    handoffClockOffsetMs = 0L
                    lastInboxSinceMs = 0L
                    directInbox.value = emptyList()
                    _slotRelayItems.value = emptyList()
                    _slotCallReceipts.value = emptyList()
                    _deviceTasks.value = emptyMap()
                    synchronized(deviceCallTargetsLock) { deviceCallTargets.clear() }
                    synchronized(deferredComposerMacRepliesLock) {
                        deferredComposerMacReplies.clear()
                        deferredComposerMacFlushJobs.values.forEach { it.cancel() }
                        deferredComposerMacFlushJobs.clear()
                    }
                    screenPeekRelayIds.value = emptySet()
                    activeScreenPeekTargets.value = emptyList()
                    _crossDeviceFeatures.value = CrossDeviceFeatureAvailability()
                    _crossDeviceSyncSummary.value = CrossDeviceSyncSummary()
                    if (endpointRole == GatewayEndpointRole.CLOUD) {
                        _remoteCheckpoints.value = emptyList()
                        _latestWhisper.value = null
                    }
                    rebuildAggregatedWave2Inboxes()
                    _state.value = State(loaded = true, generation = next, error = reason)
                    _cloudConfigurationState.value = CloudConfigurationUiState()
                    if (_selectedDialogueRole.value == endpointRole) _selectedDialogueRole.value = null
                }
                credential?.let { runCatching { tokenVault.delete(it) } }
            }
            pollWakeup.trySend(Unit)
            reconcileWave2ForegroundWatcher()
            Unit
        }

    private suspend fun fetchFcmTokenOrNull(): String? {
        if (!isFirebaseMessagingConfigured()) return null
        return runCatching {
            suspendCancellableCoroutine<String?> { continuation ->
                val messaging = runCatching { FirebaseMessaging.getInstance() }.getOrNull()
                if (messaging == null) {
                    if (continuation.isActive) continuation.resume(null)
                    return@suspendCancellableCoroutine
                }
                messaging.token.addOnCompleteListener { task ->
                    if (!continuation.isActive) return@addOnCompleteListener
                    val token = if (task.isSuccessful) task.result?.takeIf { it.isNotBlank() } else null
                    continuation.resume(token)
                }
            }
        }.getOrNull()
    }

    private fun CloudDialogueUiState.hasActiveTasks(): Boolean =
        tasks.any { it.active }

    internal suspend fun awaitReady() {
        root?.ready?.await()
        ready.await()
    }

    suspend fun refreshCloudConfiguration(
        force: Boolean = false,
        transport: CloudEndpointRequest = MacGatewayClient::requestCloudDetail,
    ): Result<CloudDetailConfiguration> {
        if (endpointRole != GatewayEndpointRole.CLOUD) {
            return Result.failure(MacGatewayException.Forbidden("cloud_detail_requires_cloud_pairing"))
        }
        val currentState = _state.value
        val connection = currentState.connection
            ?: return Result.failure(MacGatewayException.Unreachable())
        val existing = _cloudConfigurationState.value
        if (!force && existing.gatewayId == connection.gatewayId && existing.configuration != null && !existing.loading) {
            return Result.success(existing.configuration)
        }
        _cloudConfigurationState.value = CloudConfigurationUiState(
            gatewayId = connection.gatewayId,
            loading = true,
            saving = existing.saving,
            configuration = existing.configuration.takeIf { existing.gatewayId == connection.gatewayId },
            error = null,
        )
        val api = CloudEndpointDetailApi(this, connection, currentState.generation, transport)
        return runCatching { api.configuration() }
            .onSuccess { config ->
                if (_state.value.connection?.gatewayId == connection.gatewayId &&
                    _state.value.generation == currentState.generation
                ) {
                    _cloudConfigurationState.value = CloudConfigurationUiState(
                        gatewayId = connection.gatewayId,
                        loading = false,
                        saving = false,
                        configuration = config,
                        error = null,
                    )
                }
            }
            .onFailure { error ->
                if (error is CancellationException) throw error
                if (_state.value.connection?.gatewayId == connection.gatewayId &&
                    _state.value.generation == currentState.generation
                ) {
                    _cloudConfigurationState.value = _cloudConfigurationState.value.copy(
                        gatewayId = connection.gatewayId,
                        loading = false,
                        error = error.message ?: "读取云端模型配置失败",
                    )
                }
            }
    }

    suspend fun updateCloudModelConfiguration(
        provider: String,
        modelId: String,
        baseUrl: String,
        apiKey: String? = null,
        transport: CloudEndpointRequest = MacGatewayClient::requestCloudDetail,
    ): Result<CloudDetailConfiguration> {
        if (endpointRole != GatewayEndpointRole.CLOUD) {
            return Result.failure(MacGatewayException.Forbidden("cloud_detail_requires_cloud_pairing"))
        }
        val currentState = _state.value
        val connection = currentState.connection
            ?: return Result.failure(MacGatewayException.Unreachable())
        val normalizedProvider = provider.trim().lowercase()
        val normalizedModelId = modelId.trim()
        val normalizedBaseUrl = baseUrl.trim()
        val normalizedApiKey = apiKey?.trim()?.takeIf { it.isNotEmpty() }
        if (normalizedProvider.isEmpty() || normalizedModelId.isEmpty()) {
            return Result.failure(IllegalArgumentException("Provider 和 Model ID 不能为空"))
        }

        _cloudConfigurationState.value = _cloudConfigurationState.value.copy(
            gatewayId = connection.gatewayId,
            saving = true,
            error = null,
        )
        val api = CloudEndpointDetailApi(this, connection, currentState.generation, transport)
        return runCatching {
            val latestConfig = _cloudConfigurationState.value
                .takeIf { it.gatewayId == connection.gatewayId }
                ?.configuration
                ?: api.configuration()
            val importKey = api.configurationImportKey()
            val kidPrefKey = stringPreferencesKey("cloud_import_key_kid_${connection.gatewayId}")
            val pinnedKid = dataStore.data.first()[kidPrefKey]
            val publicKey = CloudConfigurationCrypto.validateAndExtractPublicKey(
                importKey = importKey,
                expectedGatewayId = connection.gatewayId,
                expectedDeviceId = connection.deviceId,
                pinnedKid = pinnedKid,
            )
            if (pinnedKid.isNullOrBlank()) {
                dataStore.edit { it[kidPrefKey] = importKey.kid }
            }
            val (issuedAt, expiresAt) = CloudConfigurationCrypto.computeEnvelopeWindow(
                serverTimeIso = importKey.serverTime,
                maxEnvelopeLifetimeSeconds = importKey.maxEnvelopeLifetimeSeconds,
            )
            val payload = CloudConfigEnvelopePayload(
                gatewayId = connection.gatewayId,
                deviceId = connection.deviceId,
                requestId = java.util.UUID.randomUUID().toString(),
                expectedRevision = latestConfig.revision,
                issuedAt = issuedAt,
                expiresAt = expiresAt,
                configuration = CloudConfigEnvelopePayload.ConfigurationPatch(
                    model = CloudConfigEnvelopePayload.ModelPatch(
                        provider = normalizedProvider,
                        modelId = normalizedModelId,
                        baseUrl = normalizedBaseUrl,
                    ),
                ),
                credentials = normalizedApiKey?.let { key ->
                    CloudConfigEnvelopePayload.CredentialsPatch(
                        modelApiKey = CloudConfigEnvelopePayload.CredentialMutation(
                            action = "replace",
                            value = key,
                        ),
                    )
                },
            )
            val compactJwe = CloudConfigurationCrypto.sealCompactJwe(
                kid = importKey.kid,
                publicKey = publicKey,
                payload = payload,
            )
            val postedConfig = api.updateConfiguration(compactJwe)
            runCatching { api.configuration() }.getOrDefault(postedConfig)
        }.onSuccess { updated ->
            if (_state.value.connection?.gatewayId == connection.gatewayId &&
                _state.value.generation == currentState.generation
            ) {
                _cloudConfigurationState.value = CloudConfigurationUiState(
                    gatewayId = connection.gatewayId,
                    loading = false,
                    saving = false,
                    configuration = updated,
                    error = null,
                )
            }
        }.onFailure { error ->
            if (error is CancellationException) throw error
            if (_state.value.connection?.gatewayId == connection.gatewayId &&
                _state.value.generation == currentState.generation
            ) {
                _cloudConfigurationState.value = _cloudConfigurationState.value.copy(
                    gatewayId = connection.gatewayId,
                    loading = false,
                    saving = false,
                    error = error.message ?: "更新云端模型配置失败",
                )
            }
        }
    }

    /**
     * App-wide foreground fallback poller for incoming handoffs when `/v2/devices/self/events`
     * is unsupported (HTTP 404 on older cloud daemons) or not live. Runs regardless of which
     * screen is currently open (chat page, settings, tasks, etc.) and immediately stops on
     * background or once `/v2/devices/self/events` becomes live.
     */
    private suspend fun pollForegroundHandoffsWhenEventStreamUnavailable() {
        combine(isForeground, _state, _crossDeviceFeatures, deviceEventsStatus) { foreground, state, features, events ->
            foreground && state.connection != null && features.handoffsSupported && !events.isLive
        }.distinctUntilChanged().collectLatest { shouldPoll ->
            if (!shouldPoll) return@collectLatest
            while (true) {
                delay(FOREGROUND_HANDOFF_FALLBACK_POLL_INTERVAL_MS)
                refreshLatestHandoffs()
            }
        }
    }

    private companion object {
        const val TAG = "MacGateway"
        const val REASON_FOREGROUND = "foreground"
        const val WAVE2_FOREGROUND_POLL_INTERVAL_MS = 60_000L
        const val FOREGROUND_HANDOFF_FALLBACK_POLL_INTERVAL_MS = 5_000L

        fun resolveBackgroundDispatcher(appScope: CoroutineScope): CoroutineDispatcher {
            val interceptor = appScope.coroutineContext[ContinuationInterceptor]
            return if (interceptor is CoroutineDispatcher &&
                interceptor !is MainCoroutineDispatcher &&
                interceptor !== Dispatchers.Unconfined
            ) {
                // Keep injected TestDispatcher (virtual clock) or explicit background dispatchers in tests.
                interceptor
            } else {
                Dispatchers.IO
            }
        }

        fun decodeConnection(raw: String?): MacGatewayConnection? =
            raw?.let { runCatching { MacGatewayJson.decodeFromString<MacGatewayConnection>(it) }.getOrNull() }

        fun encodeConnection(connection: MacGatewayConnection): String =
            MacGatewayJson.encodeToString(MacGatewayConnection.serializer(), connection)
    }
}
