package app.amber.feature.tools

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import app.amber.agent.BuildConfig
import app.amber.ai.core.Tool
import app.amber.ai.ui.UIMessagePart
import app.amber.core.automation.RemoteScreenFastPathHints
import app.amber.core.automation.getActiveAccessibilityController
import app.amber.core.automation.display.ActiveVirtualDisplayRun
import app.amber.core.automation.display.AmberDisplayUserService
import app.amber.core.automation.display.VirtualDisplayAccessibilityController
import app.amber.core.automation.display.VirtualDisplayCompatibility
import app.amber.core.automation.display.VirtualDisplayProbeStore
import app.amber.core.automation.display.VirtualDisplayRunRegistry
import app.amber.core.automation.display.VirtualDisplayRunControlState
import app.amber.core.automation.display.VirtualDisplayScreenRecorder
import app.amber.core.automation.display.VirtualDisplaySession
import app.amber.core.automation.display.VirtualDisplaySessionState
import app.amber.core.automation.display.isPhoneUseVirtualDisplayEnabled
import app.amber.core.automation.display.isPhoneUseVirtualDisplayScreenOffEnabled
import app.amber.core.settings.prefs.SettingsAggregator
import app.amber.core.jev.ScreenshotAttempt
import app.amber.feature.macgateway.DeviceToolContract
import java.io.ByteArrayOutputStream
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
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
class VirtualScreenRemoteBridge internal constructor(
    private val context: Context?,
    private val toolsProvider: (runId: String) -> List<Tool>,
    private val screenshotCapturer: suspend (ActiveVirtualDisplayRun) -> ScreenshotAttempt,
    private val isOperationActiveProvider: () -> Boolean,
    private val hasJevPhoneConfigurationProvider: () -> Boolean,
    private val withScreenLockProvider: suspend (suspend () -> VirtualScreenRemoteResult) -> Pair<Boolean, VirtualScreenRemoteResult?>,
    private val accessibilityAvailableProvider: () -> Boolean,
    private val virtualDisplayAllowedProvider: () -> Boolean,
    private val virtualDisplayEnabledProvider: () -> Boolean,
    private val virtualDisplayScreenOffEnabledProvider: () -> Boolean,
    private val compatibilityProvider: () -> VirtualDisplayCompatibility,
    private val allowedPackagesProvider: () -> List<String>,
    private val postActionDelayMs: Long = DEFAULT_POST_ACTION_DELAY_MS,
) {
    constructor(
        context: Context,
        screenAutomationTools: ScreenAutomationTools,
        settingsStore: SettingsAggregator?,
        probeStore: VirtualDisplayProbeStore?,
    ) : this(
        context = context,
        toolsProvider = { runId -> screenAutomationTools.getTools(runId = runId) },
        screenshotCapturer = { active -> screenAutomationTools.captureVirtualFrame(active.session) },
        isOperationActiveProvider = { screenAutomationTools.isOperationActive() },
        hasJevPhoneConfigurationProvider = { screenAutomationTools.hasJevPhoneConfiguration() },
        withScreenLockProvider = { block -> screenAutomationTools.tryWithScreenLock(block) },
        accessibilityAvailableProvider = { getActiveAccessibilityController() != null },
        virtualDisplayAllowedProvider = { BuildConfig.PHONE_USE_VIRTUAL_DISPLAY_ALLOWED },
        virtualDisplayEnabledProvider = { isPhoneUseVirtualDisplayEnabled(context) },
        virtualDisplayScreenOffEnabledProvider = { isPhoneUseVirtualDisplayScreenOffEnabled(context) },
        compatibilityProvider = { probeStore?.compatibility() ?: VirtualDisplayCompatibility.UNSUPPORTED },
        allowedPackagesProvider = {
            settingsStore?.settingsFlow?.value?.agentRuntime?.screenAutomation?.allowedPackages.orEmpty()
        },
    )

    private val lastScreenshotSizes = ConcurrentHashMap<String, Pair<Int, Int>>()

    fun readinessSummary(): JsonObject {
        val accessibility = accessibilityAvailableProvider()
        val allowed = virtualDisplayAllowedProvider()
        val enabled = virtualDisplayEnabledProvider()
        val screenOff = virtualDisplayScreenOffEnabledProvider()
        val compat = compatibilityProvider()
        val activeRuns = VirtualDisplayRunRegistry.activeRuns.value
        val allowedPackages = allowedPackages()
        return buildJsonObject {
            put("accessibilityEnabled", accessibility)
            put("virtualDisplayAllowed", allowed)
            put("virtualDisplayEnabled", enabled)
            put("virtualDisplayCompatibility", compat.name.lowercase())
            put("screenOffEnabled", screenOff)
            put("jevEnabled", hasJevPhoneConfigurationProvider())
            put(
                "virtualDisplayReady",
                accessibility && allowed && enabled && compat == VirtualDisplayCompatibility.VERIFIED,
            )
            put("activeRunCount", activeRuns.size)
            activeRuns.values.firstOrNull()?.let { first ->
                put("activeRunId", first.runId)
                put("activePackage", first.packageName)
                val (coordW, coordH) = coordinateSpaceFor(first)
                put("coordinateSpace", coordinateSpaceJson(coordW, coordH))
            }
            put("allowedPackageCount", allowedPackages.size)
        }
    }

    @Volatile private var parkedRemoteRunId: String? = null
    private val remoteRunOwners = ConcurrentHashMap<String, app.amber.feature.macgateway.RemoteVirtualScreenOwnership>()

    val currentParkedRemoteRunId: String?
        get() = parkedRemoteRunId

    fun authorizeRemoteRun(
        domainKey: String,
        peerDeviceId: String,
        invocationId: String,
        runId: String,
    ) {
        if (domainKey.isBlank() || peerDeviceId.isBlank() || invocationId.isBlank()) return
        remoteRunOwners.compute(runId) { _, existing ->
            if (existing != null) {
                if (existing.domainKey != domainKey || existing.peerDeviceId != peerDeviceId) return@compute existing
                existing.copy(invocationIds = existing.invocationIds + invocationId)
            } else {
                app.amber.feature.macgateway.RemoteVirtualScreenOwnership(
                    domainKey = domainKey,
                    peerDeviceId = peerDeviceId,
                    runId = runId,
                    invocationIds = setOf(invocationId),
                )
            }
        }
    }

    fun isRemoteRunOwnedBy(
        domainKey: String,
        peerDeviceId: String,
        invocationId: String,
        runId: String,
    ): Boolean {
        val owner = remoteRunOwners[runId] ?: return false
        return owner.domainKey == domainKey &&
            owner.peerDeviceId == peerDeviceId &&
            invocationId in owner.invocationIds
    }

    fun isRemoteRunOwnedByPeer(
        domainKey: String,
        peerDeviceId: String,
        runId: String,
    ): Boolean {
        val owner = remoteRunOwners[runId] ?: return false
        return owner.domainKey == domainKey && owner.peerDeviceId == peerDeviceId
    }

    fun clearRemoteRunOwnership(runId: String) {
        remoteRunOwners.remove(runId)
    }

    internal fun recordScreenshotSize(runId: String, width: Int, height: Int) {
        if (runId.isBlank() || width <= 0 || height <= 0) return
        if (lastScreenshotSizes.size > 32) {
            val activeIds = VirtualDisplayRunRegistry.activeRuns.value.keys
            lastScreenshotSizes.keys.retainAll(activeIds)
        }
        lastScreenshotSizes[runId] = width to height
    }

    suspend fun captureScreenshot(
        runId: String?,
        displayId: Int?,
        timeoutMs: Long,
    ): VirtualScreenRemoteResult {
        val active = resolveTargetActiveRun(runId, displayId)
            ?: return failure("error", "no_matching_virtual_screen")

        val denied = readinessFailure()
        if (denied != null) return denied
        if (active.packageName !in allowedPackages()) return failure("denied", "package_not_in_allowlist")
        if (active.controlState.value != VirtualDisplayRunControlState.RUNNING) {
            return failure("denied", "virtual_screen_paused")
        }
        return withTimeoutOrNull(timeoutMs.coerceIn(1L, 20_000L)) {
            when (val shot = screenshotCapturer(active)) {
                is ScreenshotAttempt.Skipped -> failure("error", shot.reason)
                is ScreenshotAttempt.Attached -> {
                    if (active.controlState.value != VirtualDisplayRunControlState.RUNNING ||
                        VirtualDisplayRunRegistry.get(active.runId) !== active || active.packageName !in allowedPackages()
                    ) {
                        failure("denied", "virtual_screen_ended_or_paused")
                    } else {
                        val width = requireNotNull(shot.asset.widthPx)
                        val height = requireNotNull(shot.asset.heightPx)
                        recordScreenshotSize(active.runId, width, height)
                        VirtualScreenRemoteResult.Screenshot(
                            VirtualScreenScreenshotData(
                                runId = active.runId,
                                packageName = active.packageName,
                                width = width,
                                height = height,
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
        val active = resolveTargetActiveRun(runId, displayId)
            ?: return failure("error", "no_matching_virtual_screen")

        val denied = readinessFailure()
        if (denied != null) return denied
        if (active.packageName !in allowedPackages()) return failure("denied", "package_not_in_allowlist")
        if (active.controlState.value != VirtualDisplayRunControlState.RUNNING) {
            return failure("denied", "virtual_screen_paused")
        }
        val frameSource = active.frameSource ?: return failure("error", "virtual_screen_frame_source_unavailable")
        val clampedSeconds = seconds.coerceIn(
            DeviceToolContract.MIN_SCREEN_RECORD_SECONDS,
            DeviceToolContract.MAX_SCREEN_RECORD_SECONDS,
        )
        val cacheDir = context?.cacheDir ?: return failure("error", "virtual_screen_record_failed")
        val outDir = java.io.File(cacheDir, "virtual_screen_recordings").apply { mkdirs() }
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
        remoteOwner: Pair<String, String>? = null,
    ): VirtualScreenRemoteResult {
        val action = args.string("action")?.lowercase().orEmpty()
        if (action == "status") {
            return VirtualScreenRemoteResult.JsonOutcome("ok", buildJsonObject { put("readiness", readinessSummary()) })
        }
        if (action == "stop") {
            val requested = args.string("runId") ?: args.string("run_id")
            val parked = parkedRemoteRunId
            if (requested != null && requested != parked) return failure("denied", "not_remote_screen_run")
            if (remoteOwner != null) {
                if (requested == null) return failure("denied", "run_id_required")
                val owner = remoteRunOwners[requested]
                if (owner != null && (owner.domainKey != remoteOwner.first || owner.peerDeviceId != remoteOwner.second)) {
                    return failure("denied", "not_remote_screen_owner")
                }
            }
            val wasActive = parked != null && SharedScreenDisplays.get(parked) != null
            closeRemoteScreen()
            return VirtualScreenRemoteResult.JsonOutcome("ok", buildJsonObject { put("stopped", wasActive) })
        }
        if (action in CONTROL_ACTIONS) {
            return controlActiveVirtualScreen(action, args, timeoutMs)
        }
        readinessFailure()?.let { return it }
        if (action !in setOf("", "run", "open")) return failure("error", "unknown_virtual_screen_action")
        val allowedPackages = allowedPackages()
        val existingRun = resolveTargetActiveRun(
            runId = args.string("runId") ?: args.string("run_id"),
            displayId = args.int("displayId") ?: args.int("display_id"),
        )
        val packageName = args.string("appPackage") ?: args.string("packageName") ?:
            args.string("package_name") ?: allowedPackages.singleOrNull()
            ?: existingRun?.packageName?.takeIf { it in allowedPackages }
            ?: return failure("error", "package_name_required")
        if (packageName !in allowedPackages) return failure("denied", "package_not_in_allowlist")

        val goal = args.string("instruction") ?: args.string("prompt") ?: args.string("task") ?: args.string("goal")
        val openOnly = action == "open" || (action.isEmpty() && goal == null)
        if (!openOnly && goal == null) return failure("error", "missing_instruction")
        if (!openOnly && (goal?.length ?: 0) > 1_000) return failure("error", "instruction_too_long")

        val budget = timeoutMs.coerceIn(1L, 45_000L)
        val closeAfter = args.flag("closeAfter") ?: args.flag("close_after") ?: false
        val captureAfter = args.flag("captureScreenshot") ?: args.flag("capture_screenshot") ?: true

        if (openOnly) {
            val active = VirtualDisplayRunRegistry.activeRuns.value.values.firstOrNull { it.packageName == packageName }
                ?: existingRun
            if (active != null) {
                if (active.controlState.value != VirtualDisplayRunControlState.RUNNING) {
                    return failure("denied", "virtual_screen_paused")
                }
                if (active.packageName == packageName && isSessionHealthy(active.session)) {
                    SharedScreenDisplays.touch(active.runId)
                    val shot = if (captureAfter) {
                        (captureScreenshot(active.runId, active.session.displayId, minOf(budget, 8_000L))
                            as? VirtualScreenRemoteResult.Screenshot)?.data
                    } else null
                    val (coordW, coordH) = shot?.let { it.width to it.height } ?: coordinateSpaceFor(active)
                    return VirtualScreenRemoteResult.JsonOutcome(
                        status = "ok",
                        payload = buildJsonObject {
                            put("runId", active.runId)
                            put("packageName", active.packageName)
                            put("reused", true)
                            put("coordinateSpace", coordinateSpaceJson(coordW, coordH))
                            put("outcome", buildJsonObject {
                                put("status", "opened")
                                put("reused", true)
                                put("run_id", active.runId)
                                put("package_name", active.packageName)
                                put("display_mode", "virtual")
                                put("display_id", active.session.displayId)
                            })
                        },
                        screenshot = shot,
                    )
                }
                // Different package or unhealthy session: release only if idle and parked in SharedScreenDisplays.
                val releaseError = releaseIdleParkedRunOrBusy(active, "replaced_by_remote_open")
                if (releaseError != null) return releaseError
            }
        } else {
            if (!hasJevPhoneConfigurationProvider()) {
                return VirtualScreenRemoteResult.JsonOutcome(
                    status = "error",
                    payload = buildJsonObject {
                        put("available", false)
                        put("reason", "jev_not_enabled")
                        put("jevEnabled", false)
                        put(
                            "guidance",
                            "Autonomous goal runner (Jev) is not enabled on this Android device. Control the virtual screen step by step instead: take a screenshot, then use action=tap|swipe|type|key.",
                        )
                        existingRun?.takeIf { it.packageName in allowedPackages }?.let {
                            put("activeRunId", it.runId)
                            put("activePackage", it.packageName)
                        }
                    },
                )
            }
            val active = existingRun ?: VirtualDisplayRunRegistry.firstActiveRun()
            if (active != null) {
                if (active.controlState.value != VirtualDisplayRunControlState.RUNNING) {
                    return failure("denied", "virtual_screen_paused")
                }
                val releaseError = releaseIdleParkedRunOrBusy(active, "replaced_by_remote_run")
                if (releaseError != null) return releaseError
            }
        }

        if (SharedScreenDisplays.get(parkedRemoteRunId) != null) return failure("error", "device_busy")
        closeRemoteScreen()

        val runId = "remote-vd-${UUID.randomUUID()}"
        var keepOpen = false
        try {
            val toolName = if (openOnly) "screen_open_app" else "screen_run_goal"
            val tool = toolsProvider(runId).firstOrNull { it.name == toolName }
                ?: return failure("unsupported", "virtual_screen_tool_unavailable")
            val result = withTimeoutOrNull(budget) {
                val toolInput = buildJsonObject {
                    put("package_name", packageName)
                    put("display_mode", "virtual")
                    args.flag("screenOff")?.let { put("screen_off", it) }
                    if (!openOnly) {
                        put("goal", goal)
                        (args.int("maxSteps") ?: args.int("max_steps"))?.let { put("max_steps", it.coerceIn(1, 20)) }
                        put("max_duration_ms", budget)
                    }
                }
                val output = withContext(RemoteScreenFastPathHints.from(args)) { tool.execute(toolInput) }
                val payload = try {
                    val text = output.filterIsInstance<UIMessagePart.Text>().firstOrNull()?.text.orEmpty()
                    Json.parseToJsonElement(text).jsonObject
                } catch (_: IllegalArgumentException) {
                    return@withTimeoutOrNull failure("error", "invalid_virtual_screen_result")
                }
                val status = mapToolOutcomeStatus(payload)
                val activeAfter = VirtualDisplayRunRegistry.get(runId)
                val screenshot = if (captureAfter && status == "ok" && activeAfter != null) {
                    (captureScreenshot(runId, null, minOf(budget, 8_000L)) as? VirtualScreenRemoteResult.Screenshot)?.data
                } else null
                val coords = screenshot?.let { it.width to it.height } ?: activeAfter?.let(::coordinateSpaceFor)
                VirtualScreenRemoteResult.JsonOutcome(
                    status,
                    buildJsonObject {
                        put("runId", runId)
                        put("packageName", packageName)
                        coords?.let { (w, h) -> put("coordinateSpace", coordinateSpaceJson(w, h)) }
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
                lastScreenshotSizes.remove(runId)
                SharedScreenDisplays.finish(runId, "remote_device_tool_finished")
            }
        }
    }

    private suspend fun controlActiveVirtualScreen(
        action: String,
        args: JsonObject,
        timeoutMs: Long,
    ): VirtualScreenRemoteResult {
        readinessFailure()?.let { return it }
        val requestedRunId = args.string("runId") ?: args.string("run_id")
        val requestedDisplayId = args.int("displayId") ?: args.int("display_id")
        val active = resolveTargetActiveRun(requestedRunId, requestedDisplayId)
            ?: return failure("error", "no_active_virtual_screen")

        sessionFaultOutcome(active)?.let { return it }
        if (active.controlState.value != VirtualDisplayRunControlState.RUNNING) {
            return failure("denied", "virtual_screen_paused")
        }
        val allowed = allowedPackages()
        if (active.packageName !in allowed) return failure("denied", "package_not_in_allowlist")
        val requestedPackage = args.string("appPackage") ?: args.string("packageName") ?: args.string("package_name")
        if (requestedPackage != null) {
            if (requestedPackage !in allowed) return failure("denied", "package_not_in_allowlist")
            if (requestedPackage != active.packageName) return failure("denied", "package_mismatch")
        }

        val (displayW, displayH) = displayDimensionsFor(active)
        val (coordW, coordH) = coordinateSpaceFor(active)
        if (displayW <= 0 || displayH <= 0 || coordW <= 0 || coordH <= 0) {
            return failure("error", "invalid_coordinate_space")
        }

        val parsedAction = when (action) {
            "tap" -> {
                val x = args.finiteDouble("x") ?: return failure("error", "invalid_coordinates")
                val y = args.finiteDouble("y") ?: return failure("error", "invalid_coordinates")
                if (!isWithinBounds(x, y, coordW, coordH)) {
                    return coordinateBoundsFailure(coordW, coordH)
                }
                ParsedControlAction.Tap(
                    displayX = mapCoordinate(x, coordW, displayW),
                    displayY = mapCoordinate(y, coordH, displayH),
                )
            }
            "swipe" -> {
                val x1 = args.finiteDouble("x1") ?: return failure("error", "invalid_coordinates")
                val y1 = args.finiteDouble("y1") ?: return failure("error", "invalid_coordinates")
                val x2 = args.finiteDouble("x2") ?: return failure("error", "invalid_coordinates")
                val y2 = args.finiteDouble("y2") ?: return failure("error", "invalid_coordinates")
                if (!isWithinBounds(x1, y1, coordW, coordH) || !isWithinBounds(x2, y2, coordW, coordH)) {
                    return coordinateBoundsFailure(coordW, coordH)
                }
                val durationKey = if ("durationMs" in args) "durationMs" else if ("duration_ms" in args) "duration_ms" else null
                val durationMs = if (durationKey != null) {
                    val parsed = args.int(durationKey) ?: return failure("error", "invalid_duration_ms")
                    if (parsed !in 1..MAX_SWIPE_DURATION_MS) return failure("error", "invalid_duration_ms")
                    parsed.toLong()
                } else {
                    DEFAULT_SWIPE_DURATION_MS
                }
                ParsedControlAction.Swipe(
                    fromX = mapCoordinate(x1, coordW, displayW),
                    fromY = mapCoordinate(y1, coordH, displayH),
                    toX = mapCoordinate(x2, coordW, displayW),
                    toY = mapCoordinate(y2, coordH, displayH),
                    durationMs = durationMs,
                )
            }
            "type" -> {
                val text = args.rawString("text")
                if (text.isNullOrEmpty()) return failure("error", "missing_text")
                if (text.length > MAX_TYPE_TEXT_LENGTH) return failure("error", "text_too_long")
                ParsedControlAction.Type(text)
            }
            "key" -> {
                val key = args.string("key")?.lowercase()
                if (key.isNullOrBlank()) return failure("error", "missing_key")
                if (key !in SUPPORTED_KEYS) return failure("error", "invalid_key")
                ParsedControlAction.Key(key)
            }
            else -> return failure("error", "unknown_virtual_screen_action")
        }

        val budget = timeoutMs.coerceIn(1L, 45_000L)
        val (acquired, outcome) = try {
            withScreenLockProvider {
                withTimeoutOrNull(budget) {
                    if (VirtualDisplayRunRegistry.get(active.runId) !== active) {
                        return@withTimeoutOrNull failure("error", "no_active_virtual_screen")
                    }
                    sessionFaultOutcome(active)?.let { return@withTimeoutOrNull it }
                    if (active.controlState.value != VirtualDisplayRunControlState.RUNNING) {
                        return@withTimeoutOrNull failure("denied", "virtual_screen_paused")
                    }
                    if (active.packageName !in allowedPackages()) {
                        return@withTimeoutOrNull failure("denied", "package_not_in_allowlist")
                    }

                    SharedScreenDisplays.touch(active.runId)
                    val controller = active.session.controller
                    val dispatched = when (parsedAction) {
                        is ParsedControlAction.Tap -> controller.tap(parsedAction.displayX, parsedAction.displayY)
                        is ParsedControlAction.Swipe -> controller.swipe(
                            fromX = parsedAction.fromX,
                            fromY = parsedAction.fromY,
                            toX = parsedAction.toX,
                            toY = parsedAction.toY,
                            durationMillis = parsedAction.durationMs,
                        )
                        is ParsedControlAction.Type -> controller.setFocusedText(parsedAction.text)
                        is ParsedControlAction.Key -> when (parsedAction.key) {
                            "back" -> controller.back()
                            "enter" -> controller.pressEnter()
                            "home" -> controller.home()
                            else -> false
                        }
                    }
                    SharedScreenDisplays.touch(active.runId)

                    val actionWaitMs = RemoteScreenFastPathHints.from(args).actionWaitMs ?: postActionDelayMs
                    if (dispatched && actionWaitMs > 0L) {
                        delay(minOf(actionWaitMs, (budget / 4).coerceAtLeast(1L)))
                    }

                    sessionFaultOutcome(active)?.let { return@withTimeoutOrNull it }
                    if (active.controlState.value != VirtualDisplayRunControlState.RUNNING) {
                        return@withTimeoutOrNull failure("denied", "virtual_screen_paused")
                    }
                    if (active.packageName !in allowedPackages()) {
                        return@withTimeoutOrNull failure("denied", "package_not_in_allowlist")
                    }

                    val shot = (captureScreenshot(active.runId, active.session.displayId, minOf(budget, 8_000L))
                        as? VirtualScreenRemoteResult.Screenshot)?.data
                    val finalCoordW = shot?.width ?: coordW
                    val finalCoordH = shot?.height ?: coordH

                    if (!dispatched) {
                        val failReason = if (
                            parsedAction is ParsedControlAction.Key &&
                            parsedAction.key == "home" &&
                            controller is VirtualDisplayAccessibilityController
                        ) {
                            "home_key_unsupported_on_virtual_display"
                        } else {
                            "${action}_failed"
                        }
                        VirtualScreenRemoteResult.JsonOutcome(
                            status = "error",
                            payload = buildJsonObject {
                                put("action", action)
                                put("executed", false)
                                put("reason", failReason)
                                put("runId", active.runId)
                                put("packageName", active.packageName)
                                put("coordinateSpace", coordinateSpaceJson(finalCoordW, finalCoordH))
                                if (failReason == "home_key_unsupported_on_virtual_display") {
                                    put(
                                        "guidance",
                                        "Global home is disabled on isolated virtual displays; use action=open to switch allowlisted apps or action=stop to close.",
                                    )
                                }
                            },
                            screenshot = shot,
                        )
                    } else {
                        VirtualScreenRemoteResult.JsonOutcome(
                            status = "ok",
                            payload = buildJsonObject {
                                put("action", action)
                                put("executed", true)
                                put("runId", active.runId)
                                put("packageName", active.packageName)
                                put("coordinateSpace", coordinateSpaceJson(finalCoordW, finalCoordH))
                            },
                            screenshot = shot,
                        )
                    }
                } ?: failure("error", "virtual_screen_action_timeout")
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: SecurityException) {
            return failure("denied", "virtual_screen_access_denied")
        } catch (_: Exception) {
            return failure("error", "virtual_screen_action_failed")
        }
        if (!acquired) return failure("error", "device_busy")
        return outcome ?: failure("error", "virtual_screen_action_failed")
    }

    suspend fun closeRemoteScreen() {
        val id = parkedRemoteRunId ?: return
        parkedRemoteRunId = null
        remoteRunOwners.remove(id)
        lastScreenshotSizes.remove(id)
        SharedScreenDisplays.finish(id, "remote_device_tool_finished")
    }

    private suspend fun releaseIdleParkedRunOrBusy(
        active: ActiveVirtualDisplayRun,
        reason: String,
    ): VirtualScreenRemoteResult.JsonOutcome? {
        if (isOperationActiveProvider() || SharedScreenDisplays.get(active.runId) == null) {
            return failure("error", "device_busy")
        }
        SharedScreenDisplays.finish(active.runId, reason)
        if (parkedRemoteRunId == active.runId) parkedRemoteRunId = null
        remoteRunOwners.remove(active.runId)
        lastScreenshotSizes.remove(active.runId)
        return null
    }

    private fun resolveTargetActiveRun(
        runId: String?,
        displayId: Int?,
    ): ActiveVirtualDisplayRun? {
        val runs = VirtualDisplayRunRegistry.activeRuns.value
        if (!runId.isNullOrBlank() || displayId != null) {
            return runs.values.firstOrNull { run ->
                (runId.isNullOrBlank() || run.runId == runId) &&
                    (displayId == null || run.session.displayId == displayId)
            }
        }
        return parkedRemoteRunId?.let { runs[it] } ?: runs.values.firstOrNull()
    }

    private fun isSessionHealthy(session: app.amber.core.automation.display.PhoneDisplaySession): Boolean {
        val vd = session as? VirtualDisplaySession ?: return true
        return vd.isGenerationValid && vd.state.value == VirtualDisplaySessionState.OPEN
    }

    private fun sessionFaultOutcome(active: ActiveVirtualDisplayRun): VirtualScreenRemoteResult.JsonOutcome? {
        val vd = active.session as? VirtualDisplaySession ?: return null
        if (vd.isGenerationValid && vd.state.value == VirtualDisplaySessionState.OPEN) return null
        val reason = vd.invalidationReason ?: "virtual_screen_inactive"
        return if (reason == "device_locked_or_screen_off") {
            failure(DeviceToolContract.STATUS_DEVICE_LOCKED, "device_locked")
        } else {
            failure("error", reason)
        }
    }

    private fun displayDimensionsFor(active: ActiveVirtualDisplayRun): Pair<Int, Int> {
        (active.session as? VirtualDisplaySession)?.let { return it.width to it.height }
        SharedScreenDisplays.get(active.runId)?.let { return it.width to it.height }
        active.frameSource?.let { return it.width to it.height }
        lastScreenshotSizes[active.runId]?.let { return it }
        return AmberDisplayUserService.DEFAULT_WIDTH to AmberDisplayUserService.DEFAULT_HEIGHT
    }

    private fun coordinateSpaceFor(active: ActiveVirtualDisplayRun): Pair<Int, Int> =
        lastScreenshotSizes[active.runId] ?: displayDimensionsFor(active)

    private fun coordinateSpaceJson(width: Int, height: Int): JsonObject = buildJsonObject {
        put("width", width)
        put("height", height)
    }

    private fun coordinateBoundsFailure(width: Int, height: Int): VirtualScreenRemoteResult.JsonOutcome =
        VirtualScreenRemoteResult.JsonOutcome(
            status = "error",
            payload = buildJsonObject {
                put("available", false)
                put("reason", "coordinates_out_of_bounds")
                put("coordinateSpace", coordinateSpaceJson(width, height))
            },
        )

    private fun isWithinBounds(x: Double, y: Double, width: Int, height: Int): Boolean =
        x >= 0.0 && x < width.toDouble() && y >= 0.0 && y < height.toDouble()

    private fun mapCoordinate(value: Double, sourceExtent: Int, targetExtent: Int): Float {
        val mapped = if (sourceExtent == targetExtent) value else value * targetExtent.toDouble() / sourceExtent.toDouble()
        return mapped.toFloat().coerceIn(0f, (targetExtent - 1).coerceAtLeast(0).toFloat())
    }

    private fun readinessFailure(): VirtualScreenRemoteResult.JsonOutcome? {
        if (!virtualDisplayAllowedProvider()) return failure("unsupported", "virtual_display_unavailable")
        if (!virtualDisplayEnabledProvider() || !accessibilityAvailableProvider()) {
            return failure("denied", "virtual_display_permission_required")
        }
        if (compatibilityProvider() != VirtualDisplayCompatibility.VERIFIED) {
            return failure("unsupported", "virtual_display_not_verified")
        }
        return null
    }

    private fun allowedPackages(): List<String> = allowedPackagesProvider()

    private fun failure(status: String, reason: String) =
        VirtualScreenRemoteResult.JsonOutcome(status, buildJsonObject {
            put("available", false)
            put("reason", reason)
        })

    private fun JsonObject.string(key: String): String? =
        (get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim()?.takeIf { it.isNotEmpty() }

    private fun JsonObject.rawString(key: String): String? =
        (get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content

    private fun JsonObject.flag(key: String): Boolean? =
        (get(key) as? JsonPrimitive)?.contentOrNull?.toBooleanStrictOrNull()

    private fun JsonObject.int(key: String): Int? = (get(key) as? JsonPrimitive)?.intOrNull

    private fun JsonObject.finiteDouble(key: String): Double? =
        (get(key) as? JsonPrimitive)?.takeIf { !it.isString }?.doubleOrNull?.takeIf { it.isFinite() }

    private sealed interface ParsedControlAction {
        data class Tap(val displayX: Float, val displayY: Float) : ParsedControlAction
        data class Swipe(
            val fromX: Float,
            val fromY: Float,
            val toX: Float,
            val toY: Float,
            val durationMs: Long,
        ) : ParsedControlAction
        data class Type(val text: String) : ParsedControlAction
        data class Key(val key: String) : ParsedControlAction
    }

    companion object {
        private val CONTROL_ACTIONS = setOf("tap", "swipe", "type", "key")
        private val SUPPORTED_KEYS = setOf("back", "home", "enter")
        private const val DEFAULT_SWIPE_DURATION_MS = 350L
        private const val MAX_SWIPE_DURATION_MS = 5_000
        private const val MAX_TYPE_TEXT_LENGTH = 2_000
        private const val DEFAULT_POST_ACTION_DELAY_MS = 250L

        internal fun mapToolOutcomeStatus(payload: JsonObject): String {
            val rawStatus = (payload["status"] as? JsonPrimitive)?.contentOrNull?.trim()
            val reason = (payload["reason"] as? JsonPrimitive)?.contentOrNull?.trim()
            return when (rawStatus) {
                "opened", "completed" -> DeviceToolContract.STATUS_OK
                "no_scope", "approval_required", "needs_user_action" -> DeviceToolContract.STATUS_DENIED
                "handback" -> if (reason == "step_approval_required") DeviceToolContract.STATUS_DENIED else DeviceToolContract.STATUS_ERROR
                "display_unavailable" -> mapDisplayUnavailableStatus(reason)
                "disabled", "unavailable" -> DeviceToolContract.STATUS_ERROR
                else -> DeviceToolContract.STATUS_ERROR
            }
        }

        private fun mapDisplayUnavailableStatus(reason: String?): String = when {
            reason == "device_locked_or_screen_off" -> DeviceToolContract.STATUS_DEVICE_LOCKED
            reason in setOf(
                "virtual_display_setting_disabled",
                "virtual_display_disabled",
                "accessibility_disabled",
                "accessibility_service_unavailable",
            ) -> DeviceToolContract.STATUS_DENIED
            reason in setOf(
                "virtual_display_disabled_by_build",
                "device_unsupported",
                "secondary_activities_unsupported",
                "missing_own_focus_flag",
                "missing_destroy_content_on_removal_flag",
                "isolation_probe_unverified",
                "isolation_probe_failed",
            ) || reason?.startsWith("isolation_probe_unverified_for_") == true ||
                reason?.startsWith("api_below_34") == true ||
                reason?.startsWith("service_api_below_34") == true -> DeviceToolContract.STATUS_UNSUPPORTED
            else -> DeviceToolContract.STATUS_ERROR
        }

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
