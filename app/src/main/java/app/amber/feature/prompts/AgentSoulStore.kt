package app.amber.feature.prompts

import android.content.Context
import android.util.Log
import androidx.compose.runtime.Immutable
import app.amber.core.ai.prompts.SoulPromptV2Catalog
import app.amber.core.settings.isFactoryDefaultAgentSoulMarkdown
import app.amber.core.settings.normalizeFactoryPromptSnapshot
import java.io.File
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

private val AgentSoulJson = Json {
    ignoreUnknownKeys = true
    encodeDefaults = true
}

/**
 * Snapshot entry in the `AgentSoulState.history` list (C-SOUL-V1.1 contract).
 */
@Immutable
@Serializable
data class AgentSoulSnapshot(
    val id: String,
    val displayName: String = AgentSoulStore.DEFAULT_DISPLAY_NAME,
    val tagline: String = "",
    val soulMarkdown: String = "",
    val userAddressing: String = "",
    val avatarPresetId: String = "",
    val updatedAtMs: Long = 0L,
    val source: String = AgentSoulStore.SOURCE_ANDROID_UI,
)

/**
 * Unified cross-platform Agent Soul state (`GET /v2/soul` & `PUT /v2/soul` response in C-SOUL-V1.1).
 *
 * [revision] strictly represents the authoritative server revision received from the paired gateway
 * and is never incremented by local edits.
 */
@Immutable
@Serializable
data class AgentSoulState(
    val revision: Long = 0L,
    val updatedAtMs: Long = 0L,
    val displayName: String = AgentSoulStore.DEFAULT_DISPLAY_NAME,
    val tagline: String = "",
    val soulMarkdown: String = "",
    val userAddressing: String = "",
    val avatarPresetId: String = "",
    val isDefault: Boolean = true,
    val source: String = AgentSoulStore.SOURCE_ANDROID_UI,
    val history: List<AgentSoulSnapshot> = emptyList(),
)

/**
 * Request body for `PUT /v2/soul` (C-SOUL-V1.1 contract).
 */
@Serializable
data class AgentSoulPutRequest(
    val displayName: String,
    val tagline: String,
    val soulMarkdown: String,
    val userAddressing: String = "",
    val avatarPresetId: String = "",
    val isDefault: Boolean,
    val updatedAtMs: Long,
    val source: String,
    val baseRevision: Long? = null,
)

/**
 * Independent local draft backup slot used when cloud state overrides local edits
 * (`409 soul_revision_conflict`, first-connect remote exists, or foreign-gateway origin).
 * Stored separately from [AgentSoulState.history] so remote pulls never overwrite it.
 */
@Immutable
@Serializable
data class AgentSoulDraft(
    val displayName: String = AgentSoulStore.DEFAULT_DISPLAY_NAME,
    val tagline: String = "",
    val soulMarkdown: String = "",
    val userAddressing: String = "",
    val avatarPresetId: String = "",
    val isDefault: Boolean = true,
    val updatedAtMs: Long = 0L,
    val source: String = AgentSoulStore.SOURCE_ANDROID_UI,
    val reason: String = AgentSoulStore.CONFLICT_REASON_REVISION,
    val capturedAtMs: Long = 0L,
)

@Serializable
data class GatewaySoulSyncState(
    val syncedRevision: Long = 0L,
    val pendingPush: Boolean = false,
    val conflictBackup: AgentSoulDraft? = null,
)

@Serializable
private data class PersistedAgentSoulEnvelope(
    val state: AgentSoulState = AgentSoulState(),
    val localRevision: Long = 0L,
    val syncedRevision: Long = 0L,
    val pendingPush: Boolean = false,
    val syncedGatewayId: String? = null,
    val originGatewayId: String? = null,
    val conflictBackup: AgentSoulDraft? = null,
    val gatewayStates: Map<String, GatewaySoulSyncState> = emptyMap(),
    // Legacy V1 field kept for lossless migration on load.
    val lastSyncedRevision: Long? = null,
)

/**
 * Local store for the unified「形象人设」(Agent Soul) state, 8-entry snapshot history, and
 * C-SOUL-V1.1 per-gateway sync metadata (`syncedRevision`, `pendingPush`, `syncedGatewayId`,
 * `originGatewayId`, independent `conflictBackup`).
 *
 * Decoupled from `AgentRuntimeSetting.agentSoulMarkdown` (which holds the underlying Android tool
 * & execution discipline guide `<agents_md>`).
 *
 * Invariants:
 * - Clamp limits (`64 / 200 / 32_000 / 32 / 48`) apply ONLY to local user input; [applyRemoteSoul]
 *   and disk reload NEVER truncate remote content (I4).
 * - Local edits increment [localRevision], mark `pendingPush = true`, and NEVER mutate server
 *   `syncedRevision` or `state.revision`.
 * - [applyRemoteSoul] and [applyConflictAndBackup] NEVER set `pendingPush` and NEVER fire
 *   [localMutationListener], preventing echo/loop `PUT` calls (I1).
 */
