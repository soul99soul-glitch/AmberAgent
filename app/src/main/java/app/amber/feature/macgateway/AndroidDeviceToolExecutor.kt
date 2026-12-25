package app.amber.feature.macgateway

import android.Manifest
import android.app.KeyguardManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ContentUris
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager
import android.provider.MediaStore
import android.provider.Settings
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ProcessLifecycleOwner
import app.amber.core.automation.AmberAccessibilityService
import app.amber.core.automation.display.VirtualDisplayRunRegistry
import app.amber.feature.tools.MediaSourceKind
import app.amber.feature.tools.SafeMediaSourceResolver
import app.amber.feature.tools.VirtualScreenRecordingData
import app.amber.feature.tools.VirtualScreenRemoteBridge
import app.amber.feature.tools.VirtualScreenRemoteResult
import app.amber.feature.tools.VirtualScreenScreenshotData
import java.util.Base64
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put

/**
 * Local provider contract so [AndroidDeviceToolExecutor] can be unit-tested on JVM without Robolectric
 * while binding directly to real Android system services in production.
 */
interface AndroidDeviceToolDelegate {
    suspend fun readDeviceStatus(isForeground: Boolean): JsonObject
    suspend fun readClipboard(isForeground: Boolean, maxChars: Int): DeviceToolExecutionOutcome
    suspend fun writeClipboard(text: String): DeviceToolExecutionOutcome
    suspend fun searchMedia(
        type: String,
        query: String,
        limit: Int,
        screenshotsOnly: Boolean,
    ): DeviceToolExecutionOutcome
    suspend fun readMedia(
        path: String,
        maxEdgePx: Int,
        uploadToRelay: Boolean,
        relayUploader: (suspend (RelayItemCreateRequest) -> RelayItemMeta)?,
    ): DeviceToolExecutionOutcome
    suspend fun virtualScreenScreenshot(
        runId: String?,
        displayId: Int?,
        maxEdgePx: Int,
        timeoutMs: Long,
        relayUploader: (suspend (RelayItemCreateRequest) -> RelayItemMeta)?,
    ): DeviceToolExecutionOutcome
    suspend fun virtualScreenRecord(
        runId: String?,
        displayId: Int?,
        seconds: Int,
        timeoutMs: Long,
        relayUploader: (suspend (RelayItemCreateRequest) -> RelayItemMeta)?,
    ): DeviceToolExecutionOutcome = DeviceToolExecutionOutcome(
        DeviceToolContract.STATUS_UNSUPPORTED,
        buildJsonObject { put("error", "screen_record_unavailable") },
    )
    suspend fun virtualScreenRun(
        args: JsonObject,
        timeoutMs: Long,
        relayUploader: (suspend (RelayItemCreateRequest) -> RelayItemMeta)?,
    ): DeviceToolExecutionOutcome
    suspend fun wakeDevice(
        bringToForeground: Boolean,
        isForeground: Boolean,
    ): DeviceToolExecutionOutcome = DeviceToolExecutionOutcome(
        DeviceToolContract.STATUS_UNSUPPORTED,
        buildJsonObject { put("error", "device_wake_unavailable") },
    )
    suspend fun closeRemoteVirtualScreen() = Unit
}

data class DeviceToolExecutionOutcome(
    val status: String,
    val result: JsonElement,
    val capturedScreenshotBytes: ByteArray? = null,
    val capturedScreenshotFilename: String = "virtual-screen.jpg",
)

/**
 * Executes inbound `DeviceToolMailbox` calls on Android with strict local consent enforcement,
 * safe media allow-list resolution, graceful background/lockscreen handling, and hard <= 64 KB
 * result payload capping (uploading large images via `/v2/relay/items` to return `relayId`).
 */
