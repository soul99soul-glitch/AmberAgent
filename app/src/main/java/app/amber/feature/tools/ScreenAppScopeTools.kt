package app.amber.feature.tools

import app.amber.feature.runtime.ApprovedScreenGoal
import app.amber.core.automation.AmberAccessibilityService
import app.amber.core.automation.ScreenActionTier
import app.amber.core.automation.ScreenProcessCaptures
import app.amber.core.automation.ScreenSettlePolicy
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import app.amber.agent.BuildConfig
import app.amber.agent.R
import app.amber.ai.core.InputSchema
import app.amber.ai.core.Tool
import app.amber.ai.ui.UIMessagePart
import app.amber.core.automation.CapturedScreenBitmap
import app.amber.core.automation.DefaultScreenOcrEngine
import app.amber.core.automation.MlKitScreenTextRecognizer
import app.amber.core.automation.ScreenOcrCapabilities
import app.amber.core.automation.getActiveAccessibilityController
import app.amber.core.automation.display.ActiveVirtualDisplayRun
import app.amber.core.automation.display.DisplaySessionOutcome
import app.amber.core.automation.display.PhoneDisplayMode
import app.amber.core.automation.display.PhoneDisplaySession
import app.amber.core.automation.display.PhoneDisplaySessionFactory
import app.amber.core.automation.display.VirtualDisplayCompatibility
import app.amber.core.automation.display.VirtualDisplayProbeStore
import app.amber.core.automation.display.VirtualDisplayRunNotifier
import app.amber.core.automation.display.VirtualDisplayRunRegistry
import app.amber.core.automation.display.VirtualDisplaySession
import app.amber.core.automation.display.VirtualDisplaySessionState
import app.amber.core.automation.display.isPhoneUseVirtualDisplayEnabled
import app.amber.core.automation.display.isPhoneUseVirtualDisplayScreenOffEnabled
import app.amber.core.jev.JevLimits
import app.amber.core.jev.JevImageAsset
import app.amber.core.jev.JevScreenGoalRunner
import app.amber.core.jev.ScreenshotAttempt
import app.amber.core.settings.prefs.SettingsAggregator
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.ByteArrayOutputStream
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.roundToInt

