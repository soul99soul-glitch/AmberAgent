package app.amber.feature.subagent

import app.amber.ai.provider.Model
import app.amber.ai.provider.ModelType
import app.amber.ai.provider.ProviderSetting
import app.amber.core.settings.Settings
import app.amber.core.settings.findModelById
import app.amber.core.settings.findProvider
import kotlin.uuid.Uuid

/**
 * Cross-provider subagent model pool with:
 * - Least-loaded + least-recently-used provider fan-out (`(providerLoad, recentProviderRank, modelLoad, rotation)`).
 * - Atomic slot reservation and release shared across initial runs, followups, and 422/429 failover.
 * - Cross-provider-first fallback selection on HTTP 422/429 before any effective assistant text is produced.
 */
class SubAgentModelPool {
    data class Candidate(
        val modelId: String,
        val providerId: String,
        val model: Model,
        val provider: ProviderSetting,
    )

    class Reservation internal constructor(
        val token: String,
        val modelId: String,
        val providerId: String,
    )

    private val lock = Any()
    private val activeReservations = LinkedHashMap<String, Reservation>()
    private val reservedModelCounts = HashMap<String, Int>()
    private val reservedProviderCounts = HashMap<String, Int>()
    private val recentProviderOrder = ArrayList<String>()
    private var roundRobinCursor: Int = 0

    fun candidates(settings: Settings): List<Candidate> {
        val poolIds = settings.agentRuntime.subAgent.modelPool
        if (poolIds.isEmpty()) return emptyList()
        val seen = LinkedHashSet<String>()
        val result = ArrayList<Candidate>()
        for (uuid in poolIds) {
            val idStr = uuid.toString()
            if (!seen.add(idStr)) continue
            val model = settings.findModelById(uuid) ?: continue
            if (model.type != ModelType.CHAT) continue
            val provider = model.findProvider(settings.providers) ?: continue
            if (!provider.enabled) continue
            result.add(
                Candidate(
                    modelId = idStr,
                    providerId = provider.id.toString(),
                    model = model,
                    provider = provider,
                )
            )
        }
        return result
    }

    fun activeReservationCount(): Int = synchronized(lock) { activeReservations.size }

    fun reservedCountForModel(modelId: String): Int = synchronized(lock) { reservedModelCounts[modelId] ?: 0 }

    fun reservedCountForProvider(providerId: String): Int = synchronized(lock) { reservedProviderCounts[providerId] ?: 0 }

    /**
     * Atomically selects the next cross-provider candidate and reserves its slot.
     */
    fun selectAndReserve(
        candidates: List<Candidate>,
        activeModelCounts: Map<String, Int> = emptyMap(),
        activeProviderCounts: Map<String, Int> = emptyMap(),
    ): Pair<Candidate, Reservation>? = synchronized(lock) {
        val chosen = selectLocked(candidates, activeModelCounts, activeProviderCounts) ?: return@synchronized null
        val reservation = reserveLocked(chosen)
        chosen to reservation
    }

    /**
     * Selects a fallback candidate after an upstream 422/429 failure, strongly preferring
     * a different provider first, and atomically swaps the reservation from [previousReservation]
     * to the new candidate so slot accounting stays exact.
     */
    fun selectFallbackAndSwapReservation(
        candidates: List<Candidate>,
        failedModelId: String,
        failedApiModelId: String? = null,
        failedProviderId: String,
        previousReservation: Reservation?,
        activeModelCounts: Map<String, Int> = emptyMap(),
        activeProviderCounts: Map<String, Int> = emptyMap(),
    ): Pair<Candidate, Reservation>? = synchronized(lock) {
        val remaining = candidates.filter { candidate ->
            if (candidate.modelId.equals(failedModelId, ignoreCase = true)) {
                return@filter false
            }
            if (
                !failedApiModelId.isNullOrBlank() &&
                candidate.providerId.equals(failedProviderId, ignoreCase = true) &&
                candidate.model.modelId.equals(failedApiModelId, ignoreCase = true)
            ) {
                return@filter false
            }
            true
        }
        if (remaining.isEmpty()) return@synchronized null

        val crossProvider = remaining.filterNot {
            it.providerId.equals(failedProviderId, ignoreCase = true)
        }
        val targetPool = if (crossProvider.isNotEmpty()) crossProvider else remaining
        val chosen = selectLocked(targetPool, activeModelCounts, activeProviderCounts, advanceByPoolSize = candidates.size)
            ?: return@synchronized null

        if (previousReservation != null) {
            releaseLocked(previousReservation)
        }
        val nextReservation = reserveLocked(chosen)
        chosen to nextReservation
    }

