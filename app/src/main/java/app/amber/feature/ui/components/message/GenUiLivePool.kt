package app.amber.feature.ui.components.message

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.os.Handler
import android.os.Looper
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.webkit.GeolocationPermissions
import android.webkit.PermissionRequest
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.webkit.WebViewCompat
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

data class GenUiLiveStateKey(
    val conversationId: String,
    val branchNodeId: String,
    val sourceMessageId: String,
    val surfaceId: String,
    val revision: Int,
)

/**
 * Process-wide bounded in-memory state cache (<= 32 entries, <= 16 KiB each; never persisted to DB).
 */
class GenUiLiveStateCache(private val maxEntries: Int = MAX_CACHED_STATES) {
    private val map = object : LinkedHashMap<GenUiLiveStateKey, String>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<GenUiLiveStateKey, String>?): Boolean =
            size > maxEntries
    }

    @Synchronized
    fun save(key: GenUiLiveStateKey, stateJson: String) {
        if (stateJson.isEmpty() || stateJson.toByteArray(Charsets.UTF_8).size > GenUiMcpAppsBridgeScript.MAX_EXPORTED_STATE_BYTES) {
            return
        }
        map[key] = stateJson
    }

    @Synchronized
    fun get(key: GenUiLiveStateKey): String? = map[key]

    @Synchronized
    fun size(): Int = map.size

    @Synchronized
    fun clear() = map.clear()

    companion object {
        const val MAX_CACHED_STATES: Int = 32
    }
}

enum class GenUiInlineSlotKind {
    PREVIEW,
    LIVE,
}

data class GenUiPoolSlotState(
    val slotId: String,
    val kind: GenUiInlineSlotKind,
    val instanceId: String = UUID.randomUUID().toString(),
    var visible: Boolean = true,
    var interacting: Boolean = false,
    var focused: Boolean = false,
    var fullscreen: Boolean = false,
    var offscreenSinceMs: Long? = null,
    var lastTouchedMs: Long = 0L,
    var crashRebuildCount: Int = 0,
    var loadCount: Int = 0,
    var documentGeneration: Int = 0,
) {
    val isProtected: Boolean
        get() = interacting || focused || fullscreen
}

/**
 * Pure deterministic process-wide quota & eviction coordinator (max 4 inline Web previews,
 * of which max 2 interactive Live; 2s offscreen grace; LRU eviction of unprotected slots).
 * Separated from Android `WebView` so all quota/eviction/fullscreen/crash invariants are JVM-testable.
 */
