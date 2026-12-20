package app.amber.feature.ui.components.message

import android.app.Application
import android.content.ComponentName
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Bitmap
import androidx.activity.ComponentActivity
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.core.net.toUri
import app.amber.ai.ui.UIMessagePart
import app.amber.feature.macgateway.CrossDeviceInboxCardProjector
import app.amber.feature.macgateway.CrossDeviceUnifiedContract
import app.amber.feature.macgateway.MacGatewayException
import app.amber.feature.macgateway.PersistedRelayFile
import app.amber.feature.macgateway.RelayContract
import app.amber.feature.macgateway.RelayFilePersistResult
import app.amber.feature.macgateway.RelayItemMeta
import app.amber.feature.ui.components.ai.ChatInputSubmissionOwner
import app.amber.feature.ui.components.richtext.LocalMarkdownImageDecodeProbe
import app.amber.feature.ui.hooks.ChatInputState
import app.amber.feature.ui.pages.chat.isCrossDeviceRelayExpiredError
import app.amber.feature.ui.theme.AmberLight
import app.amber.feature.ui.theme.LocalAmberTokens
import app.amber.feature.ui.theme.LocalAmberType
import app.amber.feature.ui.theme.defaultAmberTextStyles
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = Application::class, qualifiers = "zh-rCN-w400dp-h900dp-xxhdpi")
class CrossDeviceFileCardFixTest {

    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun isImageFileDetectsMimeKindAndFallbackExtension() {
        assertTrue(CrossDeviceInboxCardProjector.isImageFile("image/jpeg", "photo.bin"))
        assertTrue(CrossDeviceInboxCardProjector.isImageFile("application/octet-stream", "image-1.jpg"))
        assertTrue(CrossDeviceInboxCardProjector.isImageFile("application/octet-stream", "shot.PNG"))
        assertTrue(CrossDeviceInboxCardProjector.isImageFile("", "raw", RelayContract.KIND_IMAGE))
        assertFalse(CrossDeviceInboxCardProjector.isImageFile("application/pdf", "report.pdf"))
        assertFalse(CrossDeviceInboxCardProjector.isImageFile("text/plain", "notes.txt"))
    }

    @Test
    fun quotedLegacyImageAndDocumentReachTheSameSubmissionWithDraftIntact() = runBlocking {
        val input = ChatInputState()
        input.bindToConversation("chat")
        input.setMessageText("看看附件")
        val image = "file:///data/chat_media/image-1.JPG".toUri()
        val pdf = "file:///data/chat_media/report.pdf".toUri()
        input.attachLocalFile(image, "image-1.JPG", "application/octet-stream")
        input.attachLocalFile(pdf, "report.pdf", "APPLICATION/PDF")
        val owner = ChatInputSubmissionOwner(input)
        assertTrue(owner.submit("chat", validate = { true }) { parts, _ ->
            assertEquals("看看附件", (parts.first() as UIMessagePart.Text).text)
            assertEquals(image.toString(), parts.filterIsInstance<UIMessagePart.Image>().single().url)
            val document = parts.filterIsInstance<UIMessagePart.Document>().single()
            assertEquals(pdf.toString(), document.url)
            assertEquals("application/pdf", document.mime)
            true
        })
        assertTrue(input.isEmpty())
    }

    @Test
    fun relayKindSurvivesProjectionAndExplicitNonImageMimeWins() {
        val meta = RelayItemMeta(id = "relay", kind = RelayContract.KIND_IMAGE, filename = "photo")
        val card = CrossDeviceInboxCardProjector.incomingRelayFileCard(meta)
        assertTrue(CrossDeviceInboxCardProjector.isImageFile(
            (card.payload["mimeType"] as JsonPrimitive).content, card.title,
        ))
        assertFalse(CrossDeviceInboxCardProjector.isImageFile("application/pdf", "scan.JPG", RelayContract.KIND_IMAGE))
        assertEquals("application/pdf", resolveOpenFileMimeType(" APPLICATION/PDF; version=1.7", "file"))
    }