@OptIn(ExperimentalCoroutinesApi::class)
class AgentSoulStore(
    private val storageFile: File? = null,
    private val clock: () -> Long = { System.currentTimeMillis() },
    onLocalMutation: ((AgentSoulState) -> Unit)? = null,
    private val asyncPersist: Boolean = false,
    persistDispatcher: CoroutineDispatcher = Dispatchers.IO.limitedParallelism(1),
) {
    constructor(
        context: Context,
        clock: () -> Long = { System.currentTimeMillis() },
        onLocalMutation: ((AgentSoulState) -> Unit)? = null,
        asyncPersist: Boolean = true,
    ) : this(
        storageFile = File(File(context.filesDir, "agent_soul"), "agent_soul_state.json"),
        clock = clock,
        onLocalMutation = onLocalMutation,
        asyncPersist = asyncPersist,
    )

    private val lock = Any()
    private val persistLock = Any()
    private val persistScope: CoroutineScope? = if (asyncPersist && storageFile != null) {
        CoroutineScope(SupervisorJob() + persistDispatcher)
    } else {
        null
    }
    private var pendingPersistEnvelope: PersistedAgentSoulEnvelope? = null
    private var persistJob: Job? = null

    @Volatile
    private var localMutationListener: ((AgentSoulState) -> Unit)? = onLocalMutation

    private val _state: MutableStateFlow<AgentSoulState>
    val state: StateFlow<AgentSoulState>

    private val _conflictBackup: MutableStateFlow<AgentSoulDraft?>
    val conflictBackup: StateFlow<AgentSoulDraft?>

    private var _localRevision: Long = 0L
    private var _syncedRevision: Long = 0L
    private var _pendingPush: Boolean = false
    private var _syncedGatewayId: String? = null
    private var _originGatewayId: String? = null
    private var _activeGatewayId: String? = null
    private var _topConflictBackup: AgentSoulDraft? = null
    private val _gatewayStates: MutableMap<String, GatewaySoulSyncState> = linkedMapOf()

    val localRevision: Long
        get() = synchronized(lock) { _localRevision }

    val syncedRevision: Long
        get() = synchronized(lock) {
            val gw = _activeGatewayId
            if (gw != null) syncedRevisionForLocked(gw) else _syncedRevision
        }

    /** Alias retained for existing callers; strictly tracks authoritative server revision. */
    val lastSyncedRevision: Long
        get() = syncedRevision

    val pendingPush: Boolean
        get() = synchronized(lock) {
            val gw = _activeGatewayId
            if (gw != null) isPendingPushForLocked(gw) else _pendingPush
        }

    val syncedGatewayId: String?
        get() = synchronized(lock) { _syncedGatewayId }

    val originGatewayId: String?
        get() = synchronized(lock) { _originGatewayId }

    init {
        val loaded = loadFromDisk()
        // V1 incremented state.revision locally but changed lastSyncedRevision only on a server response.
        val legacyBase = loaded.lastSyncedRevision?.coerceAtLeast(0L)
        val legacyEdits = legacyBase?.let { (loaded.state.revision - it).coerceAtLeast(0L) } ?: 0L
        val normalized = normalizeWithoutTruncation(
            if (legacyBase != null) loaded.state.copy(revision = legacyBase) else loaded.state,
        )
        _state = MutableStateFlow(normalized)
        state = _state.asStateFlow()

        _localRevision = maxOf(loaded.localRevision, legacyEdits)
        val migratedSyncedRev = loaded.syncedRevision.takeIf { it > 0L }
            ?: loaded.lastSyncedRevision?.coerceAtLeast(0L)
            ?: 0L
        _syncedRevision = migratedSyncedRev.coerceAtLeast(0L)
        _pendingPush = loaded.pendingPush || legacyEdits > 0
        _syncedGatewayId = loaded.syncedGatewayId?.takeIf { it.isNotBlank() }
        _originGatewayId = loaded.originGatewayId?.takeIf { it.isNotBlank() }
        _activeGatewayId = _syncedGatewayId
        _topConflictBackup = loaded.conflictBackup
        loaded.gatewayStates.forEach { (gwId, gs) ->
            if (gwId.isNotBlank()) {
                _gatewayStates[gwId] = gs.copy(syncedRevision = gs.syncedRevision.coerceAtLeast(0L))
            }
        }
        val initialBackup = currentConflictBackupLocked()
        _conflictBackup = MutableStateFlow(initialBackup)
        conflictBackup = _conflictBackup.asStateFlow()
    }

    fun setLocalMutationListener(listener: ((AgentSoulState) -> Unit)?) {
        localMutationListener = listener
    }

    /**
     * Binds the currently active paired [gatewayId] (or `null` when unpaired).
     * Migrates legacy V1 `lastSyncedRevision` onto the active gateway when `syncedGatewayId` was unset.
     */
    fun bindActiveGateway(gatewayId: String?, restoreLegacyPairing: Boolean = false) {
        synchronized(lock) {
            val clean = gatewayId?.takeIf { it.isNotBlank() }
            if (restoreLegacyPairing && clean != null && hasUnboundLegacyOriginLocked()) {
                // Legacy V1 upgrade: previous lastSyncedRevision came from the already-paired gateway.
                _syncedGatewayId = clean
                if (_originGatewayId == null) {
                    _originGatewayId = clean
                }
                val existing = _gatewayStates[clean] ?: GatewaySoulSyncState()
                _gatewayStates[clean] = existing.copy(
                    syncedRevision = maxOf(existing.syncedRevision, _syncedRevision),
                    pendingPush = existing.pendingPush || _pendingPush,
                    conflictBackup = existing.conflictBackup ?: _topConflictBackup,
                )
                persistLocked()
            }
            _activeGatewayId = clean
            publishConflictBackupLocked()
        }
    }

    fun syncedRevisionFor(gatewayId: String): Long = synchronized(lock) {
        syncedRevisionForLocked(gatewayId)
    }

    fun isPendingPushFor(gatewayId: String): Boolean = synchronized(lock) {
        isPendingPushForLocked(gatewayId)
    }

    fun isForeignOriginFor(gatewayId: String): Boolean = synchronized(lock) {
        val origin = _originGatewayId
        (origin != null && origin != gatewayId) || hasUnboundLegacyOriginLocked()
    }

    fun hasPendingPush(gatewayId: String? = null): Boolean = synchronized(lock) {
        if (gatewayId != null) {
            isPendingPushForLocked(gatewayId)
        } else {
            val active = _activeGatewayId
            if (active != null) isPendingPushForLocked(active) else _pendingPush
        }
    }

    fun gatewaySyncState(gatewayId: String): GatewaySoulSyncState = synchronized(lock) {
        _gatewayStates[gatewayId] ?: GatewaySoulSyncState(
            syncedRevision = syncedRevisionForLocked(gatewayId),
            pendingPush = isPendingPushForLocked(gatewayId),
            conflictBackup = if (_syncedGatewayId == gatewayId || _syncedGatewayId == null) _topConflictBackup else null,
        )
    }

    /**
     * Updates the current「形象人设」from local user input.
     * Clamps ONLY explicitly provided fields (`64 / 200 / 32_000 / 32 / 48`); unspecified fields
     * keep their existing values without truncation.
     * Increments [localRevision] and sets `pendingPush = true`, without touching server `syncedRevision`.
     * Returns `true` if the state actually changed.
     */
    fun update(
        displayName: String? = null,
        tagline: String? = null,
        soulMarkdown: String? = null,
        userAddressing: String? = null,
        avatarPresetId: String? = null,
        resetToDefault: Boolean = false,
        source: String = SOURCE_ANDROID_UI,
    ): Boolean {
        if (resetToDefault) {
            return resetToDefault(source = source)
        }
        val mutated: AgentSoulState? = synchronized(lock) {
            val current = _state.value
            val resolvedName = displayName
                ?.let { clamp(it.trim(), MAX_NAME_LENGTH) }
                ?.ifEmpty { current.displayName.ifBlank { DEFAULT_DISPLAY_NAME } }
                ?: current.displayName.ifBlank { DEFAULT_DISPLAY_NAME }
            val resolvedTagline = tagline
                ?.let { clamp(it.trim(), MAX_TAGLINE_LENGTH) }
                ?: current.tagline
            val resolvedSoul = soulMarkdown
                ?.let { clamp(it.trim(), MAX_SOUL_LENGTH) }
                ?: current.soulMarkdown
            val resolvedUserAddressing = userAddressing
                ?.let { clamp(it.trim(), MAX_USER_ADDRESSING_LENGTH) }
                ?: current.userAddressing
            val resolvedAvatarPresetId = avatarPresetId
                ?.let { clamp(it.trim(), MAX_AVATAR_PRESET_ID_LENGTH) }
                ?: current.avatarPresetId
            val resolvedIsDefault = computeIsDefault(
                displayName = resolvedName,
                tagline = resolvedTagline,
                soulMarkdown = resolvedSoul,
                userAddressing = resolvedUserAddressing,
                avatarPresetId = resolvedAvatarPresetId,
            )

            if (
                resolvedName == current.displayName &&
                resolvedTagline == current.tagline &&
                resolvedSoul == current.soulMarkdown &&
                resolvedUserAddressing == current.userAddressing &&
                resolvedAvatarPresetId == current.avatarPresetId &&
                resolvedIsDefault == current.isDefault
            ) {
                // Saving the same draft again is a retry, not a new local revision.
                retryPendingSaveLocked()
                return@synchronized null
            }

            val nextHistory = pushSnapshot(current)
            val now = clock()
            val next = AgentSoulState(
                revision = current.revision,
                updatedAtMs = now,
                displayName = resolvedName,
                tagline = resolvedTagline,
                soulMarkdown = resolvedSoul,
                userAddressing = resolvedUserAddressing,
                avatarPresetId = resolvedAvatarPresetId,
                isDefault = resolvedIsDefault,
                source = source.ifBlank { SOURCE_ANDROID_UI },
                history = nextHistory,
            )
            _state.value = next
            _localRevision += 1L
            markLocalEditOriginAndPendingLocked(isResetToDefault = false)
            persistLocked()
            next
        }
        if (mutated != null) {
            localMutationListener?.invoke(mutated)
            return true
        }
        return false
    }

    /**
     * Restores a historical snapshot by its [snapshotId], pushing the current state onto `history`
     * so the restore itself can also be undone.
     */
    fun restoreSnapshot(
        snapshotId: String,
        source: String = SOURCE_ANDROID_UI,
    ): Boolean {
        val restored = synchronized(lock) {
            val current = _state.value
            val snapshot = current.history.firstOrNull { it.id == snapshotId } ?: return false
            val next = current.copy(
                updatedAtMs = clock(),
                displayName = snapshot.displayName,
                tagline = snapshot.tagline,
                soulMarkdown = snapshot.soulMarkdown,
                userAddressing = snapshot.userAddressing,
                avatarPresetId = snapshot.avatarPresetId,
                isDefault = computeIsDefault(
                    snapshot.displayName, snapshot.tagline, snapshot.soulMarkdown,
                    snapshot.userAddressing, snapshot.avatarPresetId,
                ),
                source = source.ifBlank { SOURCE_ANDROID_UI },
                history = pushSnapshot(current),
            )
            if (contentEquals(current, next)) {
                retryPendingSaveLocked()
                return false
            }
            _state.value = next
            _localRevision++
            markLocalEditOriginAndPendingLocked(isResetToDefault = next.isDefault)
            persistLocked()
            next
        }
        localMutationListener?.invoke(restored)
        return true
    }

    /**
     * Resets「形象人设」back to default Amber, preserving the previous state in `history`.
     */
    fun resetToDefault(source: String = SOURCE_ANDROID_UI): Boolean {
        val mutated: AgentSoulState? = synchronized(lock) {
            val current = _state.value
            if (current.isDefault &&
                current.displayName == DEFAULT_DISPLAY_NAME &&
                current.tagline.isEmpty() &&
                current.soulMarkdown.isEmpty() &&
                current.userAddressing.isEmpty() &&
                current.avatarPresetId.isEmpty()
            ) {
                retryPendingSaveLocked()
                return@synchronized null
            }
            val nextHistory = pushSnapshot(current)
            val now = clock()
            val next = AgentSoulState(
                revision = current.revision,
                updatedAtMs = now,
                displayName = DEFAULT_DISPLAY_NAME,
                tagline = "",
                soulMarkdown = "",
                userAddressing = "",
                avatarPresetId = "",
                isDefault = true,
                source = source.ifBlank { SOURCE_ANDROID_UI },
                history = nextHistory,
            )
            _state.value = next
            _localRevision += 1L
            markLocalEditOriginAndPendingLocked(isResetToDefault = true)
            persistLocked()
            next
        }
        if (mutated != null) {
            localMutationListener?.invoke(mutated)
            return true
        }
        return false
    }

    /**
     * Applies authoritative state received from `GET /v2/soul` or `PUT /v2/soul` response without
     * truncating any field, without setting `pendingPush`, and without firing [localMutationListener] (I1, I4).
     */
    fun applyRemoteSoul(
        remote: AgentSoulState,
        gatewayId: String? = null,
        clearPending: Boolean = true,
    ): Boolean = synchronized(lock) {
        applyRemoteSoulLocked(
            remote = remote,
            gatewayId = gatewayId ?: _activeGatewayId,
            clearPending = clearPending,
        )
    }

    /** Both the body and its revision must describe the same pending edit. */
    internal fun pendingRequest(gatewayId: String, baseRevision: Long): Pair<Long, AgentSoulPutRequest>? =
        synchronized(lock) {
            if (_activeGatewayId != gatewayId || !isPendingPushForLocked(gatewayId)) return null
            _localRevision to toPutRequest(_state.value, baseRevision)
        }

    /** Returns the base for an immediate PUT, or null when the pull has been handled. */
    internal fun acceptPull(remote: AgentSoulState, gatewayId: String): Long? = synchronized(lock) {
        if (_activeGatewayId != gatewayId) return null
        val current = _state.value
        val base = syncedRevisionForLocked(gatewayId)
        val firstConnect = _syncedGatewayId != gatewayId
        when {
            isForeignOriginFor(gatewayId) -> applyConflictAndBackup(
                remote, gatewayId, CONFLICT_REASON_DIFFERENT_GATEWAY,
                backupLocal = !current.isDefault && !contentEquals(current, remote),
            )
            firstConnect && base == 0L && remote.revision > 0L -> {
                if (!current.isDefault && !contentEquals(current, remote)) {
                    applyConflictAndBackup(remote, gatewayId, CONFLICT_REASON_FIRST_CONNECT)
                } else {
                    applyRemoteSoulLocked(remote, gatewayId, clearPending = true)
                }
            }
            remote.revision == 0L && !current.isDefault && (firstConnect || base != 0L) -> {
                // Persist the observed seed base before attempting PUT. A network failure retries the
                // pending draft first. A definitive 400 clears it without turning later GETs into new seeds.
                _state.value = current.copy(revision = 0L)
                _syncedRevision = 0L
                _syncedGatewayId = gatewayId
                _originGatewayId = gatewayId
                val existing = _gatewayStates[gatewayId] ?: GatewaySoulSyncState()
                _gatewayStates[gatewayId] = existing.copy(syncedRevision = 0L)
                markPendingPush(gatewayId)
                return 0L
            }
            isPendingPushForLocked(gatewayId) -> return base // An edit arrived during GET.
            remote.revision != base || firstConnect ->
                applyRemoteSoulLocked(remote, gatewayId, clearPending = true)
        }
        null
    }

    internal fun rejectPendingRequest(gatewayId: String, localRevision: Long) = synchronized(lock) {
        if (_activeGatewayId != gatewayId || _localRevision != localRevision) return@synchronized
        clearPendingPush(gatewayId)
    }

    /**
     * Records a successful `PUT /v2/soul` response for [gatewayId].
     *
     * If the user edited locally again while the `PUT` was in flight (`localRevision != expectedLocalRevision`),
     * server [syncedRevision] advances to [remote.revision] while the newer local draft and `pendingPush = true`
     * are preserved for the follow-up reconcile.
     */
    fun onPushSucceeded(
        remote: AgentSoulState,
        gatewayId: String,
        expectedLocalRevision: Long,
    ): Boolean = synchronized(lock) {
        if (_activeGatewayId != gatewayId) return false
        val remoteRev = remote.revision.coerceAtLeast(0L)
        if (_localRevision != expectedLocalRevision) {
            _state.value = _state.value.copy(revision = remoteRev)
            _syncedRevision = remoteRev
            _syncedGatewayId = gatewayId
            _originGatewayId = gatewayId
            val existing = _gatewayStates[gatewayId] ?: GatewaySoulSyncState()
            _gatewayStates[gatewayId] = existing.copy(
                syncedRevision = remoteRev,
                pendingPush = true,
            )
            _pendingPush = true
            persistLocked()
            return@synchronized false
        }
        applyRemoteSoulLocked(remote = remote, gatewayId = gatewayId, clearPending = true)
    }

    /**
     * Handles `409 soul_revision_conflict` or first-connect/foreign-gateway override:
     * saves local draft into the independent [conflictBackup] slot (never into `history`),
     * applies [remote] without truncation, clears `pendingPush`, and never fires [localMutationListener] (I1).
     */
    fun applyConflictAndBackup(
        remote: AgentSoulState,
        gatewayId: String,
        reason: String = CONFLICT_REASON_REVISION,
        backupLocal: Boolean = true,
    ): Boolean = synchronized(lock) {
        if (_activeGatewayId != gatewayId) return false
        val current = _state.value
        if (backupLocal) {
            val backup = AgentSoulDraft(
                displayName = current.displayName.ifBlank { DEFAULT_DISPLAY_NAME },
                tagline = current.tagline,
                soulMarkdown = current.soulMarkdown,
                userAddressing = current.userAddressing,
                avatarPresetId = current.avatarPresetId,
                isDefault = current.isDefault,
                updatedAtMs = current.updatedAtMs.takeIf { it > 0L } ?: clock(),
                source = current.source.ifBlank { SOURCE_ANDROID_UI },
                reason = reason,
                capturedAtMs = clock(),
            )
            _topConflictBackup = backup
            val existing = _gatewayStates[gatewayId] ?: GatewaySoulSyncState()
            _gatewayStates[gatewayId] = existing.copy(conflictBackup = backup)
        }
        val changed = applyRemoteSoulLocked(remote = remote, gatewayId = gatewayId, clearPending = true)
        publishConflictBackupLocked()
        persistLocked()
        changed
    }

    /**
     * Restores [conflictBackup] back into local state without truncating, clears the backup slot,
     * increments [localRevision], marks `pendingPush = true`, and notifies [localMutationListener]
     * so `reconcile` pushes with the latest `baseRevision`.
     */
    fun restoreConflictBackup(
        source: String = SOURCE_ANDROID_UI,
        notifyListener: Boolean = true,
    ): Boolean {
        val mutated: AgentSoulState? = synchronized(lock) {
            val gw = _activeGatewayId
            val backup = currentConflictBackupLocked() ?: return@synchronized null
            val current = _state.value
            val nextHistory = pushSnapshot(current)
            val now = clock()
            val resolvedName = backup.displayName.ifBlank { DEFAULT_DISPLAY_NAME }
            val resolvedIsDefault = computeIsDefault(
                displayName = resolvedName,
                tagline = backup.tagline,
                soulMarkdown = backup.soulMarkdown,
                userAddressing = backup.userAddressing,
                avatarPresetId = backup.avatarPresetId,
            )
            val next = AgentSoulState(
                revision = current.revision,
                updatedAtMs = now,
                displayName = resolvedName,
                tagline = backup.tagline,
                soulMarkdown = backup.soulMarkdown,
                userAddressing = backup.userAddressing,
                avatarPresetId = backup.avatarPresetId,
                isDefault = resolvedIsDefault,
                source = source.ifBlank { SOURCE_ANDROID_UI },
                history = nextHistory,
            )
            _state.value = next
            _localRevision += 1L
            _topConflictBackup = null
            if (gw != null) {
                val existing = _gatewayStates[gw] ?: GatewaySoulSyncState()
                _gatewayStates[gw] = existing.copy(conflictBackup = null, pendingPush = true)
                _originGatewayId = gw
            } else if (_syncedGatewayId != null) {
                val syncedGw = _syncedGatewayId!!
                val existing = _gatewayStates[syncedGw] ?: GatewaySoulSyncState()
                _gatewayStates[syncedGw] = existing.copy(conflictBackup = null, pendingPush = true)
                _originGatewayId = syncedGw
            }
            _pendingPush = true
            publishConflictBackupLocked()
            persistLocked()
            next
        }
        if (mutated != null) {
            if (notifyListener) {
                localMutationListener?.invoke(mutated)
            }
            return true
        }
        return false
    }

    fun dismissConflictBackup() {
        synchronized(lock) {
            val gw = _activeGatewayId ?: _syncedGatewayId
            _topConflictBackup = null
            if (gw != null) {
                val existing = _gatewayStates[gw]
                if (existing != null && existing.conflictBackup != null) {
                    _gatewayStates[gw] = existing.copy(conflictBackup = null)
                }
            }
            publishConflictBackupLocked()
            persistLocked()
        }
    }

    fun markPendingPush(gatewayId: String? = null) {
        synchronized(lock) {
            val targetGw = gatewayId ?: _activeGatewayId
            _pendingPush = true
            if (targetGw != null) {
                val existing = _gatewayStates[targetGw] ?: GatewaySoulSyncState(
                    syncedRevision = syncedRevisionForLocked(targetGw),
                )
                _gatewayStates[targetGw] = existing.copy(pendingPush = true)
            }
            persistLocked()
        }
    }

    fun clearPendingPush(gatewayId: String? = null) {
        synchronized(lock) {
            val targetGw = gatewayId ?: _activeGatewayId
            _pendingPush = false
            if (targetGw != null) {
                val existing = _gatewayStates[targetGw]
                if (existing != null) {
                    _gatewayStates[targetGw] = existing.copy(pendingPush = false)
                }
            }
            persistLocked()
        }
    }

    fun toPutRequest(
        state: AgentSoulState = _state.value,
        baseRevision: Long? = null,
    ): AgentSoulPutRequest = AgentSoulPutRequest(
        displayName = state.displayName.ifBlank { DEFAULT_DISPLAY_NAME },
        tagline = state.tagline,
        soulMarkdown = state.soulMarkdown,
        userAddressing = state.userAddressing,
        avatarPresetId = state.avatarPresetId,
        isDefault = state.isDefault,
        updatedAtMs = state.updatedAtMs.takeIf { it > 0L } ?: clock(),
        source = state.source.ifBlank { SOURCE_ANDROID_UI },
        baseRevision = baseRevision,
    )

    fun snapshotDigest(state: AgentSoulState = _state.value): String {
        if (state.history.isEmpty()) return "（无历史人设快照）"
        return state.history.take(3).mapIndexed { index, snap ->
            val preview = snap.tagline.ifBlank {
                snap.soulMarkdown.lineSequence().firstOrNull { it.isNotBlank() }.orEmpty().take(32)
            }.ifBlank { "历史人设" }
            "${index + 1}. ${snap.displayName} · $preview"
        }.joinToString("\n")
    }

    private fun applyRemoteSoulLocked(
        remote: AgentSoulState,
        gatewayId: String?,
        clearPending: Boolean,
    ): Boolean {
        val current = _state.value
        // Even an empty remote history is authoritative. A conflicting local draft belongs only in its backup slot.
        val next = normalizeWithoutTruncation(remote)
        val remoteRev = next.revision.coerceAtLeast(0L)
        val previousSyncedRev = if (gatewayId != null) syncedRevisionForLocked(gatewayId) else _syncedRevision
        val previousPending = if (gatewayId != null) isPendingPushForLocked(gatewayId) else _pendingPush
        val previousSyncedGw = _syncedGatewayId
        val previousOriginGw = _originGatewayId

        _state.value = next
        _syncedRevision = remoteRev
        if (clearPending) {
            _pendingPush = false
        }
        if (gatewayId != null) {
            _activeGatewayId = gatewayId
            _syncedGatewayId = gatewayId
            _originGatewayId = gatewayId
            val existing = _gatewayStates[gatewayId] ?: GatewaySoulSyncState()
            _gatewayStates[gatewayId] = existing.copy(
                syncedRevision = remoteRev,
                pendingPush = if (clearPending) false else existing.pendingPush,
            )
            publishConflictBackupLocked()
        }
        val changed = next != current ||
            remoteRev != previousSyncedRev ||
            (clearPending && previousPending) ||
            _syncedGatewayId != previousSyncedGw ||
            _originGatewayId != previousOriginGw
        if (changed) {
            persistLocked()
        }
        return changed
    }

    private fun markLocalEditOriginAndPendingLocked(isResetToDefault: Boolean) {
        // Until the new gateway's first pull completes, the visible persona still belongs to its origin.
        if (hasUnboundLegacyOriginLocked()) {
            _pendingPush = true
            return
        }
        val targetGw = _originGatewayId ?: _activeGatewayId ?: _syncedGatewayId
        if (targetGw != null) {
            if (_activeGatewayId != null) {
                _originGatewayId = targetGw
            }
            val existing = _gatewayStates[targetGw] ?: GatewaySoulSyncState(
                syncedRevision = syncedRevisionForLocked(targetGw),
            )
            _gatewayStates[targetGw] = existing.copy(pendingPush = true)
            _pendingPush = true
        } else {
            if (isResetToDefault) {
                _originGatewayId = null
                _pendingPush = false
            } else {
                _pendingPush = true
            }
        }
    }

    // V1 recorded a server revision but no gateway ID. Only a restored, pre-existing pairing
    // can claim it. A newly paired gateway must first adopt its own cloud state.
    private fun hasUnboundLegacyOriginLocked(): Boolean =
        _originGatewayId == null && _syncedGatewayId == null && _syncedRevision > 0L

    private fun syncedRevisionForLocked(gatewayId: String): Long {
        _gatewayStates[gatewayId]?.let { return it.syncedRevision }
        if (_syncedGatewayId == gatewayId) return _syncedRevision
        return 0L
    }

    private fun isPendingPushForLocked(gatewayId: String): Boolean {
        if (isForeignOriginFor(gatewayId)) return false
        if (_gatewayStates[gatewayId]?.pendingPush == true) return true
        return _pendingPush && (_syncedGatewayId == null || _syncedGatewayId == gatewayId)
    }

    private fun currentConflictBackupLocked(): AgentSoulDraft? {
        val gw = _activeGatewayId ?: _syncedGatewayId ?: return _topConflictBackup
        return _gatewayStates[gw]?.conflictBackup
    }

    private fun publishConflictBackupLocked() {
        _conflictBackup.value = currentConflictBackupLocked()
    }

    private fun pushSnapshot(current: AgentSoulState): List<AgentSoulSnapshot> {
        val hasContent = !current.isDefault ||
            current.displayName != DEFAULT_DISPLAY_NAME ||
            current.tagline.isNotBlank() ||
            current.soulMarkdown.isNotBlank() ||
            current.userAddressing.isNotBlank() ||
            current.avatarPresetId.isNotBlank()
        if (!hasContent) return current.history.take(MAX_HISTORY)

        val snapshot = AgentSoulSnapshot(
            id = UUID.randomUUID().toString(),
            displayName = current.displayName.ifBlank { DEFAULT_DISPLAY_NAME },
            tagline = current.tagline,
            soulMarkdown = current.soulMarkdown,
            userAddressing = current.userAddressing,
            avatarPresetId = current.avatarPresetId,
            updatedAtMs = current.updatedAtMs.takeIf { it > 0L } ?: clock(),
            source = current.source.ifBlank { SOURCE_ANDROID_UI },
        )
        return (listOf(snapshot) + current.history).take(MAX_HISTORY)
    }

    /**
     * Normalizes remote or persisted state WITHOUT truncating any string fields (I4).
     */
    private fun normalizeWithoutTruncation(raw: AgentSoulState): AgentSoulState {
        val name = raw.displayName.ifBlank { DEFAULT_DISPLAY_NAME }
        val isDef = computeIsDefault(
            displayName = name,
            tagline = raw.tagline,
            soulMarkdown = raw.soulMarkdown,
            userAddressing = raw.userAddressing,
            avatarPresetId = raw.avatarPresetId,
        )
        val normalizedHistory = raw.history.take(MAX_HISTORY).map { snap ->
            snap.copy(
                displayName = snap.displayName.ifBlank { DEFAULT_DISPLAY_NAME },
                source = snap.source.ifBlank { SOURCE_ANDROID_UI },
            )
        }
        return raw.copy(
            revision = raw.revision.coerceAtLeast(0L),
            displayName = name,
            isDefault = isDef,
            source = raw.source.ifBlank { SOURCE_ANDROID_UI },
            history = normalizedHistory,
        )
    }

    private fun loadFromDisk(): PersistedAgentSoulEnvelope {
        val file = storageFile ?: return PersistedAgentSoulEnvelope()
        if (!file.exists()) return PersistedAgentSoulEnvelope()
        return runCatching {
            AgentSoulJson.decodeFromString(PersistedAgentSoulEnvelope.serializer(), file.readText())
        }.getOrElse { PersistedAgentSoulEnvelope() }
    }

    /** A failed snapshot remains pending, without a retry loop on a full disk. */
    internal suspend fun awaitFlushed(): Boolean {
        while (true) {
            val active = synchronized(persistLock) {
                persistJob ?: return pendingPersistEnvelope == null
            }
            active.join()
        }
    }

    private fun retryPendingSaveLocked() {
        if (synchronized(persistLock) { pendingPersistEnvelope != null && persistJob == null }) persistLocked()
    }

    private fun persistLocked() {
        val file = storageFile ?: return
        val envelope = PersistedAgentSoulEnvelope(
            state = _state.value,
            localRevision = _localRevision,
            syncedRevision = _syncedRevision,
            pendingPush = _pendingPush,
            syncedGatewayId = _syncedGatewayId,
            originGatewayId = _originGatewayId,
            conflictBackup = _topConflictBackup,
            gatewayStates = _gatewayStates.toMap(),
        )
        if (asyncPersist) {
            enqueuePersist(file, envelope)
            return
        }
        writeEnvelopeToDisk(file, envelope)
    }

    private fun enqueuePersist(file: File, envelope: PersistedAgentSoulEnvelope) {
        val scope = persistScope ?: return
        synchronized(persistLock) {
            pendingPersistEnvelope = envelope
            if (persistJob?.isActive == true) return
            persistJob = scope.launch {
                drainPersistQueue(file)
            }.takeUnless { it.isCompleted }
        }
    }

    private fun drainPersistQueue(file: File) {
        while (true) {
            val snapshot = synchronized(persistLock) {
                val pending = pendingPersistEnvelope
                if (pending == null) {
                    persistJob = null
                    return
                }
                pendingPersistEnvelope = null
                pending
            }
            try {
                writeEnvelopeToDisk(file, snapshot)
            } catch (error: Exception) {
                synchronized(persistLock) {
                    // A later edit already queued a complete, newer envelope. Never replace it with the failed one.
                    if (pendingPersistEnvelope == null || error is CancellationException) {
                        if (pendingPersistEnvelope == null) pendingPersistEnvelope = snapshot
                        persistJob = null
                        if (error is CancellationException) throw error
                        Log.w(TAG, "Could not persist agent soul asynchronously", error)
                        return
                    }
                }
            }
        }
    }

    private fun writeEnvelopeToDisk(file: File, envelope: PersistedAgentSoulEnvelope) {
        file.parentFile?.mkdirs()
        val payload = AgentSoulJson.encodeToString(PersistedAgentSoulEnvelope.serializer(), envelope)
        val tmp = File(file.parentFile, "${file.name}.tmp")
        tmp.writeText(payload)
        check(tmp.renameTo(file)) { "Could not replace agent soul file" }
    }

    companion object {
        private const val TAG = "AgentSoulStore"
        const val DEFAULT_DISPLAY_NAME = "Amber"
        const val MAX_HISTORY = 8
        const val MAX_NAME_LENGTH = 64
        const val MAX_TAGLINE_LENGTH = 200
        const val MAX_SOUL_LENGTH = 32_000
        const val MAX_USER_ADDRESSING_LENGTH = 32
        const val MAX_AVATAR_PRESET_ID_LENGTH = 48

        const val SOURCE_ANDROID_UI = "android_ui"
        const val SOURCE_ANDROID_CHAT = "android_chat"

        const val CONFLICT_REASON_REVISION = "soul_revision_conflict"
        const val CONFLICT_REASON_FIRST_CONNECT = "first_connect_remote_exists"
        const val CONFLICT_REASON_DIFFERENT_GATEWAY = "different_gateway_origin"

        /**
         * Preset avatar IDs currently recognized natively on Android.
         * Unknown preset IDs gracefully fall back to the default Amber mascot avatar.
         */
        val SUPPORTED_AVATAR_PRESET_IDS: Set<String> = emptySet()

        fun resolveAvatarPresetId(presetId: String?): String? {
            val clean = presetId?.trim()?.takeIf { it.isNotEmpty() } ?: return null
            return clean.takeIf { it in SUPPORTED_AVATAR_PRESET_IDS }
        }

        fun computeIsDefault(
            displayName: String,
            tagline: String,
            soulMarkdown: String,
            userAddressing: String = "",
            avatarPresetId: String = "",
        ): Boolean {
            val normalizedName = displayName.trim().ifEmpty { DEFAULT_DISPLAY_NAME }
            return normalizedName == DEFAULT_DISPLAY_NAME &&
                tagline.trim().isEmpty() &&
                soulMarkdown.trim().isEmpty() &&
                userAddressing.trim().isEmpty() &&
                avatarPresetId.trim().isEmpty()
        }

        /**
         * Pure read-only factory default check for persona markdown (shared by text and voice).
         * Normalizes only CRLF/CR and leading/trailing whitespace; editing even a single character
         * returns `false`. Never writes to disk, never triggers `PUT /v2/soul`, and never truncates.
         */
        fun isFactoryDefaultPersonaMarkdown(
            soulMarkdown: String,
            displayName: String = DEFAULT_DISPLAY_NAME,
        ): Boolean {
            val normalized = normalizeFactoryPromptSnapshot(soulMarkdown)
            if (normalized.isEmpty()) return true
            if (isFactoryDefaultAgentSoulMarkdown(normalized)) return true
            if (normalized == normalizeFactoryPromptSnapshot(SoulPromptV2Catalog.DEFAULT_PERSONA_SOUL)) {
                return true
            }
            val renderedDefault = normalizeFactoryPromptSnapshot(
                SoulPromptV2Catalog.renderDefaultPersonaSoul(displayName = displayName)
            )
            return normalized == renderedDefault
        }

        /**
         * Pure read-only factory default check for an [AgentSoulState] (shared by text and voice).
         * Never mutates store state, never triggers disk write or `PUT /v2/soul`, and never truncates.
         */
        fun isFactoryDefaultPersona(state: AgentSoulState): Boolean {
            val normalizedName = state.displayName.trim().ifEmpty { DEFAULT_DISPLAY_NAME }
            if (normalizedName != DEFAULT_DISPLAY_NAME) return false
            if (state.tagline.trim().isNotEmpty()) return false
            if (state.userAddressing.trim().isNotEmpty()) return false
            if (state.avatarPresetId.trim().isNotEmpty()) return false
            return isFactoryDefaultPersonaMarkdown(state.soulMarkdown, displayName = normalizedName)
        }

        fun contentEquals(a: AgentSoulState, b: AgentSoulState): Boolean =
            a.displayName.ifBlank { DEFAULT_DISPLAY_NAME } == b.displayName.ifBlank { DEFAULT_DISPLAY_NAME } &&
                a.tagline == b.tagline &&
                a.soulMarkdown == b.soulMarkdown &&
                a.userAddressing == b.userAddressing &&
                a.avatarPresetId == b.avatarPresetId &&
                a.isDefault == b.isDefault

        private fun clamp(text: String, limit: Int): String =
            if (text.length <= limit) text else text.take(limit)
    }
}
