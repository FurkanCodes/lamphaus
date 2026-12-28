package com.lamphaus.app.ui

import com.lamphaus.core.model.LibraryEntry
import com.lamphaus.core.model.MediaPreview
import com.lamphaus.core.model.MediaType
import com.lamphaus.core.model.Reaction
import com.lamphaus.core.model.RecommendationCandidate
import com.lamphaus.core.model.TitleReaction
import com.lamphaus.core.model.WatchProgress
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** SHR-PROD-20. */
class RecommendationsTest {
    @Test
    fun `loved movies lead, saved ones stay few, and rejected ones never seed`() {
        val taste = taste(
            loved = listOf("tt1"),
            finished = (10..19).map { "tt$it" } + "tt2",
            saved = (30..39).map { "tt$it" },
            rejected = listOf("tt2"),
        )

        assertEquals("tt1", taste.seeds.first().id)
        assertEquals(3.0, taste.seeds.first().weight, 0.0)
        assertEquals(8, taste.seeds.size)
        assertEquals(3, taste.seeds.count { it.weight == 1.5 })
        assertTrue(taste.seeds.none { it.id == "tt2" })
    }

    @Test
    fun `an older favourite weighs less than a recent one`() {
        val now = 1_000L * DAY
        val taste = tasteOf(
            listOf(reaction("tt1", Reaction.LOVED, at = 0), reaction("tt2", Reaction.LOVED, at = now)),
            emptyList(),
            emptyList(),
            now,
        )

        assertEquals(listOf("tt2", "tt1"), taste.liked.map { it.id })
    }

    @Test
    fun `series, unfinished movies, and unknown id schemes never seed`() {
        val series = MediaPreview("tt5", MediaType.SERIES, "series", "Series")
        val taste = tasteOf(
            emptyList(),
            listOf(LibraryEntry(PROFILE, series.stableKey, series, 1, 1), LibraryEntry(PROFILE, "movie:kitsu:1", movie("kitsu:1"), 1, 1)),
            listOf(progress("tt6", completed = false)),
            NOW,
        )

        assertTrue(taste.seeds.isEmpty())
        assertTrue("tt6" in taste.known)
        assertFalse(taste.enough)
    }

    @Test
    fun `two movies are not enough taste, and saving more does not change that`() {
        val taste = taste(loved = listOf("tt1"), finished = listOf("tt2"), saved = listOf("tt3", "tt4", "tt5"))

        assertFalse(taste.enough)
        assertTrue(forYouRows(pool(), taste, 0).isEmpty())
    }

    @Test
    fun `nothing already seen, saved, or reacted to appears, by either id`() {
        val taste = taste(
            loved = listOf("tt1", "tt2", "tt3"),
            finished = listOf("tt100", "tmdb:101"),
            saved = listOf("tt102"),
            rejected = listOf("tt103"),
        )
        val shown = forYouRows(pool(), taste, 0).flatMap { it.items }.map { it.id }

        assertTrue(shown.isNotEmpty())
        assertTrue(shown.none { it in setOf("tt100", "tt101", "tt102", "tt103") })
    }

    @Test
    fun `a movie appears once and every row is worth reading`() {
        val rows = forYouRows(pool(), favourites(), 0)
        val ids = rows.flatMap { it.items }.map { it.id }

        assertEquals(ids.distinct(), ids)
        assertTrue(rows.all { it.items.size >= FOR_YOU_MINIMUM_ROW })
        assertEquals(ForYouReason.Picked, rows.first().reason)
        assertTrue(rows.any { it.reason is ForYouReason.Because })
        assertTrue(rows.any { it.reason == ForYouReason.Gems })
        assertTrue(rows.any { it.reason == ForYouReason.Director("Dee Rector") })
    }

    @Test
    fun `agreement between favourites outranks a better rated single match`() {
        val agreed = candidate(900, seeds = listOf("tt1", "tt2", "tt3"), rating = 7.0)
        val single = candidate(901, seeds = listOf("tt1"), rating = 9.0, votes = 20_000)

        val picked = forYouRows(pool() + single + agreed, favourites(), 0).first()

        assertEquals("tt900", picked.items.first().id)
    }

    @Test
    fun `rejecting a genre pushes it down at once`() {
        val horror = (0 until 6).map { candidate(500 + it, listOf("tt1"), genres = listOf("Horror"), rating = 7.6) }
        val drama = (0 until 6).map { candidate(600 + it, listOf("tt1"), genres = listOf("Drama"), rating = 7.5) }
        fun top(rejected: List<TitleReaction>): MediaPreview {
            val taste = tasteOf(
                listOf("tt1", "tt2", "tt3").map { reaction(it, Reaction.LOVED) } + rejected,
                emptyList(),
                emptyList(),
                NOW,
            )
            return forYouRows(horror + drama, taste, 0).first().items.first()
        }

        assertEquals(listOf("Horror"), top(emptyList()).genres)
        assertEquals(listOf("Drama"), top(listOf(reaction("tt9", Reaction.NOT_FOR_ME, genres = listOf("Horror")))).genres)
    }

