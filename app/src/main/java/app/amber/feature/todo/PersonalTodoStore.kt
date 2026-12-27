package app.amber.feature.todo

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

private val PersonalTodoJson = Json {
    ignoreUnknownKeys = true
    encodeDefaults = true
}

/**
 * Semantic bucket for an item persisted in [PersonalTodoStore]:
 * - [TODO]: actionable task delegated to or tracked with Amber
 * - [SUGGESTED]: overlooked follow-up or proactive idea surfaced by Amber ("为你发现")
 * - [DONE]: completed milestone recorded directly for recap ("最近做过")
 */
@Serializable
enum class PersonalTodoKind(val wireValue: String) {
    @SerialName("todo")
    TODO("todo"),

    @SerialName("suggested")
    SUGGESTED("suggested"),

    @SerialName("done")
    DONE("done"),
    ;

    companion object {
        fun parse(raw: String?): PersonalTodoKind? = when (raw?.trim()?.lowercase()) {
            "todo", "task", "active" -> TODO
            "suggested", "suggestion", "idea", "discovered" -> SUGGESTED
            "done", "completed", "recap" -> DONE
            else -> null
        }
    }
}

@Immutable
@Serializable
data class PersonalTodoItem(
    val id: String,
    val title: String,
    val note: String = "",
    val kind: PersonalTodoKind = PersonalTodoKind.TODO,
    val completed: Boolean = false,
    val pinned: Boolean = false,
    val resultSummary: String = "",
    val createdAtMs: Long = 0L,
    val updatedAtMs: Long = 0L,
    val completedAtMs: Long? = null,
    val conversationId: String? = null,
    val sourceLabel: String? = null,
    val archived: Boolean = false,
) {
    val isDoneBucket: Boolean
        get() = completed || kind == PersonalTodoKind.DONE
}

@Immutable
data class PersonalTodoState(
    val items: List<PersonalTodoItem> = emptyList(),
    val pinnedExternalIds: Set<String> = emptySet(),
    val completedExternalIds: Set<String> = emptySet(),
    val dismissedExternalIds: Set<String> = emptySet(),
    val pendingSyncDeletions: Map<String, PersonalTodoDeletion> = emptyMap(),
)

@Serializable
data class PersonalTodoDeletion(val title: String, val deletedAtMs: Long)

@Serializable
private data class PersistedPersonalTodoEnvelope(
    val version: Int = 1,
    val items: List<PersonalTodoItem> = emptyList(),
    val pinnedExternalIds: List<String> = emptyList(),
    val completedExternalIds: List<String> = emptyList(),
    val dismissedExternalIds: List<String> = emptyList(),
    val pendingSyncDeletions: Map<String, PersonalTodoDeletion> = emptyMap(),
)

