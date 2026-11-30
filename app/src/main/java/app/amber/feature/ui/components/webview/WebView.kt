package app.amber.feature.ui.components.webview

import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.util.Log
import android.view.ViewGroup.LayoutParams
import android.webkit.ConsoleMessage
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.viewinterop.AndroidView

private const val TAG = "WebView"

internal class MyWebChromeClient(
    private val state: WebViewState,
    private val onProgressChangedCallback: (WebView?, Int) -> Unit,
) : WebChromeClient() {
    override fun onProgressChanged(view: WebView?, newProgress: Int) {
        super.onProgressChanged(view, newProgress)
        state.loadingProgress = newProgress / 100f
        onProgressChangedCallback(view, newProgress)
    }

    override fun onReceivedTitle(view: WebView?, title: String?) {
        super.onReceivedTitle(view, title)
        state.pageTitle = title
    }

    override fun onConsoleMessage(consoleMessage: ConsoleMessage): Boolean {
        state.pushConsoleMessage(consoleMessage)
        if (consoleMessage.messageLevel() == ConsoleMessage.MessageLevel.ERROR || consoleMessage.messageLevel() == ConsoleMessage.MessageLevel.WARNING) {
            Log.e(
                TAG,
                "onConsoleMessage:  ${consoleMessage.message()}  ${consoleMessage.lineNumber()}  ${consoleMessage.sourceId()}"
            )
        }
        return super.onConsoleMessage(consoleMessage);
    }
}

internal class MyWebViewClient(
    private val state: WebViewState,
    private val onPageStartedCallback: (WebView?, String?) -> Unit,
    private val onPageFinishedCallback: (WebView?, String?) -> Unit,
    private val onReceivedErrorCallback: (WebView?, String?, String?) -> Unit,
) : WebViewClient() {
    override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
        super.onPageStarted(view, url, favicon)
        state.isLoading = true
        state.currentUrl = url // Update current URL
        onPageStartedCallback(view, url)
    }

    override fun onPageFinished(view: WebView?, url: String?) {
        super.onPageFinished(view, url)
        state.isLoading = false
        state.loadingProgress = 0f // Reset progress when finished
        state.pageTitle = view?.title // Update title
        state.canGoBack = view?.canGoBack() == true
        state.canGoForward = view?.canGoForward() == true
        onPageFinishedCallback(view, url)
    }

    override fun onReceivedError(
        view: WebView?,
        request: WebResourceRequest?,
        error: WebResourceError?,
    ) {
        super.onReceivedError(view, request, error)
        if (request?.isForMainFrame == true) {
            state.isLoading = false
            onReceivedErrorCallback(
                view,
                request.url?.toString(),
                error?.description?.toString(),
            )
        }
    }
}

