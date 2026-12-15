package app.amber.feature.ui.components.message

import android.widget.FrameLayout
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.isSpecified
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import app.amber.core.ai.generative.GenUiAndroidRuntime
import app.amber.core.ai.generative.GenUiEventReceipt
import app.amber.core.ai.generative.GenUiNativeContract
import app.amber.core.ai.generative.GenUiSurfaceSnapshot
import app.amber.core.utils.toCssHex
import app.amber.feature.ui.context.LocalSettings
import app.amber.feature.ui.pages.chat.LocalChatTheme
import app.amber.feature.ui.theme.LocalAmberTokens
import com.composables.icons.lucide.Lucide
import com.composables.icons.lucide.Maximize2
import com.composables.icons.lucide.Minimize2
import com.composables.icons.lucide.Play
import com.composables.icons.lucide.Sparkles
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/**
 * Offline Live widget surface for GenUI 2.0 (Wave 3):
 * - Runs inside `GenUiLiveSandbox` (WebViewAssetLoader + blockNetworkLoads + nonce CSP + zero external network)
 * - Managed by process-wide `GenUiLivePool` (<= 4 inline Web previews, <= 2 Live, 2s offscreen grace)
 * - Preserves the EXACT same WebView instance across inline <-> fullscreen without reloading (68f311d8)
 * - `ui/message` always requires explicit native user confirmation before sending to conversation
 */
