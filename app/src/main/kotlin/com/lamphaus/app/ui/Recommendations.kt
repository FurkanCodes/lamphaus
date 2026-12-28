package com.lamphaus.app.ui

import com.lamphaus.core.model.LibraryEntry
import com.lamphaus.core.model.MediaPreview
import com.lamphaus.core.model.MediaType
import com.lamphaus.core.model.Reaction
import com.lamphaus.core.model.RecommendationCandidate
import com.lamphaus.core.model.RecommendationSeed
import com.lamphaus.core.model.TitleReaction
import com.lamphaus.core.model.WatchProgress
import kotlin.math.exp

/** For You needs this many finished or loved movies before it says anything (SHR-PROD-20). */
internal const val FOR_YOU_MINIMUM_MOVIES = 3
internal const val FOR_YOU_MINIMUM_ROW = 4
internal const val FOR_YOU_ROW_LIMIT = 15
private const val MAX_SEEDS = 8

/** Saving a movie is interest, not enjoyment, so saved ones never crowd out watched ones. */
private const val MAX_LIBRARY_SEEDS = 3
private const val MAX_BECAUSE_ROWS = 3
private const val MAX_DIRECTOR_ROWS = 2

/** One genre may fill at most this share of Picked for you, and one director this many places. */
private const val GENRE_SHARE = 0.5
private const val DIRECTOR_CAP = 3

private const val LOVED = 3.0
private const val SAVED = 1.5
private const val FINISHED = 1.0
private const val DAY_MILLIS = 24.0 * 60 * 60 * 1000
private const val RECENCY_DAYS = 180.0

/** A movie the viewer liked. [weight] is what the reaction, save, or finish says; [recent] fades it with age. */
internal data class TasteSeed(
    val id: String,
    val name: String,
    val weight: Double,
    val recent: Double,
    val genres: List<String>,
)

/** What a profile's own activity says about its taste in movies. Never leaves the device whole. */
internal data class Taste(
    /** Everything liked, strongest first. */
    val liked: List<TasteSeed>,
    /** The few movies the edge is asked about. */
    val seeds: List<RecommendationSeed>,
    /** Ids of every movie already started, finished, saved, or reacted to. */
    val known: Set<String>,
    val dislikedGenres: List<List<String>>,
    val watchedOrLoved: Int,
) {
    val enough: Boolean get() = watchedOrLoved >= FOR_YOU_MINIMUM_MOVIES
}

private val SEED_ID = Regex("tt[0-9]{1,12}|tmdb:[0-9]{1,12}")

internal fun tasteOf(
    reactions: List<TitleReaction>,
    library: List<LibraryEntry>,
    progress: List<WatchProgress>,
    nowEpochMillis: Long,
): Taste {
    val movieProgress = progress.filter { it.preview?.type == MediaType.MOVIE || it.mediaKey.startsWith("movie:") }
    val finished = movieProgress.filter(WatchProgress::completed)
    val rejected = reactions.filter { it.reaction == Reaction.NOT_FOR_ME }
    val rejectedIds = rejected.mapTo(HashSet()) { it.preview.id }

    val liked = HashMap<String, TasteSeed>()
    fun like(media: MediaPreview, weight: Double, at: Long) {
        if (media.type != MediaType.MOVIE || media.id in rejectedIds || !SEED_ID.matches(media.id)) return
        val ageDays = ((nowEpochMillis - at) / DAY_MILLIS).coerceAtLeast(0.0)
        val recent = weight * (0.5 + 0.5 * exp(-ageDays / RECENCY_DAYS))
        val known = liked[media.id]
        if (known == null || weight > known.weight) {
            liked[media.id] = TasteSeed(media.id, media.name, weight, recent, media.genres.map(::genreKey))
        }
    }
    val loved = reactions.filter { it.reaction == Reaction.LOVED }
    loved.forEach { like(it.preview, LOVED, it.updatedAtEpochMillis) }
    // Watched outranks merely saved: a finished movie counts as finished even while in the Library.
    val finishedIds = finished.mapTo(HashSet()) { it.preview?.id ?: it.videoId }
    library.filter { it.preview.id !in finishedIds }.forEach { like(it.preview, SAVED, it.addedAtEpochMillis) }
    finished.forEach { row -> row.preview?.let { like(it, FINISHED, row.updatedAtEpochMillis) } }

    val ranked = liked.values.sortedWith(compareByDescending(TasteSeed::recent).thenBy(TasteSeed::id))
    var saved = 0
    val seeds = ranked.filter { it.weight != SAVED || saved++ < MAX_LIBRARY_SEEDS }.take(MAX_SEEDS)
    return Taste(
        liked = ranked,
        seeds = seeds.map { RecommendationSeed(it.id, it.weight) },
        known = buildSet {
            movieProgress.forEach { row ->
                add(row.videoId)
                add(row.mediaKey.substringAfter(':'))
                row.preview?.let { add(it.id) }
            }
            library.forEach { add(it.preview.id) }
            reactions.forEach { add(it.preview.id) }
        },
        dislikedGenres = rejected.map { it.preview.genres.map(::genreKey) },
        watchedOrLoved = (finishedIds + loved.map { it.preview.id }).size,
    )
}

