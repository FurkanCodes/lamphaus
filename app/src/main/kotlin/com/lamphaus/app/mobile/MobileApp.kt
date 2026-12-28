package com.lamphaus.app.mobile

import com.lamphaus.core.model.WatchProgress
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SegmentedButton
import com.lamphaus.app.ui.opensDiscover
import com.lamphaus.app.ui.message
import com.lamphaus.app.ui.forYouSections
import com.lamphaus.app.ui.RefreshForYou
import com.lamphaus.app.ui.ForYouStatus
import com.lamphaus.app.ui.ForYouState
import com.lamphaus.core.model.Reaction
import com.lamphaus.app.ui.icons.LamphausIcons
import androidx.activity.compose.BackHandler
import android.app.Activity
import android.content.Intent
import android.speech.RecognizerIntent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.IconButton
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.annotation.StringRes
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.FastOutLinearInEasing
import androidx.compose.animation.core.LinearOutSlowInEasing
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Image
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn

import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.material3.TextButton
import androidx.compose.material3.windowsizeclass.WindowWidthSizeClass
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.withFrameNanos
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.lamphaus.app.ui.StreamBadgeMatcher
import com.lamphaus.app.ui.LamphausWordmark
import com.lamphaus.app.ui.LocalStreamBadges
import com.lamphaus.app.ui.LocalSourceFit
import com.lamphaus.app.ui.SourceFitAdvisor
import com.lamphaus.app.ui.isResumable
import com.lamphaus.app.ui.rememberReducedMotion
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import com.lamphaus.app.ui.ContentMenuAction
import com.lamphaus.app.ui.ContentMenuTarget

import androidx.compose.ui.unit.Dp
import com.lamphaus.app.ui.ArtworkResolver
import com.lamphaus.app.ui.LocalArtworkResolver
import com.lamphaus.app.ui.AppUiState
import com.lamphaus.app.ui.AppViewModel
import com.lamphaus.app.ui.CatalogSection
import com.lamphaus.app.ui.uniqueItems
import com.lamphaus.app.ui.searchQueryOrNull
import com.lamphaus.core.data.cloud.AccountState
import com.lamphaus.core.data.perf.PerfTrace
import com.lamphaus.core.model.MediaPreview
import com.lamphaus.core.model.MediaType
import com.lamphaus.core.model.PlaybackRequest
import com.lamphaus.app.R

internal enum class MobileDestination(
    @StringRes val labelRes: Int,
    val selectedIcon: ImageVector,
    val icon: ImageVector,
) {
    HOME(R.string.home, LamphausIcons.HomeSolid, LamphausIcons.Home),
    DISCOVER(R.string.discover, LamphausIcons.CompassSolid, LamphausIcons.Compass),
    LIBRARY(R.string.library, LamphausIcons.RectangleStackSolid, LamphausIcons.RectangleStack),
    SEARCH(R.string.search, LamphausIcons.MagnifyingGlassSolid, LamphausIcons.MagnifyingGlass),
}

/** Rows with content required before the signed-in home is revealed. */
private const val STARTUP_READY_ROWS = 2

/** Hard cap so slow or failed home loads still reveal the app. */
private const val STARTUP_MAX_WAIT_MILLIS = 8_000L

/** Bound for the readiness wait so a missing frame clock still reveals. */
private const val STARTUP_FRAME_WAIT_MILLIS = 1_000L
@Composable
fun MobileApp(
    viewModel: AppViewModel,
    widthSizeClass: WindowWidthSizeClass,
    onGoogleSignIn: () -> Unit,
    onEmailLink: (String) -> Unit,
    onPlay: (PlaybackRequest) -> Unit,
    onExternalPlay: (String) -> Unit,
    updateViewModel: com.lamphaus.app.update.UpdateViewModel? = null,
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    LamphausMobileTheme {
        val artworkResolver = remember(state.artworkOverrides) {
            ArtworkResolver(state.artworkOverrides.associateBy { it.mediaKey })
        }
        val streamBadges = remember(state.streamBadges) { StreamBadgeMatcher(state.streamBadges) }
        CompositionLocalProvider(
            LocalArtworkResolver provides artworkResolver,
            LocalStreamBadges provides streamBadges,
            LocalSourceFit provides remember(state.playbackCapabilities, state.devicePlaybackConfig) {
                SourceFitAdvisor(state.playbackCapabilities.takeIf { state.sourceFit }, state.devicePlaybackConfig)
            },
        ) {
        val snackbar = remember { SnackbarHostState() }
        val undoLabel = stringResource(R.string.undo)
        LaunchedEffect(state.message) {
            state.message?.let {
                val action = state.messageAction
                val result = snackbar.showSnackbar(it, actionLabel = action?.let { undoLabel })
                if (action != null && result == SnackbarResult.ActionPerformed) viewModel.performMessageAction(action)
                viewModel.dismissMessage()
            }
        }
        LaunchedEffect(state.playbackRequest) {
            state.playbackRequest?.let {
                onPlay(it)
                viewModel.playbackLaunchHandled()
            }
        }
        LaunchedEffect(state.externalPlaybackUrl) {
            state.externalPlaybackUrl?.let {
                onExternalPlay(it)
                viewModel.playbackLaunchHandled()
            }
        }
        LaunchedEffect(state.configurationUrl) {
            state.configurationUrl?.let {
                onExternalPlay(it)
                viewModel.configurationLaunchHandled()
            }
        }
        // Cold-start gate: the branded loading surface is the only thing
        // rendered until authentication resolves and, for returning users,
        // Home is meaningfully ready. The handoff happens exactly once and
        // never regresses (SHR-PROD-04, SHR-ARC-05/06/09).
        val reducedMotion = rememberReducedMotion()
        val readyRows = state.sections.count { section -> section.items.isNotEmpty() }
        val settledWithoutContent = homeStartupSettledWithoutContent(state)
        val startupGate = remember {
            MobileStartupGate(initiallyResident = readyRows >= STARTUP_READY_ROWS)
        }
        LaunchedEffect(state.account) {
            startupGate.onAccountChanged(state.account)
        }
        LaunchedEffect(readyRows, settledWithoutContent, startupGate.awaitingContent) {
            startupGate.onHomeContent(readyRows, settledWithoutContent)
        }
        LaunchedEffect(startupGate.contentReady) {
            if (startupGate.contentReady) {
                if (!startupGate.initiallyResident) {
                    // Readiness-driven: reveal after the first composed frame
                    // carrying content (bounded), not a fixed warm-up delay.
                    // Content already resident in a warm process skips the wait.
                    withTimeoutOrNull(STARTUP_FRAME_WAIT_MILLIS) {
                        withFrameNanos { }
                    }
                }
                startupGate.onWarmUpElapsed()
            }
        }
        LaunchedEffect(startupGate.awaitingContent) {
            if (startupGate.awaitingContent) {
                delay(STARTUP_MAX_WAIT_MILLIS)
                startupGate.onContentTimeout()
            }
        }
        // Usable-content signal for startup metrics: satisfied by genuinely
        // usable Home/sign-in content, never the splash (plan §7). The
        // bounded-wait timeout reports a distinct degraded result so a slow
        // start is never counted as usable content (PERF-02).
        LaunchedEffect(Unit) {
            PerfTrace.beginStartupSpan()
        }
        LaunchedEffect(startupGate.phase) {
            if (startupGate.phase == MobileStartupPhase.Startup) return@LaunchedEffect
            PerfTrace.mark(
                when {
                    startupGate.degradedReadiness -> PerfTrace.STARTUP_DEGRADED
                    startupGate.contentReady -> PerfTrace.STARTUP_USABLE_CONTENT
                    else -> PerfTrace.STARTUP_SETTLED
                },
            )
            PerfTrace.endStartupSpan()
        }
        androidx.activity.compose.ReportDrawnWhen {
            startupGate.phase != MobileStartupPhase.Startup
        }
        Surface(
            modifier = Modifier.fillMaxSize(),
            color = MaterialTheme.colorScheme.background,
            contentColor = MaterialTheme.colorScheme.onBackground,
        ) {
            Box(Modifier.fillMaxSize()) {
                MobileStartupSurface(
                    phase = startupGate.phase,
                    reducedMotion = reducedMotion,
                    signIn = {
                        MobileSignInScreen(
                            cloudConfigured = com.lamphaus.app.BuildConfig.CLOUD_CONFIGURED,
                            onGoogleSignIn = onGoogleSignIn,
                            onEmailLink = onEmailLink,
                            onDevelopmentSession = viewModel::openDevelopmentSession,
                            onCheckUpdates = updateViewModel?.let { uvm -> { uvm.checkManual() } },
                        )
                    },
                    signedIn = { MobileSignedInApp(state, viewModel, widthSizeClass, updateViewModel) },
                )
                SnackbarHost(snackbar, Modifier.align(Alignment.BottomCenter))
                MobileContentMenuSheet(
                    menu = state.contentMenu,
                    inLibrary = state.contentMenu.target?.let { target ->
                        state.library.any { it.mediaKey == target.media.stableKey }
                    } == true,
                    onDismiss = viewModel::dismissContentMenu,
                    onAction = viewModel::onContentMenuAction,
                )
                // In-app update prompts (plan §4). Deferred while another modal
                // owns the screen; never steals focus from an ongoing task.
                if (updateViewModel != null && com.lamphaus.app.update.UpdateCoordinator.enabled()) {
                    val updateState by updateViewModel.state.collectAsStateWithLifecycle()
                    com.lamphaus.app.update.MobileUpdateHost(
                        updateViewModel = updateViewModel,
                        updateState = updateState,
                        widthSizeClass = widthSizeClass,
                        modalOpen = state.contentMenu.target != null,
                    )
                }
            }
        }
        }
    }
}

