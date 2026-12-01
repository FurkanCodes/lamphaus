package com.lamphaus.core.model

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

const val SPEECH_SYNC_BIN_MILLIS = 50L
const val SPEECH_SYNC_MAX_SHIFT_MILLIS = 30_000L
const val SPEECH_SYNC_MIN_AUDIO_MILLIS = 8_000L
const val SPEECH_SYNC_ALREADY_ALIGNED_TOLERANCE_MILLIS = 150L

/**
 * Rolling speech-band energy envelope captured from decoded PCM audio on a
 * uniform time grid (PLY-SUB-02).
 */
data class SpeechActivityWindow(
    val startBin: Long,
    val energies: FloatArray,
    val binMillis: Long = SPEECH_SYNC_BIN_MILLIS,
) {
    val durationMillis: Long get() = energies.size * binMillis

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is SpeechActivityWindow) return false
        return startBin == other.startBin &&
            binMillis == other.binMillis &&
            energies.contentEquals(other.energies)
    }

    override fun hashCode(): Int {
        var result = startBin.hashCode()
        result = 31 * result + binMillis.hashCode()
        result = 31 * result + energies.contentHashCode()
        return result
    }
}

enum class SpeechSyncUnmatchedReason {
    NEEDS_MORE_SPEECH,
    NOT_ENOUGH_DIALOGUE,
    NOT_ENOUGH_SUBTITLES,
    LOW_CONFIDENCE,
}

sealed interface SpeechSyncResult {
    data class Aligned(
        val delayMillis: Long,
        val correlation: Float,
        val zScore: Float,
    ) : SpeechSyncResult

    data class AlreadyInSync(
        val delayMillis: Long,
        val correlation: Float,
    ) : SpeechSyncResult

    data class Unmatched(
        val reason: SpeechSyncUnmatchedReason,
    ) : SpeechSyncResult
}

/**
 * On-device cross-correlation between recent speech energy and parsed sidecar
 * subtitle intervals (PLY-SUB-02).
 *
 * Sign convention matches [syncByLineDelayMillis] and ExoPlayer's
 * `SubtitleOffsetRenderer` / mpv's `sub-delay`: positive `delayMillis` shifts
 * subtitles later, so at video bin `t` the renderer displays cues from `t - lag`.
 */
object SubtitleSpeechSync {

    private const val MAX_SPOKEN_CUE_DURATION_MILLIS = 15_000L
    private const val MIN_CUE_WIDTH_BINS = 4L
    private const val PEAK_EXCLUSION_MILLIS = 1_000L
    private const val MIN_PEAK_CORRELATION = 0.28f
    private const val MIN_PEAK_Z_SCORE = 3.2f
    private const val MIN_PEAK_MARGIN = 0.06f

    /**
     * Keeps genuine spoken lines while discarding static banners, long credits,
     * and hearing-impaired sound descriptors such as `[music playing]`.
     */
    fun isSpokenCue(cue: SubtitleCue): Boolean {
        val duration = cue.endMillis - cue.startMillis
        if (duration <= 0L || duration > MAX_SPOKEN_CUE_DURATION_MILLIS) return false
        return hasSpokenContent(cue.text)
    }

    private fun hasSpokenContent(text: String): Boolean {
        var i = 0
        while (i < text.length) {
            val c = text[i]
            val closer = when (c) {
                '[' -> ']'
                '(' -> ')'
                '{' -> '}'
                '<' -> '>'
                else -> '\u0000'
            }
            if (closer != '\u0000') {
                val closeIdx = text.indexOf(closer, i + 1)
                if (closeIdx != -1) {
                    i = closeIdx + 1
                    continue
                }
            }
            if (c != '♪' && c != '♫' && c.isLetterOrDigit()) {
                return true
            }
            i++
        }
        return false
    }