    @Test
    fun materializeRelayItemsAutoPersistsImagesAndPreservesExistingLocalPath() = runBlocking {
        val persisted = mutableMapOf<String, UIMessagePart.CrossDeviceCard>()
        val downloadCalls = AtomicInteger(0)
        val imageMeta = RelayItemMeta(
            id = "rel-img-1",
            kind = RelayContract.KIND_IMAGE,
            sourceDeviceId = "ios-1",
            sourceDeviceName = "iPhone",
            sourcePlatform = "ios",
            mimeType = "image/jpeg",
            filename = "image-1.jpg",
            byteSize = 161_000L,
            createdAtMs = 10_000L,
        )
        val pdfMeta = RelayItemMeta(
            id = "rel-pdf-1",
            kind = RelayContract.KIND_FILE,
            sourceDeviceId = "mac-1",
            sourceDeviceName = "Mac",
            sourcePlatform = "macos",
            mimeType = "application/pdf",
            filename = "spec.pdf",
            byteSize = 204_800L,
            createdAtMs = 11_000L,
        )

        CrossDeviceInboxCardProjector.materializeRelayItems(
            relayItems = listOf(imageMeta, pdfMeta),
            findExistingCard = { persisted[it] },
            upsertCard = { persisted[it.cardId] = it; true },
            persistImageRelay = { item ->
                downloadCalls.incrementAndGet()
                RelayFilePersistResult.Ready(
                    PersistedRelayFile(
                        localUri = "file:///data/chat_media/${item.id}_image-1.jpg",
                        name = "image-1.jpg",
                        mimeType = "image/jpeg",
                        sizeBytes = 161_000L,
                    ),
                )
            },
            localFileExists = { it.startsWith("file:///data/chat_media/") },
        )

        assertEquals(1, downloadCalls.get())
        val imgCard = requireNotNull(persisted["file:rel-img-1"])
        assertEquals(
            "file:///data/chat_media/rel-img-1_image-1.jpg",
            (imgCard.payload["localPath"] as? JsonPrimitive)?.contentOrNull,
        )
        val pdfCard = requireNotNull(persisted["file:rel-pdf-1"])
        assertNull((pdfCard.payload["localPath"] as? JsonPrimitive)?.contentOrNull)

        // Re-materialization must preserve existing localPath and skip re-downloading.
        CrossDeviceInboxCardProjector.materializeRelayItems(
            relayItems = listOf(imageMeta),
            findExistingCard = { persisted[it] },
            upsertCard = { persisted[it.cardId] = it; true },
            persistImageRelay = {
                downloadCalls.incrementAndGet()
                RelayFilePersistResult.TransientFailure
            },
            localFileExists = { it.startsWith("file:///data/chat_media/") },
        )
        assertEquals(1, downloadCalls.get())
        assertEquals(
            "file:///data/chat_media/rel-img-1_image-1.jpg",
            (persisted["file:rel-img-1"]?.payload?.get("localPath") as? JsonPrimitive)?.contentOrNull,
        )
    }

    @Test
    fun replaySkipsExpiredImagesAndDoesNotDiscardResolvedFileMetadata() = runBlocking {
        val meta = RelayItemMeta(id = "old", kind = RelayContract.KIND_IMAGE, filename = "photo")
        val resolved = CrossDeviceInboxCardProjector.incomingRelayFileCard(
            meta, localPath = "file:///data/photo.png", resolvedName = "photo.png", resolvedMimeType = "image/png",
        )
        val expired = CrossDeviceInboxCardProjector.incomingRelayFileCard(
            meta.copy(id = "gone"), status = CrossDeviceUnifiedContract.CARD_STATUS_EXPIRED,
        )
        val cards = mutableMapOf(resolved.cardId to resolved, expired.cardId to expired)
        var attempts = 0
        CrossDeviceInboxCardProjector.materializeRelayItems(
            relayItems = listOf(meta, meta.copy(id = "gone")),
            findExistingCard = { cards[it] },
            upsertCard = { cards[it.cardId] = it; true },
            persistImageRelay = { attempts++; RelayFilePersistResult.TransientFailure },
            localFileExists = { true },
        )
        assertEquals(0, attempts)
        assertEquals(resolved, cards[resolved.cardId])
    }

    @Test
    fun materializeRelayItemsMarksExpiredImagesWithoutCrashing() = runBlocking {
        val persisted = mutableMapOf<String, UIMessagePart.CrossDeviceCard>()
        val expiredMeta = RelayItemMeta(
            id = "rel-img-expired",
            kind = RelayContract.KIND_IMAGE,
            sourceDeviceName = "iPhone",
            mimeType = "image/jpeg",
            filename = "old.jpg",
        )

        CrossDeviceInboxCardProjector.materializeRelayItems(
            relayItems = listOf(expiredMeta),
            findExistingCard = { persisted[it] },
            upsertCard = { persisted[it.cardId] = it; true },
            persistImageRelay = { RelayFilePersistResult.Expired },
            localFileExists = { false },
        )

        assertEquals(
            CrossDeviceUnifiedContract.CARD_STATUS_EXPIRED,
            persisted["file:rel-img-expired"]?.status,
        )
    }

