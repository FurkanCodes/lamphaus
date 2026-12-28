package com.lamphaus.core.data.repository

import com.lamphaus.core.data.cloud.CloudSyncGateway
import com.lamphaus.core.data.cloud.LocalCloudSyncGateway
import com.lamphaus.core.data.cloud.RecommendationRemoteSource
import com.lamphaus.core.data.local.LamphausDao
import com.lamphaus.core.data.local.RecommendationCacheEntity
import com.lamphaus.core.model.MediaPreview
import com.lamphaus.core.model.MediaType
import com.lamphaus.core.model.Reaction
import com.lamphaus.core.model.RecommendationCandidate
import com.lamphaus.core.model.RecommendationPool
import com.lamphaus.core.model.RecommendationSeed
import com.lamphaus.core.model.TitleReaction
import java.io.IOException
import java.lang.reflect.Proxy
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** SHR-PROD-20: reactions and the candidate pool behind For You. */
class ForYouRepositoriesTest {
    private val library = FakeLibrary()
    private val gateway = FakeGateway()
    private val reactions = ReactionRepository(library, gateway) { 100 }
    private val movie = MediaPreview("tt1", MediaType.MOVIE, "movie", "One")

    @Test
    fun `a reaction replaces the other one, and choosing it again clears it`() = runBlocking {
        assertEquals(Reaction.LOVED, reactions.toggle("p", "u", movie, Reaction.LOVED).reaction)
        assertEquals(Reaction.NOT_FOR_ME, reactions.toggle("p", "u", movie, Reaction.NOT_FOR_ME).reaction)
        assertEquals(listOf(Reaction.NOT_FOR_ME), library.rows.value.map { it.reaction })
        assertNull(reactions.toggle("p", "u", movie, Reaction.NOT_FOR_ME).reaction)

        assertTrue(library.rows.value.isEmpty())
        assertEquals(listOf("save LOVED", "save NOT_FOR_ME", "delete movie:tt1"), gateway.calls)
    }

    @Test
    fun `a failed upload keeps the reaction on the device and says so`() = runBlocking {
        gateway.fail = true

        assertEquals(ReactionRepository.Outcome(Reaction.LOVED, synced = false), reactions.toggle("p", "u", movie, Reaction.LOVED))
        assertEquals(1, library.rows.value.size)
    }

    @Test
    fun `a slow upload never holds up the next change, and the last one wins`() = runBlocking {
        val network = CompletableDeferred<Unit>()
        gateway.gate = network
        val first = launch { reactions.toggle("p", "u", movie, Reaction.LOVED) }
        while (gateway.waiting == 0) yield()
        val second = launch { reactions.toggle("p", "u", movie, Reaction.NOT_FOR_ME) }
        withTimeout(2_000) { library.rows.first { rows -> rows.singleOrNull()?.reaction == Reaction.NOT_FOR_ME } }

        network.complete(Unit)
        joinAll(first, second)
        assertEquals("save NOT_FOR_ME", gateway.calls.last())
    }

    @Test
    fun `a signed-out device never uploads`() = runBlocking {
        assertTrue(reactions.toggle("p", null, movie, Reaction.LOVED).synced)
        assertTrue(gateway.calls.isEmpty())
    }

    private val dao = FakeDao()
    private var now = 0L
    private var asked = 0
    private var failing = false
    private val recommendations = RecommendationRepository(
        dao = dao,
        remote = RecommendationRemoteSource {
            asked++
            if (failing) throw IOException("offline")
            RecommendationPool(listOf(RecommendationCandidate(asked.toLong(), movie)))
        },
        json = Json { ignoreUnknownKeys = true },
        clock = { now },
    )
    private val seeds = listOf(RecommendationSeed("tt1", 3.0))
    private suspend fun shown() = recommendations.pool("p").first()?.candidates?.single()?.tmdbId

    @Test
    fun `a pool is kept and not asked for again while it is fresh`() = runBlocking {
        assertNull(shown())
        assertTrue(recommendations.refresh("p", seeds).getOrThrow())
        assertFalse(recommendations.refresh("p", seeds).getOrThrow())

        assertEquals(1, asked)
        assertEquals(1L, shown())
    }

    @Test
    fun `a failed refresh keeps the last pool, waits, and Retry asks at once`() = runBlocking {
        recommendations.refresh("p", seeds)
        now = RecommendationRepository.SAME_TASTE_AFTER_MILLIS
        failing = true
        assertTrue(recommendations.refresh("p", seeds).isFailure)
        assertEquals(1L, shown())
        assertEquals(setOf("p"), recommendations.failedProfiles.first())

        failing = false
        assertFalse(recommendations.refresh("p", seeds).getOrThrow())
        assertEquals(2, asked)
        // Waiting is still a failure to the viewer, so Retry stays.
        assertEquals(setOf("p"), recommendations.failedProfiles.first())
        assertTrue(recommendations.refresh("p", seeds, force = true).getOrThrow())
        assertEquals(3L, shown())
        assertTrue(recommendations.failedProfiles.first().isEmpty())
    }

    @Test
    fun `an unreadable cached pool counts as none`() = runBlocking {
        dao.cache.value = RecommendationCacheEntity("p", "", "not json", 0)
        assertNull(shown())
    }

    private class FakeLibrary : LibraryRepository by unused() {
        val rows = MutableStateFlow<List<TitleReaction>>(emptyList())
        override fun reactions(profileId: String): Flow<List<TitleReaction>> = rows
        override suspend fun saveReaction(reaction: TitleReaction) {
            removeReaction(reaction.profileId, reaction.mediaKey)
            rows.value += reaction
        }
        override suspend fun removeReaction(profileId: String, mediaKey: String) {
            rows.value = rows.value.filterNot { it.mediaKey == mediaKey }
        }
    }

    private class FakeGateway : CloudSyncGateway by LocalCloudSyncGateway() {
        val calls = mutableListOf<String>()
        var fail = false
        var gate: CompletableDeferred<Unit>? = null
        var waiting = 0
        private suspend fun answer(call: String): Result<Unit> {
            waiting++
            gate?.await()
            calls += call
            return if (fail) Result.failure(IOException("offline")) else Result.success(Unit)
        }
        override suspend fun saveReaction(userId: String, reaction: TitleReaction) = answer("save ${reaction.reaction}")
        override suspend fun deleteReaction(userId: String, profileId: String, mediaKey: String) = answer("delete $mediaKey")
    }

    private class FakeDao : LamphausDao by unused() {
        val cache = MutableStateFlow<RecommendationCacheEntity?>(null)
        override fun observeRecommendationCache(profileId: String): Flow<RecommendationCacheEntity?> = cache
        override suspend fun recommendationCache(profileId: String) = cache.value
        override suspend fun upsertRecommendationCache(entity: RecommendationCacheEntity) {
            cache.value = entity
        }
    }

    private companion object {
        /** Fails on any member a fake did not override. */
        inline fun <reified T : Any> unused(): T =
            Proxy.newProxyInstance(T::class.java.classLoader, arrayOf(T::class.java)) { _, method, _ -> error(method.name) } as T
    }
}
