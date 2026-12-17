package app.amber.feature.macgateway

import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.BatteryManager
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import app.amber.core.automation.display.VirtualDisplayRunRegistry
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

data class DeviceContextPresenceSample(
    val foregroundState: String,
    val batteryPercent: Int?,
    val charging: Boolean?,
    val networkType: String,
    val activeSummary: String? = null,
)

data class DeviceContextReportState(
    val enabled: Boolean = true,
    val unsupported: Boolean = false,
    val notificationEnabled: Boolean = false,
    val notificationAccess: Boolean = false,
    val notificationUnsupported: Boolean = false,
    val lastUploadedAtMs: Long? = null,
    val lastSnapshot: DeviceContextSnapshotUpload? = null,
    val peerDevices: List<RemoteDevicePresenceSnapshot> = emptyList(),
    val lastError: String? = null,
)

interface DeviceContextPresenceCollector {
    fun sample(isForeground: Boolean): DeviceContextPresenceSample
}

/**
 * Privacy-safe Android presence collector: reads only battery, charging, network transport,
 * keyguard/foreground state, and a generic non-sensitive activity hint (never chat or clipboard text).
 */
class AndroidDeviceContextPresenceCollector(
    private val context: Context,
) : DeviceContextPresenceCollector {
    override fun sample(isForeground: Boolean): DeviceContextPresenceSample {
        val batteryIntent = runCatching {
            context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        }.getOrNull()
        val level = batteryIntent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = batteryIntent?.getIntExtra(BatteryManager.EXTRA_SCALE, -1) ?: -1
        val batteryPercent = if (level >= 0 && scale > 0) ((level * 100f) / scale).toInt().coerceIn(0, 100) else null
        val batteryStatus = batteryIntent?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
        val charging = if (batteryStatus >= 0) {
            batteryStatus == BatteryManager.BATTERY_STATUS_CHARGING ||
                batteryStatus == BatteryManager.BATTERY_STATUS_FULL
        } else {
            null
        }

        val keyguard = runCatching { context.getSystemService(KeyguardManager::class.java) }.getOrNull()
        val locked = runCatching { keyguard?.isDeviceLocked == true || keyguard?.isKeyguardLocked == true }
            .getOrDefault(false)
        val foregroundState = when {
            locked -> CrossDeviceWave2Contract.FOREGROUND_LOCKED
            isForeground -> CrossDeviceWave2Contract.FOREGROUND_ACTIVE
            else -> CrossDeviceWave2Contract.FOREGROUND_BACKGROUND
        }

        val networkType = resolveNetworkType()
        val hasVirtualScreen = runCatching { VirtualDisplayRunRegistry.activeRuns.value.isNotEmpty() }
            .getOrDefault(false)
        val activeSummary = when {
            hasVirtualScreen -> "虚拟屏任务运行中"
            foregroundState == CrossDeviceWave2Contract.FOREGROUND_ACTIVE -> "正在使用 Amber"
            foregroundState == CrossDeviceWave2Contract.FOREGROUND_LOCKED -> "设备已锁屏"
            else -> "Amber 在后台待命"
        }

        return DeviceContextPresenceSample(
            foregroundState = foregroundState,
            batteryPercent = batteryPercent,
            charging = charging,
            networkType = networkType,
            activeSummary = CrossDeviceWave2Contract.sanitizeActiveSummary(activeSummary),
        )
    }

    private fun resolveNetworkType(): String {
        val cm = runCatching { context.getSystemService(ConnectivityManager::class.java) }.getOrNull()
            ?: return CrossDeviceWave2Contract.NETWORK_OFFLINE
        val caps = runCatching { cm.getNetworkCapabilities(cm.activeNetwork) }.getOrNull()
            ?: return CrossDeviceWave2Contract.NETWORK_OFFLINE
        return when {
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> CrossDeviceWave2Contract.NETWORK_WIFI
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> CrossDeviceWave2Contract.NETWORK_CELLULAR
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> CrossDeviceWave2Contract.NETWORK_ETHERNET
            else -> CrossDeviceWave2Contract.NETWORK_OFFLINE
        }
    }
}