/** Add-ons and TMDB spell a few genres differently. */
private fun genreKey(name: String): String = when (val key = name.trim().lowercase()) {
    "sci-fi", "scifi" -> "science fiction"
    else -> key
}

sealed interface ForYouReason {
    data object Picked : ForYouReason
    data class Because(val title: String, val loved: Boolean) : ForYouReason
    data class Director(val name: String) : ForYouReason
    data object Gems : ForYouReason
}

data class ForYouRow(
    val id: String,
    val reason: ForYouReason,
    val items: List<MediaPreview>,
)

/** What For You has to show, or why it has nothing yet (SHR-PROD-20). */
data class ForYouState(
    val status: ForYouStatus = ForYouStatus.UNAVAILABLE,
    val rows: List<ForYouRow> = emptyList(),
)

enum class ForYouStatus {
    /** A child profile, or an app without a cloud: not offered at all. */
    UNAVAILABLE,

    /** The account has no TMDB key. */
    NEEDS_KEY,

    /** Fewer than three finished or loved movies. */
    NEEDS_TASTE,
    LOADING,

    /** The first pool could not be fetched; Retry asks again. */
    FAILED,

    /** Has a pool. No rows means nothing new was found. */
    READY,
}

/** Pure, so every state is testable. A pool already on the device always wins over loading or failure. */
internal fun forYouState(
    available: Boolean,
    hasKey: Boolean,
    taste: Taste,
    candidates: List<RecommendationCandidate>?,
    failed: Boolean,
    epochDay: Long,
): ForYouState = when {
    !available -> ForYouState(ForYouStatus.UNAVAILABLE)
    !hasKey -> ForYouState(ForYouStatus.NEEDS_KEY)
    !taste.enough -> ForYouState(ForYouStatus.NEEDS_TASTE)
    candidates != null -> ForYouState(ForYouStatus.READY, forYouRows(candidates, taste, epochDay))
    failed -> ForYouState(ForYouStatus.FAILED)
    else -> ForYouState(ForYouStatus.LOADING)
}

/**
 * For You's rows from the last [candidates] and the viewer's current [taste].
 * Pure and quick, so a reaction, a finish, or a save re-ranks at once without
 * asking the cloud. A movie appears in one row only, and a row too short to
 * be worth reading is left out. [epochDay] turns the "Because you…" titles
 * over daily.
 */
