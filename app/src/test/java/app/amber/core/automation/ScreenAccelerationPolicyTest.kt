package app.amber.core.automation

import kotlinx.serialization.json.put
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.JsonObject
import app.amber.ai.core.MessageRole
import app.amber.ai.ui.UIMessage
import app.amber.ai.ui.UIMessagePart
import app.amber.core.ai.withScreenCaptureForModel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ScreenAccelerationPolicyTest {

    @Test
    fun remoteHintsPreserveDefaultsAndBoundTreeAndWaitBudgets() {
        assertEquals(RemoteScreenFastPathHints(), RemoteScreenFastPathHints.from(JsonObject(emptyMap())))
        val parsed = RemoteScreenFastPathHints.from(buildJsonObject {
            put("maxNodes", 999)
            put("treeTimeoutMs", 50_000)
            put("lightweightTree", true)
            put("actionWaitMs", 50_000)
            put("reuseChangedSnapshot", false)
        })
        assertEquals(300, parsed.nodeBudget(512))
        assertEquals(2_000L, parsed.treeTimeoutMs)
        assertEquals(1_500L, parsed.actionWaitMs)
        assertEquals(false, parsed.reuseChangedSnapshot)

        assertEquals(RemoteScreenFastPathHints(), RemoteScreenFastPathHints.from(buildJsonObject {
            put("maxNodes", "300")
            put("treeTimeoutMs", -1)
            put("lightweightTree", "true")
            put("actionWaitMs", 2.5)
            put("reuseChangedSnapshot", 1)
        }))
    }

    @Test
    fun `all 10 heavy list apps and foreground first read use lightweight node budget leq 300`() {
        val expectedHeavy = listOf(
            "com.tencent.mm",
            "com.xingin.xhs",
            "com.taobao.taobao",
            "com.ss.android.ugc.aweme",
            "com.xunmeng.pinduoduo",
            "com.jingdong.app.mall",
            "com.sankuai.meituan",
            "tv.danmaku.bili",
            "com.sina.weibo",
            "com.eg.android.AlipayGphone",
        )
        assertEquals(10, expectedHeavy.size)
        for (pkg in expectedHeavy) {
            assertTrue("Expected $pkg to be recognized as heavy-list app", ScreenAccelerationPolicy.isHeavyListApp(pkg))
            val (firstBudget, firstLight) = ScreenAccelerationPolicy.resolveNodeBudget(pkg, 600, isFirstReadAfterSwitch = true)
            assertTrue(firstLight)
            assertTrue("First read budget for $pkg must be <= 300, got $firstBudget", firstBudget <= 300)

            val (steadyBudget, steadyLight) = ScreenAccelerationPolicy.resolveNodeBudget(pkg, 600, isFirstReadAfterSwitch = false)
            assertTrue(steadyLight)
            assertTrue("Steady budget for $pkg must be <= 300, got $steadyBudget", steadyBudget <= 300)
        }

        // Ordinary app: first read after foreground switch starts light (<=300), steady fast read keeps requested budget
        val tracker = ScreenTreeReadTracker()
        val (firstOrdinary, firstFlag) = tracker.resolveBudget("com.example.notes", 500)
        assertTrue(firstFlag)
        assertTrue(firstOrdinary <= 300)
        tracker.recordRead("com.example.notes", 500, firstOrdinary, 120, durationMs = 120L, lightweightApplied = true, timedOut = false)

        val (secondOrdinary, secondFlag) = tracker.resolveBudget("com.example.notes", 500)
        assertFalse(secondFlag)
        assertEquals(500, secondOrdinary)

        // Switching to a different app re-triggers first-read lightweight budget
        val (switchedBudget, switchedFlag) = tracker.resolveBudget("com.example.calendar", 500)
        assertTrue(switchedFlag)
        assertTrue(switchedBudget <= 300)
    }

    @Test
    fun `action tiered settle wakes early on screen event and reuses changed snapshot in single capture`() = runBlocking {
        assertTrue(ScreenActionTier.INPUT_OR_KEY.initialSettleMs < ScreenActionTier.CLICK.initialSettleMs)
        assertTrue(ScreenActionTier.CLICK.initialSettleMs < ScreenActionTier.SCROLL.initialSettleMs)

        val events = MutableSharedFlow<AmberAccessibilityService.ScreenEvent>(extraBufferCapacity = 4)
        var captureCount = 0
        val start = System.currentTimeMillis()

        val emitter = launch {
            events.emit(
                AmberAccessibilityService.ScreenEvent(
                    packageName = "com.taobao.taobao",
                    eventType = 2048,
                    atMillis = start + 5L,
                ),
            )
        }

        val settled = ScreenSettlePolicy.settleAndCapture(
            tier = ScreenActionTier.SCROLL,
            previousId = "snap-before",
            sinceMs = start,
            screenEvents = events,
            capture = {
                captureCount++
                "snap-after"
            },
            idOf = { it },
        )
        emitter.join()

        assertEquals("snap-after", settled)
        assertEquals("Changed snapshot must be returned immediately without redundant capture", 1, captureCount)
    }

    @Test
    fun `short circuit policy matches single explicit swipe goals and rejects multi step goals`() {
        assertTrue(
            ScreenShortCircuitPolicy.canShortCircuitJevStep(
                goal = "向下滚动一下",
                actionKind = ScreenActionKind.SCROLL_FORWARD,
                dispatchedCount = 1,
                beforeSnapshotId = "snap-1",
                afterSnapshotId = "snap-2",
                samePackage = true,
            ),
        )
        assertFalse(
            ScreenShortCircuitPolicy.canShortCircuitJevStep(
                goal = "向下滚动一下",
                actionKind = ScreenActionKind.SCROLL_FORWARD,
                dispatchedCount = 1,
                beforeSnapshotId = "snap-1",
                afterSnapshotId = "snap-1",
                samePackage = true,
            ),
        )
        for ((goal, kind) in listOf(
            "向下滚动然后点击设置" to ScreenActionKind.SCROLL_FORWARD,
            "swipe left once" to ScreenActionKind.SCROLL_FORWARD,
            "scroll up once" to ScreenActionKind.SCROLL_FORWARD,
            "向下滚动两次" to ScreenActionKind.SCROLL_FORWARD,
        )) {
            assertFalse(ScreenShortCircuitPolicy.canShortCircuitJevStep(goal, kind, 1, "old", "new", true))
        }
    }

    @Test
    fun `withScreenCaptureForModel retains only latest screen frame and compacts historical screen steps`() {
        val hugeTree = (1..80).joinToString("\n") { "- android.widget.TextView | text=商品条目$it | bounds=[0,0][100,50]" }
        val user = UIMessage.user("帮我在淘宝里找一下耳机")
        val step1 = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(
                UIMessagePart.Tool(
                    toolCallId = "t1",
                    toolName = "screen_read_ui",
                    input = "{}",
                    output = listOf(UIMessagePart.Text("""{"ui_tree":${kotlinx.serialization.json.JsonPrimitive(hugeTree)}}""")),
                ),
                UIMessagePart.Tool(
                    toolCallId = "t2",
                    toolName = "screen_screenshot",
                    input = "{}",
                    output = listOf(
                        UIMessagePart.Text("""{"status":"captured","path":"/tmp/frame_old.jpg","width":720,"height":1280}"""),
                        UIMessagePart.Image("file:///tmp/frame_old.jpg"),
                    ),
                ),
            ),
        )
        val step2 = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(
                UIMessagePart.Tool(
                    toolCallId = "t3",
                    toolName = "screen_screenshot",
                    input = "{}",
                    output = listOf(
                        UIMessagePart.Text("""{"status":"captured","path":"/tmp/frame_latest.jpg","width":720,"height":1280}"""),
                        UIMessagePart.Image("file:///tmp/frame_latest.jpg"),
                    ),
                ),
            ),
        )

        val transformed = withScreenCaptureForModel(
            messages = listOf(user, step1, step2),
            vision = true,
            currentUserId = user.id,
        )

        // Only the latest single screen frame is appended as a vision observation.
        val appendedImages = transformed.last().parts.filterIsInstance<UIMessagePart.Image>()
        assertEquals(1, appendedImages.size)
        assertEquals("file:///tmp/frame_latest.jpg", appendedImages.single().url)

        // Historical step 1's massive UI tree is compacted to a short 1-line summary.
        val compactedStep1Tree = transformed[1].getTools().first().output.filterIsInstance<UIMessagePart.Text>().single().text
        assertTrue(compactedStep1Tree.startsWith("[历史控屏摘要] screen_read_ui("))
        assertTrue(compactedStep1Tree.length < 120)

        // Latest screen tool output (step 2) retains its full JSON text receipt.
        val latestReceipt = transformed[2].getTools().single().output.filterIsInstance<UIMessagePart.Text>().single().text
        assertTrue(latestReceipt.contains("frame_latest.jpg"))
    }
}
