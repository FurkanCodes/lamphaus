package com.lamphaus.core.data.repository

import com.lamphaus.core.model.RecommendationSeed
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** SHR-PROD-20: each refresh costs a cloud invocation, so it is asked for rarely. */
class RecommendationPolicyTest {
    private val hour = 60L * 60 * 1000

    @Test
    fun `the first pool is fetched, then the same taste waits a week and a changed one a day`() {
        assertTrue(RecommendationRepository.needsRefresh(null, sameSeeds = false, now = 0))
        assertFalse(RecommendationRepository.needsRefresh(0, sameSeeds = false, now = 23 * hour))
        assertTrue(RecommendationRepository.needsRefresh(0, sameSeeds = false, now = 24 * hour))
        assertFalse(RecommendationRepository.needsRefresh(0, sameSeeds = true, now = 6 * 24 * hour))
        assertTrue(RecommendationRepository.needsRefresh(0, sameSeeds = true, now = 7 * 24 * hour))
    }

    @Test
    fun `a clock set back does not freeze the pool`() {
        assertTrue(RecommendationRepository.needsRefresh(10 * hour, sameSeeds = true, now = 0))
    }

    @Test
    fun `seed order does not count as a changed taste`() {
        val one = RecommendationSeed("tt1", 3.0)
        val two = RecommendationSeed("tt2", 1.0)
        assertEquals(RecommendationRepository.seedSignature(listOf(one, two)), RecommendationRepository.seedSignature(listOf(two, one)))
    }
}