class GenUiLivePoolCoordinator(
    private val maxTotalInline: Int = MAX_TOTAL_INLINE,
    private val maxInteractiveLive: Int = MAX_INTERACTIVE_LIVE,
    private val offscreenGraceMs: Long = OFFSCREEN_EVICTION_MS,
    private val maxCrashRebuilds: Int = MAX_CRASH_REBUILDS,
    private val nowMs: () -> Long = { System.currentTimeMillis() },
) {
    private val slots = LinkedHashMap<String, GenUiPoolSlotState>()
    private val evictionListeners = LinkedHashMap<String, () -> Unit>()

    @Synchronized
    fun acquireSlot(
        slotId: String,
        kind: GenUiInlineSlotKind,
        onEvicted: (() -> Unit)? = null,
    ): GenUiPoolSlotState? {
        val now = nowMs()
        slots[slotId]?.let { existing ->
            existing.visible = true
            existing.offscreenSinceMs = null
            existing.lastTouchedMs = now
            if (onEvicted != null) evictionListeners[slotId] = onEvicted
            return existing
        }

        evictExpiredOffscreenLocked(now)

        if (kind == GenUiInlineSlotKind.LIVE) {
            while (liveCountLocked() >= maxInteractiveLive) {
                if (!evictOneLruLocked(onlyKind = GenUiInlineSlotKind.LIVE)) {
                    return null
                }
            }
        }
        while (slots.size >= maxTotalInline) {
            if (!evictOneLruLocked(onlyKind = null)) {
                return null
            }
        }

        val created = GenUiPoolSlotState(
            slotId = slotId,
            kind = kind,
            visible = true,
            lastTouchedMs = now,
        )
        slots[slotId] = created
        if (onEvicted != null) evictionListeners[slotId] = onEvicted
        return created
    }

    @Synchronized
    fun setVisibility(slotId: String, visible: Boolean) {
        val slot = slots[slotId] ?: return
        val now = nowMs()
        slot.visible = visible
        if (visible) {
            slot.offscreenSinceMs = null
            slot.lastTouchedMs = now
        } else if (slot.offscreenSinceMs == null) {
            slot.offscreenSinceMs = now
        }
    }

    @Synchronized
    fun setProtection(
        slotId: String,
        interacting: Boolean? = null,
        focused: Boolean? = null,
        fullscreen: Boolean? = null,
    ) {
        val slot = slots[slotId] ?: return
        if (interacting != null) slot.interacting = interacting
        if (focused != null) slot.focused = focused
        if (fullscreen != null) slot.fullscreen = fullscreen
        slot.lastTouchedMs = nowMs()
    }

    @Synchronized
    fun sweepExpiredOffscreen(): List<String> = evictExpiredOffscreenLocked(nowMs())

    @Synchronized
    fun onMemoryPressure(): List<String> {
        val evicted = mutableListOf<String>()
        val candidates = slots.values
            .filter { !it.isProtected && !it.visible }
            .sortedBy { it.lastTouchedMs }
            .map { it.slotId }
        for (id in candidates) {
            removeSlotLocked(id)?.let { evicted.add(id) }
        }
        return evicted
    }

    /**
     * Records a renderer crash on [slotId]. Returns true if a single rebuild is permitted
     * (`crashRebuildCount <= maxCrashRebuilds`), false if it must degrade permanently to fallback.
     */
    @Synchronized
    fun recordCrashAndCanRebuild(slotId: String): Boolean {
        val slot = slots[slotId] ?: return false
        if (slot.crashRebuildCount >= maxCrashRebuilds) {
            return false
        }
        slot.crashRebuildCount++
        slot.lastTouchedMs = nowMs()
        return true
    }

    @Synchronized
    fun releaseSlot(slotId: String) {
        slots.remove(slotId)
        evictionListeners.remove(slotId)
    }

    @Synchronized
    fun slot(slotId: String): GenUiPoolSlotState? = slots[slotId]

    @Synchronized
    fun totalActiveCount(): Int = slots.size

    @Synchronized
    fun liveActiveCount(): Int = liveCountLocked()

    @Synchronized
    fun clearAll() {
        slots.clear()
        evictionListeners.clear()
    }

    private fun liveCountLocked(): Int = slots.values.count { it.kind == GenUiInlineSlotKind.LIVE }

    private fun evictExpiredOffscreenLocked(now: Long): List<String> {
        val expired = slots.values
            .filter { !it.visible && !it.isProtected && it.offscreenSinceMs != null && (now - it.offscreenSinceMs!!) >= offscreenGraceMs }
            .map { it.slotId }
        expired.forEach { removeSlotLocked(it) }
        return expired
    }

    private fun evictOneLruLocked(onlyKind: GenUiInlineSlotKind?): Boolean {
        val victim = slots.values
            .filter { (onlyKind == null || it.kind == onlyKind) && !it.isProtected && !it.visible }
            .minByOrNull { it.lastTouchedMs } ?: return false
        removeSlotLocked(victim.slotId)
        return true
    }

    private fun removeSlotLocked(slotId: String): GenUiPoolSlotState? {
        val removed = slots.remove(slotId) ?: return null
        val listener = evictionListeners.remove(slotId)
        listener?.invoke()
        return removed
    }

    companion object {
        const val MAX_TOTAL_INLINE: Int = 4
        const val MAX_INTERACTIVE_LIVE: Int = 2
        const val OFFSCREEN_EVICTION_MS: Long = 2_000L
        const val MAX_CRASH_REBUILDS: Int = 1
    }
}

/**
 * Owns one live Android `WebView` + its `GenUiMcpAppsBridgeController` + prepared document lifecycle.
 * Supports zero-reload inline <-> fullscreen reparenting (`attachTo(container)` moves the exact same
 * `WebView` instance without calling `loadUrl` or bumping `documentGeneration`).
 */