enum class NotificationSharing { OFF, ENABLED, CLEAR_PENDING }

interface DeviceContextPreferenceStore {
    suspend fun notificationSharing(owner: String): NotificationSharing
    suspend fun setNotificationSharing(owner: String, sharing: NotificationSharing)
    suspend fun isEnabled(): Boolean
    suspend fun setEnabled(enabled: Boolean, owner: String?)
    suspend fun isDeletionPending(owner: String?): Boolean
    suspend fun clearPendingDeletion(owner: String?)
}

class DataStoreDeviceContextPreferenceStore(
    private val dataStore: DataStore<Preferences>,
) : DeviceContextPreferenceStore {
    // A missing preference means off. Only consent and pending erasure survive process death.
    private fun sharingKey(owner: String) = booleanPreferencesKey("notification_insight_$owner")

    override suspend fun notificationSharing(owner: String) = when (dataStore.data.first()[sharingKey(owner)]) {
        true -> NotificationSharing.ENABLED
        false -> NotificationSharing.CLEAR_PENDING
        null -> NotificationSharing.OFF
    }

    override suspend fun setNotificationSharing(owner: String, sharing: NotificationSharing) {
        dataStore.edit {
            if (sharing == NotificationSharing.OFF) it.remove(sharingKey(owner))
            else it[sharingKey(owner)] = sharing == NotificationSharing.ENABLED
        }
    }

    override suspend fun isEnabled(): Boolean = dataStore.data.first()[KEY_ENABLED] ?: true

    override suspend fun setEnabled(enabled: Boolean, owner: String?) {
        dataStore.edit {
            it[KEY_ENABLED] = enabled
            if (enabled) it.remove(deleteKey(owner)) else it[deleteKey(owner)] = true
            if (!enabled && owner != null) it.remove(sharingKey(owner))
        }
    }

    private fun deleteKey(owner: String?) = if (owner == null) KEY_DELETE_PENDING
        else booleanPreferencesKey("device_context_delete_$owner")

    override suspend fun isDeletionPending(owner: String?): Boolean {
        val prefs = dataStore.data.first()
        // Bind the pre-batch deletion flag to the original pairing on first restore.
        if (owner != null && prefs[KEY_DELETE_PENDING] == true) {
            dataStore.edit {
                it.remove(KEY_DELETE_PENDING)
                it[deleteKey(owner)] = true
            }
            return true
        }
        return prefs[deleteKey(owner)] == true
    }

    override suspend fun clearPendingDeletion(owner: String?) {
        dataStore.edit { it.remove(deleteKey(owner)) }
    }

    companion object {
        private val KEY_ENABLED = booleanPreferencesKey("device_context_snapshot_enabled")
        private val KEY_DELETE_PENDING = booleanPreferencesKey("device_context_snapshot_delete_pending")
    }
}

class InMemoryDeviceContextPreferenceStore(
    initialEnabled: Boolean = true,
) : DeviceContextPreferenceStore {
    private val sharing = mutableMapOf<String, NotificationSharing>()
    override suspend fun notificationSharing(owner: String) = sharing[owner] ?: NotificationSharing.OFF
    override suspend fun setNotificationSharing(owner: String, sharing: NotificationSharing) {
        this.sharing[owner] = sharing
    }

    private var enabled = initialEnabled
    private val pendingDeletion = mutableSetOf<String?>()
    override suspend fun isEnabled(): Boolean = enabled
    override suspend fun setEnabled(enabled: Boolean, owner: String?) {
        this.enabled = enabled
        if (enabled) pendingDeletion.remove(owner) else {
            pendingDeletion.add(owner)
            if (owner != null) sharing.remove(owner)
        }
    }
    override suspend fun isDeletionPending(owner: String?): Boolean = owner in pendingDeletion
    override suspend fun clearPendingDeletion(owner: String?) {
        pendingDeletion.remove(owner)
    }
}

