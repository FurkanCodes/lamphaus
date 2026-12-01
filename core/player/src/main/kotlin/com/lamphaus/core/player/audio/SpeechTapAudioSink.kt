package com.lamphaus.core.player.audio

import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.util.UnstableApi
import androidx.media3.common.util.Util
import androidx.media3.exoplayer.audio.AudioSink
import java.nio.ByteBuffer

/**
 * Observes decoded PCM bytes consumed by the underlying [AudioSink] without
 * interfering with passthrough capability negotiation or playback timing
 * (PLY-SUB-02).
 */
@UnstableApi
class SpeechTapAudioSink(
    private val sink: AudioSink,
    private val tracker: SpeechActivityTracker,
) : AudioSink by sink {

    private var bytesPerFrame = 0
    private var sampleRate = 0
    private var lastPtsUs = C.TIME_UNSET
    private var consumedFramesAtPts = 0L

    @Suppress("OVERRIDE_DEPRECATION", "DEPRECATION")
    override fun configure(
        inputFormat: Format,
        specifiedBufferSize: Int,
        outputChannels: IntArray?,
    ) {
        tracker.configure(inputFormat)
        sampleRate = inputFormat.sampleRate.coerceAtLeast(0)
        bytesPerFrame = if (
            inputFormat.channelCount > 0 &&
            Util.isEncodingLinearPcm(inputFormat.pcmEncoding)
        ) {
            runCatching { Util.getPcmFrameSize(inputFormat.pcmEncoding, inputFormat.channelCount) }
                .getOrDefault(0)
        } else {
            0
        }
        lastPtsUs = C.TIME_UNSET
        consumedFramesAtPts = 0L
        sink.configure(inputFormat, specifiedBufferSize, outputChannels)
    }

    override fun handleBuffer(
        buffer: ByteBuffer,
        presentationTimeUs: Long,
        encodedAccessUnitCount: Int,
    ): Boolean {
        val startPos = buffer.position()
        val handled = sink.handleBuffer(buffer, presentationTimeUs, encodedAccessUnitCount)
        val endPos = buffer.position()

        if (endPos > startPos && tracker.isTrackingPcm && bytesPerFrame > 0 && sampleRate > 0) {
            if (presentationTimeUs != lastPtsUs) {
                lastPtsUs = presentationTimeUs
                consumedFramesAtPts = 0L
            }
            val chunkPtsUs = presentationTimeUs + (consumedFramesAtPts * 1_000_000L) / sampleRate
            tracker.onPcmConsumed(buffer, startPos, endPos, chunkPtsUs)
            consumedFramesAtPts += (endPos - startPos) / bytesPerFrame
        }
        if (handled) {
            lastPtsUs = C.TIME_UNSET
            consumedFramesAtPts = 0L
        }
        return handled
    }

    override fun flush() {
        lastPtsUs = C.TIME_UNSET
        consumedFramesAtPts = 0L
        sink.flush()
    }

    override fun reset() {
        lastPtsUs = C.TIME_UNSET
        consumedFramesAtPts = 0L
        tracker.reset()
        sink.reset()
    }
}
