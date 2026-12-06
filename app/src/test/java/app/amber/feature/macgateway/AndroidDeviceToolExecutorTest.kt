package app.amber.feature.macgateway

import app.amber.core.service.describeToolActivityNaturally
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AndroidDeviceToolExecutorTest {

    @Test
    fun remoteWakeIsOffByDefaultNotAnnouncedAndDeniedOnInvoke() = runBlocking {
        val defaultConsent = DeviceToolConsentState(enabled = true)
        assertFalse(defaultConsent.remoteWake)
        assertEquals(false, defaultConsent.toConsentMap()[DeviceToolContract.CONSENT_REMOTE_WAKE])
        assertFalse(DeviceToolContract.TOOL_DEVICE_WAKE in defaultConsent.announcedTools())

        val delegate = RecordingWakeDelegate(
            keyguardLocked = true,
            keyguardSecure = false,
            deviceLocked = false,
        )
        val executor = AndroidDeviceToolExecutor(
            consentProvider = { defaultConsent },
            delegate = delegate,
            isForegroundProvider = { false },
        )

        val caps = executor.buildCapabilitiesRequest("2.6.8")
        assertFalse(DeviceToolContract.TOOL_DEVICE_WAKE in caps.tools)
        assertEquals(false, caps.consent[DeviceToolContract.CONSENT_REMOTE_WAKE])

        val statusResult = executor.execute(DeviceCallPollItem("status-1", DeviceToolContract.TOOL_DEVICE_STATUS))
        assertEquals(DeviceToolContract.STATUS_OK, statusResult.status)
        val statusObj = statusResult.result.jsonObject
        assertFalse(statusObj["keyguardSecure"]!!.jsonPrimitive.boolean)
        assertFalse(statusObj["canRemoteWake"]!!.jsonPrimitive.boolean)

        val wakeResult = executor.execute(DeviceCallPollItem("wake-1", DeviceToolContract.TOOL_DEVICE_WAKE))
        assertEquals(DeviceToolContract.STATUS_DENIED, wakeResult.status)
        assertEquals("consent_denied", wakeResult.result.jsonObject["error"]?.jsonPrimitive?.content)
        assertEquals(0, delegate.wakeCalls.size)
    }

    @Test
    fun remoteWakeEnabledAnnouncesToolSpecAndDeviceStatusReportsCanRemoteWake() = runBlocking {
        val consent = DeviceToolConsentState(enabled = true, deviceStatus = true, remoteWake = true)
        val delegate = RecordingWakeDelegate(
            keyguardLocked = true,
            keyguardSecure = false,
            deviceLocked = false,
        )
        val executor = AndroidDeviceToolExecutor(
            consentProvider = { consent },
            delegate = delegate,
            isForegroundProvider = { false },
        )

        val caps = executor.buildCapabilitiesRequest("2.6.8")
        assertTrue(DeviceToolContract.TOOL_DEVICE_WAKE in caps.tools)
        assertEquals(true, caps.consent[DeviceToolContract.CONSENT_REMOTE_WAKE])
        val wakeSpec = caps.toolSpecs.orEmpty().firstOrNull { it.name == DeviceToolContract.TOOL_DEVICE_WAKE }
        assertNotNull(wakeSpec)
        assertTrue(wakeSpec!!.description.contains("canRemoteWake=true"))

        val statusResult = executor.execute(DeviceCallPollItem("status-2", DeviceToolContract.TOOL_DEVICE_STATUS))
        assertEquals(DeviceToolContract.STATUS_OK, statusResult.status)
        val statusObj = statusResult.result.jsonObject
        assertFalse(statusObj["keyguardSecure"]!!.jsonPrimitive.boolean)
        assertTrue(statusObj["keyguardLocked"]!!.jsonPrimitive.boolean)
        assertTrue(statusObj["canRemoteWake"]!!.jsonPrimitive.boolean)
    }

    @Test
    fun secureKeyguardOrLockedDeviceHardRejectsDeviceWakeWithoutCallingDelegate() = runBlocking {
        val consent = DeviceToolConsentState(enabled = true, deviceStatus = true, remoteWake = true)

        // Case 1: isKeyguardSecure == true
        val secureDelegate = RecordingWakeDelegate(
            keyguardLocked = true,
            keyguardSecure = true,
            deviceLocked = false,
        )
        val secureExecutor = AndroidDeviceToolExecutor(
            consentProvider = { consent },
            delegate = secureDelegate,
            isForegroundProvider = { false },
        )
        val secureStatus = secureExecutor.execute(DeviceCallPollItem("s-sec", DeviceToolContract.TOOL_DEVICE_STATUS))
        assertTrue(secureStatus.result.jsonObject["keyguardSecure"]!!.jsonPrimitive.boolean)
        assertFalse(secureStatus.result.jsonObject["canRemoteWake"]!!.jsonPrimitive.boolean)

        val secureWake = secureExecutor.execute(DeviceCallPollItem("w-sec", DeviceToolContract.TOOL_DEVICE_WAKE))
        assertEquals(DeviceToolContract.STATUS_DENIED, secureWake.status)
        assertEquals("secure_lock_not_supported", secureWake.result.jsonObject["error"]?.jsonPrimitive?.content)
        assertTrue(secureWake.result.jsonObject["keyguardSecure"]!!.jsonPrimitive.boolean)
        assertFalse(secureWake.result.jsonObject["deviceLocked"]!!.jsonPrimitive.boolean)
        assertEquals(0, secureDelegate.wakeCalls.size)

        // Case 2: isDeviceLocked == true
        val lockedDelegate = RecordingWakeDelegate(
            keyguardLocked = true,
            keyguardSecure = false,
            deviceLocked = true,
        )
        val lockedExecutor = AndroidDeviceToolExecutor(
            consentProvider = { consent },
            delegate = lockedDelegate,
            isForegroundProvider = { false },
        )
        val lockedStatus = lockedExecutor.execute(DeviceCallPollItem("s-lock", DeviceToolContract.TOOL_DEVICE_STATUS))
        assertFalse(lockedStatus.result.jsonObject["canRemoteWake"]!!.jsonPrimitive.boolean)

        val lockedWake = lockedExecutor.execute(DeviceCallPollItem("w-lock", DeviceToolContract.TOOL_DEVICE_WAKE))
        assertEquals(DeviceToolContract.STATUS_DENIED, lockedWake.status)
        assertEquals("secure_lock_not_supported", lockedWake.result.jsonObject["error"]?.jsonPrimitive?.content)
        assertFalse(lockedWake.result.jsonObject["keyguardSecure"]!!.jsonPrimitive.boolean)
        assertTrue(lockedWake.result.jsonObject["deviceLocked"]!!.jsonPrimitive.boolean)
        assertEquals(0, lockedDelegate.wakeCalls.size)
    }

    @Test
    fun nonSecureKeyguardLockedDelegatesWakeDeviceWithDefaultAndExplicitBringToForeground() = runBlocking {
        val consent = DeviceToolConsentState(enabled = true, deviceStatus = true, remoteWake = true)
        val delegate = RecordingWakeDelegate(
            keyguardLocked = true,
            keyguardSecure = false,
            deviceLocked = false,
        )
        val executor = AndroidDeviceToolExecutor(
            consentProvider = { consent },
            delegate = delegate,
            isForegroundProvider = { false },
        )

        // Default bringToForeground = true
        val defaultWake = executor.execute(DeviceCallPollItem("w-default", DeviceToolContract.TOOL_DEVICE_WAKE))
        assertEquals(DeviceToolContract.STATUS_OK, defaultWake.status)
        val defaultObj = defaultWake.result.jsonObject
        assertTrue(defaultObj["woken"]!!.jsonPrimitive.boolean)
        assertTrue(defaultObj["unlocked"]!!.jsonPrimitive.boolean)
        assertFalse(defaultObj["keyguardLocked"]!!.jsonPrimitive.boolean)
        assertFalse(defaultObj["keyguardSecure"]!!.jsonPrimitive.boolean)
        assertFalse(defaultObj["deviceLocked"]!!.jsonPrimitive.boolean)
        assertTrue(defaultObj["foreground"]!!.jsonPrimitive.boolean)
        assertEquals(WakeUnlockCoordinator.METHOD_REQUEST_DISMISS_KEYGUARD, defaultObj["method"]?.jsonPrimitive?.content)

        // Explicit bringToForeground = false
        val bgWake = executor.execute(
            DeviceCallPollItem(
                callId = "w-bg",
                tool = DeviceToolContract.TOOL_DEVICE_WAKE,
                args = buildJsonObject { put("bringToForeground", false) },
            ),
        )
        assertEquals(DeviceToolContract.STATUS_OK, bgWake.status)
        assertFalse(bgWake.result.jsonObject["foreground"]!!.jsonPrimitive.boolean)

        assertEquals(listOf(true to false, false to false), delegate.wakeCalls)
    }

    @Test
    fun naturalToolActivityPhraseDescribesDeviceWakeNaturally() {
        assertEquals("正在唤醒目标设备…", describeToolActivityNaturally("device_wake"))
        assertEquals(
            "在 Find X9 Ultra 上唤醒目标设备…",
            describeToolActivityNaturally(
                toolName = "device_call",
                arguments = buildJsonObject {
                    put("deviceName", "Find X9 Ultra")
                    put("tool", "device_wake")
                },
            ),
        )
    }

    private class RecordingWakeDelegate(
        private val keyguardLocked: Boolean,
        private val keyguardSecure: Boolean,
        private val deviceLocked: Boolean,
    ) : AndroidDeviceToolDelegate {
        val wakeCalls = mutableListOf<Pair<Boolean, Boolean>>()

        override suspend fun readDeviceStatus(isForeground: Boolean): JsonObject = buildJsonObject {
            put("platform", DeviceToolContract.PLATFORM_ANDROID)
            put("deviceLocked", deviceLocked)
            put("keyguardLocked", keyguardLocked)
            put("keyguardSecure", keyguardSecure)
            put("foreground", isForeground)
        }

        override suspend fun wakeDevice(
            bringToForeground: Boolean,
            isForeground: Boolean,
        ): DeviceToolExecutionOutcome {
            wakeCalls += bringToForeground to isForeground
            return wakeSuccessOutcome(
                foreground = bringToForeground || isForeground,
                method = WakeUnlockCoordinator.METHOD_REQUEST_DISMISS_KEYGUARD,
            )
        }

        override suspend fun readClipboard(isForeground: Boolean, maxChars: Int) =
            DeviceToolExecutionOutcome(DeviceToolContract.STATUS_OK, JsonObject(emptyMap()))

        override suspend fun writeClipboard(text: String) =
            DeviceToolExecutionOutcome(DeviceToolContract.STATUS_OK, JsonObject(emptyMap()))

        override suspend fun searchMedia(type: String, query: String, limit: Int, screenshotsOnly: Boolean) =
            DeviceToolExecutionOutcome(DeviceToolContract.STATUS_OK, JsonObject(emptyMap()))

        override suspend fun readMedia(
            path: String,
            maxEdgePx: Int,
            uploadToRelay: Boolean,
            relayUploader: (suspend (RelayItemCreateRequest) -> RelayItemMeta)?,
        ) = DeviceToolExecutionOutcome(DeviceToolContract.STATUS_OK, JsonObject(emptyMap()))

        override suspend fun virtualScreenScreenshot(
            runId: String?,
            displayId: Int?,
            maxEdgePx: Int,
            timeoutMs: Long,
            relayUploader: (suspend (RelayItemCreateRequest) -> RelayItemMeta)?,
        ) = DeviceToolExecutionOutcome(DeviceToolContract.STATUS_OK, JsonObject(emptyMap()))

        override suspend fun virtualScreenRun(
            args: JsonObject,
            timeoutMs: Long,
            relayUploader: (suspend (RelayItemCreateRequest) -> RelayItemMeta)?,
        ) = DeviceToolExecutionOutcome(DeviceToolContract.STATUS_OK, JsonObject(emptyMap()))
    }
}