interface DeviceContextTransport {
    suspend fun putDeviceContextSnapshot(request: DeviceContextSnapshotUpload): DeviceContextSnapshotResponse
    suspend fun getDeviceContextSnapshot(): DeviceContextSnapshotResponse
    suspend fun deleteDeviceContextSnapshot()
}

class MacGatewayClientDeviceContextTransport(
    val client: MacGatewayClient,
) : DeviceContextTransport {
    override suspend fun putDeviceContextSnapshot(request: DeviceContextSnapshotUpload): DeviceContextSnapshotResponse =
        client.putDeviceContextSnapshot(request)

    override suspend fun getDeviceContextSnapshot(): DeviceContextSnapshotResponse =
        client.getDeviceContextSnapshot()

    override suspend fun deleteDeviceContextSnapshot() = client.deleteDeviceContextSnapshot()
}

/**
 * Throttled (>= 60s periodic, immediate on foreground state transition) live context reporter
 * for `PUT /v2/device-context/snapshot` & `GET /v2/device-context/snapshot`.
 *
 * Gracefully degrades on 404 or 403 unsupported without revoking pairing.
 */
class DeviceContextSnapshotReporter(
    private val collector: DeviceContextPresenceCollector,
    private val prefStore: DeviceContextPreferenceStore,
    private val transportProvider: suspend () -> DeviceContextTransport?,
    private val isForegroundProvider: () -> Boolean,
    private val onUnauthorized: suspend (DeviceContextTransport) -> Unit = {},
    private val minIntervalMs: Long = CrossDeviceWave2Contract.MIN_CONTEXT_UPLOAD_INTERVAL_MS,
    private val nowMs: () -> Long = { System.currentTimeMillis() },
    private val elapsedMs: () -> Long = { System.nanoTime() / 1_000_000L },
    private val notificationSource: InsightNotificationSource? = null,
    private val scope: CoroutineScope? = null,
) {
    private val mutex = Mutex()
    private val sessionLock = Any()
    private var session = 0L
    private val _state = MutableStateFlow(DeviceContextReportState())
    val state: StateFlow<DeviceContextReportState> = _state.asStateFlow()

    private data class Attempt(val session: Long, val elapsedMs: Long, val foregroundState: String?)

    private var lastAttempt: Attempt? = null
    private var lastActiveAtMs: Long? = null

    private var lastCapturedAt = -1L
    private var owner: String? = null
    private var restoreSharing = false
    private var support: Boolean? = null
    private var queue = NotificationInsightCollector()
    private var unsubscribe: (() -> Unit)? = null
    private var alarm: Job? = null
    private var clearPending = false
    private var lastBatchAt: Long? = null
    private var retryAt: Long? = null
    private var retries = 0

    suspend fun loadPreference(pairing: String? = null) = mutex.withLock {
        synchronized(sessionLock) {
            if (owner != pairing) resetConnectionSession(pairing)
        }
        restorePreference()
    }

    private suspend fun restorePreference() {
        val (generation, pairing) = synchronized(sessionLock) { session to owner }
        val enabled = prefStore.isEnabled()
        if (!enabled && pairing != null) prefStore.isDeletionPending(pairing)
        val sharing = pairing?.let { prefStore.notificationSharing(it) } ?: NotificationSharing.OFF
        val access = notificationSource?.granted() == true
        val optedIn = enabled && sharing == NotificationSharing.ENABLED && access
        val clear = sharing == NotificationSharing.CLEAR_PENDING || (sharing == NotificationSharing.ENABLED && !optedIn)
        if (clear && pairing != null) prefStore.setNotificationSharing(pairing, NotificationSharing.CLEAR_PENDING)
        synchronized(sessionLock) {
            if (generation != session) return
            restoreSharing = false
            clearPending = clear
            _state.update { it.copy(enabled = enabled, notificationEnabled = optedIn, notificationAccess = access) }
            listenLocked()
            if (enabled && clear) scheduleLocked()
        }
    }

    private fun listenLocked() {
        if (owner == null || support == false || !_state.value.enabled || !_state.value.notificationEnabled ||
            unsubscribe != null || notificationSource?.granted() != true
        ) return
        val target = queue
        unsubscribe = notificationSource.listen { key, item ->
            synchronized(sessionLock) {
                if (queue === target && notificationSource.granted()) {
                    target.replace(key, item, nowMs(), elapsedMs())
                    scheduleLocked()
                }
            }
        }
    }

    private fun stopLocked() {
        unsubscribe?.invoke()
        unsubscribe = null
        queue = NotificationInsightCollector()
        alarm?.cancel()
        alarm = null
        retries = 0
        retryAt = null
    }

    fun resetConnectionSession(pairing: String? = null) = synchronized(sessionLock) {
        stopLocked()
        session++
        owner = pairing
        restoreSharing = pairing != null
        support = null
        clearPending = false
        lastBatchAt = null
        _state.update { DeviceContextReportState(enabled = it.enabled, notificationAccess = it.notificationAccess) }
    }

    suspend fun setEnabled(enabled: Boolean) {
        val pairing = synchronized(sessionLock) {
            if (!enabled) {
                stopLocked()
                clearPending = false
                _state.update { it.copy(enabled = false, notificationEnabled = false, lastSnapshot = null) }
            }
            owner
        }
        mutex.withLock {
            if (synchronized(sessionLock) { owner != pairing }) return
            prefStore.setEnabled(enabled, pairing)
            _state.update { it.copy(enabled = enabled, lastError = null) }
            reportLocked(force = true, stateTransition = false)
        }
    }

    suspend fun refreshNotificationAccess() {
        val granted = notificationSource?.granted() == true
        _state.update { it.copy(notificationAccess = granted) }
        if (!granted && _state.value.notificationEnabled) setNotificationEnabled(false)
    }

    suspend fun setNotificationEnabled(enabled: Boolean) {
        val pairing = synchronized(sessionLock) {
            val bound = owner ?: return
            if (enabled && (!_state.value.enabled || notificationSource?.granted() != true || support == false)) return
            if (!enabled) {
                stopLocked()
                _state.update { it.copy(notificationEnabled = false) }
            }
            bound
        }
        mutex.withLock {
            val mustClear = synchronized(sessionLock) {
                if (owner != pairing) return
                !enabled || clearPending
            }
            prefStore.setNotificationSharing(pairing, if (mustClear) NotificationSharing.CLEAR_PENDING else NotificationSharing.ENABLED)
            synchronized(sessionLock) {
                if (owner != pairing) return
                clearPending = mustClear
                _state.update { it.copy(notificationEnabled = enabled) }
                listenLocked()
            }
            reportLocked(force = true, stateTransition = false)
        }
    }

    suspend fun networkRecovered() {
        val needed = synchronized(sessionLock) {
            queue.resend(elapsedMs() - BATCH_DELAY)
            scheduleLocked()
            clearPending || queue.changedAt != null || !_state.value.enabled
        }
        if (needed) reportIfNeeded(force = !_state.value.enabled)
    }

    private fun dueLocked(): Long? {
        if (support == false || owner == null) return null
        val changed = queue.changedAt
        if (!clearPending && changed == null) return null
        val earliest = if (clearPending) 0L else maxOf(
            changed!! + BATCH_DELAY, lastBatchAt?.plus(BATCH_INTERVAL) ?: 0L,
        )
        return maxOf(earliest, retryAt ?: 0L)
    }

    private fun scheduleLocked() {
        alarm?.cancel()
        val due = if (retries <= 3) dueLocked() else null
        val wait = listOfNotNull(
            due?.minus(elapsedMs()),
            queue.nextExpiryMs?.minus(nowMs()),
        ).minOrNull() ?: return
        val target = queue
        alarm = scope?.launch {
            delay(wait.coerceAtLeast(1L))
            synchronized(sessionLock) {
                if (target !== queue) return@launch
                alarm = null
                target.expire(nowMs(), elapsedMs())
                if (due == null || elapsedMs() < due) {
                    scheduleLocked()
                    return@launch
                }
            }
            reportIfNeeded()
        }
    }

    suspend fun reportIfNeeded(
        force: Boolean = false,
        stateTransition: Boolean = false,
    ): Boolean {
        if (_state.value.notificationEnabled && notificationSource?.granted() != true) {
            refreshNotificationAccess()
            return false
        }
        return mutex.withLock { reportLocked(force, stateTransition) }
    }

    private suspend fun reportLocked(force: Boolean, stateTransition: Boolean): Boolean {
        if (synchronized(sessionLock) { restoreSharing }) restorePreference()
        val (currentSession, current, pairing) = synchronized(sessionLock) { Triple(session, _state.value, owner) }
        if (current.unsupported && !force) return false
        val transport = transportProvider() ?: return false
        val elapsed = elapsedMs()
        val previous = lastAttempt?.takeIf { it.session == currentSession }
        val intervalElapsed = previous == null || elapsed - previous.elapsedMs >= minIntervalMs
        if (!current.enabled) {
            if ((!force && !intervalElapsed) || !prefStore.isDeletionPending(pairing)) return false
            lastAttempt = Attempt(currentSession, elapsed, null)
            val deleted = request(currentSession, transport) { transport.deleteDeviceContextSnapshot() } != null
            if (synchronized(sessionLock) { session == currentSession } && (deleted || _state.value.unsupported)) {
                prefStore.clearPendingDeletion(pairing)
                updateSession(currentSession) { it.copy(lastUploadedAtMs = null, lastSnapshot = null) }
            }
            return false
        }

        val sample = collector.sample(isForegroundProvider())
        val foreground = CrossDeviceWave2Contract.normalizeForegroundState(sample.foregroundState)
        val now = nowMs()
        if (foreground == CrossDeviceWave2Contract.FOREGROUND_ACTIVE) lastActiveAtMs = now
        val changed = previous?.foregroundState != foreground
        val target = synchronized(sessionLock) {
            if (session != currentSession || !_state.value.enabled) return false
            queue.expire(now, elapsed)
            queue
        }
        val due = synchronized(sessionLock) { dueLocked()?.let { elapsed >= it } == true }
        if (!force && !intervalElapsed && !(stateTransition && changed) && !due) return false
        val payload = DeviceContextSnapshotUpload(
            capturedAtEpochMs = maxOf(now, lastCapturedAt + 1),
            foregroundState = foreground,
            batteryPercent = sample.batteryPercent?.coerceIn(0, 100),
            charging = sample.charging,
            networkType = CrossDeviceWave2Contract.normalizeNetworkType(sample.networkType),
            lastActiveAtMs = lastActiveAtMs,
            activeSummary = CrossDeviceWave2Contract.sanitizeActiveSummary(sample.activeSummary),
        )
        val batch = synchronized(sessionLock) {
            if (session != currentSession || queue !== target) return false
            if (!due || support != true) null else {
                lastBatchAt = elapsed
                if (clearPending) emptyList() else if (notificationSource?.granted() == true) target.batch(payload) else null
            }
        }
        lastAttempt = Attempt(currentSession, elapsed, foreground)
        lastCapturedAt = payload.capturedAtEpochMs
        val response = request(currentSession, transport, hasBatch = batch != null, onFailure = { error ->
            synchronized(sessionLock) {
                if (session == currentSession && queue === target && (batch != null || support == null)) {
                    val server = error as? MacGatewayException.Server
                    if (error is java.io.IOException || error is MacGatewayException.Unreachable ||
                        error is MacGatewayException.MutationUnconfirmed || server?.statusCode == 429 ||
                        server?.statusCode in 500..599
                    ) {
                        if (dueLocked() != null) retryLocked(server?.retryAfterMs)
                    } else if (batch != null || _state.value.unsupported) disableExtensionLocked()
                }
            }
        }) {
            transport.putDeviceContextSnapshot(payload.copy(notificationBatch = batch))
        } ?: return false

        var cleared: String? = null
        synchronized(sessionLock) {
            if (session != currentSession || queue !== target) return false
            if (owner != null && !response.notificationBatchSupported) {
                disableExtensionLocked()
            } else if (support != false) {
                support = true
                if (batch != null) {
                    if (response.capturedAtEpochMs == payload.capturedAtEpochMs) {
                        retries = 0
                        retryAt = null
                        if (clearPending) {
                            clearPending = false
                            cleared = owner
                        } else target.acknowledge(batch)
                    } else {
                        response.capturedAtEpochMs?.takeIf { it in 0 until Long.MAX_VALUE }?.let {
                            lastCapturedAt = maxOf(lastCapturedAt, it)
                        }
                        retryLocked(null)
                    }
                }
                scheduleLocked()
            }
        }
        cleared?.let {
            prefStore.setNotificationSharing(it, if (current.notificationEnabled) NotificationSharing.ENABLED else NotificationSharing.OFF)
        }
        return updateSession(currentSession) {
            it.copy(
                unsupported = false,
                lastUploadedAtMs = now,
                lastSnapshot = payload,
                peerDevices = response.devices,
                lastError = null,
            )
        }
    }

    private fun disableExtensionLocked() {
        support = false
        stopLocked()
        _state.update { it.copy(notificationUnsupported = true) }
    }

    private fun retryLocked(retryAfter: Long?) {
        retries++
        val wait = if (retries <= 3) 60_000L shl (retries - 1) else minIntervalMs
        val now = elapsedMs()
        retryAt = now + maxOf(wait, retryAfter ?: 0L).coerceAtMost(Long.MAX_VALUE - now)
        scheduleLocked()
    }

    private companion object {
        const val BATCH_DELAY = 30_000L
        const val BATCH_INTERVAL = 60_000L
    }

    suspend fun refreshSnapshot(): DeviceContextSnapshotResponse? = mutex.withLock {
        val currentSession = synchronized(sessionLock) { session }
        val transport = transportProvider() ?: return@withLock null
        val response = request(currentSession, transport) { transport.getDeviceContextSnapshot() } ?: return@withLock null
        synchronized(sessionLock) {
            if (session == currentSession && owner != null && !response.notificationBatchSupported) disableExtensionLocked()
        }
        response.takeIf {
            updateSession(currentSession) {
                it.copy(unsupported = false, peerDevices = response.devices, lastError = null)
            }
        }
    }

    private suspend fun <T : Any> request(
        expectedSession: Long,
        transport: DeviceContextTransport,
        hasBatch: Boolean = false,
        onFailure: (Exception) -> Unit = {},
        action: suspend () -> T,
    ): T? {
        if (!synchronized(sessionLock) { session == expectedSession }) return null
        return try {
            action()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: MacGatewayException.Unauthorized) {
            onUnauthorized(transport)
            null
        } catch (error: Exception) {
            val unsupported = !hasBatch && (error is MacGatewayException.NotFound || error is MacGatewayException.Forbidden ||
                (error is MacGatewayException.Server && error.statusCode == 501))
            updateSession(expectedSession) {
                it.copy(unsupported = unsupported, lastError = if (unsupported) null else "设备快照同步失败")
            }
            onFailure(error)
            null
        }
    }

    private fun updateSession(expectedSession: Long, update: (DeviceContextReportState) -> DeviceContextReportState): Boolean =
        synchronized(sessionLock) {
            if (session != expectedSession) return@synchronized false
            _state.update(update)
            true
        }
}
