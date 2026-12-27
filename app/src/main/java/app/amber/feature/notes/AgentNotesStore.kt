package app.amber.feature.notes

import android.content.Context
import android.util.Log
import androidx.compose.runtime.Immutable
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
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlin.uuid.Uuid

private val AgentNotesJson = Json {
    ignoreUnknownKeys = true
    encodeDefaults = true
}

@Serializable
enum class AgentNoteSourceKind(val wireValue: String) {
    @SerialName("cron")
    CRON("cron"),

    @SerialName("heartbeat")
    HEARTBEAT("heartbeat"),

    @SerialName("cloud_proactive")
    CLOUD_PROACTIVE("cloud_proactive"),

    @SerialName("bot_note")
    BOT_NOTE("bot_note"),
}

@Immutable
@Serializable
data class AgentNoteItem(
    val id: String,
    val authorBotId: String? = null,
    val authorName: String,
    val authorAvatarEmoji: String? = null,
    val isMainPersona: Boolean = true,
    val title: String,
    val body: String,
    val createdAtMs: Long = 0L,
    val conversationId: String? = null,
    val pinned: Boolean = false,
    val read: Boolean = false,
    val archived: Boolean = false,
    val sourceKind: AgentNoteSourceKind = AgentNoteSourceKind.BOT_NOTE,
)

@Immutable
data class AgentNotesState(
    val notes: List<AgentNoteItem> = emptyList(),
    val pinnedCloudSignalIds: Set<String> = emptySet(),
    val readCloudSignalIds: Set<String> = emptySet(),
    val archivedCloudSignalIds: Set<String> = emptySet(),
)

@Serializable
private data class PersistedAgentNotesEnvelope(
    val version: Int = 1,
    val notes: List<AgentNoteItem> = emptyList(),
    val pinnedCloudSignalIds: List<String> = emptyList(),
    val readCloudSignalIds: List<String> = emptyList(),
    val archivedCloudSignalIds: List<String> = emptyList(),
)

