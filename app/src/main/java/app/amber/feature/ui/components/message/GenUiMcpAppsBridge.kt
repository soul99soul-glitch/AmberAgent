package app.amber.feature.ui.components.message

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.put
import java.util.UUID
import kotlin.math.roundToInt

enum class GenUiMcpDisplayMode(val wireName: String) {
    INLINE("inline"),
    FULLSCREEN("fullscreen");

    companion object {
        fun fromWireName(raw: String?): GenUiMcpDisplayMode? = when (raw) {
            "inline" -> INLINE
            "fullscreen" -> FULLSCREEN
            else -> null
        }
    }
}

data class GenUiMcpHostContext(
    val theme: GenUiLiveThemeTokens,
    val viewportWidth: Int,
    val safeAreaTop: Int = 0,
    val safeAreaBottom: Int = 0,
    val displayMode: GenUiMcpDisplayMode = GenUiMcpDisplayMode.INLINE,
    val platform: String = "android",
    val surfaceId: String,
    val revision: Int,
) {
    fun toJsonObject(): JsonObject = buildJsonObject {
        put("theme", theme.colorScheme)
        put(
            "styles",
            buildJsonObject {
                theme.tokenMap().forEach { (k, v) -> put(k, v) }
            },
        )
        put("viewport", buildJsonObject { put("width", viewportWidth) })
        put(
            "safeAreaInsets",
            buildJsonObject {
                put("top", safeAreaTop)
                put("bottom", safeAreaBottom)
            },
        )
        put("displayMode", displayMode.wireName)
        put("platform", platform)
        put("surfaceId", surfaceId)
        put("revision", revision)
    }
}

data class GenUiMcpPendingMessageConfirmation(
    val id: String = UUID.randomUUID().toString(),
    val surfaceId: String,
    val revision: Int,
    val text: String,
    val stagedModelContext: Map<String, JsonPrimitive>,
)

object GenUiMcpAppsBridgeScript {
    const val HANDLER_NAME: String = "amberMcpAppsBridge"
    const val PROTOCOL_VERSION: String = "2026-01-26"
    const val MAX_INBOUND_PAYLOAD_BYTES: Int = 32 * 1024
    const val MAX_EXPORTED_STATE_BYTES: Int = 16 * 1024
    const val MAX_MODEL_CONTEXT_BYTES: Int = 8 * 1024

