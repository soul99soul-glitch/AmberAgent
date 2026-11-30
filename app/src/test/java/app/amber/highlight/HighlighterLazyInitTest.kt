package app.amber.highlight

import android.app.Application
import org.junit.Assert.assertFalse
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class HighlighterLazyInitTest {

    @Test
    fun `constructing and destroying Highlighter does not eagerly initialize QuickJS`() {
        val highlighter = Highlighter(RuntimeEnvironment.getApplication())
        assertFalse(
            "Highlighter must not initialize QuickJS or spawn its executor during construction",
            highlighter.isJvmFallbackInitialized,
        )

        highlighter.destroy()
        assertFalse(
            "destroy() must stay a no-op when the QuickJS fallback was never used",
            highlighter.isJvmFallbackInitialized,
        )
    }
}
