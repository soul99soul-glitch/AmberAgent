package app.amber.feature.ui.components.message

import android.app.Application
import android.webkit.WebView
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import app.amber.agent.R
import app.amber.core.ai.generative.GenerativeWidgetParser
import app.amber.core.ai.generative.GenerativeWidgetSegment
import app.amber.core.settings.GenerativeUiSetting
import app.amber.core.settings.Settings
import app.amber.feature.ui.context.LocalSettings
import app.amber.feature.ui.context.LocalToaster
import com.dokar.sonner.rememberToasterState
import java.util.IdentityHashMap
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.annotation.RealObject
import org.robolectric.shadows.ShadowWebView

/** Counts destruction on the production dialog/runtime, without replacing their factories. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, shadows = [WidgetDialogLifecycleTest.CountingWebView::class])
class WidgetDialogLifecycleTest {
    @get:Rule val compose = createComposeRule()

    @Before
    fun clearBefore() = CountingWebView.destroyCounts.clear()

    @After
    fun clearAfter() = CountingWebView.destroyCounts.clear()

    @Test
    fun `closing expanded widget destroys its actual webview exactly once`() {
        val visible = mutableStateOf(true)
        compose.setContent {
            CompositionLocalProvider(LocalToaster provides rememberToasterState()) {
                MaterialTheme {
                    if (visible.value) {
                        ExpandedGenerativeWidgetDialog(
                            widget = GenerativeWidgetSegment.Widget("Lifecycle", HTML, complete = true),
                            html = HTML,
                            setting = GenerativeUiSetting(),
                            onDismissRequest = { visible.value = false },
                        )
                    }
                }
            }
        }
        compose.runOnIdle { assertTrue(CountingWebView.destroyCounts.isEmpty()) }
        compose.runOnIdle { visible.value = false }
        compose.runOnIdle {
            assertEquals("The real dialog must have owned one WebView", 1, CountingWebView.destroyCounts.size)
            assertEquals("Only its concrete runtime may destroy the borrowed WebView", listOf(1), CountingWebView.destroyCounts.values.toList())
        }
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun coverlessReadablePageWrapsItsEntireTitleAndOpensFromChat() {
        val title = "从产品讨论群到季度发布计划：长标题也应该能在窄屏上完整阅读，尤其是在字号调大以后"
        val excerpt = "本周的讨论集中在换机理由和面向老用户的建议。"
        val reply = "```html-page\n<article><h1>$title</h1><p>$excerpt</p></article>\n```"
        val widget = GenerativeWidgetParser.parse(reply, streaming = false).single() as GenerativeWidgetSegment.Widget
        val context = RuntimeEnvironment.getApplication()
        compose.setContent {
            CompositionLocalProvider(
                LocalSettings provides Settings(),
                LocalToaster provides rememberToasterState(),
                LocalDensity provides Density(density = 1f, fontScale = 1.35f),
            ) {
                MaterialTheme {
                    GenerativeWidgetCard(widget, modifier = Modifier.width(220.dp))
                }
            }
        }
        val titleNode = compose.onNodeWithText(title, useUnmergedTree = true).fetchSemanticsNode()
        val layouts = mutableListOf<TextLayoutResult>()
        assertTrue(titleNode.config[SemanticsActions.GetTextLayoutResult].action?.invoke(layouts) == true)
        val layout = layouts.single()
        assertTrue(layout.lineCount > 1)
        assertTrue(!layout.hasVisualOverflow)
        compose.onNodeWithText(excerpt, useUnmergedTree = true).assertExists()
        compose.onNodeWithText(context.getString(R.string.generative_widget_html_page), useUnmergedTree = true).assertExists()

        compose.onNode(hasText(title) and hasClickAction()).performClick()
        compose.onNodeWithContentDescription(context.getString(R.string.generative_widget_save_jpg)).assertExists()
        compose.onNodeWithContentDescription(context.getString(R.string.generative_widget_close)).performClick()
        compose.runOnIdle {
            assertEquals("Opening the page from chat created a single full-screen WebView", listOf(1), CountingWebView.destroyCounts.values.toList())
        }
    }

    @Implements(WebView::class)
    class CountingWebView : ShadowWebView() {
        @RealObject lateinit var actualWebView: WebView

        @Implementation
        protected override fun destroy() {
            destroyCounts[actualWebView] = (destroyCounts[actualWebView] ?: 0) + 1
            super.destroy()
        }

        companion object {
            val destroyCounts = IdentityHashMap<WebView, Int>()
        }
    }

    private companion object {
        const val HTML = "<svg viewBox=\"0 0 100 100\"><rect width=\"100\" height=\"100\" fill=\"#123456\"/></svg>"
    }
}