internal fun forYouRows(
    candidates: List<RecommendationCandidate>,
    taste: Taste,
    epochDay: Long,
): List<ForYouRow> {
    if (!taste.enough) return emptyList()
    val likedById = taste.liked.associateBy(TasteSeed::id)
    val genreTaste = genreTaste(taste)
    val ranked = candidates
        .filter { it.preview.id !in taste.known && "tmdb:${it.tmdbId}" !in taste.known }
        .distinctBy { it.preview.id }
        .map { it to score(it, likedById, genreTaste) }
        .sortedWith(compareByDescending<Pair<RecommendationCandidate, Double>> { it.second }.thenBy { it.first.tmdbId })
        .map { it.first }

    val used = HashSet<String>()
    fun row(id: String, reason: ForYouReason, limit: Int = FOR_YOU_ROW_LIMIT, from: List<RecommendationCandidate>): ForYouRow? {
        val items = from.asSequence().filter { it.preview.id !in used }.take(limit).toList()
        if (items.size < FOR_YOU_MINIMUM_ROW) return null
        items.forEach { used += it.preview.id }
        return ForYouRow(id, reason, items.map(RecommendationCandidate::preview))
    }

    // Picks keep to a quarter of the pool so the rows that explain themselves still fill.
    val recommended = ranked.filter { candidate -> candidate.seeds.any(likedById::containsKey) }
    val pickedLimit = (recommended.size / 4).coerceIn(FOR_YOU_MINIMUM_ROW, FOR_YOU_ROW_LIMIT)
    val picked = row("picked", ForYouReason.Picked, pickedLimit, varied(recommended, pickedLimit))

    val explainable = taste.liked.filter { seed -> ranked.count { seed.id in it.seeds } >= FOR_YOU_MINIMUM_ROW }.take(MAX_SEEDS)
    val today = if (explainable.isEmpty()) 0 else epochDay.mod(explainable.size)
    val because = (explainable.drop(today) + explainable.take(today)).asSequence()
        .mapNotNull { seed ->
            row(
                "because:${seed.id}",
                ForYouReason.Because(seed.name, loved = seed.weight == LOVED),
                from = ranked.filter { seed.id in it.seeds },
            )
        }
        .take(MAX_BECAUSE_ROWS)
        .toList()
    val gems = row("gems", ForYouReason.Gems, from = ranked.filter(RecommendationCandidate::gem))
    val directors = ranked.mapNotNull(RecommendationCandidate::director).distinct().asSequence()
        .mapNotNull { name -> row("director:$name", ForYouReason.Director(name), from = ranked.filter { it.director == name }) }
        .take(MAX_DIRECTOR_ROWS)
        .toList()

    return listOfNotNull(
        picked,
        because.getOrNull(0),
        gems,
        because.getOrNull(1),
        directors.getOrNull(0),
        because.getOrNull(2),
        directors.getOrNull(1),
    )
}

/** How each genre sits with the viewer, from -1 (what they reject) to 1 (what they return to). */
private fun genreTaste(taste: Taste): Map<String, Double> {
    val totals = HashMap<String, Double>()
    taste.liked.forEach { seed -> seed.genres.forEach { totals.merge(it, seed.recent, Double::plus) } }
    taste.dislikedGenres.forEach { genres -> genres.forEach { totals.merge(it, -FINISHED * 2, Double::plus) } }
    val strongest = totals.values.maxOfOrNull { kotlin.math.abs(it) }?.takeIf { it > 0 } ?: return emptyMap()
    return totals.mapValues { it.value / strongest }
}

private fun score(
    candidate: RecommendationCandidate,
    liked: Map<String, TasteSeed>,
    genreTaste: Map<String, Double>,
): Double {
    val sources = candidate.seeds.mapNotNull(liked::get)
    val agreement = 0.75 * (sources.size - 1).coerceAtLeast(0)
    // A few enthusiastic votes say less than many: ratings lean toward average until about 300 votes.
    val rating = (candidate.voteAverage * candidate.voteCount + 6.5 * 300) / (candidate.voteCount + 300)
    val genres = candidate.preview.genres.map { genreTaste[genreKey(it)] ?: 0.0 }
    val fit = if (genres.isEmpty()) 0.0 else genres.average()
    return sources.sumOf(TasteSeed::recent) + agreement + (rating - 6.5) + 1.5 * fit +
        (if (candidate.director != null) 0.75 else 0.0)
}

/** The best [limit], held to a few per genre and director, then filled up in order if that leaves gaps. */
private fun varied(ranked: List<RecommendationCandidate>, limit: Int): List<RecommendationCandidate> {
    val genreCap = (limit * GENRE_SHARE).toInt().coerceAtLeast(2)
    val genres = HashMap<String, Int>()
    val directors = HashMap<String, Int>()
    val (chosen, rest) = ranked.partition { candidate ->
        val genre = candidate.preview.genres.firstOrNull()?.let(::genreKey)
        val fits = (genre == null || (genres[genre] ?: 0) < genreCap) &&
            (candidate.director == null || (directors[candidate.director] ?: 0) < DIRECTOR_CAP)
        if (fits) {
            genre?.let { genres.merge(it, 1, Int::plus) }
            candidate.director?.let { directors.merge(it, 1, Int::plus) }
        }
        fits
    }
    return chosen + rest
}
