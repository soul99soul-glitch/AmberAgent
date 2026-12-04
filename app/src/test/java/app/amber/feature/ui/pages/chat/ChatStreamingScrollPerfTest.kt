package app.amber.feature.ui.pages.chat

import android.app.Application
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.dp
import app.amber.ai.core.MessageRole
import app.amber.ai.ui.ToolApprovalState
import app.amber.ai.ui.UIMessage
import app.amber.ai.ui.UIMessagePart
import app.amber.core.context.CompactLifecycleState
import app.amber.core.model.Conversation
import app.amber.core.model.MessageNode
import app.amber.core.model.toMessageNode
import app.amber.core.service.ConversationTimelineLoadState
import app.amber.core.service.PendingUserMessage
import app.amber.core.settings.Settings
import app.amber.feature.prompts.AgentSoulStore
import app.amber.feature.ui.context.LocalNavController
import app.amber.feature.ui.context.LocalReasoningScrollAnchor
import app.amber.feature.ui.context.LocalSettings
import app.amber.feature.ui.context.LocalToaster
import app.amber.feature.ui.context.Navigator
import app.amber.feature.ui.context.rememberReasoningScrollAnchor
import app.amber.highlight.Highlighter
import app.amber.highlight.LocalHighlighter
import com.dokar.sonner.ToasterState
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.dsl.module
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.lang.management.ManagementFactory
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.uuid.Uuid

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = Application::class)
class ChatStreamingScrollPerfTest {
    private val swallowAsyncLoadFailures = CoroutineExceptionHandler { _, t ->
        val highlighterUnavailable = generateSequence<Throwable>(t) { it.cause }.any {
            it is UnsatisfiedLinkError || it.javaClass.name == "com.whl.quickjs.wrapper.QuickJSException"
        }
        if (!highlighterUnavailable) {
            throw t
        }
    }

    @get:Rule
    val compose = createComposeRule(SupervisorJob() + swallowAsyncLoadFailures)

    private fun makeToolPart(index: Int, running: Boolean, rev: Int): UIMessagePart.Tool {
        val payload = "tool stdout line $index rev $rev ".repeat(30)
        return UIMessagePart.Tool(
            toolCallId = "perf-tool-$index",
            toolName = if (index % 2 == 0) "web_search" else "terminal_execute",
            input = buildJsonObject { put("query", JsonPrimitive("perf test $index")) }.toString(),
            output = if (running) emptyList() else listOf(
                UIMessagePart.Text("""{"ok":true,"status":"completed","stdout":"$payload"}""")
            ),
            approvalState = ToolApprovalState.Auto,
        )
    }

    private fun richHistory(turns: Int): List<MessageNode> {
        val block = """
            ## 历史章节分析

            这是一段包含 **加粗强调**、*斜体说明*、`inline_code` 与说明文字的历史正文，模拟真实长对话在上下滑动时的布局与重组开销。

            | 模块 | 帧预算 | 现状 |
            | --- | --- | --- |
            | Timeline | `8.33ms` | **需排查** |
            | Markdown | `16.67ms` | 持续监测 |

            > 引用摘要：在流式生成与工具执行并行期间，历史消息行不应因为尾部增量而反复重建。

            - 检查项一：流式增量与工具调用并行
            - 检查项二：持续上下滑动浏览历史
        """.trimIndent()
        return buildList(turns * 2) {
            repeat(turns) { turn ->
                add(UIMessage.user("历史问题 #$turn：请分析性能瓶颈与调用链。").toMessageNode())
                add(UIMessage.assistant("第 $turn 轮分析\n\n$block").toMessageNode())
            }
        }
    }