    fun pageWorldBootstrapHtml(
        nonce: String,
        channelToken: String,
        displayMode: String,
    ): String {
        val safeToken = jsStringLiteral(channelToken)
        val safeMode = jsStringLiteral(displayMode)
        return """
            <script nonce="$nonce">
            (function() {
              'use strict';
              var TOKEN = $safeToken;
              var HANDLER = '$HANDLER_NAME';
              var nextRpcId = 1;
              var pending = new Map();
              var listeners = new Set();
              var cleanup = null;
              var closed = false;
              var fullscreen = ($safeMode === 'fullscreen');
              var inlineFocus = null;

              document.addEventListener('focusin', function(event) {
                if (!fullscreen && (!document.body || document.body.getAttribute('data-amber-display-mode') !== 'fullscreen')) {
                  if (event.target && typeof event.target.focus === 'function') {
                    inlineFocus = event.target;
                  }
                }
              }, true);

              window.__amberTrackLiveFullscreen = function(val) { fullscreen = !!val; };
              window.__amberRestoreLiveInlineFocus = function() {
                if (!fullscreen && inlineFocus && inlineFocus.isConnected) {
                  try { inlineFocus.focus({ preventScroll: true }); } catch (_) {}
                }
              };

              function deliverHostMessage(msg) {
                if (!msg || typeof msg !== 'object') return;
                if (msg.id !== undefined && msg.id !== null && pending.has(msg.id)) {
                  var entry = pending.get(msg.id);
                  pending.delete(msg.id);
                  if (msg.error) entry.reject(msg.error);
                  else entry.resolve(msg.result);
                  return;
                }
                if (msg.method) {
                  listeners.forEach(function(fn) { try { fn(msg); } catch (_) {} });
                }
              }

              var hostBridge = window[HANDLER];
              if (hostBridge) {
                hostBridge.onmessage = function(event) {
                  deliverHostMessage(JSON.parse(event.data));
                };
              }

              function sendRaw(payload) {
                if (!hostBridge || typeof hostBridge.postMessage !== 'function') {
                  if (payload && payload.id !== undefined && payload.id !== null && pending.has(payload.id)) {
                    var e = pending.get(payload.id);
                    pending.delete(payload.id);
                    e.reject({ code: -32001, message: 'host bridge unavailable' });
                  }
                  return;
                }
                try {
                  hostBridge.postMessage(TOKEN + '\n' + JSON.stringify(payload));
                } catch (err) {
                  if (payload && payload.id !== undefined && payload.id !== null && pending.has(payload.id)) {
                    var entry = pending.get(payload.id);
                    pending.delete(payload.id);
                    entry.reject({ code: -32603, message: String(err && err.message || err || 'bridge error') });
                  }
                }
              }

              var api = {
                request: function(method, params) {
                  return new Promise(function(resolve, reject) {
                    if (closed) { reject({ code: -32002, message: 'document closed' }); return; }
                    var id = nextRpcId++;
                    pending.set(id, { resolve: resolve, reject: reject });
                    sendRaw({ jsonrpc: '2.0', id: id, method: method, params: params || {} });
                  });
                },
                notify: function(method, params) {
                  if (!closed) sendRaw({ jsonrpc: '2.0', method: method, params: params || {} });
                },
                onNotification: function(fn) {
                  if (typeof fn === 'function') listeners.add(fn);
                  return function() { listeners.delete(fn); };
                },
                requestDisplayMode: function(mode) {
                  return api.request('ui/request-display-mode', { mode: mode });
                },
                updateModelContext: function(contextObj) {
                  return api.request('ui/update-model-context', { content: contextObj });
                },
                sendMessage: function(text) {
                  return api.request('ui/message', { role: 'user', content: { type: 'text', text: String(text || '') } });
                }
              };
              Object.defineProperty(window, 'amberMcpApps', { value: api, writable: false, configurable: false });

              window.__amberHostReceiveNotification = function(msg) {
                if (!msg || typeof msg !== 'object') return;
                if (msg.method === 'ui/resource-teardown') {
                  closed = true;
                  if (cleanup) cleanup();
                  pending.forEach(function(entry) { entry.reject({ code: -32002, message: 'document closed' }); });
                  pending.clear();
                  if (hostBridge) hostBridge.onmessage = null;
                  listeners.forEach(function(fn) { try { fn(msg); } catch (_) {} });
                  listeners.clear();
                  return;
                }
                if (msg.method === 'ui/notifications/host-context-changed' && msg.params) {
                  if (msg.params.styles && typeof msg.params.styles === 'object') {
                    window.__amberApplyThemeTokens(msg.params.styles);
                  }
                  if (msg.params.displayMode && document.body) {
                    document.body.setAttribute('data-amber-display-mode', String(msg.params.displayMode));
                  }
                }
                deliverHostMessage(msg);
              };

              window.__amberApplyThemeTokens = function(tokens) {
                if (!tokens || typeof tokens !== 'object') return;
                var root = document.documentElement;
                if (!root) return;
                var style = root.style;
                var theme = tokens.theme || (tokens.isDark === 'true' ? 'dark' : 'light');
                root.setAttribute('data-theme', theme);
                style.colorScheme = theme;
                Object.keys(tokens).forEach(function(k) {
                  if (k.indexOf('--') === 0) {
                    style.setProperty(k, String(tokens[k]));
                  }
                });
                try {
                  window.dispatchEvent(new CustomEvent('amber:theme-change', { detail: { theme: theme, tokens: tokens } }));
                } catch (_) {}
              };

              window.__amberLiveExportState = function() {
                try {
                  if (typeof window.exportState === 'function') {
                    var custom = window.exportState();
                    return JSON.stringify(custom === undefined ? null : custom);
                  }
                  var state = {};
                  var inputs = document.querySelectorAll('input, select, textarea');
                  for (var i = 0; i < inputs.length && i < 64; i++) {
                    var el = inputs[i];
                    var key = el.id || el.name || ('input_' + i);
                    if (el.type === 'checkbox' || el.type === 'radio') state[key] = !!el.checked;
                    else if (el.type === 'range' || el.type === 'number') state[key] = Number(el.value);
                    else state[key] = String(el.value || '').slice(0, 512);
                  }
                  return Object.keys(state).length ? JSON.stringify({ __inputs: state }) : '';
                } catch (_) {
                  return '';
                }
              };

              window.__amberLiveRestoreState = function(rawJson) {
                if (!rawJson || typeof rawJson !== 'string') return false;
                try {
                  var parsed = JSON.parse(rawJson);
                  if (typeof window.restoreState === 'function') {
                    window.restoreState(parsed);
                    return true;
                  }
                  if (parsed && parsed.__inputs && typeof parsed.__inputs === 'object') {
                    var map = parsed.__inputs;
                    var inputs = document.querySelectorAll('input, select, textarea');
                    for (var i = 0; i < inputs.length && i < 64; i++) {
                      var el = inputs[i];
                      var key = el.id || el.name || ('input_' + i);
                      if (!(key in map)) continue;
                      if (el.type === 'checkbox' || el.type === 'radio') el.checked = !!map[key];
                      else el.value = String(map[key]);
                      el.dispatchEvent(new Event('input', { bubbles: true }));
                      el.dispatchEvent(new Event('change', { bubbles: true }));
                    }
                    return true;
                  }
                  return false;
                } catch (_) {
                  return false;
                }
              };

              function initLifecycle() {
                if (document.body && !document.body.getAttribute('data-amber-display-mode')) {
                  document.body.setAttribute('data-amber-display-mode', $safeMode);
                }
                api.request('ui/initialize', {
                  protocolVersion: '$PROTOCOL_VERSION',
                  appInfo: { name: 'amber-live-widget', version: '2.0.0' },
                  appCapabilities: { availableDisplayModes: ['inline', 'fullscreen'] }
                }).then(function() {
                  api.notify('ui/notifications/initialized', {});
                }, function() {});

                var resizeTimer = null;
                var lastSentH = -1;
                function measureAndSend() {
                  resizeTimer = null;
                  var body = document.body;
                  var doc = document.documentElement;
                  if (!body || !doc) return;
                  var rect = body.getBoundingClientRect();
                  var h = Math.ceil(Math.max(rect.height || 0, body.scrollHeight || 0));
                  if (!Number.isFinite(h) || h <= 0) return;
                  if (Math.abs(h - lastSentH) > 2) {
                    lastSentH = h;
                    api.notify('ui/notifications/size-changed', {
                      width: Math.ceil(rect.width || doc.clientWidth || 0),
                      height: h
                    });
                  }
                }
                function scheduleMeasure() {
                  if (resizeTimer !== null) clearTimeout(resizeTimer);
                  resizeTimer = setTimeout(measureAndSend, 120);
                }
                var resizeObserver;
                if (typeof ResizeObserver === 'function' && document.body) {
                  try {
                    resizeObserver = new ResizeObserver(scheduleMeasure);
                    resizeObserver.observe(document.body);
                  } catch (_) {}
                }
                var stateSyncTimer = null;
                function scheduleStateSync() {
                  if (stateSyncTimer !== null) clearTimeout(stateSyncTimer);
                  stateSyncTimer = setTimeout(function() {
                    stateSyncTimer = null;
                    var raw = window.__amberLiveExportState ? window.__amberLiveExportState() : '';
                    if (raw && raw.length <= $MAX_EXPORTED_STATE_BYTES) {
                      api.notify('amber/live-state-sync', { stateJson: raw });
                    }
                  }, 180);
                }
                document.addEventListener('change', scheduleStateSync, true);
                document.addEventListener('pointerup', scheduleStateSync, true);
                cleanup = function() {
                  if (resizeObserver) resizeObserver.disconnect();
                  clearTimeout(resizeTimer);
                  clearTimeout(stateSyncTimer);
                  document.removeEventListener('change', scheduleStateSync, true);
                  document.removeEventListener('pointerup', scheduleStateSync, true);
                };
                scheduleMeasure();
              }

              if (document.readyState === 'loading') {
                document.addEventListener('DOMContentLoaded', initLifecycle, { once: true });
              } else {
                initLifecycle();
              }
            })();
            </script>
        """.trimIndent()
    }