/**
 * Atomic JSON file-backed store for the "动态" sticky-note wall (zero Room migration).
 *
 * Persists agent-authored notes (from Cron, Heartbeat, and the `leave_note` tool) plus local
 * read / pin / archive overrides for projected Cloud Proactive cards so archived items never
 * resurrect across restarts.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class AgentNotesStore(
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
    private val persistScope: CoroutineScope? = if (asyncPersist && storageFile != null) {
        CoroutineScope(SupervisorJob() + persistDispatcher)
    } else {
        null
    }
    private var pendingPersistState: AgentNotesState? = null
    private var persistJob: Job? = null
    private val _state: MutableStateFlow<AgentNotesState>
    val state: StateFlow<AgentNotesState>

    init {
        val loaded = loadFromDisk()
        _state = MutableStateFlow(loaded)
        state = _state.asStateFlow()
    }

    fun listActive(): List<AgentNoteItem> = synchronized(lock) {
        _state.value.notes
            .filterNot { it.archived }
            .sortedWith(
                compareByDescending<AgentNoteItem> { it.pinned }
                    .thenByDescending { it.createdAtMs },
            )
    }

    fun unreadCount(): Int = synchronized(lock) {
        _state.value.notes.count { !it.archived && !it.read }
    }

    fun findById(id: String?): AgentNoteItem? {
        val clean = id?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        return synchronized(lock) {
            _state.value.notes.firstOrNull { it.id == clean }
        }
    }

    fun add(
        title: String,
        body: String,
        authorName: String,
        authorBotId: String? = null,
        authorAvatarEmoji: String? = null,
        isMainPersona: Boolean = true,
        conversationId: String? = null,
        sourceKind: AgentNoteSourceKind = AgentNoteSourceKind.BOT_NOTE,
        pinned: Boolean = false,
        id: String? = null,
    ): AgentNoteItem = synchronized(lock) {
        val cleanBody = sanitizeMultiLine(body, MAX_BODY_LENGTH)
        val cleanTitle = sanitizeSingleLine(title, MAX_TITLE_LENGTH)
            .ifEmpty { deriveTitleFromBody(cleanBody) }
        require(cleanTitle.isNotEmpty() && cleanBody.isNotEmpty()) { "便签标题与内容不能为空" }
        val cleanAuthor = sanitizeSingleLine(authorName, MAX_AUTHOR_LENGTH).ifEmpty { "Amber" }
        val cleanEmoji = authorAvatarEmoji?.trim()?.takeIf { it.isNotEmpty() }?.take(8)
        val cleanConvId = conversationId?.trim()?.takeIf { it.isNotEmpty() }
        val cleanBotId = authorBotId?.trim()?.takeIf { it.isNotEmpty() }
        val explicitId = id?.trim()?.takeIf { it.isNotEmpty() }

        val current = _state.value
        if (explicitId != null) {
            // Idempotent write for WorkManager retries: never resurrect an archived note or duplicate it.
            current.notes.firstOrNull { it.id == explicitId }?.let { return@synchronized it }
        }

        val item = AgentNoteItem(
            id = explicitId ?: idGenerator(),
            authorBotId = cleanBotId,
            authorName = cleanAuthor,
            authorAvatarEmoji = cleanEmoji,
            isMainPersona = isMainPersona,
            title = cleanTitle,
            body = cleanBody,
            createdAtMs = clock(),
            conversationId = cleanConvId,
            pinned = pinned,
            read = false,
            archived = false,
            sourceKind = sourceKind,
        )
        val nextNotes = (listOf(item) + current.notes).take(MAX_STORED_NOTES)
        commitLocked(current.copy(notes = nextNotes))
        item
    }

    fun update(id: String, title: String? = null, body: String? = null, pinned: Boolean? = null, restore: Boolean = false): AgentNoteItem? =
        synchronized(lock) {
            val current = _state.value
            val old = current.notes.firstOrNull { it.id == id } ?: return@synchronized null
            require(pinned == null || !old.archived)
            val next = old.copy(
                title = title?.let { sanitizeSingleLine(it, MAX_TITLE_LENGTH) } ?: old.title,
                body = body?.let { sanitizeMultiLine(it, MAX_BODY_LENGTH) } ?: old.body,
                pinned = pinned ?: old.pinned,
                archived = old.archived && !restore,
                read = old.read || (restore && old.archived),
            )
            require(next.title.isNotBlank() && next.body.isNotBlank())
            if (next != old) commitLocked(current.copy(notes = current.notes.map { if (it.id == id) next else it }))
            next
        }

    fun clearLocal(): Int = synchronized(lock) {
        val current = _state.value
        commitLocked(current.copy(notes = emptyList()))
        current.notes.size
    }

    fun restoreCloudCard(id: String) = synchronized(lock) {
        val current = _state.value
        if (id in current.archivedCloudSignalIds) commitLocked(current.copy(
            archivedCloudSignalIds = current.archivedCloudSignalIds - id,
            readCloudSignalIds = capSet(current.readCloudSignalIds + id),
        ))
    }

    fun setCloudPinned(id: String, pinned: Boolean) = synchronized(lock) {
        require(id !in _state.value.archivedCloudSignalIds)
        if ((id in _state.value.pinnedCloudSignalIds) != pinned) toggleCloudCardPinned(id)
    }

    fun markRead(id: String): Boolean = synchronized(lock) {
        val current = _state.value
        val index = current.notes.indexOfFirst { it.id == id }
        if (index < 0) return@synchronized false
        val existing = current.notes[index]
        if (existing.read) return@synchronized false
        val nextNotes = current.notes.toMutableList().apply { set(index, existing.copy(read = true)) }
        commitLocked(current.copy(notes = nextNotes))
        true
    }

    fun togglePinned(id: String): Boolean = synchronized(lock) {
        val current = _state.value
        val index = current.notes.indexOfFirst { it.id == id }
        if (index < 0) return@synchronized false
        val existing = current.notes[index]
        if (existing.archived) return@synchronized false
        val nextPinned = !existing.pinned
        val nextNotes = current.notes.toMutableList().apply { set(index, existing.copy(pinned = nextPinned)) }
        commitLocked(current.copy(notes = nextNotes))
        nextPinned
    }

    fun archive(id: String): Boolean = synchronized(lock) {
        val current = _state.value
        val index = current.notes.indexOfFirst { it.id == id }
        if (index < 0) return@synchronized false
        val existing = current.notes[index]
        if (existing.archived) return@synchronized false
        val nextNotes = current.notes.toMutableList().apply {
            set(index, existing.copy(archived = true, read = true, pinned = false))
        }
        commitLocked(current.copy(notes = nextNotes))
        true
    }

    fun markCloudCardRead(signalId: String): Boolean = synchronized(lock) {
        val key = signalId.trim().takeIf { it.isNotEmpty() } ?: return@synchronized false
        val current = _state.value
        if (key in current.readCloudSignalIds) return@synchronized false
        commitLocked(current.copy(readCloudSignalIds = capSet(current.readCloudSignalIds + key)))
        true
    }

    fun toggleCloudCardPinned(signalId: String): Boolean = synchronized(lock) {
        val key = signalId.trim().takeIf { it.isNotEmpty() } ?: return@synchronized false
        val current = _state.value
        if (key in current.archivedCloudSignalIds) return@synchronized false
        val nextPinned = current.pinnedCloudSignalIds.toMutableSet()
        val nowPinned = if (key in nextPinned) {
            nextPinned.remove(key)
            false
        } else {
            nextPinned.add(key)
            true
        }
        commitLocked(current.copy(pinnedCloudSignalIds = capSet(nextPinned)))
        nowPinned
    }

    fun archiveCloudCard(signalId: String): Boolean = synchronized(lock) {
        val key = signalId.trim().takeIf { it.isNotEmpty() } ?: return@synchronized false
        val current = _state.value
        if (key in current.archivedCloudSignalIds) return@synchronized false
        commitLocked(
            current.copy(
                archivedCloudSignalIds = capSet(current.archivedCloudSignalIds + key),
                readCloudSignalIds = capSet(current.readCloudSignalIds + key),
                pinnedCloudSignalIds = current.pinnedCloudSignalIds - key,
            ),
        )
        true
    }

    private fun loadFromDisk(): AgentNotesState {
        val file = storageFile ?: return AgentNotesState()
        if (!file.exists()) return AgentNotesState()
        return runCatching {
            val envelope = AgentNotesJson.decodeFromString(
                PersistedAgentNotesEnvelope.serializer(),
                file.readText(),
            )
            AgentNotesState(
                notes = envelope.notes
                    .filter { it.id.isNotBlank() && it.body.isNotBlank() }
                    .distinctBy { it.id }
                    .take(MAX_STORED_NOTES),
                pinnedCloudSignalIds = capSet(envelope.pinnedCloudSignalIds.filter { it.isNotBlank() }),
                readCloudSignalIds = capSet(envelope.readCloudSignalIds.filter { it.isNotBlank() }),
                archivedCloudSignalIds = capSet(envelope.archivedCloudSignalIds.filter { it.isNotBlank() }),
            )
        }.getOrElse { error ->
            Log.w(TAG, "Could not load persisted agent notes", error)
            AgentNotesState()
        }
    }

    internal suspend fun awaitFlushed() {
        while (true) {
            val active = synchronized(persistLock) { persistJob } ?: return
            active.join()
            val hasMore = synchronized(persistLock) { pendingPersistState != null || persistJob?.isActive == true }
            if (!hasMore) return
        }
    }

    private fun commitLocked(next: AgentNotesState) {
        if (asyncPersist) {
            _state.value = next
            enqueuePersist(next)
            return
        }
        storageFile?.let { file -> writeStateToDisk(file, next) }
        _state.value = next
    }

    private fun enqueuePersist(next: AgentNotesState) {
        val scope = persistScope ?: return
        val file = storageFile ?: return
        synchronized(persistLock) {
            pendingPersistState = next
            if (persistJob?.isActive == true) return
            persistJob = scope.launch {
                drainPersistQueue(file)
            }
        }
    }

    private fun drainPersistQueue(file: File) {
        while (true) {
            val snapshot = synchronized(persistLock) {
                val pending = pendingPersistState
                if (pending == null) {
                    persistJob = null
                    return
                }
                pendingPersistState = null
                pending
            }
            try {
                writeStateToDisk(file, snapshot)
            } catch (cancelled: CancellationException) {
                synchronized(persistLock) { persistJob = null }
                throw cancelled
            } catch (error: Throwable) {
                Log.w(TAG, "Could not persist agent notes asynchronously", error)
            }
        }
    }

    private fun writeStateToDisk(file: File, next: AgentNotesState) {
        val directory = file.absoluteFile.parentFile ?: throw IOException("Missing agent notes directory")
        Files.createDirectories(directory.toPath())
        val payload = AgentNotesJson.encodeToString(
            PersistedAgentNotesEnvelope.serializer(),
            PersistedAgentNotesEnvelope(
                notes = next.notes,
                pinnedCloudSignalIds = next.pinnedCloudSignalIds.toList(),
                readCloudSignalIds = next.readCloudSignalIds.toList(),
                archivedCloudSignalIds = next.archivedCloudSignalIds.toList(),
            ),
        )
        val tmp = File.createTempFile("agent-notes-", ".tmp", directory)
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

    companion object {
        private const val TAG = "AgentNotesStore"
        const val DIRECTORY_NAME = "agent_notes"
        const val FILE_NAME = "agent_notes.json"
        const val MAX_TITLE_LENGTH = 120
        const val MAX_BODY_LENGTH = 4_000
        const val MAX_AUTHOR_LENGTH = 48
        const val MAX_STORED_NOTES = 240
        const val MAX_TRACKED_CLOUD_IDS = 500

        internal fun deriveTitleFromBody(body: String): String {
            val firstLine = body.lineSequence()
                .map { it.trim().trimStart('#', '-', '*', '>', '•', ' ') }
                .firstOrNull { it.isNotEmpty() }
                .orEmpty()
            return sanitizeSingleLine(firstLine, 32)
        }

        internal fun sanitizeSingleLine(raw: String, maxLength: Int): String {
            val collapsed = raw.trim().replace(Regex("\\s+"), " ")
            return if (collapsed.length <= maxLength) collapsed else collapsed.take(maxLength - 1).trimEnd() + "…"
        }

        internal fun sanitizeMultiLine(raw: String, maxLength: Int): String {
            val trimmed = raw.trim()
            return if (trimmed.length <= maxLength) trimmed else trimmed.take(maxLength - 1).trimEnd() + "…"
        }

        private fun capSet(values: Collection<String>): Set<String> {
            val list = values.distinct()
            return if (list.size <= MAX_TRACKED_CLOUD_IDS) {
                list.toCollection(LinkedHashSet())
            } else {
                list.takeLast(MAX_TRACKED_CLOUD_IDS).toCollection(LinkedHashSet())
            }
        }
    }
}
