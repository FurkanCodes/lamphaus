package com.lamphaus.app.player

import com.lamphaus.core.model.countedWatchMillis
import android.os.SystemClock
import android.app.PictureInPictureParams
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.util.Rational
import android.view.WindowManager
import androidx.activity.enableEdgeToEdge
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.mutableStateOf
import androidx.core.content.ContextCompat
import androidx.core.net.toUri
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.lifecycleScope
import androidx.media3.common.C
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import coil3.SingletonImageLoader
import com.google.common.util.concurrent.ListenableFuture
import android.util.Log
import com.lamphaus.app.BuildConfig
import com.lamphaus.app.LamphausApplication
import com.lamphaus.app.R
import com.lamphaus.core.data.perf.PerfTrace
import com.lamphaus.core.model.CompletionPolicy
import com.lamphaus.core.model.DefaultPlayer
import com.lamphaus.core.model.looksLikeAnime
import com.lamphaus.core.player.PlaybackEnginePolicy
import com.lamphaus.core.player.mpv.MpvLibrary
import com.lamphaus.core.data.cloud.AccountState
import com.lamphaus.core.model.DisplayModeCandidate
import com.lamphaus.core.model.Episode
import com.lamphaus.core.model.MediaPreview
import com.lamphaus.core.model.NextEpisodeSourcePolicy
import com.lamphaus.core.model.AutoPlayPolicy
import com.lamphaus.core.model.closenessLabel
import com.lamphaus.core.model.PlaybackSegment
import com.lamphaus.core.model.MediaType
import com.lamphaus.core.model.ProfileKind
import com.lamphaus.core.model.Reaction
import com.lamphaus.core.model.PlaybackRequest
import com.lamphaus.core.model.PlaybackSettings
import com.lamphaus.core.model.PlaybackSource
import com.lamphaus.core.model.ProviderManifest
import com.lamphaus.core.model.languageMatches
import com.lamphaus.core.model.wantedSubtitleLanguage
import com.lamphaus.core.model.ProviderResult
import com.lamphaus.core.model.ProviderSubscription
import com.lamphaus.core.model.SpoilerProtectionSettings
import com.lamphaus.core.model.ProfilePlaybackPreferences
import com.lamphaus.core.model.SPEECH_SYNC_MIN_AUDIO_MILLIS
import com.lamphaus.core.model.SpeechSyncResult
import com.lamphaus.core.model.StreamCandidate
import com.lamphaus.core.model.SubtitleSpeechSync
import com.lamphaus.core.model.SubtitleTrack
import com.lamphaus.core.model.WatchProgress
import com.lamphaus.core.model.hasAired
import com.lamphaus.core.model.nextEpisodeAfter
import com.lamphaus.core.model.SourceFitPolicy
import com.lamphaus.core.model.streamTraits
import com.lamphaus.core.player.LamphausPlaybackService
import com.lamphaus.core.player.Media3EngineFactory
import com.lamphaus.core.player.PlaybackRecovery
import com.lamphaus.core.player.PlaybackDiagnostics
import com.lamphaus.core.player.PlaybackHeaderRegistry
import com.lamphaus.core.player.toMediaItem
import com.lamphaus.app.ui.SourceResolution
import com.lamphaus.app.ui.resolveSource
import com.lamphaus.app.ui.subtitleVideoId
import java.net.URI
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

@androidx.media3.common.util.UnstableApi
class PlayerActivity : ComponentActivity() {
    private val container by lazy { (application as LamphausApplication).container }
    private val controllerState = mutableStateOf<MediaController?>(null)
    private val requestState = mutableStateOf<PlaybackRequest?>(null)
    private val playbackSettingsState = mutableStateOf(PlaybackSettings())
    private val segmentsState = mutableStateOf<List<PlaybackSegment>>(emptyList())

    /** Default player "Ask" (PLY-EXT-01): the stream waits for the viewer's choice. */
    private val playerChoiceState = mutableStateOf<PlaybackRequest?>(null)

    /** Why another app is playing: instead of this player, or from inside it. */
    private enum class ExternalLaunch { INSTEAD, FROM_PLAYER }
    private var externalLaunch: ExternalLaunch? = null
    private val externalPlayerLauncher = registerForActivityResult(ExternalPlayerContract(), ::onExternalPlayerResult)
    /** The mode frame-rate matching settled on; announced once per item (Nuvio). */
    private val matchedDisplayModeState = mutableStateOf<DisplayModeCandidate?>(null)
    private val playerSourcesState = mutableStateOf(PlayerSourcesState())
    private var playerSourcesJob: Job? = null
    private var playerSourcesVideoId: String? = null
    private val nextEpisodeProgressState = mutableStateOf<NextEpisodeProgress>(NextEpisodeProgress.Idle)
    private val nextEpisodeMessageState = mutableStateOf<String?>(null)
    private val spoilerProtectionState = mutableStateOf(SpoilerProtectionSettings())
    private val nextEpisodeDismissedVideoId = mutableStateOf<String?>(null)
    /** The end-of-playback screen (Up next, Still watching?, Finished); null while none is shown. */
    private val endPromptState = mutableStateOf<PlayerEndPrompt?>(null)
    private var endPromptJob: Job? = null

    /** The finished movie's reaction, and whether this profile can react (SHR-PROD-20). */
    private val reactionState = mutableStateOf<Reaction?>(null)
    private val canReactState = mutableStateOf(false)
    private val episodeSwitchState = mutableStateOf<EpisodeSwitchState?>(null)
    private var episodeSwitchJob: Job? = null
    private var controllerFuture: ListenableFuture<MediaController>? = null
    private var request: PlaybackRequest? = null
    private var progressPulseJob: Job? = null
    private var segmentLookupJob: Job? = null
    private var nextEpisodeResolutionJob: Job? = null
    /** The next episode's source, searched ahead of the viewer's answer (PLY-AUTO-01). */
    private var nextEpisodePrefetch: NextEpisodePrefetch? = null
    private var displayModeController: PlaybackDisplayModeController? = null
    private var surfaceFrameRateHost: AndroidPlaybackSurfaceFrameRateHost? = null
    /** This playback's seek previews; null for a title without a catalog entry. */
    private var seekPreviews: PlaybackSeekPreviews? = null
    private val sidecarLoader = com.lamphaus.core.player.SidecarSubtitleLoader()
    private var subtitleCues: List<com.lamphaus.core.model.SubtitleCue> = emptyList()
    private var cachedSidecarUrl: String? = null
    private val speechSyncState = mutableStateOf<SpeechSyncUiState>(SpeechSyncUiState.Idle)
    private var speechSyncJob: Job? = null
    private var uiPlayer: Player? = null
    private val subtitleStyleState = mutableStateOf(com.lamphaus.core.model.SubtitleStyle())
    private val subtitleDelayState = mutableStateOf(0L)
    private val audioDelayState = mutableStateOf(0L)

    /** The Picture panel's values for this playback, never saved (PLY-PIC-01). */
    private val pictureState = mutableStateOf(com.lamphaus.core.player.PictureAdjustment.NEUTRAL)
    private val pictureAvailableState = mutableStateOf(false)
    private val pictureInPictureState = mutableStateOf(false)
    private val profilePlaybackPreferencesState = mutableStateOf(ProfilePlaybackPreferences())
    /** Profile language defaults and this title's remembered choice, applied once tracks are known. */
    private val trackDefaults = PlayerTrackDefaults(
        deviceLanguageTag = { resources.configuration.locales[0].toLanguageTag() },
    )
    private val audioFollowsDefaultsState = mutableStateOf(true)
    /** Add-on subtitles that answered after the stream started (PLY-SUB-01). */
    private val lateSubtitlesState = mutableStateOf<List<SubtitleTrack>>(emptyList())
    private var lateSubtitlesAttachedForViewer = false
    private val openedAtElapsed = SystemClock.elapsedRealtime()
    private var rememberedSelection: com.lamphaus.core.model.MediaPlaybackSelection? = null
    private val streamInfoState = mutableStateOf<String?>(null)
    private val playbackStartupPhaseState = mutableStateOf(PlaybackStartupPhase.LOADING)
    private var displayTickJob: Job? = null
    private var startupJob: Job? = null
    private var startupErrorJob: Job? = null
    private var playerReadyDeferred: CompletableDeferred<Boolean>? = null
    private var firstFrameDeferred: CompletableDeferred<Boolean>? = null
    private var displayMatchDeferred: CompletableDeferred<Boolean>? = null
    private var displayModeSwitchInFlight = false

    /**
     * The next episode or another source, started once this player has fully
     * closed: the browse screen launches it like a source picked by hand.
     */
    private var pendingNextPlayback: PlaybackRequest? = null
    private var deviceConfigJob: Job? = null
    private var attachedPlayerView: android.view.View? = null
    private var audioRouteFingerprint: String? = null
    private var audioDeviceCallback: AudioDeviceCallback? = null
    private var subtitleStyleSaveJob: Job? = null
    private var subtitleDelaySaveJob: Job? = null
    private var audioDelaySaveJob: Job? = null
    /** This playback's diagnostics report (SHR-PROD-18) and why the player closed. */
    private var diagnosticsReportId: String? = null
    private var diagnosticsCloseReason: String? = null

    /** Position of the last progress write; guards against redundant periodic saves. */
    @Volatile
    private var lastSavedPositionMillis = -1L
    /** Where and when watch time was last counted for the monthly recap (SHR-PROD-17). */
    private var viewingAnchor: ViewingAnchor? = null
    private val controller: MediaController? get() = controllerState.value
    private val isTelevision by lazy { packageManager.hasSystemFeature(PackageManager.FEATURE_LEANBACK) }

