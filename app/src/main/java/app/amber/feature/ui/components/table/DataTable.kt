@file:Suppress("unused")

package app.amber.feature.ui.components.table

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.Placeable
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import app.amber.feature.ui.components.richtext.MarkdownBlock
import kotlin.math.max

private class DataTableMetrics {
    var columnWidths: IntArray = IntArray(0)
    var rowHeights: IntArray = IntArray(0)
    var headerHeight: Int = 0
    var tableWidth: Int = 0
}

/**
 * DataTable（自定义布局 + 横向滚动 + 行内等高）
 * - 使用单次遍历 Layout + drawBehind，每个单元格仅测量一次（兼容 Lookahead），
 *   避免在 LazyColumn 滚动期间为每个单元格创建嵌套 SubcomposeLayout 子组合
 * - 高度自适应内容（不提供纵向滚动）
 * - 宽度可超出视口，外层内置 horizontalScroll
 */
@Composable
fun DataTable(
    headers: List<@Composable () -> Unit>,
    rows: List<List<@Composable () -> Unit>>,
    modifier: Modifier = Modifier,
    cellPadding: Dp = 4.dp,
    cellBorder: BorderStroke? = BorderStroke(0.5.dp, MaterialTheme.colorScheme.outlineVariant),
    headerBackground: Color = MaterialTheme.colorScheme.surfaceVariant,
    zebraStriping: Boolean = false,
    columnMinWidths: List<Dp> = emptyList(),
    columnMaxWidths: List<Dp> = emptyList(),
    cellAlignment: Alignment = Alignment.CenterStart,
    headerCellModifier: @Composable (column: Int) -> Modifier = { Modifier },
    bodyCellModifier: @Composable (row: Int, column: Int) -> Modifier = { _, _ -> Modifier },
) {
    val hScroll = rememberScrollState()
    val surfaceContainer = MaterialTheme.colorScheme.surfaceContainer
    val columnCount = max(headers.size, rows.maxOfOrNull { it.size } ?: 0)
    val rowCount = rows.size
    if (columnCount == 0) {
        Box(modifier = modifier.horizontalScroll(hScroll))
        return
    }
    val metrics = remember { DataTableMetrics() }

    Box(
        modifier = modifier
            .horizontalScroll(hScroll)
    ) {
        Layout(
            content = {
                for (c in 0 until columnCount) {
                    CellContentBox(
                        modifier = headerCellModifier(c),
                        padding = cellPadding,
                        alignment = cellAlignment,
                    ) {
                        headers.getOrNull(c)?.invoke()
                    }
                }
                for (r in 0 until rowCount) {
                    val row = rows[r]
                    for (c in 0 until columnCount) {
                        CellContentBox(
                            modifier = bodyCellModifier(r, c),
                            padding = cellPadding,
                            alignment = cellAlignment,
                        ) {
                            row.getOrNull(c)?.invoke()
                        }
                    }
                }
            },
            modifier = Modifier
                .clip(MaterialTheme.shapes.small)
                .border(BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant), MaterialTheme.shapes.small)
                .drawBehind {
                    val colWidths = metrics.columnWidths
                    val rowHeights = metrics.rowHeights
                    val headerHeight = metrics.headerHeight
                    val tableWidth = metrics.tableWidth.toFloat()
                    if (headerHeight > 0) {
                        drawRect(
                            color = headerBackground,
                            size = Size(tableWidth, headerHeight.toFloat()),
                        )
                    }
                    if (zebraStriping) {
                        var y = headerHeight.toFloat()
                        for (index in rowHeights.indices) {
                            val height = rowHeights[index]
                            if (index % 2 == 1 && height > 0) {
                                drawRect(
                                    color = surfaceContainer,
                                    topLeft = Offset(0f, y),
                                    size = Size(tableWidth, height.toFloat()),
                                )
                            }
                            y += height
                        }
                    }
                    if (cellBorder != null) {
                        val strokeWidth = cellBorder.width.toPx()
                        var x = 0f
                        drawLine(cellBorder.brush, start = Offset(x, 0f), end = Offset(x, size.height), strokeWidth = strokeWidth)
                        for (width in colWidths) {
                            x += width
                            drawLine(cellBorder.brush, start = Offset(x, 0f), end = Offset(x, size.height), strokeWidth = strokeWidth)
                        }

                        var y = 0f
                        drawLine(cellBorder.brush, start = Offset(0f, y), end = Offset(tableWidth, y), strokeWidth = strokeWidth)
                        y += headerHeight
                        drawLine(cellBorder.brush, start = Offset(0f, y), end = Offset(tableWidth, y), strokeWidth = strokeWidth)
                        for (height in rowHeights) {
                            y += height
                            drawLine(cellBorder.brush, start = Offset(0f, y), end = Offset(tableWidth, y), strokeWidth = strokeWidth)
                        }
                    }
                },
        ) { measurables, constraints ->
            val expectedCount = columnCount + rowCount * columnCount
            if (measurables.size < expectedCount) return@Layout layout(0, 0) {}

            val infinity = Constraints.Infinity
            val unbounded = Constraints(0, infinity, 0, infinity)
            val minWidthsPx = IntArray(columnCount) { i -> columnMinWidths.getOrNull(i)?.roundToPx() ?: 0 }
            val maxWidthsPx = IntArray(columnCount) { i -> columnMaxWidths.getOrNull(i)?.roundToPx() ?: Int.MAX_VALUE }
            val cellConstraints = Array(columnCount) { c ->
                if (maxWidthsPx[c] != Int.MAX_VALUE) {
                    Constraints(0, maxWidthsPx[c], 0, infinity)
                } else {
                    unbounded
                }
            }
            val colWidths = IntArray(columnCount) { 0 }
            val headerContent = arrayOfNulls<Placeable>(columnCount)
            val bodyContent = arrayOfNulls<Placeable>(rowCount * columnCount)

            var headerHeight = 0
            for (c in 0 until columnCount) {
                val p = measurables[c].measure(cellConstraints[c])
                colWidths[c] = max(colWidths[c], max(p.width, minWidthsPx[c])).coerceAtMost(maxWidthsPx[c])
                headerHeight = max(headerHeight, p.height)
                headerContent[c] = p
            }

            val rowHeights = IntArray(rowCount)
            for (r in 0 until rowCount) {
                var rowH = 0
                val rowBase = r * columnCount
                for (c in 0 until columnCount) {
                    val idx = rowBase + c
                    val p = measurables[columnCount + idx].measure(cellConstraints[c])
                    colWidths[c] = max(colWidths[c], max(p.width, minWidthsPx[c])).coerceAtMost(maxWidthsPx[c])
                    rowH = max(rowH, p.height)
                    bodyContent[idx] = p
                }
                rowHeights[r] = rowH
            }

            var tableWidth = 0
            for (w in colWidths) tableWidth += w
            var bodyHeight = 0
            for (h in rowHeights) bodyHeight += h
            val tableHeight = headerHeight + bodyHeight
            val finalWidth = tableWidth.coerceAtMost(constraints.maxWidth)
            val finalHeight = tableHeight.coerceIn(constraints.minHeight, constraints.maxHeight)
            metrics.columnWidths = colWidths
            metrics.rowHeights = rowHeights
            metrics.headerHeight = headerHeight
            metrics.tableWidth = tableWidth

            val currentLayoutDirection = layoutDirection
            layout(finalWidth, finalHeight) {
                fun Placeable.placeAligned(x: Int, y: Int, cellWidth: Int, cellHeight: Int) {
                    val offset = cellAlignment.align(
                        size = IntSize(width, height),
                        space = IntSize(cellWidth, cellHeight),
                        layoutDirection = currentLayoutDirection,
                    )
                    placeRelative(x + offset.x, y + offset.y)
                }

                var x = 0
                for (c in 0 until columnCount) {
                    headerContent[c]?.placeAligned(x, 0, colWidths[c], headerHeight)
                    x += colWidths[c]
                }
                var y = headerHeight
                for (r in 0 until rowCount) {
                    x = 0
                    val rowBase = r * columnCount
                    for (c in 0 until columnCount) {
                        bodyContent[rowBase + c]?.placeAligned(x, y, colWidths[c], rowHeights[r])
                        x += colWidths[c]
                    }
                    y += rowHeights[r]
                }
            }
        }
    }
}

