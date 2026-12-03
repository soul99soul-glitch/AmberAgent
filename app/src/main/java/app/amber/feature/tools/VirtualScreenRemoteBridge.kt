package app.amber.feature.tools

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import app.amber.agent.BuildConfig
import app.amber.ai.ui.UIMessagePart
import app.amber.core.automation.getActiveAccessibilityController
import app.amber.core.automation.display.VirtualDisplayCompatibility
import app.amber.core.automation.display.VirtualDisplayProbeStore
import app.amber.core.automation.display.VirtualDisplayRunRegistry
import app.amber.core.automation.display.VirtualDisplayRunControlState
import app.amber.core.automation.display.VirtualDisplayScreenRecorder
import app.amber.core.automation.display.isPhoneUseVirtualDisplayEnabled
import app.amber.core.automation.display.isPhoneUseVirtualDisplayScreenOffEnabled
import app.amber.core.settings.prefs.SettingsAggregator
import app.amber.core.jev.ScreenshotAttempt
import java.io.ByteArrayOutputStream
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put

data class VirtualScreenScreenshotData(
    val runId: String,
    val packageName: String,
    val width: Int,
    val height: Int,
    val jpegBytes: ByteArray,
    val mimeType: String = "image/jpeg",
    val filename: String = "virtual-screen.jpg",
)

data class VirtualScreenRecordingData(
    val runId: String,
    val packageName: String,
    val videoFile: java.io.File,
    val posterJpegBytes: ByteArray?,
    val durationMs: Long,
    val sizeBytes: Long,
    val width: Int,
    val height: Int,
    val mimeType: String = "video/mp4",
    val filename: String = "virtual-screen.mp4",
)

sealed interface VirtualScreenRemoteResult {
    data class Screenshot(val data: VirtualScreenScreenshotData) : VirtualScreenRemoteResult
    data class Recording(val data: VirtualScreenRecordingData) : VirtualScreenRemoteResult
    data class JsonOutcome(
        val status: String,
        val payload: JsonObject,
        val screenshot: VirtualScreenScreenshotData? = null,
    ) : VirtualScreenRemoteResult
}

/**
 * Narrow bridge exposing existing Android virtual-screen capture and bounded execution
 * capabilities to `AndroidDeviceToolExecutor` without leaking internal display registries.
 */