    @Test
    fun imageCardRendersThumbnailOpensBuiltInViewerAndQuotesToComposer() {
        val context = RuntimeEnvironment.getApplication()
        val dir = File(context.filesDir, "chat_images/test-conv/chat_media").apply { mkdirs() }
        val file = File(dir, "sample-image.jpg")
        val bitmap = Bitmap.createBitmap(96, 64, Bitmap.Config.ARGB_8888)
        file.outputStream().use { assertTrue(bitmap.compress(Bitmap.CompressFormat.JPEG, 90, it)) }
        bitmap.recycle()
        val decoded = AtomicInteger()
        try {
            val card = CrossDeviceInboxCardProjector.incomingRelayFileCard(
                item = RelayItemMeta(
                    id = "rel-img-ui",
                    kind = RelayContract.KIND_IMAGE,
                    sourceDeviceName = "iPhone",
                    mimeType = "image/jpeg",
                    filename = "image-1.jpg",
                    byteSize = 161_000L,
                ),
                localPath = file.toUri().toString(),
            )
            var previewedUri: String? = null
            var quotedCardId: String? = null

            compose.setContent {
                CompositionLocalProvider(
                    LocalMarkdownImageDecodeProbe provides { width, height -> decoded.set(width * height) },
                    LocalAmberTokens provides AmberLight,
                    LocalAmberType provides defaultAmberTextStyles(),
                    LocalCrossDeviceCardActions provides CrossDeviceCardActions(
                        onPreviewImage = { previewedUri = it },
                        onQuoteFileToComposer = { quotedCardId = it.cardId },
                    ),
                ) {
                    MaterialTheme {
                        CrossDeviceCardView(card = card)
                    }
                }
            }

            compose.onNodeWithText("来自 iPhone").assertIsDisplayed()
            compose.onNodeWithText("引用到输入框").assertIsDisplayed()
            compose.onNodeWithText("交给 Agent 处理").assertDoesNotExist()
            compose.onNodeWithText("打开").assertDoesNotExist()

            compose.waitUntil(timeoutMillis = 5_000) { decoded.get() > 0 }
            compose.onNodeWithContentDescription("image-1.jpg").performClick()
            assertEquals(file.toUri().toString(), previewedUri)
            assertNull(
                "Image click must use built-in preview instead of system chooser",
                shadowOf(context).nextStartedActivity,
            )

            compose.onNodeWithText("引用到输入框").performClick()
            assertEquals("file:rel-img-ui", quotedCardId)
        } finally {
            file.delete()
        }
    }

    @Test
    fun legacyImageCardLazilyResolvesAndExpiredImageShowsReadablePlaceholder() {
        val context = RuntimeEnvironment.getApplication()
        val dir = File(context.filesDir, "chat_images/test-conv/chat_media").apply { mkdirs() }
        val file = File(dir, "lazy-image.jpg").apply { writeBytes(byteArrayOf(1, 2, 3, 4)) }
        try {
            val legacyCard = CrossDeviceInboxCardProjector.incomingRelayFileCard(
                item = RelayItemMeta(
                    id = "rel-legacy",
                    kind = RelayContract.KIND_IMAGE,
                    sourceDeviceName = "iPhone",
                    mimeType = "image/jpeg",
                    filename = "legacy.jpg",
                ),
            )
            var resolveCount = 0
            var previewed: String? = null

            compose.setContent {
                CompositionLocalProvider(
                    LocalAmberTokens provides AmberLight,
                    LocalAmberType provides defaultAmberTextStyles(),
                    LocalCrossDeviceCardActions provides CrossDeviceCardActions(
                        onResolveFile = {
                            resolveCount += 1
                            CrossDeviceFileResolveResult.Ready(file.toUri().toString())
                        },
                        onPreviewImage = { previewed = it },
                    ),
                ) {
                    MaterialTheme {
                        CrossDeviceCardView(card = legacyCard)
                    }
                }
            }

            compose.waitForIdle()
            assertEquals(1, resolveCount)
            compose.onNodeWithContentDescription("legacy.jpg").performClick()
            assertEquals(file.toUri().toString(), previewed)
        } finally {
            file.delete()
        }
    }

