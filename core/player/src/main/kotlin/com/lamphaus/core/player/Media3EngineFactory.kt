package com.lamphaus.core.player

import android.content.Context
import android.net.ConnectivityManager
import androidx.media3.common.AudioAttributes
import androidx.media3.common.Format
import androidx.media3.common.Player
import androidx.media3.common.MediaItem
import com.lamphaus.core.model.VideoCadenceEstimator
import androidx.media3.common.C
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.audio.AudioCapabilities
import androidx.media3.exoplayer.audio.DefaultAudioSink
import com.lamphaus.core.model.AudioOutputMode
import com.lamphaus.core.player.audio.DelayAudioProcessor
import com.lamphaus.core.player.audio.NightListeningAudioProcessor
import com.lamphaus.core.player.audio.SpeechActivityTracker
import com.lamphaus.core.player.audio.SpeechAudioSnapshot
import com.lamphaus.core.player.audio.SpeechTapAudioSink
import com.lamphaus.core.player.audio.SpeedAwareAudioSink
import com.lamphaus.core.player.network.HeapChunkMemory
import com.lamphaus.core.player.network.NativeChunkMemory
import androidx.media3.exoplayer.upstream.DefaultAllocator
import androidx.media3.exoplayer.upstream.DefaultBandwidthMeter
import androidx.media3.exoplayer.upstream.NativeBuffers
import com.lamphaus.core.player.network.ParallelDownloadPolicy
import com.lamphaus.core.player.network.ParallelDownloadSettings
import com.lamphaus.core.player.network.ParallelDownloadStats
import com.lamphaus.core.player.network.ParallelRangeDataSource
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.ResolvingDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.extractor.DefaultExtractorsFactory
import io.github.peerless2012.ass.media.AssHandler
import io.github.peerless2012.ass.media.kt.withAssMkvSupport
import io.github.peerless2012.ass.media.kt.withAssSupport
import io.github.peerless2012.ass.media.parser.AssSubtitleParserFactory
import io.github.peerless2012.ass.media.type.AssRenderType
import androidx.media3.exoplayer.Renderer
import androidx.media3.exoplayer.video.MediaCodecVideoRenderer
import androidx.media3.exoplayer.video.VideoRendererEventListener
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector
import com.lamphaus.core.model.DecoderPriority
import com.lamphaus.core.model.DownmixMode
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.ChannelMixingAudioProcessor
import androidx.media3.common.audio.ChannelMixingMatrix
import com.lamphaus.core.model.DevicePlaybackConfig
import com.lamphaus.core.model.FrameRateMatching

/**
 * Builds the Media3 (ExoPlayer) engine from device playback config (plan §1/§2).
 * Extracted from [LamphausPlaybackService] so the construction is testable and
 * the future MPV engine hands off through the same seam.
 */
@UnstableApi
object Media3EngineFactory {

    /**
     * Session-latest device config, published by the Application from
     * UserPreferences. Defaults until the first settings read lands; the
     * service process may start before any activity (media button).
     */
    @Volatile
    var deviceConfig: DevicePlaybackConfig = DevicePlaybackConfig()

    /**
     * Shared audio-delay processor for the session player. One player runs at
     * a time per service, and route changes flush the pipeline, so a single
     * instance gives live per-route delay without touching playback.
     */
    val audioDelayProcessor = DelayAudioProcessor()

    /**
     * Passive speech-band energy tap for on-device "Match to speech" subtitle
     * auto-sync (PLY-SUB-02). Reset per playback item and cleared on rebuilds.
     */
    val speechActivityTracker = SpeechActivityTracker()

