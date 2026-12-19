package app.amber.feature.tools

import android.content.Context
import app.amber.ai.core.Tool
import app.amber.core.automation.DefaultScreenOcrEngine
import app.amber.core.automation.PhoneAutomationTakeoverController
import app.amber.core.automation.ScreenCaptureManager
import app.amber.core.automation.ScreenProcessCaptures
import app.amber.core.automation.ScreenOcrEngine
import app.amber.core.automation.display.PhoneDisplaySessionFactory
import app.amber.core.automation.display.VirtualDisplayProbeStore
import app.amber.core.automation.display.VirtualDisplayRunNotifier
import app.amber.core.jev.JevScreenGoalRunner
import app.amber.core.settings.prefs.SettingsAggregator
import app.amber.feature.runtime.AgentToolActivityStore

class ScreenAutomationTools(
    context: Context,
    screenCaptureManager: ScreenCaptureManager,
    activityStore: AgentToolActivityStore,
    jevScreenGoalRunner: JevScreenGoalRunner? = null,
    settingsStore: SettingsAggregator? = null,
    ocrEngine: ScreenOcrEngine = DefaultScreenOcrEngine(context, screenCaptureManager),
    takeoverController: PhoneAutomationTakeoverController? = null,
    displaySessionFactory: PhoneDisplaySessionFactory? = null,
    probeStore: VirtualDisplayProbeStore? = null,
    virtualDisplayRunNotifier: VirtualDisplayRunNotifier? = null,
    processCaptures: ScreenProcessCaptures = ScreenProcessCaptures(context),
    onVirtualRunStarted: (String) -> Unit = {},
) {
    constructor(
        context: Context,
        screenCaptureManager: ScreenCaptureManager,
        activityStore: AgentToolActivityStore,
        jevScreenGoalRunner: JevScreenGoalRunner? = null,
        ocrEngine: ScreenOcrEngine,
        takeoverController: PhoneAutomationTakeoverController? = null,
    ) : this(
        context = context,
        screenCaptureManager = screenCaptureManager,
        activityStore = activityStore,
        jevScreenGoalRunner = jevScreenGoalRunner,
        settingsStore = null,
        ocrEngine = ocrEngine,
        takeoverController = takeoverController,
    )

    private val operations = ScreenOperationOwner(activityStore, takeoverController)
    private val scope = ScreenAppScopeTools(
        context = context,
        settingsStore = settingsStore,
        jevScreenGoalRunner = jevScreenGoalRunner,
        operations = operations,
        processCaptures = processCaptures,
        onVirtualRunStarted = onVirtualRunStarted,
        displaySessionFactory = displaySessionFactory,
        probeStore = probeStore,
        virtualDisplayRunNotifier = virtualDisplayRunNotifier,
    )
    private val primitives = ScreenPrimitiveTools(context, screenCaptureManager, operations, ocrEngine)
    private val flow = ScreenFlowTools(settingsStore, operations)
    private val collection = ScreenListCollection(operations)

    internal suspend fun captureVirtualFrame(session: app.amber.core.automation.display.PhoneDisplaySession) =
        scope.buildVirtualScreenshotProvider(session)("remote_virtual_screen")

    internal fun voiceCommand(anchor: app.amber.ai.ui.UIMessage, history: List<app.amber.ai.ui.UIMessage>) =
        scope.voiceCommand(anchor, history)

    internal fun isOperationActive(): Boolean = operations.isActive

    internal fun hasJevPhoneConfiguration(): Boolean = scope.hasJevPhoneConfiguration()

    internal suspend fun <T> tryWithScreenLock(block: suspend () -> T): Pair<Boolean, T?> =
        operations.tryWithScreenLock(block)

    fun getTools(runId: String? = null): List<Tool> {
        return listOf(
            scope.screenStatusTool(runId),
            scope.screenAppsTool,
            scope.screenAddAppTool(runId),
            scope.screenRemoveAppTool,
            scope.screenStopTool(runId),
            scope.screenGoalTool(runId),
            primitives.screenClickTool,
            primitives.screenLongClickTool,
            primitives.screenSwipeTool,
            primitives.screenInputTextTool,
            primitives.screenBackTool,
            primitives.screenHomeTool,
            scope.screenOpenAppTool(runId),
            primitives.screenOpenUrlTool,
            primitives.screenReadUiTool,
            primitives.screenFindTextTool,
            primitives.screenTapTextTool,
            primitives.screenWaitForTextTool,
            primitives.screenScrollUntilTool,
            flow.screenRunFlowTool(runId),
            collection.screenCollectListTool,
            primitives.screenScreenshotTool,
            primitives.vlmTaskTool,
        ).map { it.bindScreenRun(runId) }
    }
}
