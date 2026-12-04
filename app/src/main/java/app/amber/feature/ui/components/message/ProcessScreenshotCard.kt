package app.amber.feature.ui.components.message

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.PlatformTextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.LineHeightStyle
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.amber.feature.ui.components.ui.ImagePreviewDialog
import app.amber.feature.ui.theme.LocalAmberTokens
import app.amber.feature.ui.theme.LocalAmberType
import coil3.compose.AsyncImage
import com.composables.icons.lucide.ChevronDown
import com.composables.icons.lucide.ChevronUp
import com.composables.icons.lucide.Lucide

private val ProcessCardPlatformTextStyle = PlatformTextStyle(includeFontPadding = false)
private val ProcessCardLineHeightStyle = LineHeightStyle(
    alignment = LineHeightStyle.Alignment.Center,
    trim = LineHeightStyle.Trim.Both,
)
private val ProcessCardShape = RoundedCornerShape(16.dp)
private val ProcessThumbShape = RoundedCornerShape(8.dp)
private val ProcessShotShape = RoundedCornerShape(12.dp)
private val ProcessBadgeShape = RoundedCornerShape(999.dp)

internal const val PROCESS_SCREENSHOT_CARD_TAG = "process-screenshot-card"
internal const val PROCESS_SCREENSHOT_HEADER_TAG = "process-screenshot-card-header"
internal const val PROCESS_SCREENSHOT_BODY_TAG = "process-screenshot-card-body"

/**
 * Collapsible timeline card grouping all process screenshots from a single run (same `runId`
 * or single tool invocation), aligned with iOS's 「过程截图」 card:
 * - Collapsed by default so multi-step virtual-screen or cross-device runs never flood the timeline.
 * - Header shows the latest screenshot thumbnail, `过程截图 · N 张`, subtitle `自动化过程截图`,
 *   and right-aligned `展开 ⌄` / `收起 ⌃`.
 * - Expanded body renders screenshots in order with a one-line caption inside a vertically
 *   scrollable bounded container, naturally pushing following bubbles down without overlap.
 * - Tapping any screenshot opens the existing fullscreen [ImagePreviewDialog].
 */
@Composable
internal fun ProcessScreenshotCard(
    group: ProcessScreenshotGroup,
    modifier: Modifier = Modifier,
) {
    if (group.items.isEmpty()) return
    val tokens = LocalAmberTokens.current
    val amberType = LocalAmberType.current
    val context = LocalContext.current
    val reduceMotion = remember(context) { UIGenerationMotion.isReduceMotionEnabled(context) }

    var expanded by rememberSaveable(group.runKey) { mutableStateOf(false) }
    var previewStartIndex by remember(group.runKey) { mutableIntStateOf(-1) }

    val latestItem = group.items.last()
    val countTitle = "过程截图 · ${group.items.size} 张"
    val toggleLabel = if (expanded) "收起" else "展开"

    Surface(
        modifier = modifier
            .fillMaxWidth()
            .clipToBounds()
            .testTag(PROCESS_SCREENSHOT_CARD_TAG),
        shape = ProcessCardShape,
        color = tokens.surface,
        contentColor = tokens.ink,
        tonalElevation = 0.dp,
        shadowElevation = 0.dp,
        border = BorderStroke(0.75.dp, tokens.line),
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(ProcessCardShape)
                    .clickable(role = Role.Button) { expanded = !expanded }
                    .semantics {
                        contentDescription = "$countTitle，自动化过程截图，点击$toggleLabel"
                    }
                    .testTag(PROCESS_SCREENSHOT_HEADER_TAG)
                    .padding(horizontal = 12.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Box(
                    modifier = Modifier
                        .width(34.dp)
                        .height(44.dp)
                        .clip(ProcessThumbShape)
                        .background(tokens.surface2)
                        .border(0.5.dp, tokens.line, ProcessThumbShape),
                ) {
                    AsyncImage(
                        model = latestItem.url,
                        contentDescription = null,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxSize(),
                    )
                }

                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    Text(
                        text = countTitle,
                        style = amberType.body.copy(
                            fontSize = 14.sp,
                            lineHeight = 20.sp,
                            fontWeight = FontWeight.SemiBold,
                            platformStyle = ProcessCardPlatformTextStyle,
                            lineHeightStyle = ProcessCardLineHeightStyle,
                        ),
                        color = tokens.ink,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = "自动化过程截图",
                        style = amberType.secondary.copy(
                            fontSize = 12.sp,
                            lineHeight = 17.sp,
                            platformStyle = ProcessCardPlatformTextStyle,
                            lineHeightStyle = ProcessCardLineHeightStyle,
                        ),
                        color = tokens.ink3,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }

                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Text(
                        text = toggleLabel,
                        style = amberType.meta.copy(
                            fontSize = 12.5.sp,
                            lineHeight = 17.sp,
                            fontWeight = FontWeight.Medium,
                            platformStyle = ProcessCardPlatformTextStyle,
                            lineHeightStyle = ProcessCardLineHeightStyle,
                        ),
                        color = tokens.ink3,
                        maxLines = 1,
                    )
                    Icon(
                        imageVector = if (expanded) Lucide.ChevronUp else Lucide.ChevronDown,
                        contentDescription = null,
                        tint = tokens.ink3,
                        modifier = Modifier.size(15.dp),
                    )
                }
            }

            if (reduceMotion) {
                if (expanded) {
                    ProcessScreenshotExpandedBody(
                        items = group.items,
                        onOpenPreview = { previewStartIndex = it },
                    )
                }
            } else {
                AnimatedVisibility(
                    visible = expanded,
                    enter = expandVertically(
                        animationSpec = tween(durationMillis = 220, easing = FastOutSlowInEasing),
                    ) + fadeIn(animationSpec = tween(durationMillis = 160)),
                    exit = shrinkVertically(
                        animationSpec = tween(durationMillis = 180, easing = FastOutSlowInEasing),
                    ) + fadeOut(animationSpec = tween(durationMillis = 120)),
                ) {
                    ProcessScreenshotExpandedBody(
                        items = group.items,
                        onOpenPreview = { previewStartIndex = it },
                    )
                }
            }
        }
    }

    if (previewStartIndex >= 0 && group.items.isNotEmpty()) {
        val urls = remember(group.items) { group.items.map { it.url } }
        val page = previewStartIndex.coerceIn(0, urls.lastIndex)
        key(page, urls) {
            ImagePreviewDialog(
                images = urls,
                initialPage = page,
                onDismissRequest = { previewStartIndex = -1 },
            )
        }
    }
}