@SuppressLint("SetJavaScriptEnabled")
class GenUiLiveWebViewHost(
    context: Context,
    val slotId: String,
    val instanceId: String,
    val stateKey: GenUiLiveStateKey,
    val bridge: GenUiMcpAppsBridgeController,
    private val onRenderCrash: () -> Unit,
) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val loadCounter = AtomicInteger(0)

    @Volatile
    private var activeDocId: String? = null

    @Volatile
    private var pendingDocumentUrl: String? = null

    @Volatile
    private var disposed: Boolean = false

    val loadCount: Int get() = loadCounter.get()
    val documentGeneration: Int get() = bridge.activeGeneration

    private val assetLoader = GenUiLiveSandbox.createAssetLoader(
        context = context.applicationContext,
        allowedDocId = { activeDocId },
    )

    val webView: WebView = WebView(context.applicationContext).apply {
        setBackgroundColor(Color.TRANSPARENT)
        visibility = View.INVISIBLE
        isVerticalScrollBarEnabled = false
        isHorizontalScrollBarEnabled = false
        setOnFocusChangeListener { _, focused ->
            GenUiLivePool.coordinator.setProtection(slotId, focused = focused)
        }
        setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> GenUiLivePool.coordinator.setProtection(slotId, interacting = true)
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL ->
                    GenUiLivePool.coordinator.setProtection(slotId, interacting = false)
            }
            false
        }
        settings.apply {
            javaScriptEnabled = true
            blockNetworkLoads = true
            allowFileAccess = false
            allowContentAccess = false
            domStorageEnabled = false
            @Suppress("DEPRECATION")
            databaseEnabled = false
            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            javaScriptCanOpenWindowsAutomatically = false
            setSupportMultipleWindows(false)
            cacheMode = WebSettings.LOAD_NO_CACHE
            setSupportZoom(false)
            builtInZoomControls = false
            displayZoomControls = false
        }
        // The CSP makes the origin opaque, so an HTTPS origin rule cannot inject the transport.
        // Authorize each message using the browser's frame identity and this document's token.
        WebViewCompat.addWebMessageListener(
            this,
            GenUiMcpAppsBridgeScript.HANDLER_NAME,
            setOf("*"),
        ) { sender, message, origin, isMainFrame, replyProxy ->
            if (disposed || sender !== this || !isMainFrame || origin.toString() != "null" ||
                sender.url != pendingDocumentUrl || pendingDocumentUrl == null
            ) return@addWebMessageListener
            val wire = message.data ?: return@addWebMessageListener
            val tokenEnd = wire.indexOf('\n')
            if (tokenEnd != GenUiLiveSandbox.NONCE_LENGTH) return@addWebMessageListener
            val reply = bridge.handleInboundRawJson(
                token = wire.substring(0, tokenEnd),
                rawJson = wire.substring(tokenEnd + 1),
                fromGeneration = documentGeneration,
            )
            if (reply != null) replyProxy.postMessage(reply)
        }
        webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(
                view: WebView?,
                request: WebResourceRequest?,
            ): WebResourceResponse = GenUiLiveSandbox.interceptRequest(assetLoader, request)

            override fun shouldOverrideUrlLoading(
                view: WebView?,
                request: WebResourceRequest?,
            ): Boolean {
                // The sole navigation is the host's loadUrl, which bypasses this callback.
                return true
            }

            override fun onRenderProcessGone(
                view: WebView?,
                detail: RenderProcessGoneDetail?,
            ): Boolean {
                mainHandler.post { if (!disposed) onRenderCrash() }
                return true
            }
        }
        webChromeClient = object : WebChromeClient() {
            override fun onGeolocationPermissionsShowPrompt(
                origin: String?,
                callback: GeolocationPermissions.Callback?,
            ) {
                callback?.invoke(origin, false, false)
            }

            override fun onPermissionRequest(request: PermissionRequest?) {
                request?.deny()
            }

            override fun onCreateWindow(
                view: WebView?,
                isDialog: Boolean,
                isUserGesture: Boolean,
                resultMsg: android.os.Message?,
            ): Boolean = false
        }
    }

    fun loadDocument(prepared: GenUiLivePreparedDocument, channelToken: String) {
        if (disposed) return
        activeDocId?.let(GenUiLiveSandbox::unregisterDocument)
        activeDocId = prepared.docId
        pendingDocumentUrl = prepared.documentUrl
        GenUiLiveSandbox.registerDocument(prepared)
        bridge.beginGeneration(channelToken)
        loadCounter.incrementAndGet()
        mainHandler.post {
            if (!disposed) {
                webView.loadUrl(prepared.documentUrl)
            }
        }
    }

    /**
     * Moves this exact `WebView` instance into [targetContainer] without reloading the document
     * or altering `instanceId` / `loadCount` / `documentGeneration` (68f311d8).
     */
    fun attachTo(targetContainer: ViewGroup) {
        if (disposed) return
        val currentParent = webView.parent as? ViewGroup
        if (currentParent === targetContainer) return
        currentParent?.removeView(webView)
        targetContainer.removeAllViews()
        targetContainer.addView(
            webView,
            ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            ),
        )
    }

    fun deliverNotification(method: String, params: JsonObject) {
        if (disposed) return
        val envelope = buildJsonObject {
            put("jsonrpc", "2.0")
            put("method", method)
            put("params", params)
        }.toString()
        val safeArg = GenUiMcpAppsBridgeScript.jsStringLiteral(envelope)
        webView.evaluateJavascript(
            "window.__amberHostReceiveNotification && window.__amberHostReceiveNotification(JSON.parse($safeArg));",
            null,
        )
    }

    fun setFullscreenTracking(fullscreen: Boolean) {
        if (disposed) return
        mainHandler.post {
            if (!disposed) {
                webView.evaluateJavascript(
                    "window.__amberTrackLiveFullscreen && window.__amberTrackLiveFullscreen($fullscreen);",
                    null,
                )
                if (!fullscreen) {
                    webView.evaluateJavascript(
                        "window.__amberRestoreLiveInlineFocus && window.__amberRestoreLiveInlineFocus();",
                        null,
                    )
                }
            }
        }
    }

    suspend fun exportState(timeoutMs: Long = 350L): String? {
        if (disposed || !bridge.isInitializedForActiveGeneration) return null
        val deferred = CompletableDeferred<String?>()
        mainHandler.post {
            if (disposed) {
                deferred.complete(null)
            } else {
                webView.evaluateJavascript(
                    "window.__amberLiveExportState ? window.__amberLiveExportState() : '';",
                ) { raw ->
                    val unquoted = raw?.let {
                        runCatching {
                            kotlinx.serialization.json.Json.decodeFromString<String>(it)
                        }.getOrNull()
                    }?.takeIf {
                        it.isNotEmpty() &&
                            it.toByteArray(Charsets.UTF_8).size <= GenUiMcpAppsBridgeScript.MAX_EXPORTED_STATE_BYTES
                    }
                    deferred.complete(unquoted)
                }
            }
        }
        return withTimeoutOrNull(timeoutMs) { deferred.await() }
    }

    fun restoreState(stateJson: String) {
        if (disposed || stateJson.isEmpty()) return
        val safeArg = GenUiMcpAppsBridgeScript.jsStringLiteral(stateJson)
        mainHandler.post {
            if (!disposed) {
                webView.evaluateJavascript(
                    "window.__amberLiveRestoreState && window.__amberLiveRestoreState($safeArg);",
                    null,
                )
            }
        }
    }

    fun dispose() {
        if (disposed) return
        bridge.stopAcceptingBusinessMessages()
        bridge.sendResourceTeardown()
        disposed = true
        bridge.callbacks = null
        bridge.invalidateCurrentGeneration()
        activeDocId?.let(GenUiLiveSandbox::unregisterDocument)
        activeDocId = null
        pendingDocumentUrl = null
        (webView.parent as? ViewGroup)?.removeView(webView)
        webView.stopLoading()
        WebViewCompat.removeWebMessageListener(webView, GenUiMcpAppsBridgeScript.HANDLER_NAME)
        webView.destroy()
    }
}

