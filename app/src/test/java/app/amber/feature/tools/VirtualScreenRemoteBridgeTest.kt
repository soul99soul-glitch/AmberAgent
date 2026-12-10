package app.amber.feature.tools

import android.app.Application
import app.amber.ai.core.InputSchema
import app.amber.ai.core.Tool
import app.amber.ai.ui.UIMessagePart
import app.amber.core.automation.AccessibilityController
import app.amber.core.automation.AccessibilityTextMatch
import app.amber.core.automation.RemoteScreenFastPathHints
import app.amber.core.automation.ScreenOcrEngine
import app.amber.core.automation.ScreenOcrMode
import app.amber.core.automation.ScreenOcrObservation
import app.amber.core.automation.ScreenSnapshot
import app.amber.core.automation.ScreenTreeCoverageAnalyzer
import app.amber.core.automation.display.ActiveVirtualDisplayRun
import app.amber.core.automation.display.PhoneDisplayMode
import app.amber.core.automation.display.PhoneDisplaySession
import app.amber.core.automation.display.VirtualDisplayCompatibility
import app.amber.core.automation.display.VirtualDisplayRunRegistry
import app.amber.core.jev.JevImageAsset
import app.amber.core.jev.ScreenshotAttempt
import app.amber.feature.macgateway.AndroidDeviceToolExecutor
import app.amber.feature.macgateway.DeviceToolContract
import app.amber.feature.macgateway.DeviceToolSpec
import app.amber.feature.macgateway.MacGatewayWireJson
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class VirtualScreenRemoteBridgeTest {

    @Before
    fun setUp() {
        VirtualDisplayRunRegistry.clearForTest()
        SharedScreenDisplays.resetForTest()
    }

    @After
    fun tearDown() {
        VirtualDisplayRunRegistry.clearForTest()
        SharedScreenDisplays.resetForTest()
    }

    @Test
    fun openReusesExistingActiveLocalRunInsteadOfOpeningSecondDisplay() = runBlocking {
        val controller = RecordingAccessibilityController()
        val session = FakePhoneDisplaySession(displayId = 7, controller = controller)
        val existingRun = ActiveVirtualDisplayRun(
            runId = "local-run-coolapk",
            packageName = "com.coolapk.market",
            goal = "酷安",
            session = session,
        )
        registerSharedRun(existingRun, width = 720, height = 1280)

        var openToolInvoked = false
        val bridge = createBridge(
            allowedPackages = listOf("com.coolapk.market", "tv.danmaku.bili"),
            toolsProvider = { _ ->
                listOf(
                    fakeTool("screen_open_app") {
                        openToolInvoked = true
                        error("should not open a new display when matching active run exists")
                    },
                )
            },
        )

        val result = bridge.runVirtualScreenTask(
            args = buildJsonObject {
                put("action", "open")
                put("appPackage", "com.coolapk.market")
            },
            timeoutMs = 10_000L,
        ) as VirtualScreenRemoteResult.JsonOutcome

        assertEquals(DeviceToolContract.STATUS_OK, result.status)
        assertFalse(openToolInvoked)
        assertEquals("local-run-coolapk", result.payload["runId"]?.jsonPrimitive?.content)
        assertEquals("com.coolapk.market", result.payload["packageName"]?.jsonPrimitive?.content)
        assertEquals("true", result.payload["reused"]?.jsonPrimitive?.content)
        assertNotNull(result.screenshot)
        assertEquals(720, result.payload["coordinateSpace"]?.jsonObject?.get("width")?.jsonPrimitive?.int)
        assertEquals(1280, result.payload["coordinateSpace"]?.jsonObject?.get("height")?.jsonPrimitive?.int)
        // Reused local run stays alive and registered.
        assertNotNull(VirtualDisplayRunRegistry.get("local-run-coolapk"))
        assertFalse(session.closed)
    }

    @Test
    fun openReplacesIdleParkedDisplayWhenSwitchingToAnotherAllowlistedApp() = runBlocking {
        val oldSession = FakePhoneDisplaySession(displayId = 7, controller = RecordingAccessibilityController())
        val oldRun = ActiveVirtualDisplayRun(
            runId = "local-run-coolapk",
            packageName = "com.coolapk.market",
            goal = "酷安",
            session = oldSession,
        )
        registerSharedRun(oldRun, width = 720, height = 1280)

        var openedPackage: String? = null
        val bridge = createBridge(
            allowedPackages = listOf("com.coolapk.market", "tv.danmaku.bili"),
            toolsProvider = { runId ->
                listOf(
                    fakeTool("screen_open_app") { input ->
                        openedPackage = input.jsonObject["package_name"]?.jsonPrimitive?.content
                        val nextSession = FakePhoneDisplaySession(displayId = 9, controller = RecordingAccessibilityController())
                        registerSharedRun(
                            ActiveVirtualDisplayRun(runId, openedPackage!!, openedPackage!!, nextSession),
                            width = 720,
                            height = 1280,
                        )
                        listOf(
                            UIMessagePart.Text(
                                buildJsonObject {
                                    put("status", "opened")
                                    put("run_id", runId)
                                    put("package_name", openedPackage!!)
                                    put("display_mode", "virtual")
                                }.toString(),
                            ),
                        )
                    },
                )
            },
        )

        val result = bridge.runVirtualScreenTask(
            args = buildJsonObject {
                put("action", "open")
                put("appPackage", "tv.danmaku.bili")
            },
            timeoutMs = 10_000L,
        ) as VirtualScreenRemoteResult.JsonOutcome

        assertEquals(DeviceToolContract.STATUS_OK, result.status)
        assertEquals("tv.danmaku.bili", openedPackage)
        assertTrue(oldSession.closed)
        assertNull(VirtualDisplayRunRegistry.get("local-run-coolapk"))
        assertNotNull(result.screenshot)
    }

    @Test
    fun openReturnsBusyErrorNotUnsupportedWhenAnotherRunIsActivelyInFlight() = runBlocking {
        val activeSession = FakePhoneDisplaySession(displayId = 7, controller = RecordingAccessibilityController())
        val activeRun = ActiveVirtualDisplayRun(
            runId = "active-goal-run",
            packageName = "com.coolapk.market",
            goal = "搜索小米18",
            session = activeSession,
        )
        // Registered in VirtualDisplayRunRegistry without SharedScreenDisplays parking (in-flight goal).
        VirtualDisplayRunRegistry.register(activeRun)

        val bridge = createBridge(
            allowedPackages = listOf("com.coolapk.market", "tv.danmaku.bili"),
            isOperationActive = { true },
        )

        val result = bridge.runVirtualScreenTask(
            args = buildJsonObject {
                put("action", "open")
                put("appPackage", "tv.danmaku.bili")
            },
            timeoutMs = 10_000L,
        ) as VirtualScreenRemoteResult.JsonOutcome

        assertEquals(DeviceToolContract.STATUS_ERROR, result.status)
        assertEquals("device_busy", result.payload["reason"]?.jsonPrimitive?.content)
        assertFalse(activeSession.closed)
    }

    @Test
    fun runWithoutJevReturnsExplicitErrorWithGuidanceAndPreservesActiveRun() = runBlocking {
        val session = FakePhoneDisplaySession(displayId = 7, controller = RecordingAccessibilityController())
        val run = ActiveVirtualDisplayRun("local-run-1", "com.coolapk.market", "酷安", session)
        registerSharedRun(run, width = 720, height = 1280)

        val bridge = createBridge(
            allowedPackages = listOf("com.coolapk.market"),
            hasJev = { false },
        )

        val result = bridge.runVirtualScreenTask(
            args = buildJsonObject {
                put("action", "run")
                put("appPackage", "com.coolapk.market")
                put("instruction", "搜小米 18 并读结果")
            },
            timeoutMs = 10_000L,
        ) as VirtualScreenRemoteResult.JsonOutcome

        assertEquals(DeviceToolContract.STATUS_ERROR, result.status)
        assertEquals("jev_not_enabled", result.payload["reason"]?.jsonPrimitive?.content)
        assertEquals("local-run-1", result.payload["activeRunId"]?.jsonPrimitive?.content)
        assertTrue(result.payload["guidance"]?.jsonPrimitive?.content.orEmpty().contains("tap|swipe|type|key"))
        assertFalse(session.closed)
        assertNotNull(VirtualDisplayRunRegistry.get("local-run-1"))
    }

    @Test
    fun runWithJevEnabledReleasesIdleParkedRunAndReturnsCompletedWithScreenshot() = runBlocking {
        val oldSession = FakePhoneDisplaySession(displayId = 7, controller = RecordingAccessibilityController())
        registerSharedRun(
            ActiveVirtualDisplayRun("local-run-1", "com.coolapk.market", "酷安", oldSession),
            width = 720,
            height = 1280,
        )

        val bridge = createBridge(
            allowedPackages = listOf("com.coolapk.market"),
            hasJev = { true },
            toolsProvider = { runId ->
                listOf(
                    fakeTool("screen_run_goal") {
                        assertEquals(
                            RemoteScreenFastPathHints(300, 2000, true, 400, true),
                            currentCoroutineContext()[RemoteScreenFastPathHints],
                        )
                        val nextSession = FakePhoneDisplaySession(displayId = 8, controller = RecordingAccessibilityController())
                        registerSharedRun(
                            ActiveVirtualDisplayRun(runId, "com.coolapk.market", "搜小米 18", nextSession),
                            width = 720,
                            height = 1280,
                        )
                        listOf(
                            UIMessagePart.Text(
                                buildJsonObject {
                                    put("status", "completed")
                                    put("goal_verified", true)
                                }.toString(),
                            ),
                        )
                    },
                )
            },
        )

        val result = bridge.runVirtualScreenTask(
            args = buildJsonObject {
                put("action", "run")
                put("appPackage", "com.coolapk.market")
                put("instruction", "搜小米 18 并读结果")
                put("maxNodes", 300)
                put("treeTimeoutMs", 2000)
                put("lightweightTree", true)
                put("actionWaitMs", 400)
                put("reuseChangedSnapshot", true)
            },
            timeoutMs = 10_000L,
        ) as VirtualScreenRemoteResult.JsonOutcome

        assertEquals(DeviceToolContract.STATUS_OK, result.status)
        assertTrue(oldSession.closed)
        assertNotNull(result.screenshot)
        assertEquals(720, result.payload["coordinateSpace"]?.jsonObject?.get("width")?.jsonPrimitive?.int)
        assertEquals(1280, result.payload["coordinateSpace"]?.jsonObject?.get("height")?.jsonPrimitive?.int)
    }

    @Test
    fun mapToolOutcomeStatusDistinguishesLockedBusyDisabledAndUnsupported() {
        assertEquals(
            DeviceToolContract.STATUS_ERROR,
            VirtualScreenRemoteBridge.mapToolOutcomeStatus(
                buildJsonObject {
                    put("status", "display_unavailable")
                    put("reason", "display_bridge_unavailable:display_helper_session_busy")
                },
            ),
        )
        assertEquals(
            DeviceToolContract.STATUS_DEVICE_LOCKED,
            VirtualScreenRemoteBridge.mapToolOutcomeStatus(
                buildJsonObject {
                    put("status", "display_unavailable")
                    put("reason", "device_locked_or_screen_off")
                },
            ),
        )
        assertEquals(
            DeviceToolContract.STATUS_ERROR,
            VirtualScreenRemoteBridge.mapToolOutcomeStatus(
                buildJsonObject {
                    put("status", "disabled")
                    put("reason", "enable_jev_phone_actions")
                },
            ),
        )
        assertEquals(
            DeviceToolContract.STATUS_UNSUPPORTED,
            VirtualScreenRemoteBridge.mapToolOutcomeStatus(
                buildJsonObject {
                    put("status", "display_unavailable")
                    put("reason", "device_unsupported")
                },
            ),
        )
        assertEquals(
            DeviceToolContract.STATUS_UNSUPPORTED,
            VirtualScreenRemoteBridge.mapToolOutcomeStatus(
                buildJsonObject {
                    put("status", "display_unavailable")
                    put("reason", "api_below_34:33")
                },
            ),
        )
    }

    @Test
    fun controlActionsRequireActiveRunAndNeverOpenNewVirtualScreen() = runBlocking {
        var openCalled = false
        val bridge = createBridge(
            allowedPackages = listOf("com.coolapk.market"),
            toolsProvider = {
                listOf(
                    fakeTool("screen_open_app") {
                        openCalled = true
                        emptyList()
                    },
                )
            },
        )

        for (args in listOf(
            buildJsonObject { put("action", "tap"); put("x", 100); put("y", 200) },
            buildJsonObject { put("action", "swipe"); put("x1", 100); put("y1", 500); put("x2", 100); put("y2", 200) },
            buildJsonObject { put("action", "type"); put("text", "小米 18") },
            buildJsonObject { put("action", "key"); put("key", "back") },
        )) {
            val result = bridge.runVirtualScreenTask(args, 5_000L) as VirtualScreenRemoteResult.JsonOutcome
            assertEquals(DeviceToolContract.STATUS_ERROR, result.status)
            assertEquals("no_active_virtual_screen", result.payload["reason"]?.jsonPrimitive?.content)
        }
        assertFalse(openCalled)
    }

    @Test
    fun tapSwipeTypeAndKeyMapScreenshotCoordinatesAndReturnFreshScreenshot() = runBlocking {
        val controller = RecordingAccessibilityController()
        val session = FakePhoneDisplaySession(displayId = 11, controller = controller)
        registerSharedRun(
            ActiveVirtualDisplayRun("local-run-1", "com.coolapk.market", "酷安", session),
            width = 720,
            height = 1280,
        )

        val bridge = createBridge(
            allowedPackages = listOf("com.coolapk.market"),
            screenshotWidth = 720,
            screenshotHeight = 1280,
        )
        // Simulate latest screenshot returned at half scale (360x640) -> coordinates must map 2x to 720x1280.
        bridge.recordScreenshotSize("local-run-1", 360, 640)

        val tapResult = bridge.runVirtualScreenTask(
            args = buildJsonObject {
                put("action", "tap")
                put("x", 180)
                put("y", 320)
            },
            timeoutMs = 5_000L,
        ) as VirtualScreenRemoteResult.JsonOutcome

        assertEquals(DeviceToolContract.STATUS_OK, tapResult.status)
        assertEquals(1, controller.taps.size)
        assertEquals(360f, controller.taps.single().first, 0.01f)
        assertEquals(640f, controller.taps.single().second, 0.01f)
        assertNotNull(tapResult.screenshot)
        assertEquals(720, tapResult.payload["coordinateSpace"]?.jsonObject?.get("width")?.jsonPrimitive?.int)
        assertEquals(1280, tapResult.payload["coordinateSpace"]?.jsonObject?.get("height")?.jsonPrimitive?.int)

        // Post-tap screenshot updated coordinateSpace to 720x1280, so swipe uses 720x1280 directly.
        val swipeResult = bridge.runVirtualScreenTask(
            args = buildJsonObject {
                put("action", "swipe")
                put("x1", 360)
                put("y1", 900)
                put("x2", 360)
                put("y2", 300)
                put("durationMs", 420)
            },
            timeoutMs = 5_000L,
        ) as VirtualScreenRemoteResult.JsonOutcome

        assertEquals(DeviceToolContract.STATUS_OK, swipeResult.status)
        assertEquals(1, controller.swipes.size)
        assertEquals(420L, controller.swipes.single().durationMs)
        assertEquals(360f, controller.swipes.single().fromX, 0.01f)
        assertEquals(900f, controller.swipes.single().fromY, 0.01f)
        assertNotNull(swipeResult.screenshot)

        val typeResult = bridge.runVirtualScreenTask(
            args = buildJsonObject {
                put("action", "type")
                put("text", "小米 18 ")
            },
            timeoutMs = 5_000L,
        ) as VirtualScreenRemoteResult.JsonOutcome

        assertEquals(DeviceToolContract.STATUS_OK, typeResult.status)
        assertEquals(listOf("小米 18 "), controller.typedTexts)
        assertNotNull(typeResult.screenshot)

        val backResult = bridge.runVirtualScreenTask(
            args = buildJsonObject { put("action", "key"); put("key", "back") },
            timeoutMs = 5_000L,
        ) as VirtualScreenRemoteResult.JsonOutcome
        assertEquals(DeviceToolContract.STATUS_OK, backResult.status)
        assertEquals(1, controller.backCount)
        assertNotNull(backResult.screenshot)

        val enterResult = bridge.runVirtualScreenTask(
            args = buildJsonObject { put("action", "key"); put("key", "ENTER") },
            timeoutMs = 5_000L,
        ) as VirtualScreenRemoteResult.JsonOutcome
        assertEquals(DeviceToolContract.STATUS_OK, enterResult.status)
        assertEquals(1, controller.enterCount)
        assertNotNull(enterResult.screenshot)

        val homeResult = bridge.runVirtualScreenTask(
            args = buildJsonObject { put("action", "key"); put("key", "home") },
            timeoutMs = 5_000L,
        ) as VirtualScreenRemoteResult.JsonOutcome
        assertEquals(DeviceToolContract.STATUS_OK, homeResult.status)
        assertEquals(1, controller.homeCount)
        assertNotNull(homeResult.screenshot)
    }

    @Test
    fun tapSwipeTypeAndKeyRejectInvalidArgumentsAndOutOfBoundsCoordinates() = runBlocking {
        val controller = RecordingAccessibilityController()
        val session = FakePhoneDisplaySession(displayId = 11, controller = controller)
        registerSharedRun(
            ActiveVirtualDisplayRun("local-run-1", "com.coolapk.market", "酷安", session),
            width = 720,
            height = 1280,
        )
        val bridge = createBridge(allowedPackages = listOf("com.coolapk.market"))

        // Missing or non-numeric tap coords
        val missingCoord = bridge.runVirtualScreenTask(
            buildJsonObject { put("action", "tap"); put("x", 100) },
            5_000L,
        ) as VirtualScreenRemoteResult.JsonOutcome
        assertEquals(DeviceToolContract.STATUS_ERROR, missingCoord.status)
        assertEquals("invalid_coordinates", missingCoord.payload["reason"]?.jsonPrimitive?.content)

        // Out-of-bounds tap coords (x == width or negative)
        val oobTap = bridge.runVirtualScreenTask(
            buildJsonObject { put("action", "tap"); put("x", 720); put("y", 100) },
            5_000L,
        ) as VirtualScreenRemoteResult.JsonOutcome
        assertEquals(DeviceToolContract.STATUS_ERROR, oobTap.status)
        assertEquals("coordinates_out_of_bounds", oobTap.payload["reason"]?.jsonPrimitive?.content)
        assertEquals(720, oobTap.payload["coordinateSpace"]?.jsonObject?.get("width")?.jsonPrimitive?.int)

        val negTap = bridge.runVirtualScreenTask(
            buildJsonObject { put("action", "tap"); put("x", -1); put("y", 100) },
            5_000L,
        ) as VirtualScreenRemoteResult.JsonOutcome
        assertEquals(DeviceToolContract.STATUS_ERROR, negTap.status)
        assertEquals("coordinates_out_of_bounds", negTap.payload["reason"]?.jsonPrimitive?.content)

        // Invalid swipe duration
        val badSwipe = bridge.runVirtualScreenTask(
            buildJsonObject {
                put("action", "swipe")
                put("x1", 10); put("y1", 10); put("x2", 20); put("y2", 20)
                put("durationMs", 0)
            },
            5_000L,
        ) as VirtualScreenRemoteResult.JsonOutcome
        assertEquals(DeviceToolContract.STATUS_ERROR, badSwipe.status)
        assertEquals("invalid_duration_ms", badSwipe.payload["reason"]?.jsonPrimitive?.content)

        // Empty and overly long type text
        val emptyType = bridge.runVirtualScreenTask(
            buildJsonObject { put("action", "type"); put("text", "") },
            5_000L,
        ) as VirtualScreenRemoteResult.JsonOutcome
        assertEquals(DeviceToolContract.STATUS_ERROR, emptyType.status)
        assertEquals("missing_text", emptyType.payload["reason"]?.jsonPrimitive?.content)

        val longType = bridge.runVirtualScreenTask(
            buildJsonObject { put("action", "type"); put("text", "a".repeat(2_001)) },
            5_000L,
        ) as VirtualScreenRemoteResult.JsonOutcome
        assertEquals(DeviceToolContract.STATUS_ERROR, longType.status)
        assertEquals("text_too_long", longType.payload["reason"]?.jsonPrimitive?.content)

        // Missing and unsupported key
        val missingKey = bridge.runVirtualScreenTask(
            buildJsonObject { put("action", "key") },
            5_000L,
        ) as VirtualScreenRemoteResult.JsonOutcome
        assertEquals(DeviceToolContract.STATUS_ERROR, missingKey.status)
        assertEquals("missing_key", missingKey.payload["reason"]?.jsonPrimitive?.content)

        val badKey = bridge.runVirtualScreenTask(
            buildJsonObject { put("action", "key"); put("key", "power") },
            5_000L,
        ) as VirtualScreenRemoteResult.JsonOutcome
        assertEquals(DeviceToolContract.STATUS_ERROR, badKey.status)
        assertEquals("invalid_key", badKey.payload["reason"]?.jsonPrimitive?.content)

        assertTrue(controller.taps.isEmpty())
        assertTrue(controller.swipes.isEmpty())
        assertTrue(controller.typedTexts.isEmpty())
        assertEquals(0, controller.backCount + controller.homeCount + controller.enterCount)
    }

    @Test
    fun controlActionsDenyNonAllowlistedPackageMismatchOrPausedRun() = runBlocking {
        val controller = RecordingAccessibilityController()
        val session = FakePhoneDisplaySession(displayId = 11, controller = controller)
        val run = ActiveVirtualDisplayRun("local-run-1", "com.evil.unlisted", "unlisted", session)
        registerSharedRun(run, width = 720, height = 1280)

        val bridge = createBridge(allowedPackages = listOf("com.coolapk.market"))

        // Active run package is outside allowlist -> denied.
        val deniedUnlisted = bridge.runVirtualScreenTask(
            buildJsonObject { put("action", "tap"); put("x", 100); put("y", 100) },
            5_000L,
        ) as VirtualScreenRemoteResult.JsonOutcome
        assertEquals(DeviceToolContract.STATUS_DENIED, deniedUnlisted.status)
        assertEquals("package_not_in_allowlist", deniedUnlisted.payload["reason"]?.jsonPrimitive?.content)

        // Switch to allowlisted active run, test mismatched explicit package and paused run.
        VirtualDisplayRunRegistry.clearForTest()
        SharedScreenDisplays.resetForTest()
        val allowedRun = ActiveVirtualDisplayRun("local-run-2", "com.coolapk.market", "酷安", session)
        registerSharedRun(allowedRun, width = 720, height = 1280)

        val deniedExplicitUnlisted = bridge.runVirtualScreenTask(
            buildJsonObject {
                put("action", "type")
                put("appPackage", "com.evil.unlisted")
                put("text", "hi")
            },
            5_000L,
        ) as VirtualScreenRemoteResult.JsonOutcome
        assertEquals(DeviceToolContract.STATUS_DENIED, deniedExplicitUnlisted.status)
        assertEquals("package_not_in_allowlist", deniedExplicitUnlisted.payload["reason"]?.jsonPrimitive?.content)

        val bridgeMulti = createBridge(allowedPackages = listOf("com.coolapk.market", "tv.danmaku.bili"))
        val deniedMismatch = bridgeMulti.runVirtualScreenTask(
            buildJsonObject {
                put("action", "key")
                put("appPackage", "tv.danmaku.bili")
                put("key", "back")
            },
            5_000L,
        ) as VirtualScreenRemoteResult.JsonOutcome
        assertEquals(DeviceToolContract.STATUS_DENIED, deniedMismatch.status)
        assertEquals("package_mismatch", deniedMismatch.payload["reason"]?.jsonPrimitive?.content)

        allowedRun.pause()
        val deniedPaused = bridge.runVirtualScreenTask(
            buildJsonObject { put("action", "tap"); put("x", 100); put("y", 100) },
            5_000L,
        ) as VirtualScreenRemoteResult.JsonOutcome
        assertEquals(DeviceToolContract.STATUS_DENIED, deniedPaused.status)
        assertEquals("virtual_screen_paused", deniedPaused.payload["reason"]?.jsonPrimitive?.content)

        assertTrue(controller.taps.isEmpty())
        assertTrue(controller.typedTexts.isEmpty())
        assertEquals(0, controller.backCount)
    }

    @Test
    fun toolSpecsExposeStepByStepVirtualScreenActionsWithinByteCap() {
        val specs = AndroidDeviceToolExecutor.buildToolSpecsFor(DeviceToolContract.ANDROID_TOOLS)
        val encodedBytes = MacGatewayWireJson.encodeToString(ListSerializer(DeviceToolSpec.serializer()), specs)
            .toByteArray(Charsets.UTF_8).size
        assertTrue("toolSpecs must remain <= 16 KiB, got $encodedBytes", encodedBytes <= DeviceToolContract.MAX_TOOL_SPECS_BYTES)

        val runSpec = specs.firstOrNull { it.name == DeviceToolContract.TOOL_VIRTUAL_SCREEN_RUN }
        assertNotNull(runSpec)
        assertTrue(runSpec!!.description.contains("screenshot", ignoreCase = true))
        assertTrue(runSpec.description.contains("coordinateSpace"))
        val props = runSpec.parameters["properties"]!!.jsonObject
        val actionDesc = props["action"]!!.jsonObject["description"]!!.jsonPrimitive.content
        for (expected in listOf("status", "open", "run", "stop", "tap", "swipe", "type", "key")) {
            assertTrue("action spec missing $expected", actionDesc.contains(expected))
        }
        for (param in listOf("x", "y", "x1", "y1", "x2", "y2", "durationMs", "text", "key", "runId")) {
            assertNotNull("parameter missing: $param", props[param])
        }
    }

    private fun createBridge(
        allowedPackages: List<String>,
        toolsProvider: (String) -> List<Tool> = { emptyList() },
        isOperationActive: () -> Boolean = { false },
        hasJev: () -> Boolean = { false },
        lockAvailable: () -> Boolean = { true },
        screenshotWidth: Int = 720,
        screenshotHeight: Int = 1280,
    ): VirtualScreenRemoteBridge = VirtualScreenRemoteBridge(
        context = null,
        toolsProvider = toolsProvider,
        screenshotCapturer = {
            ScreenshotAttempt.Attached(
                JevImageAsset(
                    reference = "remote_virtual_screen",
                    format = "jpeg",
                    data = byteArrayOf(1, 2, 3, 4),
                    widthPx = screenshotWidth,
                    heightPx = screenshotHeight,
                ),
            )
        },
        isOperationActiveProvider = isOperationActive,
        hasJevPhoneConfigurationProvider = hasJev,
        withScreenLockProvider = { block ->
            if (!lockAvailable()) false to null else true to block()
        },
        accessibilityAvailableProvider = { true },
        virtualDisplayAllowedProvider = { true },
        virtualDisplayEnabledProvider = { true },
        virtualDisplayScreenOffEnabledProvider = { false },
        compatibilityProvider = { VirtualDisplayCompatibility.VERIFIED },
        allowedPackagesProvider = { allowedPackages },
        postActionDelayMs = 0L,
    )

    private fun registerSharedRun(
        run: ActiveVirtualDisplayRun,
        width: Int,
        height: Int,
    ) {
        SharedScreenDisplays.register(
            SharedScreenDisplay(
                live = run,
                width = width,
                height = height,
                ocr = NoOpOcrEngine,
                screenshot = { emptyList() },
                sessionFault = { null },
                notifier = null,
            ),
        )
    }

    private fun fakeTool(
        name: String,
        execute: suspend (kotlinx.serialization.json.JsonElement) -> List<UIMessagePart>,
    ): Tool = Tool(
        name = name,
        description = name,
        parameters = { InputSchema.Obj(properties = JsonObject(emptyMap())) },
        execute = execute,
    )

    private data class RecordedSwipe(
        val fromX: Float,
        val fromY: Float,
        val toX: Float,
        val toY: Float,
        val durationMs: Long,
    )

    private class RecordingAccessibilityController : AccessibilityController {
        val taps = mutableListOf<Pair<Float, Float>>()
        val swipes = mutableListOf<RecordedSwipe>()
        val typedTexts = mutableListOf<String>()
        var backCount = 0
        var homeCount = 0
        var enterCount = 0

        override suspend fun tap(x: Float, y: Float, durationMillis: Long): Boolean {
            taps += x to y
            return true
        }

        override suspend fun longPress(x: Float, y: Float, durationMillis: Long): Boolean = true

        override suspend fun swipe(fromX: Float, fromY: Float, toX: Float, toY: Float, durationMillis: Long): Boolean {
            swipes += RecordedSwipe(fromX, fromY, toX, toY, durationMillis)
            return true
        }

        override fun setFocusedText(text: String): Boolean {
            typedTexts += text
            return true
        }

        override fun dumpUiTree(maxNodes: Int): String = ""
        override fun findTextNodes(query: String, maxNodes: Int): List<AccessibilityTextMatch> = emptyList()
        override fun back(): Boolean {
            backCount++
            return true
        }

        override fun home(): Boolean {
            homeCount++
            return true
        }

        override fun pressEnter(): Boolean {
            enterCount++
            return true
        }
    }

    private class FakePhoneDisplaySession(
        override val displayId: Int,
        override val controller: AccessibilityController,
    ) : PhoneDisplaySession {
        override val mode: PhoneDisplayMode = PhoneDisplayMode.VIRTUAL
        override val generation: Long = 1L
        var closed: Boolean = false

        override suspend fun launchTarget(): Boolean = true

        override suspend fun close(reason: String) {
            closed = true
        }
    }

    private object NoOpOcrEngine : ScreenOcrEngine {
        override suspend fun observe(
            snapshot: ScreenSnapshot?,
            uiTreeDump: String,
            mode: ScreenOcrMode,
            forceReason: String?,
        ): ScreenOcrObservation = ScreenOcrObservation(
            mode = mode,
            triggered = false,
            triggerReason = "noop",
            coverage = ScreenTreeCoverageAnalyzer.analyze(snapshot),
            blocks = emptyList(),
            displayWidth = 720,
            displayHeight = 1280,
        )
    }
}