class AndroidDeviceToolExecutor(
    private val consentProvider: () -> DeviceToolConsentState,
    private val delegate: AndroidDeviceToolDelegate,
    private val isForegroundProvider: () -> Boolean = { true },
    private val deviceNameProvider: () -> String? = { null },
    private val nowMs: () -> Long = { System.currentTimeMillis() },
    private val peerDirectInfoProvider: () -> PeerDirectInfo? = { null },
    private val blockRecords: suspend () -> List<app.amber.feature.recipe.RecipeRecord> = { emptyList() },
    private val blockJsEnabled: suspend () -> Boolean = { false },
) {
    fun buildCapabilitiesRequest(appVersion: String): DeviceCapabilitiesRequest {
        val consent = consentProvider()
        val announced = consent.announcedTools()
        return DeviceCapabilitiesRequest(
            protocol = DeviceToolContract.PROTOCOL_VERSION,
            appVersion = appVersion.trim().ifEmpty { "1.0" },
            platform = DeviceToolContract.PLATFORM_ANDROID,
            deviceName = AndroidDeviceNameResolver.normalize(deviceNameProvider()),
            tools = announced,
            consent = consent.toConsentMap(),
            toolSpecs = buildToolSpecsFor(announced).takeIf { it.isNotEmpty() },
            peerDirect = peerDirectInfoProvider()?.takeIf { it.isValidV1() },
        )
    }

    suspend fun execute(
        item: DeviceCallPollItem,
        relayUploader: (suspend (RelayItemCreateRequest) -> RelayItemMeta)? = null,
    ): DeviceCallResultRequest = executeWithArtifact(item, relayUploader).result

    /**
     * Executes [item] and retains the raw JPEG screenshot bytes and `runId` alongside the bounded
     * JSON result so Peer Direct (binary `transfer.init`) and Cloud (targeted relay) share the
     * exact same captured frame without re-running the tool (Contract §4.2 & §5.2).
     */
    suspend fun executeWithArtifact(
        item: DeviceCallPollItem,
        relayUploader: (suspend (RelayItemCreateRequest) -> RelayItemMeta)? = null,
    ): ExecutedToolWithArtifact {
        currentCoroutineContext().ensureActive()
        val startedAt = nowMs()
        val tool = item.tool.trim()
        val consentKey = DeviceToolContract.consentKeyForTool(tool)
            ?: return ExecutedToolWithArtifact(failure(DeviceToolContract.STATUS_UNSUPPORTED, "unsupported_tool", startedAt))
        if (!consentProvider().isAllowed(consentKey)) return ExecutedToolWithArtifact(denied(startedAt))

        val remaining = if (item.deadlineAt > 0L) item.deadlineAt - startedAt else 30_000L
        if (remaining <= 0L) return ExecutedToolWithArtifact(failure(DeviceToolContract.STATUS_ERROR, "call_expired", startedAt))
        val budget = (remaining - minOf(remaining / 4, 1_500L)).coerceAtMost(45_000L)
        val authorizedUploader: (suspend (RelayItemCreateRequest) -> RelayItemMeta)? = relayUploader?.let { upload ->
            { request ->
                if (!consentProvider().isAllowed(consentKey)) throw SecurityException()
                val isScreenImage = request.kind == RelayContract.KIND_IMAGE && when (tool) {
                    DeviceToolContract.TOOL_SCREEN_SNAPSHOT, DeviceToolContract.TOOL_VIRTUAL_SCREEN_SCREENSHOT,
                    DeviceToolContract.TOOL_VIRTUAL_SCREEN_RUN, DeviceToolContract.TOOL_SCREEN_RECORD -> true
                    else -> false
                }
                upload(if (isScreenImage) request.copy(filename = RelayContract.TOOL_SCREEN_FILENAME) else request)
            }
        }
        val outcome = try {
            withTimeoutOrNull(budget) {
                if (!consentProvider().isAllowed(consentKey)) throw SecurityException()
                when (tool) {
                    DeviceToolContract.TOOL_BLOCK_RUN -> executeBlock(item, blockRecords, blockJsEnabled) {
                        consentProvider().isAllowed(consentKey) && (item.deadlineAt <= 0L || nowMs() < item.deadlineAt)
                    }
                    DeviceToolContract.TOOL_DEVICE_STATUS -> {
                        val statusJson = delegate.readDeviceStatus(isForegroundProvider())
                        val keyguardSecure = statusJson.flag("keyguardSecure") ?: false
                        val deviceLocked = statusJson.flag("deviceLocked") ?: false
                        val canRemoteWake = consentProvider().isAllowed(DeviceToolContract.CONSENT_REMOTE_WAKE) &&
                            !keyguardSecure && !deviceLocked
                        DeviceToolExecutionOutcome(
                            DeviceToolContract.STATUS_OK,
                            JsonObject(
                                statusJson + mapOf(
                                    "keyguardSecure" to JsonPrimitive(keyguardSecure),
                                    "canRemoteWake" to JsonPrimitive(canRemoteWake),
                                ),
                            ),
                        )
                    }
                    DeviceToolContract.TOOL_DEVICE_WAKE -> {
                        val isForeground = isForegroundProvider()
                        val statusJson = delegate.readDeviceStatus(isForeground)
                        val keyguardSecure = statusJson.flag("keyguardSecure") ?: false
                        val deviceLocked = statusJson.flag("deviceLocked") ?: false
                        if (keyguardSecure || deviceLocked) {
                            secureLockNotSupportedOutcome(
                                keyguardSecure = keyguardSecure,
                                deviceLocked = deviceLocked,
                            )
                        } else {
                            val bringToForeground = item.args.flag("bringToForeground")
                                ?: item.args.flag("bring_to_foreground")
                                ?: true
                            delegate.wakeDevice(
                                bringToForeground = bringToForeground,
                                isForeground = isForeground,
                            )
                        }
                    }
                    DeviceToolContract.TOOL_CLIPBOARD_READ ->
                        delegate.readClipboard(isForegroundProvider(), (item.args.int("maxChars") ?: 4_000).coerceIn(1, 16_000))
                    DeviceToolContract.TOOL_CLIPBOARD_WRITE -> {
                        val text = item.args.string("text")
                        when {
                            text.isNullOrEmpty() -> errorOutcome("missing_text")
                            text.length > 16_000 -> errorOutcome("clipboard_text_too_large")
                            else -> delegate.writeClipboard(text)
                        }
                    }
                    DeviceToolContract.TOOL_MEDIA_SEARCH, DeviceToolContract.TOOL_MEDIA_LATEST -> {
                        val latest = tool == DeviceToolContract.TOOL_MEDIA_LATEST
                        val type = when ((item.args.string("mediaType") ?: item.args.string("type"))?.lowercase()) {
                            "video" -> "video"
                            "audio" -> "audio"
                            "all" -> "all"
                            null -> if (latest) "images" else "all"
                            else -> "images"
                        }
                        val limit = (item.args.int("limit") ?: if (latest) 3 else 10).coerceIn(1, if (latest) 10 else 20)
                        val query = if (latest) "" else item.args.string("query").orEmpty().trim().take(200)
                        val screenshotsOnly = item.args.flag("screenshotsOnly") ?: item.args.flag("screenshots_only") ?: false
                        val found = delegate.searchMedia(type, query, limit, screenshotsOnly)
                        if (latest && found.status == DeviceToolContract.STATUS_OK) {
                            enrichLatestMedia(
                                found,
                                includeThumbnail = item.args.flag("includeThumbnail") == true,
                                relayUploader = authorizedUploader.takeIf { item.args.flag("uploadToRelay") == true },
                            )
                        } else {
                            found
                        }
                    }
                    DeviceToolContract.TOOL_MEDIA_READ -> {
                        val path = (item.args.string("mediaId") ?: item.args.string("uri") ?:
                            item.args.string("id") ?: item.args.string("path"))?.trim()
                        if (path.isNullOrBlank()) {
                            errorOutcome("missing_path")
                        } else {
                            val maxEdge = (item.args.int("maxEdgePx") ?: item.args.int("max_edge_px") ?: 1280).coerceIn(128, 2048)
                            val upload = item.args.flag("uploadToRelay") ?: item.args.flag("upload_to_relay") ?: true
                            delegate.readMedia(path, maxEdge, upload, authorizedUploader)
                        }
                    }
                    DeviceToolContract.TOOL_VIRTUAL_SCREEN_SCREENSHOT,
                    DeviceToolContract.TOOL_SCREEN_SNAPSHOT -> {
                        val recipient = item.args.string("targetDeviceId")?.takeIf { it.isNotBlank() }
                        val upload = item.args.flag("uploadToRelay") ?: item.args.flag("upload_to_relay") ?: true
                        // Only the unified endpoint sends a requester-bound relay destination.
                        val screenshotRelayUploader: (suspend (RelayItemCreateRequest) -> RelayItemMeta)? =
                            if (tool == DeviceToolContract.TOOL_SCREEN_SNAPSHOT && upload && recipient != null && authorizedUploader != null) {
                                { request -> authorizedUploader(request.copy(targetDeviceId = recipient)) }
                            } else null
                        delegate.virtualScreenScreenshot(
                            runId = (item.args.string("runId") ?: item.args.string("run_id"))?.trim(),
                            displayId = item.args.int("displayId"),
                            maxEdgePx = (item.args.int("maxEdgePx") ?: 1280).coerceIn(256, 2048),
                            timeoutMs = budget,
                            relayUploader = screenshotRelayUploader,
                        )
                    }
                    DeviceToolContract.TOOL_SCREEN_RECORD -> {
                        val seconds = item.args.int("seconds") ?: DeviceToolContract.DEFAULT_SCREEN_RECORD_SECONDS
                        if (seconds !in DeviceToolContract.MIN_SCREEN_RECORD_SECONDS..DeviceToolContract.MAX_SCREEN_RECORD_SECONDS) {
                            return@withTimeoutOrNull errorOutcome("invalid_recording_duration")
                        }
                        val recipient = item.args.string("targetDeviceId")?.takeIf { it.isNotBlank() }
                            ?: return@withTimeoutOrNull errorOutcome("recording_destination_missing")
                        val uploader = authorizedUploader ?: return@withTimeoutOrNull errorOutcome("relay_uploader_unavailable")
                        delegate.virtualScreenRecord(
                            runId = (item.args.string("runId") ?: item.args.string("run_id"))?.trim(),
                            displayId = item.args.int("displayId"),
                            seconds = seconds,
                            timeoutMs = budget,
                            relayUploader = { request -> uploader(request.copy(targetDeviceId = recipient)) },
                        )
                    }
                    DeviceToolContract.TOOL_VIRTUAL_SCREEN_RUN -> {
                        val timeout = item.args.int("timeoutSeconds")?.coerceIn(5, 60)?.times(1_000L) ?: budget
                        // This mailbox tool has no authenticated relay destination. Keep result images inline.
                        delegate.virtualScreenRun(item.args, minOf(budget, timeout), relayUploader = null)
                    }
                    else -> errorOutcome("unsupported_tool")
                }
            } ?: run {
                if (tool == DeviceToolContract.TOOL_VIRTUAL_SCREEN_RUN) delegate.closeRemoteVirtualScreen()
                errorOutcome("call_timeout")
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (auth: MacGatewayException.Unauthorized) {
            throw auth
        } catch (_: SecurityException) {
            DeviceToolExecutionOutcome(DeviceToolContract.STATUS_DENIED, buildJsonObject { put("error", "access_denied") })
        } catch (_: IllegalArgumentException) {
            errorOutcome("invalid_arguments_or_media")
        } catch (_: Exception) {
            errorOutcome("tool_execution_failed")
        }
        // A direct screenshot has a binary carrier even if its optional inline thumbnail was too large.
        val status = if (item.invocationId != null && outcome.capturedScreenshotBytes != null &&
            outcome.status == DeviceToolContract.STATUS_ERROR &&
            (outcome.result as? JsonObject)?.get("reason") == JsonPrimitive("image_transfer_unavailable")
        ) DeviceToolContract.STATUS_OK else outcome.status
        val finalized = recheckConsent(item, finalizeResult(status, outcome.result, startedAt))
        val resultObj = finalized.result as? JsonObject
        val runId = (resultObj?.get("runId") as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
            ?: ((resultObj?.get("screenshot") as? JsonObject)?.get("runId") as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
        val allowed = finalized.status == DeviceToolContract.STATUS_OK
        return ExecutedToolWithArtifact(
            result = finalized,
            screenshotBytes = if (allowed) outcome.capturedScreenshotBytes else null,
            screenshotFilename = outcome.capturedScreenshotFilename,
            runId = runId,
        )
    }

    private suspend fun enrichLatestMedia(
        found: DeviceToolExecutionOutcome,
        includeThumbnail: Boolean,
        relayUploader: (suspend (RelayItemCreateRequest) -> RelayItemMeta)?,
    ): DeviceToolExecutionOutcome {
        if (!includeThumbnail && relayUploader == null) return found
        val result = found.result as? JsonObject ?: return found
        val items = result["items"] as? JsonArray ?: return found
        var inlineBudget = 36 * 1024
        val enriched = items.map { value ->
            val item = value as? JsonObject ?: return@map value
            val uri = item.string("uri") ?: return@map value
            if (relayUploader == null && item.string("type") != "image") return@map value
            val media = try {
                delegate.readMedia(uri, 384, relayUploader != null, relayUploader)
            } catch (_: IllegalArgumentException) {
                return@map value
            }
            val details = media.result as? JsonObject ?: return@map value
            val thumbnail = details.string("thumbnailBase64")
            buildJsonObject {
                item.forEach { (key, entry) -> put(key, entry) }
                for (key in listOf("relayId", "relayExpiresAtMs")) {
                    details[key]?.let { put(key, it) }
                }
                if (includeThumbnail && thumbnail != null && thumbnail.length <= inlineBudget) {
                    inlineBudget -= thumbnail.length
                    for (key in listOf("thumbnailBase64", "thumbnailWidth", "thumbnailHeight", "thumbnailMimeType")) {
                        details[key]?.let { put(key, it) }
                    }
                }
            }
        }
        return found.copy(result = JsonObject(result + ("items" to JsonArray(enriched))))
    }

    suspend fun closeRemoteVirtualScreen() = delegate.closeRemoteVirtualScreen()

    fun virtualScreenBusy(item: DeviceCallPollItem): DeviceCallResultRequest = recheckConsent(
        item,
        DeviceCallResultRequest(DeviceToolContract.STATUS_ERROR, buildJsonObject { put("reason", "device_busy") }, 0L),
    )

    fun recheckConsent(item: DeviceCallPollItem, result: DeviceCallResultRequest): DeviceCallResultRequest {
        val key = DeviceToolContract.consentKeyForTool(item.tool) ?: return result
        return if (consentProvider().isAllowed(key)) result else denied(nowMs())
    }

    private fun denied(startedAt: Long): DeviceCallResultRequest =
        failure(DeviceToolContract.STATUS_DENIED, "consent_denied", startedAt)

    private fun failure(status: String, reason: String, startedAt: Long) =
        finalizeResult(status, buildJsonObject { put("error", reason) }, startedAt)

    private fun errorOutcome(reason: String) =
        DeviceToolExecutionOutcome(DeviceToolContract.STATUS_ERROR, buildJsonObject { put("error", reason) })

    private fun JsonObject.string(key: String) = (get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content
    private fun JsonObject.int(key: String) = (get(key) as? JsonPrimitive)?.intOrNull
    private fun JsonObject.flag(key: String) = (get(key) as? JsonPrimitive)?.contentOrNull?.toBooleanStrictOrNull()

    private fun finalizeResult(
        status: String,
        result: JsonElement,
        startedAt: Long,
    ): DeviceCallResultRequest {
        val duration = (nowMs() - startedAt).coerceAtLeast(0L)
        val bounded = enforcePayloadSizeCap(status, result, duration)
        return DeviceCallResultRequest(
            status = status,
            result = bounded,
            durationMs = duration,
        )
    }

    companion object {
        internal const val MAX_INLINE_THUMBNAIL_BYTES = 24 * 1024

        /**
         * Phase 2 Addendum D-lite: emits concise JSON Schema specs for every announced Android tool,
         * capped strictly below [DeviceToolContract.MAX_TOOL_SPECS_BYTES] (16 KiB).
         */
        fun buildToolSpecsFor(tools: List<String>): List<DeviceToolSpec> {
            val all = tools.mapNotNull(::specForAndroidTool)
            val result = mutableListOf<DeviceToolSpec>()
            var totalBytes = 2 // "[]"
            for (spec in all) {
                val encodedSize = MacGatewayWireJson.encodeToString(DeviceToolSpec.serializer(), spec)
                    .toByteArray(Charsets.UTF_8).size + 1
                if (totalBytes + encodedSize > DeviceToolContract.MAX_TOOL_SPECS_BYTES) break
                result.add(spec)
                totalBytes += encodedSize
            }
            return result
        }

        private fun specForAndroidTool(tool: String): DeviceToolSpec? = when (tool) {
            DeviceToolContract.TOOL_BLOCK_RUN -> blockSpec()
            DeviceToolContract.TOOL_DEVICE_STATUS -> DeviceToolSpec(
                name = tool,
                description = "Read Android battery, network, lock state, and active virtual screen status.",
                parameters = buildJsonObject {
                    put("type", "object")
                    put("properties", buildJsonObject {})
                },
            )
            DeviceToolContract.TOOL_DEVICE_WAKE -> DeviceToolSpec(
                name = tool,
                description = "仅适用于无密码锁屏且已授权的 Android 设备，可在 device_status 显示 keyguardLocked=true 且 canRemoteWake=true 时先唤醒解锁再执行剪贴板/虚拟屏等操作。",
                parameters = buildJsonObject {
                    put("type", "object")
                    put("properties", buildJsonObject {
                        put("bringToForeground", buildJsonObject {
                            put("type", "boolean")
                            put("description", "Bring Amber to foreground after unlocking (default true).")
                        })
                    })
                },
            )
            DeviceToolContract.TOOL_CLIPBOARD_READ -> DeviceToolSpec(
                name = tool,
                description = "Read current Android clipboard text (requires foreground unlocked device).",
                parameters = buildJsonObject {
                    put("type", "object")
                    put("properties", buildJsonObject {
                        put("maxChars", buildJsonObject { put("type", "integer"); put("description", "Max chars (1-16000).") })
                    })
                },
            )
            DeviceToolContract.TOOL_CLIPBOARD_WRITE -> DeviceToolSpec(
                name = tool,
                description = "Write plain text to the Android clipboard.",
                parameters = buildJsonObject {
                    put("type", "object")
                    put("properties", buildJsonObject {
                        put("text", buildJsonObject { put("type", "string"); put("description", "Text to copy.") })
                    })
                    put("required", buildJsonArray { add("text") })
                },
            )
            DeviceToolContract.TOOL_MEDIA_SEARCH -> DeviceToolSpec(
                name = tool,
                description = "Search Android gallery photos, screenshots, videos, or audio files.",
                parameters = buildJsonObject {
                    put("type", "object")
                    put("properties", buildJsonObject {
                        put("mediaType", buildJsonObject { put("type", "string"); put("description", "images|video|audio|all") })
                        put("query", buildJsonObject { put("type", "string"); put("description", "Filename keyword.") })
                        put("limit", buildJsonObject { put("type", "integer") })
                        put("screenshotsOnly", buildJsonObject { put("type", "boolean") })
                    })
                },
            )
            DeviceToolContract.TOOL_MEDIA_LATEST -> DeviceToolSpec(
                name = tool,
                description = "Fetch the most recent photos or screenshots from Android.",
                parameters = buildJsonObject {
                    put("type", "object")
                    put("properties", buildJsonObject {
                        put("mediaType", buildJsonObject { put("type", "string") })
                        put("limit", buildJsonObject { put("type", "integer") })
                        put("screenshotsOnly", buildJsonObject { put("type", "boolean") })
                        put("uploadToRelay", buildJsonObject { put("type", "boolean") })
                    })
                },
            )
            DeviceToolContract.TOOL_MEDIA_READ -> DeviceToolSpec(
                name = tool,
                description = "Read a specific Android media URI or file and upload to relay.",
                parameters = buildJsonObject {
                    put("type", "object")
                    put("properties", buildJsonObject {
                        put("uri", buildJsonObject { put("type", "string"); put("description", "MediaStore URI or path.") })
                        put("maxEdgePx", buildJsonObject { put("type", "integer") })
                        put("uploadToRelay", buildJsonObject { put("type", "boolean") })
                    })
                    put("required", buildJsonArray { add("uri") })
                },
            )
            DeviceToolContract.TOOL_VIRTUAL_SCREEN_SCREENSHOT,
            DeviceToolContract.TOOL_SCREEN_SNAPSHOT,
            -> DeviceToolSpec(
                name = tool,
                description = "Capture a JPEG snapshot from the active Android virtual display.",
                parameters = buildJsonObject {
                    put("type", "object")
                    put("properties", buildJsonObject {
                        put("maxEdgePx", buildJsonObject { put("type", "integer") })
                        put("uploadToRelay", buildJsonObject { put("type", "boolean") })
                    })
                },
            )
            DeviceToolContract.TOOL_SCREEN_RECORD -> DeviceToolSpec(
                name = tool,
                description = "Record a 1-30s H.264 MP4 clip (<= 8 MiB) from the active Android virtual display.",
                parameters = buildJsonObject {
                    put("type", "object")
                    put("properties", buildJsonObject {
                        put("seconds", buildJsonObject { put("type", "integer"); put("description", "Duration 1-30s, default 10.") })
                    })
                },
            )
            DeviceToolContract.TOOL_VIRTUAL_SCREEN_RUN -> DeviceToolSpec(
                name = tool,
                description = "Control an allowlisted app in Android virtual display. Take a screenshot first (android_virtual_screen_screenshot or action=open), then operate step by step using tap/swipe/type/key with coordinates in the latest screenshot's pixel space (coordinateSpace width x height). Every control action returns a fresh screenshot and coordinateSpace.",
                parameters = buildJsonObject {
                    put("type", "object")
                    put("properties", buildJsonObject {
                        put("action", buildJsonObject {
                            put("type", "string")
                            put("description", "status|open|run|stop|tap|swipe|type|key")
                        })
                        put("appPackage", buildJsonObject {
                            put("type", "string")
                            put("description", "Allowlisted Android package name (for open/run).")
                        })
                        put("instruction", buildJsonObject {
                            put("type", "string")
                            put("description", "Bounded goal text (for action=run when Jev is enabled).")
                        })
                        put("runId", buildJsonObject {
                            put("type", "string")
                            put("description", "Optional active virtual screen runId.")
                        })
                        put("x", buildJsonObject {
                            put("type", "number")
                            put("description", "Tap X pixel in the latest screenshot coordinateSpace.")
                        })
                        put("y", buildJsonObject {
                            put("type", "number")
                            put("description", "Tap Y pixel in the latest screenshot coordinateSpace.")
                        })
                        put("x1", buildJsonObject {
                            put("type", "number")
                            put("description", "Swipe start X pixel.")
                        })
                        put("y1", buildJsonObject {
                            put("type", "number")
                            put("description", "Swipe start Y pixel.")
                        })
                        put("x2", buildJsonObject {
                            put("type", "number")
                            put("description", "Swipe end X pixel.")
                        })
                        put("y2", buildJsonObject {
                            put("type", "number")
                            put("description", "Swipe end Y pixel.")
                        })
                        put("durationMs", buildJsonObject {
                            put("type", "integer")
                            put("description", "Swipe duration in ms (optional, default 350, max 5000).")
                        })
                        put("text", buildJsonObject {
                            put("type", "string")
                            put("description", "Text to enter into the focused editable field (action=type).")
                        })
                        put("key", buildJsonObject {
                            put("type", "string")
                            put("description", "Key to press (action=key): back|home|enter.")
                        })
                    })
                },
            )
            else -> null
        }

        internal fun enforcePayloadSizeCap(
            status: String,
            result: JsonElement,
            durationMs: Long,
            maxBytes: Int = DeviceToolContract.SAFE_RESULT_PAYLOAD_BYTES,
        ): JsonElement {
            val candidate = DeviceCallResultRequest(status = status, result = result, durationMs = durationMs)
            val encodedSize = MacGatewayWireJson.encodeToString(DeviceCallResultRequest.serializer(), candidate)
                .toByteArray(Charsets.UTF_8).size
            if (encodedSize <= maxBytes) return result

            if (result is JsonObject) {
                // First strip large inline binary fields (e.g. thumbnailBase64) while preserving relayId/metadata.
                val stripped = buildJsonObject {
                    result.forEach { (key, value) ->
                        if (key !in setOf("thumbnailBase64", "dataBase64", "rawText")) {
                            put(key, value)
                        }
                    }
                    put("truncated", true)
                }
                val strippedSize = MacGatewayWireJson.encodeToString(
                    DeviceCallResultRequest.serializer(),
                    DeviceCallResultRequest(status = status, result = stripped, durationMs = durationMs),
                ).toByteArray(Charsets.UTF_8).size
                if (strippedSize <= maxBytes) return stripped

                // Next trim long string values and arrays cleanly.
                val compact = buildJsonObject {
                    stripped.forEach { (key, value) ->
                        when (value) {
                            is JsonPrimitive -> {
                                if (value.isString && value.content.length > 2048) {
                                    put(key, value.content.take(2048))
                                } else {
                                    put(key, value)
                                }
                            }
                            is JsonArray -> {
                                put(key, JsonArray(value.take(15)))
                            }
                            else -> put(key, value)
                        }
                    }
                    put("truncated", true)
                }
                val compactSize = MacGatewayWireJson.encodeToString(
                    DeviceCallResultRequest.serializer(),
                    DeviceCallResultRequest(status = status, result = compact, durationMs = durationMs),
                ).toByteArray(Charsets.UTF_8).size
                if (compactSize <= maxBytes) return compact
            }

            return buildJsonObject {
                put("truncated", true)
                put("summary", result.toString().take(4096))
            }
        }
    }
}

/**
 * Production Android implementation of [AndroidDeviceToolDelegate].
 */
class SystemAndroidDeviceToolDelegate(
    private val context: Context,
    private val mediaResolver: SafeMediaSourceResolver,
    private val virtualScreenBridgeProvider: () -> VirtualScreenRemoteBridge?,
    private val isForegroundProvider: () -> Boolean = {
        runCatching {
            ProcessLifecycleOwner.get().lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)
        }.getOrDefault(false)
    },
) : AndroidDeviceToolDelegate {
    private var remoteBridge: VirtualScreenRemoteBridge? = null

    internal fun virtualScreenBridgeOrNull(): VirtualScreenRemoteBridge? =
        remoteBridge ?: virtualScreenBridgeProvider()?.also { remoteBridge = it }

    private fun virtualScreenBridge(): VirtualScreenRemoteBridge? = virtualScreenBridgeOrNull()

    override suspend fun readDeviceStatus(isForeground: Boolean): JsonObject = withContext(Dispatchers.IO) {
        val batteryIntent = runCatching {
            context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        }.getOrNull()
        val level = batteryIntent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = batteryIntent?.getIntExtra(BatteryManager.EXTRA_SCALE, -1) ?: -1
        val batteryPercent = if (level >= 0 && scale > 0) ((level * 100f) / scale).toInt().coerceIn(0, 100) else null
        val batteryStatus = batteryIntent?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
        val charging = batteryStatus == BatteryManager.BATTERY_STATUS_CHARGING ||
            batteryStatus == BatteryManager.BATTERY_STATUS_FULL

        val networkType = resolveNetworkType()
        val keyguard = context.getSystemService(KeyguardManager::class.java)
        val deviceLocked = runCatching { keyguard?.isDeviceLocked == true }.getOrDefault(false)
        val keyguardLocked = runCatching { keyguard?.isKeyguardLocked == true }.getOrDefault(false)
        val keyguardSecure = runCatching { keyguard?.isKeyguardSecure == true }.getOrDefault(false)

        val modelName = AndroidDeviceNameResolver.resolve(context)

        val activeRuns = VirtualDisplayRunRegistry.activeRuns.value
        buildJsonObject {
            put("platform", DeviceToolContract.PLATFORM_ANDROID)
            put("deviceModel", modelName)
            put("androidVersion", Build.VERSION.RELEASE ?: "")
            put("sdkInt", Build.VERSION.SDK_INT)
            batteryPercent?.let { put("batteryPercent", it) }
            put("charging", charging)
            put("network", networkType)
            put("deviceLocked", deviceLocked)
            put("keyguardLocked", keyguardLocked)
            put("keyguardSecure", keyguardSecure)
            put("foreground", isForeground)
            put("activeVirtualScreenCount", activeRuns.size)
            activeRuns.values.firstOrNull()?.let { run ->
                put("activeVirtualScreenRunId", run.runId)
                put("activeVirtualScreenPackage", run.packageName)
            }
        }
    }

    override suspend fun readClipboard(isForeground: Boolean, maxChars: Int): DeviceToolExecutionOutcome =
        withContext(Dispatchers.Main.immediate) {
            if (isDeviceLocked()) return@withContext deviceLocked()
            if (!isForeground && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                return@withContext DeviceToolExecutionOutcome(
                    DeviceToolContract.STATUS_DENIED,
                    buildJsonObject { put("error", "clipboard_unavailable_in_background") },
                )
            }
            val manager = context.getSystemService(ClipboardManager::class.java)
                ?: return@withContext DeviceToolExecutionOutcome(
                    DeviceToolContract.STATUS_ERROR,
                    buildJsonObject { put("error", "clipboard_service_unavailable") },
                )
            val clip = manager.primaryClip
            val rawText = if (clip != null && clip.itemCount > 0) clip.getItemAt(0).text?.toString().orEmpty() else ""
            val end = rawText.offsetByCodePoints(0, minOf(rawText.codePointCount(0, rawText.length), maxChars))
            DeviceToolExecutionOutcome(
                DeviceToolContract.STATUS_OK,
                buildJsonObject {
                    put("text", rawText.substring(0, end))
                    put("length", rawText.length)
                    put("truncated", end < rawText.length)
                },
            )
        }

    override suspend fun writeClipboard(text: String): DeviceToolExecutionOutcome =
        withContext(Dispatchers.Main.immediate) {
            if (isDeviceLocked()) return@withContext deviceLocked()
            val manager = context.getSystemService(ClipboardManager::class.java)
                ?: return@withContext DeviceToolExecutionOutcome(
                    DeviceToolContract.STATUS_ERROR,
                    buildJsonObject { put("error", "clipboard_service_unavailable") },
                )
            manager.setPrimaryClip(ClipData.newPlainText("Amber", text))
            DeviceToolExecutionOutcome(
                DeviceToolContract.STATUS_OK,
                buildJsonObject { put("written", true) },
            )
        }

    override suspend fun searchMedia(
        type: String,
        query: String,
        limit: Int,
        screenshotsOnly: Boolean,
    ): DeviceToolExecutionOutcome = withContext(Dispatchers.IO) {
        if (isDeviceLocked()) return@withContext deviceLocked()
        val mediaTypes = when (type) {
            "images" -> listOf("image" to MediaStore.Images.Media.EXTERNAL_CONTENT_URI)
            "video" -> listOf("video" to MediaStore.Video.Media.EXTERNAL_CONTENT_URI)
            "audio" -> listOf("audio" to MediaStore.Audio.Media.EXTERNAL_CONTENT_URI)
            else -> listOf(
                "image" to MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                "video" to MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
                "audio" to MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
            )
        }
        val targets = mediaTypes.filter { (kind, _) -> hasMediaReadPermission(kind) }
        if (targets.isEmpty()) return@withContext DeviceToolExecutionOutcome(
            DeviceToolContract.STATUS_DENIED,
            buildJsonObject { put("error", "permission_required") },
        )
        val items = mutableListOf<Pair<Long, JsonObject>>()
        for ((kind, uri) in targets) {
            val clauses = mutableListOf<String>()
            val selectionArgs = mutableListOf<String>()
            if (query.isNotBlank()) {
                clauses += "${MediaStore.MediaColumns.DISPLAY_NAME} LIKE ?"
                selectionArgs += "%$query%"
            }
            if (screenshotsOnly) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    clauses += "(${MediaStore.MediaColumns.RELATIVE_PATH} LIKE ? OR ${MediaStore.MediaColumns.DISPLAY_NAME} LIKE ?)"
                    selectionArgs += "%Screenshot%"
                    selectionArgs += "%Screenshot%"
                } else {
                    clauses += "${MediaStore.MediaColumns.DISPLAY_NAME} LIKE ?"
                    selectionArgs += "%Screenshot%"
                }
            }
            val selection = clauses.takeIf { it.isNotEmpty() }?.joinToString(" AND ")
            val args = selectionArgs.takeIf { it.isNotEmpty() }?.toTypedArray()

            context.contentResolver.query(
                uri,
                arrayOf(
                    MediaStore.MediaColumns._ID,
                    MediaStore.MediaColumns.DISPLAY_NAME,
                    MediaStore.MediaColumns.MIME_TYPE,
                    MediaStore.MediaColumns.SIZE,
                    MediaStore.MediaColumns.DATE_MODIFIED,
                ),
                selection,
                args,
                "${MediaStore.MediaColumns.DATE_MODIFIED} DESC",
            )?.use { cursor ->
                val idIdx = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns._ID)
                val nameIdx = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.DISPLAY_NAME)
                val mimeIdx = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.MIME_TYPE)
                val sizeIdx = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.SIZE)
                val modIdx = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.DATE_MODIFIED)
                var count = 0
                while (count++ < limit && cursor.moveToNext()) {
                    currentCoroutineContext().ensureActive()
                    val id = cursor.getLong(idIdx)
                    val modified = cursor.getLong(modIdx)
                    val contentUri = ContentUris.withAppendedId(uri, id).toString()
                    items += modified to buildJsonObject {
                        put("type", kind)
                        put("uri", contentUri)
                        put("mediaId", contentUri)
                        put("name", cursor.getString(nameIdx).orEmpty())
                        put("mimeType", cursor.getString(mimeIdx).orEmpty())
                        put("byteSize", cursor.getLong(sizeIdx))
                        put("modifiedAtSeconds", modified)
                    }
                }
            }
        }
        val latest = items.sortedByDescending { it.first }.take(limit)
        DeviceToolExecutionOutcome(
            DeviceToolContract.STATUS_OK,
            buildJsonObject {
                put("count", latest.size)
                put("items", buildJsonArray { latest.forEach { add(it.second) } })
            },
        )
    }

    override suspend fun readMedia(
        path: String,
        maxEdgePx: Int,
        uploadToRelay: Boolean,
        relayUploader: (suspend (RelayItemCreateRequest) -> RelayItemMeta)?,
    ): DeviceToolExecutionOutcome = withContext(Dispatchers.IO) {
        if (isDeviceLocked()) return@withContext deviceLocked()
        if (path.startsWith("content:", ignoreCase = true)) {
            val uri = Uri.parse(path)
            val segments = uri.pathSegments
            if (uri.authority != "media" || segments.size != 4 ||
                segments[1] !in setOf("images", "video", "audio") || segments[2] != "media" ||
                segments[3].toLongOrNull() == null || uri.query != null || uri.fragment != null
            ) throw SecurityException()
            if (!hasMediaReadPermission(segments[1].removeSuffix("s"))) throw SecurityException()
        } else if (!path.startsWith("/") && !path.startsWith("file:", ignoreCase = true)) {
            throw SecurityException()
        }
        val resolved = mediaResolver.resolve(path)
        if (resolved.sourceKind !in REMOTE_MEDIA_SOURCES) throw SecurityException()
        val rawBytes = resolved.readBytesCapped(RelayContract.MAX_DECODED_BYTES)

        val relayMeta = if (uploadToRelay && relayUploader != null) {
            try {
                val uploadBytes = if (resolved.isImage && rawBytes.size > 2 * 1024 * 1024) {
                    VirtualScreenRemoteBridge.encodeScaledJpeg(rawBytes, maxEdgePx = maxEdgePx.coerceAtMost(1920), quality = 84)
                        ?.first ?: rawBytes
                } else {
                    rawBytes
                }
                val uploadMime = if (uploadBytes !== rawBytes) "image/jpeg" else resolved.mimeType
                relayUploader(
                    RelayItemCreateRequest(
                        kind = if (resolved.isImage) RelayContract.KIND_IMAGE else RelayContract.KIND_FILE,
                        mimeType = uploadMime,
                        filename = if (uploadBytes !== rawBytes) resolved.displayName.substringBeforeLast('.') + ".jpg" else resolved.displayName,
                        dataBase64 = Base64.getEncoder().encodeToString(uploadBytes),
                    ),
                )
            } catch (_: MacGatewayException.NotFound) {
                null
            }
        } else {
            null
        }

        val thumbnail = if (resolved.isImage) {
            VirtualScreenRemoteBridge.encodeScaledJpeg(
                rawBytes = rawBytes,
                maxEdgePx = maxEdgePx.coerceAtMost(384),
                quality = 62,
            )?.takeIf { it.first.size <= AndroidDeviceToolExecutor.MAX_INLINE_THUMBNAIL_BYTES }
        } else {
            null
        }

        val canPreviewText = resolved.mimeType.startsWith("text/", ignoreCase = true)
        if (relayMeta == null && thumbnail == null && !canPreviewText) {
            return@withContext DeviceToolExecutionOutcome(
                DeviceToolContract.STATUS_ERROR,
                buildJsonObject { put("error", "media_content_unavailable") },
            )
        }
        DeviceToolExecutionOutcome(
            DeviceToolContract.STATUS_OK,
            buildJsonObject {
                put("filename", resolved.displayName)
                put("mimeType", resolved.mimeType)
                put("byteSize", rawBytes.size)
                put("sourceKind", resolved.sourceKind.wireName)
                if (relayMeta != null) {
                    put("relayId", relayMeta.id)
                    put("relayExpiresAtMs", relayMeta.expiresAtMs)
                }
                if (thumbnail != null) {
                    put("thumbnailWidth", thumbnail.second)
                    put("thumbnailHeight", thumbnail.third)
                    put("thumbnailMimeType", "image/jpeg")
                    put("thumbnailBase64", Base64.getEncoder().encodeToString(thumbnail.first))
                }
                if (relayMeta == null && canPreviewText) {
                    val preview = rawBytes.decodeToString().take(8192)
                    put("textPreview", preview)
                }
            },
        )
    }

    override suspend fun virtualScreenScreenshot(
        runId: String?,
        displayId: Int?,
        maxEdgePx: Int,
        timeoutMs: Long,
        relayUploader: (suspend (RelayItemCreateRequest) -> RelayItemMeta)?,
    ): DeviceToolExecutionOutcome {
        val bridge = virtualScreenBridge()
            ?: return DeviceToolExecutionOutcome(
                DeviceToolContract.STATUS_UNSUPPORTED,
                buildJsonObject { put("error", "virtual_screen_bridge_unavailable") },
            )
        if (isDeviceLocked()) return deviceLocked()
        return when (val outcome = bridge.captureScreenshot(runId, displayId, timeoutMs)) {
            is VirtualScreenRemoteResult.Screenshot -> {
                screenshotOutcome(outcome.data, relayUploader, maxEdgePx)
            }
            is VirtualScreenRemoteResult.Recording -> {
                recordingOutcome(outcome.data, relayUploader)
            }
            is VirtualScreenRemoteResult.JsonOutcome -> {
                DeviceToolExecutionOutcome(outcome.status, outcome.payload)
            }
        }
    }

    override suspend fun virtualScreenRecord(
        runId: String?,
        displayId: Int?,
        seconds: Int,
        timeoutMs: Long,
        relayUploader: (suspend (RelayItemCreateRequest) -> RelayItemMeta)?,
    ): DeviceToolExecutionOutcome {
        val bridge = virtualScreenBridge()
            ?: return DeviceToolExecutionOutcome(
                DeviceToolContract.STATUS_UNSUPPORTED,
                buildJsonObject { put("error", "virtual_screen_bridge_unavailable") },
            )
        if (isDeviceLocked()) return deviceLocked()
        return when (val outcome = bridge.recordScreen(runId, displayId, seconds, timeoutMs)) {
            is VirtualScreenRemoteResult.Recording -> recordingOutcome(outcome.data, relayUploader)
            is VirtualScreenRemoteResult.Screenshot -> screenshotOutcome(outcome.data, relayUploader)
            is VirtualScreenRemoteResult.JsonOutcome -> DeviceToolExecutionOutcome(outcome.status, outcome.payload)
        }
    }

    private suspend fun recordingOutcome(
        data: VirtualScreenRecordingData,
        relayUploader: (suspend (RelayItemCreateRequest) -> RelayItemMeta)?,
    ): DeviceToolExecutionOutcome = withContext(Dispatchers.IO) {
        try {
            if (isDeviceLocked()) return@withContext deviceLocked()
            val videoBytes = data.videoFile.readBytes()
            if (videoBytes.isEmpty() || videoBytes.size > DeviceToolContract.MAX_SCREEN_RECORD_BYTES) {
                return@withContext DeviceToolExecutionOutcome(
                    DeviceToolContract.STATUS_ERROR,
                    buildJsonObject { put("error", "recording_exceeds_limit") },
                )
            }
            val uploader = relayUploader ?: return@withContext DeviceToolExecutionOutcome(
                DeviceToolContract.STATUS_ERROR,
                buildJsonObject { put("error", "relay_uploader_unavailable") },
            )
            val videoRelay = uploader(
                RelayItemCreateRequest(
                    kind = RelayContract.KIND_VIDEO,
                    mimeType = data.mimeType,
                    filename = data.filename,
                    dataBase64 = Base64.getEncoder().encodeToString(videoBytes),
                ),
            )
            val posterRelay = data.posterJpegBytes?.takeIf { it.isNotEmpty() && it.size <= RelayContract.MAX_DECODED_BYTES }?.let { poster ->
                runCatching {
                    uploader(
                        RelayItemCreateRequest(
                            kind = RelayContract.KIND_IMAGE,
                            mimeType = "image/jpeg",
                            filename = data.filename.substringBeforeLast('.') + ".jpg",
                            dataBase64 = Base64.getEncoder().encodeToString(poster),
                        ),
                    )
                }.getOrNull()
            }
            DeviceToolExecutionOutcome(
                DeviceToolContract.STATUS_OK,
                buildJsonObject {
                    put("relayId", videoRelay.id)
                    posterRelay?.let { put("posterRef", it.id) }
                    put("durationMs", data.durationMs)
                    put("sizeBytes", data.sizeBytes)
                    put("width", data.width)
                    put("height", data.height)
                    put("mimeType", data.mimeType)
                    put("filename", data.filename)
                    put("runId", data.runId)
                    if (data.packageName.isNotBlank()) put("packageName", data.packageName)
                },
            )
        } finally {
            runCatching { data.videoFile.delete() }
        }
    }

    override suspend fun virtualScreenRun(
        args: JsonObject,
        timeoutMs: Long,
        relayUploader: (suspend (RelayItemCreateRequest) -> RelayItemMeta)?,
    ): DeviceToolExecutionOutcome {
        val bridge = virtualScreenBridge()
            ?: return DeviceToolExecutionOutcome(
                DeviceToolContract.STATUS_UNSUPPORTED,
                buildJsonObject { put("error", "virtual_screen_bridge_unavailable") },
            )
        val action = (args["action"] as? JsonPrimitive)?.contentOrNull?.trim()?.lowercase()
        if (action != "status" && action != "stop" && isDeviceLocked()) return deviceLocked()
        return when (val outcome = bridge.runVirtualScreenTask(args, timeoutMs)) {
            is VirtualScreenRemoteResult.Screenshot -> {
                screenshotOutcome(outcome.data, relayUploader)
            }
            is VirtualScreenRemoteResult.Recording -> {
                recordingOutcome(outcome.data, relayUploader)
            }
            is VirtualScreenRemoteResult.JsonOutcome -> {
                val shot = outcome.screenshot?.let { packageScreenshotPayload(it, relayUploader) }
                val merged = if (shot != null) {
                    val shotJson = shot.first
                    val shotWidth = (shotJson["width"] as? JsonPrimitive)?.intOrNull
                    val shotHeight = (shotJson["height"] as? JsonPrimitive)?.intOrNull
                    buildJsonObject {
                        outcome.payload.forEach { (k, v) ->
                            if (k != "coordinateSpace" || shotWidth == null || shotHeight == null) {
                                put(k, v)
                            }
                        }
                        if (shotWidth != null && shotHeight != null) {
                            put(
                                "coordinateSpace",
                                buildJsonObject {
                                    put("width", shotWidth)
                                    put("height", shotHeight)
                                },
                            )
                        }
                        put("screenshot", shotJson)
                    }
                } else {
                    outcome.payload
                }
                DeviceToolExecutionOutcome(
                    status = outcome.status,
                    result = merged,
                    capturedScreenshotBytes = shot?.second,
                    capturedScreenshotFilename = outcome.screenshot?.filename ?: "virtual-screen.jpg",
                )
            }
        }
    }

    override suspend fun wakeDevice(
        bringToForeground: Boolean,
        isForeground: Boolean,
    ): DeviceToolExecutionOutcome = WakeUnlockCoordinator.runSerialized {
        val keyguard = context.getSystemService(KeyguardManager::class.java)
        val powerManager = context.getSystemService(PowerManager::class.java)
        val initialSecure = runCatching { keyguard?.isKeyguardSecure == true }.getOrDefault(false)
        val initialDeviceLocked = runCatching { keyguard?.isDeviceLocked == true }.getOrDefault(false)
        if (initialSecure || initialDeviceLocked) {
            return@runSerialized secureLockNotSupportedOutcome(initialSecure, initialDeviceLocked)
        }

        @Suppress("DEPRECATION")
        val wakeLock = runCatching {
            powerManager?.newWakeLock(
                PowerManager.SCREEN_BRIGHT_WAKE_LOCK or
                    PowerManager.ACQUIRE_CAUSES_WAKEUP or
                    PowerManager.ON_AFTER_RELEASE,
                "amber:device_wake",
            )?.apply {
                setReferenceCounted(false)
                acquire(3_000L)
            }
        }.getOrNull()

        try {
            if (powerManager != null && !runCatching { powerManager.isInteractive }.getOrDefault(true)) {
                val wakeDeadline = System.currentTimeMillis() + 400L
                while (System.currentTimeMillis() < wakeDeadline && !runCatching { powerManager.isInteractive }.getOrDefault(true)) {
                    delay(50L)
                }
            }

            val postWakeSecure = runCatching { keyguard?.isKeyguardSecure == true }.getOrDefault(false)
            val postWakeDeviceLocked = runCatching { keyguard?.isDeviceLocked == true }.getOrDefault(false)
            if (postWakeSecure || postWakeDeviceLocked) {
                return@runSerialized secureLockNotSupportedOutcome(postWakeSecure, postWakeDeviceLocked)
            }

            val keyguardLocked = runCatching { keyguard?.isKeyguardLocked == true }.getOrDefault(false)
            if (!keyguardLocked) {
                val finalForeground = if (!bringToForeground || isForeground) {
                    isForeground
                } else {
                    val launcher = AmberAccessibilityService.getActiveService() ?: context
                    val launched = WakeUnlockCoordinator.launchRouteActivity(launcher)
                    if (launched) waitForForegroundSettled(timeoutMs = 800L) else isForegroundProvider()
                }
                return@runSerialized wakeSuccessOutcome(
                    foreground = finalForeground,
                    method = WakeUnlockCoordinator.METHOD_ALREADY_UNLOCKED,
                )
            }

            val canDrawOverlays = runCatching { Settings.canDrawOverlays(context) }.getOrDefault(false)
            val activeService = AmberAccessibilityService.getActiveService()
            if (!isForeground && !canDrawOverlays && activeService == null) {
                return@runSerialized backgroundWakePermissionRequiredOutcome()
            }

            when (val launch = WakeUnlockCoordinator.launchWakeActivityAndAwait(context, bringToForeground)) {
                WakeActivityLaunchOutcome.BlockedByBackgroundPolicy -> {
                    val fallbackService = AmberAccessibilityService.getActiveService()
                    if (fallbackService != null) {
                        WakeUnlockCoordinator.performCenterSwipeUp(context, fallbackService)
                        val unlocked = WakeUnlockCoordinator.waitForKeyguardUnlocked(keyguard, timeoutMs = 1_200L, stepMs = 100L)
                        val finalSecure = runCatching { keyguard?.isKeyguardSecure == true }.getOrDefault(false)
                        val finalDeviceLocked = runCatching { keyguard?.isDeviceLocked == true }.getOrDefault(false)
                        if (finalSecure || finalDeviceLocked) {
                            return@runSerialized secureLockNotSupportedOutcome(finalSecure, finalDeviceLocked)
                        }
                        if (unlocked) {
                            val finalForeground = if (bringToForeground) {
                                val launched = WakeUnlockCoordinator.launchRouteActivity(fallbackService)
                                if (launched) waitForForegroundSettled(timeoutMs = 800L) else isForegroundProvider()
                            } else {
                                isForeground
                            }
                            return@runSerialized wakeSuccessOutcome(
                                foreground = finalForeground,
                                method = WakeUnlockCoordinator.METHOD_ACCESSIBILITY_SWIPE,
                            )
                        }
                    }
                    backgroundWakePermissionRequiredOutcome()
                }
                is WakeActivityLaunchOutcome.Completed -> when (val outcome = launch.outcome) {
                    is WakeActivityOutcome.SecureLockBlocked ->
                        secureLockNotSupportedOutcome(outcome.keyguardSecure, outcome.deviceLocked)
                    is WakeActivityOutcome.UnlockFailed -> DeviceToolExecutionOutcome(
                        DeviceToolContract.STATUS_ERROR,
                        buildJsonObject {
                            put("error", outcome.error)
                            put("woken", runCatching { powerManager?.isInteractive == true }.getOrDefault(false))
                            put("unlocked", false)
                            put("keyguardLocked", outcome.keyguardLocked)
                            put("keyguardSecure", outcome.keyguardSecure)
                            put("deviceLocked", outcome.deviceLocked)
                        },
                    )
                    is WakeActivityOutcome.Success -> {
                        if (bringToForeground && outcome.routeLaunched) {
                            delay(300L)
                        }
                        val finalSecure = runCatching { keyguard?.isKeyguardSecure == true }.getOrDefault(false)
                        val finalDeviceLocked = runCatching { keyguard?.isDeviceLocked == true }.getOrDefault(false)
                        if (finalSecure || finalDeviceLocked) {
                            return@runSerialized secureLockNotSupportedOutcome(finalSecure, finalDeviceLocked)
                        }
                        val finalKeyguardLocked = runCatching { keyguard?.isKeyguardLocked == true }.getOrDefault(false)
                        if (finalKeyguardLocked) {
                            return@runSerialized DeviceToolExecutionOutcome(
                                DeviceToolContract.STATUS_ERROR,
                                buildJsonObject {
                                    put("error", "keyguard_dismiss_failed")
                                    put("woken", runCatching { powerManager?.isInteractive == true }.getOrDefault(false))
                                    put("unlocked", false)
                                    put("keyguardLocked", true)
                                    put("keyguardSecure", false)
                                    put("deviceLocked", false)
                                },
                            )
                        }
                        val finalForeground = if (bringToForeground) {
                            outcome.routeLaunched || isForegroundProvider()
                        } else {
                            isForeground
                        }
                        wakeSuccessOutcome(
                            foreground = finalForeground,
                            method = outcome.method,
                        )
                    }
                }
            }
        } finally {
            runCatching {
                if (wakeLock?.isHeld == true) wakeLock.release()
            }
        }
    }

    private suspend fun waitForForegroundSettled(timeoutMs: Long): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (isForegroundProvider()) return true
            delay(80L)
        }
        return isForegroundProvider()
    }

    override suspend fun closeRemoteVirtualScreen() {
        remoteBridge?.closeRemoteScreen()
    }

    private fun isDeviceLocked(): Boolean {
        val keyguard = context.getSystemService(KeyguardManager::class.java)
        return keyguard?.isDeviceLocked == true || keyguard?.isKeyguardLocked == true
    }

    private fun deviceLocked() = DeviceToolExecutionOutcome(
        DeviceToolContract.STATUS_DEVICE_LOCKED,
        buildJsonObject { put("reason", "device_locked") },
    )

    private suspend fun screenshotOutcome(
        data: VirtualScreenScreenshotData,
        relayUploader: (suspend (RelayItemCreateRequest) -> RelayItemMeta)?,
        maxEdgePx: Int = 2048,
    ): DeviceToolExecutionOutcome {
        val (payload, jpeg) = packageScreenshotPayload(data, relayUploader, maxEdgePx, inlineDataKey = "dataBase64")
        val status = if ("relayId" in payload || "dataBase64" in payload) {
            DeviceToolContract.STATUS_OK
        } else {
            DeviceToolContract.STATUS_ERROR
        }
        return DeviceToolExecutionOutcome(
            status = status,
            result = payload,
            capturedScreenshotBytes = jpeg,
            capturedScreenshotFilename = data.filename,
        )
    }

    private suspend fun packageScreenshotPayload(
        data: VirtualScreenScreenshotData,
        relayUploader: (suspend (RelayItemCreateRequest) -> RelayItemMeta)?,
        maxEdgePx: Int = 2048,
        inlineDataKey: String = "thumbnailBase64",
    ): Pair<JsonObject, ByteArray> = withContext(Dispatchers.IO) {
        val scaled = if (maxOf(data.width, data.height) > maxEdgePx || data.jpegBytes.size > RelayContract.MAX_DECODED_BYTES) {
            VirtualScreenRemoteBridge.encodeScaledJpeg(data.jpegBytes, maxEdgePx, 82)
        } else {
            Triple(data.jpegBytes, data.width, data.height)
        }
        if (isDeviceLocked()) throw SecurityException("device_locked")
        val relayMeta = if (relayUploader != null && scaled != null && scaled.first.size <= RelayContract.MAX_DECODED_BYTES) {
            try {
                relayUploader(
                    RelayItemCreateRequest(
                        kind = RelayContract.KIND_IMAGE,
                        mimeType = data.mimeType,
                        filename = data.filename,
                        dataBase64 = Base64.getEncoder().encodeToString(scaled.first),
                    ),
                )
            } catch (_: MacGatewayException.NotFound) {
                null
            }
        } else {
            null
        }
        val thumb = if (relayMeta == null) VirtualScreenRemoteBridge.encodeScaledJpeg(
            rawBytes = data.jpegBytes,
            maxEdgePx = minOf(360, maxEdgePx),
            quality = 60,
        )?.takeIf { it.first.size <= AndroidDeviceToolExecutor.MAX_INLINE_THUMBNAIL_BYTES } else null
        if (thumb != null && isDeviceLocked()) throw SecurityException("device_locked")

        val width = scaled?.second ?: data.width
        val height = scaled?.third ?: data.height
        if (width > 0 && height > 0) {
            virtualScreenBridge()?.recordScreenshotSize(data.runId, width, height)
        }
        val summary = buildString {
            append("Android 虚拟屏截图")
            data.packageName.takeIf { it.isNotBlank() }?.let { append("（").append(it).append("）") }
            if (width > 0 && height > 0) append(" ${width}×${height}")
            if (relayMeta != null) append("，已上传接力中转")
        }

        buildJsonObject {
            put("available", relayMeta != null || thumb != null)
            if (relayMeta == null && thumb == null) put("reason", "image_transfer_unavailable")
            put("runId", data.runId)
            put("packageName", data.packageName)
            put("width", width)
            put("height", height)
            put("mimeType", data.mimeType)
            put("byteSize", scaled?.first?.size ?: data.jpegBytes.size)
            put("summary", summary)
            if (relayMeta != null) {
                put("relayId", relayMeta.id)
                put("relayExpiresAtMs", relayMeta.expiresAtMs)
            }
            if (thumb != null && relayMeta == null) {
                put("thumbnailWidth", thumb.second)
                put("thumbnailHeight", thumb.third)
                put(inlineDataKey, Base64.getEncoder().encodeToString(thumb.first))
            }
        } to (scaled?.first ?: data.jpegBytes)
    }

    private fun resolveNetworkType(): String {
        val cm = context.getSystemService(ConnectivityManager::class.java) ?: return "unknown"
        val caps = runCatching { cm.getNetworkCapabilities(cm.activeNetwork) }.getOrNull() ?: return "offline"
        return when {
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "wifi"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "cellular"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "ethernet"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) -> "vpn"
            else -> "other"
        }
    }

    private fun hasMediaReadPermission(type: String): Boolean {
        val permission = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            when (type) {
                "video" -> Manifest.permission.READ_MEDIA_VIDEO
                "audio" -> Manifest.permission.READ_MEDIA_AUDIO
                else -> Manifest.permission.READ_MEDIA_IMAGES
            }
        } else {
            Manifest.permission.READ_EXTERNAL_STORAGE
        }
        return ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED ||
            (type != "audio" && Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE &&
                ContextCompat.checkSelfPermission(context, Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED) == PackageManager.PERMISSION_GRANTED)
    }

    companion object {
        private val REMOTE_MEDIA_SOURCES = setOf(
            MediaSourceKind.SYSTEM_MEDIA,
            MediaSourceKind.VIRTUAL_SCREEN_CAPTURE,
            MediaSourceKind.PHYSICAL_SCREEN_CAPTURE,
            MediaSourceKind.WEBVIEW_SCREENSHOT,
        )
    }
}

internal fun secureLockNotSupportedOutcome(
    keyguardSecure: Boolean,
    deviceLocked: Boolean,
): DeviceToolExecutionOutcome = DeviceToolExecutionOutcome(
    DeviceToolContract.STATUS_DENIED,
    buildJsonObject {
        put("error", "secure_lock_not_supported")
        put("keyguardSecure", keyguardSecure)
        put("deviceLocked", deviceLocked)
    },
)

internal fun backgroundWakePermissionRequiredOutcome(): DeviceToolExecutionOutcome =
    DeviceToolExecutionOutcome(
        DeviceToolContract.STATUS_DENIED,
        buildJsonObject {
            put("error", "background_wake_permission_required")
            put("hint", "请在本机为 Amber 开启悬浮窗权限（允许显示在其他应用上层）")
        },
    )

internal fun wakeSuccessOutcome(
    foreground: Boolean,
    method: String,
): DeviceToolExecutionOutcome = DeviceToolExecutionOutcome(
    DeviceToolContract.STATUS_OK,
    buildJsonObject {
        put("woken", true)
        put("unlocked", true)
        put("keyguardLocked", false)
        put("keyguardSecure", false)
        put("deviceLocked", false)
        put("foreground", foreground)
        put("method", method)
    },
)