    fun jsStringLiteral(value: String): String =
        Json.encodeToString(JsonPrimitive.serializer(), JsonPrimitive(value))
            .replace("\u2028", "\\u2028")
            .replace("\u2029", "\\u2029")
}

/**
 * Host-side SEP-1865 JSON-RPC 2.0 dispatcher bound strictly to one host-owned document generation
 * and channel token. Directly unit-testable without spinning up a WebView.
 */
class GenUiMcpAppsBridgeController(
    val surfaceId: String,
    val revision: Int,
    initialHostContext: GenUiMcpHostContext,
    private val deliverToPage: (method: String, params: JsonObject) -> Unit = { _, _ -> },
) {
    interface Callbacks {
        fun onInitialized() {}
        fun onSizeChanged(height: Float, hostGeneration: Int) {}
        fun onRequestDisplayMode(requested: GenUiMcpDisplayMode): GenUiMcpDisplayMode = GenUiMcpDisplayMode.INLINE
        fun onUpdateModelContext(filteredContext: Map<String, JsonPrimitive>) {}
        fun onMessageRequested(confirmation: GenUiMcpPendingMessageConfirmation): Boolean = false
        fun onLiveStateSynced(stateJson: String) {}
    }

    var callbacks: Callbacks? = null
    var activeGeneration: Int = 0
        private set
    var initializedGeneration: Int? = null
        private set
    var activeChannelToken: String = ""
        private set
    var hostContext: GenUiMcpHostContext = initialHostContext
        private set
    var stagedModelContext: Map<String, JsonPrimitive> = emptyMap()
        private set

    private var didNegotiate: Boolean = false
    private var acceptsBusinessMessages: Boolean = true
    private val handledRequestIds = HashSet<String>()
    private val queuedOutboundNotifications = ArrayDeque<Pair<String, JsonObject>>()

    val isInitializedForActiveGeneration: Boolean
        get() = initializedGeneration == activeGeneration && activeGeneration > 0

    @Synchronized
    fun beginGeneration(channelToken: String): Int {
        activeGeneration++
        activeChannelToken = channelToken
        resetDocumentState()
        return activeGeneration
    }

    @Synchronized
    fun invalidateCurrentGeneration() {
        activeGeneration++
        activeChannelToken = ""
        resetDocumentState()
    }

    @Synchronized
    fun stopAcceptingBusinessMessages() {
        acceptsBusinessMessages = false
    }

    private fun resetDocumentState() {
        initializedGeneration = null
        didNegotiate = false
        acceptsBusinessMessages = true
        handledRequestIds.clear()
        stagedModelContext = emptyMap()
        queuedOutboundNotifications.clear()
    }

    @Synchronized
    fun handleInboundRawJson(
        token: String,
        rawJson: String,
        fromGeneration: Int,
    ): String? {
        if (token.isEmpty() || token != activeChannelToken) {
            return rpcError(null, -32001, "untrusted channel token").toString()
        }
        val bytes = rawJson.toByteArray(Charsets.UTF_8).size
        if (bytes > GenUiMcpAppsBridgeScript.MAX_INBOUND_PAYLOAD_BYTES) {
            return rpcError(null, -32602, "payload exceeds 32 KiB limit").toString()
        }
        if (app.amber.core.ai.generative.GenUiJsonSafetyScanner.check(rawJson) != null) {
            return rpcError(null, -32600, "invalid JSON envelope").toString()
        }
        val parsed = runCatching { bridgeJson.parseToJsonElement(rawJson) as? JsonObject }.getOrNull()
            ?: return rpcError(null, -32600, "invalid json-rpc 2.0 envelope").toString()
        return handleInboundMessage(parsed, fromGeneration)?.toString()
    }

    @Synchronized
    fun handleInboundMessage(body: JsonObject, fromGeneration: Int): JsonObject? {
        val rawId = body["id"]
        val isRequest = rawId != null && rawId !is JsonNull
        val requestIdKey: String? = when (rawId) {
            is JsonPrimitive -> when {
                rawId.isString -> "string:${rawId.content}"
                rawId.booleanOrNull != null -> null
                rawId.doubleOrNull?.isFinite() == true -> "number:${rawId.doubleOrNull?.plus(0.0)}"
                else -> null
            }
            else -> null
        }

        if (fromGeneration != activeGeneration) {
            return if (isRequest) rpcError(rawId, -32002, "stale document generation") else null
        }

        val serializedBytes = body.toString().toByteArray(Charsets.UTF_8).size
        if (serializedBytes > GenUiMcpAppsBridgeScript.MAX_INBOUND_PAYLOAD_BYTES) {
            return if (isRequest) rpcError(rawId, -32602, "payload exceeds 32 KiB limit") else null
        }

        val jsonrpc = (body["jsonrpc"] as? JsonPrimitive)?.takeIf { it.isString }?.content
        val method = (body["method"] as? JsonPrimitive)?.takeIf { it.isString }?.content?.takeIf { it.isNotEmpty() }
        if (jsonrpc != "2.0" || method == null) {
            return if (isRequest) rpcError(rawId, -32600, "invalid json-rpc 2.0 envelope") else null
        }

        if (isRequest) {
            if (requestIdKey == null) {
                return rpcError(null, -32600, "invalid request id")
            }
            if (!handledRequestIds.add(requestIdKey)) {
                return rpcError(rawId, -32600, "duplicate request id")
            }
        }

        val rawParams = body["params"]
        if (rawParams != null && rawParams !is JsonObject) {
            return if (isRequest) rpcError(rawId, -32602, "params must be an object") else null
        }
        val params = rawParams as? JsonObject ?: JsonObject(emptyMap())

        when (method) {
            "ui/notifications/size-changed",
            "ui/request-display-mode",
            "ui/update-model-context",
            "ui/message",
            "amber/live-state-sync",
            -> {
                if (!isInitializedForActiveGeneration || !acceptsBusinessMessages) {
                    return if (isRequest) rpcError(rawId, -32001, "document is not initialized") else null
                }
            }
        }

        return when (method) {
            "ui/initialize" -> {
                if (!isRequest) return null
                val proto = (params["protocolVersion"] as? JsonPrimitive)?.contentOrNull
                if (didNegotiate || proto != GenUiMcpAppsBridgeScript.PROTOCOL_VERSION) {
                    return rpcError(rawId, -32602, "unexpected initialization or protocol version")
                }
                didNegotiate = true
                rpcResult(
                    rawId,
                    buildJsonObject {
                        put("protocolVersion", GenUiMcpAppsBridgeScript.PROTOCOL_VERSION)
                        put(
                            "hostInfo",
                            buildJsonObject {
                                put("name", "Amber")
                                put("version", "2.0.0")
                            },
                        )
                        put(
                            "hostCapabilities",
                            buildJsonObject {
                                put(
                                    "availableDisplayModes",
                                    buildJsonArray {
                                        add(JsonPrimitive("inline"))
                                        add(JsonPrimitive("fullscreen"))
                                    },
                                )
                                put("updateModelContext", true)
                                put("message", true)
                                // `tools/call` is explicitly NOT declared and NOT granted.
                            },
                        )
                        put("hostContext", hostContext.toJsonObject())
                    },
                )
            }

            "ui/notifications/initialized" -> {
                if (isRequest) return rpcError(rawId, -32600, "initialized must be a notification")
                if (!didNegotiate || isInitializedForActiveGeneration) return null
                initializedGeneration = fromGeneration
                flushQueuedNotifications()
                callbacks?.onInitialized()
                null
            }

            "ui/notifications/size-changed" -> {
                if (isRequest) return rpcError(rawId, -32600, "size-changed must be a notification")
                val rawH = (params["height"] as? JsonPrimitive)?.takeUnless { it.isString }?.doubleOrNull
                if (rawH != null && rawH.isFinite() && rawH > 0.0) {
                    callbacks?.onSizeChanged(rawH.toFloat(), fromGeneration)
                }
                null
            }

            "ui/request-display-mode" -> {
                if (!isRequest) return null
                val requested = GenUiMcpDisplayMode.fromWireName((params["mode"] as? JsonPrimitive)?.contentOrNull)
                    ?: return rpcError(rawId, -32602, "display mode must be 'inline' or 'fullscreen'")
                val actual = callbacks?.onRequestDisplayMode(requested) ?: hostContext.displayMode
                rpcResult(rawId, buildJsonObject { put("mode", actual.wireName) })
            }

            "ui/update-model-context" -> {
                if (!isRequest) return null
                val filtered = filterModelContext(params["content"])
                    ?: return rpcError(rawId, -32602, "invalid or oversized model context")
                stagedModelContext = filtered
                callbacks?.onUpdateModelContext(filtered)
                rpcResult(rawId, buildJsonObject { put("accepted", true) })
            }

            "ui/message" -> {
                if (!isRequest) return null
                val text = extractUserMessageText(params)
                    ?: return rpcError(rawId, -32602, "ui/message requires non-empty text content")
                val confirmation = GenUiMcpPendingMessageConfirmation(
                    surfaceId = surfaceId,
                    revision = revision,
                    text = text,
                    stagedModelContext = stagedModelContext,
                )
                val accepted = callbacks?.onMessageRequested(confirmation) == true
                if (!accepted) {
                    rpcError(rawId, -32001, "native confirmation is unavailable")
                } else {
                    rpcResult(rawId, buildJsonObject { put("status", "pending_user_confirmation") })
                }
            }

            "amber/live-state-sync" -> {
                val stateJson = (params["stateJson"] as? JsonPrimitive)?.takeIf { it.isString }?.content
                if (!stateJson.isNullOrEmpty() &&
                    stateJson.toByteArray(Charsets.UTF_8).size <= GenUiMcpAppsBridgeScript.MAX_EXPORTED_STATE_BYTES &&
                    runCatching { bridgeJson.parseToJsonElement(stateJson) }.isSuccess
                ) {
                    callbacks?.onLiveStateSynced(stateJson)
                }
                null
            }

            "tools/call" -> {
                if (isRequest) rpcError(rawId, -32001, "tools/call is disabled by host capability policy") else null
            }

            else -> {
                if (isRequest) rpcError(rawId, -32601, "method not found: $method") else null
            }
        }
    }

    fun sendToolInputPartial(partial: JsonObject) =
        enqueueOrSendNotification("ui/notifications/tool-input-partial", partial)

    fun sendToolInput(input: JsonObject) =
        enqueueOrSendNotification("ui/notifications/tool-input", input)

    fun sendToolResult(sanitizedResult: JsonObject) =
        enqueueOrSendNotification("ui/notifications/tool-result", sanitizedResult)

    @Synchronized
    fun updateHostContext(next: GenUiMcpHostContext) {
        if (hostContext == next) return
        hostContext = next
        enqueueOrSendNotification("ui/notifications/host-context-changed", next.toJsonObject())
    }

    @Synchronized
    fun sendResourceTeardown() {
        if (!isInitializedForActiveGeneration) return
        deliverToPage("ui/resource-teardown", buildJsonObject { put("surfaceId", surfaceId) })
    }

    @Synchronized
    private fun enqueueOrSendNotification(method: String, params: JsonObject) {
        if (!isInitializedForActiveGeneration) {
            if (queuedOutboundNotifications.size >= 16) queuedOutboundNotifications.removeFirst()
            queuedOutboundNotifications.addLast(method to params)
            return
        }
        deliverToPage(method, params)
    }

    private fun flushQueuedNotifications() {
        while (queuedOutboundNotifications.isNotEmpty()) {
            val (method, params) = queuedOutboundNotifications.removeFirst()
            deliverToPage(method, params)
        }
    }

    companion object {
        private val bridgeJson = Json { ignoreUnknownKeys = true }
        private val FORBIDDEN_CONTEXT_KEYS = setOf(
            "__proto__", "constructor", "prototype", "token", "cookie", "dom", "html", "secret", "password",
        )

        fun filterModelContext(raw: JsonElement?): Map<String, JsonPrimitive>? {
            val obj = raw as? JsonObject ?: return null
            if (obj.toString().toByteArray(Charsets.UTF_8).size > GenUiMcpAppsBridgeScript.MAX_MODEL_CONTEXT_BYTES) {
                return null
            }
            val filtered = LinkedHashMap<String, JsonPrimitive>()
            for ((key, value) in obj) {
                val trimmed = key.trim()
                if (trimmed.isEmpty() || trimmed.length > 48 || trimmed.lowercase() in FORBIDDEN_CONTEXT_KEYS) continue
                val prim = value as? JsonPrimitive ?: continue
                if (prim is JsonNull) continue
                when {
                    prim.isString -> filtered[trimmed] = JsonPrimitive(prim.content.take(512))
                    prim.booleanOrNull != null -> filtered[trimmed] = prim
                    prim.doubleOrNull?.isFinite() == true -> filtered[trimmed] = prim
                }
                if (filtered.size >= 24) break
            }
            return filtered
        }

        fun extractUserMessageText(params: JsonObject): String? {
            val direct = (params["text"] as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim()
            if (!direct.isNullOrEmpty()) return direct.take(2_000)
            val contentObj = params["content"] as? JsonObject
            if (contentObj != null) {
                val t = (contentObj["text"] as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim()
                if (!t.isNullOrEmpty()) return t.take(2_000)
            }
            val contentArr = params["content"] as? JsonArray
            if (contentArr != null) {
                val joined = contentArr.mapNotNull { el ->
                    ((el as? JsonObject)?.get("text") as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim()
                }.filter { it.isNotEmpty() }.joinToString("\n")
                if (joined.isNotEmpty()) return joined.take(2_000)
            }
            return null
        }

        private fun rpcResult(id: JsonElement?, result: JsonObject): JsonObject = buildJsonObject {
            put("jsonrpc", "2.0")
            if (id != null) put("id", id)
            put("result", result)
        }

        private fun rpcError(id: JsonElement?, code: Int, message: String): JsonObject = buildJsonObject {
            put("jsonrpc", "2.0")
            if (id != null) put("id", id) else put("id", JsonNull)
            put(
                "error",
                buildJsonObject {
                    put("code", code)
                    put("message", message)
                },
            )
        }
    }
}