/**
 * Atomic JSON file-backed store for user/agent to-dos, proactive suggestions, completed recap items,
 * and persistent user overrides (pin / complete / dismiss) on aggregated external tasks.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class PersonalTodoStore(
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
    private var pendingPersistState: PersonalTodoState? = null
    private var persistJob: Job? = null
    private val _state: MutableStateFlow<PersonalTodoState>
    val state: StateFlow<PersonalTodoState>

    @Volatile
    private var localMutationListener: (() -> Unit)? = null

    init {
        val loaded = loadFromDisk()
        _state = MutableStateFlow(loaded)
        state = _state.asStateFlow()
    }

    fun setLocalMutationListener(listener: (() -> Unit)?) {
        localMutationListener = listener
    }

    private fun notifyLocalMutation() {
        localMutationListener?.invoke()
    }

    fun list(): List<PersonalTodoItem> = synchronized(lock) { _state.value.items }

    fun findById(id: String?): PersonalTodoItem? {
        val clean = id?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        return synchronized(lock) {
            _state.value.items.firstOrNull { it.id == clean }
        }
    }

    fun add(
        title: String,
        note: String = "",
        kind: PersonalTodoKind = PersonalTodoKind.TODO,
        resultSummary: String = "",
        pinned: Boolean = false,
        conversationId: String? = null,
        sourceLabel: String? = null,
    ): PersonalTodoItem = synchronized(lock) {
        val cleanTitle = sanitizeSingleLine(title, MAX_TITLE_LENGTH)
        require(cleanTitle.isNotEmpty()) { "待办标题不能为空" }
        val cleanNote = sanitizeMultiLine(note, MAX_NOTE_LENGTH)
        val cleanSummary = sanitizeSingleLine(resultSummary, MAX_SUMMARY_LENGTH)
        val cleanConvId = conversationId?.trim()?.takeIf { it.isNotEmpty() }
        val cleanSource = sourceLabel?.trim()?.takeIf { it.isNotEmpty() }?.take(MAX_SOURCE_LABEL_LENGTH)
        val now = clock()
        val isDone = kind == PersonalTodoKind.DONE
        val item = PersonalTodoItem(
            id = idGenerator(),
            title = cleanTitle,
            note = cleanNote,
            kind = kind,
            completed = isDone,
            pinned = pinned,
            resultSummary = cleanSummary,
            createdAtMs = now,
            updatedAtMs = now,
            completedAtMs = if (isDone) now else null,
            conversationId = cleanConvId,
            sourceLabel = cleanSource,
        )
        val current = _state.value
        val nextItems = (listOf(item) + current.items).take(MAX_STORED_ITEMS)
        commitLocked(current.copy(items = nextItems))
        item
    }.also { notifyLocalMutation() }

    fun setCompleted(
        id: String,
        completed: Boolean,
        resultSummary: String? = null,
    ): PersonalTodoItem? = synchronized(lock) {
        val current = _state.value
        val index = current.items.indexOfFirst { it.id == id }
        if (index < 0) return@synchronized null
        val existing = current.items[index]
        val now = clock()
        val resolvedSummary = resultSummary
            ?.let { sanitizeSingleLine(it, MAX_SUMMARY_LENGTH) }
            ?.takeIf { it.isNotEmpty() }
            ?: existing.resultSummary
        val resolvedKind = when {
            !completed && existing.kind == PersonalTodoKind.DONE -> PersonalTodoKind.TODO
            else -> existing.kind
        }
        val updated = existing.copy(
            kind = resolvedKind,
            completed = completed,
            resultSummary = resolvedSummary,
            updatedAtMs = existing.nextSyncTimestamp(now),
            completedAtMs = if (completed) now else null,
        )
        val nextItems = current.items.toMutableList().apply { set(index, updated) }
        commitLocked(current.copy(items = nextItems))
        updated
    }?.also { notifyLocalMutation() }

    fun toggleCompleted(id: String): PersonalTodoItem? = synchronized(lock) {
        val existing = _state.value.items.firstOrNull { it.id == id } ?: return@synchronized null
        setCompleted(id, !existing.isDoneBucket)
    }

    fun completeByQuery(
        id: String? = null,
        title: String? = null,
        completed: Boolean = true,
        resultSummary: String? = null,
    ): PersonalTodoItem? = synchronized(lock) {
        val items = _state.value.items.filterNot { it.archived }
        val cleanId = id?.trim()?.takeIf { it.isNotEmpty() }
        val cleanTitle = title?.trim()?.takeIf { it.isNotEmpty() }
        val target = cleanId?.let { targetId -> items.firstOrNull { it.id == targetId } }
            ?: cleanTitle?.let { query ->
                items.firstOrNull { it.title.equals(query, ignoreCase = true) && it.isDoneBucket != completed }
                    ?: items.firstOrNull { it.title.equals(query, ignoreCase = true) }
                    ?: items.firstOrNull { it.title.contains(query, ignoreCase = true) && it.isDoneBucket != completed }
                    ?: items.firstOrNull { it.title.contains(query, ignoreCase = true) }
            }
            ?: return@synchronized null
        setCompleted(target.id, completed = completed, resultSummary = resultSummary)
    }

    fun togglePinned(id: String): PersonalTodoItem? = synchronized(lock) {
        val existing = findById(id) ?: return@synchronized null
        update(id, pinned = !existing.pinned)
    }

    fun update(
        id: String,
        title: String? = null,
        note: String? = null,
        pinned: Boolean? = null,
        archived: Boolean? = null,
    ): PersonalTodoItem? = synchronized(lock) {
        val current = _state.value
        val index = current.items.indexOfFirst { it.id == id }
        if (index < 0) return@synchronized null
        val existing = current.items[index]
        val updated = existing.copy(
            title = title?.let { sanitizeSingleLine(it, MAX_TITLE_LENGTH).also { text -> require(text.isNotEmpty()) } } ?: existing.title,
            note = note?.let { sanitizeMultiLine(it, MAX_NOTE_LENGTH) } ?: existing.note,
            pinned = pinned ?: existing.pinned,
            archived = archived ?: existing.archived,
            updatedAtMs = existing.nextSyncTimestamp(clock()),
        )
        val nextItems = current.items.toMutableList().apply { set(index, updated) }
        commitLocked(current.copy(items = nextItems))
        updated
    }?.also { notifyLocalMutation() }

    /**
     * Adopts a [PersonalTodoKind.SUGGESTED] item (or links an unstarted todo) into active execution
     * by moving it to [PersonalTodoKind.TODO] and attaching the delegated conversation metadata.
     */
    fun adoptAndAttachConversation(
        id: String,
        conversationId: String,
        sourceLabel: String? = null,
    ): PersonalTodoItem? = synchronized(lock) {
        val current = _state.value
        val index = current.items.indexOfFirst { it.id == id }
        if (index < 0) return@synchronized null
        val existing = current.items[index]
        val cleanConvId = conversationId.trim().takeIf { it.isNotEmpty() } ?: return@synchronized null
        val cleanSource = sourceLabel?.trim()?.takeIf { it.isNotEmpty() }?.take(MAX_SOURCE_LABEL_LENGTH)
        val updated = existing.copy(
            kind = PersonalTodoKind.TODO,
            completed = false,
            completedAtMs = null,
            conversationId = cleanConvId,
            sourceLabel = cleanSource ?: existing.sourceLabel,
            updatedAtMs = existing.nextSyncTimestamp(clock()),
        )
        val nextItems = current.items.toMutableList().apply { set(index, updated) }
        commitLocked(current.copy(items = nextItems))
        updated
    }?.also { notifyLocalMutation() }

    fun delete(id: String): PersonalTodoItem? = synchronized(lock) {
        val current = _state.value
        val existing = current.items.firstOrNull { it.id == id } ?: return@synchronized null
        commitLocked(
            current.copy(
                items = current.items.filterNot { it.id == id },
                pendingSyncDeletions = current.pendingSyncDeletions + (id to existing.syncDeletion(clock())),
            ),
        )
        existing
    }?.also { notifyLocalMutation() }

    fun toggleExternalPinned(externalId: String): Boolean = synchronized(lock) {
        val key = externalId.trim().takeIf { it.isNotEmpty() } ?: return@synchronized false
        val current = _state.value
        val nextPinned = current.pinnedExternalIds.toMutableSet()
        val nowPinned = if (key in nextPinned) {
            nextPinned.remove(key)
            false
        } else {
            nextPinned.add(key)
            true
        }
        commitLocked(current.copy(pinnedExternalIds = capSet(nextPinned)))
        nowPinned
    }

    fun setExternalCompleted(externalId: String, completed: Boolean): Boolean = synchronized(lock) {
        val key = externalId.trim().takeIf { it.isNotEmpty() } ?: return@synchronized false
        val current = _state.value
        val nextCompleted = current.completedExternalIds.toMutableSet()
        val changed = if (completed) nextCompleted.add(key) else nextCompleted.remove(key)
        if (changed) {
            commitLocked(current.copy(completedExternalIds = capSet(nextCompleted)))
        }
        completed
    }

    fun toggleExternalCompleted(externalId: String): Boolean = synchronized(lock) {
        val key = externalId.trim().takeIf { it.isNotEmpty() } ?: return@synchronized false
        val currentlyCompleted = key in _state.value.completedExternalIds
        setExternalCompleted(key, !currentlyCompleted)
    }

    fun dismissExternal(externalId: String): Boolean = synchronized(lock) {
        val key = externalId.trim().takeIf { it.isNotEmpty() } ?: return@synchronized false
        val current = _state.value
        if (key in current.dismissedExternalIds) return@synchronized false
        val nextDismissed = capSet(current.dismissedExternalIds + key)
        val nextPinned = current.pinnedExternalIds - key
        val nextCompleted = current.completedExternalIds - key
        commitLocked(
            current.copy(
                pinnedExternalIds = nextPinned,
                completedExternalIds = nextCompleted,
                dismissedExternalIds = nextDismissed,
            ),
        )
        true
    }

    /**
     * Removes all completed personal items and dismisses any completed external task IDs so
     * "清空已完成" cleans the entire recap section cleanly.
     */
    fun clearCompleted(completedExternalIdsToDismiss: Set<String> = emptySet()): Int {
        val (count, removedPersonal) = synchronized(lock) {
            val current = _state.value
            val (completedItems, remainingItems) = current.items.partition { !it.archived && it.isDoneBucket }
            val removedPersonalCount = completedItems.size
            val toDismiss = (current.completedExternalIds + completedExternalIdsToDismiss)
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .toSet()
            val newlyDismissed = toDismiss - current.dismissedExternalIds
            if (removedPersonalCount == 0 && newlyDismissed.isEmpty() && current.completedExternalIds.isEmpty()) {
                return@synchronized 0 to false
            }
            val now = clock()
            commitLocked(
                current.copy(
                    items = remainingItems,
                    pinnedExternalIds = current.pinnedExternalIds - toDismiss,
                    completedExternalIds = emptySet(),
                    dismissedExternalIds = capSet(current.dismissedExternalIds + toDismiss),
                    pendingSyncDeletions = current.pendingSyncDeletions +
                        completedItems.associate { it.id to it.syncDeletion(now) },
                ),
            )
            (removedPersonalCount + newlyDismissed.size) to completedItems.isNotEmpty()
        }
        if (removedPersonal) notifyLocalMutation()
        return count
    }

    private fun PersonalTodoItem.nextSyncTimestamp(now: Long): Long =
        maxOf(now, maxOf(updatedAtMs, createdAtMs).coerceAtMost(Long.MAX_VALUE - 1L) + 1L)

    private fun PersonalTodoItem.syncDeletion(now: Long): PersonalTodoDeletion =
        PersonalTodoDeletion(title, maxOf(now, updatedAtMs, createdAtMs))

    /**
     * Applies a remote LWW upsert from cross-device sync without invoking [localMutationListener].
     * Returns `true` if the local state was created or updated.
     */
    fun applyRemoteUpsertFromSync(
        id: String,
        title: String,
        note: String,
        completed: Boolean,
        updatedAtMs: Long,
        sourceLabel: String? = null,
        remoteVersions: Map<String, Long> = emptyMap(),
        archived: Boolean = false,
    ): Boolean = synchronized(lock) {
        val cleanId = id.trim()
        val cleanTitle = sanitizeSingleLine(title, MAX_TITLE_LENGTH)
        if (cleanId.isEmpty() || cleanTitle.isEmpty()) return@synchronized false
        val cleanNote = sanitizeMultiLine(note, MAX_NOTE_LENGTH)
        val cleanSource = sourceLabel?.trim()?.takeIf { it.isNotEmpty() }?.take(MAX_SOURCE_LABEL_LENGTH)
        val current = _state.value
        if (current.pendingSyncDeletions[cleanId]?.deletedAtMs?.let { it >= updatedAtMs } == true) {
            return@synchronized false
        }
        val index = current.items.indexOfFirst { it.id == cleanId }
        if (index >= 0) {
            val existing = current.items[index]
            if (maxOf(existing.updatedAtMs, existing.createdAtMs) > updatedAtMs) return@synchronized false
            // The wire has only one status. An archived echo carries no completion information.
            val done = if (archived) existing.completed else completed
            val resolvedKind = when {
                !done && existing.kind == PersonalTodoKind.DONE -> PersonalTodoKind.TODO
                else -> existing.kind
            }
            val updated = existing.copy(
                title = cleanTitle,
                note = cleanNote,
                kind = resolvedKind,
                completed = done,
                archived = archived,
                updatedAtMs = updatedAtMs,
                completedAtMs = if (done) (existing.completedAtMs ?: updatedAtMs) else null,
                sourceLabel = existing.sourceLabel ?: cleanSource,
            )
            if (updated == existing) return@synchronized false
            val nextItems = current.items.toMutableList().apply { set(index, updated) }
            commitLocked(current.copy(items = nextItems))
            true
        } else {
            val created = PersonalTodoItem(
                id = cleanId,
                title = cleanTitle,
                note = cleanNote,
                kind = PersonalTodoKind.TODO,
                completed = completed,
                archived = archived,
                createdAtMs = updatedAtMs,
                updatedAtMs = updatedAtMs,
                completedAtMs = updatedAtMs.takeIf { completed },
                sourceLabel = cleanSource,
            )
            val nextItems = (listOf(created) + current.items)
                .sortedWith(
                    compareByDescending<PersonalTodoItem> {
                        val remoteVersion = remoteVersions[it.id] ?: -1L
                        maxOf(it.updatedAtMs, it.createdAtMs) > remoteVersion
                    }.thenByDescending { it.updatedAtMs },
                )
                .take(MAX_STORED_ITEMS)
            if (nextItems.none { it.id == cleanId }) return@synchronized false
            commitLocked(current.copy(items = nextItems, pendingSyncDeletions = current.pendingSyncDeletions - cleanId))
            true
        }
    }

    /**
     * Applies a remote LWW soft-delete from cross-device sync without invoking [localMutationListener].
     * Returns `true` if a local item was removed.
     */
    fun applyRemoteDeleteFromSync(
        id: String,
        effectiveDeletedAtMs: Long,
    ): Boolean = synchronized(lock) {
        val cleanId = id.trim()
        if (cleanId.isEmpty()) return@synchronized false
        val current = _state.value
        val existing = current.items.firstOrNull { it.id == cleanId }
        val pending = current.pendingSyncDeletions[cleanId]
        if (existing == null && pending == null) return@synchronized false
        if (existing != null && maxOf(existing.updatedAtMs, existing.createdAtMs) > effectiveDeletedAtMs) return@synchronized false
        if (pending != null && pending.deletedAtMs > effectiveDeletedAtMs) return@synchronized false
        commitLocked(
            current.copy(
                items = current.items.filterNot { it.id == cleanId },
                pendingSyncDeletions = current.pendingSyncDeletions - cleanId,
            ),
        )
        true
    }

    private fun loadFromDisk(): PersonalTodoState {
        val file = storageFile ?: return PersonalTodoState()
        if (!file.exists()) return PersonalTodoState()
        return runCatching {
            val envelope = PersonalTodoJson.decodeFromString(
                PersistedPersonalTodoEnvelope.serializer(),
                file.readText(),
            )
            PersonalTodoState(
                items = envelope.items
                    .filter { it.id.isNotBlank() && it.title.isNotBlank() }
                    .distinctBy { it.id }
                    .take(MAX_STORED_ITEMS),
                pinnedExternalIds = capSet(envelope.pinnedExternalIds.filter { it.isNotBlank() }),
                completedExternalIds = capSet(envelope.completedExternalIds.filter { it.isNotBlank() }),
                dismissedExternalIds = capSet(envelope.dismissedExternalIds.filter { it.isNotBlank() }),
                pendingSyncDeletions = envelope.pendingSyncDeletions,
            )
        }.getOrElse { error ->
            Log.w(TAG, "Could not load persisted personal todos", error)
            PersonalTodoState()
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

    private fun commitLocked(next: PersonalTodoState) {
        if (asyncPersist) {
            _state.value = next
            enqueuePersist(next)
            return
        }
        storageFile?.let { file -> writeStateToDisk(file, next) }
        _state.value = next
    }

    private fun enqueuePersist(next: PersonalTodoState) {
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
                Log.w(TAG, "Could not persist personal todos asynchronously", error)
            }
        }
    }

    private fun writeStateToDisk(file: File, next: PersonalTodoState) {
        val directory = file.absoluteFile.parentFile ?: throw IOException("Missing personal todos directory")
        Files.createDirectories(directory.toPath())
        val payload = PersonalTodoJson.encodeToString(
            PersistedPersonalTodoEnvelope.serializer(),
            PersistedPersonalTodoEnvelope(
                items = next.items,
                pinnedExternalIds = next.pinnedExternalIds.toList(),
                completedExternalIds = next.completedExternalIds.toList(),
                dismissedExternalIds = next.dismissedExternalIds.toList(),
                pendingSyncDeletions = next.pendingSyncDeletions,
            ),
        )
        val tmp = File.createTempFile("personal-todos-", ".tmp", directory)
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
        private const val TAG = "PersonalTodoStore"
        const val DIRECTORY_NAME = "personal_todos"
        const val FILE_NAME = "personal_todos.json"
        const val MAX_TITLE_LENGTH = 140
        const val MAX_NOTE_LENGTH = 600
        const val MAX_SUMMARY_LENGTH = 240
        const val MAX_SOURCE_LABEL_LENGTH = 48
        const val MAX_STORED_ITEMS = 300
        const val MAX_TRACKED_EXTERNAL_IDS = 500

        fun cloudExternalId(workItemId: String): String = "cloud:$workItemId"
        fun macExternalId(workItemId: String): String = "mac:$workItemId"
        fun localExternalId(workItemId: String): String = "local:$workItemId"
        fun subAgentExternalId(taskId: String, createdAtMs: Long): String = "subagent:$taskId:$createdAtMs"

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
            return if (list.size <= MAX_TRACKED_EXTERNAL_IDS) {
                list.toCollection(LinkedHashSet())
            } else {
                list.takeLast(MAX_TRACKED_EXTERNAL_IDS).toCollection(LinkedHashSet())
            }
        }
    }
}