    fun reserve(candidate: Candidate): Reservation = synchronized(lock) {
        reserveLocked(candidate)
    }

    fun release(reservation: Reservation?) {
        if (reservation == null) return
        synchronized(lock) {
            releaseLocked(reservation)
        }
    }

    private fun selectLocked(
        candidates: List<Candidate>,
        activeModelCounts: Map<String, Int>,
        activeProviderCounts: Map<String, Int>,
        advanceByPoolSize: Int = candidates.size,
    ): Candidate? {
        if (candidates.isEmpty()) return null
        val count = candidates.size
        val start = ((roundRobinCursor % count) + count) % count

        var bestCandidate: Candidate? = null
        var bestKey: SelectionScore? = null

        candidates.forEachIndexed { index, candidate ->
            val providerLoad = (activeProviderCounts[candidate.providerId] ?: 0) +
                (reservedProviderCounts[candidate.providerId] ?: 0)
            val recentRank = recentProviderOrder.indexOf(candidate.providerId).let { idx ->
                if (idx >= 0) idx + 1 else 0
            }
            val modelLoad = (activeModelCounts[candidate.modelId] ?: 0) +
                (reservedModelCounts[candidate.modelId] ?: 0)
            val rotation = (index - start + count) % count
            val score = SelectionScore(providerLoad, recentRank, modelLoad, rotation)
            if (bestKey == null || score < bestKey) {
                bestKey = score
                bestCandidate = candidate
            }
        }

        val chosen = bestCandidate ?: return null
        roundRobinCursor = (roundRobinCursor + 1) % advanceByPoolSize.coerceAtLeast(1)
        recordProviderSelectionLocked(chosen.providerId)
        return chosen
    }

    private fun reserveLocked(candidate: Candidate): Reservation {
        val reservation = Reservation(
            token = Uuid.random().toString(),
            modelId = candidate.modelId,
            providerId = candidate.providerId,
        )
        activeReservations[reservation.token] = reservation
        reservedModelCounts[candidate.modelId] = (reservedModelCounts[candidate.modelId] ?: 0) + 1
        reservedProviderCounts[candidate.providerId] = (reservedProviderCounts[candidate.providerId] ?: 0) + 1
        return reservation
    }

    private fun releaseLocked(reservation: Reservation) {
        val removed = activeReservations.remove(reservation.token) ?: return
        decrement(reservedModelCounts, removed.modelId)
        decrement(reservedProviderCounts, removed.providerId)
    }

    private fun recordProviderSelectionLocked(providerId: String) {
        recentProviderOrder.removeAll { it == providerId }
        recentProviderOrder.add(providerId)
    }

    private fun decrement(counts: MutableMap<String, Int>, key: String) {
        val current = counts[key] ?: return
        if (current <= 1) counts.remove(key) else counts[key] = current - 1
    }

    private data class SelectionScore(
        val providerLoad: Int,
        val recentProviderRank: Int,
        val modelLoad: Int,
        val rotation: Int,
    ) : Comparable<SelectionScore> {
        override fun compareTo(other: SelectionScore): Int {
            providerLoad.compareTo(other.providerLoad).let { if (it != 0) return it }
            recentProviderRank.compareTo(other.recentProviderRank).let { if (it != 0) return it }
            modelLoad.compareTo(other.modelLoad).let { if (it != 0) return it }
            return rotation.compareTo(other.rotation)
        }
    }
}