    fun align(
        window: SpeechActivityWindow,
        cues: List<SubtitleCue>,
        currentDelayMillis: Long = 0L,
        maxShiftMillis: Long = SPEECH_SYNC_MAX_SHIFT_MILLIS,
    ): SpeechSyncResult {
        val binMillis = window.binMillis
        val n = window.energies.size
        if (binMillis <= 0L || n * binMillis < SPEECH_SYNC_MIN_AUDIO_MILLIS) {
            return SpeechSyncResult.Unmatched(SpeechSyncUnmatchedReason.NEEDS_MORE_SPEECH)
        }

        val sorted = window.energies.copyOf().apply { sort() }
        val p25 = percentile(sorted, 0.25f)
        val p85 = percentile(sorted, 0.85f)
        if (p85 < 1e-4f || p85 / max(p25, 1e-5f) < 1.35f) {
            return SpeechSyncResult.Unmatched(SpeechSyncUnmatchedReason.NOT_ENOUGH_DIALOGUE)
        }

        val threshold = p25 + 0.35f * (p85 - p25)
        val scale = (p85 - threshold).coerceAtLeast(1e-5f)
        val vad = FloatArray(n) { i -> ((window.energies[i] - threshold) / scale).coerceIn(0f, 1f) }

        val smoothed = FloatArray(n)
        var activeCount = 0
        var sumA = 0f
        for (i in 0 until n) {
            val from = max(0, i - 1)
            val to = min(n - 1, i + 1)
            var acc = 0f
            for (j in from..to) acc += vad[j]
            val value = acc / (to - from + 1)
            smoothed[i] = value
            sumA += value
            if (value > 0.3f) activeCount++
        }
        val activeFraction = activeCount.toFloat() / n
        if (activeFraction < 0.05f || activeFraction > 0.92f) {
            return SpeechSyncResult.Unmatched(SpeechSyncUnmatchedReason.NOT_ENOUGH_DIALOGUE)
        }

        val meanA = sumA / n
        val normA = FloatArray(n)
        var normSq = 0f
        for (i in 0 until n) {
            val centered = smoothed[i] - meanA
            normA[i] = centered
            normSq += centered * centered
        }
        val l2 = sqrt(normSq)
        if (l2 < 1e-5f) {
            return SpeechSyncResult.Unmatched(SpeechSyncUnmatchedReason.NOT_ENOUGH_DIALOGUE)
        }
        for (i in 0 until n) {
            normA[i] /= l2
        }

        val maxLagBins = (maxShiftMillis.coerceAtLeast(0L) / binMillis).toInt()
        val gridStartBin = window.startBin - maxLagBins
        val gridLen = n + 2 * maxLagBins
        val cueGrid = FloatArray(gridLen)
        var overlappingCues = 0
        for (cue in cues) {
            if (!isSpokenCue(cue)) continue
            val cueStartBin = cue.startMillis / binMillis
            val cueEndBin = (cue.endMillis + binMillis - 1L) / binMillis
            val clampedEndBin = max(cueStartBin + MIN_CUE_WIDTH_BINS, cueEndBin)
            if (clampedEndBin <= gridStartBin || cueStartBin >= gridStartBin + gridLen) continue
            overlappingCues++
            val startIdx = max(0L, cueStartBin - gridStartBin).toInt()
            val endIdx = min(gridLen.toLong(), clampedEndBin - gridStartBin).toInt()
            for (idx in startIdx until endIdx) {
                cueGrid[idx] = 1f
            }
        }
        if (overlappingCues < 2) {
            return SpeechSyncResult.Unmatched(SpeechSyncUnmatchedReason.NOT_ENOUGH_SUBTITLES)
        }

        val prefix = FloatArray(gridLen + 1)
        for (i in 0 until gridLen) {
            prefix[i + 1] = prefix[i] + cueGrid[i]
        }

        val lagCount = 2 * maxLagBins + 1
        val scores = FloatArray(lagCount) { Float.NaN }
        var bestLag = 0
        var bestScore = Float.NEGATIVE_INFINITY
        for (lag in -maxLagBins..maxLagBins) {
            val offset = maxLagBins - lag
            val sumC = prefix[offset + n] - prefix[offset]
            val varC = sumC - (sumC * sumC) / n
            if (varC < 1e-3f) continue
            var dot = 0f
            for (i in 0 until n) {
                dot += normA[i] * cueGrid[offset + i]
            }
            val score = dot / sqrt(varC)
            scores[lag + maxLagBins] = score
            if (score > bestScore) {
                bestScore = score
                bestLag = lag
            }
        }
        if (bestScore.isInfinite() || bestScore.isNaN()) {
            return SpeechSyncResult.Unmatched(SpeechSyncUnmatchedReason.NOT_ENOUGH_SUBTITLES)
        }

        val excludeBins = (PEAK_EXCLUSION_MILLIS / binMillis).toInt()
        var secondScore = Float.NEGATIVE_INFINITY
        var offSum = 0.0
        var offSumSq = 0.0
        var offCount = 0
        for (lag in -maxLagBins..maxLagBins) {
            if (abs(lag - bestLag) <= excludeBins) continue
            val s = scores[lag + maxLagBins]
            if (s.isNaN()) continue
            if (s > secondScore) secondScore = s
            offSum += s
            offSumSq += s * s
            offCount++
        }
        if (offCount < 2 || secondScore.isInfinite()) {
            return SpeechSyncResult.Unmatched(SpeechSyncUnmatchedReason.LOW_CONFIDENCE)
        }

        val offMean = (offSum / offCount).toFloat()
        val offVar = max(0.0, (offSumSq / offCount) - (offMean * offMean)).toFloat()
        val offStd = sqrt(offVar).coerceAtLeast(1e-4f)
        val zScore = (bestScore - offMean) / offStd
        val margin = bestScore - secondScore

        if (bestScore < MIN_PEAK_CORRELATION || zScore < MIN_PEAK_Z_SCORE || margin < MIN_PEAK_MARGIN) {
            return SpeechSyncResult.Unmatched(SpeechSyncUnmatchedReason.LOW_CONFIDENCE)
        }

        val delayMillis = clampSubtitleDelayMillis(bestLag * binMillis)
        if (abs(delayMillis - currentDelayMillis) < SPEECH_SYNC_ALREADY_ALIGNED_TOLERANCE_MILLIS) {
            return SpeechSyncResult.AlreadyInSync(delayMillis, bestScore)
        }
        return SpeechSyncResult.Aligned(delayMillis, bestScore, zScore)
    }

    private fun percentile(sorted: FloatArray, fraction: Float): Float {
        if (sorted.isEmpty()) return 0f
        val index = ((sorted.size - 1) * fraction).toInt().coerceIn(0, sorted.lastIndex)
        return sorted[index]
    }
}
