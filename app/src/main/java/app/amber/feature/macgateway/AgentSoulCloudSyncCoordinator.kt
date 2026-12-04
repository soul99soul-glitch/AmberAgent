package app.amber.feature.macgateway

import android.util.Log
import app.amber.feature.prompts.AgentSoulState
import app.amber.feature.prompts.AgentSoulStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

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
                store.bindActiveGateway(gatewayId)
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
                // A later edit may cancel a timer, never the PUT which may already have committed remotely.
                synchronized(debounceLock) {
                    if (debouncedReconcileJob === coroutineContext[Job]) debouncedReconcileJob = null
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

        val syncedRev = store.syncedRevisionFor(gatewayId)
        val isForeignOrigin = store.isForeignOriginFor(gatewayId)
        val isPending = !isForeignOrigin && store.isPendingPushFor(gatewayId)

        // An unpaired custom persona has never observed this gateway. Read first so a V1 gateway,
        // which ignores baseRevision, cannot overwrite an existing cloud persona on first contact.
        val unboundDraft = store.syncedGatewayId != gatewayId
        if (isPending && !unboundDraft) {
            return@withLock pushPendingLocked(
                client = client,
                gatewayId = gatewayId,
                baseRevision = syncedRev,
                trigger = trigger,
            )
        }

        val isSteadyState = !isForeignOrigin &&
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
        val (pushedLocalRevision, request) = store.pendingRequest(gatewayId, baseRevision) ?: return null
        return try {
            val updated = client.putSoul(request)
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
            if (server.statusCode == 400 && targetProvider()?.client === client) {
                Log.w(
                    TAG,
                    "PUT /v2/soul rejected with HTTP 400 (${server.message}) on trigger=$trigger; clearing pendingPush",
                )
                store.rejectPendingRequest(gatewayId, pushedLocalRevision)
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
        } catch (error: Exception) {
            Log.w(TAG, "pullSoul failed on trigger=$trigger: ${error::class.java.simpleName}")
            return null
        }

        if (targetProvider()?.client !== client) return null

        val pushBase = store.acceptPull(remote, gatewayId)
        if (pushBase != null) return pushPendingLocked(client, gatewayId, pushBase, trigger)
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