/**
 * Process-wide singleton pool managing Android inline WebView previews (<= 4 total, <= 2 Live),
 * bounded local state cache (<= 32), and instance preservation across inline <-> fullscreen.
 */
object GenUiLivePool {
    val coordinator: GenUiLivePoolCoordinator = GenUiLivePoolCoordinator()
    val stateCache: GenUiLiveStateCache = GenUiLiveStateCache()
    private val hosts = LinkedHashMap<String, GenUiLiveWebViewHost>()

    @Synchronized
    fun acquireLegacyPreviewSlot(slotId: String, onEvicted: (() -> Unit)? = null): Boolean =
        coordinator.acquireSlot(slotId, GenUiInlineSlotKind.PREVIEW, onEvicted) != null

    @Synchronized
    fun releaseLegacyPreviewSlot(slotId: String) {
        coordinator.releaseSlot(slotId)
    }

    @Synchronized
    fun getHost(slotId: String): GenUiLiveWebViewHost? = hosts[slotId]

    @Synchronized
    fun obtainLiveHost(
        context: Context,
        slotId: String,
        stateKey: GenUiLiveStateKey,
        hostContext: GenUiMcpHostContext,
        onRenderCrash: () -> Unit,
        onEvicted: () -> Unit,
    ): GenUiLiveWebViewHost? {
        if (!GenUiLiveSandbox.supportsMessageChannel()) return null
        hosts[slotId]?.let { existing ->
            coordinator.acquireSlot(slotId, GenUiInlineSlotKind.LIVE) {
                destroyHost(slotId)
                onEvicted()
            }
            return existing
        }
        val slot = coordinator.acquireSlot(slotId, GenUiInlineSlotKind.LIVE) {
            destroyHost(slotId)
            onEvicted()
        } ?: return null

        lateinit var hostRef: GenUiLiveWebViewHost
        val bridge = GenUiMcpAppsBridgeController(
            surfaceId = stateKey.surfaceId,
            revision = stateKey.revision,
            initialHostContext = hostContext,
            deliverToPage = { method, params ->
                hostRef.deliverNotification(method, params)
            },
        )
        hostRef = GenUiLiveWebViewHost(
            context = context,
            slotId = slotId,
            instanceId = slot.instanceId,
            stateKey = stateKey,
            bridge = bridge,
            onRenderCrash = onRenderCrash,
        )
        hosts[slotId] = hostRef
        return hostRef
    }

    @Synchronized
    fun destroyHost(slotId: String) {
        val removed = hosts.remove(slotId)
        coordinator.releaseSlot(slotId)
        removed?.dispose()
    }
}