class VirtualScreenRemoteBridge(
    private val context: Context,
    private val screenAutomationTools: ScreenAutomationTools,
    private val settingsStore: SettingsAggregator?,
    private val probeStore: VirtualDisplayProbeStore?,
) {
    fun readinessSummary(): JsonObject {
        val accessibility = getActiveAccessibilityController() != null
        val allowed = BuildConfig.PHONE_USE_VIRTUAL_DISPLAY_ALLOWED
        val enabled = isPhoneUseVirtualDisplayEnabled(context)
        val screenOff = isPhoneUseVirtualDisplayScreenOffEnabled(context)
        val compat = probeStore?.compatibility() ?: VirtualDisplayCompatibility.UNSUPPORTED
        val activeRuns = VirtualDisplayRunRegistry.activeRuns.value
        val allowedPackages = settingsStore?.settingsFlow?.value?.agentRuntime?.screenAutomation?.allowedPackages.orEmpty()
        return buildJsonObject {
            put("accessibilityEnabled", accessibility)
            put("virtualDisplayAllowed", allowed)
            put("virtualDisplayEnabled", enabled)
            put("virtualDisplayCompatibility", compat.name.lowercase())
            put("screenOffEnabled", screenOff)
            put(
                "virtualDisplayReady",
                accessibility && allowed && enabled && compat == VirtualDisplayCompatibility.VERIFIED,
            )
            put("activeRunCount", activeRuns.size)
            activeRuns.values.firstOrNull()?.let { first ->
                put("activeRunId", first.runId)
                put("activePackage", first.packageName)
            }
            put("allowedPackageCount", allowedPackages.size)
        }
    }

    private var parkedRemoteRunId: String? = null

    suspend fun captureScreenshot(
        runId: String?,
        displayId: Int?,
        timeoutMs: Long,
    ): VirtualScreenRemoteResult {
        val active = VirtualDisplayRunRegistry.activeRuns.value.values.firstOrNull { run ->
            (runId.isNullOrBlank() || run.runId == runId) && (displayId == null || run.session.displayId == displayId)
        } ?: return failure("error", "no_matching_virtual_screen")

        val denied = readinessFailure()
        if (denied != null) return denied
        if (active.packageName !in allowedPackages()) return failure("denied", "package_not_in_allowlist")
        if (active.controlState.value != VirtualDisplayRunControlState.RUNNING) {
            return failure("denied", "virtual_screen_paused")
        }
        return withTimeoutOrNull(timeoutMs.coerceIn(1L, 20_000L)) {
            when (val shot = screenAutomationTools.captureVirtualFrame(active.session)) {
                is ScreenshotAttempt.Skipped -> failure("error", shot.reason)
                is ScreenshotAttempt.Attached -> {
                    if (active.controlState.value != VirtualDisplayRunControlState.RUNNING ||
                        VirtualDisplayRunRegistry.get(active.runId) !== active || active.packageName !in allowedPackages()
                    ) {
                        failure("denied", "virtual_screen_ended_or_paused")
                    } else {
                        VirtualScreenRemoteResult.Screenshot(
                            VirtualScreenScreenshotData(
                                runId = active.runId,
                                packageName = active.packageName,
                                width = requireNotNull(shot.asset.widthPx),
                                height = requireNotNull(shot.asset.heightPx),
                                jpegBytes = shot.asset.data,
                            ),
                        )
                    }
                }
            }
        } ?: failure("error", "virtual_screen_capture_timeout")
    }

    suspend fun recordScreen(
        runId: String?,
        displayId: Int?,
        seconds: Int,
        timeoutMs: Long,
    ): VirtualScreenRemoteResult {
        val active = VirtualDisplayRunRegistry.activeRuns.value.values.firstOrNull { run ->
            (runId.isNullOrBlank() || run.runId == runId) && (displayId == null || run.session.displayId == displayId)
        } ?: return failure("error", "no_matching_virtual_screen")

        val denied = readinessFailure()
        if (denied != null) return denied
        if (active.packageName !in allowedPackages()) return failure("denied", "package_not_in_allowlist")
        if (active.controlState.value != VirtualDisplayRunControlState.RUNNING) {
            return failure("denied", "virtual_screen_paused")
        }
        val frameSource = active.frameSource ?: return failure("error", "virtual_screen_frame_source_unavailable")
        val clampedSeconds = seconds.coerceIn(
            app.amber.feature.macgateway.DeviceToolContract.MIN_SCREEN_RECORD_SECONDS,
            app.amber.feature.macgateway.DeviceToolContract.MAX_SCREEN_RECORD_SECONDS,
        )
        val outDir = java.io.File(context.cacheDir, "virtual_screen_recordings").apply { mkdirs() }
        val outFile = java.io.File(outDir, "vd-rec-${UUID.randomUUID()}.mp4")
        val recordTimeout = maxOf(timeoutMs, (clampedSeconds + 8) * 1_000L).coerceAtMost(45_000L)
        return try {
            val recorded = withTimeoutOrNull(recordTimeout) {
                VirtualDisplayScreenRecorder.record(
                    frameSource = frameSource,
                    outputFile = outFile,
                    requestedSeconds = clampedSeconds,
                    isStillActive = {
                        !frameSource.isClosed &&
                            active.controlState.value == VirtualDisplayRunControlState.RUNNING &&
                            VirtualDisplayRunRegistry.get(active.runId) === active
                    },
                )
            }
            if (recorded == null) {
                runCatching { outFile.delete() }
                failure("error", "virtual_screen_record_timeout")
            } else {
                VirtualScreenRemoteResult.Recording(
                    VirtualScreenRecordingData(
                        runId = active.runId,
                        packageName = active.packageName,
                        videoFile = recorded.videoFile,
                        posterJpegBytes = recorded.posterJpegBytes,
                        durationMs = recorded.durationMs,
                        sizeBytes = recorded.sizeBytes,
                        width = recorded.width,
                        height = recorded.height,
                        filename = "virtual-screen-${active.runId.take(8)}.mp4",
                    ),
                )
            }
        } catch (cancelled: CancellationException) {
            runCatching { outFile.delete() }
            throw cancelled
        } catch (_: Exception) {
            runCatching { outFile.delete() }
            failure("error", "virtual_screen_record_failed")
        }
    }

    suspend fun runVirtualScreenTask(
        args: JsonObject,
        timeoutMs: Long,
    ): VirtualScreenRemoteResult {
        val action = args.string("action")?.lowercase().orEmpty()
        if (action == "status") {
            return VirtualScreenRemoteResult.JsonOutcome("ok", buildJsonObject { put("readiness", readinessSummary()) })
        }
        if (action == "stop") {
            val requested = args.string("runId") ?: args.string("run_id")
            val parked = parkedRemoteRunId
            if (requested != null && requested != parked) return failure("denied", "not_remote_screen_run")
            val wasActive = parked != null && SharedScreenDisplays.get(parked) != null
            closeRemoteScreen()
            return VirtualScreenRemoteResult.JsonOutcome("ok", buildJsonObject { put("stopped", wasActive) })
        }
        readinessFailure()?.let { return it }
        if (action !in setOf("", "run", "open")) return failure("error", "unknown_virtual_screen_action")
        val allowedPackages = allowedPackages()
        val packageName = args.string("appPackage") ?: args.string("packageName") ?:
            args.string("package_name") ?: allowedPackages.singleOrNull()
            ?: return failure("error", "package_name_required")
        if (packageName !in allowedPackages) return failure("denied", "package_not_in_allowlist")
        if (SharedScreenDisplays.get(parkedRemoteRunId) != null) return failure("error", "device_busy")
        closeRemoteScreen()

        val goal = args.string("instruction") ?: args.string("prompt") ?: args.string("task") ?: args.string("goal")
        val openOnly = action == "open" || (action.isEmpty() && goal == null)
        if (!openOnly && goal == null) return failure("error", "missing_instruction")
        if (!openOnly && (goal?.length ?: 0) > 1_000) return failure("error", "instruction_too_long")
        val runId = "remote-vd-${UUID.randomUUID()}"
        val budget = timeoutMs.coerceIn(1L, 45_000L)
        val closeAfter = args.flag("closeAfter") ?: args.flag("close_after") ?: false
        val captureAfter = args.flag("captureScreenshot") ?: args.flag("capture_screenshot") ?: true
        var keepOpen = false
        try {
            val toolName = if (openOnly) "screen_open_app" else "screen_run_goal"
            val tool = screenAutomationTools.getTools(runId = runId).firstOrNull { it.name == toolName }
                ?: return failure("unsupported", "virtual_screen_tool_unavailable")
            val result = withTimeoutOrNull(budget) {
                val output = tool.execute(buildJsonObject {
                    put("package_name", packageName)
                    put("display_mode", "virtual")
                    args.flag("screenOff")?.let { put("screen_off", it) }
                    if (!openOnly) {
                        put("goal", goal)
                        (args.int("maxSteps") ?: args.int("max_steps"))?.let { put("max_steps", it.coerceIn(1, 20)) }
                        put("max_duration_ms", budget)
                    }
                })
                val payload = try {
                    val text = output.filterIsInstance<UIMessagePart.Text>().firstOrNull()?.text.orEmpty()
                    Json.parseToJsonElement(text).jsonObject
                } catch (_: IllegalArgumentException) {
                    return@withTimeoutOrNull failure("error", "invalid_virtual_screen_result")
                }
                val status = when (payload.string("status")) {
                    "opened", "completed" -> "ok"
                    "no_scope", "approval_required", "needs_user_action" -> "denied"
                    "handback" -> if (payload.string("reason") == "step_approval_required") "denied" else "error"
                    "display_unavailable" -> when (payload.string("reason")) {
                        "virtual_display_setting_disabled", "virtual_display_disabled", "accessibility_disabled" -> "denied"
                        else -> "unsupported"
                    }
                    "disabled", "unavailable" -> "unsupported"
                    else -> "error"
                }
                val screenshot = if (captureAfter && openOnly && status == "ok") {
                    (captureScreenshot(runId, null, minOf(budget, 8_000L)) as? VirtualScreenRemoteResult.Screenshot)?.data
                } else null
                VirtualScreenRemoteResult.JsonOutcome(
                    status,
                    buildJsonObject {
                        put("runId", runId)
                        put("packageName", packageName)
                        put("outcome", payload)
                    },
                    screenshot,
                )
            } ?: return failure("error", "virtual_screen_run_timeout")

            if (result.status == "ok" && !closeAfter && SharedScreenDisplays.get(runId) != null) {
                parkedRemoteRunId = runId
                keepOpen = true
            }
            return result
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: SecurityException) {
            return failure("denied", "virtual_screen_access_denied")
        } catch (_: Exception) {
            return failure("error", "virtual_screen_run_failed")
        } finally {
            if (!keepOpen) withContext(NonCancellable) {
                SharedScreenDisplays.finish(runId, "remote_device_tool_finished")
            }
        }
    }

    suspend fun closeRemoteScreen() {
        val id = parkedRemoteRunId ?: return
        parkedRemoteRunId = null
        SharedScreenDisplays.finish(id, "remote_device_tool_finished")
    }

    private fun readinessFailure(): VirtualScreenRemoteResult.JsonOutcome? {
        if (!BuildConfig.PHONE_USE_VIRTUAL_DISPLAY_ALLOWED) return failure("unsupported", "virtual_display_unavailable")
        if (!isPhoneUseVirtualDisplayEnabled(context) || getActiveAccessibilityController() == null) {
            return failure("denied", "virtual_display_permission_required")
        }
        if (probeStore?.compatibility() != VirtualDisplayCompatibility.VERIFIED) {
            return failure("unsupported", "virtual_display_not_verified")
        }
        return null
    }

    private fun allowedPackages(): List<String> =
        settingsStore?.settingsFlow?.value?.agentRuntime?.screenAutomation?.allowedPackages.orEmpty()

    private fun failure(status: String, reason: String) =
        VirtualScreenRemoteResult.JsonOutcome(status, buildJsonObject {
            put("available", false)
            put("reason", reason)
        })

    private fun JsonObject.string(key: String): String? =
        (get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim()?.takeIf { it.isNotEmpty() }

    private fun JsonObject.flag(key: String): Boolean? =
        (get(key) as? JsonPrimitive)?.contentOrNull?.toBooleanStrictOrNull()

    private fun JsonObject.int(key: String): Int? = (get(key) as? JsonPrimitive)?.intOrNull

    companion object {
        fun encodeScaledJpeg(
            rawBytes: ByteArray,
            maxEdgePx: Int,
            quality: Int = 78,
        ): Triple<ByteArray, Int, Int>? {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(rawBytes, 0, rawBytes.size, bounds)
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
            val sample = MediaBridgeTools.computeInSampleSize(bounds.outWidth, bounds.outHeight, maxEdgePx)
            val decoded = BitmapFactory.decodeByteArray(
                rawBytes,
                0,
                rawBytes.size,
                BitmapFactory.Options().apply { inSampleSize = sample },
            ) ?: return null
            return try {
                val longest = maxOf(decoded.width, decoded.height)
                val target = if (longest > maxEdgePx) {
                    val scale = maxEdgePx.toFloat() / longest.toFloat()
                    Bitmap.createScaledBitmap(
                        decoded,
                        (decoded.width * scale).toInt().coerceAtLeast(1),
                        (decoded.height * scale).toInt().coerceAtLeast(1),
                        true,
                    )
                } else {
                    decoded
                }
                try {
                    val out = ByteArrayOutputStream()
                    if (!target.compress(Bitmap.CompressFormat.JPEG, quality, out)) return null
                    Triple(out.toByteArray(), target.width, target.height)
                } finally {
                    if (target !== decoded) target.recycle()
                }
            } finally {
                decoded.recycle()
            }
        }
    }
}