    @Test
    fun `clearing a favourite removes the row it explained`() {
        val with = forYouRows(pool(), taste(loved = listOf("tt1", "tt2", "tt3", "tt4")), 0)
        val without = forYouRows(pool(), taste(loved = listOf("tt2", "tt3", "tt4")), 0)

        assertTrue(with.any { it.id == "because:tt1" })
        assertTrue(without.none { it.id == "because:tt1" })
    }

    @Test
    fun `the explained titles turn over daily and stay put within a day`() {
        fun because(day: Long) = forYouRows(pool(), favourites(), day).filter { it.reason is ForYouReason.Because }.map { it.id }

        assertEquals(because(5), because(5))
        assertTrue(because(5).first() != because(6).first())
    }

    @Test
    fun `one genre cannot fill the picks while others are available`() {
        val dramas = (0 until 40).map { candidate(500 + it, listOf("tt1"), genres = listOf("Drama"), rating = 8.5) }
        val comedies = (0 until 20).map { candidate(600 + it, listOf("tt1"), genres = listOf("Comedy"), rating = 7.0) }

        val picked = forYouRows(dramas + comedies, favourites(), 0).first().items

        assertTrue(picked.count { it.genres == listOf("Drama") } < picked.size)
    }

    @Test
    fun `each state says why there is nothing, and a pool on the device outlives a failure`() {
        fun status(available: Boolean = true, hasKey: Boolean = true, taste: Taste = favourites(), pool: List<RecommendationCandidate>? = null, failed: Boolean = false) =
            forYouState(available, hasKey, taste, pool, failed, 0).status

        assertEquals(ForYouStatus.UNAVAILABLE, status(available = false, pool = pool()))
        assertEquals(ForYouStatus.NEEDS_KEY, status(hasKey = false))
        assertEquals(ForYouStatus.NEEDS_TASTE, status(taste = taste(loved = listOf("tt1"))))
        assertEquals(ForYouStatus.LOADING, status())
        assertEquals(ForYouStatus.FAILED, status(failed = true))
        assertEquals(ForYouStatus.READY, status(pool = pool(), failed = true))
    }

    private fun favourites() = taste(loved = listOf("tt1", "tt2", "tt3"))

    /** Each of three favourites suggests 20 movies; ten gems and eight films by one director follow. */
    private fun pool(): List<RecommendationCandidate> =
        (0 until 60).map { candidate(100 + it, listOf("tt${it % 3 + 1}")) } +
            (0 until 10).map { candidate(200 + it, emptyList(), gem = true) } +
            (0 until 8).map { candidate(300 + it, emptyList(), director = "Dee Rector") }

    private fun candidate(
        id: Int,
        seeds: List<String>,
        genres: List<String> = listOf("Genre ${id % 7}"),
        rating: Double = 7.5,
        votes: Int = 1_000,
        gem: Boolean = false,
        director: String? = null,
    ) = RecommendationCandidate(id.toLong(), movie("tt$id", genres), seeds, director, gem, rating, votes)

    private fun taste(
        loved: List<String> = emptyList(),
        finished: List<String> = emptyList(),
        saved: List<String> = emptyList(),
        rejected: List<String> = emptyList(),
    ) = tasteOf(
        loved.map { reaction(it, Reaction.LOVED) } + rejected.map { reaction(it, Reaction.NOT_FOR_ME) },
        saved.map { LibraryEntry(PROFILE, "movie:$it", movie(it), NOW, NOW) },
        finished.map { progress(it, completed = true) },
        NOW,
    )

    private fun movie(id: String, genres: List<String> = emptyList()) =
        MediaPreview(id, MediaType.MOVIE, "movie", "Movie $id", genres = genres)

    private fun reaction(id: String, reaction: Reaction, at: Long = NOW, genres: List<String> = emptyList()) =
        TitleReaction(PROFILE, "movie:$id", movie(id, genres), reaction, at)

    private fun progress(id: String, completed: Boolean) =
        WatchProgress(PROFILE, "movie:$id", id, 10, 100, completed, NOW, movie(id))

    private companion object {
        const val PROFILE = "profile"
        const val DAY = 24L * 60 * 60 * 1000
        const val NOW = 1_000L * DAY
    }
}
