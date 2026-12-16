package app.amber.feature.ui.components.message

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.util.fastForEach
import app.amber.agent.R
import app.amber.ai.ui.UIMessagePart
import app.amber.core.memory.store.MemoryRepository
import app.amber.core.utils.JsonInstant
import app.amber.core.utils.JsonInstantPretty
import app.amber.core.utils.jsonPrimitiveOrNull
import app.amber.core.utils.maskSensitiveJson
import app.amber.core.utils.openUrl
import app.amber.feature.ui.components.richtext.MarkdownBlock
import app.amber.feature.ui.components.richtext.ZoomableAsyncImage
import app.amber.feature.ui.components.ui.Favicon
import app.amber.feature.ui.components.ui.workspaceColors
import app.amber.feature.ui.context.LocalSettings
import app.amber.feature.ui.theme.LocalAmberTokens
import app.amber.highlight.HighlightText
import com.composables.icons.lucide.Lucide
import com.composables.icons.lucide.Trash2
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.koin.compose.koinInject

@Composable
internal fun ToolCallPreviewSheet(
    toolName: String,
    arguments: JsonElement,
    content: JsonElement?,
    output: List<UIMessagePart>,
    displayTitle: String? = null,
    status: AgentToolStatus? = null,
    developerMode: Boolean = LocalSettings.current.developerMode,
    onDismissRequest: () -> Unit = {}
) {
    val memoryRepo: MemoryRepository = koinInject()
    val scope = rememberCoroutineScope()

    val memoryAction = arguments.getStringContent("action")
    val isMemoryOperation = toolName == ToolNames.MEMORY &&
        memoryAction in listOf(MemoryActions.CREATE, MemoryActions.EDIT)
    val memoryId = (content as? JsonObject)?.get("id")?.jsonPrimitiveOrNull?.intOrNull
    val context = LocalContext.current
    val screenReceipt = remember(toolName, arguments, content, context) {
        ScreenToolReceiptParser.parse(
            toolName = toolName,
            arguments = arguments,
            content = content,
            context = context,
        )
    }

    ModalBottomSheet(
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        onDismissRequest = onDismissRequest,
        content = {
            when {
                toolName == "send_to_chat" -> Text(
                    text = sendToChatTitle(status ?: AgentToolStatus.RUNNING),
                    modifier = Modifier.padding(20.dp),
                )
                content == null -> HumanToolDetailContent(
                    toolName = toolName,
                    displayTitle = displayTitle,
                    status = status,
                    arguments = arguments,
                    content = null,
                    output = emptyList(),
                    developerMode = developerMode,
                    onDeleteMemory = null,
                )

                screenReceipt != null -> ScreenToolReceiptDetailSheetContent(
                    toolName = toolName,
                    arguments = arguments,
                    content = content,
                    output = output,
                    receipt = screenReceipt,
                )

                toolName == ToolNames.SEARCH_WEB -> SearchWebPreview(
                    arguments = arguments,
                    content = content,
                )

                toolName == ToolNames.SCRAPE_WEB -> ScrapeWebPreview(content = content)
                else -> HumanToolDetailContent(
                    toolName = toolName,
                    displayTitle = displayTitle,
                    status = status,
                    arguments = arguments,
                    content = content,
                    output = output,
                    developerMode = developerMode,
                    onDeleteMemory = if (isMemoryOperation && memoryId != null) {
                        {
                            scope.launch {
                                memoryRepo.deleteMemory(memoryId)
                                onDismissRequest()
                            }
                        }
                    } else {
                        null
                    },
                )
            }
        },
    )
}