    fun createPlayer(context: Context, config: DevicePlaybackConfig = deviceConfig): ExoPlayer {
        val httpDataSource = PlaybackNetworking.httpDataSourceFactory()
        // Native memory buffer (PLY-NET-01): buffered media and download
        // chunks live off the Java heap, sized by the device's physical RAM.
        val nativeMemory = config.nativeMemoryBuffer && NativeBuffers.isAvailable()
        val totalRamBytes = if (nativeMemory) NativeMemoryPolicy.totalRamBytes(context) else 0L
        val metered = context.getSystemService(ConnectivityManager::class.java)?.isActiveNetworkMetered == true
        val parallel = if (usesParallelConnections(config, metered)) {
            parallelSettings(config, Runtime.getRuntime().maxMemory(), totalRamBytes.takeIf { nativeMemory })
        } else {
            null
        }
        // Parallel connections (PLY-NET-01): the playback's own progressive
        // stream downloads in ranged chunks; everything else stays as it was.
        // One TCP connection is capped by the kernel's receive window, about
        // 120 Mbit/s at 70 ms on a TV box, and no app setting can raise it.
        val streamDataSource = if (parallel != null) {
            ParallelRangeDataSource.Factory(
                upstream = httpDataSource,
                settings = parallel,
                prefetchAllowed = { parallelPrefetchOpen },
                eligible = { dataSpec -> PlaybackHeaderRegistry.isProgressiveStream(dataSpec.uri.toString()) },
            )
        } else {
            httpDataSource
        }
        val resolvingDataSource = ResolvingDataSource.Factory(
            DefaultDataSource.Factory(context, streamDataSource),
        ) { dataSpec ->
            val scheme = dataSpec.uri.scheme
            if (scheme != "http" && scheme != "https") return@Factory dataSpec
            val headers = dataSpec.httpRequestHeaders + PlaybackHeaderRegistry.get(dataSpec.uri.toString())
            dataSpec.withRequestHeaders(PlaybackNetworking.withDefaultUserAgent(headers))
        }
        // Audio output policy (plan §2): AUTO and FORCE_PASSTHROUGH follow the
        // route's live capabilities, so passthrough happens only when the
        // receiver can carry the bitstream. FORCE_DECODE restricts output to
        // PCM, and night listening shapes decoded PCM, so it decodes too.
        val forcePcm = config.nightListening || config.audioOutputMode == AudioOutputMode.FORCE_DECODE
        // Force AC-3 for optical (PLY-AUD-01): FFmpeg decodes surround the
        // receiver cannot take and re-encodes it as AC-3, so it goes first.
        // Decoded PCM output (above) leaves nothing to carry AC-3.
        val ac3Transcode = config.forceAc3Transcode && !forcePcm
        androidx.media3.decoder.ffmpeg.FfmpegAudioRenderer.setAc3Transcoding(ac3Transcode)
        val renderersFactory = object : DefaultRenderersFactory(context) {
            override fun buildVideoRenderers(
                context: Context,
                extensionRendererMode: Int,
                mediaCodecSelector: MediaCodecSelector,
                enableDecoderFallback: Boolean,
                eventHandler: android.os.Handler,
                eventListener: VideoRendererEventListener,
                allowedVideoJoiningTimeMs: Long,
                out: java.util.ArrayList<Renderer>,
            ) {
                super.buildVideoRenderers(
                    context, extensionRendererMode, mediaCodecSelector, enableDecoderFallback,
                    eventHandler, eventListener, allowedVideoJoiningTimeMs, out,
                )
                // Same settings as Media3's own renderer, plus the DV policy.
                val index = out.indexOfFirst { it.javaClass == MediaCodecVideoRenderer::class.java }
                if (index < 0) return
                out[index] = DolbyVisionAwareVideoRenderer(
                    mediaCodecSelector,
                    MediaCodecVideoRenderer.Builder(context)
                        .setAllowedJoiningTimeMs(allowedVideoJoiningTimeMs)
                        .setEnableDecoderFallback(enableDecoderFallback)
                        .setEventHandler(eventHandler)
                        .setEventListener(eventListener)
                        .setMaxDroppedFramesToNotify(MAX_DROPPED_VIDEO_FRAME_COUNT_TO_NOTIFY),
                    config.dolbyVisionHandling,
                )
            }

            override fun buildAudioSink(
                context: Context,
                enableFloatOutput: Boolean,
                enableAudioTrackPlaybackParams: Boolean,
            ): AudioSink {
                // With a context DefaultAudioSink follows the route and ignores
                // explicit capabilities, so PCM-only output needs the
                // context-less builder.
                @Suppress("DEPRECATION")
                val builder = if (forcePcm) {
                    DefaultAudioSink.Builder().setAudioCapabilities(AudioCapabilities.DEFAULT_AUDIO_CAPABILITIES)
                } else {
                    DefaultAudioSink.Builder(context)
                }
                // AudioTrack playback params stay at Media3's default (off): on,
                // every AudioTrack buffer is sized for 8x speed. Speed changes
                // go through Sonic on decoded PCM instead (SpeedAwareAudioSink).
                return SpeechTapAudioSink(
                    SpeedAwareAudioSink(
                        builder
                            .setAudioProcessors(audioProcessors(config))
                            .setEnableFloatOutput(enableFloatOutput)
                            .build(),
                    ),
                    speechActivityTracker,
                )
            }
        }
            .setEnableDecoderFallback(true)
            .setMediaCodecSelector(MediaCodecSelector { mimeType, requiresSecureDecoder, requiresTunnelingDecoder ->
                if (PlaybackEnginePolicy.shouldSkipMediaCodecForDolbyVision(
                        isEmulator = DeviceEnvironment.isAndroidEmulator(),
                        mimeType = mimeType,
                    )
                ) {
                    emptyList()
                } else {
                    MediaCodecSelector.DEFAULT.getDecoderInfos(
                        mimeType,
                        requiresSecureDecoder,
                        requiresTunnelingDecoder,
                    )
                }
            })
            .setExtensionRendererMode(
                when {
                    config.decoderPriority == DecoderPriority.SOFTWARE_FIRST || ac3Transcode ->
                        DefaultRenderersFactory.EXTENSION_RENDERER_MODE_PREFER
                    else -> DefaultRenderersFactory.EXTENSION_RENDERER_MODE_ON
                },
            )
        val trackSelector = DefaultTrackSelector(context).apply {
            setParameters(
                buildUponParameters()
                    .setAllowAudioMixedMimeTypeAdaptiveness(true)
                    .setAllowVideoMixedMimeTypeAdaptiveness(true)
                    // Never downmix: keep multichannel tracks eligible even
                    // when the device reports fewer output channels.
                    .setConstrainAudioChannelCountToDeviceCapabilities(
                        config.downmixMode != DownmixMode.NEVER,
                    )
                    // Tunneling cannot share the FFmpeg audio path: with FFmpeg
                    // preferred, playback can stall at startup (Nuvio's rule).
                    .setTunnelingEnabled(
                        config.tunneledPlayback && config.decoderPriority != DecoderPriority.SOFTWARE_FIRST && !ac3Transcode,
                    ),
            )
        }
        // Styled ASS/SSA through libass (Nuvio's approach): embedded Matroska
        // and sidecar tracks are rendered to positioned bitmap cues, so they
        // travel the normal subtitle path — delay, HDR, and the session included.
        val assHandler = AssHandler(AssRenderType.CUES)
        val assParsers = AssSubtitleParserFactory(assHandler)
        // Profile 7 remuxes play as Dolby Vision 8.1 where the decoder takes
        // 8 but not 7, instead of falling back to their HDR10 base layer.
        val extractorsFactory = DolbyVisionProfile7ExtractorsFactory.forDevice(
            factory = DefaultExtractorsFactory().withAssMkvSupport(assParsers, assHandler),
            handling = config.dolbyVisionHandling,
            displayDolbyVision = PlaybackCapabilityProbe.displayDolbyVision(context),
            profile5To81 = config.dolbyVisionProfile5To81,
            preserveMapping = config.dolbyVisionPreserveMapping,
            stripHdr10Plus = config.stripHdr10Plus,
        )
        return ExoPlayer.Builder(context, renderersFactory.withAssSupport(assHandler).withSubtitleOffset())
            .setTrackSelector(trackSelector)
            .setMediaSourceFactory(
                DefaultMediaSourceFactory(resolvingDataSource, extractorsFactory)
                    .setSubtitleParserFactory(assParsers)
                    .setLoadErrorHandlingPolicy(StreamingLoadErrorPolicy()),
            )
            .setSeekBackIncrementMs(10_000)
            .setSeekForwardIncrementMs(10_000)
            // ALWAYS is owned by PlayerActivity's explicit three-argument
            // Surface.setFrameRate call. Media3 can only request seamless
            // changes, so it must stay off to avoid competing surface votes.
            .setVideoChangeFrameRateStrategy(videoChangeFrameRateStrategy(config))
            .setLoadControl(
                if (nativeMemory) {
                    nativeLoadControl(totalRamBytes, parallel?.let { ParallelDownloadPolicy.overheadBytes(it.connections, it.chunkBytes) } ?: 0L)
                } else {
                    loadControl()
                },
            )
            .apply {
                if (nativeMemory) {
                    setBandwidthMeter(
                        DefaultBandwidthMeter.Builder(context)
                            .setInitialBitrateEstimate(NativeMemoryPolicy.INITIAL_BITRATE_ESTIMATE)
                            .build(),
                    )
                }
            }
            // Holds Wi-Fi out of power save while playing; a dozing radio is a
            // classic cause of short mid-episode stalls on TV boxes (QA-08).
            .setWakeMode(C.WAKE_MODE_NETWORK)
            .build()
            .apply {
                assHandler.init(this)
                addListener(PlaybackRecoveryListener(this))
                statsCollector = PlaybackStatsCollector().also(::addAnalyticsListener)
                videoCadenceEstimator.reset()
                speechActivityTracker.reset()
                setVideoFrameMetadataListener { presentationTimeUs, _, _, _ ->
                    videoCadenceEstimator.onFrame(presentationTimeUs)
                }
                addListener(object : Player.Listener {
                    override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                        videoCadenceEstimator.reset()
                        speechActivityTracker.reset()
                        // A new playback holds prefetch until it can play (Nuvio).
                        parallelPrefetchOpen = false
                    }

                    override fun onPlaybackStateChanged(playbackState: Int) {
                        if (playbackState == Player.STATE_READY) parallelPrefetchOpen = true
                    }

                    override fun onRenderedFirstFrame() {
                        parallelPrefetchOpen = true
                    }
                })
                setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(C.USAGE_MEDIA)
                        .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
                        .build(),
                    true,
                )
                setHandleAudioBecomingNoisy(true)
                skipSilenceEnabled = config.skipSilence
                setVideoScalingMode(C.VIDEO_SCALING_MODE_SCALE_TO_FIT)
            }
    }
    /**
     * Decoded audio passes through the optional stereo fold-down, then the
     * route delay. Bitstream passthrough bypasses both (it cannot be mixed).
     */
    /**
     * Night listening runs first, so its dialogue lift reaches the centre
     * channel before any downmix. Downmix "On" folds anything wider than the
     * chosen speaker layout into it (PLY-AUD-01).
     */
    private fun audioProcessors(config: DevicePlaybackConfig): Array<AudioProcessor> {
        val night = listOfNotNull(NightListeningAudioProcessor().takeIf { config.nightListening })
        if (config.downmixMode != DownmixMode.STEREO) return (night + audioDelayProcessor).toTypedArray()
        val target = config.downmixChannels.takeIf { it in Downmix.targetChannelCounts } ?: 2
        val downmix = ChannelMixingAudioProcessor().apply {
            // Stereo also maps mono to both speakers; wider targets only fold wider inputs.
            Downmix.supportedInputChannelCounts.filter { it > target || target == 2 }.forEach { channels ->
                putChannelMixingMatrix(
                    ChannelMixingMatrix(channels, target, Downmix.coefficients(channels, target, config.downmixKeepVolume)),
                )
            }
        }
        return (night + downmix + audioDelayProcessor).toTypedArray()
    }

    /**
     * Nuvio's default load control: Media3's stock durations (50 s target,
     * playback after 1 s, 2 s after a rebuffer) and byte budget, so loading
     * tops up continuously instead of idling the socket between thresholds.
     */
    private fun loadControl(): DefaultLoadControl =
        DefaultLoadControl.Builder()
            .setBackBuffer(StreamingPolicy.STOCK_BACK_BUFFER_MS, true)
            .build()

    /**
     * Native memory buffer: off-heap 64 KiB segments, topped up to 50 s of
     * media and capped by the RAM-tier byte target minus what parallel
     * downloads hold. The byte target gates everything, back buffer included.
     */
    private fun nativeLoadControl(totalRamBytes: Long, parallelOverheadBytes: Long): DefaultLoadControl {
        val targetBytes = NativeMemoryPolicy.targetBufferBytes(totalRamBytes, parallelOverheadBytes)
        return DefaultLoadControl.Builder()
            .setAllocator(DefaultAllocator(true, NativeMemoryPolicy.SEGMENT_BYTES, 0, true))
            .setTargetBufferBytes(targetBytes)
            .setBufferDurationsMs(
                NativeMemoryPolicy.BUFFER_MS,
                NativeMemoryPolicy.BUFFER_MS,
                NativeMemoryPolicy.BUFFER_FOR_PLAYBACK_MS,
                NativeMemoryPolicy.BUFFER_FOR_PLAYBACK_AFTER_REBUFFER_MS,
            )
            .setPrioritizeTimeOverSizeThresholds(false)
            .setBackBuffer(NativeMemoryPolicy.backBufferMs(targetBytes), true)
            .build()
    }

    /** On metered networks a stream keeps one connection: prefetched chunks spend data a viewer may not watch. */
    internal fun usesParallelConnections(config: DevicePlaybackConfig, metered: Boolean): Boolean =
        config.parallelConnections && !metered

    /**
     * Before playback is ready a short read stays on one connection, so header
     * and index hops prefetch nothing; an open that read real media goes
     * parallel at once (see [ParallelRangeDataSource]).
     */
    @Volatile
    private var parallelPrefetchOpen = false

    /**
     * [nativeRamBytes] is the device's RAM when chunks live off-heap: the
     * RAM-tier budget beyond the sample buffer then sets the prefetch depth.
     */
    internal fun parallelSettings(
        config: DevicePlaybackConfig,
        maxHeapBytes: Long,
        nativeRamBytes: Long?,
    ): ParallelDownloadSettings {
        val connections = config.parallelConnectionCount.coerceIn(ParallelDownloadPolicy.CONNECTION_RANGE)
        val chunkBytes = ParallelDownloadPolicy.chunkBytes(config.parallelChunkSizeKb, maxHeapBytes)
        val nativeBudget = nativeRamBytes?.let(NativeMemoryPolicy::safeLimitBytes)
        val depth = ParallelDownloadPolicy.prefetchDepth(
            connections = connections,
            chunkBytes = chunkBytes,
            nativeBudgetBytes = nativeBudget,
            reservedBufferBytes = nativeBudget ?: 0L,
        )
        return ParallelDownloadSettings(
            connections = connections,
            chunkBytes = chunkBytes,
            depth = depth,
            sessionChunkCap = ParallelDownloadPolicy.sessionChunkCap(depth, maxHeapBytes),
            memory = if (nativeRamBytes != null) NativeChunkMemory(keep = 2) else HeapChunkMemory(keep = 2),
        )
    }

    /**
     * Live session player in the same process (set by LamphausPlaybackService).
     * Lets the activity apply the frame-rate hint without recreating the player.
     */
    @Volatile
    var sessionPlayer: ExoPlayer? = null

    /** True while the session runs libmpv, which clears [sessionPlayer]. */
    val sessionRunsMpv: Boolean get() = sessionPlayer == null

    private val videoCadenceEstimator = VideoCadenceEstimator()

    private var statsCollector: PlaybackStatsCollector? = null

    /** Main-thread snapshot for the Info panel; null when MPV owns the session. */
    fun playbackStats(): PlaybackStats? {
        val player = sessionPlayer ?: return null
        val collector = statsCollector
        return PlaybackStats(
            videoFormat = player.videoFormat,
            videoDecoder = collector?.videoDecoder,
            audioFormat = player.audioFormat,
            audioDecoder = collector?.audioDecoder,
            audioPassthrough = collector?.audioPassthrough,
            audioOutputEncoding = collector?.audioOutputEncoding,
            audioOutputChannels = collector?.audioOutputChannels ?: 0,
            measuredFrameRate = videoCadenceEstimator.frameRate,
            bufferedMillis = player.totalBufferedDuration,
            droppedFrames = player.videoDecoderCounters?.droppedBufferCount ?: 0,
            nativeBufferBytes = if (NativeBuffers.isAvailable()) NativeBuffers.getAllocatedBytes() else 0L,
            parallelDownloads = ParallelDownloadStats.activeDownloads.get(),
            rateLimitedResponses = ParallelDownloadStats.rateLimitedResponses.get(),
        )
    }

    /** Main-thread snapshot of the decoder's active rendition, including absent manifest FPS. */
    fun currentVideoFormat(): Format? = sessionPlayer?.videoFormat

    fun estimatedVideoFrameRate(): Float = videoCadenceEstimator.frameRate

    /** Speech envelope snapshot for the active ExoPlayer session, or null when libmpv owns playback. */
    fun speechSyncSnapshot(): SpeechAudioSnapshot? {
        if (sessionRunsMpv || sessionPlayer == null) return null
        return speechActivityTracker.snapshot()
    }

    /**
     * True when [wanted] changes something only a new player can apply:
     * audio output, decoder priority, downmix, night listening, Dolby Vision
     * handling, or the streaming engine (PLY-NET-01).
     * Frame-rate matching applies live and never needs a rebuild.
     */
    fun needsRebuild(builtWith: DevicePlaybackConfig, wanted: DevicePlaybackConfig): Boolean =
        builtWith.audioOutputMode != wanted.audioOutputMode ||
            builtWith.decoderPriority != wanted.decoderPriority ||
            builtWith.downmixMode != wanted.downmixMode ||
            builtWith.nightListening != wanted.nightListening ||
            builtWith.nativeMemoryBuffer != wanted.nativeMemoryBuffer ||
            builtWith.parallelConnections != wanted.parallelConnections ||
            builtWith.parallelConnectionCount != wanted.parallelConnectionCount ||
            builtWith.parallelChunkSizeKb != wanted.parallelChunkSizeKb ||
            builtWith.dolbyVisionPreserveMapping != wanted.dolbyVisionPreserveMapping ||
            builtWith.dolbyVisionProfile5To81 != wanted.dolbyVisionProfile5To81 ||
            builtWith.stripHdr10Plus != wanted.stripHdr10Plus ||
            builtWith.tunneledPlayback != wanted.tunneledPlayback ||
            builtWith.downmixChannels != wanted.downmixChannels ||
            builtWith.downmixKeepVolume != wanted.downmixKeepVolume ||
            builtWith.forceAc3Transcode != wanted.forceAc3Transcode ||
            builtWith.dolbyVisionHandling != wanted.dolbyVisionHandling

    /**
     * Live-applies what ExoPlayer supports without recreation: the frame-rate
     * switch hint. Audio caps, decoder priority, and HDR path stay
     * construction-time and apply on next createPlayer (see toggle comment).
     */
    fun applyDeviceConfig(player: ExoPlayer, config: DevicePlaybackConfig) {
        player.videoChangeFrameRateStrategy = videoChangeFrameRateStrategy(config)
        player.skipSilenceEnabled = config.skipSilence
    }

    /** Applies the frame-rate hint to the live session player when present. */
    fun applyDeviceConfigToSession(config: DevicePlaybackConfig) {
        sessionPlayer?.let { applyDeviceConfig(it, config) }
    }

    internal fun videoChangeFrameRateStrategy(config: DevicePlaybackConfig): Int =
        when (config.frameRateMatching) {
            FrameRateMatching.SEAMLESS_ONLY -> C.VIDEO_CHANGE_FRAME_RATE_STRATEGY_ONLY_IF_SEAMLESS
            FrameRateMatching.OFF, FrameRateMatching.ALWAYS -> C.VIDEO_CHANGE_FRAME_RATE_STRATEGY_OFF
        }
}

/** Process-wide config bridge for components built before settings load. */
object PlaybackEngineConfigHolder {
    @Volatile
    var config: DevicePlaybackConfig = DevicePlaybackConfig()
}