@Composable
internal fun LoadingScreen() {
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Image(
                painter = painterResource(R.drawable.ic_lamphaus_foreground),
                contentDescription = null,
                modifier = Modifier.size(56.dp),
            )
            LamphausWordmark(
                fontSize = MaterialTheme.typography.titleLarge.fontSize,
                color = MaterialTheme.colorScheme.onBackground,
            )
            LinearProgressIndicator(
                modifier = Modifier
                    .width(160.dp)
                    .height(2.dp)
                    .clip(RoundedCornerShape(50)),
            )
            Text(
                text = stringResource(R.string.loading_library),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodyMedium,
            )
        }
    }
}

/** Cold-start rendering phases for the mobile host. */
internal enum class MobileStartupPhase { Startup, SignedOut, SignedIn }

/** The page a crash report names (SHR-PROD-18), in the order the pages stack on each other. */
internal fun mobileScreen(
    destination: MobileDestination,
    settingsOpen: Boolean,
    detailOpen: Boolean,
    personOpen: Boolean,
): com.lamphaus.app.diagnostics.AppScreen = when {
    personOpen -> com.lamphaus.app.diagnostics.AppScreen.PERSON
    detailOpen -> com.lamphaus.app.diagnostics.AppScreen.DETAILS
    settingsOpen -> com.lamphaus.app.diagnostics.AppScreen.SETTINGS
    else -> when (destination) {
        MobileDestination.HOME -> com.lamphaus.app.diagnostics.AppScreen.HOME
        MobileDestination.DISCOVER -> com.lamphaus.app.diagnostics.AppScreen.DISCOVER
        MobileDestination.LIBRARY -> com.lamphaus.app.diagnostics.AppScreen.LIBRARY
        MobileDestination.SEARCH -> com.lamphaus.app.diagnostics.AppScreen.SEARCH
    }
}

/**
 * One-shot cold-start gate (SHR-ARC-05/06/09). Holds the branded loading
 * surface above the entire application until Home is meaningfully ready for
 * a returning signed-in user, ends startup immediately when authentication
 * resolves signed-out, and hands off exactly once: later transient
 * AccountState.Loading emissions can never regress the UI to startup.
 *
 * The policy is snapshot state with no side effects or timing of its own, so
 * it is unit testable on the JVM (SHR-ARC-15); the composable owns delays.
 */
internal class MobileStartupGate(initiallyResident: Boolean) {

    /** Rendering phase; [MobileStartupPhase.Startup] shows only LoadingScreen. */
    var phase by mutableStateOf(MobileStartupPhase.Startup)
        private set

    /** True once a signed-in account resolved and content is awaited. */
    var awaitingContent by mutableStateOf(false)
        private set

    /** True once enough rows hold content; the warm-up effect follows. */
    var contentReady by mutableStateOf(false)
        private set

    /**
     * True when the bounded startup wait expired before content was usable.
     * Startup metrics must treat this as a distinct degraded-readiness result
     * instead of counting the timeout as usable content (PERF-02).
     */
    var degradedReadiness by mutableStateOf(false)
        private set

    /**
     * True when meaningful content predated startup (warm process): the
     * artwork warm-up is skipped and the handoff is immediate.
     */
    val initiallyResident: Boolean = initiallyResident

    /**
     * Authentication resolution. Idempotent per state; a completed startup
     * never regresses to [MobileStartupPhase.Startup] on transient Loading.
     */
    fun onAccountChanged(account: AccountState) {
        if (phase != MobileStartupPhase.Startup) {
            when (account) {
                is AccountState.SignedIn -> phase = MobileStartupPhase.SignedIn
                AccountState.SignedOut -> phase = MobileStartupPhase.SignedOut
                AccountState.Loading -> Unit // keep the current phase
            }
            return
        }
        when (account) {
            AccountState.Loading -> Unit // authentication still unresolved
            AccountState.SignedOut -> phase = MobileStartupPhase.SignedOut
            is AccountState.SignedIn -> awaitingContent = true
        }
    }