@Composable
private fun ProcessScreenshotExpandedBody(
    items: List<ProcessScreenshotItem>,
    onOpenPreview: (Int) -> Unit,
) {
    val tokens = LocalAmberTokens.current
    val amberType = LocalAmberType.current
    val scrollState = rememberScrollState()

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .testTag(PROCESS_SCREENSHOT_BODY_TAG),
    ) {
        HorizontalDivider(thickness = 0.5.dp, color = tokens.line)
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(max = 420.dp)
                .verticalScroll(scrollState)
                .padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            items.forEachIndexed { index, item ->
                key(item.id) {
                    val captionText = item.caption?.takeIf { it.isNotBlank() } ?: "第 ${index + 1} 张过程截图"
                    Column(
                        modifier = Modifier.fillMaxWidth(),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(ProcessShotShape)
                                .background(tokens.surface2)
                                .border(0.5.dp, tokens.line, ProcessShotShape)
                                .clickable(role = Role.Image) { onOpenPreview(index) }
                                .testTag("process-screenshot-item-$index"),
                            contentAlignment = Alignment.Center,
                        ) {
                            AsyncImage(
                                model = item.url,
                                contentDescription = captionText,
                                contentScale = ContentScale.Fit,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(min = 120.dp, max = 280.dp),
                            )
                            Surface(
                                modifier = Modifier
                                    .align(Alignment.TopStart)
                                    .padding(8.dp),
                                shape = ProcessBadgeShape,
                                color = Color.Black.copy(alpha = 0.56f),
                            ) {
                                Text(
                                    text = "${index + 1}/${items.size}",
                                    color = Color.White,
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.Medium,
                                    maxLines = 1,
                                    modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp),
                                )
                            }
                        }

                        Text(
                            text = captionText,
                            style = amberType.secondary.copy(
                                fontSize = 12.5.sp,
                                lineHeight = 18.sp,
                                platformStyle = ProcessCardPlatformTextStyle,
                                lineHeightStyle = ProcessCardLineHeightStyle,
                            ),
                            color = if (item.caption.isNullOrBlank()) tokens.ink3 else tokens.ink2,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 2.dp),
                        )
                    }
                }
            }
        }
    }
}
