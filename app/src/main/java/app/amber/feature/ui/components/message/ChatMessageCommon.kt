package app.amber.feature.ui.components.message

import android.os.Trace
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.text.selection.DisableSelection
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ProvideTextStyle
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.onLongClick
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.withLink
import androidx.compose.ui.unit.dp
import androidx.compose.ui.util.fastForEachIndexed
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import app.amber.ai.ui.UIMessageAnnotation
import app.amber.ai.ui.UIMessagePart
import app.amber.agent.R
import app.amber.agent.BuildConfig
import app.amber.feature.ui.components.ui.Favicon
import app.amber.feature.ui.theme.extendColors
import app.amber.core.utils.openUrl
import app.amber.core.utils.urlDecode

@Composable
private fun TraceChatComposable(section: String, content: @Composable () -> Unit) {
    if (BuildConfig.DEBUG || BuildConfig.CHAT_PERF_TRACE) {
        Trace.beginSection(section)
    }
    content()
    if (BuildConfig.DEBUG || BuildConfig.CHAT_PERF_TRACE) {
        Trace.endSection()
    }
}

@Composable
internal fun MessageSelectionContainer(
    enabled: Boolean = true,
    content: @Composable () -> Unit,
) {
    TraceChatComposable("Amber MessagePartsBlock SelectionContainer") {
        if (enabled) {
            SelectionContainer(content = content)
        } else {
            // Assistant text opens the message menu; precise text selection is
            // available through that menu's Select and copy action.
            DisableSelection(content = content)
        }
    }
}

@Composable
internal fun Modifier.messageActionsOnLongPress(onLongPress: (() -> Unit)?): Modifier {
    if (onLongPress == null) return this
    val currentAction by rememberUpdatedState(onLongPress)
    val haptic = LocalHapticFeedback.current
    val label = stringResource(R.string.more_options)
    return this
        .semantics {
            onLongClick(label) {
                currentAction()
                true
            }
        }
        .pointerInput(Unit) {
            detectTapGestures(onLongPress = {
                haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                currentAction()
            })
        }
}

@Composable
internal fun rememberClickCitationHandler(parts: List<UIMessagePart>): (String) -> Unit {
    val context = LocalContext.current
    val partsState by rememberUpdatedState(parts)
    return remember {
        handler@{ citationId ->
            partsState.forEach { part ->
                if (part is UIMessagePart.Tool && part.toolName == "search_web" && part.isExecuted) {
                    val items =
                        runCatching { MessageRenderCache.toolOutputJson(part.output).jsonObject["items"]?.jsonArray }.getOrNull()
                            ?: return@forEach
                    items.forEach { item ->
                        val id = item.jsonObject["id"]?.jsonPrimitive?.content ?: return@forEach
                        val url = item.jsonObject["url"]?.jsonPrimitive?.content ?: return@forEach
                        if (citationId == id) {
                            context.openUrl(url)
                            return@handler
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun MessageAnnotations(
    annotations: List<UIMessageAnnotation>,
    loading: Boolean,
) {
    // GenerationInterrupted and LiveInterjection are non-citation markers — never
    // rendered in this citations block.
    val citationAnnotations = annotations
        .filterNot {
            it is UIMessageAnnotation.GenerationInterrupted ||
                it is UIMessageAnnotation.LiveInterjection ||
                it is UIMessageAnnotation.DialogueHostSource ||
                it is UIMessageAnnotation.VirtualScreenHandoff ||
                it is UIMessageAnnotation.VoiceDelegation ||
                it is UIMessageAnnotation.VoiceCallTranscript ||
                it is UIMessageAnnotation.VoiceCallSummary
        }
    val visibleAnnotations = if (LocalSearchSources.current?.isNotEmpty == true) {
        citationAnnotations.filterNot { it is UIMessageAnnotation.UrlCitation }
    } else {
        citationAnnotations
    }
    if (visibleAnnotations.isEmpty()) return

    val contentColor = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.65f)
    // 2026-05-14: dropped `animateContentSizeIf(loading)` here — see
    // animateContentSizeIf() note in this file. Citations grow during streaming
    // at the same 200ms flush cadence as the body text; nested spring animations
    // across MessageAnnotations + ChainOfThought + Surface + Markdown stacked
    // 4-5 deep and saturated the main thread. Layout still settles correctly
    // without the per-flush animation; final position is unchanged.
    Column {
        var expand by remember { mutableStateOf(false) }
        if (expand) {
            ProvideTextStyle(
                MaterialTheme.typography.labelMedium.copy(
                    color = MaterialTheme.extendColors.gray8.copy(alpha = 0.65f)
                )
            ) {
                Column(
                    modifier = Modifier
                        .drawWithContent {
                            drawContent()
                            drawRoundRect(
                                color = contentColor.copy(alpha = 0.2f),
                                size = Size(width = 10f, height = size.height),
                            )
                        }
                        .padding(start = 16.dp)
                        .padding(4.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    visibleAnnotations.fastForEachIndexed { index, annotation ->
                        when (annotation) {
                            is UIMessageAnnotation.UrlCitation -> {
                                Row(
                                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    Favicon(annotation.url, modifier = Modifier.size(20.dp))
                                    Text(
                                        text = buildAnnotatedString {
                                            append("${index + 1}. ")
                                            withLink(LinkAnnotation.Url(annotation.url)) {
                                                append(annotation.title.urlDecode())
                                            }
                                        }
                                    )
                                }
                            }

                            is UIMessageAnnotation.GenerationInterrupted -> Unit
                            is UIMessageAnnotation.LiveInterjection -> Unit
                            is UIMessageAnnotation.DialogueHostSource -> Unit
                            is UIMessageAnnotation.VirtualScreenHandoff -> Unit
                            is UIMessageAnnotation.VoiceDelegation -> Unit
                            is UIMessageAnnotation.VoiceCallTranscript -> Unit
                            is UIMessageAnnotation.VoiceCallSummary -> Unit
                        }
                    }
                }
            }
        }
        TextButton(
            onClick = {
                expand = !expand
            }
        ) {
            Text(stringResource(R.string.citations_count, visibleAnnotations.size))
        }
    }
}
