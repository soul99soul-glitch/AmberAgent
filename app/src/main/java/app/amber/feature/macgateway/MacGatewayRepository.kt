package app.amber.feature.macgateway

import android.content.Context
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
import app.amber.agent.data.db.entity.ProactiveCardEntity
import app.amber.ai.ui.MessageOriginRef
import app.amber.ai.ui.MessageReplyTo
import app.amber.core.memory.store.MemoryRepository
import app.amber.core.settings.secret.SecretStore
import app.amber.core.settings.secret.createAndroidSecretStore
import app.amber.feature.prompts.AgentSoulState
import app.amber.feature.prompts.AgentSoulStore
import com.google.firebase.messaging.FirebaseMessaging
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.uuid.Uuid
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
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

private val Context.macGatewayDataStore by preferencesDataStore(name = "mac_gateway")

data class SoulSyncTarget(
    val gatewayId: String,
    val client: MacGatewayClient,
)

/**
 * Coordinates `C-SOUL-V1.1` (`/v2/soul`) bidirectional synchronization between local [AgentSoulStore]
 * and the paired [MacGatewayClient].
 *
 * All sync paths flow serially through [reconcile] under a single [Mutex]:
 * - Pending local edits push first with `baseRevision = syncedRevision`.
 * - `409 soul_revision_conflict` saves local draft into `conflictBackup` and adopts server `current`.
 * - Network/5xx failures preserve `pendingPush` for foreground/network-recovery retry; `400` clears
 *   `pendingPush` and logs to prevent infinite retry loops; `401/403` delegates to existing revocation.
 * - Steady state (`!pendingPush && hint == syncedRevision`) issues zero HTTP requests.
 * - Remote pulls use [AgentSoulStore.applyRemoteSoul] (no truncation, no pending flag, no loop `PUT`).
 */