    /** Home content observation while the signed-in gate is holding. */
    fun onHomeContent(readyRows: Int, settledWithoutContent: Boolean) {
        if (phase != MobileStartupPhase.Startup || !awaitingContent) return
        if (readyRows >= STARTUP_READY_ROWS) contentReady = true
        // An actionable empty/error Home is a valid readiness outcome.
        if (settledWithoutContent) complete()
    }

    /** Artwork warm-up finished after content readiness. */
    fun onWarmUpElapsed() {
        if (phase != MobileStartupPhase.Startup || !contentReady) return
        complete()
    }

    /** Content timeout measured from signed-in resolution. */
    fun onContentTimeout() {
        if (phase != MobileStartupPhase.Startup || !awaitingContent) return
        // Bounded wait expired: distinct degraded result, never counted as
        // usable content by startup metrics (PERF-02).
        degradedReadiness = true
        complete()
    }

    private fun complete() {
        phase = MobileStartupPhase.SignedIn
    }
}

/**
 * Terminal states of Home's initial pipeline that carry no usable rows: an
 * empty provider set with nothing left to load, a failed initial window, or
 * every resolved section having failed its initial load. Startup reveals the
 * app in each case so recovery stays local (SHR-PROD-04).
 */
internal fun homeStartupSettledWithoutContent(state: AppUiState): Boolean {
    if (
        state.initialContentLoading ||
        state.homeCatalogBatch.loadingMore ||
        state.sections.any(CatalogSection::initialLoading)
    ) {
        return false
    }
    if (state.sections.any { section -> section.items.isNotEmpty() }) return false
    val terminalEmpty = state.providers.isEmpty() &&
        state.sections.isEmpty() &&
        !state.homeCatalogBatch.loadMoreFailed &&
        !state.homeCatalogBatch.hasMore
    val initialWindowFailed = state.homeCatalogBatch.loadMoreFailed
    val allSectionsFailed = state.sections.isNotEmpty() &&
        state.sections.all { section ->
            !section.initialLoading && section.errorMessage != null
        }
    return terminalEmpty || initialWindowFailed || allSectionsFailed
}

/**
 * Root phase surface: only the branded loading screen during startup, then a
 * single fade into the sign-in or signed-in app. Normal motion keeps the
 * existing account-switch fade timing (MOB-MOT-02); reduced motion makes the
 * handoff instant (MOB-MOT-03).
 */
@Composable
internal fun MobileStartupSurface(
    phase: MobileStartupPhase,
    reducedMotion: Boolean,
    signIn: @Composable () -> Unit,
    signedIn: @Composable () -> Unit,
) {
    AnimatedContent(
        targetState = phase,
        transitionSpec = {
            if (reducedMotion) {
                fadeIn(tween(0)) togetherWith fadeOut(tween(0))
            } else {
                fadeIn(tween(180)) togetherWith fadeOut(tween(140))
            }
        },
        label = "startup",
    ) { target ->
        when (target) {
            MobileStartupPhase.Startup -> LoadingScreen()
            MobileStartupPhase.SignedOut -> signIn()
            MobileStartupPhase.SignedIn -> signedIn()
        }
    }
}