@Composable
private fun SearchWebPreview(
    arguments: JsonElement,
    content: JsonElement,
) {
    val context = LocalContext.current
    val items = content.jsonObject["items"]?.jsonArray ?: emptyList()
    val answer = content.getStringContent("answer")
    val query = arguments.getStringContent("query") ?: ""

    LazyColumn(
        modifier = Modifier
            .fillMaxHeight(0.8f)
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        item {
            Text(stringResource(R.string.chat_message_tool_search_prefix, query))
        }

        if (answer != null) {
            item {
                Card(
                    colors = CardDefaults.cardColors(
                        containerColor = MaterialTheme.colorScheme.primaryContainer
                    )
                ) {
                    MarkdownBlock(
                        content = answer,
                        modifier = Modifier
                            .padding(16.dp)
                            .fillMaxWidth(),
                        style = MaterialTheme.typography.bodySmall
                    )
                }
            }
        }

        if (items.isNotEmpty()) {
            items(items) { item ->
                val url = item.getStringContent("url") ?: return@items
                val title = item.getStringContent("title") ?: return@items
                val text = item.getStringContent("text") ?: return@items
                val itemImages = runCatching {
                    item.jsonObject["images"]?.jsonArray?.mapNotNull { it.jsonPrimitive.contentOrNull }
                }.getOrNull().orEmpty()

                Card(
                    onClick = { context.openUrl(url) },
                    colors = CardDefaults.cardColors(
                        containerColor = MaterialTheme.colorScheme.tertiaryContainer,
                    )
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 8.dp, horizontal = 16.dp),
                    ) {
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(16.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Favicon(
                                url = url,
                                modifier = Modifier.size(24.dp)
                            )
                            Column(modifier = Modifier.weight(1f)) {
                                Text(text = title, maxLines = 1)
                                Text(
                                    text = text,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                    style = MaterialTheme.typography.bodySmall
                                )
                                Text(
                                    text = url,
                                    maxLines = 1,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f)
                                )
                            }
                        }
                        // Per-item images
                        if (itemImages.isNotEmpty()) {
                            Row(
                                horizontalArrangement = Arrangement.spacedBy(4.dp),
                                modifier = Modifier.padding(top = 6.dp),
                            ) {
                                itemImages.take(2).forEach { imgUrl ->
                                    ZoomableAsyncImage(
                                        model = imgUrl,
                                        contentDescription = null,
                                        modifier = Modifier
                                            .height(56.dp)
                                            .widthIn(max = 80.dp)
                                            .clip(RoundedCornerShape(6.dp)),
                                    )
                                }
                            }
                        }
                    }
                }
            }
        } else {
            item {
                HighlightText(
                    code = JsonInstantPretty.encodeToString(content),
                    language = "json",
                    fontSize = 12.sp
                )
            }
        }
    }
}

@Composable
private fun ScrapeWebPreview(content: JsonElement) {
    val urls = content.jsonObject["urls"]?.jsonArray ?: emptyList()

    LazyColumn(
        modifier = Modifier
            .fillMaxHeight(0.8f)
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        item {
            Text(
                text = stringResource(
                    R.string.chat_message_tool_scrape_prefix,
                    urls.joinToString(", ") { it.getStringContent("url") ?: "" }
                )
            )
        }

        items(urls) { url ->
            val urlObject = url.jsonObject
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Text(
                    text = urlObject["url"]?.jsonPrimitive?.content ?: "",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.8f),
                    modifier = Modifier.fillMaxWidth()
                )
                Card {
                    MarkdownBlock(
                        content = urlObject["content"]?.jsonPrimitive?.content ?: "",
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(8.dp)
                    )
                }
            }
        }
    }
}

/**
 * Plain-language detail sheet for tool calls. By default shows only human-readable
 * destination, summary fields, readable content body, and outcome — never raw tool names
 * or JSON payloads. Raw debug details appear only behind the existing `developerMode` setting.
 */
