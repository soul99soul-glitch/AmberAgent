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

interface DeviceContextPreferenceStore {
    suspend fun isEnabled(): Boolean
    suspend fun setEnabled(enabled: Boolean)
    suspend fun isDeletionPending(): Boolean
    suspend fun clearPendingDeletion()
}

class DataStoreDeviceContextPreferenceStore(
    private val dataStore: DataStore<Preferences>,
) : DeviceContextPreferenceStore {
    override suspend fun isEnabled(): Boolean = dataStore.data.first()[KEY_ENABLED] ?: true

    override suspend fun setEnabled(enabled: Boolean) {
        dataStore.edit {
            it[KEY_ENABLED] = enabled
            it[KEY_DELETE_PENDING] = !enabled
        }
    }

    override suspend fun isDeletionPending(): Boolean = dataStore.data.first()[KEY_DELETE_PENDING] == true

    override suspend fun clearPendingDeletion() {
        dataStore.edit { it.remove(KEY_DELETE_PENDING) }
    }

    companion object {
        private val KEY_ENABLED = booleanPreferencesKey("device_context_snapshot_enabled")
        private val KEY_DELETE_PENDING = booleanPreferencesKey("device_context_snapshot_delete_pending")
    }
}

class InMemoryDeviceContextPreferenceStore(
    initialEnabled: Boolean = true,
) : DeviceContextPreferenceStore {
    private var enabled = initialEnabled
    private var pendingDeletion = false
    override suspend fun isEnabled(): Boolean = enabled
    override suspend fun setEnabled(enabled: Boolean) {
        this.enabled = enabled
        pendingDeletion = !enabled
    }
    override suspend fun isDeletionPending(): Boolean = pendingDeletion
    override suspend fun clearPendingDeletion() {
        pendingDeletion = false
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
) {
    private val mutex = Mutex()
    private val sessionLock = Any()
    private var session = 0L
    private val _state = MutableStateFlow(DeviceContextReportState())
    val state: StateFlow<DeviceContextReportState> = _state.asStateFlow()

    private data class Attempt(val session: Long, val elapsedMs: Long, val foregroundState: String?)

    private var lastAttempt: Attempt? = null
    private var lastActiveAtMs: Long? = null

    suspend fun loadPreference() = mutex.withLock {
        val enabled = prefStore.isEnabled()
        _state.update { it.copy(enabled = enabled) }
    }

    suspend fun setEnabled(enabled: Boolean) = mutex.withLock {
        prefStore.setEnabled(enabled)
        _state.update { it.copy(enabled = enabled, lastError = null) }
        reportLocked(force = true, stateTransition = false)
        Unit
    }

    fun resetConnectionSession() = synchronized(sessionLock) {
        session++
        _state.update { DeviceContextReportState(enabled = it.enabled) }
    }

    suspend fun reportIfNeeded(
        force: Boolean = false,
        stateTransition: Boolean = false,
    ): Boolean = mutex.withLock { reportLocked(force, stateTransition) }

    private suspend fun reportLocked(force: Boolean, stateTransition: Boolean): Boolean {
        val (currentSession, current) = synchronized(sessionLock) { session to _state.value }
        if (current.unsupported && !force) return false
        val transport = transportProvider() ?: return false
        val elapsed = elapsedMs()
        val previous = lastAttempt?.takeIf { it.session == currentSession }
        val intervalElapsed = previous == null || elapsed - previous.elapsedMs >= minIntervalMs
        if (!current.enabled) {
            if ((!force && !intervalElapsed) || !prefStore.isDeletionPending()) return false
            lastAttempt = Attempt(currentSession, elapsed, null)
            val deleted = request(currentSession, transport) { transport.deleteDeviceContextSnapshot() } != null
            val sameSession = synchronized(sessionLock) { session == currentSession }
            if (sameSession && (deleted || _state.value.unsupported)) {
                prefStore.clearPendingDeletion()
                updateSession(currentSession) { it.copy(lastUploadedAtMs = null, lastSnapshot = null) }
            }
            return false
        }

        val sample = collector.sample(isForegroundProvider())
        val foreground = CrossDeviceWave2Contract.normalizeForegroundState(sample.foregroundState)
        val now = nowMs()
        if (foreground == CrossDeviceWave2Contract.FOREGROUND_ACTIVE) lastActiveAtMs = now
        val changed = previous?.foregroundState != foreground
        if (!force && !intervalElapsed && !(stateTransition && changed)) return false

        val payload = DeviceContextSnapshotUpload(
            capturedAtEpochMs = now,
            foregroundState = foreground,
            batteryPercent = sample.batteryPercent?.coerceIn(0, 100),
            charging = sample.charging,
            networkType = CrossDeviceWave2Contract.normalizeNetworkType(sample.networkType),
            lastActiveAtMs = lastActiveAtMs,
            activeSummary = CrossDeviceWave2Contract.sanitizeActiveSummary(sample.activeSummary),
        )
        lastAttempt = Attempt(currentSession, elapsed, foreground)
        val response = request(currentSession, transport) { transport.putDeviceContextSnapshot(payload) } ?: return false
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

    suspend fun refreshSnapshot(): DeviceContextSnapshotResponse? = mutex.withLock {
        val currentSession = synchronized(sessionLock) { session }
        val transport = transportProvider() ?: return@withLock null
        val response = request(currentSession, transport) { transport.getDeviceContextSnapshot() } ?: return@withLock null
        response.takeIf {
            updateSession(currentSession) {
                it.copy(unsupported = false, peerDevices = response.devices, lastError = null)
            }
        }
    }

    private suspend fun <T : Any> request(
        expectedSession: Long,
        transport: DeviceContextTransport,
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
            val unsupported = error is MacGatewayException.NotFound || error is MacGatewayException.Forbidden ||
                (error is MacGatewayException.Server && error.statusCode == 501)
            updateSession(expectedSession) { it.copy(unsupported = unsupported, lastError = error.message.takeUnless { unsupported }) }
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
