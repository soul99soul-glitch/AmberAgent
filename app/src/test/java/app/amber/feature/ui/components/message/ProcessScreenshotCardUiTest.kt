package app.amber.feature.ui.components.message

import android.app.Application
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w411dp-h915dp-xxhdpi", application = Application::class)
class ProcessScreenshotCardUiTest {

    @get:Rule
    val compose = createComposeRule()

    @Test
    fun cardDefaultsCollapsedAndExpandingPushesFollowingBubbleDownWithoutOverlap() {
        val group = ProcessScreenshotGroup(
            runKey = "run:coolapk-1",
            items = listOf(
                ProcessScreenshotItem("1", "file:///tmp/shot1.jpg", "传奇一瞬话题里的帖子 · 第一屏", "run:coolapk-1"),
                ProcessScreenshotItem("2", "file:///tmp/shot2.jpg", "传奇一瞬话题里的帖子 · 第二屏", "run:coolapk-1"),
                ProcessScreenshotItem("3", "file:///tmp/shot3.jpg", "传奇一瞬话题里的帖子 · 第三屏", "run:coolapk-1"),
            ),
        )

        compose.setContent {
            MaterialTheme {
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    ProcessScreenshotCard(group = group)
                    Surface(
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("following-conclusion-bubble"),
                    ) {
                        Text(
                            text = "这是最终结论气泡，不能被过程截图遮挡。",
                            modifier = Modifier.padding(12.dp),
                        )
                    }
                }
            }
        }

        // Default collapsed state
        compose.onNodeWithText("过程截图 · 3 张", useUnmergedTree = true).assertIsDisplayed()
        compose.onNodeWithText("自动化过程截图", useUnmergedTree = true).assertIsDisplayed()
        compose.onNodeWithText("展开", useUnmergedTree = true).assertIsDisplayed()
        compose.onNodeWithText("收起", useUnmergedTree = true).assertDoesNotExist()
        compose.onNodeWithText("传奇一瞬话题里的帖子 · 第一屏").assertDoesNotExist()

        val collapsedCardBounds = compose.onNodeWithTag(PROCESS_SCREENSHOT_CARD_TAG).getBoundsInRoot()
        val collapsedBubbleBounds = compose.onNodeWithTag("following-conclusion-bubble").getBoundsInRoot()
        assertTrue(
            "Collapsed bubble (${collapsedBubbleBounds.top}) should sit below card (${collapsedCardBounds.bottom})",
            collapsedBubbleBounds.top >= collapsedCardBounds.bottom,
        )

        // Tap header to expand
        compose.onNodeWithTag(PROCESS_SCREENSHOT_HEADER_TAG).performClick()
        compose.waitForIdle()

        compose.onNodeWithText("收起", useUnmergedTree = true).assertIsDisplayed()
        compose.onNodeWithText("展开", useUnmergedTree = true).assertDoesNotExist()
        compose.onNodeWithTag(PROCESS_SCREENSHOT_BODY_TAG).assertIsDisplayed()
        compose.onNodeWithText("传奇一瞬话题里的帖子 · 第一屏").assertExists()
        compose.onNodeWithText("传奇一瞬话题里的帖子 · 第二屏").assertExists()
        compose.onNodeWithText("传奇一瞬话题里的帖子 · 第三屏").assertExists()

        val expandedCardBounds = compose.onNodeWithTag(PROCESS_SCREENSHOT_CARD_TAG).getBoundsInRoot()
        val expandedBubbleBounds = compose.onNodeWithTag("following-conclusion-bubble").getBoundsInRoot()
        assertTrue(
            "Expanded card height (${expandedCardBounds.bottom - expandedCardBounds.top}) must grow over collapsed (${collapsedCardBounds.bottom - collapsedCardBounds.top})",
            (expandedCardBounds.bottom - expandedCardBounds.top) > (collapsedCardBounds.bottom - collapsedCardBounds.top),
        )
        assertTrue(
            "Following bubble must be pushed down on expand (${expandedBubbleBounds.top} > ${collapsedBubbleBounds.top})",
            expandedBubbleBounds.top > collapsedBubbleBounds.top,
        )
        assertTrue(
            "Expanded card (${expandedCardBounds.bottom}) must not overlap following bubble (${expandedBubbleBounds.top})",
            expandedBubbleBounds.top >= expandedCardBounds.bottom,
        )

