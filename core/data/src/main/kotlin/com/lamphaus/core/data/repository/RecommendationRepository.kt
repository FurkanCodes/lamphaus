package com.lamphaus.core.data.repository

import com.lamphaus.core.data.cloud.RecommendationRemoteSource
import com.lamphaus.core.data.local.LamphausDao
import com.lamphaus.core.data.local.RecommendationCacheEntity
import com.lamphaus.core.model.RecommendationPool
import com.lamphaus.core.model.RecommendationRequest
import com.lamphaus.core.model.RecommendationSeed
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json

/**
 * Candidate movies for For You (SHR-PROD-20). The last pool stays on the
 * device, so rows show at once and offline, and a refresh is asked for only
 * when the viewer's taste changed and a day passed, or after a week: each
 * one costs a cloud invocation and about a hundred TMDB lookups.
 */
class RecommendationRepository(
    private val dao: LamphausDao,
    private val remote: RecommendationRemoteSource?,
    private val json: Json,
    private val clock: () -> Long = System::currentTimeMillis,
    private val cpuDispatcher: CoroutineDispatcher = Dispatchers.Default,
) {
    /** Without a cloud there is nobody to ask, so For You is not offered. */
    val available: Boolean get() = remote != null

    private val mutex = Mutex()
    private val failedAt = MutableStateFlow<Map<String, Long>>(emptyMap())

    /** Profiles whose last refresh failed, until one succeeds or Retry asks again. */
    val failedProfiles: Flow<Set<String>> = failedAt.map { it.keys }

    /** The profile's last pool; null until one was fetched. */
    fun pool(profileId: String): Flow<RecommendationPool?> = dao.observeRecommendationCache(profileId)
        .map { row ->
            row?.let { runCatching { json.decodeFromString(RecommendationPool.serializer(), it.payloadJson) }.getOrNull() }
        }
        .flowOn(cpuDispatcher)

    /**
     * Fetches a new pool for [seeds] when the policy asks for one, or always
     * when the viewer pressed Retry ([force]). True when it did. A failure
     * keeps the old pool, and is not repeated on its own for a while.
     */
    suspend fun refresh(profileId: String, seeds: List<RecommendationSeed>, force: Boolean = false): Result<Boolean> {
        val remote = remote ?: return Result.success(false)
        if (seeds.isEmpty()) return Result.success(false)
        return mutex.withLock {
            val signature = seedSignature(seeds)
            if (!force) {
                val cached = dao.recommendationCache(profileId)
                if (!needsRefresh(cached?.fetchedAtEpochMillis, cached?.seedSignature == signature, clock())) {
                    return@withLock Result.success(false)
                }
                val failure = failedAt.value[profileId]
                if (failure != null && clock() - failure < RETRY_AFTER_MILLIS) return@withLock Result.success(false)
            }
            if (force) failedAt.update { it - profileId }
            try {
                val pool = remote.fetch(RecommendationRequest(seeds))
                val payload = withContext(cpuDispatcher) { json.encodeToString(RecommendationPool.serializer(), pool) }
                dao.upsertRecommendationCache(RecommendationCacheEntity(profileId, signature, payload, clock()))
                failedAt.update { it - profileId }
                Result.success(true)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                failedAt.update { it + (profileId to clock()) }
                Result.failure(error)
            }
        }
    }

    companion object {
        private const val DAY_MILLIS = 24L * 60 * 60 * 1000
        const val CHANGED_TASTE_AFTER_MILLIS = DAY_MILLIS
        const val SAME_TASTE_AFTER_MILLIS = 7 * DAY_MILLIS
        const val RETRY_AFTER_MILLIS = 15L * 60 * 1000

        /** Which movies were asked about; their order does not matter. */
        fun seedSignature(seeds: List<RecommendationSeed>): String =
            seeds.map { "${it.id}=${it.weight}" }.sorted().joinToString("|")

        fun needsRefresh(fetchedAt: Long?, sameSeeds: Boolean, now: Long): Boolean {
            if (fetchedAt == null) return true
            val age = now - fetchedAt
            // A clock that went backwards must not freeze the pool.
            return age < 0 || age >= if (sameSeeds) SAME_TASTE_AFTER_MILLIS else CHANGED_TASTE_AFTER_MILLIS
        }
    }
}