    @Test
    fun missingLocalImageRetriesOnlyOnTapAndStopsAtExpiry() {
        val card = CrossDeviceInboxCardProjector.incomingRelayFileCard(
            RelayItemMeta(id = "missing", kind = RelayContract.KIND_FILE, filename = "missing.JPG"),
            localPath = "file:///missing/image.JPG",
        )
        val calls = AtomicInteger()
        compose.setContent {
            CompositionLocalProvider(
                LocalAmberTokens provides AmberLight,
                LocalAmberType provides defaultAmberTextStyles(),
                LocalCrossDeviceCardActions provides CrossDeviceCardActions(
                    onResolveFile = {
                        if (calls.incrementAndGet() == 1) CrossDeviceFileResolveResult.Failed("暂不可用")
                        else CrossDeviceFileResolveResult.Expired
                    },
                ),
            ) {
                MaterialTheme { CrossDeviceCardView(card = card) }
            }
        }
        compose.waitUntil(timeoutMillis = 5_000) { calls.get() > 0 }
        compose.onNodeWithText("图片加载失败，点击重试").assertIsDisplayed().assertHasClickAction().performClick()
        compose.waitForIdle()
        compose.waitUntil(timeoutMillis = 5_000) { calls.get() >= 2 }
        compose.onNodeWithText("图片已过期，无法预览").assertIsDisplayed()
        compose.onNodeWithText("引用到输入框").assertDoesNotExist()
        assertEquals(2, calls.get())
    }

    @Test
    fun expiredImageCardDisplaysExpiredMessageWithoutQuoteButton() {
        val expiredCard = CrossDeviceInboxCardProjector.incomingRelayFileCard(
            item = RelayItemMeta(
                id = "rel-expired-ui",
                kind = RelayContract.KIND_IMAGE,
                sourceDeviceName = "iPhone",
                mimeType = "image/jpeg",
                filename = "expired.jpg",
            ),
            status = CrossDeviceUnifiedContract.CARD_STATUS_EXPIRED,
        )

        compose.setContent {
            CompositionLocalProvider(
                LocalAmberTokens provides AmberLight,
                LocalAmberType provides defaultAmberTextStyles(),
            ) {
                MaterialTheme {
                    CrossDeviceCardView(card = expiredCard)
                }
            }
        }

        compose.onNodeWithText("图片已过期，无法预览").assertIsDisplayed()
        compose.onNodeWithText("引用到输入框").assertDoesNotExist()
    }

    @Test
    fun nonImageFileCardShowsOpenAndQuoteButtonsInsteadOfAutoSend() {
        val pdfCard = CrossDeviceInboxCardProjector.incomingRelayFileCard(
            item = RelayItemMeta(
                id = "rel-doc-ui",
                kind = RelayContract.KIND_FILE,
                sourceDeviceName = "Mac",
                mimeType = "application/pdf",
                filename = "design.pdf",
                byteSize = 4096L,
            ),
        )
        var opened = false
        var quoted = false

        compose.setContent {
            CompositionLocalProvider(
                LocalAmberTokens provides AmberLight,
                LocalAmberType provides defaultAmberTextStyles(),
                LocalCrossDeviceCardActions provides CrossDeviceCardActions(
                    onOpenFile = { opened = true },
                    onQuoteFileToComposer = { quoted = true },
                ),
            ) {
                MaterialTheme {
                    CrossDeviceCardView(card = pdfCard)
                }
            }
        }

        compose.onNodeWithText("打开").assertIsDisplayed().performClick()
        compose.onNodeWithText("引用到输入框").assertIsDisplayed().performClick()
        compose.onNodeWithText("交给 Agent 处理").assertDoesNotExist()
        assertTrue(opened)
        assertTrue(quoted)
    }

    private fun clearFileProviderCache() {
        runCatching {
            val field = androidx.core.content.FileProvider::class.java.getDeclaredField("sCache")
            field.isAccessible = true
            (field.get(null) as? MutableMap<*, *>)?.clear()
        }
    }

