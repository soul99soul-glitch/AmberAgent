package app.amber.feature.ui.components.ui

import android.content.Context
import android.content.Intent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.VectorConverter
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.animation.core.AnimationVector2D
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.zIndex
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import app.amber.feature.macgateway.GatewayEndpointRole
import coil3.compose.rememberAsyncImagePainter
import com.dokar.sonner.ToastType
import com.jvziyaoyao.scale.image.pager.ImagePager
import com.jvziyaoyao.scale.zoomable.pager.rememberZoomablePagerState
import kotlinx.coroutines.delay
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import androidx.core.content.FileProvider
import androidx.core.net.toUri
import app.amber.feature.macgateway.MacGatewayRepository
import app.amber.feature.macgateway.RelayContract
import app.amber.feature.macgateway.RelayItemCreateRequest
import app.amber.feature.tools.SafeMediaSourceResolver
import app.amber.feature.tools.VirtualScreenRemoteBridge
import app.amber.feature.tools.cacheResolvedFileForSharing
import com.composables.icons.lucide.Lucide
import com.composables.icons.lucide.Download
import com.composables.icons.lucide.Send
import com.composables.icons.lucide.Share2
import java.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import app.amber.agent.R
import app.amber.core.files.FilesManager
import app.amber.feature.ui.context.LocalToaster
import org.koin.compose.koinInject
import java.io.File
import kotlin.math.abs

/**
 * Full-screen zoomable image viewer with:
 *  - Enter/exit scale + fade animation (matches Instagram/Twitter style "pop").
 *  - Swipe-down (or up) to dismiss: the image follows the finger vertically, the
 *    backdrop darkens-to-transparent as you drag farther, and crossing a
 *    threshold (a third of the screen) commits dismiss; otherwise the image
 *    springs back.
 *  - Horizontal swipe / pinch-zoom still goes to the underlying [ImagePager] so
 *    paging between multiple images and zoom-to-inspect remain untouched.
 *
 * The vertical-drag detection runs BEFORE the pager's gesture, so once we decide
 * a gesture is "vertical-dominant" we consume the events and the pager sees
 * nothing. If the first move is horizontal-dominant we bail out of detection
 * for that gesture and the pager handles it as usual.
 */