@Composable
internal fun MobileSignInScreen(
    cloudConfigured: Boolean,
    onGoogleSignIn: () -> Unit,
    onEmailLink: (String) -> Unit,
    onDevelopmentSession: () -> Unit,
    onCheckUpdates: (() -> Unit)? = null,
) {
    var email by rememberSaveable { mutableStateOf("") }
    Column(
        modifier = Modifier.fillMaxSize().imePadding().padding(horizontal = 24.dp, vertical = 48.dp),
        verticalArrangement = Arrangement.Center,
    ) {
        Text(stringResource(R.string.app_name), style = MaterialTheme.typography.displaySmall)
        Spacer(Modifier.height(12.dp))
        Text(
            stringResource(R.string.sign_in_tagline),
            style = MaterialTheme.typography.bodyLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(32.dp))
        Button(onClick = onGoogleSignIn, modifier = Modifier.fillMaxWidth().height(52.dp)) {
            Text(stringResource(R.string.continue_with_google))
        }
        Spacer(Modifier.height(20.dp))
        OutlinedTextField(
            value = email,
            onValueChange = { email = it },
            label = { Text(stringResource(R.string.email_address)) },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        Spacer(Modifier.height(12.dp))
        OutlinedButton(
            onClick = { onEmailLink(email) },
            enabled = '@' in email,
            modifier = Modifier.fillMaxWidth().height(52.dp),
        ) {
            Text(stringResource(R.string.email_sign_in_link))
        }
        if (!cloudConfigured) {
            Spacer(Modifier.height(28.dp))
            Text(
                stringResource(R.string.cloud_not_configured),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            TextButton(onClick = onDevelopmentSession) { Text(stringResource(R.string.open_development_session)) }
        }
        // Updates work signed out without backend auth (plan §4).
        if (onCheckUpdates != null && com.lamphaus.app.update.UpdateCoordinator.enabled()) {
            Spacer(Modifier.height(12.dp))
            TextButton(onClick = onCheckUpdates, modifier = Modifier.height(48.dp)) {
                Text(stringResource(R.string.update_check))
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun MobileSignedInApp(
    state: AppUiState,
    viewModel: AppViewModel,
    widthSizeClass: WindowWidthSizeClass,
    updateViewModel: com.lamphaus.app.update.UpdateViewModel? = null,
) {
    var destination by rememberSaveable { mutableStateOf(MobileDestination.HOME) }
    var settingsOpen by rememberSaveable { mutableStateOf(false) }
    com.lamphaus.app.diagnostics.ReportScreen(
        mobileScreen(destination, settingsOpen, detailOpen = state.selectedDetail != null, personOpen = state.personPage?.showingTitle == false),
    )
    var pendingMediaFocusKey by rememberSaveable { mutableStateOf<String?>(null) }
    val destinationStates = rememberSaveableStateHolder()
    val openMedia: (MediaPreview, String) -> Unit = { media, focusKey ->
        pendingMediaFocusKey = focusKey
        viewModel.loadDetail(media)
    }
    val watchedEpisodeIds = remember(state.progress) {
        state.progress.asSequence()
            .filter { it.completed }
            .map { it.videoId }
            .toSet()
    }

    val completedMovieKeys = remember(state.progress) {
        state.progress.asSequence()
            .filter { it.completed }
            .map { it.mediaKey }
            .toSet()
    }

    when {
        state.sourcePicker != null -> {
            BackHandler { viewModel.closeSourcePicker() }
            MobileSourcePickerScreen(
                picker = state.sourcePicker,
                widthSizeClass = widthSizeClass,
                onBack = viewModel::closeSourcePicker,
                onProvider = viewModel::selectSourceProvider,
                onSource = viewModel::playSource,
            )
        }
        state.artworkEditor != null -> {
            BackHandler { viewModel.closeArtworkEditor() }
            MobileArtworkEditorScreen(
                editor = state.artworkEditor,
                onBack = viewModel::closeArtworkEditor,
                onPosterSelected = viewModel::selectArtworkPoster,
                onBackdropSelected = viewModel::selectArtworkBackdrop,
                onLogoSelected = viewModel::selectArtworkLogo,
                onProviderSelected = viewModel::selectArtworkProvider,
                onSave = viewModel::saveArtworkSelection,
            )
        }
        state.personPage != null && !state.personPage.showingTitle -> {
            BackHandler { viewModel.closePerson() }
            MobilePersonScreen(
                page = state.personPage,
                onBack = viewModel::closePerson,
                onRetry = viewModel::retryPerson,
                onMedia = viewModel::openPersonTitle,
                progress = state.progress,
                inLibrary = { media -> state.library.any { it.mediaKey == media.stableKey } },
            )
        }
        state.selectedDetail == null && settingsOpen -> {
            BackHandler { settingsOpen = false }
            MobileSettingsScreen(state, viewModel, onBack = { settingsOpen = false }, updateViewModel = updateViewModel)
        }
        else -> {
            // A title opened from a person page goes back to that page (MOB-NAV-10).
            val backFromDetail = if (state.personPage?.showingTitle == true) viewModel::returnToPerson else viewModel::clearDetail
            // The page being left keeps drawing its own title while it fades.
            val shownDetails = remember { DetailSnapshots() }
            state.selectedDetail?.let(shownDetails::keep)
            MediaDetailTransition(
                detailKey = state.selectedDetail?.preview?.stableKey,
                reducedMotion = rememberReducedMotion(),
                predictiveBack = state.personPage?.showingTitle != true,
                onBack = backFromDetail,
            ) { key ->
                val detail = key?.let(shownDetails::get)
                if (detail != null) {
                    val detailProgress = state.progress.lastOrNull {
                        it.mediaKey == detail.preview.stableKey && it.isResumable()
                    }
                    val detailInLibrary = state.library.any { it.mediaKey == detail.preview.stableKey }
                    val alertsDeniedMessage = stringResource(R.string.new_episodes_permission_denied)
                    val enableNewEpisodes = rememberEnableNewEpisodeAlerts { granted ->
                        viewModel.setNewEpisodeAlerts(granted)
                        if (!granted) viewModel.reportMessage(alertsDeniedMessage)
                    }
                    // Asked once, on a followed series, after the benefit is clear (SHR-PROD-16).
                    val newEpisodePrompt = detailInLibrary &&
                        detail.preview.type == MediaType.SERIES &&
                        !state.engagement.newEpisodeAlerts &&
                        !state.engagement.newEpisodePromptAnswered
                    // Keeps the page's scroll while a person page covers it (MOB-NAV-10).
                    destinationStates.SaveableStateProvider("detail:${detail.preview.stableKey}") {
                        MobileDetailScreen(
                            detail = detail,
                            enrichment = state.detailEnrichment.takeIf { detail.preview.stableKey == state.selectedDetail?.preview?.stableKey },
                            inLibrary = detailInLibrary,
                            watchedEpisodeIds = watchedEpisodeIds,
                            spoilerProtection = state.spoilerProtection,
                            onBack = backFromDetail,
                            resumeProgress = detailProgress,
                            onPlay = { episode -> viewModel.openSources(detail.preview, episode) },
                            onLibrary = {
                                val preview = detail.preview
                                if (detailInLibrary) viewModel.removeFromLibrary(preview.stableKey) else viewModel.addToLibrary(preview)
                            },
                            onEditArtwork = { viewModel.openArtworkEditor(detail.preview) },
                            onOpenMedia = viewModel::loadDetail,
                            progress = state.progress,
                            onOpenMenu = viewModel::openContentMenu,
                            recapEnabled = state.seriesRecap,
                            seasonTimeLeftEnabled = state.fitsTonight,
                            // Unset means on for phones and tablets.
                            trailersEnabled = state.trailers != false,
                            resolveTrailer = viewModel::trailerSource,
                            // People come from the viewer's own TMDB key; without it the cast stays plain text.
                            onOpenPerson = if (viewModel.personPagesAvailable && state.tmdbKeyInAccount) {
                                viewModel::openPerson
                            } else {
                                null
                            },
                            newEpisodePrompt = newEpisodePrompt,
                            onEnableNewEpisodes = enableNewEpisodes,
                            onDismissNewEpisodes = viewModel::dismissNewEpisodePrompt,
                            reaction = state.reactionTo(detail.preview),
                            onReact = { reaction: Reaction -> viewModel.react(detail.preview, reaction); Unit }
                                .takeIf { state.canReact && detail.preview.type == MediaType.MOVIE },
                        )
                    }
                } else {
                    val compact = widthSizeClass == WindowWidthSizeClass.Compact
                    val content: @Composable () -> Unit = {
                        Box(Modifier.fillMaxSize()) {
                            AnimatedContent(
                                targetState = destination,
                                transitionSpec = {
                                    (fadeIn(tween(220, delayMillis = 90, easing = LinearOutSlowInEasing)) + scaleIn(
                                        initialScale = 0.92f,
                                        animationSpec = tween(220, delayMillis = 90, easing = LinearOutSlowInEasing),
                                    )) togetherWith fadeOut(tween(90, easing = FastOutLinearInEasing))
                                },
                                label = "destination",
                            ) { tab ->
                                destinationStates.SaveableStateProvider(tab.name) {
                                    when (tab) {
                                    MobileDestination.HOME -> {
                                        RefreshForYou(state.forYou.status) { viewModel.refreshForYou() }
                                        MobileHomeScreen(
                                        state = state,
                                        onMedia = openMedia,
                                        onAddSource = { settingsOpen = true },
                                        onLoadMore = viewModel::loadMoreCatalog,
                                        onRetry = viewModel::retryCatalogPage,
                                        onPlay = { media ->
                                            // A series plays an episode: its page picks the
                                            // one to resume or the next up (SHR-PROD-02).
                                            if (media.type == MediaType.SERIES) viewModel.loadDetail(media) else viewModel.openSources(media, null)
                                        },
                                        onLoadMoreHome = viewModel::loadMoreHomeCatalogSections,
                                        onRetryHome = viewModel::retryHomeCatalogSections,
                                        restoreMediaKey = pendingMediaFocusKey,
                                        onFocusRestored = { pendingMediaFocusKey = null },
                                        inLibrary = { media -> state.library.any { it.mediaKey == media.stableKey } },
                                        onToggleLibrary = viewModel::addToLibrary,
                                        onMenuAction = viewModel::onContentMenuAction,
                                        onOpenMenu = viewModel::openContentMenu,
                                        )
                                    }

                                    MobileDestination.DISCOVER -> DiscoverScreen(
                                        state = state,
                                        onRefreshForYou = { force -> viewModel.refreshForYou(force) },
                                        onMedia = openMedia,
                                        restoreMediaKey = pendingMediaFocusKey,
                                        onFocusRestored = { pendingMediaFocusKey = null },
                                        onOpenMenu = viewModel::openContentMenu,
                                        onMenuAction = viewModel::onContentMenuAction,
                                    )
                                    MobileDestination.LIBRARY -> LibraryScreen(
                                        state = state,
                                        onMedia = openMedia,
                                        onDismissRecap = viewModel::dismissRecap,
                                        restoreMediaKey = pendingMediaFocusKey,
                                        onFocusRestored = { pendingMediaFocusKey = null },
                                        onOpenMenu = viewModel::openContentMenu,
                                        onMenuAction = viewModel::onContentMenuAction,
                                    )
                                    MobileDestination.SEARCH -> SearchScreen(
                                        state = state,
                                        onSearch = viewModel::searchContent,
                                        history = state.searchHistory,
                                        onRecordSearch = viewModel::recordSearch,
                                        onForgetSearch = viewModel::forgetSearch,
                                        onClearHistory = viewModel::clearSearchHistory,
                                        onBrowseType = viewModel::selectBrowseType,
                                        onBrowseCatalog = viewModel::selectBrowseCatalog,
                                        onBrowseGenre = viewModel::selectBrowseGenre,
                                        onLoadMore = viewModel::loadMoreBrowse,
                                        onRetry = viewModel::retryBrowse,
                                        onCatalogLoadMore = viewModel::loadMoreCatalog,
                                        onCatalogRetry = viewModel::retryCatalogPage,
                                        onMedia = openMedia,
                                        restoreMediaKey = pendingMediaFocusKey,
                                        onFocusRestored = { pendingMediaFocusKey = null },
                                        onOpenMenu = viewModel::openContentMenu,
                                        onMenuAction = viewModel::onContentMenuAction,
                                    )
                                }
                                }
                                }
                                if (state.refreshing) LinearProgressIndicator(Modifier.fillMaxWidth().align(Alignment.TopCenter).statusBarsPadding())
                            }
                    }
                    if (compact) {
                        Box(Modifier.fillMaxSize()) {
                            content()
                            MobileNavBar(
                                destination = destination,
                                onProfile = { settingsOpen = true },
                                onSelect = { destination = it },
                                modifier = Modifier.align(Alignment.BottomCenter),
                            )
                        }
                    } else {
                        Row(Modifier.fillMaxSize()) {
                            NavigationRail {
                                Spacer(Modifier.height(24.dp))
                                MobileDestination.entries.forEach { item ->
                                    NavigationRailItem(
                                        selected = destination == item,
                                        onClick = { destination = item },
                                        icon = { Icon(if (destination == item) item.selectedIcon else item.icon, null) },
                                    label = { Text(stringResource(item.labelRes)) },
                                    )
                                }
                                NavigationRailItem(
                                    selected = false,
                                    onClick = { settingsOpen = true },
                                    icon = { Icon(LamphausIcons.User, null) },
                                    label = { Text(stringResource(R.string.profile)) },
                                )
                            }
                            Box(Modifier.weight(1f)) { content() }
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun MobileNavBar(
    destination: MobileDestination,
    onProfile: () -> Unit,
    onSelect: (MobileDestination) -> Unit,
    modifier: Modifier = Modifier,
) {
    NavigationBar(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp)
            .padding(bottom = 8.dp)
            .clip(RoundedCornerShape(20.dp))
            .border(1.dp, MobileTokens.hairline, RoundedCornerShape(20.dp)),
        containerColor = MobileTokens.surface.copy(alpha = 0.94f),
        contentColor = MaterialTheme.colorScheme.onSurface,
        tonalElevation = 0.dp,
        windowInsets = WindowInsets(0, 0, 0, 0),
    ) {
        MobileDestination.entries.forEach { item ->
            NavigationBarItem(
                selected = destination == item,
                onClick = { onSelect(item) },
                icon = { MobileNavIcon(item, destination == item) },
                label = { Text(stringResource(item.labelRes), style = MaterialTheme.typography.labelSmall) },
                colors = NavigationBarItemDefaults.colors(
                    selectedIconColor = MaterialTheme.colorScheme.primary,
                    selectedTextColor = MaterialTheme.colorScheme.primary,
                    indicatorColor = Color.Transparent,
                    unselectedIconColor = MaterialTheme.colorScheme.onSurfaceVariant,
                    unselectedTextColor = MaterialTheme.colorScheme.onSurfaceVariant,
                ),
            )
        }
        NavigationBarItem(
            selected = false,
            onClick = onProfile,
            icon = { Icon(LamphausIcons.User, contentDescription = null) },
            label = { Text(stringResource(R.string.profile), style = MaterialTheme.typography.labelSmall) },
            colors = NavigationBarItemDefaults.colors(
                unselectedIconColor = MaterialTheme.colorScheme.onSurfaceVariant,
                unselectedTextColor = MaterialTheme.colorScheme.onSurfaceVariant,
            ),
        )
    }
}

@Composable
private fun MobileNavIcon(item: MobileDestination, selected: Boolean) {
    AnimatedContent(
        targetState = selected,
        transitionSpec = {
            (fadeIn(tween(140, delayMillis = 40)) + scaleIn(
                initialScale = 0.72f,
                animationSpec = spring(dampingRatio = 0.75f, stiffness = 500f),
            )) togetherWith fadeOut(tween(80))
        },
        label = "navIcon",
    ) { isSelected ->
        Icon(if (isSelected) item.selectedIcon else item.icon, contentDescription = null)
    }
}

@Composable
internal fun MobileScreenHeader(title: String) {
    Text(
        title,
        style = MaterialTheme.typography.displayLarge.copy(fontSize = 34.sp),
        modifier = Modifier
            .fillMaxWidth()
            .statusBarsPadding()
            .padding(top = 12.dp)
            .padding(horizontal = 16.dp),
    )
}

@Composable
internal fun navBarClearancePadding(): Dp =
    WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding() + 88.dp

@Composable
@OptIn(ExperimentalMaterial3Api::class)
internal fun MobileFilterChip(
    selected: Boolean,
    onClick: () -> Unit,
    label: @Composable () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    leadingIcon: (@Composable () -> Unit)? = null,
) {
    FilterChip(
        selected = selected,
        onClick = onClick,
        label = label,
        modifier = modifier,
        enabled = enabled,
        leadingIcon = leadingIcon,
        shape = RoundedCornerShape(20.dp),
        colors = FilterChipDefaults.filterChipColors(
            containerColor = MobileTokens.surfaceRaised,
            labelColor = MobileTokens.textMuted,
            selectedContainerColor = MobileTokens.accent.copy(alpha = 0.18f),
            selectedLabelColor = MobileTokens.accent,
        ),
    )
}

/** Two views of Discover: suggestions made for the viewer (SHR-PROD-20), and everything the add-ons list. */
@Composable
internal fun DiscoverScreen(
    state: AppUiState,
    onRefreshForYou: (force: Boolean) -> Unit,
    onMedia: (MediaPreview, String) -> Unit,
    restoreMediaKey: String?,
    onFocusRestored: () -> Unit,
    onOpenMenu: (ContentMenuTarget) -> Unit,
    onMenuAction: (ContentMenuTarget, ContentMenuAction) -> Unit,
) {
    RefreshForYou(state.forYou.status) { onRefreshForYou(false) }
    val offered = state.forYou.status != ForYouStatus.UNAVAILABLE
    // Decided once, so an answer arriving later never swaps the page under the viewer.
    var forYouSelected by rememberSaveable { mutableStateOf(state.forYou.opensDiscover) }
    val progressByVideo = remember(state.progress) { state.progress.associateBy { it.videoId } }
    val completedVideoIds = remember(state.progress) { state.progress.filter { it.completed }.mapTo(mutableSetOf()) { it.videoId } }
    val inLibrary = { media: MediaPreview -> state.library.any { it.mediaKey == media.stableKey } }
    Column(Modifier.fillMaxSize()) {
        MobileScreenHeader(stringResource(R.string.discover))
        if (offered) {
            SingleChoiceSegmentedButtonRow(
                Modifier.padding(horizontal = 16.dp, vertical = 8.dp).widthIn(max = 480.dp).fillMaxWidth(),
            ) {
                listOf(true to R.string.for_you, false to R.string.for_you_browse).forEachIndexed { index, (forYou, label) ->
                    SegmentedButton(
                        selected = forYouSelected == forYou,
                        onClick = { forYouSelected = forYou },
                        shape = SegmentedButtonDefaults.itemShape(index = index, count = 2),
                    ) { Text(stringResource(label)) }
                }
            }
        }
        Box(Modifier.weight(1f)) {
            if (offered && forYouSelected) {
                ForYouList(
                    forYou = state.forYou,
                    onRetry = { onRefreshForYou(true) },
                    onMedia = onMedia,
                    restoreMediaKey = restoreMediaKey,
                    onFocusRestored = onFocusRestored,
                    progressByVideo = progressByVideo,
                    completedVideoIds = completedVideoIds,
                    inLibrary = inLibrary,
                    onOpenMenu = onOpenMenu,
                    onMenuAction = onMenuAction,
                )
            } else {
                MediaGrid(
                    media = state.allMedia,
                    onMedia = onMedia,
                    focusContainerKey = "discover:grid",
                    restoreMediaKey = restoreMediaKey,
                    onFocusRestored = onFocusRestored,
                    progressByVideo = progressByVideo,
                    completedVideoIds = completedVideoIds,
                    inLibrary = inLibrary,
                    onOpenMenu = onOpenMenu,
                    onMenuAction = onMenuAction,
                )
            }
        }
    }
}

@Composable
private fun ForYouList(
    forYou: ForYouState,
    onRetry: () -> Unit,
    onMedia: (MediaPreview, String) -> Unit,
    restoreMediaKey: String?,
    onFocusRestored: () -> Unit,
    progressByVideo: Map<String, WatchProgress>,
    completedVideoIds: Set<String>,
    inLibrary: (MediaPreview) -> Boolean,
    onOpenMenu: (ContentMenuTarget) -> Unit,
    onMenuAction: (ContentMenuTarget, ContentMenuAction) -> Unit,
) {
    val loadingTitle = stringResource(R.string.for_you_loading)
    val sections = if (forYou.status == ForYouStatus.LOADING) {
        // One placeholder row keeps the row geometry while the first picks arrive (MOB-CMP-09).
        listOf(CatalogSection(id = "lamphaus:for-you-loading", providerId = "", title = loadingTitle, providerName = "", items = emptyList(), initialLoading = true))
    } else {
        forYouSections(forYou)
    }
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(top = 8.dp, bottom = navBarClearancePadding()),
        verticalArrangement = Arrangement.spacedBy(24.dp),
    ) {
        forYou.message()?.let { message ->
            item(key = "message") {
                Column(Modifier.padding(horizontal = 16.dp, vertical = 8.dp).widthIn(max = 600.dp)) {
                    Text(stringResource(message), color = MaterialTheme.colorScheme.onSurfaceVariant)
                    if (forYou.status == ForYouStatus.FAILED) {
                        TextButton(onClick = onRetry) { Text(stringResource(R.string.retry)) }
                    }
                }
            }
        }
        uniqueItems(sections, key = CatalogSection::id) { section ->
            CatalogRow(
                section = section,
                onMedia = onMedia,
                focusContainerKey = "discover:${section.id}",
                onLoadMore = {},
                onRetry = {},
                restoreMediaKey = restoreMediaKey,
                onFocusRestored = onFocusRestored,
                progressByVideo = progressByVideo,
                completedVideoIds = completedVideoIds,
                inLibrary = inLibrary,
                onOpenMenu = onOpenMenu,
                onMenuAction = onMenuAction,
            )
        }
    }
}

@Composable
private fun LibraryScreen(
    state: AppUiState,
    onMedia: (MediaPreview, String) -> Unit,
    onDismissRecap: (month: String, message: String) -> Unit,
    restoreMediaKey: String?,
    onFocusRestored: () -> Unit,
    onOpenMenu: (ContentMenuTarget) -> Unit,
    onMenuAction: (ContentMenuTarget, ContentMenuAction) -> Unit,
) {
    val media = state.library.map { it.preview }
    var recapOpen by rememberSaveable { mutableStateOf(false) }
    val recapHidden = stringResource(R.string.recap_hidden)
    state.monthlyRecap?.takeIf { recapOpen }?.let { recap ->
        RecapSheet(
            recap = recap,
            onDismiss = { recapOpen = false },
            onMedia = { selected ->
                recapOpen = false
                onMedia(selected, "library:recap:${selected.stableKey}")
            },
        )
    }
    Column(Modifier.fillMaxSize()) {
        MobileScreenHeader(stringResource(R.string.library))
        state.monthlyRecap?.let { recap ->
            RecapCard(
                recap = recap,
                onOpen = { recapOpen = true },
                onDismiss = { onDismissRecap(recap.month.toString(), recapHidden) },
            )
        }
        if (media.isEmpty()) {
            Box(Modifier.weight(1f).fillMaxWidth()) {
                Column(
                    Modifier.fillMaxSize().padding(32.dp),
                    verticalArrangement = Arrangement.Center,
                ) {
                    Text(stringResource(R.string.library_empty_title), style = MaterialTheme.typography.headlineSmall)
                    Spacer(Modifier.height(8.dp))
                    Text(stringResource(R.string.library_empty_body), color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        } else {
            Box(Modifier.weight(1f)) {
                MediaGrid(
                    media,
                    onMedia,
                    "library:grid",
                    restoreMediaKey,
                    onFocusRestored,
                    progressByVideo = state.progress.associateBy { it.videoId },
                    completedVideoIds = state.progress.filter { it.completed }.mapTo(mutableSetOf()) { it.videoId },
                    inLibrary = { media -> state.library.any { it.mediaKey == media.stableKey } },
                    onOpenMenu = onOpenMenu,
                    onMenuAction = onMenuAction,
                )
            }
        }
    }
}

@Composable
private fun SearchScreen(
    state: AppUiState,
    onSearch: (String) -> Unit,
    history: List<String>,
    onRecordSearch: (String) -> Unit,
    onForgetSearch: (String) -> Unit,
    onClearHistory: () -> Unit,
    onBrowseType: (String) -> Unit,
    onBrowseCatalog: (String) -> Unit,
    onBrowseGenre: (String?) -> Unit,
    onLoadMore: () -> Unit,
    onRetry: () -> Unit,
    onCatalogLoadMore: (String) -> Unit,
    onCatalogRetry: (String) -> Unit,
    onMedia: (MediaPreview, String) -> Unit,
    restoreMediaKey: String?,
    onFocusRestored: () -> Unit,
    onOpenMenu: (ContentMenuTarget) -> Unit,
    onMenuAction: (ContentMenuTarget, ContentMenuAction) -> Unit,
) {
    var query by rememberSaveable { mutableStateOf("") }
    LaunchedEffect(query) { onSearch(query) }
    val keyboard = LocalSoftwareKeyboardController.current
    // A search counts once the viewer acts on it: opening a result or
    // pressing Search. Abandoned typing is never remembered (MOB-SRCH-01).
    val openResult: (MediaPreview, String) -> Unit = { media, key ->
        searchQueryOrNull(query)?.let(onRecordSearch)
        onMedia(media, key)
    }
    val voiceLauncher = rememberVoiceSearch { spoken -> query = spoken }
    Column(Modifier.fillMaxSize().imePadding()) {
        MobileScreenHeader(stringResource(R.string.search))
        TextField(
            value = query,
            onValueChange = { query = it },
            placeholder = { Text(stringResource(R.string.search_movies_series), color = MobileTokens.textMuted) },
            leadingIcon = { Icon(LamphausIcons.MagnifyingGlass, null, tint = MobileTokens.textMuted) },
            trailingIcon = when {
                query.isNotEmpty() -> {
                    {
                        IconButton(onClick = { query = "" }) {
                            Icon(LamphausIcons.XMark, stringResource(R.string.search_clear_query), tint = MobileTokens.textMuted)
                        }
                    }
                }
                voiceLauncher != null -> {
                    {
                        IconButton(onClick = voiceLauncher) {
                            Icon(LamphausIcons.Microphone, stringResource(R.string.search_by_voice), tint = MobileTokens.textMuted)
                        }
                    }
                }
                else -> null
            },
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
            keyboardActions = KeyboardActions(onSearch = {
                searchQueryOrNull(query)?.let(onRecordSearch)
                keyboard?.hide()
            }),
            singleLine = true,
            shape = RoundedCornerShape(MobileTokens.radiusField),
            colors = TextFieldDefaults.colors(
                focusedContainerColor = MobileTokens.surfaceRaised,
                unfocusedContainerColor = MobileTokens.surfaceRaised,
                focusedTextColor = MobileTokens.textPrimary,
                unfocusedTextColor = MobileTokens.textPrimary,
                cursorColor = MobileTokens.accent,
                focusedIndicatorColor = Color.Transparent,
                unfocusedIndicatorColor = Color.Transparent,
            ),
            modifier = Modifier.fillMaxWidth().padding(horizontal = MobileTokens.spacingScreen),
        )
        if (state.searching || state.browse.loading) LinearProgressIndicator(Modifier.fillMaxWidth())
        // One character keeps browsing on screen; search starts at two (SHR-PROD-19).
        if (searchQueryOrNull(query) == null) {
            if (history.isNotEmpty()) {
                RecentSearches(
                    history = history,
                    onSelect = { query = it },
                    onForget = onForgetSearch,
                    onClear = onClearHistory,
                )
            }
            val browse = state.browse
            val selectedTarget = browse.targets.firstOrNull { it.id == browse.selectedCatalogId }
            LazyRow(contentPadding = PaddingValues(horizontal = MobileTokens.spacingScreen), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                uniqueItems(browse.targets.map { it.catalog.type }.distinct(), key = { it }) { type ->
                    MobileFilterChip(
                        selected = browse.selectedType == type,
                        onClick = { onBrowseType(type) },
                        label = { Text(type.replaceFirstChar(Char::uppercase)) },
                    )
                }
            }
            LazyRow(contentPadding = PaddingValues(horizontal = MobileTokens.spacingScreen), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                uniqueItems(browse.targets.filter { it.catalog.type == browse.selectedType }, key = { it.id }) { target ->
                    MobileFilterChip(
                        selected = browse.selectedCatalogId == target.id,
                        onClick = { onBrowseCatalog(target.id) },
                        label = { Text(target.catalog.name) },
                        enabled = target.unavailableReason == null,
                    )
                }
            }
            selectedTarget?.genres?.takeIf(List<String>::isNotEmpty)?.let { genres ->
                LazyRow(contentPadding = PaddingValues(horizontal = MobileTokens.spacingScreen), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    item {
                        MobileFilterChip(
                            selected = browse.selectedGenre == null,
                            onClick = { onBrowseGenre(null) },
                            label = { Text(stringResource(R.string.all_genres)) },
                        )
                    }
                    uniqueItems(genres, key = { it }) { genre ->
                        MobileFilterChip(
                            selected = browse.selectedGenre == genre,
                            onClick = { onBrowseGenre(genre) },
                            label = { Text(genre) },
                        )
                    }
                }
            }
            val result = browse.result
            Box(Modifier.weight(1f)) {
                when {
                    result?.errorMessage != null -> Text(result.errorMessage, modifier = Modifier.padding(24.dp), color = MaterialTheme.colorScheme.error)
                    result != null -> MediaGrid(
                        result.items,
                        onMedia,
                        "search:browse:${result.id}",
                        restoreMediaKey,
                        onFocusRestored,
                        section = result,
                        onLoadMore = { onLoadMore() },
                        onRetry = { onRetry() },
                        progressByVideo = state.progress.associateBy { it.videoId },
                        completedVideoIds = state.progress.filter { it.completed }.mapTo(mutableSetOf()) { it.videoId },
                        inLibrary = { media -> state.library.any { it.mediaKey == media.stableKey } },
                        onOpenMenu = onOpenMenu,
                        onMenuAction = onMenuAction,
                    )
                    else -> EmptyProviders(Modifier.padding(24.dp))
                }
            }
        } else if (state.searchSections.isEmpty() && state.searching) {
            // Rows replace these as each add-on answers; nothing waits for the slowest.
            MobileCatalogRowsLoading()
        } else if (state.searchSections.isEmpty()) {
            Text(stringResource(R.string.search_no_results), modifier = Modifier.padding(24.dp), color = MaterialTheme.colorScheme.onSurfaceVariant)
        } else {
            LazyColumn(contentPadding = PaddingValues(bottom = navBarClearancePadding()), verticalArrangement = Arrangement.spacedBy(24.dp)) {
                uniqueItems(state.searchSections, key = CatalogSection::id) { section ->
                    // Search rows are titled by what they hold, as on TV:
                    // every search catalog is named after its feed ("Popular").
                    val typeTitle = when (section.baseQuery.type.lowercase()) {
                        "movie" -> stringResource(R.string.movies)
                        "series" -> stringResource(R.string.series)
                        else -> section.baseQuery.type.replaceFirstChar(Char::uppercase)
                    }
                    CatalogRow(
                        section.copy(title = typeTitle),
                        openResult,
                        "search:${section.id}",
                        onCatalogLoadMore,
                        onCatalogRetry,
                        restoreMediaKey,
                        onFocusRestored,
                        progressByVideo = state.progress.associateBy { it.videoId },
                        completedVideoIds = state.progress.filter { it.completed }.mapTo(mutableSetOf()) { it.videoId },
                        inLibrary = { media -> state.library.any { it.mediaKey == media.stableKey } },
                        onOpenMenu = onOpenMenu,
                        onMenuAction = onMenuAction,
                    )
                }
            }
        }
    }
}

/**
 * The active profile's recent searches (MOB-SRCH-01): tap to search again,
 * remove one, or clear them all. Rows keep 48dp targets (MOB-A11Y-04).
 */
@Composable
private fun RecentSearches(
    history: List<String>,
    onSelect: (String) -> Unit,
    onForget: (String) -> Unit,
    onClear: () -> Unit,
) {
    Column(Modifier.fillMaxWidth().padding(top = 8.dp)) {
        Row(
            Modifier.fillMaxWidth().padding(start = MobileTokens.spacingScreen, end = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                stringResource(R.string.search_recent),
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.weight(1f).semantics { heading() },
            )
            TextButton(onClick = onClear) { Text(stringResource(R.string.search_recent_clear)) }
        }
        history.take(5).forEach { entry ->
            Row(
                Modifier
                    .fillMaxWidth()
                    .heightIn(min = 48.dp)
                    .clickable(onClickLabel = stringResource(R.string.search_recent_search_again)) { onSelect(entry) }
                    .padding(start = MobileTokens.spacingScreen, end = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(LamphausIcons.Clock, null, tint = MobileTokens.textMuted, modifier = Modifier.size(20.dp))
                Spacer(Modifier.width(16.dp))
                Text(
                    entry,
                    style = MaterialTheme.typography.bodyLarge,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                IconButton(onClick = { onForget(entry) }) {
                    Icon(
                        LamphausIcons.XMark,
                        stringResource(R.string.search_recent_remove, entry),
                        tint = MobileTokens.textMuted,
                    )
                }
            }
        }
    }
}

/**
 * Launches the system speech recognizer and hands back what it heard, or
 * null when this device has none (the button is then hidden). The
 * recognizer owns the microphone, so the app requests no audio permission
 * (MOB-PERM-03).
 */
@Composable
private fun rememberVoiceSearch(onResult: (String) -> Unit): (() -> Unit)? {
    val context = LocalContext.current
    val prompt = stringResource(R.string.search_movies_series)
    val intent = remember(prompt) {
        Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            .putExtra(RecognizerIntent.EXTRA_PROMPT, prompt)
            .putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
    }
    val available = remember(context) { intent.resolveActivity(context.packageManager) != null }
    val currentOnResult by rememberUpdatedState(onResult)
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            result.data
                ?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)
                ?.firstOrNull()
                ?.takeIf(String::isNotBlank)
                ?.let(currentOnResult)
        }
    }
    if (!available) return null
    return { runCatching { launcher.launch(intent) } }
}

@Composable
internal fun EmptyProviders(modifier: Modifier = Modifier, onAddSource: (() -> Unit)? = null) {
    Column(modifier.padding(vertical = 48.dp), horizontalAlignment = Alignment.Start) {
        Icon(LamphausIcons.Plus, contentDescription = null, modifier = Modifier.size(36.dp))
        Spacer(Modifier.height(16.dp))
        Text(stringResource(R.string.install_first_addon), style = MaterialTheme.typography.headlineSmall)
        Spacer(Modifier.height(8.dp))
        Text(
            stringResource(R.string.install_addon_explanation),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            style = MaterialTheme.typography.bodyLarge,
        )
        if (onAddSource != null) {
            Spacer(Modifier.height(20.dp))
            Button(onClick = onAddSource) {
                Icon(LamphausIcons.Plus, contentDescription = null)
                Spacer(Modifier.width(8.dp))
                Text(stringResource(R.string.install_addon))
            }
        }
    }
}


/** The last few details pages shown, by title, so a page that is leaving still draws itself. */
private class DetailSnapshots {
    private val byKey = object : LinkedHashMap<String, com.lamphaus.core.model.MediaDetail>(4, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, com.lamphaus.core.model.MediaDetail>) = size > 4
    }

    fun keep(detail: com.lamphaus.core.model.MediaDetail) {
        byKey[detail.preview.stableKey] = detail
    }

    fun get(key: String): com.lamphaus.core.model.MediaDetail? = byKey[key]
}