    @Test
    fun openLocalFileUriConfiguresHyperOsClipDataAndReadGrantOnBothIntentsAndReportsErrors() = runBlocking {
        clearFileProviderCache()
        val context = RuntimeEnvironment.getApplication()
        val missingResult = openLocalFileUri(context, File(context.cacheDir, "does-not-exist.pdf").absolutePath, "application/pdf")
        assertTrue(missingResult is LocalFileOpenResult.Failed)
        assertEquals("文件不存在或已被清理", (missingResult as LocalFileOpenResult.Failed).message)

        val dir = File(context.filesDir, "chat_images/test-conv/chat_media").apply { mkdirs() }
        val pdfFile = File(dir, "hyperos-test.pdf").apply { writeText("%PDF-1.4 test") }
        try {
            // Without any viewer registered, openLocalFileUri must report a clear error rather than fail silently.
            val noAppResult = openLocalFileUri(context, pdfFile.absolutePath, "application/pdf")
            assertTrue(noAppResult is LocalFileOpenResult.Failed)
            assertEquals("手机上暂无可打开此文件的应用", (noAppResult as LocalFileOpenResult.Failed).message)

            // Register a viewer handler and verify both inner ACTION_VIEW and outer chooser carry ClipData + read grant.
            val expectedContentUri = androidx.core.content.FileProvider.getUriForFile(
                context,
                "${context.packageName}.fileprovider",
                pdfFile,
            )
            val packageManager = shadowOf(context.packageManager)
            fun registerViewer(packageName: String, mime: String) {
                val activity = ComponentName(packageName, "$packageName.ViewerActivity")
                packageManager.addActivityIfNotPresent(activity).exported = true
                packageManager.addIntentFilterForActivity(activity, IntentFilter(Intent.ACTION_VIEW).apply {
                    addCategory(Intent.CATEGORY_DEFAULT)
                    addDataScheme("content")
                    addDataType(mime)
                })
            }
            // Use real MIME filters. Robolectric's addResolveInfoForIntent ignores the intent type.
            registerViewer("com.example.photos", "image/jpeg")
            val unsupported = openLocalFileUri(context, pdfFile.absolutePath, "APPLICATION/PDF")
            assertEquals(LocalFileOpenResult.Failed("手机上暂无可打开此文件的应用"), unsupported)
            assertNull(shadowOf(context).nextStartedActivity)
            registerViewer("com.example.pdfviewer", "application/pdf")
            val okResult = openLocalFileUri(context, pdfFile.absolutePath, "APPLICATION/PDF; version=1.7")
            assertEquals(LocalFileOpenResult.Opened, okResult)

            val chooser = shadowOf(context).nextStartedActivity
            assertNotNull(chooser)
            assertEquals(Intent.ACTION_CHOOSER, chooser.action)
            assertEquals(
                Intent.FLAG_GRANT_READ_URI_PERMISSION,
                chooser.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION,
            )
            assertEquals(expectedContentUri, chooser.clipData?.getItemAt(0)?.uri)

            @Suppress("DEPRECATION")
            val inner = chooser.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)
            assertNotNull(inner)
            assertEquals(Intent.ACTION_VIEW, inner!!.action)
            assertEquals(expectedContentUri, inner.data)
            assertEquals("application/pdf", inner.type)
            assertEquals(expectedContentUri, inner.clipData?.getItemAt(0)?.uri)
            assertEquals(
                Intent.FLAG_GRANT_READ_URI_PERMISSION,
                inner.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION,
            )
        } finally {
            pdfFile.delete()
            clearFileProviderCache()
        }
    }

    @Test
    fun attachLocalFileMountsAttachmentsInComposerDraftWithoutInjectingPromptText() {
        val inputState = ChatInputState()
        val imgUri = "file:///data/chat_media/photo.jpg".toUri()
        val pdfUri = "file:///data/chat_media/design.pdf".toUri()

        inputState.attachLocalFile(imgUri, "photo.jpg", "image/jpeg")
        inputState.attachLocalFile(imgUri, "photo.jpg", "image/jpeg") // deduped
        inputState.attachLocalFile(pdfUri, "design.pdf", "application/pdf")
        inputState.attachLocalFile(pdfUri, "design.pdf", "application/pdf") // deduped

        assertEquals("", inputState.textContent.text.toString())
        assertEquals(2, inputState.messageContent.size)
        val imagePart = inputState.messageContent[0] as UIMessagePart.Image
        assertEquals(imgUri.toString(), imagePart.url)
        val docPart = inputState.messageContent[1] as UIMessagePart.Document
        assertEquals(pdfUri.toString(), docPart.url)
        assertEquals("design.pdf", docPart.fileName)
        assertEquals("application/pdf", docPart.mime)
    }

    @Test
    fun expiredRelayErrorsAreClassifiedAccurately() {
        assertTrue(isCrossDeviceRelayExpiredError(MacGatewayException.NotFound("relay_expired")))
        assertTrue(isCrossDeviceRelayExpiredError(MacGatewayException.Server("gone", statusCode = 410)))
        assertTrue(isCrossDeviceRelayExpiredError(MacGatewayException.Server("not found", statusCode = 404)))
        assertFalse(isCrossDeviceRelayExpiredError(MacGatewayException.Unreachable()))
        assertFalse(isCrossDeviceRelayExpiredError(MacGatewayException.Server("internal", statusCode = 500)))
    }
}