@Composable
internal fun HumanToolDetailContent(
    toolName: String,
    displayTitle: String?,
    status: AgentToolStatus?,
    arguments: JsonElement,
    content: JsonElement?,
    output: List<UIMessagePart>,
    developerMode: Boolean,
    onDeleteMemory: (() -> Unit)? = null,
) {
    val tokens = LocalAmberTokens.current
    val workspace = workspaceColors()
    val summary = remember(toolName, displayTitle, arguments, content, output, status) {
        formatToolDetailSummary(
            toolName = toolName,
            displayTitle = displayTitle,
            arguments = arguments,
            content = content,
            output = output,
            status = status,
        )
    }
    var showDebugJson by remember(toolName) { mutableStateOf(false) }

    val badgeFg = when {
        summary.isError -> workspace.red
        status == AgentToolStatus.SUCCEEDED -> workspace.green
        else -> tokens.accent
    }
    val badgeBg = badgeFg.copy(alpha = if (tokens.isDark) 0.20f else 0.12f)

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .fillMaxHeight(0.8f)
            .padding(horizontal = 16.dp, vertical = 12.dp)
            .verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = summary.title,
                style = MaterialTheme.typography.titleMedium.copy(
                    fontSize = 18.sp,
                    fontWeight = FontWeight.SemiBold,
                ),
                color = tokens.ink,
                modifier = Modifier.weight(1f),
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )

            if (!summary.statusText.isNullOrBlank()) {
                Surface(
                    shape = RoundedCornerShape(999.dp),
                    color = badgeBg,
                ) {
                    Text(
                        text = summary.statusText,
                        color = badgeFg,
                        fontSize = 11.5.sp,
                        fontWeight = FontWeight.Medium,
                        maxLines = 1,
                        modifier = Modifier.padding(horizontal = 9.dp, vertical = 4.dp),
                    )
                }
            }

            if (onDeleteMemory != null) {
                IconButton(onClick = onDeleteMemory) {
                    Icon(
                        imageVector = Lucide.Trash2,
                        contentDescription = "删除记忆",
                        tint = tokens.ink2,
                    )
                }
            }
        }

        if (summary.fields.isNotEmpty()) {
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(14.dp),
                color = tokens.surface,
                border = BorderStroke(0.75.dp, tokens.line2),
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 14.dp, vertical = 10.dp),
                ) {
                    summary.fields.forEachIndexed { index, field ->
                        if (index > 0) {
                            HorizontalDivider(
                                modifier = Modifier.padding(vertical = 8.dp),
                                thickness = 0.5.dp,
                                color = tokens.line2,
                            )
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                            verticalAlignment = Alignment.Top,
                        ) {
                            Text(
                                text = field.label,
                                fontSize = 13.sp,
                                color = tokens.ink3,
                                modifier = Modifier.widthIn(min = 64.dp),
                            )
                            Text(
                                text = field.value,
                                fontSize = 13.5.sp,
                                lineHeight = 19.sp,
                                fontWeight = FontWeight.Medium,
                                color = tokens.ink,
                                modifier = Modifier.weight(1f),
                            )
                        }
                    }
                }
            }
        }

        if (!summary.contentBody.isNullOrBlank()) {
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(14.dp),
                color = tokens.surface,
                border = BorderStroke(0.75.dp, tokens.line2),
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 14.dp, vertical = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(
                        text = summary.contentLabel ?: "内容",
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Medium,
                        color = tokens.ink3,
                    )
                    Text(
                        text = summary.contentBody,
                        fontSize = 14.sp,
                        lineHeight = 21.sp,
                        color = tokens.ink,
                    )
                }
            }
        }

        if (!summary.resultSummary.isNullOrBlank()) {
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(14.dp),
                color = if (summary.isError) workspace.redContainer else tokens.surface,
                border = BorderStroke(
                    width = 0.75.dp,
                    color = if (summary.isError) workspace.red.copy(alpha = 0.30f) else tokens.line2,
                ),
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 14.dp, vertical = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Text(
                        text = "结果",
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Medium,
                        color = if (summary.isError) workspace.red else tokens.ink3,
                    )
                    Text(
                        text = summary.resultSummary,
                        fontSize = 13.5.sp,
                        lineHeight = 20.sp,
                        color = if (summary.isError) workspace.red else tokens.ink,
                    )
                }
            }
        }

        val images = output.filterIsInstance<UIMessagePart.Image>()
        if (images.isNotEmpty()) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                images.fastForEach { part ->
                    ZoomableAsyncImage(
                        model = part.url,
                        contentDescription = null,
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp)),
                    )
                }
            }
        }

        if (developerMode) {
            TextButton(
                onClick = { showDebugJson = !showDebugJson },
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 48.dp),
            ) {
                Text(
                    text = if (showDebugJson) "收起调试信息" else "查看调试信息（开发者模式）",
                    style = MaterialTheme.typography.labelMedium,
                    color = tokens.ink3,
                )
            }
            if (showDebugJson) {
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(12.dp),
                    color = tokens.surface2,
                    border = BorderStroke(0.5.dp, tokens.line2),
                ) {
                    Column(
                        modifier = Modifier.padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(
                            text = "工具标识：$toolName",
                            style = MaterialTheme.typography.labelSmall,
                            color = tokens.ink3,
                        )
                        SelectionContainer {
                            Text(
                                text = JsonInstantPretty.encodeToString(maskSensitiveJson(arguments)),
                                fontFamily = FontFamily.Monospace,
                                fontSize = 11.sp,
                                lineHeight = 16.sp,
                                color = tokens.ink2,
                            )
                        }
                        output.filterIsInstance<UIMessagePart.Text>().fastForEach { part ->
                            SelectionContainer {
                                Text(
                                    text = runCatching {
                                        JsonInstantPretty.encodeToString(
                                            maskSensitiveJson(JsonInstant.parseToJsonElement(part.text)),
                                        )
                                    }.getOrElse { part.text },
                                    fontFamily = FontFamily.Monospace,
                                    fontSize = 11.sp,
                                    lineHeight = 16.sp,
                                    color = tokens.ink2,
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}
