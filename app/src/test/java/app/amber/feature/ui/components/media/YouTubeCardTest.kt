package app.amber.feature.ui.components.media

import android.app.Application
import android.net.Uri
import android.view.ViewGroup
import android.webkit.WebResourceRequest
import android.webkit.WebView
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalInspectionMode
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import androidx.core.view.descendants
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.compose.LocalLifecycleOwner
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w360dp-h720dp-mdpi")
class YouTubeCardTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private fun request(target: String, main: Boolean = true) = object : WebResourceRequest {
        override fun getUrl() = Uri.parse(target)
        override fun isForMainFrame() = main
        override fun isRedirect() = true
        override fun hasGesture() = false
        override fun getMethod() = "GET"
        override fun getRequestHeaders() = mutableMapOf<String, String>()
    }

    @Test fun fullPlayerKeepsControlsAndReleasesOnFailureLoginStopAndDisposal() {
        val video = checkNotNull(youtubeVideo("https://youtu.be/Test_123-45?t=9", "播放"))
        val mounted = mutableStateOf(true)
        val owner = object : LifecycleOwner {
            override val lifecycle = LifecycleRegistry(this)
        }
        compose.runOnIdle { owner.lifecycle.currentState = Lifecycle.State.RESUMED }
        compose.setContent {
            CompositionLocalProvider(LocalLifecycleOwner provides owner, LocalInspectionMode provides true) {
                if (mounted.value) YouTubeCard(video, Modifier.width(320.dp))
            }
        }
        fun current() = compose.runOnIdle {
            (compose.activity.window.decorView as ViewGroup).descendants.filterIsInstance<WebView>().single()
        }
        fun open(): WebView {
            compose.onNodeWithContentDescription("播放").performClick()
            return current()
        }
        val first = open()
        compose.runOnIdle {
            val holder = first.parent as ViewGroup
            // ShadowWebView only measures the view. Compose lays out its AndroidView holder.
            assertEquals(holder.width, first.measuredWidth)
            assertEquals(holder.height, first.measuredHeight)
            assertEquals(304, first.measuredWidth)
            assertEquals(200, first.measuredHeight)
            assertTrue(first.settings.domStorageEnabled)
            assertEquals(video.embed, shadowOf(first).lastLoadedUrl)
            assertEquals("https://" + first.context.packageName.lowercase(), shadowOf(first).lastAdditionalHttpHeaders["Referer"])
            val client = first.webViewClient
            assertFalse(client.shouldOverrideUrlLoading(first, request("HTTPS://WWW.YOUTUBE.COM/embed/Test_123-45/")))
            assertTrue(client.shouldOverrideUrlLoading(first, request("https://www.youtube.com.evil.example/embed/Test_123-45")))
            client.onReceivedError(first, request("https://example.org/img", false), null)
        }
        compose.onNodeWithText("加载失败，点按重试").assertDoesNotExist()
        compose.runOnIdle { first.webViewClient.onReceivedError(first, request(video.embed), null) }
        compose.onNodeWithText("加载失败，点按重试").performClick()
        val second = current()
        assertTrue(shadowOf(first).wasOnPauseCalled() && shadowOf(first).wasDestroyCalled())
        compose.runOnIdle {
            assertTrue(second.webViewClient.shouldOverrideUrlLoading(second,
                request("https://accounts.google.com/ServiceLogin?secret=x")))
            assertEquals(video.original, shadowOf(compose.activity).nextStartedActivity.dataString)
        }
        val third = open()
        compose.runOnIdle { owner.lifecycle.currentState = Lifecycle.State.CREATED }
        compose.waitForIdle()
        assertTrue(shadowOf(third).wasOnPauseCalled() && shadowOf(third).wasDestroyCalled())
        compose.runOnIdle { owner.lifecycle.currentState = Lifecycle.State.RESUMED }
        val last = open()
        compose.runOnIdle { mounted.value = false }
        compose.waitForIdle()
        assertTrue(shadowOf(last).wasOnPauseCalled() && shadowOf(last).wasDestroyCalled())
    }
}