@Composable
private fun CellContentBox(
    modifier: Modifier = Modifier,
    padding: Dp,
    alignment: Alignment,
    content: @Composable () -> Unit,
) {
    Box(
        modifier = modifier.padding(padding),
        contentAlignment = alignment,
    ) {
        content()
    }
}

// -------------------- 示例 --------------------
@Preview(showBackground = true)
@Composable
private fun DataTablePreview() {
    Surface {
        val headers = listOf<@Composable () -> Unit>(
            { Text("Semester", style = MaterialTheme.typography.labelLarge) },
            { Text("Attendance", style = MaterialTheme.typography.labelLarge) },
            { Text("Notes / Example", style = MaterialTheme.typography.labelLarge) },
        )

        val rows = listOf<List<@Composable () -> Unit>>(
            listOf<@Composable () -> Unit>(
                { Text("Fall 2024") },
                { Text("Excellent", style = MaterialTheme.typography.bodyMedium) },
                { Text("x² + y² = 1") },
            ),
            listOf(
                { Text("Fall 2024") },
                { Text("Good", style = MaterialTheme.typography.bodyMedium) },
                { Text("∑ k = n(n+1)/2", maxLines = 2, overflow = TextOverflow.Ellipsis) },
            ),
            listOf(
                { Text("Fall 2024") },
                { Text("Fair", style = MaterialTheme.typography.bodyMedium) },
                { MarkdownBlock("这行更高会把整行拉齐! 这是一个很长的文本用来测试换行功能!  \n>haha") },
            ),
        )

        DataTable(
            headers = headers,
            rows = rows,
            columnMinWidths = listOf(60.dp, 100.dp, 80.dp),
            columnMaxWidths = listOf(120.dp, 100.dp, 200.dp),
            zebraStriping = false,
        )
    }
}
