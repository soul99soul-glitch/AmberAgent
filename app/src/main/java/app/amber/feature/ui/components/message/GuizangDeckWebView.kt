package app.amber.feature.ui.components.message

import android.annotation.SuppressLint
import android.os.Handler
import android.os.Looper
import android.os.Message
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.composables.icons.lucide.Lucide
import com.composables.icons.lucide.ArrowLeft
import com.composables.icons.lucide.ArrowRight
import com.composables.icons.lucide.Pause
import com.composables.icons.lucide.Play
import app.amber.agent.R
import app.amber.core.ai.generative.GuizangHtmlDeckValidator
import app.amber.feature.ui.components.webview.WebViewWarmUp

@SuppressLint("SetJavaScriptEnabled")
@Composable
internal fun GuizangHtmlDeckWebView(
    specJson: String,
    modifier: Modifier = Modifier,
    generationRevealRequested: Boolean = false,
    onGenerationRevealConsumed: () -> Unit = {},
    onWebViewReady: (WebView?) -> Unit = {},
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val deck = remember(specJson) { GuizangHtmlDeckValidator.normalizeSpecJson(specJson) }
    val validated = remember(deck) {
        deck?.let { GuizangHtmlDeckValidator.validateDeck(it) }
            ?: GuizangHtmlDeckValidator.ValidationResult(false, "expected spec.html")
    }
    val isSlideDeck = validated.kind == GuizangHtmlDeckValidator.DocumentKind.SLIDES
    var activeWebView by remember { mutableStateOf<WebView?>(null) }
    var pageReady by remember(specJson) { mutableStateOf(false) }
    var currentSlide by remember { mutableStateOf(0) }
    var slideCount by remember { mutableStateOf(0) }
    var lowPower by remember { mutableStateOf(false) }
    val lowPowerState by rememberUpdatedState(lowPower)

    LaunchedEffect(Unit) {
        WebViewWarmUp.request(context)
    }

    LaunchedEffect(activeWebView, pageReady, generationRevealRequested) {
        val target = activeWebView ?: return@LaunchedEffect
        if (pageReady && generationRevealRequested) {
            onGenerationRevealConsumed()
            UIGenerationMotion.play(
                context = context,
                webView = target,
                selector = UIGenerationMotion.DEFAULT_FULL_HTML_SELECTOR,
            )
        }
    }

    if (!validated.valid || deck == null) {
        Text(
            text = stringResource(
                R.string.generative_widget_full_html_validation_failed,
                validated.reason.orEmpty(),
            ),
            modifier = modifier.padding(16.dp),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.error,
        )
        return
    }

    fun setLowPowerMode(on: Boolean) {
        lowPower = on
        activeWebView?.evaluateJavascript(
            guizangSetLowPowerModeJs(on),
            null,
        )
    }

    fun runDeckAction(js: String) {
        activeWebView?.evaluateJavascript(js, null)
    }

    DisposableEffect(lifecycleOwner, activeWebView) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_PAUSE, Lifecycle.Event.ON_STOP -> {
                    UIGenerationMotion.cancel(activeWebView)
                    activeWebView?.evaluateJavascript(
                        guizangSetLowPowerModeJs(true),
                        null,
                    )
                    activeWebView?.onPause()
                }

                Lifecycle.Event.ON_RESUME -> {
                    activeWebView?.onResume()
                    activeWebView?.evaluateJavascript(
                        guizangSetLowPowerModeJs(lowPowerState),
                        null,
                    )
                }

                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    Box(modifier = modifier.fillMaxSize()) {
        AndroidView(
            modifier = Modifier.fillMaxSize(),
            factory = { ctx ->
                WebView(ctx).apply {
                    overScrollMode = android.view.View.OVER_SCROLL_NEVER
                    isHorizontalScrollBarEnabled = false
                    isVerticalScrollBarEnabled = !isSlideDeck
                    setLayerType(android.view.View.LAYER_TYPE_HARDWARE, null)
                    setBackgroundColor(android.graphics.Color.TRANSPARENT)
                    settings.javaScriptEnabled = true
                    settings.domStorageEnabled = false
                    settings.databaseEnabled = false
                    settings.allowFileAccess = false
                    settings.allowContentAccess = false
                    settings.allowFileAccessFromFileURLs = false
                    settings.allowUniversalAccessFromFileURLs = false
                    settings.setSupportZoom(!isSlideDeck)
                    settings.builtInZoomControls = !isSlideDeck
                    settings.displayZoomControls = false
                    settings.useWideViewPort = true
                    settings.loadWithOverviewMode = false
                    settings.javaScriptCanOpenWindowsAutomatically = false
                    settings.mediaPlaybackRequiresUserGesture = true
                    settings.cacheMode = WebSettings.LOAD_NO_CACHE
                    settings.blockNetworkLoads = false
                    settings.mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
                    settings.setSupportMultipleWindows(false)
                    if (isSlideDeck) {
                        addJavascriptInterface(
                            GuizangDeckSlideBridge { nextCurrent, nextCount ->
                                val clampedCount = nextCount.coerceAtLeast(0)
                                slideCount = clampedCount
                                currentSlide = nextCurrent.coerceIn(0, (clampedCount - 1).coerceAtLeast(0))
                            },
                            GUIZANG_DECK_BRIDGE_NAME,
                        )
                    }
                    webChromeClient = object : WebChromeClient() {
                        override fun onCreateWindow(
                            view: WebView?,
                            isDialog: Boolean,
                            isUserGesture: Boolean,
                            resultMsg: Message?,
                        ): Boolean = false
                    }
                    webViewClient = object : WebViewClient() {
                        override fun shouldOverrideUrlLoading(
                            view: WebView?,
                            request: WebResourceRequest?,
                        ): Boolean {
                            val target = request?.url ?: return true
                            // An article's table of contents may link to headings within this document.
                            return target.fragment == null || target.toString().substringBefore('#') != view?.url?.substringBefore('#')
                        }

                        override fun shouldInterceptRequest(
                            view: WebView?,
                            request: WebResourceRequest?,
                        ): WebResourceResponse? {
                            val url = request?.url?.toString() ?: return blockedGuizangResponse()
                            if (request.url.scheme == "data") return null
                            GuizangHtmlDeckValidator.runtimeAssetForUrl(url)?.let { asset ->
                                return guizangAssetResponse(asset) ?: blockedGuizangResponse()
                            }
                            return interceptBuiltinFontRequest(request) ?: blockedGuizangResponse()
                        }

                        override fun onPageFinished(view: WebView?, url: String?) {
                            if (!isSlideDeck) {
                                view?.evaluateJavascript("window.lucide && window.lucide.createIcons()", null)
                                if (view === activeWebView) pageReady = true
                                return
                            }
                            view?.evaluateJavascript(buildGuizangDeckBootstrapJs()) {
                                view.evaluateJavascript(guizangSetLowPowerModeJs(lowPowerState), null)
                                if (view === activeWebView) pageReady = true
                            }
                        }
                    }
                    val runtimeHtml = GuizangHtmlDeckValidator.prepareRuntimeHtml(deck.html)
                    post {
                        loadDataWithBaseURL(
                            "https://amberagent.local/full-html-deck/",
                            runtimeHtml,
                            "text/html",
                            "utf-8",
                            null,
                        )
                    }
                    activeWebView = this
                    onWebViewReady(this)
                }
            },
            update = { webView ->
                activeWebView = webView
                onWebViewReady(webView)
            },
        )

        if (isSlideDeck && slideCount > 0) Surface(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .padding(14.dp),
            shape = RoundedCornerShape(999.dp),
            color = MaterialTheme.colorScheme.surface.copy(alpha = 0.88f),
            tonalElevation = 2.dp,
            shadowElevation = 4.dp,
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                IconButton(
                    onClick = {
                        runDeckAction("window.__amberDeckPrev && window.__amberDeckPrev();")
                    },
                ) {
                    Icon(
                        Lucide.ArrowLeft,
                        contentDescription = stringResource(R.string.generative_widget_previous_slide),
                    )
                }
                Text(
                    text = "${currentSlide + 1}/$slideCount",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                IconButton(onClick = { setLowPowerMode(!lowPower) }) {
                    Icon(
                        if (lowPower) Lucide.Play else Lucide.Pause,
                        contentDescription = if (lowPower) {
                            stringResource(R.string.generative_widget_resume_animation)
                        } else {
                            stringResource(R.string.generative_widget_low_power)
                        },
                    )
                }
                IconButton(
                    onClick = {
                        runDeckAction("window.__amberDeckNext && window.__amberDeckNext();")
                    },
                ) {
                    Icon(
                        Lucide.ArrowRight,
                        contentDescription = stringResource(R.string.generative_widget_next_slide),
                    )
                }
            }
        }
    }

    DisposableEffect(Unit) {
        onDispose {
            activeWebView?.apply {
                UIGenerationMotion.cancel(this)
                evaluateJavascript(guizangSetLowPowerModeJs(true), null)
                if (isSlideDeck) removeJavascriptInterface(GUIZANG_DECK_BRIDGE_NAME)
                onPause()
                stopLoading()
                loadUrl("about:blank")
                destroy()
            }
            activeWebView = null
            onWebViewReady(null)
        }
    }
}

