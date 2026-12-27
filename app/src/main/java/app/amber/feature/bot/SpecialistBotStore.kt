package app.amber.feature.bot

import android.content.Context
import android.util.Log
import androidx.compose.runtime.Immutable
import app.amber.feature.prompts.AgentSoulStore
import app.amber.feature.prompts.detectAvatarMediaFormat
import java.io.File
import java.io.IOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlin.uuid.Uuid

private val SpecialistBotJson = Json {
    ignoreUnknownKeys = true
    encodeDefaults = true
}

/**
 * Persistent profile for an optional on-device Specialist Bot (专职小 Bot).
 *
 * The main persona is always owned exclusively by [app.amber.agent.PersonalAgentMainSessionStore]
 * + [AgentSoulStore] and is never stored in this list.
 */
@Immutable
@Serializable
data class SpecialistBot(
    val id: String,
    val name: String,
    val avatarEmoji: String = SpecialistBotStore.DEFAULT_AVATAR_EMOJI,
    val tagline: String = "",
    val instructions: String = "",
    val conversationId: String,
    val createdAtMs: Long = 0L,
    val updatedAtMs: Long = 0L,
    val unreadCount: Int = 0,
    val lastMessagePreview: String = "",
    val lastMessageAtMs: Long = 0L,
    val avatarPath: String? = null,
    val modelId: String? = null,
    val pinned: Boolean = false,
    val archived: Boolean = false,
)

@Serializable
private data class PersistedSpecialistBotEnvelope(
    val version: Int = 1,
    val bots: List<SpecialistBot> = emptyList(),
)

