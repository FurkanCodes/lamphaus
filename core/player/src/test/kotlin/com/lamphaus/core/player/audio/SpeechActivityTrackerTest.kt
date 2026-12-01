package com.lamphaus.core.player.audio

import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import com.lamphaus.core.model.SpeechSyncResult
import com.lamphaus.core.model.SubtitleCue
import com.lamphaus.core.model.SubtitleSpeechSync
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SpeechActivityTrackerTest {

    private val sampleRate = 48_000

    private fun pcmFormat(encoding: Int, channels: Int, rate: Int = sampleRate): Format =
        Format.Builder()
            .setSampleMimeType(MimeTypes.AUDIO_RAW)
            .setPcmEncoding(encoding)
            .setSampleRate(rate)
            .setChannelCount(channels)
            .build()

    private fun feedSine(
        tracker: SpeechActivityTracker,
        freqHz: Double,
        durationMillis: Long,
        channels: Int,
        startPtsUs: Long = 0L,
        amplitude: Float = 0.5f,
        channelScale: (Int) -> Float = { 1f },
    ) {
        val totalFrames = ((durationMillis * sampleRate) / 1000L).toInt()
        val buf = ByteBuffer.allocate(totalFrames * channels * 2).order(ByteOrder.nativeOrder())
        for (frame in 0 until totalFrames) {
            val s = amplitude * sin(2.0 * PI * freqHz * frame / sampleRate).toFloat()
            for (ch in 0 until channels) {
                val sample = (s * channelScale(ch)).coerceIn(-1f, 1f)
                buf.putShort((sample * 32767f).toInt().toShort())
            }
        }
        buf.flip()
        tracker.onPcmConsumed(buf, 0, buf.limit(), startPtsUs)
    }

    @Test
    fun `speech band 1kHz yields higher energy than 60Hz rumble`() {
        val trackerSpeech = SpeechActivityTracker()
        trackerSpeech.configure(pcmFormat(C.ENCODING_PCM_16BIT, 2))
        feedSine(trackerSpeech, freqHz = 1000.0, durationMillis = 1_500L, channels = 2)
        val speechMean = trackerSpeech.snapshot().window!!.energies.drop(4).average()

        val trackerRumble = SpeechActivityTracker()
        trackerRumble.configure(pcmFormat(C.ENCODING_PCM_16BIT, 2))
        feedSine(trackerRumble, freqHz = 60.0, durationMillis = 1_500L, channels = 2)
        val rumbleMean = trackerRumble.snapshot().window!!.energies.drop(4).average()

        assertTrue("Expected speech ($speechMean) >> rumble ($rumbleMean)", speechMean > rumbleMean * 8.0)
    }

    @Test
    fun `surround 5_1 isolates centre channel and ignores loud LFE and fronts`() {
        val trackerCentreOnly = SpeechActivityTracker()
        trackerCentreOnly.configure(pcmFormat(C.ENCODING_PCM_16BIT, 6))
        feedSine(
            trackerCentreOnly,
            freqHz = 1000.0,
            durationMillis = 1_000L,
            channels = 6,
            channelScale = { ch -> if (ch == 2) 0.7f else 0f },
        )
        val centreEnergy = trackerCentreOnly.snapshot().window!!.energies.drop(4).average()

        val trackerNoCentre = SpeechActivityTracker()
        trackerNoCentre.configure(pcmFormat(C.ENCODING_PCM_16BIT, 6))
        feedSine(
            trackerNoCentre,
            freqHz = 1000.0,
            durationMillis = 1_000L,
            channels = 6,
            channelScale = { ch -> if (ch == 2) 0f else 0.9f },
        )
        val noCentreEnergy = trackerNoCentre.snapshot().window!!.energies.drop(4).average()

        assertTrue("Expected centre ($centreEnergy) >> non-centre ($noCentreEnergy)", centreEnergy > 0.1 && noCentreEnergy < 1e-5)
    }

    @Test
    fun `parses 16-bit, float, 24-bit, and 32-bit PCM encodings`() {
        val encodings = listOf(
            C.ENCODING_PCM_16BIT,
            C.ENCODING_PCM_FLOAT,
            C.ENCODING_PCM_24BIT,
            C.ENCODING_PCM_32BIT,
        )
        for (encoding in encodings) {
            val tracker = SpeechActivityTracker()
            tracker.configure(pcmFormat(encoding, 1))
            assertTrue("encoding $encoding should be trackable", tracker.isTrackingPcm)
            val frames = sampleRate / 2 // 500 ms
            val bytesPerSample = when (encoding) {
                C.ENCODING_PCM_16BIT -> 2
                C.ENCODING_PCM_24BIT -> 3
                else -> 4
            }
            val buf = ByteBuffer.allocate(frames * bytesPerSample).order(ByteOrder.nativeOrder())
            for (f in 0 until frames) {
                val v = 0.5f * sin(2.0 * PI * 1000.0 * f / sampleRate).toFloat()
                when (encoding) {
                    C.ENCODING_PCM_16BIT -> buf.putShort((v * 32767f).toInt().toShort())
                    C.ENCODING_PCM_FLOAT -> buf.putFloat(v)
                    C.ENCODING_PCM_24BIT -> {
                        val i24 = (v * 8388607f).toInt()
                        if (buf.order() == ByteOrder.LITTLE_ENDIAN) {
                            buf.put((i24 and 0xFF).toByte())
                            buf.put(((i24 shr 8) and 0xFF).toByte())
                            buf.put(((i24 shr 16) and 0xFF).toByte())
                        } else {
                            buf.put(((i24 shr 16) and 0xFF).toByte())
                            buf.put(((i24 shr 8) and 0xFF).toByte())
                            (i24 and 0xFF).let { buf.put(it.toByte()) }
                        }
                    }
                    C.ENCODING_PCM_32BIT -> buf.putInt((v * 2147483647f).toInt())
                }
            }
            buf.flip()
            tracker.onPcmConsumed(buf, 0, buf.limit(), 0L)
            val snap = tracker.snapshot()
            assertFalse(snap.isPassthrough)
            assertNotNull("encoding $encoding produced null window", snap.window)
            assertTrue("encoding $encoding energy too low", snap.window!!.energies.drop(2).average() > 0.1)
        }
    }

    @Test
    fun `passthrough format marks snapshot as passthrough with null window`() {
        val tracker = SpeechActivityTracker()
        val ac3Format = Format.Builder()
            .setSampleMimeType(MimeTypes.AUDIO_AC3)
            .setSampleRate(48_000)
            .setChannelCount(6)
            .build()
        tracker.configure(ac3Format)
        assertTrue(tracker.isPassthrough)
        assertFalse(tracker.isTrackingPcm)
        val snap = tracker.snapshot()
        assertTrue(snap.isPassthrough)
        assertNull(snap.window)
    }

    @Test
    fun `seek discontinuity clears stale audio bins`() {
        val tracker = SpeechActivityTracker()
        tracker.configure(pcmFormat(C.ENCODING_PCM_16BIT, 1))
        feedSine(tracker, 1000.0, 2_000L, 1, startPtsUs = 0L)
        val beforeJump = tracker.snapshot().window!!
        assertTrue(beforeJump.energies.isNotEmpty())

        // Seek forward by 60 seconds (> 40 bins)
        feedSine(tracker, 1000.0, 1_000L, 1, startPtsUs = 60_000_000L)
        val afterJump = tracker.snapshot().window!!
        assertEquals(60_000L / 50L, afterJump.startBin)
        assertTrue(afterJump.durationMillis <= 1_000L)
    }

    @Test
    fun `end to end PCM speech bursts align accurately with shifted cues`() {
        val tracker = SpeechActivityTracker()
        tracker.configure(pcmFormat(C.ENCODING_PCM_16BIT, 2))

        val spokenSpans = listOf(
            2_000L to 4_200L,
            6_500L to 8_800L,
            11_000L to 12_900L,
            15_500L to 18_400L,
        )
        val totalMillis = 20_500L
        val chunkMillis = 250L
        var t = 0L
        while (t < totalMillis) {
            val mid = t + chunkMillis / 2
            val active = spokenSpans.any { (s, e) -> mid in s until e }
            feedSine(
                tracker,
                freqHz = if (active) 950.0 else 60.0,
                durationMillis = chunkMillis,
                channels = 2,
                startPtsUs = t * 1_000L,
                amplitude = if (active) 0.5f else 0.04f,
            )
            t += chunkMillis
        }

        val window = tracker.snapshot().window!!
        val trueDelay = 3_200L
        val cues = spokenSpans.mapIndexed { idx, (s, e) ->
            SubtitleCue(s - trueDelay, e - trueDelay, "Dialogue $idx")
        }
        val result = SubtitleSpeechSync.align(window, cues)
        assertTrue("Expected Aligned, got $result", result is SpeechSyncResult.Aligned)
        val aligned = result as SpeechSyncResult.Aligned
        assertTrue(
            "Expected delay near $trueDelay, got ${aligned.delayMillis}",
            abs(aligned.delayMillis - trueDelay) <= 100L,
        )
    }
}