    override fun onCreate(savedInstanceState: Bundle?) {
        // While the player is visible its UI thread runs at display priority, as Nuvio's does.
        lifecycle.addObserver(object : androidx.lifecycle.DefaultLifecycleObserver {
            override fun onStart(owner: androidx.lifecycle.LifecycleOwner) =
                android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_DISPLAY)

            override fun onStop(owner: androidx.lifecycle.LifecycleOwner) =
                android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_DEFAULT)
        })
        super.onCreate(savedInstanceState)
        request = intent.getStringExtra(EXTRA_REQUEST)
            ?.let { runCatching { JSON.decodeFromString<PlaybackRequest>(it) }.getOrNull() }
        val playback = request
        val benchmarkClipUri = if (BuildConfig.BENCHMARK_FIXTURES) {
            android.net.Uri.fromFile(java.io.File(filesDir, BENCHMARK_CLIP_FILE_NAME)).toString()
        } else {
            null
        }
        if (playback == null || !isAllowedPlaybackUri(playback.source.uri, BuildConfig.DEBUG, benchmarkClipUri)) {
            finish()
            return
        }
        requestState.value = playback
        seekPreviews = playback.preview?.let { media ->
            PlaybackSeekPreviews(
                repository = container.seekPreviewRepository,
                media = media,
                episode = playback.episode,
                // Per instance: the next episode's player may start before this one is destroyed.
                directory = java.io.File(cacheDir, "seek-previews/${java.util.UUID.randomUUID()}"),
                scope = lifecycleScope,
            )
        }

        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        enableEdgeToEdge()
        WindowInsetsControllerCompat(window, window.decorView).apply {
            hide(WindowInsetsCompat.Type.systemBars())
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }

        // Browsing can leave several 4K backdrops in Coil's memory cache. Playback needs that
        // heap for demuxing high-bitrate sources, while artwork remains available on disk.
        // PERF-08: keep this protection until a smaller-budget alternative survives
        // low-memory playback and return-to-browse measurement on a physical target.
        SingletonImageLoader.get(this).memoryCache?.clear()
        if (isTelevision) {
            val frameRateHost = AndroidPlaybackSurfaceFrameRateHost()
            surfaceFrameRateHost = frameRateHost
            displayModeController = PlaybackDisplayModeController(
                activity = this@PlayerActivity,
                configProvider = { Media3EngineFactory.deviceConfig },
                onModeDecision = { decision ->
                    displayModeSwitchInFlight = decision.reason == PlaybackDisplayModeController.DisplayModeReason.REQUESTED
                    decision.appliedMode?.let { matchedDisplayModeState.value = it }
                    streamInfoState.value = buildString {
                        append(decision.appliedMode?.let { "${it.width}x${it.height} @ ${it.refreshRateHz} Hz" } ?: getString(R.string.playback_display_current))
                        append(" \u00b7 ").append(getString(decision.reason.stringRes))
                    }
                    if (decision.reason != PlaybackDisplayModeController.DisplayModeReason.REQUESTED &&
                        decision.reason != PlaybackDisplayModeController.DisplayModeReason.UNKNOWN_FRAME_RATE
                    ) {
                        displayMatchDeferred?.complete(true)
                    }
                },
                surfaceFrameRateHost = frameRateHost,
            )
        }
        lifecycleScope.launch {
            val profileId = activePlaybackProfileId()
                ?: return@launch
            val preferences = container.playbackPreferencesRepository.profilePreferences(profileId)
            val remembered = container.playbackPreferencesRepository.mediaSelection(profileId, playback.mediaKey)
            profilePlaybackPreferencesState.value = preferences
            rememberedSelection = remembered
            subtitleStyleState.value = preferences.subtitleStyle
            // The controller may connect before or after this; either way the
            // defaults are decided against the real tracks once they exist.
            trackDefaults.update(preferences, remembered)
        }
        registerAudioRouteListener()
        val lookup = playback.addonSubtitles
        val media = playback.preview
        if (lookup == null || media == null) {
            start(playback)
        } else {
            // The player opened at once. The stream waits only as long as
            // its subtitles are worth (PLY-SUB-01); what answers later joins
            // through the panel, or by itself when it is what the viewer wants.
            lifecycleScope.launch {
                val wanted = wantedSubtitleLanguage(playback)
                val subtitles = AddonSubtitleLookup(
                    lifecycleScope,
                    addonSubtitleLookups(
                        media = media,
                        season = playback.episode?.season,
                        episode = playback.episode?.episode,
                        videoId = lookup.videoId,
                        extras = buildMap {
                            lookup.videoHash?.let { put("videoHash", it) }
                            lookup.videoSize?.let { put("videoSize", it.toString()) }
                            lookup.filename?.let { put("filename", it) }
                        },
                    ),
                )
                val tracks = subtitles.await(AddonSubtitleLookup.waitMillis(wanted != null)) { arrived ->
                    arrived.any { languageMatches(it.language, wanted ?: return@any false) }
                }
                val ready = playback.withAddonSubtitles(tracks).copy(addonSubtitles = null)
                request = ready
                requestState.value = ready
                start(ready)
                subtitles.arrived.collect { arrived -> onSubtitlesArrived(arrived, wanted) }
            }
        }
        lifecycleScope.launch {
            // Project settings to the fields playback actually reads: an
            // unrelated preference change must not reload segments (PERF-09).
            container.preferences.settings
                .map { it.playback to it.spoilerProtection }
                .distinctUntilChanged()
                .collectLatest { (playback, spoilerProtection) ->
                    playbackSettingsState.value = playback
                    spoilerProtectionState.value = spoilerProtection
                    loadSegments(requestState.value, playback)
                }
        }
        // Frame-rate hint applies live without recreating the player; audio/
        // decoder/HDR knobs stay construction-time and apply on next playback.
        deviceConfigJob = lifecycleScope.launch {
            container.preferences.settings
                .map { it.devicePlayback }
                .distinctUntilChanged()
                .collectLatest { devicePlayback ->
                    Media3EngineFactory.applyDeviceConfigToSession(devicePlayback)
                }
        }
        setContent {
            com.lamphaus.app.diagnostics.ReportScreen(com.lamphaus.app.diagnostics.AppScreen.PLAYER)
            playerChoiceState.value?.let { pending ->
                PlayerChoice(
                    isTelevision = isTelevision,
                    onInternal = {
                        playerChoiceState.value = null
                        connect(pending)
                    },
                    onExternal = {
                        playerChoiceState.value = null
                        lifecycleScope.launch { launchExternal(pending, ExternalLaunch.INSTEAD) }
                    },
                    onDismiss = ::finish,
                )
                return@setContent
            }
            requestState.value?.let { currentRequest ->
                androidx.compose.runtime.LaunchedEffect(currentRequest.videoId) { loadReaction() }
                androidx.compose.runtime.CompositionLocalProvider(LocalSeekPreviews provides seekPreviews) {
                PlaybackScreen(
                    request = currentRequest,
                    player = uiPlayer ?: controllerState.value,
                    isTelevision = isTelevision,
                    settings = playbackSettingsState.value,
                    segments = segmentsState.value,
                    nextEpisodeProgress = nextEpisodeProgressState.value,
                    matchedDisplayMode = matchedDisplayModeState.value,
                    sources = playerSourcesState.value,
                    onLoadSources = ::loadPlayerSources,
                    onSelectSource = ::selectPlayerSource,
                    endPrompt = endPromptState.value,
                    onStillWatchingContinue = ::continueWatching,
                    onStillWatchingStop = ::stopWatching,
                    onWatchAgain = ::watchAgain,
                    reaction = reactionState.value,
                    onReact = ::react.takeIf { canReactState.value },
                    onUpNextYes = ::acceptUpNext,
                    onUpNextNo = ::declineUpNext,
                    episodeSwitch = episodeSwitchState.value,
                    onSelectEpisode = ::selectEpisode,
                    audioFollowsDefaults = audioFollowsDefaultsState.value,
                    lateSubtitleCount = lateSubtitlesState.value.size,
                    picture = pictureState.value.takeIf { pictureAvailableState.value },
                    onPicture = ::applyPicture,
                    onAddLateSubtitles = ::attachLateSubtitles,
                    onTrackChosen = ::onViewerTrackChoice,
                    onTrackDefaults = ::restoreTrackDefaults,
                    nextEpisodeMessage = nextEpisodeMessageState.value,
                    spoilerProtection = spoilerProtectionState.value,
                    nextEpisodeDismissed =
                        nextEpisodeDismissedVideoId.value == currentRequest.videoId,
                    onExit = { closePlayer("viewer") },
                    onOpenExternally = ::openExternally,
                    onNextEpisode = ::playNextEpisode,
                    onDismissNextEpisodeMessage = { nextEpisodeMessageState.value = null },
                    onDismissNextEpisodeCard = ::dismissNextEpisodeCard,
                    onCancelNextEpisode = ::cancelNextEpisodeStart,
                    onPrefetchNextEpisode = ::prefetchNextEpisode,
                    onPlayerViewLayout = ::updatePipSourceRect,
                    onEnterPictureInPicture = ::enterPlayerPictureInPicture,
                    pictureInPictureAvailable = packageManager.hasSystemFeature(
                        PackageManager.FEATURE_PICTURE_IN_PICTURE,
                    ),
                    inPictureInPicture = pictureInPictureState.value,
                    subtitleStyle = subtitleStyleState.value,
                    subtitleDelayMillis = subtitleDelayState.value,
                    audioDelayMillis = audioDelayState.value,
                    streamInfo = streamInfoState.value,
                    streamStats = Media3EngineFactory::playbackStats,
                    startupPhase = playbackStartupPhaseState.value,
                    onSubtitleDelay = ::applySubtitleDelay,
                    onAudioDelay = ::updateAudioRouteDelay,
                    onSubtitleStyle = ::applySubtitleStyle,
                    onSubtitleLiftChanged = ::applySubtitleLift,
                    onLoadSidecarCues = ::loadSidecarCues,
                    onApplySyncByLine = ::applySyncByLine,
                    speechSyncState = speechSyncState.value,
                    onMatchToSpeech = ::matchSubtitlesToSpeech,
                    onUndoSpeechSync = ::undoSpeechSync,
                    onControlsVisibilityChanged = { visible ->
                        if (!isTelevision && !pictureInPictureState.value) {
                            WindowInsetsControllerCompat(window, window.decorView).apply {
                                isAppearanceLightStatusBars = false
                                isAppearanceLightNavigationBars = false
                                if (visible) show(WindowInsetsCompat.Type.systemBars())
                                else hide(WindowInsetsCompat.Type.systemBars())
                            }
                        }
                    },
                )
                }
            }
        }
    }

    private fun connect(playback: PlaybackRequest) {
        playbackStartupPhaseState.value = PlaybackStartupPhase.LOADING
        PlaybackHeaderRegistry.begin(playback.source.uri, playback.source.headers, playback.source.mimeType)
        playback.source.subtitles.forEach { subtitle ->
            PlaybackHeaderRegistry.put(subtitle.url, subtitle.headers)
        }
        val token = SessionToken(this, ComponentName(this, LamphausPlaybackService::class.java))
        val future = MediaController.Builder(this, token)
            .setListener(object : MediaController.Listener {
                override fun onCustomCommand(
                    controller: MediaController,
                    command: androidx.media3.session.SessionCommand,
                    args: Bundle,
                ): com.google.common.util.concurrent.ListenableFuture<androidx.media3.session.SessionResult> {
                    if (command.customAction == ACTION_ENGINE_CHANGED) {
                        resendVideoSurface()
                        // A new engine starts at its defaults; carry the viewer's picture over.
                        pictureState.value.takeUnless { it.isNeutral }?.let(::applyPicture)
                    }
                    return com.google.common.util.concurrent.Futures.immediateFuture(
                        androidx.media3.session.SessionResult(androidx.media3.session.SessionResult.RESULT_SUCCESS),
                    )
                }
            })
            .buildAsync()
        controllerFuture = future
        future.addListener(
            {
                runCatching { future.get() }.onSuccess { mediaController ->
                    PerfTrace.mark(PerfTrace.CONTROLLER_CONNECT)
                    uiPlayer = com.lamphaus.core.player.RtlCuePlayer(mediaController)
                    controllerState.value = mediaController
                    // The engine is in place before the media item: libmpv when Settings
                    // (or Auto, for anime) asks for it, ExoPlayer otherwise (PLY-ENG-01).
                    val traits = com.lamphaus.core.model.StreamTraitsParser.parse(listOfNotNull(playback.sourceLabel))
                    val engine = PlaybackEnginePolicy.engineFor(
                        requested = Media3EngineFactory.deviceConfig.engineKind,
                        anime = playback.preview?.looksLikeAnime() == true,
                        mpvAvailable = MpvLibrary.isAvailable(),
                        demandingVideo = (traits.height ?: 0) >= 2160 || traits.hdr || traits.dolbyVision,
                    )
                    diagnosticsReportId = PlaybackDiagnostics.begin(
                        waitedMillis = SystemClock.elapsedRealtime() - openedAtElapsed,
                        engineSetting = Media3EngineFactory.deviceConfig.engineKind.name,
                        startEngine = engine.name,
                        streamType = PlaybackDiagnostics.streamType(playback.source.uri, playback.source.mimeType),
                        resumed = playback.startPositionMillis > 0,
                        labeledTraits = listOfNotNull(
                            traits.height?.let { "${it}p" },
                            traits.videoCodec?.name,
                            "DV".takeIf { traits.dolbyVision },
                            "HDR".takeIf { traits.hdr },
                            "remux".takeIf { traits.remux },
                            traits.audio.takeIf { it != com.lamphaus.core.model.EncodedAudioFormat.NONE }?.name,
                        ).joinToString(" "),
                    )
                    mediaController.sendCustomCommand(
                        androidx.media3.session.SessionCommand(ACTION_SELECT_ENGINE, Bundle.EMPTY),
                        Bundle().apply { putString(EXTRA_ENGINE, engine.name) },
                    ).addListener({
                        resetTrackSelection(mediaController, profilePlaybackPreferencesState.value)
                        mediaController.setMediaItem(playback.toMediaItem(), playback.startPositionMillis)
                        trackDefaults.attach(mediaController)
                        mediaController.addListener(object : Player.Listener {
                            override fun onRenderedFirstFrame() {
                                PerfTrace.mark(PerfTrace.FIRST_VIDEO_FRAME)
                                startupErrorJob?.cancel()
                                firstFrameDeferred?.complete(true)
                            }

                            override fun onIsPlayingChanged(isPlaying: Boolean) {
                                // Saves come every 90 s while playing; a pause keeps the spot now.
                                if (!isPlaying && playbackStartupPhaseState.value == PlaybackStartupPhase.READY) {
                                    saveProgress(final = false)
                                }
                            }

                            override fun onPlaybackStateChanged(playbackState: Int) {
                                if (playbackState == Player.STATE_READY) {
                                    playerReadyDeferred?.complete(true)
                                }
                                if (playbackState == Player.STATE_ENDED) {
                                    playerReadyDeferred?.complete(false)
                                    firstFrameDeferred?.complete(false)
                                    displayModeSwitchInFlight = false
                                    displayModeController?.restore()
                                    saveProgress(final = true, naturalEnd = true)
                                    onEpisodeEnded()
                                }
                            }

                            override fun onEvents(player: Player, events: Player.Events) {
                                if (events.contains(Player.EVENT_VIDEO_SIZE_CHANGED) ||
                                    events.contains(Player.EVENT_TRACKS_CHANGED)
                                ) {
                                    updateDisplayVideoFormat()
                                    updatePictureAvailability(player)
                                }
                            }

                            override fun onPlayerError(error: PlaybackException) {
                                firstFrameDeferred?.complete(false)
                                displayModeSwitchInFlight = false
                                displayModeController?.restore()
                                if (playbackStartupPhaseState.value == PlaybackStartupPhase.LOADING) {
                                    val waiting = playerReadyDeferred
                                    startupErrorJob?.cancel()
                                    startupErrorJob = lifecycleScope.launch {
                                        // PlaybackEngineFallback may replace the
                                        // failed Media3 player with MPV here, and
                                        // the engine retries recoverable errors
                                        // (SHR-PROD-04): wait those out first.
                                        delay(4_000L)
                                        while (PlaybackRecovery.isRecovering) delay(250L)
                                        if (mediaController.playerError == null) return@launch
                                        if (waiting == null) {
                                            playbackStartupPhaseState.value = PlaybackStartupPhase.FAILED
                                        } else if (playerReadyDeferred === waiting && !waiting.isCompleted) {
                                            waiting.complete(false)
                                            playbackStartupPhaseState.value = PlaybackStartupPhase.FAILED
                                        }
                                    }
                                }
                            }
                        })
                        prepareAndStartPlayback(mediaController, playback)
                    }, ContextCompat.getMainExecutor(this))
                }.onFailure {
                    playbackStartupPhaseState.value = PlaybackStartupPhase.FAILED
                }
            },
            ContextCompat.getMainExecutor(this),
        )
    }

    /** Prepare all Media3 tracks and settle the TV output before exposing video. */
    private fun prepareAndStartPlayback(mediaController: MediaController, playback: PlaybackRequest) {
        startupJob?.cancel()
        startupErrorJob?.cancel()
        startupJob = lifecycleScope.launch {
            mediaController.playWhenReady = false
            val ready = CompletableDeferred<Boolean>()
            val firstFrame = CompletableDeferred<Boolean>()
            playerReadyDeferred = ready
            firstFrameDeferred = firstFrame
            mediaController.prepare()
            if (mediaController.playbackState == Player.STATE_READY) {
                ready.complete(true)
            }
            // No deadline: a stuck load ends in an error, and errors end in
            // recovery or FAILED, which completes [ready] (SHR-PROD-04).
            val prepared = ready.await()
            if (playerReadyDeferred === ready) playerReadyDeferred = null
            if (!prepared || playbackStartupPhaseState.value == PlaybackStartupPhase.FAILED) {
                if (firstFrameDeferred === firstFrame) firstFrameDeferred = null
                return@launch
            }

            val hasVideo = mediaController.currentTracks.groups.any { it.type == C.TRACK_TYPE_VIDEO } ||
                Media3EngineFactory.currentVideoFormat() != null ||
                playback.source.mimeType?.startsWith("audio/") != true
            val originalVolume = mediaController.volume
            var mutedForDisplayPreparation = false
            try {
                if (isTelevision && hasVideo) {
                    updateDisplayVideoFormat()
                    val canMatchWhilePaused = displayModeController?.prepareForPlayback() == true
                    if (!canMatchWhilePaused) {
                        // Sources without FPS metadata need decoded presentation timestamps.
                        // Warm them up silently underneath PlaybackLoadingSurface, then match
                        // the physical output before the movie is ever revealed.
                        mediaController.volume = 0f
                        mutedForDisplayPreparation = true
                        mediaController.playWhenReady = true
                        mediaController.play()
                    }
                    awaitDisplayMatch(mediaController)
                }
                if (playbackStartupPhaseState.value == PlaybackStartupPhase.FAILED) return@launch

                restoreSourceTiming(playback)
                if (mutedForDisplayPreparation) {
                    mediaController.volume = originalVolume
                    mutedForDisplayPreparation = false
                }
                mediaController.playWhenReady = true
                mediaController.play()
                startProgressPulse()

                val frameReady = if (hasVideo) {
                    withTimeoutOrNull(FIRST_FRAME_TIMEOUT_MILLIS) { firstFrame.await() } ?: false
                } else {
                    true
                }
                if (frameReady || mediaController.playbackState == Player.STATE_READY) {
                    startupErrorJob?.cancel()
                    playbackStartupPhaseState.value = PlaybackStartupPhase.READY
                }
            } finally {
                if (mutedForDisplayPreparation && controller === mediaController) {
                    mediaController.volume = originalVolume
                }
                if (firstFrameDeferred === firstFrame) firstFrameDeferred = null
            }
        }
    }

    /**
     * Requests the matched output while paused. A timeout keeps an unusual
     * display implementation from holding playback forever; the regular
     * display tick will continue to observe it once video is running.
     */
    private suspend fun awaitDisplayMatch(mediaController: MediaController): Boolean {
        val matcher = displayModeController ?: return true
        if (mediaController.currentTracks.groups.none { it.type == C.TRACK_TYPE_VIDEO }) return true
        val settled = CompletableDeferred<Boolean>()
        displayMatchDeferred = settled
        return try {
            withTimeoutOrNull(DISPLAY_STARTUP_TIMEOUT_MILLIS) {
                while (!settled.isCompleted) {
                    updateDisplayVideoFormat()
                    if (matcher.prepareForPlayback()) {
                        matcher.tick(DISPLAY_STARTUP_TICK_MILLIS)
                    }
                    if (!settled.isCompleted) delay(DISPLAY_STARTUP_TICK_MILLIS)
                }
                settled.await()
            } ?: true
        } finally {
            if (displayMatchDeferred === settled) displayMatchDeferred = null
        }
    }

    private fun loadSegments(playback: PlaybackRequest?, settings: PlaybackSettings) {
        segmentLookupJob?.cancel()
        segmentsState.value = emptyList()
        val media = playback?.preview ?: return
        segmentLookupJob = lifecycleScope.launch {
            segmentsState.value = container.skipRepository.segments(media, playback.episode)
        }
    }

    /**
     * The session player outlives this activity, so each playback starts from
     * clean parameters: no override or language list from the last title.
     * Subtitles start off, and Media3 may not enable a default- or
     * forced-flagged subtitle on its own; [PlayerTrackDefaults] turns on the
     * one the profile asks for once the tracks are known (plan §3). The audio
     * language is pre-set only so the first pick usually needs no switch.
     */
    private fun resetTrackSelection(player: Player, preferences: ProfilePlaybackPreferences) {
        val audioLanguages = listOf(
            preferences.audioLanguageTag,
            preferences.secondaryAudioLanguageTag,
        ).filter(String::isNotBlank).distinct()
        player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
            .clearOverrides()
            .setPreferredAudioLanguages(*audioLanguages.toTypedArray())
            .setPreferredTextLanguages()
            .setIgnoredTextSelectionFlags(C.SELECTION_FLAG_DEFAULT or C.SELECTION_FLAG_FORCED)
            .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
            .build()
    }

    /** The viewer picked [format] (null: subtitles off); remembered for this title (plan §3). */
    private fun onViewerTrackChoice(trackType: Int, format: Format?) {
        trackDefaults.onViewerChoice(trackType)
        if (trackType == C.TRACK_TYPE_AUDIO) audioFollowsDefaultsState.value = false
        if (trackType == C.TRACK_TYPE_TEXT) {
            speechSyncJob?.cancel()
            speechSyncState.value = SpeechSyncUiState.Idle
        }
        val playback = request ?: return
        val now = System.currentTimeMillis()
        val selection = format?.facts()?.rememberedSelection(trackType, rememberedSelection, now)
            ?: rememberedSelection.withSubtitlesOff(now)
        rememberedSelection = selection
        container.applicationScope.launch {
            val profileId = activePlaybackProfileId() ?: return@launch
            container.playbackPreferencesRepository.saveMediaSelection(profileId, playback.mediaKey, selection)
        }
    }

    /** "Automatic" in the audio or subtitle panel: back to the defaults for [trackType]. */
    private fun restoreTrackDefaults(trackType: Int) {
        if (trackType == C.TRACK_TYPE_AUDIO) audioFollowsDefaultsState.value = true
        if (trackType == C.TRACK_TYPE_TEXT) {
            speechSyncJob?.cancel()
            speechSyncState.value = SpeechSyncUiState.Idle
        }
        trackDefaults.restoreDefaults(trackType)
    }

    /**
     * Starts the next episode on the source closest to this one, the one
     * already searched for when there is one. [automatic] is the
     * end-of-episode auto-play: it counts down on the card first and extends
     * the auto-play streak that "Still watching?" counts, while the viewer's
     * own press starts at once and resets it.
     */
    private fun playNextEpisode(automatic: Boolean = false) {
        if (nextEpisodeProgressState.value != NextEpisodeProgress.Idle || request?.nextEpisode == null) return
        if (request?.nextEpisode?.hasAired() == false) return
        nextEpisodeProgressState.value = NextEpisodeProgress.Searching
        nextEpisodeMessageState.value = null
        nextEpisodeResolutionJob = lifecycleScope.launch {
            try {
                val current = request
                val target = current?.nextEpisode
                val next = if (current != null && target != null) nextPlaybackFor(current, target) else null
                if (current == null || next == null) {
                    nextEpisodeMessageState.value = getString(R.string.next_episode_source_unavailable)
                } else {
                    if (automatic) {
                        // Nuvio's hand-off: name the chosen source and count down before switching.
                        for (secondsLeft in NextEpisodeSourcePolicy.START_COUNTDOWN_SECONDS downTo 1) {
                            nextEpisodeProgressState.value = NextEpisodeProgress.Starting(next.sourceName, secondsLeft)
                            delay(1_000)
                        }
                    } else {
                        nextEpisodeProgressState.value = NextEpisodeProgress.Starting(next.sourceName, 0)
                    }
                    switchPlayback(
                        next.request.copy(autoPlayStreak = AutoPlayPolicy.nextStreak(current.autoPlayStreak, automatic)),
                    )
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                nextEpisodeMessageState.value = getString(R.string.next_episode_source_unavailable)
            } finally {
                nextEpisodeProgressState.value = NextEpisodeProgress.Idle
            }
        }
    }

    /**
     * End of playback (PLY-AUTO-01): with no aired next episode, or the
     * card dismissed or turned off, the Finished screen offers Watch again
     * or Close. Otherwise Ask before next episode shows "Up next" and waits
     * for a Yes; with auto-play on, the next aired episode starts after the
     * card's countdown, and after [AutoPlayPolicy.STILL_WATCHING_AFTER]
     * automatic starts in a row the viewer is asked first.
     */
    private fun onEpisodeEnded() {
        val current = request ?: return
        if (pictureInPictureState.value) return
        val next = current.nextEpisode
        val settings = playbackSettingsState.value
        // A movie, the last episode there is, or a next episode still to air:
        // say so and offer Watch again or Close instead of a frozen last frame.
        if (next == null || !next.hasAired()) {
            loadReaction()
            showEndPrompt { secondsLeft -> PlayerEndPrompt.Finished(secondsLeft) }
            return
        }
        if (!settings.nextEpisodeEnabled || nextEpisodeDismissedVideoId.value == current.videoId) {
            loadReaction()
            showEndPrompt { secondsLeft -> PlayerEndPrompt.Finished(secondsLeft) }
            return
        }
        // Neither asking nor auto-play: the next-episode card stays up with its Play action.
        if (!settings.askBeforeNextEpisode && !settings.autoPlayNextEpisode) return
        when {
            settings.askBeforeNextEpisode -> showEndPrompt { secondsLeft -> PlayerEndPrompt.UpNext(secondsLeft) }
            AutoPlayPolicy.shouldAskStillWatching(current.autoPlayStreak) ->
                showEndPrompt { secondsLeft -> PlayerEndPrompt.StillWatching(secondsLeft) }
            else -> playNextEpisode(automatic = true)
        }
    }

    /**
     * Shows an end-of-playback screen (PLY-AUTO-01). It waits for an answer
     * unless Close the player when no one answers is on; then it counts down
     * and closes the player when the minute runs out.
     */
    private fun showEndPrompt(prompt: (secondsLeft: Int?) -> PlayerEndPrompt) {
        endPromptJob?.cancel()
        if (!playbackSettingsState.value.endPromptAutoClose) {
            endPromptState.value = prompt(null)
            return
        }
        endPromptJob = lifecycleScope.launch {
            for (secondsLeft in AutoPlayPolicy.STILL_WATCHING_TIMEOUT_SECONDS downTo 1) {
                endPromptState.value = prompt(secondsLeft)
                delay(1_000)
            }
            endPromptState.value = null
            closePlayer("end screen timed out")
        }
    }

    private fun clearEndPrompt() {
        endPromptJob?.cancel()
        endPromptState.value = null
    }

    /**
     * "Yes": the viewer chose the next episode, so it starts and the streak
     * resets. The screen stays, saying where the start stands, until it plays.
     */
    private fun acceptUpNext() {
        holdEndPrompt()
        playNextEpisode(automatic = false)
    }

    private fun declineUpNext() {
        clearEndPrompt()
        closePlayer("up next declined")
    }

    /** "Continue": the viewer is here, so the next episode starts as Yes does and the streak resets. */
    private fun continueWatching() {
        holdEndPrompt()
        playNextEpisode(automatic = false)
    }

    /** The answered screen stays up without its closing countdown. */
    private fun holdEndPrompt() {
        endPromptJob?.cancel()
        endPromptState.value = when (val prompt = endPromptState.value) {
            is PlayerEndPrompt.UpNext -> prompt.copy(secondsLeft = null)
            is PlayerEndPrompt.StillWatching -> prompt.copy(secondsLeft = null)
            else -> prompt
        }
    }

    /** Stops a next-episode start in progress; the card and the end screens stay as they were. */
    private fun cancelNextEpisodeStart() {
        nextEpisodeResolutionJob?.cancel()
        nextEpisodeResolutionJob = null
        nextEpisodeProgressState.value = NextEpisodeProgress.Idle
        nextEpisodeMessageState.value = null
    }

    private fun stopWatching() {
        clearEndPrompt()
        closePlayer("still watching stopped")
    }

    /** Reads the reaction for the credits and the Finished screen; movies on adult profiles only (SHR-PROD-20). */
    private fun loadReaction() {
        val media = request?.preview?.takeIf { it.type == MediaType.MOVIE }
        canReactState.value = false
        if (media == null) return
        lifecycleScope.launch {
            val profileId = activePlaybackProfileId() ?: return@launch
            val profile = container.libraryRepository.profiles().first().firstOrNull { it.id == profileId }
            if (profile?.kind != ProfileKind.ADULT) return@launch
            reactionState.value = container.reactionRepository.reactions(profileId).first()
                .firstOrNull { it.mediaKey == media.stableKey }?.reaction
            canReactState.value = true
        }
    }

    /** Credits and Finished screen: reacting answers in place and leaves the screen open (PLY-AUTO-01). */
    private fun react(reaction: Reaction) {
        val media = request?.preview ?: return
        reactionState.value = reaction.takeIf { it != reactionState.value }
        // Outlives the player: the viewer often closes right after.
        container.applicationScope.launch {
            val profileId = activePlaybackProfileId() ?: return@launch
            val userId = (container.accountGateway.state.value as? AccountState.SignedIn)?.userId
            container.reactionRepository.toggle(profileId, userId, media, reaction)
        }
    }

    /** Finished screen: the same title again from the start, in this session. */
    private fun watchAgain() {
        clearEndPrompt()
        controller?.run {
            seekTo(0)
            play()
        }
    }

    /**
     * An episode picked in the player's episode list starts like the next
     * episode: on the closest source, as a fresh playback. The list shows
     * the search and any failure next to the chosen episode.
     */
    private fun selectEpisode(episode: Episode) {
        val current = request ?: return
        if (episode.id == current.videoId || !episode.hasAired()) return
        episodeSwitchJob?.cancel()
        episodeSwitchState.value = EpisodeSwitchState(episode.id)
        episodeSwitchJob = lifecycleScope.launch {
            val next = try {
                nextPlaybackFor(current, episode)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                null
            }
            if (next == null) {
                episodeSwitchState.value = EpisodeSwitchState(episode.id, failed = true)
            } else {
                switchPlayback(next.request.copy(autoPlayStreak = 0))
            }
        }
    }

    /**
     * Dismisses the card for the current video and cancels a start in
     * progress; it returns when the episode changes. A search already made
     * ahead is kept, for the Next button.
     */
    private fun dismissNextEpisodeCard() {
        nextEpisodeDismissedVideoId.value = request?.videoId
        cancelNextEpisodeStart()
    }

    /**
     * Searches the next episode's source once its card is due or the credits
     * are near, so Play, Yes, Continue, auto-play, or picking it in the
     * episode list start from the result instead of searching again. Only
     * stream lists are asked for; nothing is opened until it plays.
     */
    private fun prefetchNextEpisode() {
        val current = request ?: return
        val next = current.nextEpisode?.takeIf { it.hasAired() } ?: return
        if (nextEpisodePrefetch?.isFor(current, next) == true) return
        nextEpisodePrefetch = NextEpisodePrefetch(
            videoId = current.videoId,
            sourceUri = current.source.uri,
            episodeId = next.id,
            playback = lifecycleScope.async {
                try {
                    resolvePlaybackFor(current, next)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    null
                }
            },
        )
    }

    /** What the search made ahead found for [episode]; a fresh search when there was none or it found nothing. */
    private suspend fun nextPlaybackFor(current: PlaybackRequest, episode: Episode): NextPlayback? =
        nextEpisodePrefetch?.takeIf { it.isFor(current, episode) }?.playback?.await()
            ?: resolvePlaybackFor(current, episode)

    private class NextPlayback(val request: PlaybackRequest, val sourceName: String)

    /** One search made ahead: for this video on this source, and this next episode. */
    private class NextEpisodePrefetch(
        val videoId: String,
        val sourceUri: String,
        val episodeId: String,
        val playback: Deferred<NextPlayback?>,
    ) {
        fun isFor(current: PlaybackRequest, episode: Episode): Boolean =
            videoId == current.videoId && sourceUri == current.source.uri && episodeId == episode.id
    }

    private class NextCandidate(val stream: StreamCandidate, val url: String, val providerName: String?)

    /** Enabled add-ons in their order, each with its manifest (null when unreachable). */
    private suspend fun resolvedPlaybackProviders(): List<ResolvedPlaybackProvider> {
        val providers = container.libraryRepository.providers().first()
            .filter(ProviderSubscription::enabled)
            .sortedBy(ProviderSubscription::sortOrder)
        return supervisorScope {
            providers.map { subscription ->
                async {
                    val manifest = container.providerClient.manifest(subscription.manifestUrl)
                    ResolvedPlaybackProvider(
                        subscription,
                        (manifest as? ProviderResult.Success)?.value,
                    )
                }
            }.awaitAll()
        }
    }

    /**
     * Sources for the title playing now, published per add-on in add-on order
     * (embedded episode streams first) so the panel fills in progressively.
     */
    private fun loadPlayerSources() {
        val current = request ?: return
        val media = current.preview ?: return
        if (playerSourcesVideoId == current.videoId &&
            (playerSourcesJob?.isActive == true || playerSourcesState.value.options.isNotEmpty())
        ) {
            return
        }
        playerSourcesJob?.cancel()
        playerSourcesVideoId = current.videoId
        playerSourcesState.value = PlayerSourcesState(loading = true)
        playerSourcesJob = lifecycleScope.launch {
            val capabilities = if (container.preferences.settings.first().sourceFit) {
                container.playbackCapabilityProbe.capabilities()
            } else {
                null
            }
            val deviceConfig = Media3EngineFactory.deviceConfig
            fun playable(streams: List<StreamCandidate>, providerName: String?) = streams.mapNotNull { source ->
                val resolution = resolveSource(source, BuildConfig.DEBUG) as? SourceResolution.Internal
                resolution?.let {
                    val fit = capabilities?.let { SourceFitPolicy.evaluate(source.streamTraits(), it, deviceConfig) }
                    PlayerSourceOption(source, it.url, providerName, fit)
                }
            }
            try {
                val embedded = playable(current.episode?.streams.orEmpty(), null)
                val providers = resolvedPlaybackProviders().filter { provider ->
                    val manifest = provider.manifest ?: return@filter false
                    container.providerAggregator.supports(manifest, "stream", media.rawType, current.videoId)
                }
                val perProvider = arrayOfNulls<List<PlayerSourceOption>>(providers.size)
                var pending = providers.size
                fun publish() {
                    val options = (embedded + perProvider.filterNotNull().flatten()).distinctBy(PlayerSourceOption::key)
                    playerSourcesState.value = PlayerSourcesState(
                        loading = pending > 0 && options.isEmpty(),
                        options = options,
                        pendingProviders = pending,
                    )
                }
                publish()
                supervisorScope {
                    providers.forEachIndexed { index, provider ->
                        launch {
                            val streams = (container.providerClient.streams(
                                provider.subscription.manifestUrl,
                                provider.subscription.id,
                                media.rawType,
                                current.videoId,
                            ) as? ProviderResult.Success)?.value.orEmpty()
                            perProvider[index] = playable(streams, provider.subscription.displayName)
                            pending--
                            publish()
                        }
                    }
                }
                playerSourcesState.value = playerSourcesState.value.copy(loading = false, pendingProviders = 0)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                playerSourcesState.value = playerSourcesState.value.copy(loading = false, pendingProviders = 0, failed = true)
            }
        }
    }

    /** Continues the same title on another source, at the current position, in this session. */
    private fun selectPlayerSource(option: PlayerSourceOption) {
        val current = request ?: return
        val position = controller?.currentPosition?.coerceAtLeast(0L) ?: current.startPositionMillis
        val source = option.stream
        val next = current.copy(
            source = PlaybackSource(
                uri = option.url,
                mimeType = source.mimeType ?: option.url.inferMimeType(),
                headers = source.headers,
                subtitles = (source.subtitles + current.source.subtitles).distinctBy { "${it.language}|${it.url}|${it.id}" },
            ),
            startPositionMillis = position,
            sourceProviderId = source.providerId,
            sourceBingeGroup = source.bingeGroup,
            sourceLabel = source.closenessLabel(),
        )
        switchPlayback(next)
    }

    private suspend fun resolvePlaybackFor(current: PlaybackRequest, next: Episode): NextPlayback? {
        val media = current.preview ?: return null
        val resolvedProviders = resolvedPlaybackProviders()
        fun playable(streams: List<StreamCandidate>, providerName: String?) = streams.mapNotNull { source ->
            val resolution = resolveSource(source, BuildConfig.DEBUG) as? SourceResolution.Internal
            resolution?.let { NextCandidate(source, it.url, providerName) }
        }
        // Results per provider, kept in provider order; embedded episode streams come first.
        val perProvider = arrayOfNulls<List<NextCandidate>>(resolvedProviders.size)
        val embedded = playable(next.streams, null)
        val bingeMatch = CompletableDeferred<NextCandidate?>()
        embedded.firstOrNull { NextEpisodeSourcePolicy.isBingeMatch(it.stream, current.sourceBingeGroup) }
            ?.let(bingeMatch::complete)
        supervisorScope {
            val searches = resolvedProviders.mapIndexedNotNull { index, provider ->
                val manifest = provider.manifest ?: return@mapIndexedNotNull null
                if (!container.providerAggregator.supports(manifest, "stream", media.rawType, next.id)) {
                    return@mapIndexedNotNull null
                }
                launch {
                    val streams = (container.providerClient.streams(
                        provider.subscription.manifestUrl,
                        provider.subscription.id,
                        media.rawType,
                        next.id,
                    ) as? ProviderResult.Success)?.value.orEmpty()
                    val candidates = playable(streams, provider.subscription.displayName)
                    perProvider[index] = candidates
                    candidates.firstOrNull { NextEpisodeSourcePolicy.isBingeMatch(it.stream, current.sourceBingeGroup) }
                        ?.let(bingeMatch::complete)
                }
            }
            val settled = launch {
                searches.joinAll()
                bingeMatch.complete(null)
            }
            withTimeoutOrNull(NextEpisodeSourcePolicy.SEARCH_TIMEOUT_MILLIS) { bingeMatch.await() }
            searches.forEach(Job::cancel)
            settled.cancel()
        }
        val candidates = (embedded + perProvider.filterNotNull().flatten()).distinctBy { candidate ->
            with(candidate.stream) { listOf(providerId, url, externalUrl, infoHash).joinToString("|") }
        }
        val selected = NextEpisodeSourcePolicy.select(
            candidates = candidates,
            stream = NextCandidate::stream,
            preferredProviderId = current.sourceProviderId,
            preferredBingeGroup = current.sourceBingeGroup,
            currentLabel = current.sourceLabel,
        ) ?: return null
        val source = selected.stream
        val subtitles = AddonSubtitleLookup(
            lifecycleScope,
            addonSubtitleLookups(
                media = media,
                season = next.season,
                episode = next.episode,
                videoId = next.id,
                extras = buildMap {
                    source.videoHash?.let { put("videoHash", it) }
                    source.videoSize?.let { put("videoSize", it.toString()) }
                    source.filename?.let { put("filename", it) }
                },
            ),
        ).await(AddonSubtitleLookup.waitMillis(wanted = true)) { false }
        val nextRequest = current.copy(
            videoId = next.id,
            subtitle = next.episodeLabel(),
            source = PlaybackSource(
                uri = selected.url,
                mimeType = source.mimeType ?: selected.url.inferMimeType(),
                headers = source.headers,
                subtitles = (source.subtitles + subtitles).distinctBy { "${it.language}|${it.url}|${it.id}" },
            ),
            startPositionMillis = 0,
            episode = next,
            nextEpisode = current.episodeQueue.nextEpisodeAfter(next),
            sourceProviderId = source.providerId,
            sourceBingeGroup = source.bingeGroup,
            sourceLabel = source.closenessLabel(),
            addonSubtitles = null,
        )
        val providerName = selected.providerName
            ?: resolvedProviders.firstOrNull { it.subscription.id == source.providerId }?.subscription?.displayName
        return NextPlayback(nextRequest, NextEpisodeSourcePolicy.sourceName(source, providerName))
    }

    /**
     * One lookup per enabled add-on that serves subtitles for this video, each
     * labelled by its add-on. Each fetches its own manifest, so a slow add-on
     * holds up nobody else.
     */
    private suspend fun addonSubtitleLookups(
        media: MediaPreview,
        season: Int?,
        episode: Int?,
        videoId: String,
        extras: Map<String, String>,
    ): List<suspend () -> List<SubtitleTrack>> = container.libraryRepository.providers().first()
        .filter(ProviderSubscription::enabled)
        .sortedBy(ProviderSubscription::sortOrder)
        .map { subscription ->
            suspend {
                val manifest = (container.providerClient.manifest(subscription.manifestUrl) as? ProviderResult.Success)?.value
                val subtitleVideoId = subscription.subtitleVideoId(
                    imdbId = media.id,
                    season = season,
                    episode = episode,
                    fallbackVideoId = videoId,
                )
                if (manifest == null ||
                    !container.providerAggregator.supports(manifest, "subtitles", media.rawType, subtitleVideoId)
                ) {
                    emptyList()
                } else {
                    (container.providerClient.subtitles(
                        subscription.manifestUrl,
                        media.rawType,
                        subtitleVideoId,
                        extras,
                    ) as? ProviderResult.Success)?.value.orEmpty().map { track ->
                        track.copy(providerName = subscription.displayName)
                    }
                }
            }
        }

    private fun PlaybackRequest.withAddonSubtitles(tracks: List<SubtitleTrack>): PlaybackRequest = copy(
        source = source.copy(
            subtitles = (source.subtitles + tracks).distinctBy { "${it.language}|${it.url}|${it.id}" },
        ),
    )

    /** The language this profile's subtitles start in, or null when they start off. */
    private suspend fun wantedSubtitleLanguage(playback: PlaybackRequest): String? {
        val profileId = activePlaybackProfileId() ?: return null
        val preferences = container.playbackPreferencesRepository
        return wantedSubtitleLanguage(
            semantic = preferences.mediaSelection(profileId, playback.mediaKey),
            profile = preferences.profilePreferences(profileId),
            deviceLanguageTag = resources.configuration.locales[0].toLanguageTag(),
        )
    }

    /**
     * What answered after the stream started waits in the panel, since adding
     * tracks reloads the stream. The subtitle a viewer is otherwise left
     * without is worth that once.
     */
    private fun onSubtitlesArrived(arrived: List<SubtitleTrack>, wanted: String?) {
        val attached = request?.source?.subtitles.orEmpty()
        val late = arrived.filterNot { track -> attached.any { it.url == track.url && it.id == track.id } }
        lateSubtitlesState.value = late
        val needed = wanted != null && !lateSubtitlesAttachedForViewer && trackDefaults.subtitlesFollowDefaults &&
            late.any { languageMatches(it.language, wanted) } &&
            controller?.currentTracks?.isTypeSelected(C.TRACK_TYPE_TEXT) == false
        if (needed) {
            lateSubtitlesAttachedForViewer = true
            attachLateSubtitles()
        }
    }

    /** Reloads the stream at this position with the late subtitles among its tracks. */
    /** Whether the Picture panel can adjust what is playing now (PLY-PIC-01). */
    private fun updatePictureAvailability(player: Player) {
        val video = player.currentTracks.groups
            .firstOrNull { it.type == C.TRACK_TYPE_VIDEO && it.isSelected }
            ?.let { group -> (0 until group.length).firstOrNull(group::isTrackSelected)?.let(group::getTrackFormat) }
        pictureAvailableState.value = com.lamphaus.core.player.PictureAdjustment.isAvailable(
            // The session publishes ExoPlayer only while it runs; libmpv clears it.
            mpv = Media3EngineFactory.sessionRunsMpv,
            tunneled = Media3EngineFactory.deviceConfig.tunneledPlayback,
            hasVideo = video != null || player.videoSize.width > 0,
            videoFormat = video,
        )
    }

    private fun applyPicture(adjustment: com.lamphaus.core.player.PictureAdjustment) {
        pictureState.value = adjustment
        controller?.sendCustomCommand(
            androidx.media3.session.SessionCommand(
                com.lamphaus.core.player.PictureAdjustment.ACTION_SET_PICTURE,
                Bundle.EMPTY,
            ),
            adjustment.toBundle(),
        )
    }

    private fun attachLateSubtitles() {
        val playback = request ?: return
        val mediaController = controller?.takeIf { it.currentMediaItem != null } ?: return
        val ready = playback.withAddonSubtitles(lateSubtitlesState.value)
        ready.source.subtitles.forEach { PlaybackHeaderRegistry.put(it.url, it.headers) }
        request = ready
        requestState.value = ready
        lateSubtitlesState.value = emptyList()
        mediaController.setMediaItem(ready.toMediaItem(), mediaController.currentPosition)
        mediaController.prepare()
    }

    /**
     * The next episode, or another source, is a new playback, exactly like a
     * source picked on the sources screen. This player closes normally first:
     * it saves progress, stops its stream, and restores the display. Only
     * then, from [onDestroy], does the browse screen start the new player, so
     * nothing of this session (shared player, output mode) leaks into it.
     */
    private fun switchPlayback(next: PlaybackRequest) {
        pendingNextPlayback = next
        closePlayer("switched playback")
    }

    /** Closes the player, noting why for its diagnostics report (SHR-PROD-18). */
    private fun closePlayer(reason: String) {
        diagnosticsCloseReason = reason
        finish()
    }

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        if (!isTelevision && controller?.isPlaying == true) {
            enterPlayerPictureInPicture()
        }
    }

    override fun onPictureInPictureModeChanged(
        isInPictureInPictureMode: Boolean,
        newConfig: Configuration,
    ) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        pictureInPictureState.value = isInPictureInPictureMode
    }

    private fun enterPlayerPictureInPicture() {
        if (!packageManager.hasSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE)) {
            return
        }
        enterPictureInPictureMode(
            PictureInPictureParams.Builder()
                .setAspectRatio(Rational(16, 9))
                .build(),
        )
    }

    /**
     * The session's engine changed under a bound PlayerView (PLY-ENG-01):
     * binding the view again sends its surface to the new engine.
     */
    private fun resendVideoSurface() {
        val view = attachedPlayerView as? androidx.media3.ui.PlayerView ?: return
        val player = view.player ?: return
        view.player = null
        view.player = player
    }

    private fun updatePipSourceRect(playerView: android.view.View) {
        attachedPlayerView = playerView
        surfaceFrameRateHost?.attachPlayerView(playerView)
        if (isTelevision || Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return
        val sourceRect = Rect()
        if (!playerView.getGlobalVisibleRect(sourceRect)) return
        setPictureInPictureParams(
            PictureInPictureParams.Builder()
                .setAspectRatio(Rational(16, 9))
                .setAutoEnterEnabled(false)
                .setSeamlessResizeEnabled(true)
                .setSourceRectHint(sourceRect)
                .build(),
        )
    }

    /** Starts [ready] in the player the Default player setting names (PLY-EXT-01). */
    private fun start(ready: PlaybackRequest) {
        lifecycleScope.launch {
            when (container.preferences.settings.first().playback.defaultPlayer) {
                DefaultPlayer.INTERNAL -> connect(ready)
                DefaultPlayer.EXTERNAL -> launchExternal(ready, ExternalLaunch.INSTEAD)
                DefaultPlayer.ASK -> playerChoiceState.value = ready
            }
        }
    }

    /** "Open in another player": this player pauses and resumes from where the other app stopped. */
    private fun openExternally() {
        val playback = request ?: return
        val position = controller?.currentPosition?.coerceAtLeast(0) ?: playback.startPositionMillis
        controller?.pause()
        lifecycleScope.launch { launchExternal(playback, ExternalLaunch.FROM_PLAYER, position) }
    }

    /**
     * Hands [playback] to another app with its headers and resume position,
     * plus add-on subtitles and skip timestamps when Settings asks for them.
     * Without an app that plays video, the stream plays here instead.
     */
    private suspend fun launchExternal(
        playback: PlaybackRequest,
        mode: ExternalLaunch,
        positionMillis: Long = playback.startPositionMillis,
    ) {
        val settings = container.preferences.settings.first().playback
        val subtitles = if (settings.externalForwardSubtitles) externalSubtitles(playback) else emptyList()
        val segments = if (settings.externalSendSkipSegments) {
            playback.preview?.let { media ->
                withTimeoutOrNull(EXTERNAL_SEGMENTS_WAIT_MILLIS) { container.skipRepository.segments(media, playback.episode) }
            }.orEmpty()
        } else {
            emptyList()
        }
        externalLaunch = mode
        val launched = runCatching {
            externalPlayerLauncher.launch(
                ExternalPlayback(
                    uri = playback.source.uri,
                    title = listOfNotNull(playback.title, playback.subtitle?.takeIf(String::isNotBlank)).joinToString(" · "),
                    headers = playback.source.headers,
                    resumePositionMillis = positionMillis,
                    subtitles = subtitles,
                    skipSegments = segments,
                ),
            )
        }.isSuccess
        if (launched) return
        externalLaunch = null
        android.widget.Toast.makeText(this, R.string.external_player_missing, android.widget.Toast.LENGTH_LONG).show()
        if (mode == ExternalLaunch.INSTEAD) connect(playback)
    }

    /** Add-on subtitles for the other app: the preferred (or device) language first, at most eight. */
    private fun externalSubtitles(playback: PlaybackRequest): List<ExternalSubtitle> {
        val preferred = profilePlaybackPreferencesState.value?.preferredSubtitleLanguageTag
            ?.takeIf(String::isNotBlank) ?: java.util.Locale.getDefault().language
        return playback.source.subtitles
            .filter { it.url.startsWith("http://") || it.url.startsWith("https://") }
            .sortedByDescending { it.language.take(2).equals(preferred.take(2), ignoreCase = true) }
            .take(EXTERNAL_SUBTITLE_LIMIT)
            .map { track ->
                ExternalSubtitle(
                    uri = track.url,
                    name = listOfNotNull(track.providerName, track.label ?: track.language).distinct().joinToString(" · "),
                    language = track.language,
                )
            }
    }

    private fun onExternalPlayerResult(result: ExternalPlaybackResult?) {
        val mode = externalLaunch ?: return
        externalLaunch = null
        val playback = request
        if (playback != null && result != null) saveExternalProgress(playback, result)
        when (mode) {
            ExternalLaunch.INSTEAD -> finish()
            ExternalLaunch.FROM_PLAYER -> result?.positionMillis?.takeIf { it > 0 }?.let { controller?.seekTo(it) }
        }
    }

    /** Saves where the other app stopped, as a final save does here (cloud sync, widget). */
    private fun saveExternalProgress(playback: PlaybackRequest, result: ExternalPlaybackResult) {
        container.applicationScope.launch {
            val profileId = container.preferences.settings.first().activeProfileId ?: return@launch
            val duration = result.durationMillis ?: playback.preview?.runtimeMinutes?.let { it * 60_000L }
                ?: result.positionMillis
            val completed = result.completed || CompletionPolicy.isComplete(
                positionMillis = result.positionMillis,
                durationMillis = duration,
                naturalEnd = result.completed,
                endingSegments = segmentsState.value,
            )
            val progress = container.libraryRepository.saveProgress(
                WatchProgress(
                    profileId = profileId,
                    mediaKey = playback.mediaKey,
                    videoId = playback.videoId,
                    positionMillis = if (completed) duration else result.positionMillis,
                    durationMillis = duration,
                    completed = completed,
                    updatedAtEpochMillis = System.currentTimeMillis(),
                    preview = playback.preview,
                    episodeLabel = playback.subtitle?.takeIf { it.isNotBlank() },
                ),
            )
            com.lamphaus.app.widget.ContinueWatchingWidget.refresh(applicationContext)
            (container.accountGateway.state.value as? AccountState.SignedIn)?.let { signedIn ->
                container.cloudSyncGateway.saveProgress(signedIn.userId, progress)
            }
        }
    }

    override fun onStart() {
        super.onStart()
        PlaybackDiagnostics.background(diagnosticsReportId, false)
    }

    override fun onStop() {
        saveProgress(final = true)
        // Before the pause below, so the report keeps where playback stood.
        if (isFinishing) {
            PlaybackDiagnostics.close(diagnosticsReportId, diagnosticsCloseReason ?: "finished")
        } else if (!isChangingConfigurations && !displayModeSwitchInFlight) {
            PlaybackDiagnostics.background(diagnosticsReportId, true)
        }
        // A TV mode switch briefly stops the activity. Do not pause the source
        // in that window or the display match looks like a three-second crash.
        if ((isTelevision || isFinishing) && !isChangingConfigurations && !displayModeSwitchInFlight) {
            controller?.pause()
            displayModeController?.restore()
        }
        if (isFinishing) releaseSessionSource()
        if (isFinishing) PerfTrace.mark(PerfTrace.RETURN_TO_BROWSE)
        super.onStop()
    }

    /**
     * Leaving the player frees the stream right away: the session service can
     * outlive this activity for half an hour, and would otherwise keep the
     * connection and the whole forward buffer on the heap while the viewer
     * browses (QA-08). Only this activity's own item is stopped, so a player
     * that already took over the session is never interrupted.
     */
    private fun releaseSessionSource() {
        val mediaController = controller ?: return
        val playback = request ?: return
        if (mediaController.currentMediaItem?.mediaId != playback.videoId) return
        mediaController.stop()
        mediaController.clearMediaItems()
    }

    override fun onDestroy() {
        PlaybackDiagnostics.close(diagnosticsReportId, diagnosticsCloseReason ?: "destroyed")
        seekPreviews?.release()
        seekPreviews = null
        audioDeviceCallback?.let { callback ->
            (getSystemService(Context.AUDIO_SERVICE) as? AudioManager)
                ?.unregisterAudioDeviceCallback(callback)
        }
        audioDeviceCallback = null
        displayModeController?.restore()
        surfaceFrameRateHost?.release()
        surfaceFrameRateHost = null
        displayTickJob?.cancel()
        displayTickJob = null
        startupJob?.cancel()
        startupJob = null
        startupErrorJob?.cancel()
        startupErrorJob = null
        playerReadyDeferred?.cancel()
        playerReadyDeferred = null
        firstFrameDeferred?.cancel()
        firstFrameDeferred = null
        displayMatchDeferred?.cancel()
        displayMatchDeferred = null
        deviceConfigJob?.cancel()
        deviceConfigJob = null
        progressPulseJob?.cancel()
        progressPulseJob = null
        segmentLookupJob?.cancel()
        segmentLookupJob = null
        val playback = request
        if (playback != null) {
            PlaybackHeaderRegistry.end(playback.source.uri, playback.source.subtitles.map { it.url })
        }
        (attachedPlayerView as? androidx.media3.ui.PlayerView)?.player = null
        attachedPlayerView = null
        trackDefaults.detach()
        (uiPlayer as? com.lamphaus.core.player.RtlCuePlayer)?.release()
        uiPlayer = null
        controllerFuture?.let(MediaController::releaseFuture)
        controllerFuture = null
        controllerState.value = null
        super.onDestroy()
        pendingNextPlayback?.let { next -> container.pendingPlayback.value = next }
        pendingNextPlayback = null
    }

    /**
     * Periodically persists playback position while the player is alive. Reads
     * happen on the main thread (a Media3 requirement); writes are handed to
     * the application scope so they survive activity teardown. Paused playback
     * is naturally throttled by the [PROGRESS_SAVE_DELTA_MILLIS] check.
     */
    private fun startProgressPulse() {
        if (progressPulseJob?.isActive == true) return
        progressPulseJob = container.applicationScope.launch(Dispatchers.Main.immediate) {
            while (true) {
                delay(PROGRESS_SAVE_INTERVAL_MILLIS)
                saveProgress(final = false)
            }
        }
        // The 2s format-stability gate ticks faster than progress saves.
        displayTickJob?.cancel()
        displayTickJob = lifecycleScope.launch(Dispatchers.Main.immediate) {
            while (true) {
                delay(DISPLAY_TICK_INTERVAL_MILLIS)
                val player = controller
                if (player != null && (player.playbackState == Player.STATE_READY ||
                        player.playbackState == Player.STATE_BUFFERING) &&
                    lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.STARTED)
                ) {
                    updateDisplayVideoFormat()
                    displayModeController?.tick(DISPLAY_TICK_INTERVAL_MILLIS)
                }
            }
        }
    }

    /** Uses the active decoder format, never the first advertised video rendition (QA-06). */
    private fun updateDisplayVideoFormat() {
        val matcher = displayModeController ?: return
        val player = controller ?: return
        val format = Media3EngineFactory.currentVideoFormat()
            ?: player.currentTracks.groups.asSequence()
                .filter { it.type == C.TRACK_TYPE_VIDEO }
                .flatMap { group ->
                    (0 until group.length).asSequence()
                        .filter(group::isTrackSelected)
                        .map(group::getTrackFormat)
                }.firstOrNull()
        val size = player.videoSize
        val width = format?.width?.takeIf { it > 0 } ?: size.width
        val height = format?.height?.takeIf { it > 0 } ?: size.height
        val frameRate = format?.frameRate?.takeIf { it.isFinite() && it > 0f }
            ?: Media3EngineFactory.estimatedVideoFrameRate()
        matcher.onVideoFormat(width, height, frameRate, format?.playbackHdrType())
    }

    /**
     * Audio routes carry a per-route audio delay (plan §2): the route set is
     * fingerprinted (device types + names, never addresses) and the stored
     * delay re-applies whenever that route returns. No stream URLs or
     * credentials are involved (SHR-PROD-06).
     */
    private fun registerAudioRouteListener() {
        val audioManager = getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
        fun refreshRoute() {
            val fingerprint = audioRouteFingerprint(audioManager)
            audioRouteFingerprint = fingerprint
            container.applicationScope.launch {
                val settings = container.playbackPreferencesRepository.audioRouteSettings(fingerprint)
                audioDelayState.value = settings.audioDelayMillis
                Media3EngineFactory.audioDelayProcessor.delayMillis = settings.audioDelayMillis
            }
        }
        val listener = object : AudioDeviceCallback() {
            override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>) = refreshRoute()
            override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>) = refreshRoute()
        }
        audioDeviceCallback = listener
        audioManager.registerAudioDeviceCallback(listener, null)
        refreshRoute()
    }

    private sealed interface ActiveSubtitleSelection {
        data object None : ActiveSubtitleSelection
        data object BuiltIn : ActiveSubtitleSelection
        data class Sidecar(val track: SubtitleTrack) : ActiveSubtitleSelection
    }

    private fun isBitmapSubtitle(track: SubtitleTrack): Boolean {
        val format = track.format?.lowercase().orEmpty()
        return format in setOf("pgs", "sup", "vobsub", "idx", "dvd") ||
            track.url.substringBefore('?').lowercase().let { url ->
                url.endsWith(".sup") || url.endsWith(".sub") || url.endsWith(".idx")
            }
    }

    private fun activeSubtitleSelection(): ActiveSubtitleSelection {
        val tracks = controller?.currentTracks ?: return ActiveSubtitleSelection.None
        val selectedFormat = tracks.groups
            .asSequence()
            .filter { it.type == C.TRACK_TYPE_TEXT }
            .flatMap { group ->
                (0 until group.length)
                    .asSequence()
                    .filter { group.isTrackSelected(it) }
                    .map { group.getTrackFormat(it) }
            }
            .firstOrNull()
            ?: return ActiveSubtitleSelection.None
        val addonTrackId = com.lamphaus.core.model.sourceTrackId(selectedFormat.id)
            ?: return ActiveSubtitleSelection.BuiltIn
        val track = request?.source?.subtitles?.firstOrNull { it.id == addonTrackId }
            ?: return ActiveSubtitleSelection.BuiltIn
        return ActiveSubtitleSelection.Sidecar(track)
    }

    /**
     * Sync by line (plan §4): loads the active sidecar (falling back to the
     * first text sidecar when none is selected), and applies the computed shift
     * when the viewer presses Sync on a line. Text sidecars only — bitmap
     * subtitles keep manual timing.
     */
    fun loadSidecarCues(onResult: (List<com.lamphaus.core.model.SubtitleCue>) -> Unit) {
        val activeSidecar = (activeSubtitleSelection() as? ActiveSubtitleSelection.Sidecar)?.track
            ?.takeUnless(::isBitmapSubtitle)
        val sidecar = activeSidecar
            ?: request?.source?.subtitles?.firstOrNull { !isBitmapSubtitle(it) }
            ?: run {
                onResult(emptyList())
                return
            }
        if (cachedSidecarUrl == sidecar.url && subtitleCues.isNotEmpty()) {
            onResult(subtitleCues)
            return
        }
        lifecycleScope.launch {
            val loaded = sidecarLoader.load(sidecar.url) ?: emptyList()
            cachedSidecarUrl = sidecar.url
            subtitleCues = loaded
            onResult(loaded)
        }
    }

    fun applySyncByLine(capturedVideoTimeMillis: Long, cueStartMillis: Long) {
        applySubtitleDelay(
            com.lamphaus.core.model.syncByLineDelayMillis(
                capturedVideoTimeMillis = capturedVideoTimeMillis,
                selectedCueStartMillis = cueStartMillis,
            ),
        )
    }

    /**
     * On-device "Match to speech" subtitle auto-sync (PLY-SUB-02): correlates
     * the recent speech-band envelope against the selected add-on text sidecar.
     */
    fun matchSubtitlesToSpeech() {
        speechSyncJob?.cancel()
        val snapshot = Media3EngineFactory.speechSyncSnapshot()
        if (snapshot == null) {
            speechSyncState.value = SpeechSyncUiState.Failed(SpeechSyncFailure.MPV_ENGINE)
            return
        }
        if (snapshot.isPassthrough) {
            speechSyncState.value = SpeechSyncUiState.Failed(SpeechSyncFailure.PASSTHROUGH)
            return
        }
        val sidecar = when (val selection = activeSubtitleSelection()) {
            ActiveSubtitleSelection.None -> {
                speechSyncState.value = SpeechSyncUiState.Failed(SpeechSyncFailure.NO_SUBTITLE_SELECTED)
                return
            }
            ActiveSubtitleSelection.BuiltIn -> {
                speechSyncState.value = SpeechSyncUiState.Failed(SpeechSyncFailure.EMBEDDED_SUBTITLE)
                return
            }
            is ActiveSubtitleSelection.Sidecar -> selection.track
        }
        if (isBitmapSubtitle(sidecar)) {
            speechSyncState.value = SpeechSyncUiState.Failed(SpeechSyncFailure.LOAD_FAILED)
            return
        }
        val initialWindow = snapshot.window
        if (initialWindow == null || initialWindow.durationMillis < SPEECH_SYNC_MIN_AUDIO_MILLIS) {
            speechSyncState.value = SpeechSyncUiState.Failed(SpeechSyncFailure.NEEDS_MORE_SPEECH)
            return
        }
        speechSyncState.value = SpeechSyncUiState.Matching
        speechSyncJob = lifecycleScope.launch {
            val cues = if (cachedSidecarUrl == sidecar.url && subtitleCues.isNotEmpty()) {
                subtitleCues
            } else {
                val loaded = sidecarLoader.load(sidecar.url) ?: emptyList()
                cachedSidecarUrl = sidecar.url
                subtitleCues = loaded
                loaded
            }
            if (cues.isEmpty()) {
                speechSyncState.value = SpeechSyncUiState.Failed(SpeechSyncFailure.LOAD_FAILED)
                return@launch
            }
            val latestSnapshot = Media3EngineFactory.speechSyncSnapshot()
            if (latestSnapshot == null) {
                speechSyncState.value = SpeechSyncUiState.Failed(SpeechSyncFailure.MPV_ENGINE)
                return@launch
            }
            if (latestSnapshot.isPassthrough) {
                speechSyncState.value = SpeechSyncUiState.Failed(SpeechSyncFailure.PASSTHROUGH)
                return@launch
            }
            val window = latestSnapshot.window
            if (window == null || window.durationMillis < SPEECH_SYNC_MIN_AUDIO_MILLIS) {
                speechSyncState.value = SpeechSyncUiState.Failed(SpeechSyncFailure.NEEDS_MORE_SPEECH)
                return@launch
            }
            val result = withContext(Dispatchers.Default) {
                SubtitleSpeechSync.align(
                    window = window,
                    cues = cues,
                    currentDelayMillis = subtitleDelayState.value,
                )
            }
            when (result) {
                is SpeechSyncResult.Aligned -> {
                    val previous = subtitleDelayState.value
                    applySubtitleDelay(result.delayMillis, clearSpeechSyncState = false)
                    speechSyncState.value = SpeechSyncUiState.Applied(previous, result.delayMillis)
                }
                is SpeechSyncResult.AlreadyInSync -> {
                    speechSyncState.value = SpeechSyncUiState.AlreadyInSync
                }
                is SpeechSyncResult.Unmatched -> {
                    speechSyncState.value = SpeechSyncUiState.Failed(mapSpeechSyncUnmatched(result.reason))
                }
            }
        }
    }

    fun undoSpeechSync() {
        val applied = speechSyncState.value as? SpeechSyncUiState.Applied ?: return
        applySubtitleDelay(applied.previousDelayMillis)
    }

    /**
     * Applies subtitle timing to the active engine without restarting
     * playback (plan §4) and remembers it per profile/video/source.
     */
    fun applySubtitleDelay(delayMillis: Long, clearSpeechSyncState: Boolean = true) {
        if (clearSpeechSyncState) {
            speechSyncJob?.cancel()
            speechSyncState.value = SpeechSyncUiState.Idle
        }
        applySubtitleDelayToEngine(delayMillis)
        val playback = request ?: return
        subtitleDelaySaveJob?.cancel()
        subtitleDelaySaveJob = container.applicationScope.launch {
            delay(250)
            val userId = activePlaybackProfileId()
                ?: return@launch
            val fingerprint = playback.source.uri.substringBefore('?').hashCode().toString(16)
            val current = container.playbackPreferencesRepository.sourceSelection(
                userId,
                playback.mediaKey,
                fingerprint,
            ) ?: com.lamphaus.core.model.SourcePlaybackSelection(
                profileId = userId,
                mediaKey = playback.mediaKey,
                sourceFingerprint = fingerprint,
            )
            container.playbackPreferencesRepository.saveSourceSelection(
                current.copy(
                    subtitleDelayMillis = delayMillis,
                    updatedAtEpochMillis = System.currentTimeMillis(),
                ),
            )
        }
    }

    private fun applySubtitleDelayToEngine(delayMillis: Long) {
        subtitleDelayState.value = delayMillis
        controller?.sendCustomCommand(
            androidx.media3.session.SessionCommand(
                ACTION_SET_SUBTITLE_DELAY,
                android.os.Bundle().apply { putLong(EXTRA_DELAY_MILLIS, delayMillis) },
            ),
            android.os.Bundle.EMPTY,
        )
    }

    private fun restoreSourceTiming(playback: PlaybackRequest) {
        speechSyncJob?.cancel()
        speechSyncState.value = SpeechSyncUiState.Idle
        cachedSidecarUrl = null
        subtitleCues = emptyList()
        subtitleDelayState.value = 0L
        applySubtitleDelayToEngine(0L)
        lifecycleScope.launch {
            val profileId = activePlaybackProfileId()
                ?: return@launch
            val fingerprint = playback.source.uri.substringBefore('?').hashCode().toString(16)
            val selection = container.playbackPreferencesRepository.sourceSelection(
                profileId,
                playback.mediaKey,
                fingerprint,
            )
            applySubtitleDelayToEngine(selection?.subtitleDelayMillis ?: 0L)
        }
    }

    /**
     * Persists the subtitle style to the profile and re-applies it live: the
     * PlayerView via recomposition, the MPV engine via a session command.
     */
    private fun applySubtitleStyle(style: com.lamphaus.core.model.SubtitleStyle) {
        subtitleStyleState.value = style
        controller?.sendCustomCommand(
            androidx.media3.session.SessionCommand(
                ACTION_APPLY_SUBTITLE_STYLE,
                android.os.Bundle().apply {
                    putString(
                        EXTRA_STYLE_JSON,
                        JSON.encodeToString(
                            com.lamphaus.core.model.SubtitleStyle.serializer(),
                            style,
                        ),
                    )
                },
            ),
            android.os.Bundle.EMPTY,
        )
        subtitleStyleSaveJob?.cancel()
        subtitleStyleSaveJob = container.applicationScope.launch {
            delay(250)
            val userId = activePlaybackProfileId() ?: return@launch
            val current = container.playbackPreferencesRepository.profilePreferences(userId)
            container.playbackPreferencesRepository.saveProfilePreferences(
                userId,
                current.copy(subtitleStyle = style, updatedAtEpochMillis = System.currentTimeMillis()),
            )
        }
    }

    /**
     * Lifts MPV subtitles above the chrome (and restores them) without touching
     * the persisted style. Media3 lifts through the PlayerView in [PlaybackScreen].
     */
    private fun applySubtitleLift(liftFraction: Float) {
        controller?.sendCustomCommand(
            androidx.media3.session.SessionCommand(
                ACTION_APPLY_SUBTITLE_STYLE,
                android.os.Bundle().apply {
                    putString(
                        EXTRA_STYLE_JSON,
                        JSON.encodeToString(
                            com.lamphaus.core.model.SubtitleStyle.serializer(),
                            subtitleStyleState.value,
                        ),
                    )
                    putFloat(EXTRA_LIFT_FRACTION, liftFraction)
                },
            ),
            android.os.Bundle.EMPTY,
        )
    }

    /** Applies and remembers the delay for the current route (audio panel entry point). */
    fun updateAudioRouteDelay(millis: Long) {
        audioDelayState.value = millis
        Media3EngineFactory.audioDelayProcessor.delayMillis = millis
        val fingerprint = audioRouteFingerprint ?: return
        audioDelaySaveJob?.cancel()
        audioDelaySaveJob = container.applicationScope.launch {
            delay(250)
            container.playbackPreferencesRepository.saveAudioRouteSettings(
                com.lamphaus.core.model.AudioRouteSettings(
                    routeFingerprint = fingerprint,
                    audioDelayMillis = millis,
                    updatedAtEpochMillis = System.currentTimeMillis(),
                ),
            )
        }
    }

    /**
     * Persists the current playback position to Room and, for final saves,
     * to the cloud sync gateway. Runs on the application scope — NOT the
     * activity lifecycleScope — because when the player is dismissed,
     * onDestroy cancels lifecycleScope before a launched write can finish,
     * silently dropping the save.
     */
    private fun saveProgress(final: Boolean, naturalEnd: Boolean = false) {
        // Another player's item in the shared session is not ours to save.
        val sessionItemId = controller?.currentMediaItem?.mediaId
        if (sessionItemId != null && sessionItemId != request?.videoId) return
        val playback = request ?: run {
            Log.d(PROGRESS_LOG_TAG, "save skipped: no playback request")
            return
        }
        val current = controller ?: run {
            Log.d(PROGRESS_LOG_TAG, "save skipped: controller unavailable")
            return
        }
        val position = current.currentPosition.coerceAtLeast(0)
        val duration = current.duration.coerceAtLeast(0)
        if (duration <= 0 && !naturalEnd) {
            Log.d(PROGRESS_LOG_TAG, "save skipped: duration unknown ($duration)")
            return
        }
        // Periodic saves only fire when playback actually advanced, so a paused
        // or just-started player never produces redundant writes.
        if (!final && position - lastSavedPositionMillis < PROGRESS_SAVE_DELTA_MILLIS) return
        lastSavedPositionMillis = position
        val wallNow = SystemClock.elapsedRealtime()
        val watchedMillis = viewingAnchor
            ?.takeIf { it.videoId == playback.videoId }
            ?.let { anchor -> countedWatchMillis(anchor.positionMillis, position, wallNow - anchor.wallMillis) }
            ?: 0L
        viewingAnchor = ViewingAnchor(playback.videoId, position, wallNow)
        container.applicationScope.launch {
            val profileId = container.preferences.settings.first().activeProfileId ?: run {
                Log.d(PROGRESS_LOG_TAG, "save skipped: no active profile")
                return@launch
            }
            val completed = CompletionPolicy.isComplete(
                positionMillis = position,
                durationMillis = duration,
                naturalEnd = naturalEnd,
                endingSegments = segmentsState.value,
            )
            if (watchedMillis > 0) {
                container.viewingLogRepository.addWatchTime(profileId, playback.mediaKey, watchedMillis, System.currentTimeMillis())
            }
            val progress = container.libraryRepository.saveProgress(
                WatchProgress(
                    profileId = profileId,
                    mediaKey = playback.mediaKey,
                    videoId = playback.videoId,
                    positionMillis = position,
                    durationMillis = duration,
                    completed = completed,
                    updatedAtEpochMillis = System.currentTimeMillis(),
                    preview = playback.preview,
                    episodeLabel = playback.subtitle?.takeIf { it.isNotBlank() },
                ),
            )
            Log.d(
                PROGRESS_LOG_TAG,
                "saved locally media=${progress.mediaKey} position=${progress.positionMillis}ms " +
                    "duration=${progress.durationMillis}ms completed=${progress.completed}",
            )
            if (!final) return@launch
            // The home-screen widget shows where this playback stopped (MOB-WGT-01).
            com.lamphaus.app.widget.ContinueWatchingWidget.refresh(applicationContext)
            (container.accountGateway.state.value as? AccountState.SignedIn)?.let { signedIn ->
                container.cloudSyncGateway.saveProgress(signedIn.userId, progress)
                    .onSuccess { Log.d(PROGRESS_LOG_TAG, "synced to cloud user=${signedIn.userId}") }
                    .onFailure { error -> Log.w(PROGRESS_LOG_TAG, "cloud sync failed", error) }
            } ?: Log.d(PROGRESS_LOG_TAG, "cloud sync skipped: not signed in")
        }
    }

    private suspend fun activePlaybackProfileId(): String? =
        container.preferences.settings.first().activeProfileId
            ?: (container.accountGateway.state.value as? AccountState.SignedIn)?.userId

    companion object {
        private const val PROGRESS_LOG_TAG = "Lamphaus.Progress"
        private const val EXTRA_REQUEST = "playback_request"

        /** How often playback position is persisted while the player is open. */
        // Nuvio's cadence: each local save re-runs Continue Watching, which costs
    // a weak TV box frames mid-playback. Pause, stop, and the end save at once.
    private const val PROGRESS_SAVE_INTERVAL_MILLIS = 90_000L
        /** Minimum playback advance between periodic progress writes. */
        private const val PROGRESS_SAVE_DELTA_MILLIS = 5_000L
    private const val EXTERNAL_SEGMENTS_WAIT_MILLIS = 4_000L
    private const val EXTERNAL_SUBTITLE_LIMIT = 8
        private const val DISPLAY_TICK_INTERVAL_MILLIS = 500L
        private const val DISPLAY_STARTUP_TICK_MILLIS = 100L
        private const val DISPLAY_STARTUP_TIMEOUT_MILLIS = 12_000L
        private const val FIRST_FRAME_TIMEOUT_MILLIS = 5_000L
        private const val ACTION_SET_SUBTITLE_DELAY = "lamphaus.playback.SET_SUBTITLE_DELAY"
        private const val EXTRA_DELAY_MILLIS = "delay_millis"
        private const val ACTION_APPLY_SUBTITLE_STYLE = "lamphaus.playback.APPLY_SUBTITLE_STYLE"
        private const val ACTION_SELECT_ENGINE = "lamphaus.playback.SELECT_ENGINE"
        private const val ACTION_ENGINE_CHANGED = "lamphaus.playback.ENGINE_CHANGED"
        private const val EXTRA_ENGINE = "engine"
        private const val EXTRA_STYLE_JSON = "style_json"
        private const val EXTRA_LIFT_FRACTION = "lift_fraction"
        private val JSON = Json { ignoreUnknownKeys = true }

        fun intent(context: Context, request: PlaybackRequest): Intent =
            Intent(context, PlayerActivity::class.java).putExtra(EXTRA_REQUEST, JSON.encodeToString(request))
    }
}