@SuppressLint("SetJavaScriptEnabled", "JavascriptInterface")
@Composable
fun WebView(
    state: WebViewState,
    modifier: Modifier = Modifier,
    onCreated: (WebView) -> Unit = {},
    onUpdated: (WebView) -> Unit = {},
    onProgressChanged: (WebView?, Int) -> Unit = { _, _ -> },
    onPageStarted: (WebView?, String?) -> Unit = { _, _ -> },
    onPageFinished: (WebView?, String?) -> Unit = { _, _ -> },
    onReceivedError: (WebView?, String?, String?) -> Unit = { _, _, _ -> },
) {
    val context = LocalContext.current
    LaunchedEffect(Unit) {
        WebViewWarmUp.request(context)
    }
    // Remember the clients based on the state
    val currentOnProgressChanged = rememberUpdatedState(onProgressChanged)
    val currentOnPageStarted = rememberUpdatedState(onPageStarted)
    val currentOnPageFinished = rememberUpdatedState(onPageFinished)
    val currentOnReceivedError = rememberUpdatedState(onReceivedError)
    val updateTracker = remember(state) { WebViewUpdateTracker() }
    val webChromeClient = remember(state) {
        MyWebChromeClient(state) { view, progress ->
            currentOnProgressChanged.value(view, progress)
        }
    }
    val webViewClient = remember(state) {
        MyWebViewClient(
            state = state,
            onPageStartedCallback = { view, url -> currentOnPageStarted.value(view, url) },
            onPageFinishedCallback = { view, url -> currentOnPageFinished.value(view, url) },
            onReceivedErrorCallback = { view, url, error -> currentOnReceivedError.value(view, url, error) },
        )
    }

    Box(
        modifier = modifier
    ) {
        AndroidView(
            factory = { ctx ->
                WebView(ctx).apply {
                    layoutParams = LayoutParams(
                        LayoutParams.MATCH_PARENT,
                        LayoutParams.MATCH_PARENT
                    )

                    state.webView = this // Assign the WebView instance to the state

                    onCreated(this)

                    settings.javaScriptEnabled = state.javaScriptEnabled
                    settings.domStorageEnabled = true
                    settings.allowContentAccess = true
                    settings.apply(state.settings)

                    // Use the created clients
                    this.webChromeClient = webChromeClient
                    this.webViewClient = webViewClient

                    state.interfaces.forEach { (name, obj) ->
                        addJavascriptInterface(obj, name)
                    }
                    updateTracker.boundWebView = this
                    updateTracker.interfacesBound = true
                    updateTracker.appliedJsEnabled = state.javaScriptEnabled
                    updateTracker.appliedUrlContent = null
                }
            },
            modifier = Modifier.fillMaxSize(),
            onReset = {
                state.interfaces.forEach { (name, _) ->
                    it.removeJavascriptInterface(name)
                }
                updateTracker.reset()
                state.lastLoadedDataKey = null
            },
            onRelease = { releasedWebView ->
                state.interfaces.keys.forEach(releasedWebView::removeJavascriptInterface)
                releasedWebView.stopLoading()
                releasedWebView.removeAllViews()
                releasedWebView.destroy()
                updateTracker.reset()
                updateTracker.boundWebView = null
                if (state.webView === releasedWebView) {
                    state.webView = null
                }
            },
            update = { webView ->
                if (updateTracker.boundWebView !== webView) {
                    updateTracker.boundWebView = webView
                    updateTracker.reset()
                }
                state.webView = webView
                if (!updateTracker.interfacesBound) {
                    state.interfaces.forEach { (name, obj) ->
                        webView.addJavascriptInterface(obj, name)
                    }
                    updateTracker.interfacesBound = true
                }
                if (updateTracker.appliedJsEnabled != state.javaScriptEnabled) {
                    webView.settings.javaScriptEnabled = state.javaScriptEnabled
                    updateTracker.appliedJsEnabled = state.javaScriptEnabled
                }

                when (val content = state.content) {
                    is WebContent.Url -> {
                        val url = content.url
                        if (url.isNotEmpty() && (updateTracker.appliedUrlContent != content || state.forceReload)) {
                            val currentWebViewUrl = webView.url
                            if (currentWebViewUrl.isNullOrBlank() || url != currentWebViewUrl || state.forceReload) {
                                state.lastLoadedDataKey = null
                                webView.loadUrl(content.url, content.additionalHttpHeaders)
                                state.forceReload = false // Reset force reload flag
                            }
                            updateTracker.appliedUrlContent = content
                        }
                    }

                    is WebContent.Data -> {
                        updateTracker.appliedUrlContent = null
                        val dataKey = content.stableLoadKey()
                        if (dataKey != state.lastLoadedDataKey || state.forceReload) {
                            webView.loadDataWithBaseURL(
                                content.baseUrl,
                                content.data,
                                content.mimeType,
                                content.encoding,
                                content.historyUrl
                            )
                            state.lastLoadedDataKey = dataKey
                            state.forceReload = false
                        }
                    }

                    WebContent.NavigatorOnly -> {
                        updateTracker.appliedUrlContent = null
                        // NO-OP: State changes related to navigation are handled by the methods in WebViewState
                    }
                }
                onUpdated(webView)
            }
        )

        // Loading Progress Indicator
        if (state.isLoading) {
            LinearProgressIndicator(
                progress = { state.loadingProgress },
                modifier = Modifier.fillMaxWidth()
            )
        }
    }
}

private class WebViewUpdateTracker {
    var boundWebView: WebView? = null
    var interfacesBound: Boolean = false
    var appliedJsEnabled: Boolean? = null
    var appliedUrlContent: WebContent.Url? = null

    fun reset() {
        interfacesBound = false
        appliedJsEnabled = null
        appliedUrlContent = null
    }
}

// --- State and Content Definition ---
sealed class WebContent {
    data class Url(
        val url: String,
        val additionalHttpHeaders: Map<String, String> = emptyMap(),
        val clearHistory: Boolean = false
    ) : WebContent()

    data class Data(
        val data: String,
        val baseUrl: String? = null,
        val encoding: String = "utf-8",
        val mimeType: String? = null,
        val historyUrl: String? = null
    ) : WebContent()

    data object NavigatorOnly : WebContent()
}