private const val GUIZANG_DECK_BRIDGE_NAME = "AmberGuizangDeck"

private class GuizangDeckSlideBridge(
    private val onSlideStateChanged: (current: Int, count: Int) -> Unit,
) {
    private val mainHandler = Handler(Looper.getMainLooper())

    @JavascriptInterface
    fun onSlideState(current: Int, count: Int) {
        mainHandler.post { onSlideStateChanged(current, count) }
    }
}

private fun guizangSetLowPowerModeJs(on: Boolean): String =
    "window.__setLowPowerMode && window.__setLowPowerMode($on, {persist:false});"

private fun WebView.guizangAssetResponse(
    asset: GuizangHtmlDeckValidator.RuntimeAsset,
): WebResourceResponse? =
    runCatching {
        WebResourceResponse(asset.mimeType, "utf-8", context.assets.open(asset.assetPath)).apply {
            responseHeaders = mapOf(
                "Access-Control-Allow-Origin" to "*",
                "Cache-Control" to "no-store",
            )
        }
    }.getOrNull()

private fun blockedGuizangResponse(): WebResourceResponse =
    WebResourceResponse("text/plain", "utf-8", ByteArray(0).inputStream()).apply {
        responseHeaders = mapOf("Cache-Control" to "no-store")
    }

private fun buildGuizangDeckBootstrapJs(): String = """
(function(){
  if (window.__amberGuizangReady) return true;
  window.__amberGuizangReady = true;

  function slideSelector(){ return '.slide, section[data-slide], article[data-slide], div[data-slide]'; }
  function ensureSlideClass(el){
    if (el && el.classList && !el.classList.contains('slide')) el.classList.add('slide');
    return el;
  }
  function deckEl(){
    var deck = document.getElementById('deck') ||
      document.querySelector('[data-guizang-deck], [data-deck], .deck, .slides, main');
    if (deck && deck.querySelectorAll(slideSelector()).length) {
      if (!deck.id) deck.id = 'deck';
      Array.prototype.forEach.call(deck.querySelectorAll(slideSelector()), ensureSlideClass);
      return deck;
    }
    var slides = Array.prototype.slice.call(document.querySelectorAll(slideSelector()));
    if (slides.length) {
      var wrapper = document.createElement('div');
      wrapper.id = 'deck';
      slides[0].parentNode.insertBefore(wrapper, slides[0]);
      slides.forEach(function(slide){ wrapper.appendChild(ensureSlideClass(slide)); });
      return wrapper;
    }
    return null;
  }
  function navEl(){ return document.getElementById('nav'); }
  function slideList(){
    var deck = deckEl();
    return deck ? Array.prototype.slice.call(deck.querySelectorAll(slideSelector())).map(ensureSlideClass) : [];
  }
  function count(){ return slideList().length; }
  function usesScrollSnap(deck){
    return deck && typeof go !== 'function' && deck.clientWidth > 0 &&
      deck.clientWidth <= document.documentElement.clientWidth + 1 &&
      /auto|scroll/.test(getComputedStyle(deck).overflowX);
  }
  function getIndex(){
    var deck = deckEl();
    if (usesScrollSnap(deck)) return Math.round(deck.scrollLeft / deck.clientWidth);
    try {
      if (typeof idx !== 'undefined' && Number.isFinite(idx)) return idx;
    } catch(e) {}
    return window.__currentSlideIndex || window.__amberGuizangCurrent || 0;
  }
  var lastReportedCurrent = -1;
  var lastReportedCount = -1;
  var pendingNotifyTimer = null;
  function notifyHost(){
    var total = count();
    var cur = total ? Math.max(0, Math.min(total - 1, getIndex())) : 0;
    if (cur === lastReportedCurrent && total === lastReportedCount) return;
    lastReportedCurrent = cur;
    lastReportedCount = total;
    if (window.AmberGuizangDeck && typeof window.AmberGuizangDeck.onSlideState === 'function') {
      try { window.AmberGuizangDeck.onSlideState(cur, total); } catch(e) {}
    }
  }
  function scheduleNotifyHost(delayMs){
    if (pendingNotifyTimer) clearTimeout(pendingNotifyTimer);
    pendingNotifyTimer = setTimeout(function(){
      pendingNotifyTimer = null;
      notifyHost();
    }, delayMs || 80);
  }
  function applyTheme(slide){
    if (!slide) return;
    var th = slide.dataset && slide.dataset.theme;
    var isLight = th ? th === 'light' : slide.classList.contains('light');
    var isDark = th ? th === 'dark' : (slide.classList.contains('dark') || slide.classList.contains('accent'));
    document.body.classList.toggle('light-bg', !!isLight);
    document.body.classList.toggle('dark-bg', !!isDark);
  }
  function setIndex(n, animate){
    var slides = slideList();
    var total = slides.length;
    if (!total) return false;
    n = Math.max(0, Math.min(total - 1, Number(n) || 0));
    try { if (typeof lock !== 'undefined') lock = false; } catch(e) {}
    try { if (typeof idx !== 'undefined') idx = n; } catch(e) {}
    window.__currentSlideIndex = n;
    window.__amberGuizangCurrent = n;
    var deck = deckEl();
    if (usesScrollSnap(deck)) {
      deck.scrollTo({left: n * deck.clientWidth, behavior: animate ? 'smooth' : 'instant'});
    } else if (deck) {
      var previousTransition = deck.style.transition;
      if (!animate) deck.style.transition = 'none';
      deck.style.width = (total * 100) + 'vw';
      deck.style.transform = 'translateX(' + (-n * 100) + 'vw)';
      if (!animate) requestAnimationFrame(function(){ deck.style.transition = previousTransition; });
    }
    var nav = navEl();
    if (nav) {
      Array.prototype.forEach.call(nav.querySelectorAll('.dot'), function(dot, i){
        dot.classList.toggle('active', i === n);
      });
    }
    applyTheme(slides[n]);
    notifyHost();
    if (window.__playSlide) setTimeout(function(){ window.__playSlide(n); }, animate ? 450 : 30);
    return true;
  }

  window.__getSlideCount = count;
  window.__getCurrentSlide = function(){
    var total = count();
    if (!total) return 0;
    return Math.max(0, Math.min(total - 1, getIndex()));
  };
  window.__jumpToSlideInstant = function(n){ return setIndex(n, false); };
  window.__amberDeckPrev = function(){
    var next = window.__getCurrentSlide() - 1;
    if (typeof go === 'function') {
      try { if (typeof lock !== 'undefined') lock = false; } catch(e) {}
      go(next);
      window.__amberGuizangCurrent = window.__getCurrentSlide();
      notifyHost();
      return true;
    }
    return setIndex(next, true);
  };
  window.__amberDeckNext = function(){
    if (window.__pipeAdvance && window.__pipeAdvance()) {
      scheduleNotifyHost(80);
      return 'step';
    }
    var next = window.__getCurrentSlide() + 1;
    if (typeof go === 'function') {
      try { if (typeof lock !== 'undefined') lock = false; } catch(e) {}
      go(next);
      window.__amberGuizangCurrent = window.__getCurrentSlide();
      notifyHost();
      return true;
    }
    return setIndex(next, true);
  };
  window.__beginCapture = function(){
    document.body.classList.add('amber-capture');
    var style = document.getElementById('amber-capture-style');
    if (!style) {
      style = document.createElement('style');
      style.id = 'amber-capture-style';
      style.textContent = '#hint,#nav,#overview{display:none!important} body{overflow:hidden!important}';
      document.head.appendChild(style);
    }
  };
  window.__endCapture = function(){
    document.body.classList.remove('amber-capture');
    var style = document.getElementById('amber-capture-style');
    if (style) style.remove();
  };
  var initialDeck = deckEl();
  if (initialDeck) {
    initialDeck.addEventListener('scroll', function(){ scheduleNotifyHost(80); }, {passive: true});
  }
  document.addEventListener('touchend', function(){ scheduleNotifyHost(120); }, {passive: true});
  document.addEventListener('click', function(){ scheduleNotifyHost(120); }, {passive: true});
  document.addEventListener('keydown', function(){ scheduleNotifyHost(120); }, {passive: true});
  setIndex(getIndex(), false);
  notifyHost();
  if (window.lucide && window.lucide.createIcons) window.lucide.createIcons();
  return true;
})();
""".trimIndent()