/** Maps Media3's active decoder format to the HDR capability the output mode must retain. */
internal fun Format.playbackHdrType(): PlaybackHdrType? = when {
    sampleMimeType == MimeTypes.VIDEO_DOLBY_VISION -> PlaybackHdrType.DOLBY_VISION
    colorInfo?.colorTransfer == C.COLOR_TRANSFER_HLG -> PlaybackHdrType.HLG
    colorInfo?.colorTransfer == C.COLOR_TRANSFER_ST2084 -> PlaybackHdrType.HDR10
    else -> null
}

/** File name of the generated clip that only benchmark/test APKs carry (`AppContainer.benchmarkMediaUri`). */
internal const val BENCHMARK_CLIP_FILE_NAME = "benchmark.mp4"

/**
 * Production accepts only HTTPS. Debug builds also accept loopback HTTP, and
 * benchmark APKs accept exactly their own bundled clip ([benchmarkClipUri],
 * null in production) so profile and timing journeys reach real playback
 * (REL-04, QA-06).
 */
internal fun isAllowedPlaybackUri(value: String, debug: Boolean, benchmarkClipUri: String?): Boolean {
    if (value.startsWith("https://")) return true
    if (benchmarkClipUri != null && value == benchmarkClipUri) return true
    if (!debug) return false
    val uri = runCatching { URI(value) }.getOrNull() ?: return false
    return uri.scheme.equals("http", ignoreCase = true) && uri.host in setOf("localhost", "127.0.0.1", "10.0.2.2")
}

