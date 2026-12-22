package app.amber.feature.voice

import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.animateScrollBy
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.interaction.collectIsDraggedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.amber.ai.core.MessageRole
import app.amber.feature.ui.components.ds.amberGlass
import app.amber.feature.ui.theme.LocalAmberTokens
import com.composables.icons.lucide.ArrowDown
import com.composables.icons.lucide.ArrowUp
import com.composables.icons.lucide.Lucide
import java.text.BreakIterator

internal fun voiceSentences(text: String): List<String> = buildList {
    val iterator = BreakIterator.getSentenceInstance()
    iterator.setText(text)
    var start = iterator.first()
    var end = iterator.next()
    while (end != BreakIterator.DONE) {
        text.substring(start, end).trim().takeIf(String::isNotEmpty)?.let(::add)
        start = end
        end = iterator.next()
    }
}

internal fun voiceSentences(captions: List<VoiceCaption>): List<String> =
    captions.flatMap { voiceSentences(it.text) }

internal data class VoiceLyricLines(val lines: List<String>, val focus: Int)

internal fun VoiceCallUiState.lyricLines(): VoiceLyricLines {
    if (readingChunks.isNotEmpty()) return VoiceLyricLines(readingChunks, readingIndex)
    val entries = captions
    val active = entries.indexOfLast { it.role == MessageRole.ASSISTANT }
    var focus: Int? = null
    val lines = buildList {
        entries.forEachIndexed { i, entry ->
            val isSpeaking = i == active && phase == VoiceCallPhase.SPEAKING
            val text = if (isSpeaking && !isRealtimeFullDuplex && entry.live) {
                SpeechTextNormalizer.normalizeForSpeech(entry.text)
            } else entry.text
            val sentences = voiceSentences(text)
            if (isSpeaking && sentences.isNotEmpty()) {
                val sentence = playingSentence
                if (sentence != null && sentences.getOrNull(sentence.index) == sentence.text) {
                    focus = size + sentence.index
                } else if (entry.live && !isRealtimeFullDuplex) {
                    focus = size // Waiting for the first playback callback.
                }
            }
            addAll(sentences)
        }
    }
    return VoiceLyricLines(lines, focus ?: lines.lastIndex)
}

internal enum class LyricsFocus { ABOVE, CENTER, BELOW }

internal fun lyricsFocus(top: Int, bottom: Int, height: Int): LyricsFocus = when {
    bottom < height * 0.4f -> LyricsFocus.ABOVE
    top > height * 0.6f -> LyricsFocus.BELOW
    else -> LyricsFocus.CENTER
}

@Composable
internal fun ColumnScope.VoiceLyrics(
    lines: List<String>,
    focus: Int,
    onJump: ((Int) -> Unit)?,
    status: (@Composable () -> Unit)?,
) {
    val tokens = LocalAmberTokens.current
    val list = rememberLazyListState()
    val dragging by list.interactionSource.collectIsDraggedAsState()
    var browsing by remember { mutableStateOf(false) }
    val reduceMotion = reduceVoiceMotion()
    val position by remember(focus) {
        derivedStateOf {
            val info = list.layoutInfo
            val rows = info.visibleItemsInfo
            val height = info.viewportSize.height
            val active = rows.firstOrNull { it.index == focus }
            when {
                rows.isEmpty() || height <= 0 -> LyricsFocus.CENTER
                rows.size == info.totalItemsCount && rows.last().offset + rows.last().size - rows.first().offset <= height ->
                    LyricsFocus.CENTER
                active == null -> if (focus < rows.first().index) LyricsFocus.ABOVE else LyricsFocus.BELOW
                else -> {
                    val top = active.offset - info.viewportStartOffset
                    lyricsFocus(top, top + active.size, height)
                }
            }
        }
    }
    // Only a drag can detach the lyrics. Continue tracking the subsequent fling until it settles.
    LaunchedEffect(dragging, list.isScrollInProgress, position) {
        if (dragging) browsing = true
        else if (!list.isScrollInProgress && position == LyricsFocus.CENTER) browsing = false
    }
    val showArrow = browsing && position != LyricsFocus.CENTER
    BoxWithConstraints(Modifier.weight(1f).fillMaxWidth()) {
        val height = constraints.maxHeight
        LaunchedEffect(focus, lines[focus], height, browsing) {
            if (browsing || height <= 0) return@LaunchedEffect
            if (list.layoutInfo.visibleItemsInfo.none { it.index == focus }) {
                if (reduceMotion || list.layoutInfo.visibleItemsInfo.isEmpty()) list.scrollToItem(focus)
                else list.animateScrollToItem(focus)
            }
            val info = list.layoutInfo
            val row = info.visibleItemsInfo.firstOrNull { it.index == focus } ?: return@LaunchedEffect
            val delta = row.offset - info.viewportStartOffset + (row.size.coerceAtMost(height) - height) / 2f
            if (reduceMotion) list.scrollBy(delta) else list.animateScrollBy(delta)
        }
        LazyColumn(
            state = list,
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(horizontal = 8.dp, vertical = maxHeight / 2),
            verticalArrangement = Arrangement.spacedBy(24.dp),
        ) {
            items(lines.size) { index ->
                val current = index == focus
                Text(
                    lines[index],
                    modifier = Modifier.fillMaxWidth().then(
                        if (onJump == null) Modifier else Modifier.clickable(onClickLabel = "从这一段朗读") {
                            browsing = false
                            onJump(index)
                        }
                    ),
                    fontSize = if (current) 26.sp else 21.sp,
                    lineHeight = if (current) 36.sp else 31.sp,
                    fontWeight = if (current) FontWeight.Bold else FontWeight.SemiBold,
                    color = tokens.ink.copy(alpha = if (current) 1f else 0.36f),
                )
            }
        }
        if (showArrow && status == null) {
            ReturnToLyric(position, Modifier.align(Alignment.BottomEnd).padding(14.dp)) { browsing = false }
        }
    }
    if (status != null) {
        Box(
            Modifier.padding(bottom = 12.dp).widthIn(max = 492.dp).fillMaxWidth().heightIn(min = 36.dp),
            contentAlignment = Alignment.Center,
        ) {
            Box(Modifier.padding(horizontal = 60.dp)) { status() }
            if (showArrow) {
                ReturnToLyric(position, Modifier.align(Alignment.CenterEnd).padding(end = 14.dp)) { browsing = false }
            }
        }
    }
}

@Composable
private fun ReturnToLyric(position: LyricsFocus, modifier: Modifier, onClick: () -> Unit) {
    val tokens = LocalAmberTokens.current
    Box(
        modifier.size(36.dp).amberGlass(CircleShape, fill = tokens.raised).clip(CircleShape)
            .clickable(role = Role.Button, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            if (position == LyricsFocus.ABOVE) Lucide.ArrowUp else Lucide.ArrowDown,
            "回到当前", Modifier.size(18.dp), tokens.ink,
        )
    }
}
