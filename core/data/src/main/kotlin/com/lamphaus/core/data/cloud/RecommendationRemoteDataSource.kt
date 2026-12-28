package com.lamphaus.core.data.cloud

import com.lamphaus.core.model.RecommendationPool
import com.lamphaus.core.model.RecommendationRequest
import io.github.jan.supabase.SupabaseClient
import io.github.jan.supabase.functions.functions
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.contentType
import io.ktor.http.isSuccess
import kotlinx.serialization.json.Json

/** Fetches candidate movies; an interface so repositories test with fakes (SHR-ARC-15). */
fun interface RecommendationRemoteSource {
    suspend fun fetch(request: RecommendationRequest): RecommendationPool
}

/**
 * Supabase implementation: `resolve-recommendations` asks TMDB with the
 * account's own key, which never reaches the client (SHR-PROD-06).
 */
class SupabaseRecommendationRemoteDataSource(
    private val supabase: SupabaseClient,
    private val json: Json,
) : RecommendationRemoteSource {
    override suspend fun fetch(request: RecommendationRequest): RecommendationPool {
        val response = supabase.functions.buildEdgeFunction(FUNCTION_RESOLVE_RECOMMENDATIONS)
            .invoke(json.encodeToString(RecommendationRequest.serializer(), request)) {
                contentType(ContentType.Application.Json)
            }
        val body = response.bodyAsText()
        if (!response.status.isSuccess()) {
            throw SupabaseFunctionException(
                statusCode = response.status.value,
                responseCode = extractFunctionErrorCode(json, body),
                message = "edge function returned ${response.status.value}: " +
                    CloudLog.clamp(CloudLog.sanitize(body)),
            )
        }
        return json.decodeFromString(RecommendationPool.serializer(), body)
    }

    private companion object {
        const val FUNCTION_RESOLVE_RECOMMENDATIONS = "resolve-recommendations"
    }
}