/** Installed-app scope, run controls and the bounded Jev goal entry. */
internal class ScreenAppScopeTools(
    private val context: Context,
    private val settingsStore: SettingsAggregator?,
    private val jevScreenGoalRunner: JevScreenGoalRunner?,
    private val operations: ScreenOperationOwner,
    private val displaySessionFactory: PhoneDisplaySessionFactory? = null,
    private val probeStore: VirtualDisplayProbeStore? = null,
    private val virtualDisplayRunNotifier: VirtualDisplayRunNotifier? = null,
    private val virtualDisplayAllowedProvider: () -> Boolean = { BuildConfig.PHONE_USE_VIRTUAL_DISPLAY_ALLOWED },
    private val virtualDisplayEnabledProvider: () -> Boolean = { isPhoneUseVirtualDisplayEnabled(context) },
    private val virtualDisplayScreenOffEnabledProvider: () -> Boolean = { isPhoneUseVirtualDisplayScreenOffEnabled(context) },
    private val probeCompatibilityProvider: () -> VirtualDisplayCompatibility = {
        probeStore?.compatibility() ?: VirtualDisplayCompatibility.UNSUPPORTED
    },
    private val sessionOpener: (suspend (runId: String, packageName: String, mode: PhoneDisplayMode) -> DisplaySessionOutcome)? =
        displaySessionFactory?.let { factory ->
            { r, p, m -> factory.open(r, p, m) }
        },
    private val allowedPackages: () -> List<String> = {
        settingsStore?.settingsFlow?.value?.agentRuntime?.screenAutomation?.allowedPackages.orEmpty()
    },
    private val virtualLaunchObserveRetries: Int = 25,
    private val virtualLaunchObserveDelayMs: Long = 200L,
    private val processCaptures: ScreenProcessCaptures = ScreenProcessCaptures(context),
    private val onVirtualRunStarted: (String) -> Unit = {},
) {
    private val directGuidance = "Use screen_open_app with display_mode=virtual, then screen_read_ui or screen_screenshot, screen_tap_text, screen_input_text and screen_swipe. Call send_to_chat(path=...) if its schema accepts paths to show screenshots directly in chat or save_to_gallery(path=...) to save them to the system Gallery. Finish with screen_stop. Jev is optional."

    internal fun hasJevPhoneConfiguration(): Boolean = jevScreenGoalRunner?.hasPhoneConfiguration() == true

    private fun tryEnableMainDisplayPowerOff(session: PhoneDisplaySession): Boolean? {
        if (!virtualDisplayScreenOffEnabledProvider()) return null
        val vd = session as? VirtualDisplaySession ?: return false
        val applied = runCatching { vd.enableMainDisplayPowerOff() }.getOrDefault(false) ?: return null
        if (!applied) {
            runCatching {
                val appContext = context.applicationContext
                val message = appContext.getString(R.string.phone_use_vd_screen_off_fallback_toast)
                Handler(Looper.getMainLooper()).post {
                    runCatching { Toast.makeText(appContext, message, Toast.LENGTH_SHORT).show() }
                }
            }
        }
        return applied
    }

    private fun resolveMode(raw: String, runId: String?): PhoneDisplayMode? = when (raw) {
        "auto" -> if (SharedScreenDisplays.expectsVirtual(runId) || (virtualDisplayAllowedProvider() &&
            virtualDisplayEnabledProvider() && probeCompatibilityProvider() == VirtualDisplayCompatibility.VERIFIED &&
            sessionOpener != null)) PhoneDisplayMode.VIRTUAL else PhoneDisplayMode.PHYSICAL
        "virtual" -> PhoneDisplayMode.VIRTUAL
        "physical" -> PhoneDisplayMode.PHYSICAL
        else -> null
    }

    fun screenStatusTool(runId: String?) = Tool(
        name = "screen_status",
        description = "Report AmberAgent screen-control readiness: whether the Accessibility " +
            "service is enabled, virtual display readiness, the persisted app allow-list that screen_run_goal may operate in, " +
            "whether another screen operation is currently running, and whether this run was " +
            "ended by screen_stop. Read-only: never starts or re-pairs the control service, never " +
            "launches an app. When the allow-list is empty, call screen_apps then screen_add_app first.",
        parameters = { InputSchema.Obj(properties = buildJsonObject {}) },
        execute = {
            val allowed = allowedPackages()
            val serviceAvailable = getActiveAccessibilityController() != null
            val virtualAllowed = virtualDisplayAllowedProvider()
            val virtualEnabled = virtualDisplayEnabledProvider()
            val compatibility = probeCompatibilityProvider()
            textJson {
                val jevReady = jevScreenGoalRunner?.canExecute() == true
                put("jev_phone_actions_ready", jevReady)
                if (!jevReady) put("single_step_guidance", directGuidance)
                put("accessibility_enabled", serviceAvailable)
                put("virtual_display_allowed", virtualAllowed)
                put("virtual_display_enabled", virtualEnabled)
                put("virtual_display_compatibility", compatibility.name.lowercase())
                put(
                    "virtual_display_ready",
                    serviceAvailable && virtualAllowed && virtualEnabled &&
                        compatibility == VirtualDisplayCompatibility.VERIFIED && sessionOpener != null,
                )
                put("session_stopped", operations.isStopped(runId))
                put("stop_scope", if (operations.runKey(runId) != null) "run" else "unbound")
                put("operation_active", operations.isActive)
                put("run_bound", runId != null)
                put("allowed_packages", buildJsonArray { allowed.forEach { add(it) } })
                put("scope", if (allowed.isEmpty()) "no_scope" else "scoped")
                if (!serviceAvailable) {
                    put("remedy", "enable AmberAgent Accessibility in system accessibility settings")
                } else if (allowed.isEmpty()) {
                    put("remedy", "call screen_apps then screen_add_app with the exact package name")
                }
            }
        },
    )

    val screenAppsTool = Tool(
        name = "screen_apps",
        description = "List launchable apps installed on this device with their exact package names, " +
            "from the host's own package index. Read-only: does not launch anything and does not " +
            "start the control service. Returns items plus total, has_more and the current " +
            "allow-list; use the exact package name with screen_add_app. Names may be English; " +
            "page with offset when the query misses, do not guess a package name.",
        parameters = {
            InputSchema.Obj(
                properties = buildJsonObject {
                    put("query", screenStringProp("Optional name or package substring; empty lists apps."))
                    put("offset", screenIntegerProp("Offset into the filtered list. Defaults to 0."))
                    put("limit", screenIntegerProp("Page size 1..100. Defaults to 50."))
                },
            )
        },
        execute = { input ->
            val query = input.string("query").orEmpty().trim()
            val offset = (input.int("offset") ?: 0).coerceAtLeast(0)
            val limit = (input.int("limit") ?: 50).coerceIn(1, 100)
            val allowed = allowedPackages()
            val matches = installedLaunchableApps()
                .filter { (pkg, label) ->
                    query.isEmpty() || pkg.contains(query, ignoreCase = true) ||
                        label.contains(query, ignoreCase = true)
                }
            val page = matches.drop(offset).take(limit)
            textJson {
                put("items", buildJsonArray {
                    page.forEach { (pkg, label) ->
                        add(buildJsonObject {
                            put("package", pkg)
                            put("label", label)
                            put("selected", pkg in allowed)
                        })
                    }
                })
                put("total", matches.size)
                put("offset", offset)
                put("has_more", offset + page.size < matches.size)
                put("allowed_packages", buildJsonArray { allowed.forEach { add(it) } })
            }
        },
    )

    fun screenAddAppTool(runId: String?) = Tool(
        name = "screen_add_app",
        description = "Add one exact package name (from screen_apps) to the persisted app allow-list " +
            "that screen_run_goal is allowed to operate in. Takes effect immediately for the " +
            "current run and is kept for later runs. Does not open the app and does not click or " +
            "type; add the app first, then use screen_run_goal or screen_open_app. Only add apps " +
            "the user actually asked to control.",
        parameters = {
            InputSchema.Obj(
                properties = buildJsonObject {
                    put("package_name", screenStringProp("Exact package name returned by screen_apps."))
                },
                required = listOf("package_name"),
            )
        },
        needsApproval = true,
        allowsAutoApproval = false,
        mandatoryApproval = true,
        execute = { input ->
            check(!operations.isStopped(runId)) {
                "Screen control was ended by screen_stop for this run; the allow-list is frozen."
            }
            val store = settingsStore ?: error("screen allow-list unavailable")
            val packageName = input.requiredString("package_name").trim()
            require(packageName.isNotBlank()) { "package_name is required" }
            require(installedLaunchableApps().any { it.first == packageName }) {
                "Unknown or non-launchable package: $packageName. Use screen_apps to find the exact id."
            }
            store.update { settings ->
                val current = settings.agentRuntime.screenAutomation
                if (current.allows(packageName)) settings else settings.copy(
                    agentRuntime = settings.agentRuntime.copy(
                        screenAutomation = current.copy(
                            allowedPackages = (current.allowedPackages + packageName).distinct(),
                        ),
                    ),
                )
            }
            val allowed = allowedPackages()
            textJson {
                put("package_name", packageName)
                put("allowed_packages", buildJsonArray { allowed.forEach { add(it) } })
                if (runId != null) put("run_id", runId)
                put("run_bound", runId != null)
            }
        },
    )

    /**
     * 与 screen_add_app 对称的撤销入口。只收窄授权，不发放任何东西，因此不需要审批；
     * 撤销后同 run 的 screen_run_goal 立即拒绝该应用。
     */
    val screenRemoveAppTool = Tool(
        name = "screen_remove_app",
        description = "Remove one package from the persisted app allow-list, narrowing what " +
            "screen_run_goal may operate in. Takes effect immediately. Does not close the app, " +
            "does not stop an action already in flight, and grants nothing; use it when the user " +
            "asks to revoke an app they previously authorized.",
        parameters = {
            InputSchema.Obj(
                properties = buildJsonObject {
                    put("package_name", screenStringProp("Exact package name currently in the allow-list."))
                },
                required = listOf("package_name"),
            )
        },
        execute = { input ->
            val store = settingsStore ?: error("screen allow-list unavailable")
            val packageName = input.requiredString("package_name").trim()
            require(packageName.isNotBlank()) { "package_name is required" }
            val before = allowedPackages()
            if (packageName !in before) {
                textJson {
                    put("removed", false)
                    put("reason", "not_in_allow_list")
                    put("allowed_packages", buildJsonArray { before.forEach { add(it) } })
                }
            } else {
                store.update { settings ->
                    val scope = settings.agentRuntime.screenAutomation
                    settings.copy(
                        agentRuntime = settings.agentRuntime.copy(
                            screenAutomation = scope.copy(allowedPackages = scope.allowedPackages - packageName),
                        ),
                    )
                }
                val after = allowedPackages()
                textJson {
                    put("removed", true)
                    put("package_name", packageName)
                    put("allowed_packages", buildJsonArray { after.forEach { add(it) } })
                }
            }
        },
    )

    fun screenStopTool(runId: String?) = Tool(
        name = "screen_stop",
        description = "End screen control for this run: no later screen_run_goal call and no later allow-list " +
            "change from this run is dispatched. Individual low-level actions still need their own " +
            "approval each time, so they cannot continue silently either. Cannot undo clicks, " +
            "swipes or text already sent to the system. Safe to call twice; it does not interrupt " +
            "an action that is already in flight.",
        parameters = { InputSchema.Obj(properties = buildJsonObject {}) },
        execute = {
            val key = operations.runKey(runId)
            if (key == null) {
                // 没有宿主拥有的 run 就无法界定"本次"，拒绝落成进程级开关。
                textJson {
                    put("stopped", false)
                    put("reason", "no_run_scope")
                    put("note", "screen_stop ends one host-owned run; it needs a run-bound tool set")
                }
            } else {
                val wasStopped = operations.isStopped(runId)
                operations.stop(key)
                SharedScreenDisplays.close(key, "screen_stop")
                textJson {
                    put("stopped", true)
                    put("already_stopped", wasStopped)
                    // 不谎称已中断：在途动作由 owner 锁持有，需等它自然结束。
                    put("operation_active", operations.isActive)
                }
            }
        },
    )

    /** launcher 可见的应用：走 queryIntentActivities，与 screen_open_app 同一可见性面。 */
    private fun installedLaunchableApps(): List<Pair<String, String>> {
        val pm = context.packageManager
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        return pm.queryIntentActivities(intent, 0)
            .mapNotNull { info ->
                val pkg = info.activityInfo?.packageName ?: return@mapNotNull null
                pkg to info.loadLabel(pm).toString()
            }
            .distinctBy { it.first }
            .sortedBy { it.second.lowercase() }
    }

    internal fun voiceCommand(
        anchor: app.amber.ai.ui.UIMessage,
        history: List<app.amber.ai.ui.UIMessage>,
    ): VoiceScreenCommand? {
        if (!virtualDisplayAllowedProvider() || !virtualDisplayEnabledProvider() || sessionOpener == null ||
            operations.isActive || getActiveAccessibilityController() == null ||
            probeCompatibilityProvider() != VirtualDisplayCompatibility.VERIFIED
        ) return null
        return VoiceScreenCommand.parse(anchor, ::installedLaunchableApps, allowedPackages()) {
            val display = SharedScreenDisplays.allActive().singleOrNull {
                (it.live.session as? VirtualDisplaySession)?.isGenerationValid == true
            } ?: return@parse null
            val session = display.live.session as? VirtualDisplaySession ?: return@parse null
            if (display.fault() != null || !session.isGenerationValid ||
                session.frameSource.latestStats.value?.unobservable != false ||
                history.none { it.virtualScreenRunId == session.runId && it.role == app.amber.ai.core.MessageRole.ASSISTANT }
            ) return@parse null
            VirtualTarget(session.runId, session.packageName, session.displayId, session.generation)
        }
    }

    fun screenOpenAppTool(runId: String?) = Tool(
        name = "screen_open_app",
        description = "Open the target app for direct screen tools without Jev. Choose virtual for isolated background use.",
        parameters = { InputSchema.Obj(properties = buildJsonObject {
            put("package_name", screenStringProp("Exact installed Android package name."))
            put("display_mode", screenStringProp("auto (device preference), virtual or physical"))
        }, required = listOf("package_name")) },
        needsApproval = true,
        allowsAutoApproval = false,
        mandatoryApproval = true,
        execute = { input ->
            operations.trackScreenTool("screen_open_app", "打开应用", input, runId = runId) {
                val pkg = input.requiredString("package_name")
                val raw = input.string("display_mode")?.trim()?.lowercase().orEmpty().ifEmpty { "auto" }
                when (resolveMode(raw, runId)) {
                    null -> displayUnavailableJson(pkg, raw, "invalid_display_mode:$raw")
                    PhoneDisplayMode.PHYSICAL -> {
                        SharedScreenDisplays.finish(runId, "physical_requested")
                        val intent = context.packageManager.getLaunchIntentForPackage(pkg) ?: error("No launch intent for package: $pkg")
                        context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                        screenActionResult(true)
                    }
                    PhoneDisplayMode.VIRTUAL -> if (runId.isNullOrBlank()) displayUnavailableJson(pkg, raw, "no_run_scope")
                        else openSharedDisplay(runId, pkg, raw, input.booleanOrNull("screen_off") != false)
                }
            }
        },
    )

    private suspend fun openSharedDisplay(
        id: String,
        pkg: String,
        mode: String,
        allowScreenOff: Boolean,
    ): List<UIMessagePart> {
        SharedScreenDisplays.reserve(id)
        SharedScreenDisplays.close(id, "replace_target")
        if (pkg !in allowedPackages()) return textJson {
            put("status", "no_scope")
            put("remedy", "call screen_add_app with the exact package name")
        }
        val opener = sessionOpener
        if (!virtualDisplayAllowedProvider() || !virtualDisplayEnabledProvider() ||
            probeCompatibilityProvider() != VirtualDisplayCompatibility.VERIFIED || opener == null)
            return displayUnavailableJson(pkg, mode, "virtual_display_not_ready")
        // Retire the previous turn's retained window, never a paused or concurrently owned one.
        for (display in SharedScreenDisplays.allActive()) {
            val live = display.live
            val previous = live.session as? VirtualDisplaySession ?: continue
            if (!previous.userPaused && (!SharedScreenDisplays.expectsVirtual(live.runId) || !previous.isGenerationValid)) {
                SharedScreenDisplays.close(live.runId, "replace_target", live)
            }
        }
        val opened = opener(id, pkg, PhoneDisplayMode.VIRTUAL)
        if (opened is DisplaySessionOutcome.Unavailable) return displayUnavailableJson(pkg, mode, opened.reason)
        val session = (opened as DisplaySessionOutcome.Ready).session
        var published = false
        try {
            if (session !is VirtualDisplaySession || !session.launchTarget())
                return displayUnavailableJson(pkg, mode, virtualSessionFault(session)?.second ?: "launch_failed")
            awaitVirtualTarget(session, pkg)?.let { (status, reason) ->
                return virtualFaultJson(status, pkg, session, reason)
            }
            lateinit var live: ActiveVirtualDisplayRun
            suspend fun stop(expected: ActiveVirtualDisplayRun) {
                if (SharedScreenDisplays.get(id)?.live !== expected) return
                operations.stop(id)
                SharedScreenDisplays.close(id, "user_control", expected)
            }
            live = ActiveVirtualDisplayRun(id, pkg, pkg, session,
                onPauseRequested = { session.userPaused = true; virtualDisplayRunNotifier?.showRunning(live, true) },
                onResumeRequested = { session.userPaused = false; virtualDisplayRunNotifier?.showRunning(it) },
                onTakeoverRequested = ::stop, onEmergencyStopRequested = ::stop,
            )
            val capture = buildVirtualScreenshotProvider(session)
            SharedScreenDisplays.register(SharedScreenDisplay(live, session.width, session.height,
                checkNotNull(buildVirtualOcrEngine(session)), screenshot = {
                    SharedScreenDisplays.touch(id)
                    when (val shot = capture("virtual_screen")) {
                        is ScreenshotAttempt.Skipped -> screenFault("unavailable", shot.reason)
                        is ScreenshotAttempt.Attached -> {
                            val file = withContext(Dispatchers.IO) {
                                processCaptures.capture(id, shot.asset.data)
                            }
                            app.amber.core.automation.display.VirtualDisplayLastFrameCache.recordJpeg(
                                sessionId = id,
                                jpegBytes = shot.asset.data,
                                filePath = file.absolutePath,
                            )
                            textJson {
                                put("status", "captured")
                                put("run_id", id)
                                put("display_mode", "virtual")
                                put("path", file.absolutePath)
                                put("width", shot.asset.widthPx)
                                put("height", shot.asset.heightPx)
                                put("size_bytes", file.length())
                            } + UIMessagePart.Image(android.net.Uri.fromFile(file).toString())
                        }
                    }
                }, sessionFault = {
                    if (pkg !in allowedPackages()) "SAFE_PAUSED" to "package_not_allowed" else virtualSessionFault(session)
                }, notifier = virtualDisplayRunNotifier))
            if (operations.isStopped(id)) return screenFault("SAFE_PAUSED", "screen_stop")
            onVirtualRunStarted(id)
            virtualDisplayRunNotifier?.showRunning(live)
            val screenOffOutcome = if (allowScreenOff) tryEnableMainDisplayPowerOff(session) else null
            published = true
            return textJson {
                put("status", "opened")
                put("run_id", id)
                put("package_name", pkg)
                put("display_mode", "virtual")
                put("display_id", session.displayId)
                put("display_width", session.width)
                put("display_height", session.height)
                if (screenOffOutcome != null) {
                    put("screen_off_active", screenOffOutcome)
                    if (!screenOffOutcome) {
                        put("screen_off_notice", context.getString(R.string.phone_use_vd_screen_off_fallback_toast))
                    }
                }
                put("next", "screen_read_ui or screen_screenshot")
            }
        } finally {
            if (!published) withContext(NonCancellable) {
                SharedScreenDisplays.close(id, "open_failed")
                session.close("open_failed")
            }
        }
    }

    fun screenGoalTool(runId: String?) = Tool(
        name = "screen_run_goal",
        description = "Optional Jev acceleration. Without Jev, use screen_open_app and individual screen tools. Use one bounded goal to open and browse the authorized app. Once approved, Jev can navigate, scroll " +
            "and enter supplied search terms until completion or handback. Dry run never opens an app.",
        parameters = {
            InputSchema.Obj(properties = buildJsonObject {
                put("package_name", screenStringProp("Android package to open and stay within, e.g. tv.danmaku.bili."))
                put("goal", screenStringProp("One concrete screen goal with a visible completion condition; at most 1000 characters."))
                put("texts", buildJsonObject {
                    put("type", "array")
                    put("items", screenStringProp("Exact permitted search/draft text, at most 300 characters."))
                    put("description", "Up to 8 text candidates. Without these, typing is unavailable.")
                })
                put("max_steps", screenIntegerProp("Jev decision limit, default 15, hard maximum 30."))
                put("max_duration_ms", screenIntegerProp("Deadline, default 180000ms, hard maximum 180000ms."))
                put("dry_run", buildJsonObject { put("type", "boolean"); put("description", "Only inspect the currently open target app and judge; do not launch or execute actions.") })
                put("return_to_host", buildJsonObject { put("type", "boolean"); put("description", "Return to the host after a physical-screen goal, subject to the runner settings.") })
                put("ocr_mode", screenStringProp("On-device OCR mode: 'auto' (default, zero-overhead tree-first with low-coverage fallback), 'on' (force OCR), or 'off' (disable OCR)."))
                put("include_ocr", buildJsonObject { put("type", "boolean"); put("description", "Optional boolean alias to explicitly enable or disable on-device OCR.") })
                put("display_mode", screenStringProp("Target display mode: 'auto' (default), 'physical', or 'virtual'. 'auto' uses virtual only when allowed, enabled in settings, and verified on this device; 'virtual' fails closed with display_unavailable if unavailable and never falls back to physical."))
            }, required = listOf("package_name", "goal"))
        },
        needsApproval = true,
        allowsAutoApproval = false,
        mandatoryApproval = true,
        execute = { input ->
            operations.trackScreenTool(
                "screen_run_goal", "Jev 无障碍目标执行", input,
                runtime = "Jev + Android Accessibility", runId = runId,
            ) {
                val runner = jevScreenGoalRunner
                val ownerRun = runId?.takeIf { it.isNotBlank() } ?: error("screen_run_goal requires a host-owned run")
                val packageName = input.requiredString("package_name")
                val allowed = allowedPackages()
                if (settingsStore != null && packageName !in allowed) {
                    // 多步自控只进用户显式授权过的应用；未授权时引导先查再授权，而不是回退到别的方式。
                    return@trackScreenTool textJson {
                        put("status", "no_scope")
                        put("package_name", packageName)
                        put("reason", if (allowed.isEmpty()) "no_app_scope" else "package_not_allowed")
                        put("allowed_packages", buildJsonArray { allowed.forEach { add(it) } })
                        put("remedy", "call screen_apps then screen_add_app with the exact package name")
                    }
                }
                val goal = input.requiredString("goal")
                val texts = (input.jsonObject["texts"] as? kotlinx.serialization.json.JsonArray)
                    ?.map { it.jsonPrimitive.content } ?: emptyList()
                require(goal.isNotBlank() && goal.length <= 1000 && texts.size <= 8 && texts.all { it.length <= 300 })
                val dryRun = input.string("dry_run") == "true"
                val returnToHostOverride = input.booleanOrNull("return_to_host")
                val ocrMode = input.resolveOcrMode()
                val maxSteps = input.int("max_steps") ?: 15
                val maxDurationMs = input.long("max_duration_ms") ?: 180_000

                // Resolve display mode BEFORE requireScreenAccessibility() and BEFORE context.startActivity().
                val requestedDisplayModeRaw = input.string("display_mode")?.trim()?.lowercase().orEmpty().ifEmpty { "auto" }
                val proposeNextAction = currentCoroutineContext()[ApprovedScreenGoal.Key] == null &&
                    settingsStore?.settingsFlow?.value?.agentRuntime?.autoApproveHighRiskToolCalls != true
                val resolvedMode = resolveMode(requestedDisplayModeRaw, ownerRun)
                    ?: return@trackScreenTool displayUnavailableJson(packageName, requestedDisplayModeRaw, "invalid_display_mode:$requestedDisplayModeRaw")
                SharedScreenDisplays.close(ownerRun, "screen_run_goal")
                if (resolvedMode == PhoneDisplayMode.PHYSICAL) SharedScreenDisplays.finish(ownerRun, "physical_requested")
                else SharedScreenDisplays.reserve(ownerRun)

                if (runner == null || (!runner.hasPhoneConfiguration() && !dryRun)) {
                    return@trackScreenTool textJson {
                        put("status", "disabled")
                        put("reason", "enable_jev_phone_actions")
                        put("remedy", directGuidance)
                    }
                }
                if (resolvedMode == PhoneDisplayMode.VIRTUAL) {
                    return@trackScreenTool executeVirtualScreenGoal(
                        runner = runner,
                        ownerRun = ownerRun,
                        packageName = packageName,
                        goal = goal,
                        texts = texts,
                        maxSteps = maxSteps,
                        maxDurationMs = maxDurationMs,
                        dryRun = dryRun,
                        ocrMode = ocrMode,
                        requestedModeRaw = requestedDisplayModeRaw,
                        proposeNextAction = proposeNextAction,
                        allowScreenOff = input.booleanOrNull("screen_off") != false,
                    )
                }

                val service = requireScreenAccessibility()
                // The approval UI can have brought Amber to the front. Restore only the explicitly named app.
                val alreadyOpen = if (!dryRun && runner.canExecute()) withContext(Dispatchers.Main.immediate) {
                    val foreground = if (service is AmberAccessibilityService) service.activePackageName()
                    else service.captureScreenSnapshot()?.packageName
                    foreground == packageName
                } else false
                if (!dryRun && runner.canExecute() && !alreadyOpen) {
                    val intent = context.packageManager.getLaunchIntentForPackage(packageName)
                        ?: error("No launch intent for package: $packageName")
                    val launchAt = System.currentTimeMillis()
                    withContext(Dispatchers.Main.immediate) {
                        context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                    }
                    // Adaptive event-driven app-switch wait instead of fixed 600ms sleep.
                    val deadline = launchAt + ScreenActionTier.APP_SWITCH.maxSettleMs
                    ScreenSettlePolicy.awaitEventOrDelay(
                        maxWaitMs = ScreenActionTier.APP_SWITCH.initialSettleMs,
                        sinceMs = launchAt,
                        packageName = packageName,
                    )
                    while (System.currentTimeMillis() < deadline) {
                        val fg = withContext(Dispatchers.Main.immediate) {
                            if (service is AmberAccessibilityService) service.activePackageName()
                            else service.captureScreenSnapshot()?.packageName
                        }
                        if (fg == packageName) break
                        val remaining = (deadline - System.currentTimeMillis()).coerceAtLeast(0L)
                        if (remaining == 0L) break
                        ScreenSettlePolicy.awaitEventOrDelay(
                            maxWaitMs = minOf(ScreenActionTier.APP_SWITCH.pollIntervalMs, remaining),
                            sinceMs = System.currentTimeMillis(),
                            packageName = packageName,
                        )
                    }
                }
                val outcome = runner.run(
                    controller = service,
                    packageName = packageName,
                    goal = goal,
                    texts = texts,
                    runKey = ownerRun,
                    maxSteps = maxSteps,
                    maxDurationMs = maxDurationMs,
                    dryRun = dryRun,
                    proposeNextAction = proposeNextAction,
                    hostPackageName = context.packageName,
                    autoReturnToHost = returnToHostOverride,
                    returnToHostLauncher = { hostPkg -> launchHostApp(service, hostPkg) },
                    ocrMode = ocrMode,
                )
                val result = if (outcome["status"] == JsonPrimitive("disabled")) {
                    JsonObject(outcome + ("remedy" to JsonPrimitive(directGuidance)))
                } else outcome
                listOf(UIMessagePart.Text(result.toString()))
            }
        },
    )

    private suspend fun executeVirtualScreenGoal(
        runner: JevScreenGoalRunner,
        ownerRun: String,
        packageName: String,
        goal: String,
        texts: List<String>,
        maxSteps: Int,
        maxDurationMs: Long,
        dryRun: Boolean,
        ocrMode: app.amber.core.automation.ScreenOcrMode,
        requestedModeRaw: String,
        proposeNextAction: Boolean,
        allowScreenOff: Boolean,
    ): List<UIMessagePart> {
        if (!virtualDisplayAllowedProvider()) {
            return displayUnavailableJson(packageName, requestedModeRaw, "virtual_display_disabled_by_build")
        }
        if (!virtualDisplayEnabledProvider()) {
            return displayUnavailableJson(packageName, requestedModeRaw, "virtual_display_setting_disabled")
        }
        val opener = sessionOpener
            ?: return displayUnavailableJson(packageName, requestedModeRaw, "virtual_display_factory_unavailable")

        val sessionOutcome = opener(ownerRun, packageName, PhoneDisplayMode.VIRTUAL)
        if (sessionOutcome is DisplaySessionOutcome.Unavailable) {
            // Fail closed: NEVER silently fall back to PHYSICAL and NEVER call context.startActivity.
            return displayUnavailableJson(packageName, requestedModeRaw, sessionOutcome.reason)
        }
        val session = (sessionOutcome as DisplaySessionOutcome.Ready).session
        if (session.mode != PhoneDisplayMode.VIRTUAL) {
            runCatching { session.close("unexpected_session_mode") }
            return displayUnavailableJson(packageName, requestedModeRaw, "unexpected_session_mode")
        }

        val controlInterruptReason = AtomicReference<String?>(null)
        val controlInterruptOutcomeUnknown = java.util.concurrent.atomic.AtomicBoolean(false)
        val runnerJobRef = AtomicReference<Job?>(null)
        val virtualOcrEngine = buildVirtualOcrEngine(session)
        val activeRun = ActiveVirtualDisplayRun(
            runId = ownerRun,
            packageName = packageName,
            goal = goal,
            session = session,
            frameSource = (session as? VirtualDisplaySession)?.frameSource,
            onPauseRequested = {
                val takeover = operations.takeoverController
                if (takeover != null) {
                    takeover.requestUserTakeover(
                        reason = "virtual_display_user_paused",
                        controller = session.controller,
                    )
                } else {
                    (session as? VirtualDisplaySession)?.invalidate(
                        reason = "virtual_display_user_paused",
                        targetState = VirtualDisplaySessionState.SAFE_PAUSED,
                    )
                }
            },
            onResumeRequested = {
                operations.takeoverController?.requestResume()
                virtualDisplayRunNotifier?.showRunning(it, paused = false)
            },
            onTakeoverRequested = {
                controlInterruptReason.compareAndSet(null, "user_takeover")
                if ((session as? VirtualDisplaySession)?.state?.value == VirtualDisplaySessionState.OUTCOME_UNKNOWN) {
                    controlInterruptOutcomeUnknown.set(true)
                }
                (session as? VirtualDisplaySession)?.invalidate(
                    reason = "user_takeover",
                    targetState = VirtualDisplaySessionState.SAFE_PAUSED,
                )
                runnerJobRef.get()?.cancel(CancellationException("virtual_display_user_takeover"))
                operations.takeoverController?.finishSession(ownerRun)
                session.close("user_takeover")
                virtualDisplayRunNotifier?.cancel(it)
            },
            onEmergencyStopRequested = {
                controlInterruptReason.compareAndSet(null, "emergency_stop")
                if ((session as? VirtualDisplaySession)?.state?.value == VirtualDisplaySessionState.OUTCOME_UNKNOWN) {
                    controlInterruptOutcomeUnknown.set(true)
                }
                operations.stop(ownerRun)
                (session as? VirtualDisplaySession)?.invalidate(
                    reason = "emergency_stop",
                    targetState = VirtualDisplaySessionState.SAFE_PAUSED,
                )
                runnerJobRef.get()?.cancel(CancellationException("virtual_display_emergency_stop"))
                operations.takeoverController?.finishSession(ownerRun)
                session.close("emergency_stop")
                virtualDisplayRunNotifier?.cancel(it)
            },
        )

        VirtualDisplayRunRegistry.register(activeRun)
        virtualDisplayRunNotifier?.showRunning(activeRun)

        var closeReason = "completed"
        var handedOffToSharedLifecycle = false
        try {
            if (!dryRun && runner.canExecute()) {
                // Launch strictly on the virtual display — ZERO context.startActivity on Display 0.
                val launched = session.launchTarget()
                if (!launched) {
                    val fault = virtualSessionFault(session)
                    val faultStatus = fault?.first ?: "SAFE_PAUSED"
                    val faultReason = fault?.second ?: "virtual_display_launch_failed"
                    closeReason = faultReason
                    return virtualFaultJson(
                        status = faultStatus,
                        packageName = packageName,
                        session = session,
                        reason = faultReason,
                    )
                }

                awaitVirtualTarget(session, packageName)?.let { (status, reason) ->
                    closeReason = reason
                    return virtualFaultJson(status, packageName, session, reason)
                }
                onVirtualRunStarted(ownerRun)
                if (allowScreenOff) tryEnableMainDisplayPowerOff(session)
            }

            virtualSessionFault(session)?.let { (faultStatus, faultReason) ->
                closeReason = faultReason
                return virtualFaultJson(
                    status = faultStatus,
                    packageName = packageName,
                    session = session,
                    reason = faultReason,
                )
            }

            val virtualScreenshotProvider = buildVirtualScreenshotProvider(session)
            val outcome: JsonObject = try {
                coroutineScope {
                    val job = async {
                        runner.run(
                            controller = session.controller,
                            packageName = packageName,
                            goal = goal,
                            texts = texts,
                            runKey = ownerRun,
                            maxSteps = maxSteps,
                            maxDurationMs = maxDurationMs,
                            dryRun = dryRun,
                            proposeNextAction = proposeNextAction,
                            hostPackageName = context.packageName,
                            autoReturnToHost = false,
                            returnToHostLauncher = null,
                            ocrMode = ocrMode,
                            screenshotProviderOverride = virtualScreenshotProvider,
                            ocrEngineOverride = virtualOcrEngine,
                            displayFaultProvider = { virtualSessionFault(session) },
                        )
                    }
                    runnerJobRef.set(job)
                    job.await()
                }
            } catch (ce: CancellationException) {
                val interruptReason = controlInterruptReason.get()
                if (interruptReason != null) {
                    currentCoroutineContext().ensureActive()
                    val faultStatus = if (controlInterruptOutcomeUnknown.get() ||
                        (session as? VirtualDisplaySession)?.state?.value == VirtualDisplaySessionState.OUTCOME_UNKNOWN
                    ) {
                        "outcome_unknown"
                    } else {
                        "SAFE_PAUSED"
                    }
                    closeReason = interruptReason
                    return virtualFaultJson(
                        status = faultStatus,
                        packageName = packageName,
                        session = session,
                        reason = interruptReason,
                    )
                }
                closeReason = "cancelled"
                throw ce
            }

            val postFault = virtualSessionFault(session)
            val reconciled = reconcileVirtualOutcome(outcome, session, postFault)
            closeReason = reconciled["status"]?.jsonPrimitive?.contentOrNull ?: "completed"
            if (!dryRun &&
                session is VirtualDisplaySession &&
                postFault == null &&
                closeReason == "completed" &&
                activeRun.controlState.value == app.amber.core.automation.display.VirtualDisplayRunControlState.RUNNING &&
                virtualOcrEngine != null
            ) {
                // Contract 2026-12-03 §4: keep the virtual display alive after run completion
                // until explicit user stop, 5 min idle timeout, or App exit.
                lateinit var liveHandle: ActiveVirtualDisplayRun
                suspend fun stopShared(expected: ActiveVirtualDisplayRun) {
                    if (SharedScreenDisplays.get(ownerRun)?.live !== expected) return
                    operations.stop(ownerRun)
                    SharedScreenDisplays.close(ownerRun, "user_control", expected)
                }
                liveHandle = ActiveVirtualDisplayRun(
                    runId = ownerRun,
                    packageName = packageName,
                    goal = goal,
                    session = session,
                    onPauseRequested = {
                        session.userPaused = true
                        virtualDisplayRunNotifier?.showRunning(liveHandle, true)
                    },
                    onResumeRequested = {
                        session.userPaused = false
                        virtualDisplayRunNotifier?.showRunning(it)
                    },
                    onTakeoverRequested = ::stopShared,
                    onEmergencyStopRequested = ::stopShared,
                )
                SharedScreenDisplays.register(
                    SharedScreenDisplay(
                        live = liveHandle,
                        width = session.width,
                        height = session.height,
                        ocr = virtualOcrEngine,
                        screenshot = {
                            SharedScreenDisplays.touch(ownerRun)
                            when (val shot = virtualScreenshotProvider("virtual_screen")) {
                                is ScreenshotAttempt.Skipped -> screenFault("unavailable", shot.reason)
                                is ScreenshotAttempt.Attached -> {
                                    val file = withContext(Dispatchers.IO) {
                                        processCaptures.capture(ownerRun, shot.asset.data)
                                    }
                                    app.amber.core.automation.display.VirtualDisplayLastFrameCache.recordJpeg(
                                        sessionId = ownerRun,
                                        jpegBytes = shot.asset.data,
                                        filePath = file.absolutePath,
                                    )
                                    textJson {
                                        put("status", "captured")
                                        put("run_id", ownerRun)
                                        put("display_mode", "virtual")
                                        put("path", file.absolutePath)
                                        put("width", shot.asset.widthPx)
                                        put("height", shot.asset.heightPx)
                                        put("size_bytes", file.length())
                                    } + UIMessagePart.Image(android.net.Uri.fromFile(file).toString())
                                }
                            }
                        },
                        sessionFault = {
                            if (packageName !in allowedPackages()) "SAFE_PAUSED" to "package_not_allowed"
                            else virtualSessionFault(session)
                        },
                        notifier = virtualDisplayRunNotifier,
                    ),
                )
                virtualDisplayRunNotifier?.showRunning(liveHandle)
                handedOffToSharedLifecycle = true
            }
            return listOf(UIMessagePart.Text(reconciled.toString()))
        } finally {
            if (!handedOffToSharedLifecycle) {
                withContext(NonCancellable) {
                    app.amber.core.automation.display.VirtualDisplayLastFrameCache.captureFromSource(
                        ownerRun,
                        activeRun.frameSource,
                    )
                    runCatching { virtualOcrEngine?.close() }
                    VirtualDisplayRunRegistry.unregister(ownerRun, activeRun)
                    virtualDisplayRunNotifier?.cancel(activeRun)
                    runCatching { session.close(closeReason) }
                }
            }
        }
    }

    private suspend fun awaitVirtualTarget(session: PhoneDisplaySession, pkg: String): Pair<String, String>? {
        val virtual = session as? VirtualDisplaySession
        val attempts = virtualLaunchObserveRetries.coerceAtLeast(1)
        repeat(attempts) { attempt ->
            if (virtual != null && !virtual.isGenerationValid) {
                return virtualSessionFault(session) ?: ("SAFE_PAUSED" to "virtual_display_paused")
            }
            // Before the first app frame, the new display and the splash can both be solid black.
            // Keep all input and capture out of the startup wait.
            if (virtual == null || virtual.frameSource.latestStats.value?.unobservable == false) {
                val observed = withContext(Dispatchers.Main.immediate) {
                    if (virtual != null) virtual.controller.observedTargetPackage()
                    else session.controller.captureScreenSnapshot()?.packageName
                }
                if (observed == pkg) return null
            }
            if (attempt + 1 < attempts) delay(virtualLaunchObserveDelayMs)
        }
        return virtualSessionFault(session) ?: ("SAFE_PAUSED" to "virtual_display_target_not_observed")
    }

    private fun virtualSessionFault(session: PhoneDisplaySession): Pair<String, String>? {
        val vd = session as? VirtualDisplaySession ?: return null
        val frameStats = vd.frameSource.latestStats.value
        if (frameStats?.unobservable == true && vd.state.value == VirtualDisplaySessionState.OPEN) {
            vd.invalidate("virtual_display_frame_unobservable", VirtualDisplaySessionState.UNOBSERVABLE)
        }
        return when (vd.state.value) {
            VirtualDisplaySessionState.OPEN -> null
            VirtualDisplaySessionState.SAFE_PAUSED ->
                "SAFE_PAUSED" to (vd.invalidationReason ?: "virtual_display_paused")
            VirtualDisplaySessionState.OUTCOME_UNKNOWN ->
                "outcome_unknown" to (vd.invalidationReason ?: "virtual_display_outcome_unknown")
            VirtualDisplaySessionState.UNOBSERVABLE ->
                "UNOBSERVABLE" to (vd.invalidationReason ?: "virtual_display_unobservable")
            VirtualDisplaySessionState.CLOSED ->
                "SAFE_PAUSED" to (vd.invalidationReason ?: "virtual_display_closed")
        }
    }

    private fun reconcileVirtualOutcome(
        outcome: JsonObject,
        session: PhoneDisplaySession,
        fault: Pair<String, String>?,
    ): JsonObject {
        val existingStatus = outcome["status"]?.jsonPrimitive?.contentOrNull
        val overrides = linkedMapOf<String, JsonPrimitive>(
            "display_mode" to JsonPrimitive("virtual"),
            "display_id" to JsonPrimitive(session.displayId),
            "display_generation" to JsonPrimitive(session.generation),
            "auto_return_to_host" to JsonPrimitive(false),
        )
        if (fault != null &&
            existingStatus != "SAFE_PAUSED" &&
            existingStatus != "outcome_unknown" &&
            existingStatus != "UNOBSERVABLE"
        ) {
            overrides["status"] = JsonPrimitive(fault.first)
            overrides["reason"] = JsonPrimitive(fault.second)
            overrides["goal_verified"] = JsonPrimitive(false)
        }
        if (existingStatus == "disabled") overrides["remedy"] = JsonPrimitive(directGuidance)
        return JsonObject(outcome + overrides)
    }

    internal fun buildVirtualScreenshotProvider(
        session: PhoneDisplaySession,
    ): (suspend (reference: String) -> ScreenshotAttempt) {
        val virtual = session as? VirtualDisplaySession
        val frameSource = virtual?.frameSource
        return provider@{ reference ->
            if (frameSource == null) {
                return@provider ScreenshotAttempt.Skipped("virtual_frame_source_unavailable")
            }
            if (frameSource.latestStats.value?.unobservable == true) {
                virtual.markUnobservable("virtual_display_frame_unobservable")
                return@provider ScreenshotAttempt.Skipped("virtual_display_unobservable")
            }
            if (virtual.controller.observedTargetPackage() == null) {
                return@provider ScreenshotAttempt.Skipped("virtual_display_target_not_observed")
            }
            withContext(Dispatchers.Default) {
                val bitmap = frameSource.copyLatestBitmap() ?: return@withContext ScreenshotAttempt.Skipped("virtual_frame_not_ready")
                var scaled = bitmap
                try {
                    scaled = scaleBitmapWithinMaxEdge(bitmap, JevLimits.MAX_IMAGE_EDGE_PX)
                    if (minOf(scaled.width, scaled.height) < JevLimits.MIN_IMAGE_EDGE_PX) {
                        return@withContext ScreenshotAttempt.Skipped("image_edge_out_of_range")
                    }
                    val out = ByteArrayOutputStream()
                    if (!scaled.compress(Bitmap.CompressFormat.JPEG, 85, out)) {
                        return@withContext ScreenshotAttempt.Skipped("image_encode_failed")
                    }
                    ScreenshotAttempt.Attached(
                        JevImageAsset(
                            reference = reference,
                            format = "jpeg",
                            data = out.toByteArray(),
                            widthPx = scaled.width,
                            heightPx = scaled.height,
                        ),
                    )
                } finally {
                    if (scaled !== bitmap) scaled.recycle()
                    bitmap.recycle()
                }
            }
        }
    }

    private fun scaleBitmapWithinMaxEdge(bitmap: Bitmap, maxEdge: Int): Bitmap {
        val longest = maxOf(bitmap.width, bitmap.height)
        if (longest <= maxEdge) return bitmap
        val scale = maxEdge.toDouble() / longest
        return Bitmap.createScaledBitmap(
            bitmap,
            (bitmap.width * scale).roundToInt().coerceAtLeast(1),
            (bitmap.height * scale).roundToInt().coerceAtLeast(1),
            true,
        )
    }

    private fun buildVirtualOcrEngine(session: PhoneDisplaySession): DefaultScreenOcrEngine? {
        val vd = session as? VirtualDisplaySession ?: return null
        return DefaultScreenOcrEngine(
            displaySizeProvider = { vd.width to vd.height },
            screenshotProvider = screenshot@{ _, _ ->
                if (vd.frameSource.latestStats.value?.unobservable == true) {
                    vd.markUnobservable("virtual_display_frame_unobservable")
                    null
                } else {
                    if (vd.controller.observedTargetPackage() == null) return@screenshot null
                    val bitmap = withContext(Dispatchers.Default) { vd.frameSource.copyLatestBitmap() }
                    bitmap?.let {
                        CapturedScreenBitmap(
                            bitmap = it,
                            source = "virtual_display",
                            width = it.width,
                            height = it.height,
                        )
                    }
                }
            },
            recognizerId = ScreenOcrCapabilities.RECOGNIZER_ID,
            ownedRecognizer = MlKitScreenTextRecognizer(),
        )
    }

    private fun displayUnavailableJson(
        packageName: String,
        requestedMode: String,
        reason: String,
    ): List<UIMessagePart> = textJson {
        put("status", "display_unavailable")
        put("display_mode", "virtual")
        put("requested_display_mode", requestedMode)
        put("package_name", packageName)
        put("reason", reason)
        put("fallback_attempted", false)
    }

    private fun virtualFaultJson(
        status: String,
        packageName: String,
        session: PhoneDisplaySession,
        reason: String,
    ): List<UIMessagePart> = textJson {
        put("status", status)
        put("display_mode", "virtual")
        put("display_id", session.displayId)
        put("display_generation", session.generation)
        put("package_name", packageName)
        put("reason", reason)
        put("goal_verified", false)
        put("returned_to_host", false)
    }

    private fun launchHostApp(service: app.amber.core.automation.AccessibilityController, hostPackageName: String): Boolean {
        val targetPkg = hostPackageName.trim().ifBlank { context.packageName }
        if (service.returnToHostApp(targetPkg)) {
            return true
        }
        return runCatching {
            val intent = if (targetPkg == context.packageName) {
                Intent(context, app.amber.agent.RouteActivity::class.java)
            } else {
                context.packageManager.getLaunchIntentForPackage(targetPkg)
            } ?: return@runCatching false
            intent.addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP or
                    Intent.FLAG_ACTIVITY_CLEAR_TOP
            )
            context.startActivity(intent)
            true
        }.getOrDefault(false)
    }
}
