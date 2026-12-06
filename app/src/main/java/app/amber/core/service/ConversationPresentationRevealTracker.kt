package app.amber.core.service

import kotlin.uuid.Uuid
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Lightweight, process-scoped tracker for active per-conversation presentation reveals
 * (segmented block/bubble entrance animations and streaming tail drain) and foreground mounts.
 *
 * Used by the cross-device `return_result` timing gate so incoming remote replies wait until
 * the local turn's final segmented bubble/block finishes revealing, while immediately flushing
 * if the user leaves the conversation or backgrounds the app.
 */
class ConversationPresentationRevealTracker {
    private val lock = Any()
    private val mountedTokens = HashMap<Uuid, MutableSet<Any>>()
    private val revealTokens = HashMap<Uuid, MutableSet<Any>>()

    private val _mountedConversationIds = MutableStateFlow<Set<Uuid>>(emptySet())
    val mountedConversationIds: StateFlow<Set<Uuid>> = _mountedConversationIds.asStateFlow()

    private val _revealingConversationIds = MutableStateFlow<Set<Uuid>>(emptySet())
    val revealingConversationIds: StateFlow<Set<Uuid>> = _revealingConversationIds.asStateFlow()

    fun isMounted(conversationId: Uuid): Boolean = conversationId in _mountedConversationIds.value

    fun isRevealing(conversationId: Uuid): Boolean = conversationId in _revealingConversationIds.value

    /** Marks a conversation chat surface as mounted & visible in foreground. */
    fun acquireMount(conversationId: Uuid): Lease {
        val token = Any()
        synchronized(lock) {
            mountedTokens.getOrPut(conversationId) { HashSet() }.add(token)
            publishMountedLocked()
        }
        return Lease {
            synchronized(lock) {
                val set = mountedTokens[conversationId] ?: return@synchronized
                if (set.remove(token) && set.isEmpty()) {
                    mountedTokens.remove(conversationId)
                }
                publishMountedLocked()
            }
        }
    }

    /** Marks an active segmented/bubble/streaming reveal on [conversationId]. */
    fun acquireReveal(conversationId: Uuid): Lease {
        val token = Any()
        synchronized(lock) {
            revealTokens.getOrPut(conversationId) { HashSet() }.add(token)
            publishRevealingLocked()
        }
        return Lease {
            synchronized(lock) {
                val set = revealTokens[conversationId] ?: return@synchronized
                if (set.remove(token) && set.isEmpty()) {
                    revealTokens.remove(conversationId)
                }
                publishRevealingLocked()
            }
        }
    }

    /**
     * Releases all active reveal leases for [conversationId] (for example when the Activity stops
     * or the chat screen unmounts), ensuring paused UI frame clocks cannot stall deferred work.
     */
    fun clearReveals(conversationId: Uuid) {
        synchronized(lock) {
            if (revealTokens.remove(conversationId) != null) {
                publishRevealingLocked()
            }
        }
    }

    private fun publishMountedLocked() {
        _mountedConversationIds.value = mountedTokens.keys.toSet()
    }

    private fun publishRevealingLocked() {
        _revealingConversationIds.value = revealTokens.keys.toSet()
    }

    fun interface Lease {
        fun release()
    }
}
