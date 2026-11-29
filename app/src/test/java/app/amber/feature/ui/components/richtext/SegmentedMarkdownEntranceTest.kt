package app.amber.feature.ui.components.richtext

import androidx.compose.animation.core.Spring
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class SegmentedMarkdownEntranceTest {

    @Test
    fun `bubble-less scope animates every newly committed block once without re-animating seen blocks`() {
        val scope = SegmentedBlockEntranceScope(skipInitialMountBatch = false)

        // Commit 1: first paragraph arrives -> should animate with stagger 0.
        val commit1 = listOf("Paragraph:0")
        assertFalse(scope.shouldSkipEntrance("Paragraph:0"))
        assertEquals(0, scope.peekBatchStaggerIndex("Paragraph:0", commit1))
        scope.commitRenderedKeys(commit1)

        // Commit 2: second paragraph appends -> block 0 stays settled, block 1 animates immediately.
        val commit2 = listOf("Paragraph:0", "Paragraph:1")
        assertTrue(scope.shouldSkipEntrance("Paragraph:0"))
        assertFalse(scope.shouldSkipEntrance("Paragraph:1"))
        assertEquals(0, scope.peekBatchStaggerIndex("Paragraph:1", commit2))
        scope.commitRenderedKeys(commit2)

        // Commit 3: heading + code fence flush together -> ripple stagger 0, 1 while 0..1 stay settled.
        val commit3 = listOf("Paragraph:0", "Paragraph:1", "Heading:2", "CodeFence:3")
        assertTrue(scope.shouldSkipEntrance("Paragraph:0"))
        assertTrue(scope.shouldSkipEntrance("Paragraph:1"))
        assertFalse(scope.shouldSkipEntrance("Heading:2"))
        assertFalse(scope.shouldSkipEntrance("CodeFence:3"))
        assertEquals(0, scope.peekBatchStaggerIndex("Heading:2", commit3))
        assertEquals(1, scope.peekBatchStaggerIndex("CodeFence:3", commit3))
        scope.commitRenderedKeys(commit3)

        // Scroll-back / recomposition: every previously committed block skips entrance.
        commit3.forEach { key ->
            assertTrue("Expected $key to stay settled after commit", scope.shouldSkipEntrance(key))
            assertTrue(scope.hasSeen(key))
        }
    }

    @Test
    fun `single-bubble scope skips initial mount batch so outer bubble owns frame-0 and animates subsequent blocks`() {
        val scope = SegmentedBlockEntranceScope(skipInitialMountBatch = true)

        // Frame 0: outer Surface plays assistantBubbleEntrance; initial blocks skip nested fade.
        val initialBatch = listOf("Paragraph:0")
        assertTrue(scope.shouldSkipEntrance("Paragraph:0"))
        // Empty commit (e.g. placeholder frame) must NOT seal initial batch prematurely.
        scope.commitRenderedKeys(emptyList())
        assertTrue(scope.shouldSkipEntrance("Paragraph:0"))

        // Real AST commits initial batch and seals it.
        scope.commitRenderedKeys(initialBatch)

        // Subsequent segmented blocks inside the expanding bubble animate smoothly.
        val nextBatch = listOf("Paragraph:0", "Paragraph:1", "List:2")
        assertTrue(scope.shouldSkipEntrance("Paragraph:0"))
        assertFalse(scope.shouldSkipEntrance("Paragraph:1"))
        assertFalse(scope.shouldSkipEntrance("List:2"))
        assertEquals(0, scope.peekBatchStaggerIndex("Paragraph:1", nextBatch))
        assertEquals(1, scope.peekBatchStaggerIndex("List:2", nextBatch))
        scope.commitRenderedKeys(nextBatch)

        // Once committed, blocks 1 and 2 stay settled too.
        assertTrue(scope.shouldSkipEntrance("Paragraph:1"))
        assertTrue(scope.shouldSkipEntrance("List:2"))
    }

    @Test
    fun `registry reuses scope across scroll recycling and evicts oldest entries cleanly`() {
        val registry = SegmentedBlockEntranceRegistry(maxEntries = 2)
        val a1 = registry.obtain("msg-a:text-0:false", skipInitialMountBatch = false)
        a1.commitRenderedKeys(listOf("Paragraph:0"))

        val a2 = registry.obtain("msg-a:text-0:false", skipInitialMountBatch = false)
        assertSame(a1, a2)
        assertTrue(a2.hasSeen("Paragraph:0"))

        registry.obtain("msg-b:text-0:false", skipInitialMountBatch = false)
        registry.obtain("msg-c:text-0:false", skipInitialMountBatch = false)

        // Oldest entry ("msg-a") evicted after exceeding maxEntries=2.
        val a3 = registry.obtain("msg-a:text-0:false", skipInitialMountBatch = false)
        assertNotSame(a1, a3)
        assertFalse(a3.hasSeen("Paragraph:0"))
    }

    @Test
    fun `segmented block entrance motion spec matches calm unhurried ease-out rhythm`() {
        assertEquals(460, SegmentedBlockEntranceAlphaDurationMs)
        assertEquals(150, SegmentedBlockEntranceReducedAlphaDurationMs)
        assertEquals(12.dp, SegmentedBlockEntranceSlideDistance)
        assertEquals(Spring.DampingRatioNoBouncy, SegmentedBlockEntranceSpringDampingRatio, 0.0001f)
        assertTrue(SegmentedBlockEntranceSpringStiffness in 200f..250f)
        assertEquals(0, computeSegmentedBlockEntranceDelayMs(-1))
        assertEquals(0, computeSegmentedBlockEntranceDelayMs(0))
        assertEquals(60, computeSegmentedBlockEntranceDelayMs(1))
        assertEquals(120, computeSegmentedBlockEntranceDelayMs(2))
        assertEquals(180, computeSegmentedBlockEntranceDelayMs(3))
        assertEquals(180, computeSegmentedBlockEntranceDelayMs(5))

        assertTrue(SegmentedBlockEntranceAlphaEasing.transform(0.05f) in 0.08f..0.22f)
        assertTrue(SegmentedBlockEntranceAlphaEasing.transform(0.50f) in 0.72f..0.88f)
        assertEquals(1f, SegmentedBlockEntranceAlphaEasing.transform(1f), 0.0001f)
    }
}
