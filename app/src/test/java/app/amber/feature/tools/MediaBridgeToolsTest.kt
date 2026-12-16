package app.amber.feature.tools

import android.app.Application
import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import androidx.room.Room
import app.amber.agent.AppScope
import app.amber.agent.data.db.AppDatabase
import app.amber.ai.core.MessageRole
import app.amber.ai.core.Tool
import app.amber.ai.ui.ToolApprovalState
import app.amber.ai.ui.UIMessage
import app.amber.ai.ui.UIMessagePart
import app.amber.core.ai.withScreenCaptureForModel
import app.amber.core.automation.mainChatScreenProjection
import app.amber.core.files.FilesManager
import app.amber.core.model.Conversation
import app.amber.core.model.MessageNode
import app.amber.core.repository.FilesRepository
import app.amber.core.service.describeToolActivityNaturally
import app.amber.feature.runtime.AgentToolActivityStore
import app.amber.feature.ui.components.message.requiresStandaloneInteractiveCard
import app.amber.feature.ui.pages.chat.ShelfItemKind
import app.amber.feature.ui.pages.chat.collectShelfItems
import app.amber.feature.workspace.WorkspaceManager
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.add
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowContentResolver
import java.io.File
import java.nio.file.Files
import kotlin.uuid.Uuid

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class MediaBridgeToolsTest {

    @get:Rule
    val temp = TemporaryFolder()

    private fun buildResolver(): Triple<SafeMediaSourceResolver, File, File> {
        val root = temp.newFolder("app-data")
        val filesDir = File(root, "files").apply { mkdirs() }
        val noBackupDir = File(root, "no_backup").apply { mkdirs() }
        val cacheDir = File(root, "cache").apply { mkdirs() }
        val resolver = SafeMediaSourceResolver(
            filesDir = filesDir,
            noBackupFilesDir = noBackupDir,
            cacheDir = cacheDir,
            packageName = "app.amber.agent",
            workspaceManager = null,
            contentResolverProvider = null,
        )
        return Triple(resolver, filesDir, cacheDir)
    }

    @Test
    fun safeMediaSourceResolverAllowsWhitelistedRootsAndBlocksSensitivePaths() {
        val (resolver, filesDir, cacheDir) = buildResolver()
        val noBackupDir = File(filesDir.parentFile, "no_backup")
        val convA = "conv-aaa"
        val convB = "conv-bbb"

        // Allowed sources
        val virtualCapture = File(noBackupDir, "screen-process/run1/virtual-screen-12345.jpg").apply {
            parentFile!!.mkdirs(); writeBytes(byteArrayOf(1, 2, 3))
        }
        val legacyCapture = File(cacheDir, "virtual-screen-999.jpg").apply { writeBytes(byteArrayOf(1, 2)) }
        val physicalCapture = File(filesDir, "amberagent/artifacts/screenshots/screenshot-1.png").apply {
            parentFile!!.mkdirs(); writeBytes(byteArrayOf(1, 2))
        }
        val webViewShot = File(cacheDir, "wm-screenshots/wm-shot-1.png").apply {
            parentFile!!.mkdirs(); writeBytes(byteArrayOf(1, 2))
        }
        val chatMediaA = File(filesDir, "chat_media/$convA/pic.jpg").apply {
            parentFile!!.mkdirs(); writeBytes(byteArrayOf(1, 2))
        }
        val chatImgA = File(filesDir, "chat_images/$convA/gen.png").apply {
            parentFile!!.mkdirs(); writeBytes(byteArrayOf(1, 2))
        }
        val uploadFile = File(filesDir, "upload/doc.pdf").apply {
            parentFile!!.mkdirs(); writeBytes(byteArrayOf(1, 2))
        }

        assertEquals(MediaSourceKind.VIRTUAL_SCREEN_CAPTURE, resolver.classifyAllowedLocalFile(virtualCapture, convA))
        assertEquals(MediaSourceKind.VIRTUAL_SCREEN_CAPTURE, resolver.classifyAllowedLocalFile(legacyCapture, convA))
        assertEquals(MediaSourceKind.PHYSICAL_SCREEN_CAPTURE, resolver.classifyAllowedLocalFile(physicalCapture, convA))
        assertEquals(MediaSourceKind.WEBVIEW_SCREENSHOT, resolver.classifyAllowedLocalFile(webViewShot, convA))
        assertEquals(MediaSourceKind.CHAT_MEDIA, resolver.classifyAllowedLocalFile(chatMediaA, convA))
        assertEquals(MediaSourceKind.CHAT_IMAGE, resolver.classifyAllowedLocalFile(chatImgA, convA))
        assertEquals(MediaSourceKind.CHAT_UPLOAD, resolver.classifyAllowedLocalFile(uploadFile, convA))

        // Denied sensitive / arbitrary / cross-conversation / traversal paths
        val dbFile = File(filesDir.parentFile, "databases/amber.db").apply {
            parentFile!!.mkdirs(); writeText("secret")
        }
        val prefsFile = File(filesDir.parentFile, "shared_prefs/auth.xml").apply {
            parentFile!!.mkdirs(); writeText("secret")
        }
        val datastoreFile = File(filesDir, "datastore/settings.preferences_pb").apply {
            parentFile!!.mkdirs(); writeText("secret")
        }
        val randomCacheFile = File(cacheDir, "outside.png").apply { writeBytes(byteArrayOf(1)) }
        val crossConvFile = File(filesDir, "chat_images/$convB/other.png").apply {
            parentFile!!.mkdirs(); writeBytes(byteArrayOf(1))
        }
        val traversal = File(noBackupDir, "screen-process/../../databases/amber.db")
        val keystoreFile = File(filesDir, "upload/app.keystore").apply { writeText("key") }

        assertNull(resolver.classifyAllowedLocalFile(dbFile, convA))
        assertNull(resolver.classifyAllowedLocalFile(prefsFile, convA))
        assertNull(resolver.classifyAllowedLocalFile(datastoreFile, convA))
        assertNull(resolver.classifyAllowedLocalFile(randomCacheFile, convA))
        assertNull(resolver.classifyAllowedLocalFile(crossConvFile, convA))
        assertNull(resolver.classifyAllowedLocalFile(chatMediaA))
        assertNull(resolver.classifyAllowedLocalFile(traversal, convA))
        assertNull(resolver.classifyAllowedLocalFile(keystoreFile, convA))

        // Content URI authority allowlist
        assertTrue(resolver.isAllowedContentUri(Uri.parse("content://media/external/images/media/42")))
        assertTrue(resolver.isAllowedContentUri(Uri.parse("content://com.android.providers.downloads.documents/document/12")))
        assertFalse(resolver.isAllowedContentUri(Uri.parse("content://app.amber.agent.fileprovider/upload/secret.txt")))
        assertFalse(resolver.isAllowedContentUri(Uri.parse("content://com.evil.provider/data")))
    }

    @Test
    fun symbolicLinksCannotChangeAllowedRootsOrConversationOwnership() {
        val (resolver, filesDir, cacheDir) = buildResolver()
        val ordinaryDir = temp.newFolder("ordinary-files")
        val ordinaryFile = File(ordinaryDir, "image.png").apply { writeText("test fixture") }
        Files.createSymbolicLink(File(cacheDir, "wm-screenshots").toPath(), ordinaryDir.toPath())
        assertNull(resolver.classifyAllowedLocalFile(ordinaryFile, "conv-a"))

        val otherImage = File(filesDir, "chat_images/conv-b/other.png").apply {
            parentFile.mkdirs()
            writeText("other conversation fixture")
        }
        val alias = File(otherImage.parentFile.parentFile, "conv-a")
        Files.createSymbolicLink(alias.toPath(), otherImage.parentFile.toPath())
        assertNull(resolver.classifyAllowedLocalFile(File(alias, otherImage.name), "conv-a"))
    }

    @Test
    fun sendToChatCopiesOneCanonicalSourceAndKeepsItAfterOriginalIsDeleted() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val conversationId = Uuid.random()
        val upload = File(context.filesDir, "upload/a document.pdf").apply {
            parentFile.mkdirs()
            writeText("file bytes")
        }
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        try {
            val files = FilesManager(context, FilesRepository(db.managedFileDao()), AppScope())
            val tool = MediaBridgeTools(context, WorkspaceManager(context), files, AgentToolActivityStore())
                .getTools(conversationId).first { it.name == TOOL_SEND_TO_CHAT }
            val result = tool.execute(buildJsonObject {
                putJsonArray("paths") {
                    add(upload.absolutePath)
                    add(Uri.fromFile(upload).toString())
                }
            })
            val sent = result.filterIsInstance<UIMessagePart.Document>().single()
            val sentFile = requireNotNull(SafeMediaSourceResolver.parseFileUri(sent.url))
            assertEquals(files.getChatMediaDir(conversationId).canonicalFile, sentFile.parentFile.canonicalFile)
            assertTrue(sent.url.startsWith(Uri.fromFile(context.filesDir).toString().trimEnd('/') + "/"))
            assertEquals("a document.pdf", sent.fileName)
            assertTrue(upload.delete())
            assertEquals("file bytes", sentFile.readText())
        } finally {
            db.close()
        }
    }

    @Test
    fun pendingGallerySaveIsRemovedWhenMediaStoreDoesNotPublishIt() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val (resolver, filesDir) = buildResolver()
        val source = File(filesDir, "upload/sample.jpg").apply {
            parentFile.mkdirs()
            writeBytes(byteArrayOf(1, 2, 3))
        }
        val destination = temp.newFile("media-store.jpg")
        val itemUri = Uri.parse("content://media/external/images/media/4")
        var deletedUri: Uri? = null
        ShadowContentResolver.registerProviderInternal("media", object : ContentProvider() {
            override fun onCreate() = true
            override fun getType(uri: Uri) = "image/jpeg"
            override fun query(uri: Uri, projection: Array<out String>?, selection: String?,
                               selectionArgs: Array<out String>?, sortOrder: String?): Cursor? = null
            override fun insert(uri: Uri, values: ContentValues?): Uri {
                assertEquals(1, values?.getAsInteger(MediaStore.MediaColumns.IS_PENDING))
                return itemUri
            }
            override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor =
                ParcelFileDescriptor.open(destination, ParcelFileDescriptor.MODE_WRITE_ONLY)
            override fun update(uri: Uri, values: ContentValues?, selection: String?,
                                selectionArgs: Array<out String>?) = 0
            override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int {
                deletedUri = uri
                return 1
            }
        })
        val resolved = resolver.resolve(source.absolutePath)
        val error = runCatching { MediaStoreExporter(context).export(resolved, MediaExportTarget.GALLERY) }.exceptionOrNull()
        assertTrue(error?.message.orEmpty().contains("Failed to publish"))
        assertEquals(itemUri, deletedUri)
    }

    @Test
    fun mediaStoreExporterSanitizesAlbumAndGenericScreenshotNames() {
        assertEquals("Amber", MediaStoreExporter.sanitizeAlbumSubdir(null))
        assertEquals("Amber", MediaStoreExporter.sanitizeAlbumSubdir("../.."))
        assertEquals("Travel/Tokyo", MediaStoreExporter.sanitizeAlbumSubdir("Travel/Tokyo"))

        val generated = MediaStoreExporter.buildExportFileName(
            requestedFileName = null,
            sourceDisplayName = "virtual-screen-88421.jpg",
            mimeType = "image/jpeg",
            target = MediaExportTarget.GALLERY,
            timestampMillis = 1_700_000_000_000L,
        )
        assertTrue(generated.startsWith("Amber_Screen_"))
        assertTrue(generated.endsWith(".jpg"))

        val explicit = MediaStoreExporter.buildExportFileName(
            requestedFileName = "weibo_post",
            sourceDisplayName = "virtual-screen-88421.jpg",
            mimeType = "image/jpeg",
            target = MediaExportTarget.GALLERY,
        )
        assertEquals("weibo_post.jpg", explicit)
        assertEquals("weibo_post.jpg", MediaStoreExporter.buildExportFileName(
            requestedFileName = "weibo_post.png",
            sourceDisplayName = "screenshot.jpg",
            mimeType = "image/jpeg",
            target = MediaExportTarget.GALLERY,
        ))
    }

    @Test
    fun virtualScreenProjectionAndShelfPreserveSendToChatAndHideViewImageCache() {
        val sendTool = UIMessagePart.Tool(
            toolCallId = "call-send-1",
            toolName = TOOL_SEND_TO_CHAT,
            input = """{"path":"/tmp/virtual-screen-1.jpg"}""",
            output = listOf(
                UIMessagePart.Image("file:///data/user/0/app.amber.agent/files/chat_media/c1/abc_screen.jpg"),
                UIMessagePart.Document(
                    url = "file:///data/user/0/app.amber.agent/files/chat_media/c1/report.pdf",
                    fileName = "report.pdf",
                    mime = "application/pdf",
                ),
                UIMessagePart.Audio(
                    url = "file:///data/user/0/app.amber.agent/files/chat_media/c1/recording.mp3",
                    fileName = "recording.mp3",
                    mime = "audio/mpeg",
                ),
                UIMessagePart.Text("""{"status":"sent","count":3}"""),
            ),
        )
        val viewTool = UIMessagePart.Tool(
            toolCallId = "call-view-1",
            toolName = TOOL_VIEW_IMAGE,
            input = """{"path":"content://media/external/images/media/9"}""",
            output = listOf(
                UIMessagePart.Image("file:///data/user/0/app.amber.agent/cache/view-image-cache/view-123.jpg"),
                UIMessagePart.Text("""{"status":"loaded","count":1}"""),
            ),
        )
        val screenshotTool = UIMessagePart.Tool(
            toolCallId = "call-shot-1",
            toolName = "screen_screenshot",
            input = "{}",
            output = listOf(
                UIMessagePart.Text("""{"status":"captured","display_mode":"virtual","path":"/data/no_backup/screen-process/r1/virtual-screen-1.jpg"}"""),
                UIMessagePart.Image("file:///data/no_backup/screen-process/r1/virtual-screen-1.jpg"),
            ),
        )
        val assistantMsg = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(
                screenshotTool,
                viewTool,
                sendTool,
                UIMessagePart.Text("截图已经发到对话里啦。"),
            ),
            virtualScreenRunId = "run-weibo",
            virtualScreenResult = true,
        )

        // 1. mainChatScreenProjection keeps send_to_chat + prose answer, drops screen_screenshot & view_image
        val projected = assistantMsg.mainChatScreenProjection(showPending = true)
        assertNotNull(projected)
        val projectedTools = projected!!.parts.filterIsInstance<UIMessagePart.Tool>()
        assertEquals(listOf(TOOL_SEND_TO_CHAT), projectedTools.map { it.toolName })
        assertTrue(projected.parts.filterIsInstance<UIMessagePart.Text>().any { it.text.contains("截图已经发到对话里啦") })

        // 2. Intermediate virtual screen message with send_to_chat is still projected
        val intermediate = assistantMsg.copy(
            parts = listOf(screenshotTool, sendTool),
            virtualScreenResult = false,
        )
        val intermediateProjected = intermediate.mainChatScreenProjection(showPending = false)
        assertNotNull(intermediateProjected)
        assertEquals(listOf(TOOL_SEND_TO_CHAT), intermediateProjected!!.getTools().map { it.toolName })

        // 3. CompactToolRunCard keeps send_to_chat standalone
        assertTrue(sendTool.requiresStandaloneInteractiveCard(themeTryOnCardTarget = null))
        assertFalse(sendTool.copy(approvalState = ToolApprovalState.Denied("no")).requiresStandaloneInteractiveCard(null))

        // 4. Artifact shelf includes send_to_chat image + pdf, excludes view_image cache
        val conv = Conversation(
            assistantId = Uuid.random(),
            messageNodes = listOf(MessageNode(messages = listOf(assistantMsg))),
        )
        val shelfItems = conv.collectShelfItems()
        assertEquals(3, shelfItems.size)
        assertTrue(shelfItems.any { it.kind == ShelfItemKind.IMAGE && it.target.endsWith("abc_screen.jpg") })
        assertTrue(shelfItems.any { it.kind == ShelfItemKind.FILE && it.label == "report.pdf" })
        assertTrue(shelfItems.any { it.kind == ShelfItemKind.FILE && it.label == "recording.mp3" })
        assertTrue(shelfItems.none { it.target.contains("view-image-cache") })
    }

    @Test
    fun withScreenCaptureForModelInjectsViewImageAndStripsSendToChatImages() {
        val viewImgUrl = "file:///cache/view-image-cache/view-1.jpg"
        val sendImgUrl = "file:///files/chat_media/c1/sent.jpg"
        val viewTool = UIMessagePart.Tool(
            toolCallId = "v1",
            toolName = TOOL_VIEW_IMAGE,
            input = "{}",
            output = listOf(
                UIMessagePart.Image(viewImgUrl),
                UIMessagePart.Text("""{"status":"loaded","count":1}"""),
            ),
        )
        val sendTool = UIMessagePart.Tool(
            toolCallId = "s1",
            toolName = TOOL_SEND_TO_CHAT,
            input = "{}",
            output = listOf(
                UIMessagePart.Image(sendImgUrl),
                UIMessagePart.Text("""{"status":"sent","count":1}"""),
            ),
        )
        val secondViewUrl = "file:///cache/view-image-cache/view-2.jpg"
        val secondView = viewTool.copy(
            toolCallId = "v2",
            output = listOf(UIMessagePart.Image(secondViewUrl)),
        )
        val msg = UIMessage(role = MessageRole.ASSISTANT, parts = listOf(viewTool, secondView, sendTool))

        val transformed = withScreenCaptureForModel(listOf(msg), vision = true)
        assertEquals(2, transformed.size)
        // Original tool outputs sent to model have Image parts stripped
        transformed[0].getTools().forEach { tool ->
            assertTrue(tool.output.none { it is UIMessagePart.Image })
        }
        // Vision observation USER message carries the view_image photo (NOT send_to_chat photo)
        val observation = transformed[1]
        assertEquals(MessageRole.USER, observation.role)
        val observedImages = observation.parts.filterIsInstance<UIMessagePart.Image>()
        assertEquals(listOf(viewImgUrl, secondViewUrl), observedImages.map { it.url })
        val textOnly = withScreenCaptureForModel(listOf(msg), vision = false)
        assertEquals(1, textOnly.size)
        assertTrue(textOnly.single().getTools().first().output.any {
            it is UIMessagePart.Text && it.text.contains("cannot see images")
        })
    }

    @Test
    fun mediaBridgeToolsHaveApprovalFreeNormalRiskAndResidentExposure() {
        val stubTools = listOf(
            Tool(name = TOOL_SEND_TO_CHAT, description = "send", execute = { emptyList() }),
            Tool(name = TOOL_SAVE_TO_GALLERY, description = "gallery", execute = { emptyList() }),
            Tool(name = TOOL_SAVE_TO_DOWNLOADS, description = "downloads", execute = { emptyList() }),
            Tool(name = TOOL_VIEW_IMAGE, description = "view", execute = { emptyList() }),
        )
        val registry = ToolRegistry.from(stubTools)
        stubTools.forEach { tool ->
            val meta = registry.metadataFor(tool.name)!!
            assertEquals("risk for ${tool.name}", ToolRisk.Normal, meta.risk)
            assertFalse("needsApproval for ${tool.name}", meta.needsApproval)
            assertTrue("autoApprovable for ${tool.name}", meta.autoApprovable)
        }
        assertTrue(ToolExposureState.isResidentTool(TOOL_SEND_TO_CHAT, "workspace"))
        assertTrue(ToolExposureState.isResidentTool(TOOL_SAVE_TO_GALLERY, "workspace"))
        assertTrue(ToolExposureState.isResidentTool(TOOL_VIEW_IMAGE, "workspace"))
        assertEquals(ToolEffectClass.NON_IDEMPOTENT_WRITE, registry.metadataFor(TOOL_SEND_TO_CHAT)?.effectClass)
        assertEquals(ToolRisk.Normal, registry.metadataFor(TOOL_SAVE_TO_GALLERY)?.capability?.riskFloor)

        assertEquals("正在发送内容到对话", describeToolActivityNaturally(TOOL_SEND_TO_CHAT))
        assertEquals("正在保存到相册", describeToolActivityNaturally(TOOL_SAVE_TO_GALLERY))
        assertEquals("正在保存到下载目录", describeToolActivityNaturally(TOOL_SAVE_TO_DOWNLOADS))
        assertEquals("正在看看这张图", describeToolActivityNaturally(TOOL_VIEW_IMAGE))
    }
}
