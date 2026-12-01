package com.lamphaus.core.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class SubtitleSpeechSyncTest {

    @Test
    fun `aligns positive subtitle delay when subtitles arrive too early`() {
        // Speech occurs at t; cues are authored 2400ms earlier -> delay must be +2400ms.
        val spokenSpans = listOf(
            2_000L to 4_200L,
            6_500L to 8_800L,
            11_000L to 12_900L,
            15_500L to 18_400L,
            21_000L to 23_200L,
        )
        val trueDelay = 2_400L
        val cues = spokenSpans.mapIndexed { idx, (start, end) ->
            SubtitleCue(start - trueDelay, end - trueDelay, "Line $idx")
        }
        val window = synthesizeWindow(0L, 26_000L, spokenSpans)

        val result = SubtitleSpeechSync.align(window, cues, currentDelayMillis = 0L)
        assertTrue("Expected Aligned, got $result", result is SpeechSyncResult.Aligned)
        val aligned = result as SpeechSyncResult.Aligned
        assertTrue(
            "Expected delay near $trueDelay, got ${aligned.delayMillis}",
            abs(aligned.delayMillis - trueDelay) <= 100L,
        )
        // Verify sign matches manual syncByLineDelayMillis at the first spoken cue.
        val expectedFromManual = syncByLineDelayMillis(spokenSpans[1].first + LINE_SYNC_LEAD_MILLIS, cues[1].startMillis)
        assertEquals(expectedFromManual, aligned.delayMillis)
    }

    @Test
    fun `aligns negative subtitle delay when subtitles arrive too late`() {
        val spokenSpans = listOf(
            5_000L to 7_100L,
            9_500L to 11_700L,
            14_200L to 16_000L,
            18_800L to 21_400L,
            24_000L to 26_300L,
        )
        val trueDelay = -3_700L
        val cues = spokenSpans.mapIndexed { idx, (start, end) ->
            SubtitleCue(start - trueDelay, end - trueDelay, "Line $idx")
        }
        val window = synthesizeWindow(0L, 30_000L, spokenSpans)

        val result = SubtitleSpeechSync.align(window, cues, currentDelayMillis = 0L)
        assertTrue("Expected Aligned, got $result", result is SpeechSyncResult.Aligned)
        val aligned = result as SpeechSyncResult.Aligned
        assertTrue(
            "Expected delay near $trueDelay, got ${aligned.delayMillis}",
            abs(aligned.delayMillis - trueDelay) <= 100L,
        )
    }

    @Test
    fun `aligns large offset within 30s window`() {
        val spokenSpans = listOf(
            29_000L to 30_200L,
            31_100L to 34_800L,
            37_500L to 38_400L,
            41_000L to 45_600L,
            49_200L to 50_700L,
        )
        val trueDelay = 18_500L
        val cues = spokenSpans.mapIndexed { idx, (start, end) ->
            SubtitleCue(start - trueDelay, end - trueDelay, "Line $idx")
        }
        val window = synthesizeWindow(28_000L, 54_000L, spokenSpans)

        val result = SubtitleSpeechSync.align(window, cues, currentDelayMillis = 0L)
        assertTrue("Expected Aligned, got $result", result is SpeechSyncResult.Aligned)
        val aligned = result as SpeechSyncResult.Aligned
        assertTrue(
            "Expected delay near $trueDelay, got ${aligned.delayMillis}",
            abs(aligned.delayMillis - trueDelay) <= 100L,
        )
    }

    @Test
    fun `returns AlreadyInSync when computed delay matches current delay within tolerance`() {
        val spokenSpans = listOf(
            2_000L to 4_200L,
            6_500L to 8_800L,
            11_000L to 12_900L,
            15_500L to 18_400L,
            21_000L to 23_200L,
        )
        val cues = spokenSpans.mapIndexed { idx, (start, end) ->
            SubtitleCue(start, end, "Line $idx")
        }
        val window = synthesizeWindow(0L, 26_000L, spokenSpans)

        val result = SubtitleSpeechSync.align(window, cues, currentDelayMillis = 50L)
        assertTrue("Expected AlreadyInSync, got $result", result is SpeechSyncResult.AlreadyInSync)
    }

    @Test
    fun `rejects short audio windows`() {
        val window = SpeechActivityWindow(0L, FloatArray(100) { 0.2f })
        val cues = listOf(
            SubtitleCue(1_000L, 2_000L, "One"),
            SubtitleCue(3_000L, 4_000L, "Two"),
        )
        val result = SubtitleSpeechSync.align(window, cues)
        assertEquals(SpeechSyncResult.Unmatched(SpeechSyncUnmatchedReason.NEEDS_MORE_SPEECH), result)
    }

    @Test
    fun `rejects silence and flat continuous noise`() {
        val cues = listOf(
            SubtitleCue(2_000L, 4_000L, "One"),
            SubtitleCue(7_000L, 9_000L, "Two"),
            SubtitleCue(12_000L, 14_000L, "Three"),
        )
        val silence = SpeechActivityWindow(0L, FloatArray(400) { 0f })
        assertEquals(
            SpeechSyncResult.Unmatched(SpeechSyncUnmatchedReason.NOT_ENOUGH_DIALOGUE),
            SubtitleSpeechSync.align(silence, cues),
        )

        val flatNoise = SpeechActivityWindow(0L, FloatArray(400) { 0.45f })
        assertEquals(
            SpeechSyncResult.Unmatched(SpeechSyncUnmatchedReason.NOT_ENOUGH_DIALOGUE),
            SubtitleSpeechSync.align(flatNoise, cues),
        )
    }

    @Test
    fun `rejects fewer than two spoken cues`() {
        val spokenSpans = listOf(
            2_000L to 4_200L,
            6_500L to 8_800L,
            11_000L to 12_900L,
        )
        val window = synthesizeWindow(0L, 16_000L, spokenSpans)
        val cues = listOf(
            SubtitleCue(2_000L, 4_200L, "Only spoken line"),
            SubtitleCue(6_500L, 8_800L, "[music playing]"),
        )
        val result = SubtitleSpeechSync.align(window, cues)
        assertEquals(SpeechSyncResult.Unmatched(SpeechSyncUnmatchedReason.NOT_ENOUGH_SUBTITLES), result)
    }

    @Test
    fun `ignores SDH non-speech cues and static banners`() {
        assertFalse(SubtitleSpeechSync.isSpokenCue(SubtitleCue(0L, 2_000L, "[music playing]")))
        assertFalse(SubtitleSpeechSync.isSpokenCue(SubtitleCue(0L, 2_000L, "(explosion)")))
        assertFalse(SubtitleSpeechSync.isSpokenCue(SubtitleCue(0L, 2_000L, "{\\an8}")))
        assertFalse(SubtitleSpeechSync.isSpokenCue(SubtitleCue(0L, 2_000L, "<i></i>")))
        assertFalse(SubtitleSpeechSync.isSpokenCue(SubtitleCue(0L, 2_000L, "♪ ♪")))
        assertFalse(SubtitleSpeechSync.isSpokenCue(SubtitleCue(0L, 20_000L, "Directed by someone")))
        assertTrue(SubtitleSpeechSync.isSpokenCue(SubtitleCue(0L, 2_000L, "[sighs] Let's go.")))
        assertTrue(SubtitleSpeechSync.isSpokenCue(SubtitleCue(0L, 2_000L, "{\\i1}Hello{\\i0}")))
        assertTrue(SubtitleSpeechSync.isSpokenCue(SubtitleCue(0L, 2_000L, "<i>Hello</i>")))
        assertTrue(SubtitleSpeechSync.isSpokenCue(SubtitleCue(0L, 2_000L, "(Hello")))
        assertTrue(SubtitleSpeechSync.isSpokenCue(SubtitleCue(0L, 2_000L, "♪ la la ♪")))

        val spokenSpans = listOf(
            2_000L to 4_200L,
            6_500L to 8_800L,
            11_000L to 12_900L,
            15_500L to 18_400L,
            21_000L to 23_200L,
        )
        val trueDelay = 1_800L
        val cues = spokenSpans.mapIndexed { idx, (start, end) ->
            SubtitleCue(start - trueDelay, end - trueDelay, "Line $idx")
        } + listOf(
            SubtitleCue(0L, 1_500L, "[dramatic music]"),
            SubtitleCue(9_000L, 10_500L, "(footsteps)"),
        )
        val window = synthesizeWindow(0L, 26_000L, spokenSpans)
        val result = SubtitleSpeechSync.align(window, cues) as SpeechSyncResult.Aligned
        assertTrue(abs(result.delayMillis - trueDelay) <= 100L)
    }

    @Test
    fun `rejects ambiguous periodic signal with LOW_CONFIDENCE`() {
        // Perfectly periodic 2s-on / 2s-off speech and cues create identical peaks at every +4s shift.
        val spans = (0 until 7).map { i ->
            val start = i * 4_000L
            start to (start + 1_800L)
        }
        val window = synthesizeWindow(0L, 30_000L, spans)
        val cues = spans.mapIndexed { idx, (start, end) -> SubtitleCue(start, end, "Beat $idx") }

        val result = SubtitleSpeechSync.align(window, cues)
        assertEquals(SpeechSyncResult.Unmatched(SpeechSyncUnmatchedReason.LOW_CONFIDENCE), result)
    }

    private fun synthesizeWindow(
        startMillis: Long,
        endMillis: Long,
        spokenSpans: List<Pair<Long, Long>>,
    ): SpeechActivityWindow {
        val binMillis = SPEECH_SYNC_BIN_MILLIS
        val startBin = startMillis / binMillis
        val totalBins = ((endMillis - startMillis) / binMillis).toInt()
        val energies = FloatArray(totalBins) { i ->
            val t = (startBin + i) * binMillis
            val inSpeech = spokenSpans.any { (s, e) -> t in s until e }
            if (inSpeech) 0.35f else 0.01f
        }
        return SpeechActivityWindow(startBin = startBin, energies = energies, binMillis = binMillis)
    }
}