/**
 * Atomic JSON file-backed store for on-device Specialist Bots (zero Room migration).
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SpecialistBotStore(
    private val storageFile: File? = null,
    private val clock: () -> Long = { System.currentTimeMillis() },
    private val idGenerator: () -> String = { Uuid.random().toString() },
    private val asyncPersist: Boolean = false,
    persistDispatcher: CoroutineDispatcher = Dispatchers.IO.limitedParallelism(1),
) {
    constructor(
        context: Context,
        clock: () -> Long = { System.currentTimeMillis() },
        asyncPersist: Boolean = true,
    ) : this(
        storageFile = File(File(context.filesDir, DIRECTORY_NAME), FILE_NAME),
        clock = clock,
        asyncPersist = asyncPersist,
    )

    private val lock = Any()
    private val persistLock = Any()
    private val writerLock = Any()
    private val avatarDir = storageFile?.absoluteFile?.parentFile?.resolve("avatars")
    private val persistScope: CoroutineScope? = if (asyncPersist && storageFile != null) {
        CoroutineScope(SupervisorJob() + persistDispatcher)
    } else {
        null
    }
    private var pendingPersistBots: List<SpecialistBot>? = null
    private var persistJob: Job? = null
    private val _bots: MutableStateFlow<List<SpecialistBot>>
    val bots: StateFlow<List<SpecialistBot>>

    private val _activeViewedConversationId = MutableStateFlow<String?>(null)
    val activeViewedConversationId: StateFlow<String?> = _activeViewedConversationId.asStateFlow()

    /** Per-bot recent assistant message IDs already counted, ensuring idempotent unread tracking. */
    private val recordedReplyMessageIds = HashMap<String, ArrayDeque<String>>()

    init {
        val loaded = loadFromDisk()
        _bots = MutableStateFlow(loaded)
        bots = _bots.asStateFlow()
    }

    fun list(): List<SpecialistBot> = synchronized(lock) { _bots.value.visibleBots() }

    fun findById(id: String?): SpecialistBot? {
        val clean = id?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        return synchronized(lock) {
            _bots.value.firstOrNull { it.id == clean }
        }
    }

    fun findByConversationId(conversationId: String?): SpecialistBot? {
        val clean = conversationId?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        return synchronized(lock) {
            _bots.value.firstOrNull { it.conversationId == clean }
        }
    }

    fun findByIdOrName(query: String?): SpecialistBot? {
        val clean = query?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        return synchronized(lock) {
            val current = _bots.value
            current.firstOrNull { it.id == clean }
                ?: current.firstOrNull { it.name.equals(clean, ignoreCase = true) }
        }
    }

    fun create(
        name: String,
        instructions: String,
        avatarEmoji: String = DEFAULT_AVATAR_EMOJI,
        tagline: String = "",
        avatarBytes: ByteArray? = null,
    ): SpecialistBot = synchronized(lock) {
        val cleanName = clamp(name.trim(), MAX_NAME_LENGTH)
        require(cleanName.isNotEmpty()) { "Bot 名称不能为空" }
        require(!isReservedMainName(cleanName)) { "名称「$cleanName」为主化身保留名称，请换一个专职名称" }
        require(_bots.value.none { it.name.equals(cleanName, ignoreCase = true) }) {
            "已存在同名专职 Bot「$cleanName」"
        }
        val cleanInstructions = clamp(instructions.trim(), MAX_INSTRUCTIONS_LENGTH)
        require(cleanInstructions.isNotEmpty()) { "Bot 职责说明不能为空" }
        val cleanEmoji = normalizeEmoji(avatarEmoji)
        val cleanTagline = clamp(tagline.trim(), MAX_TAGLINE_LENGTH)
        val now = clock()
        val bot = SpecialistBot(
            id = idGenerator(),
            name = cleanName,
            avatarEmoji = cleanEmoji,
            tagline = cleanTagline,
            instructions = cleanInstructions,
            conversationId = generateValidUuid(),
            createdAtMs = now,
            updatedAtMs = now,
            unreadCount = 0,
            lastMessagePreview = "",
            lastMessageAtMs = 0L,
        )
        val created = bot.copy(avatarPath = avatarBytes?.let(::writeAvatar))
        commitProfile(_bots.value + created, null, created.avatarPath)
        created
    }

    fun update(
        id: String,
        name: String? = null,
        avatarEmoji: String? = null,
        tagline: String? = null,
        instructions: String? = null,
        avatarBytes: ByteArray? = null,
        clearAvatar: Boolean = false,
        modelId: String? = null,
        pinned: Boolean? = null,
        archived: Boolean? = null,
    ): SpecialistBot? = synchronized(lock) {
        val currentList = _bots.value
        val existingIndex = currentList.indexOfFirst { it.id == id }
        if (existingIndex < 0) return@synchronized null
        val existing = currentList[existingIndex]

        val resolvedName = if (name != null) {
            val clean = clamp(name.trim(), MAX_NAME_LENGTH)
            require(clean.isNotEmpty()) { "Bot 名称不能为空" }
            require(!isReservedMainName(clean)) { "名称「$clean」为主化身保留名称，请换一个专职名称" }
            require(currentList.none { it.id != id && it.name.equals(clean, ignoreCase = true) }) {
                "已存在同名专职 Bot「$clean」"
            }
            clean
        } else {
            existing.name
        }
        val resolvedEmoji = avatarEmoji?.let(::normalizeEmoji) ?: existing.avatarEmoji
        val resolvedTagline = tagline?.let { clamp(it.trim(), MAX_TAGLINE_LENGTH) } ?: existing.tagline
        val resolvedInstructions = if (instructions != null) {
            val clean = clamp(instructions.trim(), MAX_INSTRUCTIONS_LENGTH)
            require(clean.isNotEmpty()) { "Bot 职责说明不能为空" }
            clean
        } else {
            existing.instructions
        }

        require(avatarBytes == null || !clearAvatar)
        val updated = existing.copy(
            modelId = (modelId ?: existing.modelId)?.ifBlank { null },
            pinned = pinned ?: existing.pinned,
            archived = archived ?: existing.archived,
            avatarPath = when {
                clearAvatar -> null
                avatarBytes != null -> writeAvatar(avatarBytes)
                else -> existing.avatarPath
            },
            name = resolvedName,
            avatarEmoji = resolvedEmoji,
            tagline = resolvedTagline,
            instructions = resolvedInstructions,
            updatedAtMs = clock(),
        )
        if (updated.modelId == existing.modelId &&
            updated.pinned == existing.pinned &&
            updated.archived == existing.archived &&
            updated.name == existing.name &&
            updated.avatarEmoji == existing.avatarEmoji &&
            updated.avatarPath == existing.avatarPath &&
            updated.tagline == existing.tagline &&
            updated.instructions == existing.instructions
        ) {
            return@synchronized existing
        }
        val nextList = currentList.toMutableList().apply { set(existingIndex, updated) }
        commitProfile(nextList, existing.avatarPath, updated.avatarPath)
        updated
    }

    fun delete(id: String): SpecialistBot? = synchronized(lock) {
        val existing = _bots.value.firstOrNull { it.id == id } ?: return@synchronized null
        commitProfile(_bots.value.filterNot { it.id == id }, existing.avatarPath, null)
        recordedReplyMessageIds.remove(id)
        if (_activeViewedConversationId.value == existing.conversationId) {
            _activeViewedConversationId.value = null
        }
        existing
    }

    fun setActiveViewedConversation(conversationId: String?) {
        val clean = conversationId?.trim()?.takeIf { it.isNotEmpty() }
        synchronized(lock) {
            _activeViewedConversationId.value = clean
            if (clean != null) {
                markReadAtIndexLocked(_bots.value.indexOfFirst { it.conversationId == clean })
            }
        }
    }

    fun clearActiveViewedConversation(conversationId: String?) {
        val clean = conversationId?.trim()?.takeIf { it.isNotEmpty() } ?: return
        synchronized(lock) {
            if (_activeViewedConversationId.value == clean) {
                _activeViewedConversationId.value = null
            }
        }
    }

    fun isConversationCurrentlyViewed(conversationId: String): Boolean = synchronized(lock) {
        _activeViewedConversationId.value == conversationId
    }

    fun markRead(botId: String): Boolean = synchronized(lock) {
        markReadAtIndexLocked(_bots.value.indexOfFirst { it.id == botId })
    }

    fun markReadByConversationId(conversationId: String): Boolean = synchronized(lock) {
        markReadAtIndexLocked(_bots.value.indexOfFirst { it.conversationId == conversationId })
    }

    private fun markReadAtIndexLocked(index: Int): Boolean {
        val currentList = _bots.value
        if (index < 0) return false
        val existing = currentList[index]
        if (existing.unreadCount == 0) return false
        val nextList = currentList.toMutableList().apply {
            set(index, existing.copy(unreadCount = 0))
        }
        return tryCommitReplyStateLocked(nextList)
    }

    /**
     * Updates [lastMessagePreview] / [lastMessageAtMs] and increments [SpecialistBot.unreadCount]
     * when the user is not currently viewing this bot's conversation.
     *
     * Idempotent per [messageId] so callers across run hooks and relay routers never double-count.
     */
    fun recordIncomingReply(
        conversationId: String,
        preview: String,
        timestampMs: Long = clock(),
        messageId: String? = null,
        incrementUnreadIfNotViewed: Boolean = true,
    ): SpecialistBot? = synchronized(lock) {
        val currentList = _bots.value
        val index = currentList.indexOfFirst { it.conversationId == conversationId }
        if (index < 0) return@synchronized null
        val existing = currentList[index]

        val normalizedMessageId = messageId?.trim()?.takeIf { it.isNotEmpty() }
        if (normalizedMessageId != null && recordedReplyMessageIds[existing.id]?.contains(normalizedMessageId) == true) {
            return@synchronized existing
        }

        val shouldIncrementUnread = incrementUnreadIfNotViewed &&
            _activeViewedConversationId.value != conversationId
        val updated = existing.copy(
            unreadCount = if (shouldIncrementUnread) existing.unreadCount + 1 else existing.unreadCount,
            lastMessagePreview = if (timestampMs >= existing.lastMessageAtMs) {
                sanitizePreview(preview).ifEmpty { existing.lastMessagePreview }
            } else {
                existing.lastMessagePreview
            },
            lastMessageAtMs = maxOf(existing.lastMessageAtMs, timestampMs),
        )
        if (updated != existing) {
            val nextList = currentList.toMutableList().apply { set(index, updated) }
            if (!tryCommitReplyStateLocked(nextList)) return@synchronized null
        }
        if (normalizedMessageId != null) {
            val recentIds = recordedReplyMessageIds.getOrPut(existing.id) { ArrayDeque() }
            recentIds.addLast(normalizedMessageId)
            if (recentIds.size > MAX_DEDUP_MESSAGE_IDS) recentIds.removeFirst()
        }
        updated
    }

    fun hasUnreadExcluding(currentConversationId: String?): Boolean = synchronized(lock) {
        _bots.value.any { !it.archived && it.conversationId != currentConversationId && it.unreadCount > 0 }
    }

    private fun generateValidUuid(): String {
        val candidate = idGenerator()
        return if (runCatching { Uuid.parse(candidate) }.isSuccess) {
            candidate
        } else {
            Uuid.random().toString()
        }
    }

    private fun loadFromDisk(): List<SpecialistBot> {
        val file = storageFile ?: return emptyList()
        if (!file.exists()) return emptyList()
        return runCatching {
            val envelope = SpecialistBotJson.decodeFromString(
                PersistedSpecialistBotEnvelope.serializer(),
                file.readText(),
            )
            envelope.bots
                .filter { it.id.isNotBlank() && it.name.isNotBlank() && it.conversationId.isNotBlank() }
                .distinctBy { it.id }
                .map { bot ->
                    bot.copy(
                        avatarEmoji = normalizeEmoji(bot.avatarEmoji),
                        avatarPath = bot.avatarPath?.takeIf { path ->
                            val file = File(path)
                            file.parentFile == avatarDir && file.name.startsWith("avatar-") && file.isFile
                        },
                        unreadCount = bot.unreadCount.coerceAtLeast(0),
                    )
                }
        }.getOrDefault(emptyList())
    }

    internal suspend fun awaitFlushed() {
        while (true) {
            val active = synchronized(persistLock) { persistJob } ?: return
            active.join()
            val hasMore = synchronized(persistLock) { pendingPersistBots != null || persistJob?.isActive == true }
            if (!hasMore) return
        }
    }

    private fun writeAvatar(bytes: ByteArray): String {
        val dir = avatarDir ?: throw IOException("Missing bot storage")
        val format = detectAvatarMediaFormat(bytes) ?: throw IOException("Unsupported avatar")
        Files.createDirectories(dir.toPath())
        // A new filename keeps Coil caches and the previous committed profile valid until replacement.
        val file = File.createTempFile("avatar-", ".${format.extension}", dir)
        try {
            file.outputStream().use {
                it.write(bytes)
                it.fd.sync()
            }
            return file.absolutePath
        } catch (error: IOException) {
            file.delete()
            throw error
        }
    }

    private fun commitProfile(next: List<SpecialistBot>, oldPath: String?, newPath: String?) {
        if (oldPath == newPath) return commitLocked(next)
        // Serialize with the background writer so an older queued snapshot cannot restore a deleted image.
        try {
            synchronized(writerLock) {
                writeBotsToDisk(requireNotNull(storageFile), next)
                synchronized(persistLock) { pendingPersistBots = null }
            }
        } catch (error: Throwable) {
            newPath?.let { File(it).delete() }
            throw error
        }
        _bots.value = next
        oldPath?.let { File(it).delete() }
    }

    private fun commitLocked(next: List<SpecialistBot>) {
        if (asyncPersist) {
            _bots.value = next
            enqueuePersist(next)
            return
        }
        storageFile?.let { file -> writeBotsToDisk(file, next) }
        _bots.value = next
    }

    private fun enqueuePersist(next: List<SpecialistBot>) {
        val scope = persistScope ?: return
        val file = storageFile ?: return
        synchronized(persistLock) {
            pendingPersistBots = next
            if (persistJob?.isActive == true) return
            persistJob = scope.launch {
                drainPersistQueue(file)
            }
        }
    }

    private fun drainPersistQueue(file: File) {
        while (true) {
            synchronized(writerLock) {
                val snapshot = synchronized(persistLock) {
                    val pending = pendingPersistBots
                    if (pending == null) {
                        persistJob = null
                        return
                    }
                    pendingPersistBots = null
                    pending
                }
                try {
                    writeBotsToDisk(file, snapshot)
                } catch (cancelled: CancellationException) {
                    synchronized(persistLock) { persistJob = null }
                    throw cancelled
                } catch (error: Throwable) {
                    Log.w("SpecialistBotStore", "Could not persist specialist bots asynchronously", error)
                }
            }
        }
    }

    private fun writeBotsToDisk(file: File, next: List<SpecialistBot>) {
        val directory = file.absoluteFile.parentFile ?: throw IOException("Missing specialist bot directory")
        Files.createDirectories(directory.toPath())
        val payload = SpecialistBotJson.encodeToString(
            PersistedSpecialistBotEnvelope.serializer(),
            PersistedSpecialistBotEnvelope(bots = next),
        )
        val tmp = File.createTempFile("specialist-bots-", ".tmp", directory)
        try {
            tmp.outputStream().use { output ->
                output.write(payload.toByteArray(Charsets.UTF_8))
                output.fd.sync()
            }
            try {
                Files.move(
                    tmp.toPath(),
                    file.toPath(),
                    StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING,
                )
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(
                    tmp.toPath(),
                    file.toPath(),
                    StandardCopyOption.REPLACE_EXISTING,
                )
            }
        } finally {
            tmp.delete()
        }
    }

    private fun tryCommitReplyStateLocked(next: List<SpecialistBot>): Boolean = try {
        commitLocked(next)
        true
    } catch (error: IOException) {
        Log.w("SpecialistBotStore", "Could not save reply metadata", error)
        false
    }

    companion object {
        const val DIRECTORY_NAME = "specialist_bots"
        const val FILE_NAME = "specialist_bots.json"
        const val DEFAULT_AVATAR_EMOJI = "🤖"
        const val MAX_NAME_LENGTH = 40
        const val MAX_TAGLINE_LENGTH = 120
        const val MAX_INSTRUCTIONS_LENGTH = 16_000
        const val MAX_PREVIEW_LENGTH = 120
        private const val MAX_DEDUP_MESSAGE_IDS = 32

        private val RESERVED_MAIN_NAMES = setOf("main", "主对话", "主化身")

        fun isReservedMainName(name: String): Boolean =
            name.trim().lowercase() in RESERVED_MAIN_NAMES

        fun normalizeEmoji(raw: String?): String {
            val trimmed = raw?.trim().orEmpty()
            if (trimmed.isEmpty()) return DEFAULT_AVATAR_EMOJI
            return trimmed.take(8)
        }

        fun sanitizePreview(raw: String): String {
            val collapsed = raw.trim().replace(Regex("\\s+"), " ")
            return if (collapsed.length > MAX_PREVIEW_LENGTH) {
                collapsed.take(MAX_PREVIEW_LENGTH - 1).trimEnd() + "…"
            } else {
                collapsed
            }
        }

        private fun clamp(text: String, limit: Int): String =
            if (text.length <= limit) text else text.take(limit)
    }
}