@Stable // Mark as Stable for better Compose performance
class WebViewState(
    initialContent: WebContent = WebContent.NavigatorOnly,
    val interfaces: Map<String, Any> = emptyMap(),
    val settings: WebSettings.() -> Unit = {}
) {
    // --- Content State ---
    var content: WebContent by mutableStateOf(initialContent)
    internal var forceReload: Boolean by mutableStateOf(false) // Internal state to force URL reload if needed
    internal var lastLoadedDataKey: String? = null

    // --- Loading State ---
    var isLoading: Boolean by mutableStateOf(false)
        internal set // Only WebViewClients should modify this
    var loadingProgress: Float by mutableFloatStateOf(0f)
        internal set

    // --- Page Information ---
    var pageTitle: String? by mutableStateOf(null)
        internal set
    var currentUrl: String? by mutableStateOf(null)
        internal set

    // --- Navigation State ---
    var canGoBack: Boolean by mutableStateOf(false)
        internal set
    var canGoForward: Boolean by mutableStateOf(false)
        internal set

    // --- Console Message ---
    var consoleMessages: List<ConsoleMessage> by mutableStateOf(emptyList())
        internal set

    // --- Settings ---
    var javaScriptEnabled: Boolean by mutableStateOf(true) // Example setting

    // --- WebView Instance ---
    // Hold the WebView instance internally to perform actions.
    // Be cautious with this reference, ensure it doesn't leak context.
    internal var webView: WebView? by mutableStateOf(null)

    // --- Public Actions ---

    fun loadUrl(
        url: String,
        additionalHttpHeaders: Map<String, String> = emptyMap()
    ) {
        // Determine if reload is needed: same URL or explicit force flag set elsewhere
        forceReload =
            (content is WebContent.Url && (content as WebContent.Url).url == url) || forceReload
        content = WebContent.Url(url, additionalHttpHeaders)
    }

    fun loadData(
        data: String,
        baseUrl: String? = null,
        encoding: String = "utf-8",
        mimeType: String? = null,
        historyUrl: String? = null
    ) {
        content = WebContent.Data(data, baseUrl, encoding, mimeType, historyUrl)
    }

    // --- Navigation Methods ---
    fun goBack() {
        webView?.goBack()
    }

    fun goForward() {
        webView?.goForward()
    }

    fun reload() {
        // Set forceReload flag for URL content type to ensure `update` block reloads
        forceReload = true
        // Trigger recomposition/update by changing the content reference slightly,
        // even if the URL is the same. Assigning the same Url object might not trigger update.
        // Or simply call webView?.reload() directly.
        webView?.reload()
        // If content is Data, reloading might mean re-setting the data.
        if (content is WebContent.Data) {
            // Re-assign to trigger update block if necessary
            content = (content as WebContent.Data).copy()
        }
    }

    fun stopLoading() {
        webView?.stopLoading()
    }

    fun clearHistory() {
        webView?.clearHistory()
    }

    fun pushConsoleMessage(message: ConsoleMessage) {
        consoleMessages = consoleMessages + message
        if (consoleMessages.size > 64) { // Limit to 64 messages
            consoleMessages = consoleMessages.takeLast(64)
        }
    }
}

private fun WebContent.Data.stableLoadKey(): String =
    buildString {
        append(baseUrl.orEmpty())
        append('\u0000')
        append(encoding)
        append('\u0000')
        append(mimeType.orEmpty())
        append('\u0000')
        append(historyUrl.orEmpty())
        append('\u0000')
        append(data.length)
        append(':')
        append(data.hashCode())
    }

@Composable
fun rememberWebViewState(
    url: String = "about:blank",
    additionalHttpHeaders: Map<String, String> = emptyMap(),
    interfaces: Map<String, Any> = emptyMap(),
    settings: WebSettings.() -> Unit = {},
) = remember(url, additionalHttpHeaders) { // Use keys for better recomposition control
    WebViewState(
        initialContent = WebContent.Url(url, additionalHttpHeaders),
        interfaces = interfaces,
        settings = settings
    )
}

@Composable
fun rememberWebViewState(
    data: String,
    baseUrl: String? = null,
    encoding: String = "utf-8",
    mimeType: String? = null,
    historyUrl: String? = null,
    interfaces: Map<String, Any> = emptyMap(),
    settings: WebSettings.() -> Unit = {},
) = remember(data, baseUrl, encoding, mimeType, historyUrl) { // Use keys
    WebViewState(
        initialContent = WebContent.Data(data, baseUrl, encoding, mimeType, historyUrl),
        interfaces = interfaces,
        settings = settings
    )
}
