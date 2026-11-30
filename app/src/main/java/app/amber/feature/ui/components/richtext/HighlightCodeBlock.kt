package app.amber.feature.ui.components.richtext

import android.content.ClipData
import android.net.Uri
import androidx.activity.compose.ManagedActivityResultLauncher
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.Crossfade
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.tween
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.Clipboard
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.OffsetMapping
import androidx.compose.ui.text.input.TransformedText
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.unit.TextUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime
import app.amber.highlight.HighlightTextColorPalette
import app.amber.highlight.Highlighter
import app.amber.highlight.LocalHighlighter
import app.amber.highlight.buildHighlightText
import app.amber.highlight.nativebridge.HighlightNativeSwitch
import com.composables.icons.lucide.Lucide
import com.composables.icons.lucide.ArrowDown
import com.composables.icons.lucide.ArrowUp
import com.composables.icons.lucide.Copy
import com.composables.icons.lucide.CloudDownload
import com.composables.icons.lucide.Eye
import app.amber.agent.R
import app.amber.agent.Screen
import app.amber.feature.ui.context.LocalChatFontScale
import app.amber.feature.ui.context.LocalNavController
import app.amber.feature.ui.context.LocalSettings
import app.amber.feature.ui.context.Navigator
import app.amber.feature.ui.modifier.onClick
import app.amber.feature.ui.theme.AtomOneDarkPalette
import app.amber.feature.ui.theme.AtomOneLightPalette
import app.amber.feature.ui.theme.JetbrainsMono
import app.amber.feature.ui.theme.LocalDarkMode
import app.amber.core.utils.base64Encode
import app.amber.core.utils.toDp
import java.util.LinkedHashMap
import kotlin.time.Clock

private const val COLLAPSE_LINES = 10
private const val CODE_HIGHLIGHT_CROSSFADE_MS = 120
private const val MAX_HIGHLIGHT_LINE_LENGTH = 4096
private const val MAX_DEFAULT_HIGHLIGHT_LENGTH = 4096 // Matches HighlightText's long-code path.
private const val HIGHLIGHT_CACHE_MAX_ENTRIES = 64
private const val HIGHLIGHT_CACHE_MAX_CHARS = 400_000

private data class CodeHighlightKey(
    val code: String,
    val language: String,
    val colors: HighlightTextColorPalette,
    val wrappedLines: Boolean,
    val nativeEnabled: Boolean,
    val highlighterIdentity: Int,
)

/** Stores only immutable render data; keys do not retain a Highlighter or Android Context. */
private object CodeHighlightCache {
    private val lock = Any()
    private val entries = LinkedHashMap<CodeHighlightKey, List<AnnotatedString>>(64, 0.75f, true)
    private var totalChars = 0

    fun get(key: CodeHighlightKey): List<AnnotatedString>? = synchronized(lock) { entries[key] }

    fun put(key: CodeHighlightKey, lines: List<AnnotatedString>) = synchronized(lock) {
        val cost = key.code.length + lines.sumOf { it.length }
        if (cost > HIGHLIGHT_CACHE_MAX_CHARS) return@synchronized
        entries.put(key, lines)?.let { previous ->
            totalChars -= key.code.length + previous.sumOf { it.length }
        }
        totalChars += cost
        while (entries.size > HIGHLIGHT_CACHE_MAX_ENTRIES || totalChars > HIGHLIGHT_CACHE_MAX_CHARS) {
            val iterator = entries.entries.iterator()
            val eldest = iterator.next()
            totalChars -= eldest.key.code.length + eldest.value.sumOf { it.length }
            iterator.remove()
        }
    }
}

internal fun displayCodeBlockContent(
    code: String,
    isExpanded: Boolean,
    activeStreamingBlock: Boolean,
): String {
    if (activeStreamingBlock || isExpanded) return code
    return code.lines().take(COLLAPSE_LINES).joinToString("\n")
}

internal fun buildCodeBlockLineNumbers(lineCount: Int): String {
    if (lineCount <= 0) return ""
    val width = lineCount.toString().length
    return buildString(lineCount * (width + 1)) {
        for (index in 1..lineCount) {
            if (index > 1) append('\n')
            append(index.toString().padStart(width, ' '))
        }
    }
}