@Composable
fun ImagePreviewDialog(
    images: List<String>,
    initialPage: Int = 0,
    onDismissRequest: () -> Unit,
) {
    val context = LocalContext.current
    val filesManager: FilesManager = koinInject()
    val macGatewayRepository: MacGatewayRepository = koinInject()
    val cloudGatewayState by macGatewayRepository.slot(GatewayEndpointRole.CLOUD).state.collectAsStateWithLifecycle()
    val macGatewayState by macGatewayRepository.slot(GatewayEndpointRole.MAC).state.collectAsStateWithLifecycle()
    val relaySlot = remember(cloudGatewayState.connection, macGatewayState.connection) {
        macGatewayRepository.preferredRelaySlot()
    }
    val relayGeneration = if (relaySlot === macGatewayRepository.slot(GatewayEndpointRole.CLOUD)) {
        cloudGatewayState.generation
    } else {
        macGatewayState.generation
    }
    var sendingToDevices by remember { mutableStateOf(false) }
    val state = rememberZoomablePagerState(initialPage) { images.size }
    val toaster = LocalToaster.current
    val savingMessage = stringResource(R.string.generated_image_saving)
    val savedMessage = stringResource(R.string.generated_image_saved)
    val lifecycleOwner = LocalLifecycleOwner.current
    val density = LocalDensity.current
    val scope = rememberCoroutineScope()

    // Visible drives AnimatedVisibility's enter/exit. Set to true on first
    // composition so the dialog animates in; flipped to false to play the
    // exit animation before we actually invoke onDismissRequest.
    var visible by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { visible = true }

    val translate = remember { Animatable(Offset.Zero, Offset.VectorConverter) }

    suspend fun animatedDismiss(directionY: Float) {
        // Continue the user's fling outward, then trigger the real dismiss.
        // 1200dp is enough to clear any phone height.
        val targetY = if (directionY >= 0f) 1200f else -1200f
        translate.animateTo(
            targetValue = Offset(translate.value.x, with(density) { targetY.dp.toPx() }),
            animationSpec = tween(durationMillis = 220),
        )
        // Play AnimatedVisibility's exit (fade + scale down), THEN tell the caller
        // to remove the dialog. If we call onDismissRequest immediately the parent
        // composable yanks the Dialog off the tree before the exit anim runs and
        // the user sees an abrupt vanish (reviewer flag M2).
        visible = false
        delay(220)
        onDismissRequest()
    }

    suspend fun springBack() {
        translate.animateTo(
            targetValue = Offset.Zero,
            animationSpec = tween(durationMillis = 200),
        )
    }

    Dialog(
        onDismissRequest = {
            // Compose Dialog dismissal (back press, scrim tap) — play exit anim
            // first so the image fades + scales out instead of vanishing instantly.
            // Have to defer the actual onDismissRequest by the exit anim duration
            // (same reasoning as animatedDismiss above).
            scope.launch {
                visible = false
                delay(220)
                onDismissRequest()
            }
        },
        properties = DialogProperties(
            dismissOnClickOutside = false,
            usePlatformDefaultWidth = false,
        ),
    ) {
        // Dismiss threshold scales with screen density; 25% of typical phone height.
        val dismissPx = with(density) { 200.dp.toPx() }

        Box(
            modifier = Modifier
                .fillMaxSize()
                .drawBehind {
                    // Backdrop fades as the image is dragged — same trick Twitter / IG use.
                    val dragMagnitude = abs(translate.value.y)
                    val backdropAlpha = (1f - (dragMagnitude / (dismissPx * 1.6f))).coerceIn(0f, 1f)
                    drawRect(Color.Black.copy(alpha = backdropAlpha))
                }
                .pointerInput(images) {
                    // Custom vertical-dominant gesture detector. We have to share
                    // the touch stream with the pager's horizontal-swipe + pinch-
                    // zoom, so we use awaitEachGesture and only consume events
                    // once the gesture is clearly "more vertical than horizontal".
                    val slopPx = with(density) { 12.dp.toPx() }
                    awaitEachGesture {
                        awaitFirstDown(requireUnconsumed = false)
                        var totalDx = 0f
                        var totalDy = 0f
                        var verticalDominant = false
                        var horizontalDominant = false
                        while (true) {
                            val event = awaitPointerEvent()
                            val change = event.changes.firstOrNull() ?: break
                            if (!change.pressed) break
                            // Multi-touch (pinch zoom) → bail out and let pager handle.
                            // Critical: clear verticalDominant so the post-loop branch
                            // doesn't fire animatedDismiss/springBack when the user was
                            // legitimately starting a pinch mid-drag (reviewer M4).
                            if (event.changes.size > 1) {
                                verticalDominant = false
                                horizontalDominant = false
                                // Snap any partial drag offset back so the image
                                // doesn't sit displaced when zoom kicks in.
                                if (translate.value.y != 0f) {
                                    scope.launch { springBack() }
                                }
                                break
                            }
                            val delta = change.positionChange()
                            totalDx += delta.x
                            totalDy += delta.y
                            if (!verticalDominant && !horizontalDominant) {
                                if (abs(totalDy) > slopPx && abs(totalDy) > abs(totalDx) * 1.2f) {
                                    verticalDominant = true
                                } else if (abs(totalDx) > slopPx) {
                                    horizontalDominant = true
                                    break // let pager have the horizontal swipe
                                }
                            }
                            if (verticalDominant) {
                                scope.launch {
                                    translate.snapTo(
                                        Offset(translate.value.x, translate.value.y + delta.y),
                                    )
                                }
                                change.consume()
                            }
                        }
                        if (verticalDominant) {
                            val finalDy = translate.value.y
                            scope.launch {
                                if (abs(finalDy) > dismissPx) {
                                    animatedDismiss(finalDy)
                                } else {
                                    springBack()
                                }
                            }
                        }
                    }
                },
        ) {
            AnimatedVisibility(
                visible = visible,
                enter = scaleIn(
                    initialScale = 0.88f,
                    animationSpec = tween(220),
                ) + fadeIn(tween(220)),
                exit = scaleOut(
                    targetScale = 0.88f,
                    animationSpec = tween(180),
                ) + fadeOut(tween(180)),
            ) {
                Box(modifier = Modifier.fillMaxSize()) {
                    // Only the image follows the vertical drag — the download
                    // button below sits in the same AnimatedVisibility scope
                    // (so it fades in/out with the dialog) but lives outside
                    // this graphicsLayer Box, so it stays pinned to the
                    // bottom edge of the screen instead of sliding away with
                    // the photo.
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .graphicsLayer {
                                translationY = translate.value.y
                                // Subtle scale-down as the user drags (peaks
                                // at ~0.85 near the dismiss threshold).
                                val pulledFraction =
                                    (abs(translate.value.y) / (dismissPx * 1.5f)).coerceIn(0f, 1f)
                                val s = 1f - pulledFraction * 0.15f
                                scaleX = s
                                scaleY = s
                            },
                    ) {
                        ImagePager(
                            modifier = Modifier.fillMaxSize(),
                            pagerState = state,
                            imageLoader = { index ->
                                val painter = rememberAsyncImagePainter(images[index])
                                return@ImagePager Pair(painter, painter.intrinsicSize)
                            },
                        )
                    }

                    Surface(
                        modifier = Modifier
                            .align(Alignment.BottomCenter)
                            .navigationBarsPadding()
                            .zIndex(1f)
                            .padding(bottom = 16.dp),
                        shape = CircleShape,
                        color = Color.Black.copy(alpha = 0.56f),
                        border = BorderStroke(0.75.dp, Color.White.copy(alpha = 0.16f)),
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            IconButton(
                                onClick = {
                                    lifecycleOwner.lifecycleScope.launch {
                                        runCatching {
                                            toaster.show(savingMessage)
                                            val imgUrl = images[state.currentPage]
                                            val saved = filesManager.saveMessageImage(context, imgUrl)
                                            toaster.show(
                                                message = if (saved) savedMessage else context.getString(R.string.mermaid_export_failed),
                                                type = if (saved) ToastType.Success else ToastType.Error,
                                            )
                                        }.onFailure {
                                            it.printStackTrace()
                                            toaster.show(
                                                message = it.toString(),
                                                type = ToastType.Error,
                                            )
                                        }
                                    }
                                },
                            ) {
                                Icon(
                                    imageVector = Lucide.Download,
                                    contentDescription = stringResource(R.string.generated_image_save_to_gallery),
                                    tint = Color.White,
                                    modifier = Modifier.size(20.dp),
                                )
                            }
                            IconButton(
                                onClick = {
                                    val imageUrl = images[state.currentPage]
                                    lifecycleOwner.lifecycleScope.launch {
                                        runCatching {
                                            sharePreviewImage(context, imageUrl)
                                        }.onFailure {
                                            if (it is CancellationException) throw it
                                            toaster.show(
                                                message = it.message ?: it.toString(),
                                                type = ToastType.Error,
                                            )
                                        }
                                    }
                                },
                            ) {
                                Icon(
                                    imageVector = Lucide.Share2,
                                    contentDescription = stringResource(R.string.share),
                                    tint = Color.White,
                                    modifier = Modifier.size(20.dp),
                                )
                            }
                            if (relaySlot != null) {
                                IconButton(
                                    enabled = !sendingToDevices,
                                    onClick = {
                                        val imageUrl = images[state.currentPage]
                                        sendingToDevices = true
                                        lifecycleOwner.lifecycleScope.launch {
                                            try {
                                                toaster.show("正在发到其他设备…")
                                                sendPreviewImageToOtherDevice(context, imageUrl, relaySlot, relayGeneration)
                                                toaster.show("已发送到其他设备", type = ToastType.Success)
                                            } catch (cancelled: CancellationException) {
                                                throw cancelled
                                            } catch (_: Exception) {
                                                toaster.show("图片发送失败，请重试", type = ToastType.Error)
                                            } finally {
                                                sendingToDevices = false
                                            }
                                        }
                                    },
                                ) {
                                    Icon(
                                        imageVector = Lucide.Send,
                                        contentDescription = "发到已配对设备",
                                        tint = Color.White,
                                        modifier = Modifier.size(20.dp),
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

internal suspend fun sharePreviewImage(context: Context, rawUrl: String) {
    val trimmed = rawUrl.trim()
    val authority = "${context.packageName}.fileprovider"
    val (shareUri, mime) = when {
        trimmed.startsWith("file:") || trimmed.startsWith("/") -> {
            val file = if (trimmed.startsWith("/")) File(trimmed) else SafeMediaSourceResolver.parseFileUri(trimmed)
            require(file?.isFile == true) { "Image file is no longer available" }
            val uri = try {
                FileProvider.getUriForFile(context, authority, file)
            } catch (_: IllegalArgumentException) {
                // Virtual-screen frames are stored under no_backup, outside FileProvider's roots.
                val source = SafeMediaSourceResolver(context, workspaceManager = null).resolve(trimmed)
                require(source.isImage) { "Unsupported image file" }
                val cached = cacheResolvedFileForSharing(context, source)
                FileProvider.getUriForFile(context, authority, cached)
            }
            uri to (context.contentResolver.getType(uri)?.takeIf { it.startsWith("image/") } ?: "image/*")
        }
        trimmed.startsWith("content://") -> {
            val uri = trimmed.toUri()
            uri to (context.contentResolver.getType(uri) ?: "image/*")
        }
        else -> {
            val textIntent = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_TEXT, trimmed)
            }
            val chooser = Intent.createChooser(textIntent, context.getString(R.string.share))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(chooser)
            return
        }
    }
    val intent = Intent(Intent.ACTION_SEND).apply {
        type = mime
        putExtra(Intent.EXTRA_STREAM, shareUri)
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
    val chooser = Intent.createChooser(intent, context.getString(R.string.share))
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    context.startActivity(chooser)
}

internal suspend fun sendPreviewImageToOtherDevice(
    context: Context,
    rawUrl: String,
    gateway: MacGatewayRepository,
    expectedGeneration: Long,
) = withContext(Dispatchers.IO) {
    val trimmed = rawUrl.trim()
    val inferredConversationId = inferChatMediaConversationId(context, trimmed)
    val resolver = SafeMediaSourceResolver(context, workspaceManager = null)
    val resolved = resolver.resolve(trimmed, conversationId = inferredConversationId)
    require(resolved.isImage) { "仅支持发送图片到其他设备" }
    val overLimit = (resolved.sizeBytes ?: 0L) > RelayContract.MAX_DECODED_BYTES
    val bytes = if (overLimit) {
        val raw = resolved.readBytesCapped(32 * 1024 * 1024)
        VirtualScreenRemoteBridge.encodeScaledJpeg(raw, maxEdgePx = 2048, quality = 84)?.first
            ?: error("图片过大且压缩后仍超过 8 MB 限制")
    } else {
        resolved.readBytesCapped(RelayContract.MAX_DECODED_BYTES)
    }
    require(bytes.size <= RelayContract.MAX_DECODED_BYTES) { "图片超过 8 MB 大小限制" }
    gateway.createRelayItem(
        RelayItemCreateRequest(
            kind = RelayContract.KIND_IMAGE,
            mimeType = if (overLimit) "image/jpeg" else resolved.mimeType,
            filename = if (overLimit) resolved.displayName.substringBeforeLast('.') + ".jpg" else resolved.displayName,
            dataBase64 = Base64.getEncoder().encodeToString(bytes),
        ),
        expectedGeneration = expectedGeneration,
    )
}

private val PREVIEW_CONV_ID_REGEX = Regex("^[A-Za-z0-9_-]{8,64}$")

private fun inferChatMediaConversationId(context: Context, rawUrl: String): String? {
    val file = when {
        rawUrl.startsWith("file:", ignoreCase = true) -> SafeMediaSourceResolver.parseFileUri(rawUrl)
        rawUrl.startsWith("/") -> File(rawUrl)
        else -> null
    } ?: return null
    val canonical = runCatching { file.canonicalFile }.getOrNull() ?: return null
    val filesRoot = runCatching { context.filesDir.canonicalFile }.getOrNull() ?: return null
    for (dirName in listOf("chat_images", "chat_media")) {
        val base = File(filesRoot, dirName)
        val prefix = base.path.trimEnd(File.separatorChar) + File.separatorChar
        if (canonical.path.startsWith(prefix)) {
            val firstSegment = canonical.path.removePrefix(prefix).substringBefore(File.separatorChar)
            if (PREVIEW_CONV_ID_REGEX.matches(firstSegment)) return firstSegment
        }
    }
    return null
}

// `Offset.VectorConverter` comes from androidx.compose.animation.core; the
// import above gives us the stdlib extension property directly, no need to
// hand-roll a TwoWayConverter here.
