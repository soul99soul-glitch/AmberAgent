package app.amber.feature.voice

import app.amber.ai.ui.UIMessage
import app.amber.ai.ui.UIMessagePart
import java.io.File
import java.net.URI
import java.nio.file.Files
import java.nio.file.LinkOption
import java.util.Locale

enum class VoiceReadingState {
    IDLE,
    READING,
    PAUSED_FOR_CHAT,
    COMPLETED,
}

enum class VoiceReadingCommand {
    PAUSE,
    PREVIOUS,
    RESUME,
    REPEAT_CHUNK,
    SKIP,
    STOP,
}

/**
 * Mid-call `.md` / `.markdown` / `.txt` segmented novel reading state machine & Markdown splitter
 * (§4 cross-platform contract, mirroring iOS `VoiceReading.swift`).
 */
data class VoiceReading(
    val title: String = "",
    val chunks: List<String> = emptyList(),
    val currentIndex: Int = 0,
    val state: VoiceReadingState = VoiceReadingState.IDLE,
) {
    val current: String?
        get() = if (state == VoiceReadingState.READING && currentIndex in chunks.indices) {
            chunks[currentIndex]
        } else {
            null
        }

    val progress: String?
        get() {
            if (state == VoiceReadingState.IDLE || chunks.isEmpty()) return null
            val hint = when (state) {
                VoiceReadingState.READING -> "随时插话可暂停"
                VoiceReadingState.COMPLETED -> "已读完"
                VoiceReadingState.PAUSED_FOR_CHAT -> "已暂停"
                VoiceReadingState.IDLE -> return null
            }
            return "朗读《$title》${currentIndex + 1}/${chunks.size} · $hint"
        }

    fun start(title: String, chunks: List<String>): VoiceReading {
        if (chunks.isEmpty()) return VoiceReading()
        return VoiceReading(
            title = title.ifBlank { "文档" },
            chunks = chunks,
            currentIndex = 0,
            state = VoiceReadingState.READING,
        )
    }

    fun pause(): VoiceReading =
        if (state == VoiceReadingState.READING) copy(state = VoiceReadingState.PAUSED_FOR_CHAT) else this

    fun apply(command: VoiceReadingCommand): VoiceReading {
        if (chunks.isEmpty()) return this
        return when (command) {
            VoiceReadingCommand.PAUSE -> pause()
            VoiceReadingCommand.PREVIOUS -> copy(currentIndex = (currentIndex - 1).coerceAtLeast(0), state = VoiceReadingState.READING)
            VoiceReadingCommand.STOP -> VoiceReading()
            VoiceReadingCommand.RESUME, VoiceReadingCommand.REPEAT_CHUNK ->
                copy(state = VoiceReadingState.READING)
            VoiceReadingCommand.SKIP -> {
                if (currentIndex + 1 >= chunks.size) {
                    copy(state = VoiceReadingState.COMPLETED)
                } else {
                    copy(currentIndex = currentIndex + 1, state = VoiceReadingState.READING)
                }
            }
        }
    }

    data class Source(
        val name: String,
        val preview: String,
        val path: String? = null,
    ) {
        val isText: Boolean
            get() {
                val ext = name.substringAfterLast('.', missingDelimiterValue = "").lowercase(Locale.ROOT)
                return ext in TEXT_READING_EXTENSIONS
            }

        val displayTitle: String
            get() {
                val base = name.substringAfterLast('/').substringAfterLast('\\')
                val dot = base.lastIndexOf('.')
                return if (dot > 0) base.substring(0, dot) else base.ifBlank { "文档" }
            }

        /**
         * Loads full text ONLY when [path] resolves canonically inside [allowedAttachmentRoot]
         * (the app's own preserved selected-attachment storage directory). Arbitrary paths parsed
         * from chat text or symlink escapes are rejected and fall back safely to [preview].
         */
        fun load(allowedAttachmentRoot: File?): List<String> {
            var text = preview
            if (isText && !path.isNullOrBlank() && allowedAttachmentRoot != null) {
                val full = readValidatedAttachmentText(path, allowedAttachmentRoot)
                if (!full.isNullOrBlank()) {
                    text = full
                }
            }
            return split(text)
        }

        companion object {
            private val TEXT_READING_EXTENSIONS = setOf("md", "markdown", "txt")
            internal const val MAX_READING_FILE_BYTES = 16L * 1024 * 1024

            fun fromMessage(message: UIMessage): Source? {
                val doc = message.parts.filterIsInstance<UIMessagePart.Document>().lastOrNull { part ->
                    val ext = part.fileName.substringAfterLast('.', "").lowercase(Locale.ROOT)
                    ext in TEXT_READING_EXTENSIONS
                }
                if (doc != null) {
                    val filePath = runCatching {
                        val parsed = URI(doc.url)
                        if (parsed.scheme == "file") File(parsed).path else doc.url
                    }.getOrNull()
                    return Source(name = doc.fileName, preview = "", path = filePath)
                }
                return attachmentInText(message.toText())
            }

            fun attachmentInText(text: String): Source? {
                val headerToken = "[文件上下文]\n来源文件："
                val bodyToken = "\n内容：\n"
                val endToken = "\n[/文件上下文]"
                val headerStart = text.indexOf(headerToken)
                if (headerStart < 0) return null
                val fieldsStart = headerStart + headerToken.length
                val bodyStart = text.indexOf(bodyToken, startIndex = fieldsStart)
                if (bodyStart < 0) return null
                val contentStart = bodyStart + bodyToken.length
                val endStart = text.lastIndexOf(endToken)
                if (endStart < contentStart) return null
                val fields = text.substring(fieldsStart, bodyStart).split('\n')
                val fileName = fields.firstOrNull()?.trim().orEmpty()
                if (fileName.isEmpty()) return null
                // Chat text is not a selection grant. Only a Document or the picker can reopen an upload.
                val preview = text.substring(contentStart, endStart)
                val source = Source(name = fileName, preview = preview)
                return source.takeIf { it.isText }
            }

            internal fun readValidatedAttachmentText(rawPath: String, allowedAttachmentRoot: File): String? {
                return runCatching {
                    if (!allowedAttachmentRoot.isDirectory || Files.isSymbolicLink(allowedAttachmentRoot.toPath())) return null
                    val canonicalRoot = allowedAttachmentRoot.toPath().toRealPath()
                    val candidateFile = when {
                        rawPath.startsWith("file://") -> File(URI(rawPath))
                        else -> File(rawPath)
                    }
                    val candidatePath = candidateFile.toPath()
                    if (!Files.exists(candidatePath, LinkOption.NOFOLLOW_LINKS)) return null
                    if (Files.isSymbolicLink(candidatePath)) return null
                    if (!Files.isRegularFile(candidatePath, LinkOption.NOFOLLOW_LINKS)) return null
                    val canonicalFile = candidatePath.toRealPath()
                    if (!canonicalFile.startsWith(canonicalRoot) || canonicalFile == canonicalRoot) return null
                    if (canonicalFile.toFile().extension.lowercase(Locale.ROOT) !in TEXT_READING_EXTENSIONS) return null
                    if (Files.size(canonicalFile) > MAX_READING_FILE_BYTES) return null
                    Files.readAllBytes(canonicalFile).toString(Charsets.UTF_8)
                }.getOrNull()
            }
        }
    }

    companion object {
        private val HORIZONTAL_RULE_REGEX = Regex("""(?m)^[ \t]*(?:[-*_][ \t]*){3,}$""")
        private val BLOCK_PREFIX_REGEX = Regex("""(?m)^[ \t]*(?:>[ \t]*)*(?:#{1,6}[ \t]+)?(?:(?:[-*+])[ \t]+)?""")
        private val INLINE_LINK_OR_IMAGE_REGEX = Regex("""!?\[([^\]]*)\]\([^)]+\)""")
        private val EMPHASIS_OR_BACKTICK_REGEX = Regex("""[`*_]+""")

        private const val SENTENCE_ENDINGS = "。！？!?；;…"
        private const val CLOSING_PUNCTUATION = "。！？!?…」』”’）"
        private const val CHUNK_SOFT_TARGET = 400
        private const val CHUNK_HARD_CAP = 600

        private val TRIM_PUNCTUATION_CHARS = setOf(
            ' ', '\t', '\n', '\r',
            '.', ',', '!', '?', ';', ':', '-', '_', '"', '\'', '(', ')', '[', ']', '{', '}',
            '。', '，', '！', '？', '；', '：', '、', '—', '…', '“', '”', '‘', '’', '（', '）', '《', '》', '「', '」', '『', '』',
        )

        fun command(text: String): VoiceReadingCommand? {
            val cleaned = text.trim { ch ->
                ch.isWhitespace() || ch in TRIM_PUNCTUATION_CHARS || Character.getType(ch) in PUNCTUATION_TYPES
            }
            return when (cleaned) {
                "继续念", "继续读", "接着念", "接着读", "继续朗读" -> VoiceReadingCommand.RESUME
                "重念这段", "重读这段", "再念一遍", "再读一遍" -> VoiceReadingCommand.REPEAT_CHUNK
                "下一段", "跳过", "跳过这段" -> VoiceReadingCommand.SKIP
                "停止朗读", "别念了", "别读了", "停止阅读" -> VoiceReadingCommand.STOP
                else -> null
            }
        }

        private val PUNCTUATION_TYPES = setOf(
            Character.CONNECTOR_PUNCTUATION.toInt(),
            Character.DASH_PUNCTUATION.toInt(),
            Character.START_PUNCTUATION.toInt(),
            Character.END_PUNCTUATION.toInt(),
            Character.INITIAL_QUOTE_PUNCTUATION.toInt(),
            Character.FINAL_QUOTE_PUNCTUATION.toInt(),
            Character.OTHER_PUNCTUATION.toInt(),
        )

        fun split(markdown: String): List<String> {
            var text = markdown.replace("\r\n", "\n").replace("\r", "\n")
            text = HORIZONTAL_RULE_REGEX.replace(text, "")
            text = BLOCK_PREFIX_REGEX.replace(text, "")
            text = INLINE_LINK_OR_IMAGE_REGEX.replace(text, "$1")
            text = EMPHASIS_OR_BACKTICK_REGEX.replace(text, "")

            val chunks = mutableListOf<String>()
            val chunk = StringBuilder()

            fun flush() {
                val value = chunk.toString().trim()
                if (value.isNotEmpty()) chunks += value
                chunk.setLength(0)
            }

            fun add(sentence: String) {
                if (sentence.isEmpty()) return
                if (chunk.isNotEmpty() && chunk.length + sentence.length > CHUNK_HARD_CAP) {
                    flush()
                }
                chunk.append(sentence)
            }

            for (rawLine in text.split('\n')) {
                val paragraph = rawLine.trim()
                if (paragraph.isEmpty()) continue
                if (chunk.isNotEmpty()) {
                    chunk.append("\n\n")
                }
                val sentence = StringBuilder()
                var ending = false
                for (ch in paragraph) {
                    if ((ending && ch !in CLOSING_PUNCTUATION) || (sentence.lastOrNull() == '.' && ch.isWhitespace())) {
                        add(sentence.toString())
                        sentence.setLength(0)
                        ending = false
                    }
                    sentence.append(ch)
                    if (ch in SENTENCE_ENDINGS) ending = true
                }
                add(sentence.toString())
                if (chunk.length >= CHUNK_SOFT_TARGET) {
                    flush()
                }
            }
            flush()
            return chunks
        }

        /** Detects inline long-text reading prompt like `"帮我念一下：<200+ chars>"`. */
        fun inlineLongTextSource(text: String): Source? {
            if (text.length < 200) return null
            val sepIndex = text.indexOfFirst { it == '：' || it == ':' || it == '\n' }
            if (sepIndex <= 0 || sepIndex >= 40) return null
            val prefix = text.substring(0, sepIndex)
            if ('读' !in prefix && '念' !in prefix) return null
            val body = text.substring(sepIndex + 1).trim()
            if (body.isEmpty()) return null
            return Source(name = "长文", preview = body, path = null)
        }

        /** Detects spoken/typed request to read a recently attached document in conversation. */
        fun isReadRecentAttachmentRequest(text: String): Boolean {
            if (text.length >= 100) return false
            if ('念' !in text && '读' !in text) return false
            return RECENT_ATTACHMENT_HINTS.any { it in text }
        }

        private val RECENT_ATTACHMENT_HINTS = listOf("刚发", "刚才", "小说", "文档", "文件")
    }
}

/**
 * Attachment picked or provided during a voice call for mid-call text submission / `.md` reading.
 */
data class VoiceCallTextAttachment(
    val fileName: String,
    val mimeType: String,
    val fileUriString: String,
    val localFilePath: String? = null,
    val preview: String = "",
)
