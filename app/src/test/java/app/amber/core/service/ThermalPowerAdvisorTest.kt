package app.amber.core.service

import android.os.PowerManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ThermalPowerAdvisorTest {

    @Test
    fun `nominal temperature without power save stays full performance`() {
        assertEquals(
            ThermalTier.NOMINAL,
            classifyThermalTier(PowerManager.THERMAL_STATUS_NONE, isPowerSaveMode = false),
        )
        assertEquals(
            ThermalTier.NOMINAL,
            classifyThermalTier(PowerManager.THERMAL_STATUS_LIGHT, isPowerSaveMode = false),
        )
        val state = ThermalPowerState(
            thermalStatus = PowerManager.THERMAL_STATUS_NONE,
            isPowerSaveMode = false,
            tier = ThermalTier.NOMINAL,
        )
        assertTrue(state.isFullPerformance)
        assertEquals(30, state.virtualDisplayFpsCap)
        assertEquals(1, state.backgroundPollBackoffMultiplier)
    }

    @Test
    fun `moderate thermal or power save mode elevates tier`() {
        assertEquals(
            ThermalTier.ELEVATED,
            classifyThermalTier(PowerManager.THERMAL_STATUS_MODERATE, isPowerSaveMode = false),
        )
        assertEquals(
            ThermalTier.ELEVATED,
            classifyThermalTier(PowerManager.THERMAL_STATUS_NONE, isPowerSaveMode = true),
        )
        val state = ThermalPowerState(tier = ThermalTier.ELEVATED)
        assertFalse(state.isFullPerformance)
        assertEquals(15, state.virtualDisplayFpsCap)
        assertEquals(2, state.backgroundPollBackoffMultiplier)
    }

    @Test
    fun `severe or higher thermal enters critical tier`() {
        assertEquals(
            ThermalTier.CRITICAL,
            classifyThermalTier(PowerManager.THERMAL_STATUS_SEVERE, isPowerSaveMode = false),
        )
        assertEquals(
            ThermalTier.CRITICAL,
            classifyThermalTier(PowerManager.THERMAL_STATUS_CRITICAL, isPowerSaveMode = true),
        )
        val state = ThermalPowerState(tier = ThermalTier.CRITICAL)
        assertFalse(state.isFullPerformance)
        assertEquals(8, state.virtualDisplayFpsCap)
        assertEquals(4, state.backgroundPollBackoffMultiplier)
    }
}
