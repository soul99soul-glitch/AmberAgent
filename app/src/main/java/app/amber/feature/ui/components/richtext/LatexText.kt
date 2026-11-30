package app.amber.feature.ui.components.richtext

import android.graphics.Rect
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.size
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.TextUnit
import ru.noties.jlatexmath.JLatexMathDrawable
import java.util.LinkedHashMap

private const val LATEX_DRAWABLE_CACHE_MAX_ENTRIES = 128
private const val LATEX_BOUNDS_CACHE_MAX_ENTRIES = 256

internal data class LatexDrawableCacheKey(
    val normalizedLatex: String,
    val fontSizeBits: Int,
    val color: Int,
    val background: Int,
)

internal data class LatexBoundsCacheKey(
    val normalizedLatex: String,
    val fontSizeBits: Int,
)

/**
 * Shared bounded LRU cache for parsed [JLatexMathDrawable]s and their measured [Rect] bounds.
 * Eliminates building the same formula twice on the main thread (once during inline placeholder
 * sizing in [assumeLatexSize] and again during [LatexText] composition) as well as across
 * LazyColumn scroll recycling.
 */
internal object LatexRenderCache {
    private val lock = Any()
    private val drawables = object : LinkedHashMap<LatexDrawableCacheKey, JLatexMathDrawable>(
        LATEX_DRAWABLE_CACHE_MAX_ENTRIES,
        0.75f,
        true,
    ) {
        override fun removeEldestEntry(
            eldest: MutableMap.MutableEntry<LatexDrawableCacheKey, JLatexMathDrawable>,
        ): Boolean = size > LATEX_DRAWABLE_CACHE_MAX_ENTRIES
    }
    private val bounds = object : LinkedHashMap<LatexBoundsCacheKey, Rect>(
        LATEX_BOUNDS_CACHE_MAX_ENTRIES,
        0.75f,
        true,
    ) {
        override fun removeEldestEntry(
            eldest: MutableMap.MutableEntry<LatexBoundsCacheKey, Rect>,
        ): Boolean = size > LATEX_BOUNDS_CACHE_MAX_ENTRIES
    }

    fun getDrawable(key: LatexDrawableCacheKey): JLatexMathDrawable? = synchronized(lock) {
        drawables[key]
    }

    fun putDrawable(key: LatexDrawableCacheKey, drawable: JLatexMathDrawable) = synchronized(lock) {
        drawables[key] = drawable
        val rect = drawable.bounds
        bounds[LatexBoundsCacheKey(key.normalizedLatex, key.fontSizeBits)] = Rect(rect)
    }

    fun getBounds(key: LatexBoundsCacheKey): Rect? = synchronized(lock) {
        bounds[key]?.let(::Rect)
    }

    fun putBounds(key: LatexBoundsCacheKey, rect: Rect) = synchronized(lock) {
        bounds[key] = Rect(rect)
    }

    internal fun clear() = synchronized(lock) {
        drawables.clear()
        bounds.clear()
    }
}

fun assumeLatexSize(
    latex: String,
    fontSize: Float,
    color: Int? = null,
    background: Int? = null,
): Rect {
    val normalized = processLatex(latex)
    if (color != null && background != null) {
        val drawable = getLatexDrawable(
            latex = normalized,
            fontSize = fontSize,
            color = color,
            background = background,
        )
        if (drawable != null) {
            return Rect(drawable.bounds)
        }
    }
    val boundsKey = LatexBoundsCacheKey(normalized, fontSize.toBits())
    LatexRenderCache.getBounds(boundsKey)?.let { return it }
    return runCatching {
        val measured = JLatexMathDrawable.builder(normalized)
            .textSize(fontSize)
            .padding(0)
            .build()
            .bounds
        LatexRenderCache.putBounds(boundsKey, measured)
        Rect(measured)
    }.getOrElse { Rect(0, 0, 0, 0) }
}

@Composable
fun LatexText(
    latex: String,
    modifier: Modifier = Modifier,
    fontSize: TextUnit = TextUnit.Unspecified,
    color: Color = Color.Unspecified,
    style: TextStyle = LocalTextStyle.current
) {
    val mergedStyle = style.merge(
        fontSize = fontSize,
        color = color
    )
    val density = LocalDensity.current
    val resolvedFontSize = if (fontSize != TextUnit.Unspecified) fontSize else mergedStyle.fontSize
    val colorArgb = mergedStyle.color.toArgb()
    val backgroundArgb = mergedStyle.background.toArgb()

    val drawable = remember(latex, resolvedFontSize, colorArgb, backgroundArgb, density) {
        runCatching {
            with(density) {
                getLatexDrawable(
                    latex = latex,
                    fontSize = resolvedFontSize.toPx(),
                    color = colorArgb,
                    background = backgroundArgb,
                )
            }
        }.onFailure {
            it.printStackTrace()
        }.getOrNull()
    }

    if (drawable != null) {
        with(density) {
            Canvas(
                modifier = modifier
                    .size(
                        width = drawable.bounds.width().toDp(),
                        height = drawable.bounds.height().toDp()
                    )
            ) {
                drawable.draw(drawContext.canvas.nativeCanvas)
            }
        }
    } else {
        Text(
            text = latex,
            style = mergedStyle,
            modifier = modifier
        )
    }
}

fun getLatexDrawable(
    latex: String,
    fontSize: Float,
    color: Int,
    background: Int
): JLatexMathDrawable? {
    val normalized = processLatex(latex)
    val key = LatexDrawableCacheKey(
        normalizedLatex = normalized,
        fontSizeBits = fontSize.toBits(),
        color = color,
        background = background,
    )
    LatexRenderCache.getDrawable(key)?.let { return it }
    return runCatching {
        JLatexMathDrawable.builder(normalized)
            .textSize(fontSize)
            .color(color)
            .background(background)
            .padding(0)
            .align(JLatexMathDrawable.ALIGN_LEFT)
            .build()
    }.onSuccess { built ->
        LatexRenderCache.putDrawable(key, built)
    }.onFailure {
        it.printStackTrace()
    }.getOrNull()
}

private val inlineDollarRegex = Regex("""^\$(.*?)\$""", RegexOption.DOT_MATCHES_ALL)
private val displayDollarRegex = Regex("""^\$\$(.*?)\$\$""", RegexOption.DOT_MATCHES_ALL)
private val inlineParenRegex = Regex("""^\\\((.*?)\\\)""", RegexOption.DOT_MATCHES_ALL)
private val displayBracketRegex = Regex("""^\\\[(.*?)\\\]""", RegexOption.DOT_MATCHES_ALL)

/**
 * The settled math renderer and the streaming single-Text fallback must agree
 * on which delimiters are presentation syntax.  Keep the normalization in
 * this one place; the streaming path cannot embed [MathInline] in an
 * AnnotatedString, but it can still show the same formula body.
 */
internal fun processLatex(latex: String): String {
    val trimmed = latex.trim()
    return when {
        displayDollarRegex.matches(trimmed) ->
            displayDollarRegex.find(trimmed)?.groupValues?.get(1)?.trim() ?: trimmed

        inlineDollarRegex.matches(trimmed) ->
            inlineDollarRegex.find(trimmed)?.groupValues?.get(1)?.trim() ?: trimmed

        displayBracketRegex.matches(trimmed) ->
            displayBracketRegex.find(trimmed)?.groupValues?.get(1)?.trim() ?: trimmed

        inlineParenRegex.matches(trimmed) ->
            inlineParenRegex.find(trimmed)?.groupValues?.get(1)?.trim() ?: trimmed

        else -> trimmed
    }
}