private data class ResolvedPlaybackProvider(
    val subscription: ProviderSubscription,
    val manifest: ProviderManifest?,
)

private fun Episode.episodeLabel(): String = listOfNotNull(
    season?.let { "S$it" },
    episode?.let { "E$it" },
    title.takeIf(String::isNotBlank),
).joinToString(" · ")

private fun String.inferMimeType(): String? = when {
    contains(".m3u8", ignoreCase = true) -> "application/x-mpegURL"
    contains(".mpd", ignoreCase = true) -> "application/dash+xml"
    contains(".ism", ignoreCase = true) -> "application/vnd.ms-sstr+xml"
    contains(".mkv", ignoreCase = true) -> "video/x-matroska"
    contains(".webm", ignoreCase = true) -> "video/webm"
    contains(".ts", ignoreCase = true) -> "video/mp2t"
    contains(".mp4", ignoreCase = true) -> "video/mp4"
    else -> null
}

/** Stable fingerprint of the current output route set (types + product names). */
private fun audioRouteFingerprint(audioManager: AudioManager): String {
    val routes = audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
        .sortedBy { it.type }
        .joinToString("|") { device -> "${device.type}:${device.productName}" }
    return java.security.MessageDigest.getInstance("SHA-256")
        .digest(routes.toByteArray())
        .joinToString("") { "%02x".format(it) }
        .take(16)
}

/** A playback position and the moment it was saved, for counting watch time. */
private data class ViewingAnchor(val videoId: String, val positionMillis: Long, val wallMillis: Long)
