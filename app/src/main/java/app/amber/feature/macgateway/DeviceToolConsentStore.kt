package app.amber.feature.macgateway

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.updateAndGet
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Local consent state for `DeviceToolMailbox` (`device-tool/1`).
 * Persisted exclusively in existing `mac_gateway` Preferences DataStore (zero Room schema changes).
 */
data class DeviceToolConsentState(
    val enabled: Boolean = false,
    val deviceStatus: Boolean = true,
    val clipboard: Boolean = false,
    val mediaBridge: Boolean = false,
    val virtualScreen: Boolean = false,
    val screenRecord: Boolean = false,
    val remoteWake: Boolean = false,
    val blocks: Boolean = false,
) {
    fun toConsentMap(): Map<String, Boolean> = mapOf(
        DeviceToolContract.CONSENT_DEVICE_STATUS to (enabled && deviceStatus),
        DeviceToolContract.CONSENT_CLIPBOARD to (enabled && clipboard),
        DeviceToolContract.CONSENT_MEDIA_BRIDGE to (enabled && mediaBridge),
        DeviceToolContract.CONSENT_VIRTUAL_SCREEN to (enabled && virtualScreen),
        DeviceToolContract.CONSENT_SCREEN_SNAPSHOT to (enabled && virtualScreen),
        DeviceToolContract.CONSENT_SCREEN_RECORD to (enabled && screenRecord),
        DeviceToolContract.TOOL_BLOCK_RUN to (enabled && blocks),
        DeviceToolContract.CONSENT_REMOTE_WAKE to (enabled && remoteWake),
    )

    fun isAllowed(consentKey: String): Boolean = toConsentMap()[consentKey] == true

    fun announcedTools(): List<String> = DeviceToolContract.announcedToolsFor(
        consent = toConsentMap(),
        mailboxEnabled = enabled,
    )
}

interface DeviceToolConsentStore {
    val state: StateFlow<DeviceToolConsentState>
    suspend fun load(): DeviceToolConsentState
    suspend fun update(transform: (DeviceToolConsentState) -> DeviceToolConsentState): DeviceToolConsentState
}

class DataStoreDeviceToolConsentStore(
    private val dataStore: DataStore<Preferences>,
) : DeviceToolConsentStore {
    private val mutex = Mutex()
    private val _state = MutableStateFlow(DeviceToolConsentState())
    override val state: StateFlow<DeviceToolConsentState> = _state.asStateFlow()

    override suspend fun load(): DeviceToolConsentState = mutex.withLock {
        dataStore.data.first().readConsent().also { _state.value = it }
    }

    override suspend fun update(
        transform: (DeviceToolConsentState) -> DeviceToolConsentState,
    ): DeviceToolConsentState = mutex.withLock {
        dataStore.edit { prefs ->
            val next = transform(prefs.readConsent())
            prefs[KEY_ENABLED] = next.enabled
            prefs[KEY_DEVICE_STATUS] = next.deviceStatus
            prefs[KEY_CLIPBOARD] = next.clipboard
            prefs[KEY_MEDIA_BRIDGE] = next.mediaBridge
            prefs[KEY_VIRTUAL_SCREEN] = next.virtualScreen
            prefs[KEY_SCREEN_RECORD] = next.screenRecord
            prefs[KEY_REMOTE_WAKE] = next.remoteWake
            prefs[KEY_BLOCKS] = next.blocks
        }.readConsent().also { _state.value = it }
    }

    private fun Preferences.readConsent(): DeviceToolConsentState {
        val defaults = DeviceToolConsentState()
        return DeviceToolConsentState(
            enabled = this[KEY_ENABLED] ?: defaults.enabled,
            deviceStatus = this[KEY_DEVICE_STATUS] ?: defaults.deviceStatus,
            clipboard = this[KEY_CLIPBOARD] ?: defaults.clipboard,
            mediaBridge = this[KEY_MEDIA_BRIDGE] ?: defaults.mediaBridge,
            virtualScreen = this[KEY_VIRTUAL_SCREEN] ?: defaults.virtualScreen,
            screenRecord = this[KEY_SCREEN_RECORD] ?: defaults.screenRecord,
            blocks = this[KEY_BLOCKS] ?: defaults.blocks,
            remoteWake = this[KEY_REMOTE_WAKE] ?: defaults.remoteWake,
        )
    }

    companion object {
        private val KEY_ENABLED = booleanPreferencesKey("device_tool_mailbox_enabled")
        private val KEY_DEVICE_STATUS = booleanPreferencesKey("device_tool_consent_device_status")
        private val KEY_CLIPBOARD = booleanPreferencesKey("device_tool_consent_clipboard")
        private val KEY_MEDIA_BRIDGE = booleanPreferencesKey("device_tool_consent_media_bridge")
        private val KEY_VIRTUAL_SCREEN = booleanPreferencesKey("device_tool_consent_virtual_screen")
        private val KEY_SCREEN_RECORD = booleanPreferencesKey("device_tool_consent_screen_record")
        private val KEY_BLOCKS = booleanPreferencesKey("device_tool_consent_block_run")
        private val KEY_REMOTE_WAKE = booleanPreferencesKey("device_tool_consent_remote_wake")
    }
}

class InMemoryDeviceToolConsentStore(
    initial: DeviceToolConsentState = DeviceToolConsentState(),
) : DeviceToolConsentStore {
    private val _state = MutableStateFlow(initial)
    override val state: StateFlow<DeviceToolConsentState> = _state.asStateFlow()

    override suspend fun load(): DeviceToolConsentState = _state.value

    override suspend fun update(
        transform: (DeviceToolConsentState) -> DeviceToolConsentState,
    ): DeviceToolConsentState = _state.updateAndGet(transform)
}