class AgentSoulCloudSyncCoordinator(
    private val store: AgentSoulStore,
    private val scope: CoroutineScope,
    private val targetProvider: suspend () -> SoulSyncTarget?,
    private val onAuthFailure: suspend (MacGatewayClient, MacGatewayException) -> Unit = { _, _ -> },
    private val debounceMs: Long = DEFAULT_LOCAL_DEBOUNCE_MS,
) {
    constructor(
        store: AgentSoulStore,
        scope: CoroutineScope,
        clientProvider: suspend () -> MacGatewayClient?,
        gatewayIdProvider: suspend () -> String? = { DEFAULT_TEST_GATEWAY_ID },
        onAuthFailure: suspend (MacGatewayClient, MacGatewayException) -> Unit = { _, _ -> },
        debounceMs: Long = DEFAULT_LOCAL_DEBOUNCE_MS,
    ) : this(
        store = store,
        scope = scope,
        targetProvider = {
            clientProvider()?.let { client ->
                val gatewayId = gatewayIdProvider()?.takeIf { it.isNotBlank() } ?: DEFAULT_TEST_GATEWAY_ID
                SoulSyncTarget(gatewayId = gatewayId, client = client)
            }
        },
        onAuthFailure = onAuthFailure,
        debounceMs = debounceMs,
    )

    private val syncMutex = Mutex()
    private val debounceLock = Any()
    private var debouncedReconcileJob: Job? = null

    @Volatile
    private var reconciledInSession = false

    init {
        store.setLocalMutationListener {
            scheduleDebouncedReconcile(TRIGGER_LOCAL_MUTATION)
        }
    }

    fun resetConnectionSession() {
        reconciledInSession = false
        synchronized(debounceLock) {
            debouncedReconcileJob?.cancel()
            debouncedReconcileJob = null
        }
    }

    fun hasPendingPush(): Boolean = store.hasPendingPush()

    fun scheduleDebouncedReconcile(trigger: String = TRIGGER_LOCAL_MUTATION) {
        synchronized(debounceLock) {
            debouncedReconcileJob?.cancel()
            debouncedReconcileJob = scope.launch {
                if (debounceMs > 0L) {
                    delay(debounceMs)
                }
                reconcile(trigger = trigger)
            }
        }
    }

    fun restoreConflictBackup(source: String = AgentSoulStore.SOURCE_ANDROID_UI): Boolean {
        val restored = store.restoreConflictBackup(source = source, notifyListener = false)
        if (restored) {
            synchronized(debounceLock) {
                debouncedReconcileJob?.cancel()
                debouncedReconcileJob = null
            }
            scope.launch {
                reconcile(trigger = TRIGGER_CONFLICT_RESTORE)
            }
        }
        return restored
    }

    suspend fun restoreConflictBackupAndReconcile(
        source: String = AgentSoulStore.SOURCE_ANDROID_UI,
    ): AgentSoulState? {
        val restored = store.restoreConflictBackup(source = source, notifyListener = false)
        if (!restored) return null
        synchronized(debounceLock) {
            debouncedReconcileJob?.cancel()
            debouncedReconcileJob = null
        }
        return reconcile(trigger = TRIGGER_CONFLICT_RESTORE)
    }

    suspend fun reconcileBeforeFirstMessage() {
        if (!reconciledInSession || store.hasPendingPush()) {
            reconcile(trigger = TRIGGER_BEFORE_FIRST_MESSAGE)
        }
    }

    suspend fun onRemoteSoulRevision(serverSoulRevision: Long?, source: MacGatewayClient? = null) {
        val rev = serverSoulRevision ?: return
        reconcile(trigger = TRIGGER_REVISION_HINT, hint = rev, source = source)
    }

    suspend fun syncOnce(source: MacGatewayClient? = null): AgentSoulState? =
        reconcile(trigger = TRIGGER_SYNC_ONCE, hint = null, source = source)

    suspend fun reconcile(
        trigger: String,
        hint: Long? = null,
        source: MacGatewayClient? = null,
    ): AgentSoulState? = syncMutex.withLock {
        val target = targetProvider() ?: return@withLock null
        val client = target.client
        val gatewayId = target.gatewayId
        if (source != null && source !== client) return@withLock null

        store.bindActiveGateway(gatewayId)
        val localState = store.state.value
        val syncedRev = store.syncedRevisionFor(gatewayId)
        val isForeignOrigin = store.isForeignOriginFor(gatewayId)
        val isPending = !isForeignOrigin && store.isPendingPushFor(gatewayId)

        if (isPending) {
            return@withLock pushPendingLocked(
                client = client,
                gatewayId = gatewayId,
                baseRevision = syncedRev,
                trigger = trigger,
            )
        }

        val needsInitialSeedCheck = !isForeignOrigin &&
            syncedRev == 0L &&
            !localState.isDefault
        val isSteadyState = !isForeignOrigin &&
            !needsInitialSeedCheck &&
            store.syncedGatewayId == gatewayId &&
            hint != null &&
            hint == syncedRev

        if (isSteadyState) {
            reconciledInSession = true
            return@withLock null
        }

        pullAndApplyFirstConnectRulesLocked(
            client = client,
            gatewayId = gatewayId,
            trigger = trigger,
        )
    }

    private suspend fun pushPendingLocked(
        client: MacGatewayClient,
        gatewayId: String,
        baseRevision: Long,
        trigger: String,
    ): AgentSoulState? {
        val pushedLocalRevision = store.localRevision
        val snapshotState = store.state.value
        return try {
            val updated = client.putSoul(
                store.toPutRequest(
                    state = snapshotState,
                    baseRevision = baseRevision,
                ),
            )
            if (targetProvider()?.client !== client) return null
            store.onPushSucceeded(
                remote = updated,
                gatewayId = gatewayId,
                expectedLocalRevision = pushedLocalRevision,
            )
            reconciledInSession = true
            updated
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (conflict: MacGatewayException.Conflict) {
            if (targetProvider()?.client !== client) return null
            val current = client.decodeSoulConflictCurrent(conflict)
                ?: runCatching { client.getSoul() }.getOrNull()
                ?: return null
            if (targetProvider()?.client !== client) return null
            store.applyConflictAndBackup(
                remote = current,
                gatewayId = gatewayId,
                reason = AgentSoulStore.CONFLICT_REASON_REVISION,
                backupLocal = true,
            )
            reconciledInSession = true
            current
        } catch (auth: MacGatewayException.Unauthorized) {
            onAuthFailure(client, auth)
            null
        } catch (forbidden: MacGatewayException.Forbidden) {
            onAuthFailure(client, forbidden)
            null
        } catch (server: MacGatewayException.Server) {
            if (server.statusCode == 400) {
                Log.w(
                    TAG,
                    "PUT /v2/soul rejected with HTTP 400 (${server.message}) on trigger=$trigger; clearing pendingPush",
                )
                store.clearPendingPush(gatewayId)
            }
            null
        } catch (_: MacGatewayException.NotFound) {
            // Silently degrade when talking to an older gateway without /v2/soul.
            null
        } catch (_: Throwable) {
            // Network/transient error: preserve pendingPush for foreground/network-recovery retry.
            null
        }
    }

    private suspend fun pullAndApplyFirstConnectRulesLocked(
        client: MacGatewayClient,
        gatewayId: String,
        trigger: String,
    ): AgentSoulState? {
        val remote = try {
            client.getSoul()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (auth: MacGatewayException.Unauthorized) {
            onAuthFailure(client, auth)
            return null
        } catch (forbidden: MacGatewayException.Forbidden) {
            onAuthFailure(client, forbidden)
            return null
        } catch (_: MacGatewayException.NotFound) {
            // Silently degrade when talking to an older gateway without /v2/soul.
            return null
        } catch (_: Throwable) {
            return null
        }

        if (targetProvider()?.client !== client) return null

        val localState = store.state.value
        val syncedRev = store.syncedRevisionFor(gatewayId)
        val isForeignOrigin = store.isForeignOriginFor(gatewayId)

        // First-connect Rule 2: local persona originated from a different gateway -> never push;
        // back up local into conflictBackup and adopt remote (or default).
        if (isForeignOrigin) {
            val shouldBackup = !localState.isDefault && !AgentSoulStore.contentEquals(localState, remote)
            store.applyConflictAndBackup(
                remote = remote,
                gatewayId = gatewayId,
                reason = AgentSoulStore.CONFLICT_REASON_DIFFERENT_GATEWAY,
                backupLocal = shouldBackup,
            )
            reconciledInSession = true
            return remote
        }

        // First-connect Rule 1: cloud rev == 0 & local has custom persona (origin null or current gateway)
        // -> seed cloud with PUT(baseRevision = 0). Simultaneous seeding returns 409 and enters conflict flow.
        if (remote.revision == 0L && !localState.isDefault) {
            store.markPendingPush(gatewayId)
            return pushPendingLocked(
                client = client,
                gatewayId = gatewayId,
                baseRevision = 0L,
                trigger = trigger,
            )
        }

        // First-connect Rule 3: cloud rev > 0 & local has custom persona never synced with this gateway
        // & content differs -> adopt cloud and back up local into conflictBackup.
        if (remote.revision > 0L &&
            !localState.isDefault &&
            syncedRev == 0L &&
            !AgentSoulStore.contentEquals(localState, remote)
        ) {
            store.applyConflictAndBackup(
                remote = remote,
                gatewayId = gatewayId,
                reason = AgentSoulStore.CONFLICT_REASON_FIRST_CONNECT,
                backupLocal = true,
            )
            reconciledInSession = true
            return remote
        }

        // Normal pull: adopt remote whenever server revision differs or gateway binding is not yet persisted.
        if (remote.revision != syncedRev || store.syncedGatewayId != gatewayId) {
            store.applyRemoteSoul(remote = remote, gatewayId = gatewayId, clearPending = true)
        }
        reconciledInSession = true
        return remote
    }

    companion object {
        private const val TAG = "AgentSoulCloudSync"
        private const val DEFAULT_TEST_GATEWAY_ID = "default-gateway"
        const val DEFAULT_LOCAL_DEBOUNCE_MS = 1_000L
        const val TRIGGER_COLD_START = "cold_start"
        const val TRIGGER_PAIRING = "pairing"
        const val TRIGGER_FOREGROUND = "foreground"
        const val TRIGGER_NETWORK_RECOVERED = "network_recovered"
        const val TRIGGER_STATUS = "status"
        const val TRIGGER_REVISION_HINT = "revision_hint"
        const val TRIGGER_LOCAL_MUTATION = "local_mutation"
        const val TRIGGER_CONFLICT_RESTORE = "conflict_restore"
        const val TRIGGER_BEFORE_FIRST_MESSAGE = "before_first_message"
        const val TRIGGER_SYNC_ONCE = "sync_once"
    }
}

/**
 * The paired Mac/Cloud Gateway. Device tokens are encrypted in [SecretStore] via [GatewayTokenVault]
 * (with idempotent migration from legacy plaintext DataStore `token` entries).
 */
class MacGatewayRepository(
    private val context: Context,
    private val appScope: CoroutineScope,
    timelineSink: CloudDialogueTimelineSink = CloudDialogueTimelineSink.NoOp,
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
) {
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
        /** Per-gateway toggle for `C-MEM-V1` cloud memory sync (enabled by default). */
        val cloudMemorySyncEnabled: Boolean = true,
        val macTasks: MacTaskSnapshot = MacTaskSnapshot(),
    ) {
        val canSelectCloud: Boolean get() = connection != null && cloudDialogueSupported != false
        val isCloudDialogueActive: Boolean get() = cloudDialogueEnabled && canSelectCloud
        val supportsReplyRef: Boolean
            get() = negotiatedDialogueFeatures?.contains(CloudDialogueContract.FEATURE_REPLY_REF_V1) == true
        val supportsReaction: Boolean
            get() = negotiatedDialogueFeatures?.contains(CloudDialogueContract.FEATURE_REACTION_V1) == true
    }

    private val tokenVault = GatewayTokenVault(secretStore)
    private val pairingMutex: Mutex = root?.pairingMutex ?: Mutex()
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

    private val ready = CompletableDeferred<Unit>()

    @Volatile
    private var client: MacGatewayClient? = null

    private val pollLock = Any()
    private var cloudPollJob: Job? = null
    private val pollWakeup = Channel<Unit>(Channel.CONFLATED)
    private val immediatePollRequested = AtomicBoolean(false)
    private val immediatePollForceWhenDisabled = AtomicBoolean(false)
    private val pollExecutionMutex = Mutex()

    private val ownedForegroundFlow: MutableStateFlow<Boolean>? =
        if (foregroundFlow == null) MutableStateFlow(false) else null
    private val isForeground: StateFlow<Boolean> = foregroundFlow ?: ownedForegroundFlow!!.asStateFlow()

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
        )
    }

    fun slot(role: GatewayEndpointRole): MacGatewayRepository =
        if (role == endpointRole) this else root?.slot(role) ?: macSlot

    private val lifecycleObserver = LifecycleEventObserver { _, event ->
        when (event) {
            Lifecycle.Event.ON_START -> ownedForegroundFlow?.value = true
            Lifecycle.Event.ON_STOP -> ownedForegroundFlow?.value = false
            else -> Unit
        }
    }

    private val memorySyncStateStore: MemorySyncStateStore = DataStoreMemorySyncStateStore(dataStore)

    private val soulSyncCoordinator: AgentSoulCloudSyncCoordinator? =
        agentSoulStore?.let { store ->
            AgentSoulCloudSyncCoordinator(
                store = store,
                scope = appScope,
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
                scope = appScope,
                targetProvider = { activeMemorySyncTarget() },
                onAuthFailure = { rejectedClient, error ->
                    forget(rejectedClient, error)
                },
                nowMs = nowMs,
            )
        }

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
        persistScope = appScope,
    )

    init {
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

        appScope.launch {
            var previousForeground = isForeground.value
            isForeground.collect { foreground ->
                if (foreground == previousForeground) return@collect
                previousForeground = foreground
                if (foreground) {
                    requestImmediatePoll(REASON_FOREGROUND)
                    if (soulSyncCoordinator != null) {
                        appScope.launch {
                            ready.await()
                            soulSyncCoordinator.reconcile(AgentSoulCloudSyncCoordinator.TRIGGER_FOREGROUND)
                        }
                    }
                    if (memorySyncCoordinator != null) {
                        appScope.launch {
                            ready.await()
                            memorySyncCoordinator.syncMemory(MemoryCloudSyncCoordinator.TRIGGER_FOREGROUND)
                        }
                    }
                } else {
                    reconcileCloudPolling()
                }
            }
        }

        if (soulSyncCoordinator != null || memorySyncCoordinator != null) {
            registerSoulNetworkRecoveryObserver()
        }

        appScope.launch {
            if (root == null) migrateLegacyConnection() else root.ready.await()
            val prefs = dataStore.data.first()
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
            agentSoulStore?.bindActiveGateway(activeConnection?.gatewayId)
            cloudCoordinator.restore(
                enabled = cloudEnabled && activeConnection != null,
                connection = activeConnection,
                persisted = persistedDialogue,
            )
            val memorySyncEnabled = activeConnection?.let {
                memorySyncStateStore.isEnabledFor(it.gatewayId)
            } ?: true
            if (cloudEnabled && activeConnection != null) _selectedDialogueRole.value = endpointRole
            _state.value = State(
                loaded = true,
                connection = activeConnection,
                cloudDialogueEnabled = cloudEnabled && activeConnection != null,
                negotiatedDialogueFeatures = persistedDialogue
                    ?.takeIf { activeConnection != null && it.gatewayId == activeConnection.gatewayId && it.deviceId == activeConnection.deviceId }
                    ?.negotiatedFeatures
                    ?.toSet(),
                cloudMemorySyncEnabled = memorySyncEnabled,
            )
            ready.complete(Unit)
            if (root == null) slot(GatewayEndpointRole.MAC)
            reconcileCloudPolling()
            if (activeConnection != null) {
                soulSyncCoordinator?.reconcile(AgentSoulCloudSyncCoordinator.TRIGGER_COLD_START)
                memorySyncCoordinator?.syncMemory(MemoryCloudSyncCoordinator.TRIGGER_COLD_START)
            }
        }.invokeOnCompletion { failure ->
            if (failure != null) ready.completeExceptionally(failure)
        }
    }

    private suspend fun migrateLegacyConnection() {
        val prefs = dataStore.data.first()
        val connection = decodeConnection(prefs[connectionKey]) ?: return
        val role = connection.role ?: GatewayEndpointRole.inferLegacy(connection.name, connection.addrs)
        if (role == GatewayEndpointRole.CLOUD) return
        val mac = slot(GatewayEndpointRole.MAC)
        dataStore.edit {
            if (it[mac.connectionKey] != null) return@edit
            it[mac.connectionKey] = encodeConnection(connection.copy(role = role))
            it[legacyTokenKey]?.let { token -> it[mac.legacyTokenKey] = token }
            it[credentialKey]?.let { credential -> it[mac.credentialKey] = credential }
            it[dialogueEnabledKey]?.let { enabled -> it[mac.dialogueEnabledKey] = enabled }
            it[dialogueStateKey]?.let { dialogue -> it[mac.dialogueStateKey] = dialogue }
            clearPairing(it)
        }
    }

    suspend fun pair(payload: MacGatewayPairingPayload) {
        val pairedClient = pairRequestMutex.withLock { establishPairing(payload) }
        reconcileCloudPolling()
        runCatching { uploadPushToken(pairedClient) }.onFailure { Log.w(TAG, "push token upload after pairing failed") }
        refresh(pairedClient)
        soulSyncCoordinator?.reconcile(
            trigger = AgentSoulCloudSyncCoordinator.TRIGGER_PAIRING,
            source = pairedClient,
        )
        memorySyncCoordinator?.syncMemory(
            trigger = MemoryCloudSyncCoordinator.TRIGGER_PAIRING,
            source = pairedClient,
        )
    }

    private suspend fun establishPairing(payload: MacGatewayPairingPayload): MacGatewayClient {
        ready.await()
        val other = slot(if (endpointRole == GatewayEndpointRole.CLOUD) GatewayEndpointRole.MAC else GatewayEndpointRole.CLOUD)
        other.ready.await()
        if (payload.role != null && payload.role != endpointRole) throw MacGatewayException.Conflict("wrong_endpoint_role")
        if (other.state.value.connection?.gatewayId == payload.id) throw MacGatewayException.Conflict("gateway_in_other_slot")

        val generation = _connectionGeneration.value
        val candidate = MacGatewayConnection(payload.id, payload.name, payload.addrs, payload.port, payload.fp, "", endpointRole)
        val deviceName = Build.MODEL?.takeIf { it.isNotBlank() } ?: "Android"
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
                    }
                } catch (failure: Exception) {
                    runCatching { tokenVault.delete(credential) }
                    throw failure
                }
                val enabled = _selectedDialogueRole.value == endpointRole
                val memorySyncEnabled = memorySyncStateStore.isEnabledFor(connection.gatewayId)
                cloudCoordinator.restore(enabled = enabled, connection = connection, persisted = null) {
                    val next = _connectionGeneration.value + 1L
                    _connectionGeneration.value = next
                    client = pairedClient
                    agentSoulStore?.bindActiveGateway(connection.gatewayId)
                    soulSyncCoordinator?.resetConnectionSession()
                    memorySyncCoordinator?.resetConnectionSession()
                    _state.value = State(
                        loaded = true,
                        generation = next,
                        connection = connection,
                        cloudDialogueEnabled = enabled,
                        cloudMemorySyncEnabled = memorySyncEnabled,
                    )
                }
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
        appScope.launch {
            ready.await()
            pairingMutex.withLock {
                if (_selectedDialogueRole.value != endpointRole) return@withLock
                if (expectedConnectionGeneration != null && expectedConnectionGeneration != _connectionGeneration.value) return@withLock
                cloudCoordinator.bindActiveConversation(conversationId)
            }
            cloudCoordinator.reconcileLoadedConversation(conversationId)
            reconcileCloudPolling()
        }
    }

    fun selectFollowupTarget(workItemId: String?, expectedConnectionGeneration: Long? = null) {
        appScope.launch {
            ready.await()
            cloudCoordinator.selectFollowupTarget(workItemId, expectedConnectionGeneration)
        }
    }

    suspend fun sendCloudMessage(
        conversationId: String,
        text: String,
        requestId: String = Uuid.random().toString(),
        replyTo: MessageReplyTo? = null,
        expectedConnectionGeneration: Long? = null,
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
            onLocalEcho = onLocalEcho,
        )
        reconcileCloudPolling()
        requestImmediatePoll("send_followup")
        return sub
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
        appScope.launch {
            ready.await()
            soulSyncCoordinator?.reconcile(AgentSoulCloudSyncCoordinator.TRIGGER_SYNC_ONCE)
        }
    }

    /** Triggers a C-MEM-V1 bidirectional memory sync against the paired cloud gateway. */
    fun syncMemoryWithCloud() {
        appScope.launch {
            ready.await()
            memorySyncCoordinator?.syncMemory(MemoryCloudSyncCoordinator.TRIGGER_MANUAL)
        }
    }

    /** Toggles per-gateway C-MEM-V1 cloud memory sync (enabled by default). */
    suspend fun setCloudMemorySyncEnabled(enabled: Boolean, expectedGeneration: Long? = null): Boolean {
        ready.await()
        val gatewayId = pairingMutex.withLock {
            if (expectedGeneration != null && _connectionGeneration.value != expectedGeneration) {
                return@withLock null
            }
            val conn = _state.value.connection ?: return@withLock null
            memorySyncStateStore.setEnabledFor(conn.gatewayId, enabled)
            _state.update { it.copy(cloudMemorySyncEnabled = enabled) }
            conn.gatewayId
        } ?: return false
        if (enabled && _state.value.connection?.gatewayId == gatewayId) {
            appScope.launch {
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
            appScope.launch {
                ready.await()
                coordinator.reconcile(AgentSoulCloudSyncCoordinator.TRIGGER_NETWORK_RECOVERED)
            }
        }
        onNetworkAvailableForMemorySync()
    }

    internal fun onNetworkAvailableForMemorySync() {
        val coordinator = memorySyncCoordinator ?: return
        appScope.launch {
            ready.await()
            if (coordinator.hasDirtyMemories()) {
                coordinator.syncMemory(MemoryCloudSyncCoordinator.TRIGGER_NETWORK_RECOVERED)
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
            if (!forbidden.requiresLocalApproval && !forbidden.riskLevel.equals("L3", ignoreCase = true)) throw forbidden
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

    suspend fun uploadPushToken(expectedGeneration: Long? = null) {
        uploadPushToken(requireClient(expectedGeneration))
    }

    private suspend fun uploadPushToken(client: MacGatewayClient) {
        val pushToken = fetchFcmToken()
        if (this.client !== client) throw MacGatewayException.Conflict("gateway_pairing_changed")
        client.registerPushToken(pushToken)
        updateStateFor(client) { state ->
            state.copy(status = state.status?.copy(device = state.status.device.copy(pushRegistered = true)))
        }
    }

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
            client
        }
        val acknowledged = try {
            client?.unpair()
            true
        } catch (cancelled: CancellationException) {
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
            appScope.launch {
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
            launched = appScope.launch {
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
        while (appScope.isActive) {
            val requestedImmediate = immediatePollRequested.getAndSet(false)
            val forceWhenDisabled = immediatePollForceWhenDisabled.getAndSet(false)
            val state = _state.value
            if (state.connection == null) break

            val ui = _cloudDialogueState.value
            val hasActive = ui.hasActiveTasks()
            val hasPending = ui.hasPendingSubmissions()
            val periodicEnabled = state.cloudDialogueSupported != false && (state.isCloudDialogueActive || hasActive || hasPending)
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
                    if (_connectionGeneration.value != pollGen || _state.value.connection == null) {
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
        val activeClient = client ?: return null
        val gatewayId = _state.value.connection?.gatewayId?.takeIf { it.isNotBlank() } ?: return null
        return SoulSyncTarget(gatewayId = gatewayId, client = activeClient)
    }

    private suspend fun activeMemorySyncTarget(): MemorySyncTarget? {
        ready.await()
        val activeClient = client ?: return null
        val connection = _state.value.connection ?: return null
        val gatewayId = connection.gatewayId.takeIf { it.isNotBlank() } ?: return null
        return MemorySyncTarget(
            gatewayId = gatewayId,
            deviceId = connection.deviceId,
            client = activeClient,
        )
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
    }

    private suspend fun forget(expectedClient: MacGatewayClient?, reason: MacGatewayException? = null): Unit =
        withContext(NonCancellable) {
            pairingMutex.withLock {
                if (client !== expectedClient) return@withLock
                val credential = storedCredential(dataStore.data.first())
                dataStore.edit { clearPairing(it) }
                cloudCoordinator.restore(enabled = false, connection = null, persisted = null) {
                    val next = _connectionGeneration.value + 1L
                    _connectionGeneration.value = next
                    client = null
                    immediatePollRequested.set(false)
                    immediatePollForceWhenDisabled.set(false)
                    agentSoulStore?.bindActiveGateway(null)
                    soulSyncCoordinator?.resetConnectionSession()
                    memorySyncCoordinator?.resetConnectionSession()
                    _state.value = State(loaded = true, generation = next, error = reason)
                    _cloudConfigurationState.value = CloudConfigurationUiState()
                    if (_selectedDialogueRole.value == endpointRole) _selectedDialogueRole.value = null
                }
                credential?.let { runCatching { tokenVault.delete(it) } }
            }
            pollWakeup.trySend(Unit)
            Unit
        }

    private suspend fun fetchFcmToken(): String = suspendCancellableCoroutine { continuation ->
        FirebaseMessaging.getInstance().token.addOnCompleteListener { task ->
            val token = if (task.isSuccessful) task.result else null
            if (token != null) continuation.resume(token)
            else continuation.resumeWithException(task.exception ?: IllegalStateException("FCM token unavailable"))
        }
    }

    private fun CloudDialogueUiState.hasActiveTasks(): Boolean =
        tasks.any { it.active }

    private fun CloudDialogueUiState.hasPendingSubmissions(): Boolean =
        submissions.any { sub ->
            (sub.state == CloudInputDisposition.RECEIVED && (sub.eventId != null || sub.error == null)) ||
                (sub.eventId != null && sub.kind == CloudSubmissionKind.MESSAGE && !sub.receiptSyncedAfterConsumed)
        }

    internal suspend fun awaitReady() {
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

    private companion object {
        const val TAG = "MacGateway"
        const val REASON_FOREGROUND = "foreground"
        fun decodeConnection(raw: String?): MacGatewayConnection? =
            raw?.let { runCatching { MacGatewayJson.decodeFromString<MacGatewayConnection>(it) }.getOrNull() }

        fun encodeConnection(connection: MacGatewayConnection): String =
            MacGatewayJson.encodeToString(MacGatewayConnection.serializer(), connection)
    }
}