    private fun streamingChunk(step: Int): String = when (step % 6) {
        0 -> "\n\n### 第 $step 步结论\n\n这段流式正文包含 **重点标记** 与 `metric_$step`，"
        1 -> "继续逐句补充技术细节，确保每一拍都会触发真实换行和排版增量。"
        2 -> "\n\n- 检查项 A：120Hz 帧预算 8.33ms\n- 检查项 B：流式增量与滑动共存\n"
        3 -> "\n> 关键指标：步骤 #$step 延迟采样 `p95 < 16.7ms`，继续推进下一段正文。\n"
        4 -> "\n普通连续中文叙述，检验流式渲染与列表滚动在真实长内容下的性能。"
        else -> "进一步补充上下文说明与边界条件，保证文本长度持续增长。"
    }

    @Test
    fun measureStreamingWithToolsAndContinuousScroll() {
        stopKoin()
        startKoin {
            modules(module { single { AgentSoulStore(storageFile = null) } })
        }
        try {
            runMeasureStreamingWithToolsAndContinuousScroll()
        } finally {
            stopKoin()
        }
    }

    private fun runMeasureStreamingWithToolsAndContinuousScroll() {
        val settings = Settings()
        val convId = Uuid.random()
        val history = richHistory(turns = 25)
        val userPrompt = UIMessage.user("请调用工具并持续输出长篇性能报告。").toMessageNode()
        val toolNodeId = Uuid.random()
        val toolMsgId = Uuid.random()
        val replyNodeId = Uuid.random()
        val replyMsgId = Uuid.random()

        var toolParts = (0 until 5).map { makeToolPart(it, running = false, rev = 0) } +
            makeToolPart(5, running = true, rev = 0)
        var prose = "连续正文开始。正在结合工具输出撰写长篇技术报告。\n\n"

        fun buildToolNode(): MessageNode = MessageNode(
            id = toolNodeId,
            messages = listOf(UIMessage(id = toolMsgId, role = MessageRole.ASSISTANT, parts = toolParts)),
            selectIndex = 0,
        )
        fun buildReplyNode(): MessageNode = MessageNode(
            id = replyNodeId,
            messages = listOf(UIMessage(id = replyMsgId, role = MessageRole.ASSISTANT, parts = listOf(UIMessagePart.Text(prose)))),
            selectIndex = 0,
        )

        val storedState = mutableStateOf(
            Conversation(
                id = convId,
                assistantId = Uuid.random(),
                messageNodes = history + userPrompt + buildToolNode() + buildReplyNode(),
            )
        )
        val loadingState = mutableStateOf(true)
        val processingStatusState = mutableStateOf<String?>("正在整理回复…")

        val hostRecompositions = AtomicInteger(0)
        val planBuildCalls = AtomicInteger(0)
        val scrollEffectsRecompositions = AtomicInteger(0)
        val visibleHistoryRebuilds = AtomicInteger(0)
        val compactionRecompositions = AtomicInteger(0)
        val lastRenderedChars = AtomicInteger(0)

        compose.mainClock.autoAdvance = false
        val highlighter = Highlighter(RuntimeEnvironment.getApplication())
        val toaster = ToasterState(CoroutineScope(Dispatchers.Unconfined))
        lateinit var listState: LazyListState
        compose.setContent {
            listState = rememberLazyListState()
            MaterialTheme {
                CompositionLocalProvider(
                    LocalSettings provides settings,
                    LocalNavController provides Navigator(mutableListOf()),
                    LocalHighlighter provides highlighter,
                    LocalToaster provides toaster,
                    LocalReasoningScrollAnchor provides rememberReasoningScrollAnchor(listState),
                ) {
                    Box(Modifier.size(390.dp, 780.dp)) {
                        val stored = storedState.value
                        val loading = loadingState.value
                        val processingStatus = processingStatusState.value
                        hostRecompositions.incrementAndGet()
                        val nodes = stored.messageNodes
                        lastRenderedChars.set(
                            (nodes.lastOrNull()?.currentMessage?.parts?.firstOrNull() as? UIMessagePart.Text)?.text?.length ?: 0
                        )
                        val historyCache = remember(stored.id) { MainTimelineHistoryProjectionCache() }
                        val conversation = rememberMainTimelineConversation(
                            stored = stored,
                            activeCallId = null,
                            cache = historyCache,
                        )
                        visibleHistoryRebuilds.set(historyCache.fullRebuilds)
                        val plan = rememberChatTimelinePlan(
                            conversation = conversation,
                            regexes = settings.regexes,
                            showAssistantBubble = settings.displaySetting.showAssistantBubble,
                            replyDeliveryMode = settings.displaySetting.replyDeliveryMode,
                            loading = loading,
                            activeGeneration = loading,
                            hasHistoryLoadingItem = false,
                            pendingMessageCount = 0,
                            listState = listState,
                        )
                        planBuildCalls.incrementAndGet()
                        val pendingState = remember { mutableStateOf(emptyList<PendingUserMessage>()) }
                        val selection = rememberTimelineSelectionState(conversation.id)
                        val compaction = rememberTimelineCompactionPresentation(
                            conversation = conversation,
                            contextCompacts = emptyList(),
                            compactLifecycleState = CompactLifecycleState.idle(),
                            isCompacting = false,
                            streamingSummary = "",
                            state = listState,
                        )
                        compactionRecompositions.incrementAndGet()
                        ChatTimelineScrollEffects(
                            conversation = conversation,
                            pendingUserMessages = emptyList(),
                            activeGeneration = loading,
                            timelineLoadState = ConversationTimelineLoadState(initialized = true, isFullyLoaded = true),
                            chatTimelinePlan = plan,
                            chatRegexes = settings.regexes,
                            state = listState,
                            innerPadding = PaddingValues(),
                            settings = settings,
                            onLoadOlderTimeline = {},
                            onRecentScrollChanged = {},
                        )
                        scrollEffectsRecompositions.incrementAndGet()
                        val tailPresentation = rememberTimelineTailPresentation(
                            conversation.id, conversation.messageNodes.lastOrNull()?.currentMessage?.id,
                            plan.timelineLoading, settings.displaySetting.showBottomFollowAnimation,
                        )
                        LazyColumn(
                            state = listState,
                            reverseLayout = true,
                            modifier = Modifier.fillMaxSize(),
                        ) {
                            chatTimelineItems(
                                conversation = conversation,
                                chatTimelinePlan = plan,
                                timelineLoadState = ConversationTimelineLoadState(initialized = true, isFullyLoaded = true),
                                pendingUserMessagesState = pendingState,
                                compactLifecycleState = CompactLifecycleState.idle(),
                                compaction = compaction,
                                selection = selection,
                                state = listState,
                                bottomPinBufferPx = 72,
                                drainAmortizeGrace = tailPresentation.drainAmortizeGrace,
                                tailIndicatorReserveVisible = tailPresentation.reserveVisible,
                                tailIndicatorDotVisible = tailPresentation.dotVisible,
                                showBottomFollowAnimation = settings.displaySetting.showBottomFollowAnimation,
                                processingStatus = processingStatus,
                                agentDisplayName = "Amber",
                                settings = settings,
                                themeTryOnCardTarget = null,
                                onRegenerate = {},
                                onEdit = {},
                                onQuote = {},
                                onForkMessage = {},
                                onDelete = {},
                                onUpdateMessage = {},
                                onToggleFavorite = null,
                                onSaveToWorkspace = null,
                                onToolApproval = null,
                                onToolAnswer = null,
                                onOpenWorkspaceFile = null,
                                onGenerativeWidgetAction = {},
                                onMiniAppModify = { false },
                                onCancelPendingMessage = {},
                                onOpenQueue = {},
                                onShareThrough = {},
                            )
                        }
                    }
                }
            }
        }

        // Warm up initial composition & prefetch with explicit frames (autoAdvance=false because loading=true animates infinitely)
        repeat(12) {
            compose.mainClock.advanceTimeBy(16)
            compose.runOnUiThread {}
        }
        println("[ANDROID-PERF-WARMUP] hostRecomp=${hostRecompositions.get()} renderedChars=${lastRenderedChars.get()}")

        val warmupHistoryRebuilds = visibleHistoryRebuilds.get()
        hostRecompositions.set(0)
        planBuildCalls.set(0)
        scrollEffectsRecompositions.set(0)
        compactionRecompositions.set(0)

        // Start 1ms JVM stack sampler on test/main thread
        val mainThread = Thread.currentThread()
        val sampling = AtomicBoolean(true)
        val appFrames = ConcurrentHashMap<String, AtomicInteger>()
        val composeFrames = ConcurrentHashMap<String, AtomicInteger>()
        val leafAppOrComposeFrames = ConcurrentHashMap<String, AtomicInteger>()
        val totalStackSamples = AtomicInteger(0)
        val samplerThread = Thread {
            while (sampling.get()) {
                val trace = mainThread.stackTrace
                totalStackSamples.incrementAndGet()
                val seenApp = HashSet<String>()
                val seenCompose = HashSet<String>()
                var recordedLeaf = false
                for (frame in trace) {
                    val cls = frame.className
                    val key = "$cls.${frame.methodName}"
                    if (cls.startsWith("app.amber.")) {
                        if (seenApp.add(key)) appFrames.computeIfAbsent(key) { AtomicInteger(0) }.incrementAndGet()
                        if (!recordedLeaf && !cls.contains("ChatStreamingScrollPerfTest")) {
                            leafAppOrComposeFrames.computeIfAbsent(key) { AtomicInteger(0) }.incrementAndGet()
                            recordedLeaf = true
                        }
                    } else if (cls.startsWith("androidx.compose.") && !cls.startsWith("androidx.compose.ui.test.")) {
                        if (seenCompose.add(key)) composeFrames.computeIfAbsent(key) { AtomicInteger(0) }.incrementAndGet()
                        if (!recordedLeaf) {
                            leafAppOrComposeFrames.computeIfAbsent(key) { AtomicInteger(0) }.incrementAndGet()
                            recordedLeaf = true
                        }
                    }
                }
                try { Thread.sleep(1) } catch (_: InterruptedException) { break }
            }
        }.apply { isDaemon = true; start() }

        val threadBean = ManagementFactory.getThreadMXBean()
        val cpuStartNs = threadBean.currentThreadCpuTime
        val wallStartNs = System.nanoTime()
        var streamCpuNs = 0L
        var scrollCpuNs = 0L
        val stepWallTimesMs = ArrayList<Double>(60)

        val totalSteps = 60
        var nextToolIdx = 6
        val scrollDeltas = floatArrayOf(180f, 220f, 260f, -140f, -200f, 160f, 240f, -280f, -220f, 120f)

        for (step in 1..totalSteps) {
            val sStart = System.nanoTime()
            val c0 = threadBean.currentThreadCpuTime
            compose.runOnUiThread {
                Snapshot.withMutableSnapshot {
                    if (step % 6 == 0) {
                        toolParts = toolParts.dropLast(1) +
                            makeToolPart(nextToolIdx - 1, running = false, rev = step) +
                            makeToolPart(nextToolIdx, running = true, rev = step)
                        nextToolIdx++
                        processingStatusState.value = "正在执行工具 #$nextToolIdx…"
                        storedState.value = storedState.value.copy(
                            messageNodes = history + userPrompt + buildToolNode() + buildReplyNode()
                        )
                    } else {
                        prose += streamingChunk(step)
                        storedState.value = storedState.value.copy(
                            messageNodes = storedState.value.messageNodes.dropLast(1) + buildReplyNode()
                        )
                    }
                }
            }
            compose.mainClock.advanceTimeBy(16)
            compose.runOnUiThread {}
            val c1 = threadBean.currentThreadCpuTime
            streamCpuNs += (c1 - c0)
            if (step == 1) {
                println("[ANDROID-PERF-STEP1] hostRecomp=${hostRecompositions.get()} renderedChars=${lastRenderedChars.get()} expectedChars=${prose.length} stateChars=${(storedState.value.messageNodes.last().currentMessage.parts.first() as UIMessagePart.Text).text.length}")
            }

            compose.runOnUiThread {
                listState.dispatchRawDelta(scrollDeltas[step % scrollDeltas.size])
            }
            compose.mainClock.advanceTimeBy(16)
            compose.runOnUiThread {
                listState.dispatchRawDelta(scrollDeltas[(step + 3) % scrollDeltas.size])
            }
            compose.mainClock.advanceTimeBy(16)
            compose.runOnUiThread {}
            val c2 = threadBean.currentThreadCpuTime
            scrollCpuNs += (c2 - c1)
            stepWallTimesMs.add((System.nanoTime() - sStart) / 1_000_000.0)
        }

        val cpuMs = (threadBean.currentThreadCpuTime - cpuStartNs) / 1_000_000.0
        val wallMs = (System.nanoTime() - wallStartNs) / 1_000_000.0
        sampling.set(false)
        samplerThread.join(1000)

        val sorted = stepWallTimesMs.sorted()
        val p50 = sorted[sorted.size / 2]
        val p95 = sorted[(sorted.size * 0.95).toInt().coerceAtMost(sorted.lastIndex)]
        val maxStep = sorted.last()
        val over16 = sorted.count { it > 16.7 }
        val over33 = sorted.count { it > 33.3 }

        println(
            "[ANDROID-PERF-STREAM-SCROLL] steps=$totalSteps tools=$nextToolIdx chars=${prose.length} " +
                "renderedChars=${lastRenderedChars.get()} " +
                "cpuMs=${"%.2f".format(cpuMs)} (stream=${"%.2f".format(streamCpuNs / 1e6)} scroll=${"%.2f".format(scrollCpuNs / 1e6)}) " +
                "perStepCpuMs=${"%.2f".format(cpuMs / totalSteps)} " +
                "wallMs=${"%.1f".format(wallMs)} stepP50=${"%.2f".format(p50)}ms stepP95=${"%.2f".format(p95)}ms " +
                "stepMax=${"%.2f".format(maxStep)}ms over16ms=$over16 over33ms=$over33 " +
                "hostRecomp=${hostRecompositions.get()} visibleHistoryRebuilds=${visibleHistoryRebuilds.get() - warmupHistoryRebuilds} " +
                "planCalls=${planBuildCalls.get()} scrollEffectsRecomp=${scrollEffectsRecompositions.get()} " +
                "compactionRecomp=${compactionRecompositions.get()} samples=${totalStackSamples.get()}"
        )
        println("[ANDROID-PERF-TOP-APP-FRAMES]")
        appFrames.entries
            .sortedByDescending { it.value.get() }
            .take(25)
            .forEach { (k, v) ->
                val pct = 100.0 * v.get() / totalStackSamples.get().coerceAtLeast(1)
                println("  ${v.get().toString().padStart(5)} (${"%.1f".format(pct)}%)  $k")
            }
        println("[ANDROID-PERF-TOP-COMPOSE-FRAMES]")
        composeFrames.entries
            .sortedByDescending { it.value.get() }
            .take(20)
            .forEach { (k, v) ->
                val pct = 100.0 * v.get() / totalStackSamples.get().coerceAtLeast(1)
                println("  ${v.get().toString().padStart(5)} (${"%.1f".format(pct)}%)  $k")
            }
        println("[ANDROID-PERF-TOP-LEAF-FRAMES]")
        leafAppOrComposeFrames.entries
            .sortedByDescending { it.value.get() }
            .take(20)
            .forEach { (k, v) ->
                val pct = 100.0 * v.get() / totalStackSamples.get().coerceAtLeast(1)
                println("  ${v.get().toString().padStart(5)} (${"%.1f".format(pct)}%)  $k")
            }
        assertTrue(prose.length > 500)
        assertTrue(lastRenderedChars.get() == prose.length)
    }
}
