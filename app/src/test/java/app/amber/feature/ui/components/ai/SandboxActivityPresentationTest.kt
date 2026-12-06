package app.amber.feature.ui.components.ai

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Color
import androidx.test.core.app.ApplicationProvider
import app.amber.ai.ui.ToolApprovalState
import app.amber.ai.ui.UIMessagePart
import app.amber.core.automation.AccessibilityController
import app.amber.core.automation.display.ActiveVirtualDisplayRun
import app.amber.core.automation.display.PhoneDisplayMode
import app.amber.core.automation.display.PhoneDisplaySession
import app.amber.core.settings.AgentOperationPreviewMode
import app.amber.core.settings.AgentRuntimeSetting
import app.amber.core.settings.VirtualDisplayWindowMode
import app.amber.core.utils.JsonInstant
import app.amber.feature.runtime.SandboxActivityUiState
import app.amber.feature.runtime.ToolActivityStatus
import app.amber.feature.ui.pages.chat.SandboxToolsSnapshot
import app.amber.feature.ui.pages.chat.deriveSandboxActivities
import app.amber.feature.ui.pages.chat.resolveSandboxProjectionTimeline
import app.amber.feature.ui.pages.chat.shouldShowDockedVirtualDisplaySlot
import app.amber.feature.ui.pages.phoneuse.shouldShowFloatingVirtualDisplayWindow
import app.amber.feature.webview.WebViewOperationState
import app.amber.feature.webview.WebViewOperationStore
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class SandboxActivityPresentationTest {
    @get:Rule
    val files = TemporaryFolder()

    @Test
    fun previewMatchesTheCurrentToolOrANormalizedNavigationUrl() {
        val state = WebViewOperationState(
            loadId = "load-2",
            toolCallId = "tool-2",
            requestedUrl = "https://example.com/start/",
            committedUrl = "https://example.com/result/#section",
        )

        assertTrue(state.matchesPreview("tool-2", "https://different.example"))
        assertTrue(state.matchesPreview("other-tool", "https://example.com/start"))
        assertTrue(state.matchesPreview("", " https://example.com/result/#other ".normalizedWebPreviewUrl()))
        assertFalse(state.matchesPreview("tool-1", "https://different.example"))
        assertFalse(state.copy(loadId = "").matchesPreview("tool-2", "https://example.com/start"))
    }

    @Test
    fun previewUsesTheCurrentThumbnailOnlyWhenItBelongsToTheDisplayedOperation() {
        val current = files.newFile("current.png").apply { writeText("current image") }
        val previous = files.newFile("previous.png").apply { writeText("previous image") }
        val state = WebViewOperationState(
            thumbnailPath = current.absolutePath,
            lastGoodThumbnailPath = previous.absolutePath,
        )

        assertEquals(current, state.bestThumbnailFile(isCurrentPreview = true))
        assertEquals(previous, state.bestThumbnailFile(isCurrentPreview = false))
        current.writeText("")
        assertEquals(previous, state.bestThumbnailFile(isCurrentPreview = true))
        assertNull(state.copy(lastGoodThumbnailPath = File(files.root, "missing.png").absolutePath).bestThumbnailFile(true))
    }

    @Test
    fun previousThumbnailRemainsAvailableWithoutClaimingItsUrlIsTheCurrentPreview() {
        val store = WebViewOperationStore()
        val previousUrl = "https://a.example/page"
        val previousLoadId = store.open(previousUrl, toolCallId = "previous-tool")
        val previousThumbnail = files.newFile("previous-preview.png").apply { writeText("previous capture") }
        store.updateThumbnail(previousLoadId, previousUrl, previousThumbnail.absolutePath)
        val currentUrl = "https://b.example/page"
        val currentLoadId = store.open(currentUrl, toolCallId = "current-tool")
        val current = store.state.value

        assertEquals(currentLoadId, current.loadId)
        assertEquals(currentUrl, current.requestedUrl)
        assertEquals(previousUrl, current.lastGoodPreviewUrl)
        assertEquals(previousThumbnail, current.bestThumbnailFile(isCurrentPreview = false))
        assertFalse(current.matchesPreview("previous-tool", "$previousUrl/#history".normalizedWebPreviewUrl()))
        assertTrue(current.matchesPreview("current-tool", currentUrl))
    }

    @Test
    fun webPreviewUsesDirectInputBeforeOutputAndEncodesSearchQueries() {
        val web = activity("search_web", input = "Read https://input.example/page", output = "https://output.example")

        assertEquals("https://input.example/page", web.operationPreviewUrl())
        assertEquals("https://output.example", web.copy(inputPreview = "no URL").operationPreviewUrl())
        assertEquals("https://www.google.com/search?q=two+words", web.copy(inputPreview = "two words", outputTail = "").operationPreviewUrl())
        assertNull(web.copy(toolName = "terminal_execute").operationPreviewUrl())
    }

    @Test
    fun transientAndTerminalPreviewsKeepTheirDistinctKindsAndTextLimits() {
        assertEquals("webview", activity("webview_read").operationPreviewKind())
        assertEquals("workspace", activity("file_read").operationPreviewKind())
        assertEquals("runtime", activity("terminal_execute").operationPreviewKind())
        assertEquals("hello world…", "  hello\n world and more  ".compactForSandbox(12))
        assertEquals("example.com", "https://www.example.com/page".webHostPreview())
    }

    @Test
    fun blankCaptureDetectionRejectsTransparentAndWhiteFramesButKeepsDarkContent() {
        val bitmap = Bitmap.createBitmap(24, 24, Bitmap.Config.ARGB_8888)
        try {
            bitmap.eraseColor(Color.TRANSPARENT)
            assertTrue(bitmap.looksBlank())
            bitmap.eraseColor(Color.WHITE)
            assertTrue(bitmap.looksBlank())
            bitmap.eraseColor(Color.BLACK)
            assertFalse(bitmap.looksBlank())
        } finally {
            bitmap.recycle()
        }
    }

    @Test
    fun previewTileAndStatusCapsuleUsePlainLanguageAndNeverShowRawJson() {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val screenshotActivity = SandboxActivityUiState(
            toolCallId = "sc-1",
            toolName = "screen_screenshot",
            title = "截取屏幕",
            status = ToolActivityStatus.SUCCEEDED,
            inputPreview = "{}",
            outputTail = """{"status":"captured","displayId":7,"width":1080}""",
        )

        val capsuleTitle = screenshotActivity.sandboxStepDisplayTitle()
        assertEquals("正在看看页面内容", capsuleTitle)
        assertFalse(capsuleTitle.contains("screen_screenshot"))
        assertFalse(capsuleTitle.contains("截取屏幕"))

        val previewText = screenshotActivity.operationPreviewText(context)
        assertFalse("Preview mini window must never render raw JSON braces: $previewText", previewText.contains("{"))
        assertFalse("Preview mini window must never render raw JSON keys: $previewText", previewText.contains("\"status\""))
        assertTrue(previewText.contains("正在看看页面内容"))
    }

    @Test
    fun deriveSandboxActivitiesUsesNaturalTitlesAndPreservesRecoveredToolLookupSuccess() {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val tools = listOf(
            UIMessagePart.Tool(
                toolCallId = "t1",
                toolName = "screen_read_ui",
                input = "{}",
                output = listOf(UIMessagePart.Text("""{"status":"failed","source":"tool_lookup","message":"未公开该工具"}""")),
                approvalState = ToolApprovalState.Approved,
            ),
            UIMessagePart.Tool(
                toolCallId = "t2",
                toolName = "tool_search",
                input = """{"query":"screen"}""",
                output = listOf(UIMessagePart.Text("""{"status":"ok","expanded_tools":["screen_read_ui"]}""")),
                approvalState = ToolApprovalState.Approved,
            ),
            UIMessagePart.Tool(
                toolCallId = "t3",
                toolName = "screen_read_ui",
                input = """{"display_title":"查看全部@结果"}""",
                output = listOf(
                    UIMessagePart.Text("""{"status":"ok"}"""),
                    UIMessagePart.Image(url = "file:///tmp/shot.png"),
                ),
                approvalState = ToolApprovalState.Approved,
            ),
        )

        val derived = SandboxToolsSnapshot(conversationId = "conv-1", tools = tools)
            .deriveSandboxActivities(loading = false, processingStatus = null, context = context)

        assertEquals(3, derived.size)
        // Recovered tool_lookup failure must be promoted to SUCCEEDED rather than false red FAILED.
        assertEquals(ToolActivityStatus.SUCCEEDED, derived[0].status)
        assertEquals("正在准备一下", derived[1].title)
        assertEquals("查看全部@结果", derived[2].title)
        assertEquals("file:///tmp/shot.png", derived[2].previewImageUrl)
        assertEquals("", derived[0].inputPreview)
        assertTrue(derived.none { it.title.contains("执行工具") || it.title.contains("screen_read_ui") })
    }

    @Test
    fun virtualDisplayWindowModeDefaultsPersistsAndRoutesFloatingVsDockedPreview() {
        val defaultRuntime = AgentRuntimeSetting()
        assertEquals(VirtualDisplayWindowMode.FLOATING, defaultRuntime.virtualDisplayWindowMode)

        val dockedRuntime = defaultRuntime.copy(virtualDisplayWindowMode = VirtualDisplayWindowMode.DOCKED)
        val encoded = JsonInstant.encodeToString(AgentRuntimeSetting.serializer(), dockedRuntime)
        assertTrue(encoded.contains("\"docked\""))
        val decoded = JsonInstant.decodeFromString(AgentRuntimeSetting.serializer(), encoded)
        assertEquals(VirtualDisplayWindowMode.DOCKED, decoded.virtualDisplayWindowMode)

        // Legacy AgentOperationPreviewMode still deserializes cleanly for stored configs.
        val legacyAlwaysJson = """{"operationPreviewMode":"always","virtualDisplayWindowMode":"floating"}"""
        val legacyDecoded = JsonInstant.decodeFromString(AgentRuntimeSetting.serializer(), legacyAlwaysJson)
        assertEquals(AgentOperationPreviewMode.ALWAYS, legacyDecoded.operationPreviewMode)
        assertEquals(VirtualDisplayWindowMode.FLOATING, legacyDecoded.virtualDisplayWindowMode)

        val run = ActiveVirtualDisplayRun(
            runId = "vd-1",
            packageName = "com.xingin.xhs",
            goal = "翻看最新消息",
            session = object : PhoneDisplaySession {
                override val mode: PhoneDisplayMode = PhoneDisplayMode.VIRTUAL
                override val displayId: Int = 9
                override val generation: Long = 1L
                override val controller: AccessibilityController get() = error("unused")
                override suspend fun launchTarget(): Boolean = true
                override suspend fun close(reason: String) = Unit
            },
            frameSource = null,
            onPauseRequested = {},
            onResumeRequested = {},
            onEmergencyStopRequested = {},
        )

        // FLOATING (not docked): shows ONLY floating window; bottom docked slot stays completely hidden
        // even if legacy saved previewMode is ALWAYS (never two windows at once).
        assertTrue(shouldShowFloatingVirtualDisplayWindow(run, VirtualDisplayWindowMode.FLOATING, emptySet()))
        assertFalse(shouldShowDockedVirtualDisplaySlot(run, VirtualDisplayWindowMode.FLOATING, emptySet()))
        val floatingNotDockedTimeline = resolveSandboxProjectionTimeline(
            rawSandboxTimeline = listOf(activity("screen_read_ui")),
            hasMessages = true,
            previewMode = AgentOperationPreviewMode.ALWAYS,
            virtualDisplayWindowMode = VirtualDisplayWindowMode.FLOATING,
            activeVirtualDisplayRun = run,
            dockedVirtualDisplayRunIds = emptySet(),
            conversationId = "conv-1",
            idleActivityProvider = { activity("agent_idle") },
        )
        assertTrue(floatingNotDockedTimeline.isEmpty())

        // FLOATING manually minimized into dock: hides floating window, shows bottom docked slot,
        // and tapping opens enlarged live view (never engineering JSON sheet).
        assertFalse(shouldShowFloatingVirtualDisplayWindow(run, VirtualDisplayWindowMode.FLOATING, setOf("vd-1")))
        assertTrue(shouldShowDockedVirtualDisplaySlot(run, VirtualDisplayWindowMode.FLOATING, setOf("vd-1")))
        assertEquals(
            VirtualDisplayPreviewTapAction.OPEN_LIVE,
            resolveVirtualDisplayPreviewTapAction(run, VirtualDisplayWindowMode.FLOATING, setOf("vd-1")),
        )
        val manuallyDockedTimeline = resolveSandboxProjectionTimeline(
            rawSandboxTimeline = emptyList(),
            hasMessages = true,
            previewMode = AgentOperationPreviewMode.HIDDEN,
            virtualDisplayWindowMode = VirtualDisplayWindowMode.FLOATING,
            activeVirtualDisplayRun = run,
            dockedVirtualDisplayRunIds = setOf("vd-1"),
            conversationId = "conv-1",
            idleActivityProvider = { activity("agent_idle") },
        )
        assertEquals(1, manuallyDockedTimeline.size)
        assertEquals("正在翻看最新消息", manuallyDockedTimeline.single().title)

        // DOCKED: suppresses floating PiP, renders live thumbnail in docked slot,
        // and tapping opens full live view (never engineering JSON sheet).
        assertFalse(shouldShowFloatingVirtualDisplayWindow(run, VirtualDisplayWindowMode.DOCKED, emptySet()))
        assertTrue(shouldShowDockedVirtualDisplaySlot(run, VirtualDisplayWindowMode.DOCKED, emptySet()))
        assertTrue(shouldRenderVirtualDisplayInPreview(run, VirtualDisplayWindowMode.DOCKED, emptySet(), "agent_idle"))
        assertEquals(
            VirtualDisplayPreviewTapAction.OPEN_LIVE,
            resolveVirtualDisplayPreviewTapAction(run, VirtualDisplayWindowMode.DOCKED, emptySet()),
        )

        val dockedTimeline = resolveSandboxProjectionTimeline(
            rawSandboxTimeline = emptyList(),
            hasMessages = true,
            previewMode = AgentOperationPreviewMode.AUTO,
            virtualDisplayWindowMode = VirtualDisplayWindowMode.DOCKED,
            activeVirtualDisplayRun = run,
            dockedVirtualDisplayRunIds = emptySet(),
            conversationId = "conv-1",
            idleActivityProvider = { activity("agent_idle") },
        )
        assertEquals(1, dockedTimeline.size)
        assertEquals("正在翻看最新消息", dockedTimeline.single().title)

        // Once virtual display ends (activeVirtualDisplayRun == null), docked slot vanishes immediately
        // even if legacy previewMode == ALWAYS or DOCKED mode is selected.
        assertFalse(shouldShowDockedVirtualDisplaySlot(null, VirtualDisplayWindowMode.DOCKED, emptySet()))
        assertEquals(
            VirtualDisplayPreviewTapAction.NONE,
            resolveVirtualDisplayPreviewTapAction(null, VirtualDisplayWindowMode.DOCKED, emptySet()),
        )
        val endedDockedTimeline = resolveSandboxProjectionTimeline(
            rawSandboxTimeline = listOf(activity("screen_read_ui")),
            hasMessages = true,
            previewMode = AgentOperationPreviewMode.ALWAYS,
            virtualDisplayWindowMode = VirtualDisplayWindowMode.DOCKED,
            activeVirtualDisplayRun = null,
            dockedVirtualDisplayRunIds = emptySet(),
            conversationId = "conv-1",
            idleActivityProvider = { activity("agent_idle") },
        )
        assertTrue(endedDockedTimeline.isEmpty())
    }

    @Test
    fun forceFloatingOverridesDockedModeAndDockedRunIdDuringVoiceCall() {
        val run = ActiveVirtualDisplayRun(
            runId = "vd-voice-1",
            packageName = "com.xingin.xhs",
            goal = "查一下天气",
            session = object : PhoneDisplaySession {
                override val mode: PhoneDisplayMode = PhoneDisplayMode.VIRTUAL
                override val displayId: Int = 11
                override val generation: Long = 1L
                override val controller: AccessibilityController get() = error("unused")
                override suspend fun launchTarget(): Boolean = true
                override suspend fun close(reason: String) = Unit
            },
            frameSource = null,
            onPauseRequested = {},
            onResumeRequested = {},
            onEmergencyStopRequested = {},
        )

        // Voice call active (forceFloating = true): DOCKED mode and previously docked runId still show floating window.
        assertTrue(shouldShowFloatingVirtualDisplayWindow(run, VirtualDisplayWindowMode.DOCKED, emptySet(), forceFloating = true))
        assertTrue(shouldShowFloatingVirtualDisplayWindow(run, VirtualDisplayWindowMode.FLOATING, setOf("vd-voice-1"), forceFloating = true))
        assertTrue(shouldShowFloatingVirtualDisplayWindow(run, VirtualDisplayWindowMode.DOCKED, setOf("vd-voice-1"), forceFloating = true))
        assertFalse(shouldShowFloatingVirtualDisplayWindow(null, VirtualDisplayWindowMode.DOCKED, emptySet(), forceFloating = true))

        // Voice call ended (forceFloating = false): restores DOCKED / dockedRunIds suppression without mutating settings.
        assertFalse(shouldShowFloatingVirtualDisplayWindow(run, VirtualDisplayWindowMode.DOCKED, emptySet(), forceFloating = false))
        assertFalse(shouldShowFloatingVirtualDisplayWindow(run, VirtualDisplayWindowMode.FLOATING, setOf("vd-voice-1"), forceFloating = false))

        // Foldable wide split-pane DOCKED mode routes to right-pane 4th tab and suppresses left composer slot.
        assertTrue(
            app.amber.feature.ui.pages.chat.shouldDockVirtualDisplayInWideStage(
                isInlineSplitPane = true,
                activeVirtualDisplayRun = run,
                virtualDisplayWindowMode = VirtualDisplayWindowMode.DOCKED,
                dockedVirtualDisplayRunIds = emptySet(),
                forceFloating = false,
            ),
        )
        assertFalse(
            app.amber.feature.ui.pages.chat.shouldDockVirtualDisplayInWideStage(
                isInlineSplitPane = true,
                activeVirtualDisplayRun = run,
                virtualDisplayWindowMode = VirtualDisplayWindowMode.DOCKED,
                dockedVirtualDisplayRunIds = emptySet(),
                forceFloating = true,
            ),
        )
        assertFalse(
            app.amber.feature.ui.pages.chat.shouldDockVirtualDisplayInWideStage(
                isInlineSplitPane = false,
                activeVirtualDisplayRun = run,
                virtualDisplayWindowMode = VirtualDisplayWindowMode.DOCKED,
                dockedVirtualDisplayRunIds = emptySet(),
            ),
        )
        assertFalse(
            shouldShowDockedVirtualDisplaySlot(
                activeVirtualDisplayRun = run,
                virtualDisplayWindowMode = VirtualDisplayWindowMode.DOCKED,
                dockedVirtualDisplayRunIds = emptySet(),
                dockedInWideStage = true,
            ),
        )
    }

    @Test
    fun formatDockedVirtualDisplayAppLabelHandlesCjkEnglishSuffixesAndPackageFallback() {
        // Short Chinese app names remain intact.
        assertEquals("小红书", formatDockedVirtualDisplayAppLabel("小红书"))
        assertEquals("哔哩哔哩", formatDockedVirtualDisplayAppLabel("哔哩哔哩"))
        assertEquals("京东", formatDockedVirtualDisplayAppLabel("京东"))
        assertEquals("淘宝", formatDockedVirtualDisplayAppLabel("淘宝"))
        assertEquals("QQ音乐", formatDockedVirtualDisplayAppLabel("QQ音乐"))

        // Long Chinese names strip edition suffixes/subtitles/parens and keep at most 4 core chars without ellipsis.
        assertEquals("小米办公", formatDockedVirtualDisplayAppLabel("小米办公 Pro"))
        assertEquals("小米办公", formatDockedVirtualDisplayAppLabel("小米办公Pro"))
        assertEquals("小米办公", formatDockedVirtualDisplayAppLabel("小米办公 专业版"))
        assertEquals("支付宝", formatDockedVirtualDisplayAppLabel("支付宝（中国）"))
        assertEquals("抖音", formatDockedVirtualDisplayAppLabel("抖音极速版"))
        assertEquals("高德地图", formatDockedVirtualDisplayAppLabel("高德地图导航"))
        assertEquals("高德地图", formatDockedVirtualDisplayAppLabel("高德地图 - 导航打车"))
        assertEquals("中国工商", formatDockedVirtualDisplayAppLabel("中国工商银行"))

        // Pure English names display cleanly in single line.
        assertEquals("Chrome", formatDockedVirtualDisplayAppLabel("Chrome"))
        assertEquals("Slack", formatDockedVirtualDisplayAppLabel("Slack"))
        assertEquals("Settings", formatDockedVirtualDisplayAppLabel("Settings"))
        assertEquals("WhatsApp", formatDockedVirtualDisplayAppLabel("WhatsApp"))
        assertEquals("Instagr…", formatDockedVirtualDisplayAppLabel("Instagram"))

        // Package names and blank/null values never leak raw package IDs and fall back cleanly.
        assertEquals("虚拟屏", formatDockedVirtualDisplayAppLabel("com.xiaomi.work"))
        assertEquals("虚拟屏", formatDockedVirtualDisplayAppLabel("com.xingin.xhs"))
        assertEquals("虚拟屏", formatDockedVirtualDisplayAppLabel("app.amber.agent"))
        assertEquals("虚拟屏", formatDockedVirtualDisplayAppLabel(""))
        assertEquals("虚拟屏", formatDockedVirtualDisplayAppLabel("   "))
        assertEquals("虚拟屏", formatDockedVirtualDisplayAppLabel(null))
        assertEquals("Virtual", formatDockedVirtualDisplayAppLabel("com.xiaomi.work", fallback = "Virtual"))
    }

    private fun activity(tool: String, input: String = "", output: String = "") = SandboxActivityUiState(
        toolCallId = "tool-2",
        toolName = tool,
        title = "Tool operation",
        status = ToolActivityStatus.RUNNING,
        inputPreview = input,
        outputTail = output,
    )
}
