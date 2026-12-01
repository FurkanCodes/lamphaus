package com.lamphaus.core.player.audio

import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.common.util.Util
import com.lamphaus.core.model.SPEECH_SYNC_BIN_MILLIS
import com.lamphaus.core.model.SpeechActivityWindow
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.sqrt

data class SpeechAudioSnapshot(
    val isPassthrough: Boolean,
    val window: SpeechActivityWindow?,
)

/**
 * Passively taps decoded PCM frames from ExoPlayer's audio sink into a tiny
 * rolling 20 Hz speech-band energy ring buffer (~7 KB for 90 s). Never mutates
 * audio buffers or allocates per-frame objects (PLY-SUB-02).
 */
@UnstableApi
class SpeechActivityTracker(
    private val binMillis: Long = SPEECH_SYNC_BIN_MILLIS,
    private val maxBins: Int = DEFAULT_MAX_BINS,
) {
    private val lock = Any()
    private val ring = FloatArray(maxBins)
    private var writeIndex = 0
    private var size = 0
    private var lastCommittedBin = Long.MIN_VALUE

    @Volatile
    var isPassthrough: Boolean = false
        private set

    @Volatile
    var isTrackingPcm: Boolean = false
        private set

    private var sampleRate = 0
    private var channelCount = 0
    private var pcmEncoding = C.ENCODING_INVALID
    private var bytesPerSample = 0

    // 1st-order speech bandpass (300 Hz HPF -> 3400 Hz LPF)
    private var hpfAlpha = 0f
    private var lpfAlpha = 0f
    private var prevInput = 0f
    private var prevHpf = 0f
    private var prevLpf = 0f

    // Current open bin accumulator
    private var openBin = Long.MIN_VALUE
    private var speechSqSum = 0.0
    private var wideSqSum = 0.0
    private var binSampleCount = 0

    fun configure(inputFormat: Format) {
        val rawPcm = inputFormat.sampleMimeType == MimeTypes.AUDIO_RAW &&
            Util.isEncodingLinearPcm(inputFormat.pcmEncoding)
        val newSampleRate = inputFormat.sampleRate
        val newChannels = inputFormat.channelCount
        val newEncoding = inputFormat.pcmEncoding
        val newBytesPerSample = bytesPerPcmSample(newEncoding)

        val passthrough = !rawPcm
        val trackable = rawPcm && newSampleRate > 0 && newChannels > 0 && newBytesPerSample > 0

        synchronized(lock) {
            val modeChanged = passthrough != isPassthrough ||
                (trackable && sampleRate != 0 && sampleRate != newSampleRate)
            isPassthrough = passthrough
            isTrackingPcm = trackable
            sampleRate = newSampleRate
            channelCount = newChannels
            pcmEncoding = newEncoding
            bytesPerSample = newBytesPerSample
            if (trackable) {
                val dt = 1.0 / newSampleRate
                val rcHpf = 1.0 / (2.0 * PI * HPF_CUTOFF_HZ)
                hpfAlpha = (rcHpf / (rcHpf + dt)).toFloat()
                val rcLpf = 1.0 / (2.0 * PI * LPF_CUTOFF_HZ)
                lpfAlpha = (dt / (rcLpf + dt)).toFloat()
            } else {
                hpfAlpha = 0f
                lpfAlpha = 0f
            }
            resetFiltersAndOpenBin()
            if (modeChanged) {
                clearRingLocked()
            }
        }
    }

    fun onPcmConsumed(
        buffer: ByteBuffer,
        startPos: Int,
        endPos: Int,
        startPresentationTimeUs: Long,
    ) {
        if (!isTrackingPcm || endPos <= startPos) return
        val sr = sampleRate
        val ch = channelCount
        val bps = bytesPerSample
        val encoding = pcmEncoding
        val frameBytes = ch * bps
        if (sr <= 0 || ch <= 0 || frameBytes <= 0) return

        val dup = buffer.duplicate().order(ByteOrder.nativeOrder())
        dup.position(startPos)
        dup.limit(endPos)
        val frameCount = (endPos - startPos) / frameBytes
        if (frameCount <= 0) return

        val binUs = binMillis * 1_000L
        val basePtsUs = startPresentationTimeUs.coerceAtLeast(0L)
        val littleEndian = dup.order() == ByteOrder.LITTLE_ENDIAN

        for (frameIndex in 0 until frameCount) {
            val sample = readSpeechMonoSample(dup, encoding, ch, littleEndian)
            val hpf = hpfAlpha * (prevHpf + sample - prevInput)
            prevInput = sample
            prevHpf = hpf
            val lpf = prevLpf + lpfAlpha * (hpf - prevLpf)
            prevLpf = lpf

            val framePtsUs = basePtsUs + (frameIndex.toLong() * 1_000_000L) / sr
            val binIndex = framePtsUs / binUs
            if (openBin == Long.MIN_VALUE) {
                openBin = binIndex
            } else if (binIndex != openBin) {
                commitOpenBin()
                openBin = binIndex
            }

            speechSqSum += (lpf * lpf).toDouble()
            wideSqSum += (sample * sample).toDouble()
            binSampleCount++
        }
    }

    fun snapshot(): SpeechAudioSnapshot {
        synchronized(lock) {
            if (isPassthrough) {
                return SpeechAudioSnapshot(isPassthrough = true, window = null)
            }
            if (size == 0 || lastCommittedBin == Long.MIN_VALUE) {
                return SpeechAudioSnapshot(isPassthrough = false, window = null)
            }
            val out = FloatArray(size)
            val firstIdx = (writeIndex - size + maxBins) % maxBins
            for (i in 0 until size) {
                out[i] = ring[(firstIdx + i) % maxBins]
            }
            val startBin = lastCommittedBin - size + 1L
            return SpeechAudioSnapshot(
                isPassthrough = false,
                window = SpeechActivityWindow(
                    startBin = startBin,
                    energies = out,
                    binMillis = binMillis,
                ),
            )
        }
    }

    fun reset() {
        synchronized(lock) {
            resetFiltersAndOpenBin()
            clearRingLocked()
            isPassthrough = false
            isTrackingPcm = false
            sampleRate = 0
            channelCount = 0
            pcmEncoding = C.ENCODING_INVALID
            bytesPerSample = 0
        }
    }

    private fun commitOpenBin() {
        if (binSampleCount <= 0 || openBin == Long.MIN_VALUE) return
        val rmsSpeech = sqrt(speechSqSum / binSampleCount).toFloat()
        val rmsWide = sqrt(wideSqSum / binSampleCount).toFloat()
        val bandRatio = rmsSpeech / (rmsWide + 1e-6f)
        val energy = rmsSpeech * bandRatio.coerceIn(0f, 1f)
        val bin = openBin

        speechSqSum = 0.0
        wideSqSum = 0.0
        binSampleCount = 0

        synchronized(lock) {
            if (lastCommittedBin != Long.MIN_VALUE &&
                (bin < lastCommittedBin - BACKWARD_DISCONTINUITY_BINS ||
                    bin > lastCommittedBin + FORWARD_DISCONTINUITY_BINS)
            ) {
                clearRingLocked()
            } else if (lastCommittedBin != Long.MIN_VALUE && bin <= lastCommittedBin) {
                // Duplicate/overlapping bin after minor re-render: overwrite tail or ignore.
                return
            } else if (lastCommittedBin != Long.MIN_VALUE && bin > lastCommittedBin + 1L) {
                val gap = (bin - lastCommittedBin - 1L).toInt().coerceAtMost(maxBins)
                repeat(gap) { pushLocked(0f) }
            }
            pushLocked(energy)
            lastCommittedBin = bin
        }
    }

    private fun pushLocked(value: Float) {
        ring[writeIndex] = value
        writeIndex = (writeIndex + 1) % maxBins
        if (size < maxBins) size++
    }

    private fun resetFiltersAndOpenBin() {
        prevInput = 0f
        prevHpf = 0f
        prevLpf = 0f
        openBin = Long.MIN_VALUE
        speechSqSum = 0.0
        wideSqSum = 0.0
        binSampleCount = 0
    }

    private fun clearRingLocked() {
        ring.fill(0f)
        writeIndex = 0
        size = 0
        lastCommittedBin = Long.MIN_VALUE
    }

    private fun readSpeechMonoSample(
        buffer: ByteBuffer,
        encoding: Int,
        channelCount: Int,
        littleEndian: Boolean,
    ): Float {
        if (channelCount >= SURROUND_CHANNELS) {
            var center = 0f
            for (ch in 0 until channelCount) {
                val v = readSample(buffer, encoding, littleEndian)
                if (ch == CENTER_CHANNEL) center = v
            }
            return center
        }
        if (channelCount == 2) {
            val left = readSample(buffer, encoding, littleEndian)
            val right = readSample(buffer, encoding, littleEndian)
            return (left + right) * 0.5f
        }
        var first = 0f
        for (ch in 0 until channelCount) {
            val v = readSample(buffer, encoding, littleEndian)
            if (ch == 0) first = v
        }
        return first
    }

    private fun readSample(buffer: ByteBuffer, encoding: Int, littleEndian: Boolean): Float =
        when (encoding) {
            C.ENCODING_PCM_16BIT -> buffer.short / 32768f
            C.ENCODING_PCM_FLOAT -> buffer.float.coerceIn(-1f, 1f)
            C.ENCODING_PCM_24BIT -> {
                val b0 = buffer.get()
                val b1 = buffer.get()
                val b2 = buffer.get()
                val raw = if (littleEndian) {
                    (b0.toInt() and 0xFF) or ((b1.toInt() and 0xFF) shl 8) or (b2.toInt() shl 16)
                } else {
                    (b0.toInt() shl 16) or ((b1.toInt() and 0xFF) shl 8) or (b2.toInt() and 0xFF)
                }
                raw / 8388608f
            }
            C.ENCODING_PCM_32BIT -> buffer.int / 2147483648f
            C.ENCODING_PCM_8BIT -> ((buffer.get().toInt() and 0xFF) - 128) / 128f
            else -> 0f
        }

    private fun bytesPerPcmSample(encoding: Int): Int = when (encoding) {
        C.ENCODING_PCM_8BIT -> 1
        C.ENCODING_PCM_16BIT -> 2
        C.ENCODING_PCM_24BIT -> 3
        C.ENCODING_PCM_32BIT, C.ENCODING_PCM_FLOAT -> 4
        else -> 0
    }

    companion object {
        const val DEFAULT_MAX_BINS = 1_800 // 90 seconds at 50 ms bins
        private const val HPF_CUTOFF_HZ = 300.0
        private const val LPF_CUTOFF_HZ = 3400.0
        private const val SURROUND_CHANNELS = 5
        private const val CENTER_CHANNEL = 2
        private const val BACKWARD_DISCONTINUITY_BINS = 2L
        private const val FORWARD_DISCONTINUITY_BINS = 40L
    }
}
