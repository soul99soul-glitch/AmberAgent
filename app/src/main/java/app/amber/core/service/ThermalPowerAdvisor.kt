package app.amber.core.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.PowerManager
import androidx.core.content.ContextCompat
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Coarse thermal & power-save classification for adaptive scheduling (virtual display FPS cap,
 * background polling backoff, heavy decode throttling) while keeping 100% visual fidelity at
 * [ThermalTier.NOMINAL].
 */
enum class ThermalTier {
    /** Normal operating temperature and not in Power Save mode: full 120fps and visual fidelity. */
    NOMINAL,

    /** Moderate thermal headroom pressure or system Power Save mode enabled. */
    ELEVATED,

    /** Severe or higher thermal throttling: aggressively shed non-essential background/capture work. */
    CRITICAL,
}

data class ThermalPowerState(
    val thermalStatus: Int = PowerManager.THERMAL_STATUS_NONE,
    val isPowerSaveMode: Boolean = false,
    val tier: ThermalTier = ThermalTier.NOMINAL,
) {
    /** Suggested virtual display capture frame-rate cap for Wave 2 consumers. */
    val virtualDisplayFpsCap: Int
        get() = when (tier) {
            ThermalTier.NOMINAL -> 30
            ThermalTier.ELEVATED -> 15
            ThermalTier.CRITICAL -> 8
        }

    /** Suggested polling backoff multiplier for background sync/heartbeat loops. */
    val backgroundPollBackoffMultiplier: Int
        get() = when (tier) {
            ThermalTier.NOMINAL -> 1
            ThermalTier.ELEVATED -> 2
            ThermalTier.CRITICAL -> 4
        }

    val isFullPerformance: Boolean
        get() = tier == ThermalTier.NOMINAL
}

internal fun classifyThermalTier(
    thermalStatus: Int,
    isPowerSaveMode: Boolean,
): ThermalTier = when {
    thermalStatus >= PowerManager.THERMAL_STATUS_SEVERE -> ThermalTier.CRITICAL
    thermalStatus >= PowerManager.THERMAL_STATUS_MODERATE || isPowerSaveMode -> ThermalTier.ELEVATED
    else -> ThermalTier.NOMINAL
}

/**
 * Lightweight observer of Android [PowerManager] thermal status (API 29+) and Power Save mode.
 * Emits a [StateFlow] of [ThermalPowerState] without polling.
 */
class ThermalPowerAdvisor(context: Context) {
    private val appContext = context.applicationContext
    private val powerManager = appContext.getSystemService(Context.POWER_SERVICE) as? PowerManager
    private val released = AtomicBoolean(false)

    private val _state = MutableStateFlow(readCurrentState())
    val state: StateFlow<ThermalPowerState> = _state.asStateFlow()

    private val thermalListener: PowerManager.OnThermalStatusChangedListener? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            PowerManager.OnThermalStatusChangedListener { status ->
                publishState(
                    thermalStatus = status,
                    isPowerSaveMode = powerManager?.isPowerSaveMode == true,
                )
            }
        } else {
            null
        }

    private val powerSaveReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == PowerManager.ACTION_POWER_SAVE_MODE_CHANGED) {
                refresh()
            }
        }
    }

    init {
        val listener = thermalListener
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && listener != null) {
            runCatching {
                powerManager?.addThermalStatusListener(listener)
            }
        }
        runCatching {
            ContextCompat.registerReceiver(
                appContext,
                powerSaveReceiver,
                IntentFilter(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED),
                ContextCompat.RECEIVER_NOT_EXPORTED,
            )
        }
    }

    fun refresh() {
        if (released.get()) return
        val next = readCurrentState()
        if (_state.value != next) {
            _state.value = next
        }
    }

    fun release() {
        if (!released.compareAndSet(false, true)) return
        val listener = thermalListener
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && listener != null) {
            runCatching {
                powerManager?.removeThermalStatusListener(listener)
            }
        }
        runCatching {
            appContext.unregisterReceiver(powerSaveReceiver)
        }
    }

    private fun readCurrentState(): ThermalPowerState {
        val status = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            runCatching { powerManager?.currentThermalStatus ?: PowerManager.THERMAL_STATUS_NONE }
                .getOrDefault(PowerManager.THERMAL_STATUS_NONE)
        } else {
            PowerManager.THERMAL_STATUS_NONE
        }
        val powerSave = runCatching { powerManager?.isPowerSaveMode == true }.getOrDefault(false)
        return ThermalPowerState(
            thermalStatus = status,
            isPowerSaveMode = powerSave,
            tier = classifyThermalTier(status, powerSave),
        )
    }

    private fun publishState(thermalStatus: Int, isPowerSaveMode: Boolean) {
        if (released.get()) return
        val next = ThermalPowerState(
            thermalStatus = thermalStatus,
            isPowerSaveMode = isPowerSaveMode,
            tier = classifyThermalTier(thermalStatus, isPowerSaveMode),
        )
        if (_state.value != next) {
            _state.value = next
        }
    }
}