@Composable
internal fun GenUiLiveSurface(
    snapshot: GenUiSurfaceSnapshot,
    modifier: Modifier = Modifier,
    onFallbackAction: (String) -> Unit = {},
) {
    val context = LocalContext.current
    val density = LocalDensity.current
    val scope = rememberCoroutineScope()
    val tokens = LocalAmberTokens.current
    val chatTheme = LocalChatTheme.current
    val settings = LocalSettings.current.agentRuntime.generativeUi
    val eventSubmitter = LocalGenUiEventSubmitter.current
    val isDark = isSystemInDarkTheme()

    val slotId = remember(snapshot.sourceMessageId, snapshot.surfaceId, snapshot.revision) {
        "live:${snapshot.sourceMessageId}:${snapshot.surfaceId}:${snapshot.revision}"
    }
    val stateKey = remember(snapshot.sourceMessageId, snapshot.surfaceId, snapshot.revision) {
        GenUiLiveStateKey(
            conversationId = "",
            branchNodeId = "main",
            sourceMessageId = snapshot.sourceMessageId,
            surfaceId = snapshot.surfaceId,
            revision = snapshot.revision,
        )
    }

    val rawHtml = remember(snapshot.live) {
        (snapshot.live?.get("html") as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim().orEmpty()
    }
    val declaredRuntimes = remember(snapshot.live) {
        (snapshot.live?.get("runtime") as? JsonArray)
            ?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.trim()?.lowercase() }
            .orEmpty()
    }
    val liveMaxChars = remember(settings.maxWidgetCodeChars) {
        GenUiAndroidRuntime.effectiveLiveMaxChars(settings)
    }

    val liveTheme = remember(
        isDark,
        tokens.surface,
        tokens.surface2,
        tokens.ink,
        tokens.ink3,
        tokens.line,
        chatTheme.accent,
    ) {
        GenUiLiveThemeTokens(
            isDark = isDark,
            bg = tokens.bg.toCssHex(),
            fg = tokens.ink.toCssHex(),
            surface = tokens.surface.toCssHex(),
            sub = tokens.surface2.toCssHex(),
            muted = tokens.ink3.toCssHex(),
            primary = chatTheme.accent.toCssHex(),
            primaryInk = chatTheme.accent.toCssHex(),
            border = tokens.line.toCssHex(),
            borderStrong = tokens.line.toCssHex(),
        )
    }

    val heightPolicy = remember(slotId, settings.maxWidgetHeightDp, snapshot.initialHeight) {
        GenUiLiveHeightPolicy(
            configuredMaxHeight = settings.maxWidgetHeightDp.toFloat(),
            platformCap = GenUiLiveHeightPolicy.MOBILE_INLINE_MAX_HEIGHT,
            initialHeight = snapshot.initialHeight?.toFloat(),
        )
    }
    var measuredHeightDp by remember(slotId) { mutableFloatStateOf(heightPolicy.currentHeight) }
    var exceedsInlineCap by remember(slotId) { mutableStateOf(false) }
    var viewportWidthDp by remember(slotId) { mutableIntStateOf(360) }
    var isExpanded by remember(slotId) { mutableStateOf(false) }
    var isVisibleInViewport by remember(slotId) { mutableStateOf(true) }
    var manualMountRequested by remember(slotId) { mutableStateOf(false) }
    var poolEvicted by remember(slotId) { mutableStateOf(false) }
    var crashCount by remember(slotId) { mutableIntStateOf(0) }
    var crashDegraded by remember(slotId) { mutableStateOf(false) }
    var pendingConfirmation by remember(slotId) { mutableStateOf<GenUiMcpPendingMessageConfirmation?>(null) }
    var hostInstance by remember(slotId) { mutableStateOf<GenUiLiveWebViewHost?>(null) }

    val channelToken = remember(slotId, crashCount) { GenUiLiveSandbox.generateNonce() }
    val preparedOutcome = remember(rawHtml, declaredRuntimes, liveTheme.themeSignature, liveMaxChars, channelToken) {
        GenUiLiveSandbox.prepareInlineDocument(
            rawHtml = rawHtml,
            runtimes = declaredRuntimes,
            theme = liveTheme,
            displayMode = if (isExpanded) "fullscreen" else "inline",
            channelToken = channelToken,
            maxChars = liveMaxChars,
            assetAvailable = { assetPath ->
                runCatching { context.assets.open(assetPath).close(); true }.getOrDefault(false)
            },
        )
    }

    val cardBg = chatTheme.widgetCanvas.takeIf { it.isSpecified } ?: tokens.surface
    val borderColor = chatTheme.surfaceEdge.takeIf { it.isSpecified } ?: tokens.line
    val canMountLive = settings.enableLiveWidgets &&
        preparedOutcome.valid &&
        preparedOutcome.prepared != null &&
        !crashDegraded &&
        (!poolEvicted || manualMountRequested)

    // Acquire or rebuild WebView host from the process-wide pool (never creating inside Compose recomposition).
    LaunchedEffect(slotId, canMountLive, crashCount) {
        if (!canMountLive) return@LaunchedEffect
        val prepared = preparedOutcome.prepared ?: return@LaunchedEffect
        val hostContext = GenUiMcpHostContext(
            theme = liveTheme,
            viewportWidth = viewportWidthDp,
            displayMode = if (isExpanded) GenUiMcpDisplayMode.FULLSCREEN else GenUiMcpDisplayMode.INLINE,
            platform = "android",
            surfaceId = snapshot.surfaceId,
            revision = snapshot.revision,
        )
        val obtained = GenUiLivePool.obtainLiveHost(
            context = context,
            slotId = slotId,
            stateKey = stateKey,
            hostContext = hostContext,
            onRenderCrash = {
                if (GenUiLivePool.coordinator.recordCrashAndCanRebuild(slotId)) {
                    GenUiLivePool.destroyHost(slotId)
                    hostInstance = null
                    crashCount++
                } else {
                    GenUiLivePool.destroyHost(slotId)
                    hostInstance = null
                    crashDegraded = true
                }
            },
            onEvicted = {
                hostInstance = null
                poolEvicted = true
                manualMountRequested = false
            },
        )
        if (obtained == null) {
            poolEvicted = true
            return@LaunchedEffect
        }
        poolEvicted = false
        obtained.bridge.callbacks = object : GenUiMcpAppsBridgeController.Callbacks {
            override fun onInitialized() {
                GenUiLivePool.stateCache.get(stateKey)?.let { saved ->
                    obtained.restoreState(saved)
                }
            }

            override fun onSizeChanged(height: Float, hostGeneration: Int) {
                val applied = heightPolicy.applyReportedHeight(
                    rawHeight = height,
                    reportedGeneration = hostGeneration,
                    activeGeneration = obtained.bridge.activeGeneration,
                )
                exceedsInlineCap = heightPolicy.exceedsInlineCap
                if (applied != null) {
                    measuredHeightDp = applied
                }
            }

            override fun onRequestDisplayMode(requested: GenUiMcpDisplayMode): GenUiMcpDisplayMode {
                isExpanded = requested == GenUiMcpDisplayMode.FULLSCREEN
                GenUiLivePool.coordinator.setProtection(slotId, fullscreen = isExpanded)
                obtained.setFullscreenTracking(isExpanded)
                return requested
            }

            override fun onMessageRequested(confirmation: GenUiMcpPendingMessageConfirmation): Boolean {
                pendingConfirmation = confirmation
                return true
            }

            override fun onLiveStateSynced(stateJson: String) {
                GenUiLivePool.stateCache.save(stateKey, stateJson)
            }
        }
        if (obtained.loadCount == 0) {
            obtained.loadDocument(prepared, channelToken)
        }
        hostInstance = obtained
    }

    // Hot-update theme and displayMode via bridge notification without reloading WebView.
    LaunchedEffect(liveTheme.themeSignature, isExpanded, viewportWidthDp, hostInstance) {
        val host = hostInstance ?: return@LaunchedEffect
        GenUiLivePool.coordinator.setProtection(slotId, fullscreen = isExpanded)
        host.setFullscreenTracking(isExpanded)
        host.bridge.updateHostContext(
            GenUiMcpHostContext(
                theme = liveTheme,
                viewportWidth = viewportWidthDp,
                displayMode = if (isExpanded) GenUiMcpDisplayMode.FULLSCREEN else GenUiMcpDisplayMode.INLINE,
                platform = "android",
                surfaceId = snapshot.surfaceId,
                revision = snapshot.revision,
            ),
        )
    }

    // Offscreen 2s grace eviction timer.
    LaunchedEffect(isVisibleInViewport, isExpanded, hostInstance) {
        GenUiLivePool.coordinator.setVisibility(slotId, visible = isVisibleInViewport || isExpanded)
        if (!isVisibleInViewport && !isExpanded && hostInstance != null) {
            delay(GenUiLivePoolCoordinator.OFFSCREEN_EVICTION_MS)
            val host = hostInstance
            if (host != null && !isVisibleInViewport && !isExpanded) {
                host.exportState(350L)?.let { saved ->
                    GenUiLivePool.stateCache.save(stateKey, saved)
                }
                GenUiLivePool.coordinator.sweepExpiredOffscreen()
            }
        }
    }

    DisposableEffect(slotId) {
        onDispose {
            val host = hostInstance
            if (host != null) {
                scope.launch {
                    host.exportState(350L)?.let { saved ->
                        GenUiLivePool.stateCache.save(stateKey, saved)
                    }
                    GenUiLivePool.destroyHost(slotId)
                }
            } else {
                GenUiLivePool.coordinator.releaseSlot(slotId)
            }
        }
    }

    Surface(
        modifier = modifier
            .fillMaxWidth()
            .onGloballyPositioned { coords ->
                val bounds = coords.boundsInWindow()
                val visible = bounds.height > 0f && bounds.width > 0f
                if (visible != isVisibleInViewport) isVisibleInViewport = visible
                val wDp = with(density) { coords.size.width.toDp().value }
                if (wDp > 0f) {
                    viewportWidthDp = wDp.toInt()
                    heightPolicy.updateWidth(wDp)
                }
            },
        shape = RoundedCornerShape(14.dp),
        color = cardBg,
        contentColor = tokens.ink,
        border = BorderStroke(1.dp, borderColor),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            // Header bar
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Icon(
                    imageVector = Lucide.Sparkles,
                    contentDescription = null,
                    modifier = Modifier.size(14.dp),
                    tint = chatTheme.accent,
                )
                Text(
                    text = "交互模拟",
                    style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                    color = tokens.ink2,
                    modifier = Modifier.weight(1f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (exceedsInlineCap && !isExpanded && hostInstance != null) {
                    Text(
                        text = "可展开全屏",
                        style = MaterialTheme.typography.labelSmall,
                        color = tokens.ink3,
                    )
                }
                if (hostInstance != null) {
                    OutlinedButton(
                        onClick = { isExpanded = true },
                        shape = RoundedCornerShape(8.dp),
                        border = BorderStroke(0.75.dp, tokens.line),
                    ) {
                        Icon(
                            imageVector = Lucide.Maximize2,
                            contentDescription = "全屏",
                            modifier = Modifier.size(13.dp),
                        )
                        Spacer(modifier = Modifier.width(4.dp))
                        Text(text = "全屏", style = MaterialTheme.typography.labelSmall)
                    }
                }
            }

            // Body: either degraded fallback, pool placeholder, or mounted inline WebView
            when {
                !settings.enableLiveWidgets || !preparedOutcome.valid || crashDegraded -> {
                    Text(
                        text = snapshot.fallback,
                        style = MaterialTheme.typography.bodyMedium,
                        color = tokens.ink,
                    )
                }
                hostInstance == null -> {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(10.dp))
                            .background(tokens.surface2)
                            .padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(
                            text = snapshot.fallback,
                            style = MaterialTheme.typography.bodySmall,
                            color = tokens.ink2,
                        )
                        OutlinedButton(
                            onClick = {
                                poolEvicted = false
                                manualMountRequested = true
                            },
                            shape = RoundedCornerShape(10.dp),
                        ) {
                            Icon(
                                imageVector = Lucide.Play,
                                contentDescription = null,
                                modifier = Modifier.size(14.dp),
                            )
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(text = "打开交互", style = MaterialTheme.typography.labelMedium)
                        }
                    }
                }
                else -> {
                    val activeHost = hostInstance!!
                    // Keep inline slot height stable while expanded in fullscreen so list never jumps.
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(measuredHeightDp.dp)
                            .clip(RoundedCornerShape(10.dp)),
                    ) {
                        if (!isExpanded) {
                            AndroidView(
                                modifier = Modifier.fillMaxSize(),
                                factory = { ctx ->
                                    FrameLayout(ctx).also { container ->
                                        activeHost.attachTo(container)
                                    }
                                },
                                update = { container ->
                                    if (!isExpanded) {
                                        activeHost.attachTo(container)
                                    }
                                },
                            )
                        }
                    }
                }
            }

            // Native confirmation banner for `ui/message` (never auto-sends without explicit user tap)
            if (!isExpanded) {
                pendingConfirmation?.let { pending ->
                    LiveMessageConfirmationBanner(
                        pending = pending,
                        onConfirm = {
                            val receipt = GenUiEventReceipt(
                                v = GenUiNativeContract.PROTOCOL_VERSION,
                                eventId = GenUiDraftStore.newEventId(),
                                surfaceId = snapshot.surfaceId,
                                revision = snapshot.revision,
                                sourceMessageId = snapshot.sourceMessageId,
                                action = "ask",
                                values = pending.stagedModelContext,
                            )
                            val accepted = if (eventSubmitter != null) {
                                eventSubmitter(pending.text, receipt.toJsonString())
                            } else {
                                onFallbackAction(pending.text)
                                true
                            }
                            if (accepted) {
                                pendingConfirmation = null
                            }
                        },
                        onCancel = { pendingConfirmation = null },
                    )
                }
            }
        }
    }

    // Fullscreen modal reusing the EXACT same WebView host instance (68f311d8) without reload.
    if (isExpanded && hostInstance != null) {
        val activeHost = hostInstance!!
        Dialog(
            onDismissRequest = { isExpanded = false },
            properties = DialogProperties(usePlatformDefaultWidth = false),
        ) {
            Surface(
                modifier = Modifier.fillMaxSize(),
                color = tokens.bg,
                contentColor = tokens.ink,
            ) {
                Column(modifier = Modifier.fillMaxSize()) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 14.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = "交互模拟",
                            style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                            modifier = Modifier.weight(1f),
                        )
                        IconButton(onClick = { isExpanded = false }) {
                            Icon(
                                imageVector = Lucide.Minimize2,
                                contentDescription = "退出全屏",
                            )
                        }
                    }
                    Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
                        AndroidView(
                            modifier = Modifier.fillMaxSize(),
                            factory = { ctx ->
                                FrameLayout(ctx).also { container ->
                                    activeHost.attachTo(container)
                                }
                            },
                            update = { container ->
                                activeHost.attachTo(container)
                            },
                        )
                    }
                    pendingConfirmation?.let { pending ->
                        Box(modifier = Modifier.padding(12.dp)) {
                            LiveMessageConfirmationBanner(
                                pending = pending,
                                onConfirm = {
                                    val receipt = GenUiEventReceipt(
                                        v = GenUiNativeContract.PROTOCOL_VERSION,
                                        eventId = GenUiDraftStore.newEventId(),
                                        surfaceId = snapshot.surfaceId,
                                        revision = snapshot.revision,
                                        sourceMessageId = snapshot.sourceMessageId,
                                        action = "ask",
                                        values = pending.stagedModelContext,
                                    )
                                    val accepted = if (eventSubmitter != null) {
                                        eventSubmitter(pending.text, receipt.toJsonString())
                                    } else {
                                        onFallbackAction(pending.text)
                                        true
                                    }
                                    if (accepted) {
                                        pendingConfirmation = null
                                    }
                                },
                                onCancel = { pendingConfirmation = null },
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun LiveMessageConfirmationBanner(
    pending: GenUiMcpPendingMessageConfirmation,
    onConfirm: () -> Unit,
    onCancel: () -> Unit,
) {
    val tokens = LocalAmberTokens.current
    val chatTheme = LocalChatTheme.current
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(12.dp),
        color = tokens.surface2,
        border = BorderStroke(1.dp, chatTheme.accent.copy(alpha = 0.45f)),
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = "确认发送以下内容到对话？",
                style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                color = tokens.ink,
            )
            Text(
                text = pending.text,
                style = MaterialTheme.typography.bodySmall,
                color = tokens.ink2,
                maxLines = 4,
                overflow = TextOverflow.Ellipsis,
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
            ) {
                OutlinedButton(onClick = onCancel, shape = RoundedCornerShape(8.dp)) {
                    Text(text = "取消", style = MaterialTheme.typography.labelMedium)
                }
                Button(
                    onClick = onConfirm,
                    shape = RoundedCornerShape(8.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = chatTheme.accent,
                        contentColor = Color.White,
                    ),
                ) {
                    Text(text = "确认发送", style = MaterialTheme.typography.labelMedium)
                }
            }
        }
    }
}