        // Tap header again to collapse
        compose.onNodeWithTag(PROCESS_SCREENSHOT_HEADER_TAG).performClick()
        compose.waitForIdle()

        compose.onNodeWithText("展开", useUnmergedTree = true).assertIsDisplayed()
        compose.onNodeWithText("收起", useUnmergedTree = true).assertDoesNotExist()
        val recollapsedBubbleBounds = compose.onNodeWithTag("following-conclusion-bubble").getBoundsInRoot()
        assertTrue(
            "Following bubble must return back up on collapse (${recollapsedBubbleBounds.top} < ${expandedBubbleBounds.top})",
            recollapsedBubbleBounds.top < expandedBubbleBounds.top,
        )
    }

    @Test
    fun reverseLayoutLazyColumnReflowsWithoutOverlapOnExpandAndCollapse() {
        val group = ProcessScreenshotGroup(
            runKey = "run:reverse-lazy-1",
            items = listOf(
                ProcessScreenshotItem("1", "file:///tmp/shot1.jpg", "步骤 1 · 打开应用", "run:reverse-lazy-1"),
                ProcessScreenshotItem("2", "file:///tmp/shot2.jpg", "步骤 2 · 滑动列表", "run:reverse-lazy-1"),
            ),
        )

        compose.setContent {
            MaterialTheme {
                // Mirrors ChatListNormal's reverseLayout = true LazyColumn (index 0 = visual bottom)
                LazyColumn(
                    reverseLayout = true,
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    item(key = "conclusion") {
                        Surface(
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("lazy-conclusion-bubble"),
                        ) {
                            Text(
                                text = "最终结论照常显示",
                                modifier = Modifier.padding(12.dp),
                            )
                        }
                    }
                    item(key = "process-screenshots:${group.runKey}") {
                        ProcessScreenshotCard(group = group)
                    }
                    item(key = "leading") {
                        Surface(
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("lazy-leading-bubble"),
                        ) {
                            Text(
                                text = "我先看看屏幕",
                                modifier = Modifier.padding(12.dp),
                            )
                        }
                    }
                }
            }
        }

        val beforeCard = compose.onNodeWithTag(PROCESS_SCREENSHOT_CARD_TAG).getBoundsInRoot()
        val beforeConclusion = compose.onNodeWithTag("lazy-conclusion-bubble").getBoundsInRoot()
        val beforeLeading = compose.onNodeWithTag("lazy-leading-bubble").getBoundsInRoot()
        assertTrue(beforeLeading.bottom <= beforeCard.top)
        assertTrue(beforeCard.bottom <= beforeConclusion.top)

        compose.onNodeWithTag(PROCESS_SCREENSHOT_HEADER_TAG).performClick()
        compose.waitForIdle()

        val afterCard = compose.onNodeWithTag(PROCESS_SCREENSHOT_CARD_TAG).getBoundsInRoot()
        val afterConclusion = compose.onNodeWithTag("lazy-conclusion-bubble").getBoundsInRoot()
        val afterLeading = compose.onNodeWithTag("lazy-leading-bubble").getBoundsInRoot()
        assertTrue(
            "Expanded card must grow inside reverseLayout LazyColumn",
            (afterCard.bottom - afterCard.top) > (beforeCard.bottom - beforeCard.top),
        )
        assertTrue(
            "Leading bubble (${afterLeading.bottom}) must stay above expanded card (${afterCard.top})",
            afterLeading.bottom <= afterCard.top,
        )
        assertTrue(
            "Expanded card (${afterCard.bottom}) must never overlap conclusion bubble (${afterConclusion.top})",
            afterCard.bottom <= afterConclusion.top,
        )
    }
}
