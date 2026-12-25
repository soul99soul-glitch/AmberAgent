package app.amber.feature.ui.components.media

import android.annotation.SuppressLint
import android.content.Intent
import android.net.Uri
import android.os.Message
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceResponse
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import app.amber.feature.voice.VoiceCallRuntimeRegistry
import coil3.compose.AsyncImage
import com.composables.icons.lucide.ExternalLink
import com.composables.icons.lucide.Lucide
import com.composables.icons.lucide.Play
import kotlinx.coroutines.delay

@Composable
internal fun LinkedMediaCards(display: AssistantMediaDisplay) {
    display.cards.forEach { item ->
        when (item) {
            is LinkedChatMedia.YouTube -> YouTubeCard(item)
            is LinkedChatMedia.Audio -> ChatAudioCard(item.part)
        }
    }
}

@SuppressLint("SetJavaScriptEnabled")
@Composable
internal fun YouTubeCard(video: LinkedChatMedia.YouTube, modifier: Modifier = Modifier) = key(video.original) {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var active by remember { mutableStateOf(false) }
    var web by remember { mutableStateOf<WebView?>(null) }
    var failed by remember { mutableStateOf(false) }
    val stop = remember {
        object : () -> Unit {
            override fun invoke() {
                ChatMediaPlayback.release(this)
                web?.onPause()
                active = false
            }
        }
    }
    fun openOriginal() {
        stop()
        runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(video.original))) }
    }
    DisposableEffect(lifecycle) {
        val observer = LifecycleEventObserver { _, event -> if (event == Lifecycle.Event.ON_STOP) stop() }
        lifecycle.addObserver(observer)
        onDispose {
            lifecycle.removeObserver(observer)
            stop()
        }
    }
    LaunchedEffect(active) {
        while (active) {
            if (VoiceCallRuntimeRegistry.hasActiveCall) { stop(); break }
            delay(150)
        }
    }
    Column(modifier.widthIn(max = 360.dp).fillMaxWidth()) {
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            // The rounded surround lives outside the entire 200 x 200 minimum player viewport.
            if (maxWidth >= 216.dp) {
                Box(Modifier.fillMaxWidth().background(Color.Black, RoundedCornerShape(16.dp)).padding(8.dp)) {
                    val frame = Modifier.fillMaxWidth().height(((this@BoxWithConstraints.maxWidth - 16.dp) * 9f / 16f).coerceAtLeast(200.dp))
                    if (!active) {
                        Box(frame.clickable {
                            if (ChatMediaPlayback.claim(stop)) {
                                failed = false
                                active = true
                            }
                        }, contentAlignment = Alignment.Center) {
                            if (failed) {
                                Text("加载失败，点按重试", color = Color.White, style = MaterialTheme.typography.bodyMedium)
                            } else {
                                AsyncImage("https://i.ytimg.com/vi/${video.id}/hqdefault.jpg", null,
                                    Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
                                Icon(Lucide.Play, video.title ?: "播放 YouTube 视频", tint = Color.White,
                                    modifier = Modifier.size(50.dp).background(Color.Black.copy(alpha = .6f), CircleShape).padding(12.dp))
                            }
                        }
                    } else {
                        AndroidView(modifier = frame, factory = { host ->
                            WebView(host).apply {
                                web = this
                                settings.javaScriptEnabled = true
                                settings.domStorageEnabled = true
                                settings.allowFileAccess = false
                                settings.allowContentAccess = false
                                settings.mediaPlaybackRequiresUserGesture = true
                                settings.setSupportMultipleWindows(true)
                                webChromeClient = object : WebChromeClient() {
                                    override fun onCreateWindow(view: WebView, dialog: Boolean, gesture: Boolean, result: Message): Boolean {
                                        if (gesture && view === web) openOriginal()
                                        return false
                                    }
                                }
                                webViewClient = object : WebViewClient() {
                                    override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                                        if (!request.isForMainFrame) return false
                                        val url = request.url
                                        val https = url.scheme.equals("https", ignoreCase = true)
                                        val hostName = url.encodedAuthority?.lowercase()
                                        if (https && hostName == "www.youtube.com" &&
                                            url.encodedPath?.startsWith("/embed/") == true) return false
                                        if (view === web && active && (request.hasGesture() ||
                                                https && hostName == "accounts.google.com" &&
                                                url.path == "/ServiceLogin")) openOriginal()
                                        return true
                                    }

                                    private fun loadFailed(view: WebView, request: WebResourceRequest) {
                                        if (active && view === web && request.isForMainFrame) {
                                            failed = true
                                            stop()
                                        }
                                    }

                                    override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError?) =
                                        loadFailed(view, request)

                                    override fun onReceivedHttpError(view: WebView, request: WebResourceRequest, error: WebResourceResponse) =
                                        loadFailed(view, request)
                                }
                                loadUrl(video.embed, mapOf("Referer" to "https://${host.packageName.lowercase()}"))
                            }
                        }, onRelease = {
                            if (web === it) {
                                web = null
                                stop()
                            }
                            it.onPause()
                            it.stopLoading()
                            it.destroy()
                        })
                    }
                }
            }
        }
        TextButton(onClick = ::openOriginal) {
            Text("在 YouTube 打开")
            Spacer(Modifier.width(6.dp))
            Icon(Lucide.ExternalLink, null, Modifier.size(15.dp))
        }
    }
}