/**
 * Builds the dedicated role & instructions prompt injected for a Specialist Bot conversation.
 *
 * Kept strictly decoupled from the underlying `<agents_md>` execution discipline and replaces the
 * main persona's `<agent_soul_persona>` block so the specialist bot maintains its own clear role.
 */
fun buildSpecialistBotSystemPrompt(
    bot: SpecialistBot,
    mainPersonaName: String = AgentSoulStore.DEFAULT_DISPLAY_NAME,
    shareMemory: Boolean = true,
): String = buildString {
    val safeMainName = mainPersonaName.trim().ifEmpty { AgentSoulStore.DEFAULT_DISPLAY_NAME }
    appendLine("**专职 Bot 身份与职责（Specialist Bot）**")
    appendLine("- 你是专职小 Bot「${bot.name}」（头像标识：${bot.avatarEmoji}，bot_id：${bot.id}），与用户的主化身「$safeMainName」协同工作，但拥有独立的对话流与职责边界。")
    if (bot.tagline.isNotBlank()) {
        appendLine("- 一句话定位：${bot.tagline.trim()}")
    }
    appendLine("- 你的核心职责、专业边界与说话口吻：")
    appendLine("<specialist_bot_instructions>")
    appendLine(bot.instructions.trim())
    appendLine("</specialist_bot_instructions>")
    if (shareMemory) {
        appendLine("- 你默认共享全局核心记忆、当前模型和完整工具能力；底层诚实执行守则始终生效，不虚构未执行的工具结果。")
    } else {
        appendLine("- 本次语音只使用当前会话的上下文，不共享全局记忆。底层诚实执行守则始终生效，不虚构未执行的工具结果。")
    }
    appendLine("- 如需与其他专职 Bot 配合，可调用 `bot_list` 查看成员并用 `bot_send_message` 协作；如需向主化身「$safeMainName」汇报，可调用 `bot_send_message(target=\"main\", ...)`。你无权创建新的专职 Bot。")
}.trim()

internal fun List<SpecialistBot>.visibleBots() = filterNot { it.archived }.sortedByDescending { it.pinned }
