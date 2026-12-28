package com.lamphaus.core.model

import kotlinx.serialization.Serializable

/** One movie the viewer liked, asked about by the edge (SHR-PROD-20). [id] is an IMDb id or `tmdb:<id>`. */
@Serializable
data class RecommendationSeed(
    val id: String,
    val weight: Double,
)

@Serializable
data class RecommendationRequest(
    val seeds: List<RecommendationSeed>,
)

/**
 * A movie the edge found for the viewer, and why: [seeds] recommended it,
 * [director] made it, or it is a lesser-known [gem] in their genres.
 */
@Serializable
data class RecommendationCandidate(
    val tmdbId: Long,
    val preview: MediaPreview,
    val seeds: List<String> = emptyList(),
    val director: String? = null,
    val gem: Boolean = false,
    val voteAverage: Double = 0.0,
    val voteCount: Int = 0,
)

@Serializable
data class RecommendationPool(
    val candidates: List<RecommendationCandidate> = emptyList(),
)