@Composable
fun HighlightCodeBlock(
    code: String,
    language: String,
    modifier: Modifier = Modifier,
    completeCodeBlock: Boolean = true,
    style: TextStyle? = null,
    forceAutoWrap: Boolean = false,
) {
    val darkMode = LocalDarkMode.current
    val colorPalette = if (darkMode) AtomOneDarkPalette else AtomOneLightPalette
    val scrollState = rememberScrollState()
    val clipboardManager = LocalClipboard.current
    val scope = rememberCoroutineScope()
    val navController = LocalNavController.current
    val context = LocalContext.current
    val settings = LocalSettings.current

    var isExpanded by remember(settings.displaySetting.codeBlockAutoCollapse) {
        mutableStateOf(!settings.displaySetting.codeBlockAutoCollapse)
    }
    val autoWrap = forceAutoWrap || settings.displaySetting.codeBlockAutoWrap
    val showLineNumbers = settings.displaySetting.showLineNumbers

    val createDocumentLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("*/*")
    ) { uri: Uri? ->
        uri?.let {
            scope.launch {
                try {
                    context.contentResolver.openOutputStream(it)?.use { outputStream ->
                        outputStream.write(code.toByteArray())
                    }
                } catch (e: Exception) {
                    e.printStackTrace()
                }
            }
        }
    }

    Column(
        modifier = modifier
            .border(1.dp, MaterialTheme.colorScheme.outlineVariant, MaterialTheme.shapes.large)
            .clip(MaterialTheme.shapes.large)
            .background(MaterialTheme.colorScheme.surfaceContainer),
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .background(MaterialTheme.colorScheme.surfaceContainerHighest)
                .padding(horizontal = 12.dp, vertical = 8.dp)
        ) {
            HighlightCodeActions(
                language = language,
                scope = scope,
                clipboardManager = clipboardManager,
                code = code,
                createDocumentLauncher = createDocumentLauncher,
                navController = navController,
                completeCodeBlock = completeCodeBlock,
            )
        }
        // 默认 12sp 代码字号随聊天字号比例缩放；显式传入 style 的调用方
        // （工具预览等 chrome 小字）不缩放。
        val effectiveStyle = style ?: TextStyle(
            fontSize = 12.sp * LocalChatFontScale.current,
            lineHeight = 16.sp * LocalChatFontScale.current,
        )
        val codeTextStyle = LocalTextStyle.current.merge(effectiveStyle)
        val activeStreamingBlock = LocalStreamingTailActive.current != null
        Column(
            modifier = Modifier.padding(start = 12.dp, end = 12.dp, top = 8.dp, bottom = 8.dp)
        ) {
            when {
                completeCodeBlock && language == "mermaid" -> {
                    Mermaid(
                        code = code,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                else -> {
                    val textStyle = codeTextStyle
                    val codeLines = remember(code) { code.lines() }
                    val displayCode = remember(code, isExpanded, activeStreamingBlock) {
                        displayCodeBlockContent(
                            code = code,
                            isExpanded = isExpanded,
                            activeStreamingBlock = activeStreamingBlock,
                        )
                    }
                    val displayLines = remember(displayCode) { displayCode.lines() }

                    // 如果显示行号且自动换行，需要逐行渲染以保持对齐
                    when {
                        showLineNumbers && autoWrap -> {
                            CodeBlockWithLineNumbersWrapped(
                                displayCode = displayCode,
                                displayLines = displayLines,
                                language = language,
                                textStyle = textStyle,
                                colorPalette = colorPalette,
                                completeCodeBlock = completeCodeBlock,
                            )
                        }
                        else -> {
                            CodeBlockDefault(
                                displayCode = displayCode,
                                displayLines = displayLines,
                                language = language,
                                textStyle = textStyle,
                                colorPalette = colorPalette,
                                autoWrap = autoWrap,
                                showLineNumbers = showLineNumbers,
                                scrollState = scrollState,
                                completeCodeBlock = completeCodeBlock,
                                activeStreamingBlock = activeStreamingBlock,
                            )
                        }
                    }

                    Spacer(Modifier.height(4.dp))
                    // 代码折叠按钮
                    if (settings.displaySetting.codeBlockAutoCollapse && codeLines.size > COLLAPSE_LINES) {
                        Box(
                            modifier = Modifier
                                .onClick {
                                    isExpanded = !isExpanded
                                }
                                .fillMaxWidth(),
                        ) {
                            Row(
                                modifier = Modifier
                                    .align(Alignment.Center)
                                    .padding(vertical = 4.dp),
                                horizontalArrangement = Arrangement.spacedBy(4.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Icon(
                                    imageVector = if (isExpanded) Lucide.ArrowUp else Lucide.ArrowDown,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f),
                                    modifier = Modifier.size(textStyle.fontSize.toDp())
                                )
                                Text(
                                    text = if (isExpanded) {
                                        stringResource(id = R.string.code_block_collapse)
                                    } else {
                                        stringResource(id = R.string.code_block_expand)
                                    },
                                    fontSize = textStyle.fontSize,
                                    lineHeight = textStyle.lineHeight,
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun CodeBlockWithLineNumbersWrapped(
    displayCode: String,
    displayLines: List<String>,
    language: String,
    textStyle: TextStyle,
    colorPalette: HighlightTextColorPalette,
    completeCodeBlock: Boolean = true,
) {
    val lineNumberWidth = remember(displayLines.size) {
        displayLines.size.toString().length
    }
    val highlighter = LocalHighlighter.current
    val key = CodeHighlightKey(
        code = displayCode,
        language = language,
        colors = colorPalette,
        wrappedLines = true,
        nativeEnabled = HighlightNativeSwitch.config.enabled(),
        highlighterIdentity = System.identityHashCode(highlighter),
    )
    var highlightedLines by remember(key) {
        mutableStateOf(CodeHighlightCache.get(key) ?: emptyList())
    }
    LaunchedEffect(key, completeCodeBlock) {
        if (completeCodeBlock && highlightedLines.isEmpty()) {
            CodeHighlightCache.get(key)?.let {
                highlightedLines = it
                return@LaunchedEffect
            }
            val result = withContext(Dispatchers.Default) {
                val codeToHighlight = displayLines.joinToString("\n") { line ->
                    if (line.length > MAX_HIGHLIGHT_LINE_LENGTH) {
                        " ".repeat(line.length)
                    } else {
                        line
                    }
                }
                val tokens = highlighter.highlight(codeToHighlight, language)
                val highlightedCode = buildAnnotatedString {
                    tokens.forEach { buildHighlightText(it, colorPalette) }
                }
                if (highlightedCode.length != displayCode.length) {
                    displayLines.map(::AnnotatedString)
                } else {
                    var start = 0
                    displayLines.map { line ->
                        val highlightedLine = if (line.length <= MAX_HIGHLIGHT_LINE_LENGTH) {
                            highlightedCode.subSequence(start, start + line.length)
                        } else {
                            AnnotatedString(line)
                        }
                        start += line.length + 1
                        highlightedLine
                    }
                }
            }
            CodeHighlightCache.put(key, result)
            highlightedLines = result
        }
    }
    SelectionContainer {
        Column {
            displayLines.forEachIndexed { index, line ->
                Row(
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        text = (index + 1).toString().padStart(lineNumberWidth, ' '),
                        fontSize = textStyle.fontSize,
                        lineHeight = textStyle.lineHeight,
                        fontFamily = JetbrainsMono,
                        color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.4f),
                        softWrap = false,
                        modifier = Modifier.padding(end = 8.dp)
                    )
                    val displayLineText = if (completeCodeBlock) {
                        highlightedLines.getOrNull(index)
                            ?.takeIf { it.text == line }
                            ?: AnnotatedString(line)
                    } else {
                        AnnotatedString(line)
                    }
                    Text(
                        text = displayLineText,
                        fontSize = textStyle.fontSize,
                        lineHeight = textStyle.lineHeight,
                        overflow = TextOverflow.Visible,
                        softWrap = true,
                        fontFamily = JetbrainsMono,
                        fontStyle = FontStyle.Normal,
                        fontWeight = FontWeight.Normal,
                        modifier = Modifier.weight(1f),
                    )
                }
            }
        }
    }
}

@Composable
private fun CodeBlockDefault(
    displayCode: String,
    displayLines: List<String>,
    language: String,
    textStyle: TextStyle,
    colorPalette: HighlightTextColorPalette,
    autoWrap: Boolean,
    showLineNumbers: Boolean,
    scrollState: ScrollState,
    completeCodeBlock: Boolean = true,
    activeStreamingBlock: Boolean = false,
) {
    // Settled historical blocks enter composition already complete: skip Crossfade
    // and animateContentSize() to avoid extra sub-compositions and layout animations on scroll.
    val animateTransition = remember { activeStreamingBlock || !completeCodeBlock }
    Row(
        modifier = if (autoWrap) {
            Modifier.fillMaxWidth()
        } else {
            Modifier.horizontalScroll(scrollState)
        }
    ) {
        // 行号列：合并为单个 \n 拼接 Text，避免长代码块创建上百个独立行号节点。
        if (showLineNumbers) {
            val lineNumbersText = remember(displayLines.size) {
                buildCodeBlockLineNumbers(displayLines.size)
            }
            Text(
                text = lineNumbersText,
                fontSize = textStyle.fontSize,
                lineHeight = textStyle.lineHeight,
                fontFamily = JetbrainsMono,
                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.4f),
                softWrap = false,
                modifier = Modifier.padding(end = 8.dp),
            )
        }

        // 代码列：autoWrap 时占满剩余宽度，softWrap 才能在最大宽度处折行；
        // 否则保持 wrap-content 让 horizontalScroll 生效。
        SelectionContainer(
            modifier = if (autoWrap) Modifier.weight(1f) else Modifier
        ) {
            SmoothHighlightText(
                highlighted = completeCodeBlock,
                animateTransition = animateTransition,
                code = displayCode,
                language = language,
                textStyle = textStyle,
                colorPalette = colorPalette,
                overflow = TextOverflow.Visible,
                softWrap = autoWrap,
                modifier = if (animateTransition) Modifier.animateContentSize() else Modifier,
            )
        }
    }
}

@Composable
private fun SmoothHighlightText(
    highlighted: Boolean,
    animateTransition: Boolean,
    code: String,
    language: String,
    textStyle: TextStyle,
    colorPalette: HighlightTextColorPalette,
    overflow: TextOverflow,
    softWrap: Boolean,
    modifier: Modifier = Modifier,
) {
    if (!animateTransition && highlighted) {
        CachedHighlightText(
            code = code,
            language = language,
            completeCodeBlock = true,
            fontSize = textStyle.fontSize,
            lineHeight = textStyle.lineHeight,
            colors = colorPalette,
            overflow = overflow,
            softWrap = softWrap,
            fontFamily = JetbrainsMono,
            modifier = modifier,
        )
        return
    }
    Crossfade(
        targetState = highlighted,
        animationSpec = tween(CODE_HIGHLIGHT_CROSSFADE_MS),
        label = "code-highlight",
        modifier = modifier,
    ) { showHighlight ->
        if (showHighlight) {
            CachedHighlightText(
                code = code,
                language = language,
                completeCodeBlock = highlighted,
                fontSize = textStyle.fontSize,
                lineHeight = textStyle.lineHeight,
                colors = colorPalette,
                overflow = overflow,
                softWrap = softWrap,
                fontFamily = JetbrainsMono,
            )
        } else {
            Text(
                text = code,
                fontSize = textStyle.fontSize,
                lineHeight = textStyle.lineHeight,
                overflow = overflow,
                softWrap = softWrap,
                fontFamily = JetbrainsMono,
            )
        }
    }
}

@Composable
private fun CachedHighlightText(
    code: String,
    language: String,
    completeCodeBlock: Boolean,
    fontSize: TextUnit,
    lineHeight: TextUnit,
    colors: HighlightTextColorPalette,
    overflow: TextOverflow,
    softWrap: Boolean,
    fontFamily: FontFamily,
    modifier: Modifier = Modifier,
) {
    val highlighter = LocalHighlighter.current
    val key = CodeHighlightKey(
        code = code,
        language = language,
        colors = colors,
        wrappedLines = false,
        nativeEnabled = HighlightNativeSwitch.config.enabled(),
        highlighterIdentity = System.identityHashCode(highlighter),
    )
    var annotatedString by remember(key) {
        mutableStateOf(CodeHighlightCache.get(key)?.singleOrNull() ?: AnnotatedString(code))
    }
    LaunchedEffect(key, completeCodeBlock) {
        if (completeCodeBlock && code.length <= MAX_DEFAULT_HIGHLIGHT_LENGTH) {
            CodeHighlightCache.get(key)?.singleOrNull()?.let {
                annotatedString = it
                return@LaunchedEffect
            }
            val result = withContext(Dispatchers.Default) {
                val tokens = highlighter.highlight(code, language)
                buildAnnotatedString {
                    tokens.forEach { buildHighlightText(it, colors) }
                }
            }
            CodeHighlightCache.put(key, listOf(result))
            annotatedString = result
        }
    }
    Text(
        text = annotatedString,
        fontSize = fontSize,
        lineHeight = lineHeight,
        overflow = overflow,
        softWrap = softWrap,
        fontFamily = fontFamily,
        fontStyle = FontStyle.Normal,
        fontWeight = FontWeight.Normal,
        modifier = modifier,
    )
}

@Composable
private fun HighlightCodeActions(
    language: String,
    scope: CoroutineScope,
    clipboardManager: Clipboard,
    code: String,
    createDocumentLauncher: ManagedActivityResultLauncher<String, Uri?>,
    navController: Navigator,
    completeCodeBlock: Boolean = true,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = language,
            fontSize = 12.sp,
            lineHeight = 12.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant
                .copy(alpha = 0.5f),
        )
        Spacer(Modifier.weight(1f))
        Row(
            horizontalArrangement = Arrangement.spacedBy(16.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            val iconSize = 16.dp
            val iconTint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f)

            Icon(
                imageVector = Lucide.CloudDownload,
                contentDescription = stringResource(id = R.string.chat_page_save),
                tint = iconTint,
                modifier = Modifier
                    .clip(RoundedCornerShape(4.dp))
                    .onClick {
                        val extension = when (language.lowercase()) {
                            "kotlin" -> "kt"
                            "java" -> "java"
                            "python" -> "py"
                            "javascript" -> "js"
                            "typescript" -> "ts"
                            "cpp", "c++" -> "cpp"
                            "c" -> "c"
                            "html" -> "html"
                            "css" -> "css"
                            "xml" -> "xml"
                            "json" -> "json"
                            "yaml", "yml" -> "yml"
                            "markdown", "md" -> "md"
                            "sql" -> "sql"
                            "sh", "bash" -> "sh"
                            "svg" -> "svg"
                            else -> "txt"
                        }
                        createDocumentLauncher.launch(
                            "code_${
                                Clock.System.now().toLocalDateTime(TimeZone.currentSystemDefault())
                            }.$extension"
                        )
                    }
                    .padding(4.dp)
                    .size(iconSize)
            )

            Icon(
                imageVector = Lucide.Copy,
                contentDescription = stringResource(id = R.string.code_block_copy),
                tint = iconTint,
                modifier = Modifier
                    .clip(RoundedCornerShape(4.dp))
                    .onClick {
                        scope.launch {
                            clipboardManager.setClipEntry(ClipEntry(ClipData.newPlainText("code", code)))
                        }
                    }
                    .padding(4.dp)
                    .size(iconSize)
            )

            if (completeCodeBlock && (language == "html" || language == "svg")) {
                Icon(
                    imageVector = Lucide.Eye,
                    contentDescription = stringResource(id = R.string.code_block_preview),
                    tint = iconTint,
                    modifier = Modifier
                        .clip(RoundedCornerShape(4.dp))
                        .onClick {
                            val content = if (language == "svg") {
                                """<!DOCTYPE html><html><body style="margin:0;display:flex;justify-content:center;align-items:center;min-height:100vh;">$code</body></html>"""
                            } else {
                                code
                            }
                            navController.navigate(Screen.WebView(content = content.base64Encode()))
                        }
                        .padding(4.dp)
                        .size(iconSize)
                )
            }
        }
    }
}

class HighlightCodeVisualTransformation(
    val language: String,
    val highlighter: Highlighter,
    val darkMode: Boolean
) : VisualTransformation {
    override fun filter(text: AnnotatedString): TransformedText {
        return TransformedText(
            text = text,
            offsetMapping = OffsetMapping.Identity
        )
    }

    companion object {
        @Composable
        fun regex() = HighlightCodeVisualTransformation(
            language = "regex",
            highlighter = LocalHighlighter.current,
            darkMode = LocalDarkMode.current,
        )
    }
}
