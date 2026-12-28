package com.lamphaus.app.ui
import android.util.Log


import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.lamphaus.app.BuildConfig
import com.lamphaus.app.AppContainer
import com.lamphaus.app.FixtureProviderClient
import com.lamphaus.core.data.perf.PerfTrace
import com.lamphaus.core.data.cloud.AccountState
import com.lamphaus.core.data.cloud.CloudLog
import com.lamphaus.core.data.cloud.CloudNotConfiguredException
import com.lamphaus.core.data.cloud.ArtworkKeyInvalidException
import com.lamphaus.core.data.cloud.ArtworkKeysNotConfiguredException
import com.lamphaus.core.data.cloud.IntegrationInvalidCredentialException
import com.lamphaus.core.model.AddonSubtitleLookup
import com.lamphaus.core.model.IntegrationStatus
import com.lamphaus.app.sync.AccountSync
import com.lamphaus.core.data.preferences.SyncedSettings
import com.lamphaus.core.data.preferences.ThemePreference
import com.lamphaus.core.model.SpoilerProtectionSettings
import com.lamphaus.core.model.ArtworkAsset
import com.lamphaus.core.model.ArtworkLookupStatus
import com.lamphaus.core.model.ArtworkOverride
import com.lamphaus.core.model.ArtworkProviderId
import com.lamphaus.core.model.ArtworkProviderStatus
import com.lamphaus.core.model.CatalogQuery
import com.lamphaus.core.model.DiagnosticsConsent
import com.lamphaus.core.model.DeviceGrant
import com.lamphaus.core.model.LibraryEntry
import com.lamphaus.core.model.ProfileKind
import com.lamphaus.core.model.ProviderResult
import com.lamphaus.core.model.ProviderManifest
import com.lamphaus.core.model.ProviderCatalog
import com.lamphaus.core.model.ProviderSubscription
import com.lamphaus.core.model.PlaybackRequest
import com.lamphaus.core.model.PlaybackSettings
import com.lamphaus.core.model.DevicePlaybackConfig
import com.lamphaus.core.model.ProfilePlaybackPreferences
import com.lamphaus.core.model.PlaybackSource
import com.lamphaus.core.model.Episode
import com.lamphaus.core.model.StreamCandidate
import com.lamphaus.core.model.SubtitleTrack
import com.lamphaus.core.model.TrailerSource
import com.lamphaus.core.model.MediaType
import com.lamphaus.core.model.MediaDetail
import com.lamphaus.core.model.MediaPreview
import com.lamphaus.core.model.nextEpisodeAfter
import com.lamphaus.core.model.enrichmentMediaKey
import com.lamphaus.core.model.playbackQueueAround
import com.lamphaus.core.model.closenessLabel
import com.lamphaus.core.model.isUnreleased
import com.lamphaus.core.model.Profile
import com.lamphaus.core.model.PairingSession
import java.util.UUID
import java.net.URI
import com.lamphaus.core.model.Reaction
import com.lamphaus.app.R
import com.lamphaus.core.model.WatchProgress
import java.util.Calendar
import java.security.MessageDigest

import io.github.jan.supabase.SupabaseClient
import io.github.jan.supabase.auth.OtpType
import io.github.jan.supabase.auth.auth
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.withContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.retryWhen
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.delay
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive

private const val CONTENT_RESOLVE_TIMEOUT_MILLIS = 15_000L
private const val SEARCH_MANIFEST_TIMEOUT_MILLIS = 4_000L
private val DEVICE_BINDING_BACKOFF_MILLIS = longArrayOf(1_000L, 2_000L, 4_000L, 8_000L, 16_000L, 30_000L)
private const val ARTWORK_KEYS_NOT_CONFIGURED_MESSAGE =
    "Artwork keys aren't configured. Add a provider key in Settings > Integrations."
private const val ARTWORK_KEYS_NOT_CONFIGURED_EDITOR_ERROR =
    "Artwork keys aren't configured. Add a provider key in Settings > Integrations to load artwork."
private const val HOME_CATALOG_LOG_TAG = "Lamphaus.Home"
private fun homeLog(message: String) = Log.d(HOME_CATALOG_LOG_TAG, message)



internal fun deviceBindingBackoffMillis(attempt: Int): Long =
    DEVICE_BINDING_BACKOFF_MILLIS[attempt.coerceIn(0, DEVICE_BINDING_BACKOFF_MILLIS.lastIndex)]

internal fun shouldRetryDeviceBinding(account: AccountState, result: Result<Unit>): Boolean =
    account is AccountState.SignedIn && result.isFailure

internal const val DEVICE_UNBINDABLE_ERROR = "DEVICE_NOT_FOUND_OR_FORBIDDEN"

/**
 * The register RPC answers a device row that is gone, revoked, or owned by
 * someone else with this marker. Retrying cannot succeed — the stored device
 * binding is stale and must be dropped (re-pairing mints a fresh one).
 */
internal fun isTerminalDeviceBindingError(error: Throwable?): Boolean {
    var current: Throwable? = error
    while (current != null) {
        if (current.message?.contains(DEVICE_UNBINDABLE_ERROR) == true) return true
        current = current.cause
    }
    return false
}

@OptIn(ExperimentalCoroutinesApi::class)
/** Integration id of the Seekr seek-preview key (PLY-SEEK-01); matches the server. */
const val SEEKR_INTEGRATION = "seekr"

class AppViewModel(
    private val container: AppContainer,
) : ViewModel() {

    private val mutableState = MutableStateFlow(AppUiState())
    val state: StateFlow<AppUiState> = mutableState.asStateFlow()
    private val catalogRefreshGate = CatalogRefreshGate()
    private var refreshJob: Job? = null
    // Home windows may overlap (HOME_CATALOG_MAX_WINDOWS_IN_FLIGHT). Rows from
    // appended windows wait in homePendingRows and are revealed in order once
    // settled (revealSettledHomeRows). All three are touched on Main only.
    private val homeCatalogWindowJobs = mutableListOf<Job>()
    private var homeWindowsInFlight = 0
    private var homePendingRows: List<PendingHomeRow> = emptyList()
    private var homeCatalogGeneration = 0L
    private var homeCatalogLoader: HomeCatalogLoader? = null
    private var homeFirstUsableRowMarked = false
    private var searchFirstResultMarked = false

    private var cloudSyncJob: Job? = null
    private var cloudSyncUserId: String? = null
    /** Sync work that runs only while a screen shows (push-to-pull sync). */
    private var screenSyncJob: Job? = null
    private var screenStarted = false
    private var builtInAddonsJob: Job? = null
    private var searchJob: Job? = null
    /** The search last started ([searchRequestKey]), and whether it finished. */
    private var lastSearchKey: String? = null
    private var lastSearchComplete = false
    private var browseJob: Job? = null
    private val pageJobs = mutableMapOf<String, Job>()
    private var personJob: Job? = null
    private var detailJob: Job? = null
    private var enrichmentJob: Job? = null
    private var sourceJob: Job? = null

    /**
     * Recently opened details so re-entering a title renders complete
     * metadata instantly; the provider refresh below still lands behind it
     * (SHR-ARC-13). Main-confined: all readers/writers run on viewModelScope.
     */
    private val recentlyLoadedDetails = object : LinkedHashMap<String, MediaDetail>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, MediaDetail>): Boolean =
            size > 24
    }

    /** Trailer ids found in provider metadata for catalog items that had none. Main-confined. */
    private val trailerIdsByKey = object : LinkedHashMap<String, List<String>>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, List<String>>): Boolean =
            size > 200
    }

    init {
        observeUpNext()
        viewModelScope.launch {
            container.streamBadgeRepository.rules.collect { rules ->
                mutableState.update { it.copy(streamBadges = rules) }
            }
        }
        viewModelScope.launch {
            combine(
                container.accountGateway.state,
                container.libraryRepository.profiles(),
                container.libraryRepository.providers(),
                container.preferences.settings,
            ) { account, profiles, providers, settings ->
                Snapshot(
                    account = account,
                    profiles = profiles,
                    providers = providers,
                    activeProfileId = settings.activeProfileId,
                    theme = settings.theme,
                    dynamicColor = settings.dynamicColor,
                    kenBurnsEnabled = settings.kenBurnsEnabled,
                    localOnlyArtworkKeys = settings.localOnlyArtworkKeys,
                    backgroundArtwork = settings.backgroundArtwork,
                    tvHomeLayout = settings.tvHomeLayout,
                    tvNavigationStyle = settings.tvNavigationStyle,
                    tvBlackBackground = settings.tvBlackBackground,
                    tvPageTransitions = settings.tvPageTransitions,
                    trailers = settings.trailers,
                    hideUnreleased = settings.hideUnreleased,
                    sourceFit = settings.sourceFit,
                    seriesRecap = settings.seriesRecap,
                    fitsTonight = settings.fitsTonight,
                    pickedForYou = settings.pickedForYou,
                    bedtimeMinutes = settings.bedtimeMinutes ?: DEFAULT_BEDTIME_MINUTES,
                    googleTvHome = settings.googleTvHome,
                    upNextDismissed = settings.upNextDismissed,
                    engagement = EngagementSettings.from(settings),
                    diagnostics = settings.diagnostics,
                    spoilerProtection = settings.spoilerProtection,
                    playbackSettings = settings.playback,
                    devicePlaybackConfig = settings.devicePlayback,
                )
            }.collectLatest { latest ->
                // Another account's leftovers are cleared before this one syncs;
                // the cleared rows re-emit, so this pass carries on without them.
                val account = latest.account
                val snapshot = if (account is AccountState.SignedIn && claimLocalData(account.userId, latest.providers)) {
                    latest.copy(profiles = emptyList(), providers = emptyList())
                } else {
                    latest
                }
                val activeId = snapshot.activeProfileId?.takeIf { id -> snapshot.profiles.any { it.id == id } }
                    ?: snapshot.profiles.firstOrNull()?.id
                var leftAnAccount = false
                mutableState.update { current ->
                    val previousUserId = (current.account as? AccountState.SignedIn)?.userId
                    val nextUserId = (snapshot.account as? AccountState.SignedIn)?.userId
                    val accountChanged = nextUserId != null && nextUserId != previousUserId
                    // Loading is the auth flow re-resolving (every task relaunch
                    // replays Initializing → SignedIn while a live collector
                    // still holds SignedIn); only an explicit SignedOut means
                    // the user actually left. Treating Loading as a departure
                    // wiped freshly-saved local progress on every relaunch.
                    leftAnAccount = snapshot.account is AccountState.SignedOut && previousUserId != null
                    current.copy(
                        account = snapshot.account,
                        profiles = snapshot.profiles,
                        providers = snapshot.providers,
                        // Without this the UI state's activeProfileId stayed
                        // null forever, so the Room progress/library observers
                        // and per-profile cloud channels never subscribed:
                        // Continue Watching, Library, resume and re-hydration
                        // were all dead while the data sat in Room.
                        activeProfileId = activeId,
                        sections = if (accountChanged || nextUserId == null) emptyList() else current.sections,
                        homeCatalogBatch = if (accountChanged || nextUserId == null) {
                            HomeCatalogBatchState()
                        } else {
                            current.homeCatalogBatch
                        },
                        artworkOverrides = if (accountChanged || nextUserId == null) emptyList() else current.artworkOverrides,
                        artworkEditor = if (accountChanged || nextUserId == null) null else current.artworkEditor,
                        artworkProviders = if (accountChanged || nextUserId == null) {
                            emptyList()
                        } else {
                            current.artworkProviders
                        },
                        artworkKeyStatusLoading = if (accountChanged || nextUserId == null) false else current.artworkKeyStatusLoading,
                        lastArtworkLookupFailures = if (accountChanged || nextUserId == null) {
                            emptyMap()
                        } else {
                            current.lastArtworkLookupFailures
                        },
                        artworkProviderCatalogError = if (accountChanged || nextUserId == null) null else current.artworkProviderCatalogError,
                        theme = snapshot.theme,
                        dynamicColor = snapshot.dynamicColor,
                        kenBurnsEnabled = snapshot.kenBurnsEnabled,
                        localOnlyArtworkKeys = snapshot.localOnlyArtworkKeys,
                        backgroundArtworkEnabled = effectiveBackgroundArtwork(
                            snapshot.backgroundArtwork,
                            container.isLowRamDevice,
                        ),
                        tvHomeLayout = TvHomeLayout.fromName(snapshot.tvHomeLayout),
                        tvNavigationStyle = TvNavigationStyle.fromName(snapshot.tvNavigationStyle),
                        tvBlackBackground = snapshot.tvBlackBackground,
                        tvPageTransitions = snapshot.tvPageTransitions,
                        trailers = snapshot.trailers,
                        hideUnreleased = snapshot.hideUnreleased,
                        sourceFit = snapshot.sourceFit,
                        seriesRecap = snapshot.seriesRecap,
                        fitsTonight = snapshot.fitsTonight,
                        pickedForYou = snapshot.pickedForYou,
                        bedtimeMinutes = snapshot.bedtimeMinutes,
                        googleTvHome = snapshot.googleTvHome,
                        upNextDismissed = snapshot.upNextDismissed,
                        engagement = snapshot.engagement,
                        diagnostics = snapshot.diagnostics,
                        spoilerProtection = snapshot.spoilerProtection,
                        playbackSettings = snapshot.playbackSettings,
                        devicePlaybackConfig = snapshot.devicePlaybackConfig,
                        initialContentLoading = if (accountChanged || nextUserId == null) {
                            true
                        } else {
                            current.initialContentLoading
                        },
                    )
                }
                val profilePlaybackPreferences = activeId?.let {
                    container.playbackPreferencesRepository.profilePreferences(it)
                } ?: ProfilePlaybackPreferences()
                mutableState.update { current ->
                    if (current.activeProfileId == activeId) {
                        current.copy(profilePlaybackPreferences = profilePlaybackPreferences)
                    } else {
                        current
                    }
                }
                if (activeId != snapshot.activeProfileId) container.preferences.setActiveProfile(activeId)
                if (snapshot.account is AccountState.SignedIn) {
                    // Cloud mode defers first-profile creation to the sync job's
                    // cloud probe (adopt-before-mint); local mode has no cloud
                    // truth to consult, so create eagerly.
                    if (snapshot.profiles.isEmpty() && !BuildConfig.CLOUD_CONFIGURED) createInitialProfile()
                    ensureBuiltInAddons(snapshot.providers)
                    startCloudSync(snapshot.account.userId)
                } else {
                    refreshJob?.cancel()
                    refreshJob = null
                    catalogRefreshGate.reset()
                    if (cloudSyncUserId != null) {
                        // Sign-out / deletion must retire the previous user's sync
                        // work before any local wipe, or a late pull would
                        // resurrect rows.
                        cloudSyncJob?.cancel()
                        cloudSyncJob = null
                        cloudSyncUserId = null
                        screenSyncJob?.cancel()
                        screenSyncJob = null
                    }
                    if (leftAnAccount) {
                        withContext(NonCancellable) {
                            // Waits for a running pull, then forgets the account's
                            // cursor-bound state and this installation's push token.
                            container.accountSync.forgetAccount()
                            forgetLocalAccountData(snapshot.providers)
                            // The device binding belongs to the previous account.
                            // Keeping it would re-bind this TV's row to the next
                            // account's session and fail permanently (P1-6).
                            container.preferences.setPairingDeviceId(null)
                            container.preferences.setLocalDataOwner(null)
                        }
                    }
                }
                refreshCatalogs()
            }
        }
        viewModelScope.launch {
            state.mapActiveProfileId().filterNotNull().flatMapLatest(container.libraryRepository::library).collectLatest { entries ->
                mutableState.update { it.copy(library = entries) }
            }
        }
        viewModelScope.launch {
            state.mapActiveProfileId().filterNotNull().flatMapLatest(container.libraryRepository::progress).collectLatest { progress ->
                mutableState.update { it.copy(progress = progress) }
            }
        }
        viewModelScope.launch {
            state.mapActiveProfileId().filterNotNull().flatMapLatest(container.reactionRepository::reactions).collectLatest { reactions ->
                mutableState.update { it.copy(reactions = reactions) }
            }
        }
        observeForYou()
        observeMonthlyRecap()
        viewModelScope.launch {
            state.mapActiveProfileId().filterNotNull().flatMapLatest(container.preferences::searchHistory).collectLatest { history ->
                mutableState.update { it.copy(searchHistory = history) }
            }
        }
        viewModelScope.launch {
            combine(
                container.accountGateway.state,
                state.mapActiveProfileId(),
            ) { account, profileId ->
                (account as? AccountState.SignedIn)?.userId?.let { userId ->
                    profileId?.let { userId to it }
                }
            }
                .distinctUntilChanged()
                .flatMapLatest { binding ->
                    binding?.let { (_, profileId) ->
                        container.accountSync.artworkOverrides(profileId)
                    } ?: flowOf(emptyList())
                }
                .collectLatest { overrides ->
                    mutableState.update { it.copy(artworkOverrides = overrides) }
                }
        }
        // Re-bind the persisted device whenever a signed-in account/session
        // becomes available. The outer loop handles offline/server recovery;
        // the gateway handles one access-token refresh per failed request.
        viewModelScope.launch {
            combine(
                container.accountGateway.state,
                container.preferences.pairingDeviceId,
            ) { account, deviceId ->
                (account as? AccountState.SignedIn)?.userId?.let { userId ->
                    deviceId?.let { userId to it }
                }
            }
                .distinctUntilChanged()
                .collectLatest { binding ->
                    if (binding == null) return@collectLatest
                    var attempt = 0
                    while (currentCoroutineContext().isActive) {
                        val result = container.pairingGateway.registerDeviceSession(binding.second)
                        if (result.isSuccess) {
                            CloudLog.i("tv.pairing device=${binding.second} rebound to current session")
                            return@collectLatest
                        }
                        val error = result.exceptionOrNull()
                        if (isTerminalDeviceBindingError(error)) {
                            // Stale or foreign device row (e.g. the account
                            // switched on this TV): retrying would loop forever.
                            // Drop the stored ID; re-pairing mints a fresh one.
                            CloudLog.w("tv.pairing device=${binding.second} unbindable — clearing stale binding", error)
                            container.preferences.setPairingDeviceId(null)
                            return@collectLatest
                        }
                        if (!shouldRetryDeviceBinding(container.accountGateway.state.value, result)) {
                            CloudLog.w("tv.pairing device=${binding.second} bind stopped", result.exceptionOrNull())
                            return@collectLatest
                        }
                        val backoff = deviceBindingBackoffMillis(attempt++)
                        CloudLog.w("tv.pairing device=${binding.second} bind deferred; retrying in ${backoff}ms")
                        delay(backoff)
                    }
                }
        }
    }

    fun openDevelopmentSession() {
        runCatching(container::openDevelopmentSession)
            .onFailure { showMessage(it.message ?: "Development session is unavailable.") }
    }

    fun signInWithGoogleToken(token: String, nonce: String?) = viewModelScope.launch {
        container.accountGateway.signInWithGoogleIdToken(token, nonce).onFailure { showMessage(it.safeAuthMessage()) }
    }

    fun sendEmailLink(email: String) = viewModelScope.launch {
        container.accountGateway.sendEmailLink(email.trim()).onSuccess {
            showMessage("Check your email to finish signing in.")
        }.onFailure { showMessage(it.safeAuthMessage()) }
    }

    fun completeEmailLink(email: String, link: String) = viewModelScope.launch {
        container.accountGateway.completeEmailLink(email, link)
            .onFailure { showMessage(it.safeAuthMessage()) }
    }

    fun reportMessage(message: String) = showMessage(message)

    fun selectProfile(profileId: String) = viewModelScope.launch {
        container.preferences.setActiveProfile(profileId)
    }

    fun importStreamBadges(url: String) = viewModelScope.launch {
        if (state.value.streamBadgesImporting) return@launch
        mutableState.update { it.copy(streamBadgesImporting = true) }
        container.streamBadgeRepository.import(url)
            .onSuccess {
                container.preferences.touchSyncedSettings()
                pushSyncedSettings()
                showMessage("Imported ${it.enabledFilterCount} stream badges.")
            }
            // Validation messages are ours; network errors stay generic.
            .onFailure { showMessage((it as? IllegalArgumentException)?.message ?: "Could not download that badge file.") }
        mutableState.update { it.copy(streamBadgesImporting = false) }
    }

    fun removeStreamBadges() = viewModelScope.launch {
        container.streamBadgeRepository.remove()
        container.preferences.touchSyncedSettings()
        pushSyncedSettings()
    }

    fun setProfileAvatar(profileId: String, avatarKey: String) = viewModelScope.launch {
        val profile = state.value.profiles.firstOrNull { it.id == profileId } ?: return@launch
        if (profile.avatarKey == avatarKey) return@launch
        val updated = profile.copy(avatarKey = avatarKey, updatedAtEpochMillis = System.currentTimeMillis())
        // A null PIN keeps the stored PIN hash.
        container.libraryRepository.saveProfile(updated, null)
        (state.value.account as? AccountState.SignedIn)?.userId?.let { container.cloudSyncGateway.saveProfile(it, updated) }
    }

    fun addProfile(name: String, child: Boolean, pin: CharArray? = null) = viewModelScope.launch {
        val profile = Profile(
            id = UUID.randomUUID().toString(),
            name = name.trim().take(30).ifBlank { if (child) "Kids" else "Viewer" },
            avatarKey = if (child) "sprout" else "moon",
            kind = if (child) ProfileKind.CHILD else ProfileKind.ADULT,
            hasPin = pin != null,
            updatedAtEpochMillis = System.currentTimeMillis(),
        )
        container.libraryRepository.saveProfile(profile, pin)
        (state.value.account as? AccountState.SignedIn)?.userId?.let { container.cloudSyncGateway.saveProfile(it, profile) }
        container.preferences.setActiveProfile(profile.id)
    }

    fun addProvider(input: String) = viewModelScope.launch {
        val address = input.trim()
        if (address.isBlank()) {
            showMessage("Paste an HTTPS add-on address first.")
            return@launch
        }
        // A custom-scheme install link (addon://, …) is an explicit
        // addon handoff; a plain http(s) address may still need configuration.
        val explicitInstallLink = address.contains("://") &&
            !address.startsWith("http://", ignoreCase = true) &&
            !address.startsWith("https://", ignoreCase = true)
        mutableState.update { it.copy(refreshing = true, message = null) }
        val directResult = container.providerClient.manifest(address)
        when (directResult) {
            is ProviderResult.Success -> {
                if (directResult.value.behaviorHints.configurationRequired && !explicitInstallLink) {
                    requestProviderConfiguration(address, directResult.value.name)
                } else {
                    saveProvider(address, directResult.value, state.value.providers.size)
                    showMessage("${directResult.value.name} installed. Loading catalogs…")
                }
            }
            is ProviderResult.Failure -> {
                when (val discovery = container.providerClient.discoverProviderUrls(address)) {
                    is ProviderResult.Success -> {
                        var installed = 0
                        var configuration: Pair<String, String>? = null
                        discovery.value.distinct().take(MAX_DISCOVERED_PROVIDERS).forEach { manifestUrl ->
                            when (val manifest = container.providerClient.manifest(manifestUrl)) {
                                is ProviderResult.Success -> {
                                    if (manifest.value.behaviorHints.configurationRequired) {
                                        if (configuration == null) configuration = manifestUrl to manifest.value.name
                                    } else {
                                        saveProvider(manifestUrl, manifest.value, state.value.providers.size + installed)
                                        installed += 1
                                    }
                                }
                                is ProviderResult.Failure -> Unit
                            }
                        }
                        if (configuration != null) {
                            requestProviderConfiguration(configuration.first, configuration.second)
                        } else if (installed > 0) {
                            showMessage("Installed $installed add-on${if (installed == 1) "" else "s"}. Loading catalogs…")
                        } else {
                            showMessage(directResult.safeMessage)
                        }
                    }
                    is ProviderResult.Failure -> showMessage(directResult.safeMessage)
                }
            }
        }
        mutableState.update { it.copy(refreshing = false) }
    }

    fun refreshContent() {
        ensureBuiltInAddons(state.value.providers)
        // Refresh asks every add-on for its manifest again, and searches anew.
        state.value.providers.forEach { container.providerClient.expireManifest(it.manifestUrl) }
        lastSearchKey = null
        refreshCatalogs(force = true)
    }

    /** Remembers a search the viewer acted on (MOB-SRCH-01); device-local, never synced or logged. */
    fun recordSearch(query: String) = viewModelScope.launch {
        val profileId = state.value.activeProfileId ?: return@launch
        container.preferences.updateSearchHistory(profileId) { com.lamphaus.core.model.recordSearch(it, query) }
    }

    fun forgetSearch(query: String) = viewModelScope.launch {
        val profileId = state.value.activeProfileId ?: return@launch
        container.preferences.updateSearchHistory(profileId) { com.lamphaus.core.model.forgetSearch(it, query) }
    }

    fun clearSearchHistory() = viewModelScope.launch {
        val profileId = state.value.activeProfileId ?: return@launch
        container.preferences.updateSearchHistory(profileId) { emptyList() }
    }

    fun searchContent(input: String) {
        val queryText = searchQueryOrNull(input)
        if (queryText == null) {
            searchJob?.cancel()
            lastSearchKey = null
            mutableState.update { it.copy(searchSections = emptyList(), searching = false) }
            ensureBrowseTargets()
            return
        }
        val enabledProviders = state.value.providers
            .filter(ProviderSubscription::enabled)
            .sortedWith(compareBy<ProviderSubscription> { it.sortOrder }.thenBy { it.id })
        // Returning to Search, or pressing Search after typing, finds these
        // results already shown or on their way and asks nobody again (SHR-PROD-19).
        val profileKey = state.value.activeProfile?.let { "${it.id}:${it.kind}:${it.hideUnrated}" }
        val requestKey = searchRequestKey(queryText, profileKey, enabledProviders)
        if (requestKey == lastSearchKey && (lastSearchComplete || searchJob?.isActive == true)) return
        searchJob?.cancel()
        lastSearchKey = requestKey
        lastSearchComplete = false
        // The previous results stay until this search's arrive; searching shows
        // through the pause, so "No results" never flashes while typing.
        mutableState.update { it.copy(searching = true) }
        searchJob = viewModelScope.launch {
            delay(300)
            searchFirstResultMarked = false
            // Discovery is bounded per provider so one slow manifest cannot hold
            // back every other provider's search (PERF-06); a canceled search
            // cancels only its own wait. Recent manifests answer from memory.
            val searchableCatalogs = coroutineScope {
                enabledProviders.map { subscription ->
                    async {
                        val manifest = withTimeoutOrNull(SEARCH_MANIFEST_TIMEOUT_MILLIS) {
                            (container.providerClient.manifest(subscription.manifestUrl) as? ProviderResult.Success)?.value
                        }
                        manifest?.catalogs
                            ?.filter(ProviderCatalog::isSearchable)
                            .orEmpty()
                            .map { subscription to it }
                    }
                }.awaitAll().flatten()
                    // A manifest may list the same catalog twice; search it once,
                    // since rows are keyed by id and a repeated key crashes the list.
                    .distinctBy { (subscription, catalog) ->
                        searchSectionId(subscription.id, catalog.request(search = queryText))
                    }
            }
            // Sections publish as each provider answers while the list stays in
            // deterministic provider/catalog order (SHR-ARC-06, TV-CNT-02). A
            // catalog that found nothing leaves no empty row behind.
            val orderedIds = searchableCatalogs.map { (subscription, catalog) ->
                searchSectionId(subscription.id, catalog.request(search = queryText))
            }
            val resolved = LinkedHashMap<String, CatalogSection>()
            fun publish() {
                val ordered = orderedResolvedSections(orderedIds, resolved)
                    .filter { it.items.isNotEmpty() || it.errorMessage != null }
                mutableState.update { it.copy(searchSections = ordered) }
            }
            coroutineScope {
                searchableCatalogs.forEach { (subscription, catalog) ->
                    launch {
                        val section = resolveSearchSection(subscription, catalog, queryText)
                        resolved[section.id] = section
                        publish()
                        if (!searchFirstResultMarked && section.items.isNotEmpty()) {
                            searchFirstResultMarked = true
                            PerfTrace.mark(PerfTrace.SEARCH_QUERY_TO_FIRST_RESULT)
                        }
                    }
                }
            }
            // A search whose every catalog came back empty replaces the
            // previous query's rows too. One where no catalog answered
            // (offline, say) is tried again when Search comes back.
            publish()
            lastSearchComplete = resolved.values.any { it.errorMessage == null }
            mutableState.update { it.copy(searching = false) }
        }
    }

    private fun searchSectionId(providerId: String, query: CatalogQuery): String =
        "search:${canonicalCatalogRequestIdentity(providerId, query)}"

    private suspend fun resolveSearchSection(
        subscription: ProviderSubscription,
        catalog: ProviderCatalog,
        queryText: String,
    ): CatalogSection {
        val query = catalog.request(search = queryText)
        val section = CatalogSection(
            id = searchSectionId(subscription.id, query),
            providerId = subscription.id,
            title = catalog.name,
            providerName = subscription.displayName,
            items = emptyList(),
            baseQuery = query,
            supportsSkip = catalog.supportsSkip(),
            skipStep = catalog.initialSkipStep(),
            hasMore = catalog.supportsSkip(),
        )
        return when (val result = container.providerClient.catalog(
            subscription.manifestUrl,
            subscription.id,
            query,
        )) {
            // Search always finds unreleased titles; only browsing rows hide them.
            is ProviderResult.Success -> firstCatalogPage(section, result.value, filterForProfile(result.value, hideUnreleased = false))
            is ProviderResult.Failure -> section.copy(errorMessage = result.safeMessage, hasMore = false)
        }
    }

    fun selectBrowseType(type: String) {
        val target = state.value.browse.targets.firstOrNull { it.catalog.type == type } ?: return
        selectBrowseTarget(target, genre = null)
    }

    fun selectBrowseCatalog(catalogId: String) {
        val target = state.value.browse.targets.firstOrNull {
            it.id == catalogId || it.catalog.id == catalogId
        } ?: return
        selectBrowseTarget(target, genre = null)
    }

    fun selectBrowseGenre(genre: String?) {
        val browse = state.value.browse
        val target = browse.targets.firstOrNull { it.id == browse.selectedCatalogId } ?: return
        selectBrowseTarget(target, genre)
    }

    fun loadMoreBrowse() {
        state.value.browse.result?.let { loadMoreCatalog(it.id) }
    }

    fun retryBrowse() {
        state.value.browse.result?.let { retryCatalogPage(it.id) }
    }

    fun loadMoreCatalog(sectionId: String) {
        val current = findCatalogSection(state.value, sectionId) ?: return
        if (!current.supportsSkip || !current.hasMore || current.loadingMore) return
        val provider = state.value.providers.firstOrNull { it.id == current.providerId && it.enabled } ?: return
        val request = current.baseQuery.copy(skip = current.nextSkip)
        setCatalogSection(sectionId) { section ->
            if (section.baseQuery != current.baseQuery) section else section.copy(loadingMore = true, loadMoreError = null)
        }
        val job = viewModelScope.launch {
            val result = container.providerClient.catalog(provider.manifestUrl, provider.id, request)
            val latest = findCatalogSection(state.value, sectionId) ?: return@launch
            if (latest.baseQuery != current.baseQuery || latest.nextSkip != current.nextSkip) return@launch
            val updated = when (result) {
                is ProviderResult.Success -> mergeCatalogPage(
                    latest,
                    result.value,
                    // Search pages keep unreleased titles, like the first page.
                    filterForProfile(
                        result.value,
                        hideUnreleased = state.value.hideUnreleased && !sectionId.startsWith("search:"),
                    ),
                )
                is ProviderResult.Failure -> mergeCatalogPage(latest, null, errorMessage = result.safeMessage)
            }
            setCatalogSection(sectionId) { section ->
                if (section.baseQuery == current.baseQuery && section.loadingMore) updated else section
            }
        }
        pageJobs[sectionId]?.cancel()
        pageJobs[sectionId] = job
    }

    /**
     * Retry asks again for what failed (SHR-PROD-04): the next page, the first
     * page of a row that never got one, or the add-on itself when its manifest
     * failed and it has no catalog to ask.
     */
    fun retryCatalogPage(sectionId: String) {
        val current = findCatalogSection(state.value, sectionId) ?: return
        when {
            !current.firstPageFailed() -> loadMoreCatalog(sectionId)
            current.baseQuery.catalogId.isEmpty() -> refreshContent()
            else -> reloadFirstCatalogPage(sectionId, current)
        }
    }

    private fun reloadFirstCatalogPage(sectionId: String, current: CatalogSection) {
        if (current.loadingMore) return
        val provider = state.value.providers.firstOrNull { it.id == current.providerId && it.enabled } ?: return
        setCatalogSection(sectionId) { it.copy(loadingMore = true) }
        val job = viewModelScope.launch {
            val result = container.providerClient.catalog(provider.manifestUrl, provider.id, current.baseQuery)
            setCatalogSection(sectionId) { section ->
                when {
                    section.baseQuery != current.baseQuery || !section.loadingMore -> section
                    // An answer with nothing in it keeps the row and its Retry,
                    // so the viewer's focus isn't left on a row that vanished.
                    result is ProviderResult.Success -> firstCatalogPage(
                        section,
                        result.value,
                        // Search keeps unreleased titles, as its first answer did.
                        filterForProfile(
                            result.value,
                            hideUnreleased = state.value.hideUnreleased && !sectionId.startsWith("search:"),
                        ),
                    ).let { if (it.items.isEmpty()) it.copy(errorMessage = "This catalog has nothing to show right now.") else it }
                    result is ProviderResult.Failure -> section.copy(errorMessage = result.safeMessage, loadingMore = false)
                    else -> section
                }
            }
        }
        pageJobs[sectionId]?.cancel()
        pageJobs[sectionId] = job
    }

    private fun ensureBrowseTargets() {
        if (state.value.browse.targets.isNotEmpty() || browseJob?.isActive == true) return
        browseJob = viewModelScope.launch {
            val providers = state.value.providers
                .filter(ProviderSubscription::enabled)
                .sortedWith(compareBy<ProviderSubscription> { it.sortOrder }.thenBy { it.id })
            val targets = coroutineScope {
                providers.map { subscription ->
                    async {
                        val manifest = (container.providerClient.manifest(subscription.manifestUrl) as? ProviderResult.Success)?.value
                        manifest?.catalogs
                            ?.filterNot { catalog ->
                                catalog.requiredExtras.isNotEmpty() &&
                                    catalog.requiredExtras.all { it.canonicalExtraName() == "search" }
                            }
                            .orEmpty()
                            .map { catalog ->
                                val missing = catalog.requiredExtras.filterNot { required ->
                                    catalog.extraDefaults.keys.any { key -> key.canonicalExtraName() == required.canonicalExtraName() }
                                }
                                CatalogBrowseTarget(
                                    providerId = subscription.id,
                                    providerName = subscription.displayName,
                                    manifestUrl = subscription.manifestUrl,
                                    catalog = catalog,
                                    unavailableReason = missing.takeIf(List<String>::isNotEmpty)?.let {
                                        "Unavailable: ${it.sorted().joinToString(", ")} is required."
                                    },
                                )
                            }
                    }
                }.awaitAll().flatten().distinctBy(CatalogBrowseTarget::id)
            }
            val selected = targets.firstOrNull { it.unavailableReason == null } ?: targets.firstOrNull()
            mutableState.update { current ->
                val selectedType = current.browse.selectedType?.takeIf { type -> targets.any { it.catalog.type == type } }
                    ?: selected?.catalog?.type
                val selectedTarget = current.browse.selectedCatalogId?.let { id -> targets.firstOrNull { it.id == id } }
                    ?: targets.firstOrNull { it.catalog.type == selectedType }
                current.copy(
                    browse = current.browse.copy(
                        targets = targets,
                        selectedType = selectedType,
                        selectedCatalogId = selectedTarget?.id,
                        selectorError = null,
                    ),
                )
            }
            val selectedToLoad = state.value.browse.selectedCatalogId?.let { id ->
                targets.firstOrNull { it.id == id }
            } ?: selected
            selectedToLoad?.let { loadBrowseTarget(it, state.value.browse.selectedGenre) }
        }
    }

    /** Discover loads the addon-declared category options on first entry. */
    fun prepareDiscover() {
        ensureBrowseTargets()
    }

    private fun selectBrowseTarget(target: CatalogBrowseTarget, genre: String?) {
        browseJob?.cancel()
        browseJob = viewModelScope.launch {
            mutableState.update {
                it.copy(
                    browse = it.browse.copy(
                        selectedType = target.catalog.type,
                        selectedCatalogId = target.id,
                        selectedGenre = genre,
                        result = null,
                        loading = true,
                        selectorError = null,
                    ),
                )
            }
            loadBrowseTarget(target, genre)
        }
    }

    private suspend fun loadBrowseTarget(target: CatalogBrowseTarget, genre: String?) {
        if (target.unavailableReason != null) {
            mutableState.update {
                it.copy(
                    browse = it.browse.copy(
                        result = CatalogSection(
                            id = "browse:${target.id}",
                            providerId = target.providerId,
                            title = target.catalog.name,
                            providerName = target.providerName,
                            items = emptyList(),
                            errorMessage = target.unavailableReason,
                        ),
                        loading = false,
                        selectorError = target.unavailableReason,
                    ),
                )
            }
            return
        }
        val query = target.catalog.request(genre = genre)
        val section = CatalogSection(
            id = "browse:${canonicalCatalogRequestIdentity(target.providerId, query)}",
            providerId = target.providerId,
            title = target.catalog.name,
            providerName = target.providerName,
            items = emptyList(),
            baseQuery = query,
            supportsSkip = target.catalog.supportsSkip(),
            skipStep = target.catalog.initialSkipStep(),
            hasMore = target.catalog.supportsSkip(),
        )
        mutableState.update { it.copy(browse = it.browse.copy(result = section, loading = true, selectorError = null)) }
        when (val result = container.providerClient.catalog(target.manifestUrl, target.providerId, query)) {
            is ProviderResult.Success -> mutableState.update {
                it.copy(
                    browse = it.browse.copy(
                        result = firstCatalogPage(section, result.value, filterForProfile(result.value)),
                        loading = false,
                    ),
                )
            }
            is ProviderResult.Failure -> mutableState.update {
                it.copy(
                    browse = it.browse.copy(
                        result = section.copy(errorMessage = result.safeMessage, hasMore = false),
                        loading = false,
                        selectorError = result.safeMessage,
                    ),
                )
            }
        }
    }
    private fun findCatalogSection(current: AppUiState, sectionId: String): CatalogSection? =
        current.sections.firstOrNull { it.id == sectionId }
            ?: current.searchSections.firstOrNull { it.id == sectionId }
            ?: current.browse.result?.takeIf { it.id == sectionId }

    private fun setCatalogSection(sectionId: String, transform: (CatalogSection) -> CatalogSection) {
        mutableState.update { current ->
            val home = current.sections.map { section -> if (section.id == sectionId) transform(section) else section }
            val search = current.searchSections.map { section -> if (section.id == sectionId) transform(section) else section }
            val browse = current.browse.result?.let { section ->
                if (section.id == sectionId) transform(section) else section
            }
            current.copy(
                sections = home,
                searchSections = search,
                browse = current.browse.copy(result = browse),
            )
        }
    }

    fun toggleProvider(providerId: String, enabled: Boolean) = viewModelScope.launch {
        val current = state.value.providers.firstOrNull { it.id == providerId } ?: return@launch
        if (current.sortOrder < 0) {
            showMessage("${current.displayName} is an included add-on and is always available.")

            return@launch
        }
        container.libraryRepository.setProviderEnabled(providerId, enabled)
        container.providerClient.invalidateProvider(current.manifestUrl)
        val updated = current.copy(enabled = enabled, updatedAtEpochMillis = System.currentTimeMillis())
        (state.value.account as? AccountState.SignedIn)?.userId?.let { userId ->
            container.cloudSyncGateway.saveProvider(userId, updated).onFailure {
                showMessage("The add-on changed on this device, but could not sync.")
            }
        }
    }

    fun removeProvider(providerId: String) = viewModelScope.launch {
        val current = state.value.providers.firstOrNull { it.id == providerId } ?: return@launch
        if (current.sortOrder < 0) {
            showMessage("${current.displayName} is an included add-on and cannot be removed.")
            return@launch
        }
        val userId = (state.value.account as? AccountState.SignedIn)?.userId
        if (userId != null) {
            val deleted = container.cloudSyncGateway.deleteProvider(userId, providerId)
            if (deleted.isFailure) {
                showMessage("Could not remove the add-on. Check your connection and try again.")
                return@launch
            }
        }
        container.libraryRepository.removeProvider(providerId)
        container.providerClient.invalidateProvider(current.manifestUrl)
        showMessage("Add-on removed.")
    }

    fun addToLibrary(media: MediaPreview) = viewModelScope.launch {
        val profileId = state.value.activeProfileId ?: return@launch
        val now = System.currentTimeMillis()
        container.libraryRepository.saveLibrary(LibraryEntry(profileId, media.stableKey, media, now, now))
        (state.value.account as? AccountState.SignedIn)?.userId?.let {
            container.cloudSyncGateway.saveLibrary(it, LibraryEntry(profileId, media.stableKey, media, now, now))
        }
        showMessage("Added to Library.")
    }

    fun removeFromLibrary(mediaKey: String) = viewModelScope.launch {
        val profileId = state.value.activeProfileId ?: return@launch
        container.libraryRepository.removeLibrary(profileId, mediaKey)
        (state.value.account as? AccountState.SignedIn)?.userId
            ?.let { container.cloudSyncGateway.deleteLibraryEntry(it, profileId, mediaKey) }
            ?.onFailure { showMessage("Could not sync the Library removal.") }
    }

    fun openContentMenu(target: ContentMenuTarget) = mutableState.update {
        it.copy(
            contentMenu = ContentMenuState(
                target = target.withCurrentProgress(it.progress)
                    .copy(canReact = it.canReact, reaction = it.reactionTo(target.media)),
            ),
        )
    }

    fun dismissContentMenu() = mutableState.update { it.copy(contentMenu = ContentMenuState()) }

    /**
     * One entry point for every context-menu action on both platforms
     * (SHR-ARC-06). Hold actions close the menu after a successful local
     * mutation and surface the platform message surface.
     */
    fun onContentMenuAction(action: ContentMenuAction) {
        val target = state.value.contentMenu.target ?: return
        performContentMenuAction(target, action)
    }

    /** Executes accessibility actions without depending on a sheet/dialog being open. */
    fun onContentMenuAction(target: ContentMenuTarget, action: ContentMenuAction) {
        performContentMenuAction(target.withCurrentProgress(state.value.progress), action)
    }

    private fun performContentMenuAction(target: ContentMenuTarget, action: ContentMenuAction) = viewModelScope.launch {
        val profileId = state.value.activeProfileId ?: return@launch
        val userId = (state.value.account as? AccountState.SignedIn)?.userId
        when (action) {
            ContentMenuAction.ViewDetails -> {
                dismissContentMenu()
                loadDetail(target.media)
            }
            is ContentMenuAction.ToggleLibrary -> {
                val inLibrary = state.value.library.any { it.mediaKey == target.media.stableKey }
                if (inLibrary) {
                    container.libraryRepository.removeLibrary(profileId, target.media.stableKey)
                    dismissContentMenu()
                    showMessage("Removed from Library.")
                    userId?.let {
                        container.cloudSyncGateway.deleteLibraryEntry(it, profileId, target.media.stableKey)
                            .onFailure { showMessage("Could not sync the Library removal.") }
                    }
                } else {
                    val now = System.currentTimeMillis()
                    val entry = LibraryEntry(profileId, target.media.stableKey, target.media, now, now)
                    container.libraryRepository.saveLibrary(entry)
                    dismissContentMenu()
                    showMessage("Added to Library.")
                    userId?.let {
                        container.cloudSyncGateway.saveLibrary(it, entry)
                            .onFailure { showMessage("Could not sync the Library addition.") }
                    }
                }
            }
            ContentMenuAction.MarkWatched -> {
                val stored = container.libraryRepository.saveProgress(watchedProgress(target, profileId))
                dismissContentMenu()
                showMessage("Marked as watched.")
                userId?.let {
                    container.cloudSyncGateway.saveProgress(it, stored)
                        .onFailure { showMessage("Could not sync watched status.") }
                }
            }
            ContentMenuAction.MarkUnwatched -> {
                val videoId = deleteProgressRow(target, profileId)
                dismissContentMenu()
                showMessage("Marked as unwatched.")
                userId?.let {
                    container.cloudSyncGateway.deleteProgress(it, profileId, videoId)
                        .onFailure { showMessage("Could not sync the removal.") }
                }
            }
            ContentMenuAction.RemoveFromContinueWatching -> {
                val rows = continueWatchingRemovalRows(state.value.progress, target.media.stableKey)
                val upNext = state.value.upNext.firstOrNull { it.media.stableKey == target.media.stableKey }
                if (rows.isEmpty() && upNext != null) {
                    // An up-next card has no progress to delete: hide it until the next finish.
                    container.preferences.dismissUpNext(upNext.dismissalKey)
                    dismissContentMenu()
                    showMessage("Removed from Continue Watching.")
                    return@launch
                }
                val videoIds = rows.map(WatchProgress::videoId)
                container.libraryRepository.removeProgress(profileId, videoIds)
                dismissContentMenu()
                showMessage("Removed from Continue Watching.")
                userId?.let { accountId ->
                    val syncFailed = videoIds.any { videoId ->
                        container.cloudSyncGateway.deleteProgress(accountId, profileId, videoId).isFailure
                    }
                    if (syncFailed) showMessage("Could not sync the removal.")
                }
            }
            ContentMenuAction.StartFromBeginning -> startFromBeginning(target)
            is ContentMenuAction.React -> {
                dismissContentMenu()
                react(target.media, action.reaction)
            }
        }
    }

    /** Sets or clears the active profile's reaction to a movie (SHR-PROD-20). */
    fun react(media: MediaPreview, reaction: Reaction) = viewModelScope.launch {
        val profileId = state.value.activeProfileId ?: return@launch
        val userId = (state.value.account as? AccountState.SignedIn)?.userId
        // Said at once; only a failed upload says more.
        showMessage(
            container.text(
                when {
                    state.value.reactionTo(media) == reaction -> R.string.reaction_cleared
                    reaction == Reaction.LOVED -> R.string.reaction_loved_saved
                    else -> R.string.reaction_not_for_me_saved
                },
            ),
        )
        val outcome = container.reactionRepository.toggle(profileId, userId, media, reaction)
        if (!outcome.synced) showMessage(container.text(R.string.reaction_not_synced))
    }

    /** Whose For You it is, and whether they can have one. */
    private data class ForYouAccess(val profileId: String?, val available: Boolean, val hasKey: Boolean)

    private val forYouAccess = state.map {
        ForYouAccess(
            it.activeProfileId,
            available = it.canReact && it.account is AccountState.SignedIn && container.recommendationRepository.available,
            hasKey = it.tmdbKeyInAccount,
        )
    }.distinctUntilChanged()

    /** The profile whose last refresh failed. */
    private val forYouFailedProfile = MutableStateFlow<String?>(null)

    private fun tasteStream(profileId: String) = combine(
        container.reactionRepository.reactions(profileId),
        container.libraryRepository.library(profileId),
        container.libraryRepository.progress(profileId),
    ) { reactions, library, progress -> tasteOf(reactions, library, progress, System.currentTimeMillis()) }

    /** Re-ranks on every reaction, finish, or save, from what is already on the device (SHR-PROD-20). */
    private fun observeForYou() = viewModelScope.launch {
        forYouAccess.flatMapLatest { access ->
            val profileId = access.profileId?.takeIf { access.available } ?: return@flatMapLatest flowOf(ForYouState())
            combine(
                tasteStream(profileId),
                container.recommendationRepository.pool(profileId),
                forYouFailedProfile,
            ) { taste, pool, failedProfile ->
                forYouState(
                    available = true,
                    hasKey = access.hasKey,
                    taste = taste,
                    candidates = pool?.candidates,
                    failed = failedProfile == profileId,
                    epochDay = java.time.LocalDate.now().toEpochDay(),
                )
            }.conflate().flowOn(Dispatchers.Default)
        }.collect { forYou -> mutableState.update { it.copy(forYou = forYou) } }
    }

    /**
     * Discover or Home came on screen, or the viewer pressed Retry ([force]).
     * The repository decides whether a new pool is due; most calls ask nothing.
     */
    fun refreshForYou(force: Boolean = false) = viewModelScope.launch {
        val access = forYouAccess.first()
        val profileId = access.profileId?.takeIf { access.available && access.hasKey } ?: return@launch
        val taste = withContext(Dispatchers.Default) { tasteStream(profileId).first() }
        if (!taste.enough) return@launch
        if (force) forYouFailedProfile.value = null
        container.recommendationRepository.refresh(profileId, taste.seeds, force)
            .onSuccess { fetched -> if (fetched) forYouFailedProfile.value = null }
            .onFailure { forYouFailedProfile.value = profileId }
    }

    private fun ContentMenuTarget.withCurrentProgress(progressRows: List<WatchProgress>): ContentMenuTarget {
        if (progress != null) return this
        val videoId = episode?.id ?: media.id.takeIf { media.type == MediaType.MOVIE }
        return copy(progress = videoId?.let { id -> progressRows.firstOrNull { it.videoId == id } })
    }

    private fun watchedProgress(target: ContentMenuTarget, profileId: String): WatchProgress {
        val videoId = target.progress?.videoId ?: target.episode?.id ?: target.media.id
        return WatchProgress(
            profileId = profileId,
            mediaKey = target.media.stableKey,
            videoId = videoId,
            positionMillis = 0,
            durationMillis = 0,
            completed = true,
            updatedAtEpochMillis = System.currentTimeMillis(),
            preview = target.media,
            episodeLabel = target.progress?.episodeLabel
                ?: target.episode?.let { episode ->
                    listOfNotNull(
                        episode.season?.let { season -> "S$season" },
                        episode.episode?.let { number -> "E$number" },
                        episode.title.takeIf(String::isNotBlank),
                    ).joinToString(" · ")
                },
        )
    }

    private suspend fun deleteProgressRow(
        target: ContentMenuTarget,
        profileId: String,
    ): String {
        val videoId = target.progress?.videoId ?: target.episode?.id ?: target.media.id
        container.libraryRepository.removeProgress(profileId, videoId)
        return videoId
    }

    /**
     * Start-over plays the saved video from zero without touching the
     * completed badge. Episodes resolve the saved videoId back to episode
     * metadata first; a failed resolution keeps the menu open in a retry
     * state instead of playing the wrong episode (MOB-CMP-09).
     */
    private suspend fun startFromBeginning(target: ContentMenuTarget) {
        val videoId = target.progress?.videoId
        if (target.media.type == MediaType.MOVIE && target.episode == null) {
            dismissContentMenu()
            openSources(target.media, startFromBeginning = true)
            return
        }
        target.episode?.let { episode ->
            dismissContentMenu()
            openSources(target.media, episode, startFromBeginning = true)
            return
        }
        if (videoId == null) return
        mutableState.update {
            it.copy(contentMenu = it.contentMenu.copy(target = target, resolving = true, resolutionError = false))
        }
        val episode = resolveEpisodeForVideo(target.media, videoId)
        if (episode == null) {
            mutableState.update {
                it.copy(contentMenu = it.contentMenu.copy(resolving = false, resolutionError = true))
            }
            return
        }
        dismissContentMenu()
        openSources(target.media, episode, startFromBeginning = true)
    }

    private suspend fun resolveEpisodeForVideo(media: MediaPreview, videoId: String): Episode? {
        val loaded = state.value.selectedDetail
            ?.takeIf { it.preview.stableKey == media.stableKey }
            ?.episodes
            ?.firstOrNull { it.id == videoId }
        if (loaded != null) return loaded
        loadDetail(media)
        val deadline = System.currentTimeMillis() + CONTENT_RESOLVE_TIMEOUT_MILLIS
        while (System.currentTimeMillis() < deadline) {
            delay(150)
            if (state.value.selectedDetail?.preview?.stableKey != media.stableKey) return null
            if (!state.value.refreshing) {
                return state.value.selectedDetail?.episodes?.firstOrNull { it.id == videoId }
            }
        }
        return null
    }

    fun loadDetail(media: MediaPreview) {
        detailJob?.cancel()
        detailJob = viewModelScope.launch {
            // A recently opened title renders complete metadata instantly; the
            // provider refresh below still lands behind it (SHR-ARC-13).
            val cached = recentlyLoadedDetails[media.stableKey]
            mutableState.update {
                it.copy(selectedDetail = cached ?: MediaDetail(media), refreshing = cached == null)
            }
            // Enrichment streams in independently of base metadata: sections
            // appear when ready without displacing the hero (TV-CNT-02).
            startDetailEnrichment(media)
            if (media.id.startsWith("fixture:")) {
                mutableState.update {
                    it.copy(
                        selectedDetail = MediaDetail(media, runtimeMinutes = 52, episodes = if (media.type.name == "SERIES") FixtureProviderClient.fixtureEpisodes() else emptyList()),
                        refreshing = false,
                    )
                }
                return@launch
            }
            val candidates = state.value.providers
                .filter(ProviderSubscription::enabled)
                .sortedWith(
                    compareBy<ProviderSubscription> { if (it.id in media.providerIds) 0 else 1 }
                        .thenBy(ProviderSubscription::sortOrder)
                        .thenBy(ProviderSubscription::id),
                )
            if (candidates.isEmpty()) {
                mutableState.update { it.copy(refreshing = false) }
                return@launch
            }
            // Progressive merge: each add-on's meta lands the moment it
            // resolves instead of gating the screen on the slowest provider
            // (SHR-PROD-04). A fresh detail request cancels this job, and the
            // stable-key checks keep late responses from touching it.
            var mergedAny = false
            supervisorScope {
                candidates.forEach { provider ->
                    launch {
                        runCatching {
                            val manifest = container.providerClient.manifest(provider.manifestUrl)
                            if (manifest !is ProviderResult.Success ||
                                !container.providerAggregator.supports(manifest.value, "meta", media.rawType, media.id)
                            ) {
                                return@launch
                            }
                            val result = container.providerClient.meta(provider.manifestUrl, provider.id, media.rawType, media.id)
                            if (result !is ProviderResult.Success<MediaDetail>) return@launch
                            mergedAny = true
                            mutableState.update { current ->
                                if (current.selectedDetail?.preview?.stableKey != media.stableKey) {
                                    current
                                } else {
                                    current.copy(selectedDetail = current.selectedDetail?.merge(result.value))
                                }
                            }
                        }
                    }
                }
            }
            mutableState.update { current ->
                if (current.selectedDetail?.preview?.stableKey != media.stableKey) {
                    current
                } else if (!mergedAny) {
                    current.copy(refreshing = false, message = "No metadata provider could load this title.")
                } else {
                    current.copy(refreshing = false)
                }
            }
            state.value.selectedDetail
                ?.takeIf { it.preview.stableKey == media.stableKey }
                ?.let {
                    recentlyLoadedDetails[media.stableKey] = it
                    container.providerMetadataRepository.rememberEpisodes(media, it.episodes)
                }
        }
    }

    /**
     * Cache-first enrichment flow (SHR-ARC-06/13): Room content renders
     * immediately, the TTL-gated refresh lands behind it, and a retryable
     * failure surfaces only inside the affected sections (SHR-PROD-04).
     * Cloud-less builds stay silent — enrichment is additive, never required.
     */
    private fun startDetailEnrichment(media: MediaPreview, force: Boolean = false) {
        val repository = container.detailEnrichmentRepository
        if (repository == null || media.id.startsWith("fixture:")) return
        val mediaKey = media.enrichmentMediaKey()
        val activeKey = media.stableKey
        fun isCurrent(state: AppUiState) = state.selectedDetail?.preview?.stableKey == activeKey
        enrichmentJob?.cancel()
        enrichmentJob = viewModelScope.launch {
            mutableState.update {
                if (isCurrent(it)) {
                    it.copy(detailEnrichmentLoading = true, detailEnrichmentFailed = false)
                } else {
                    it
                }
            }
            // Cache-first: the observe collector renders Room content as soon
            // as it exists, while the TTL-gated refresh lands behind it. The
            // collector keeps running until the next detail opens or the
            // screen closes, so the refresh's upsert re-emits the fresh row.
            val observe = launch {
                repository.observe(mediaKey).collect { cached ->
                    mutableState.update { current ->
                        if (isCurrent(current)) current.copy(detailEnrichment = cached) else current
                    }
                }
            }
            val refresh = launch {
                val result = repository.refresh(media, force = force)
                mutableState.update { current ->
                    if (!isCurrent(current)) return@update current
                    result.fold(
                        onSuccess = { current.copy(detailEnrichmentLoading = false, detailEnrichmentFailed = false) },
                        onFailure = { error ->
                            when (error) {
                                // No cloud in this build: enrichment simply stays absent.
                                is CloudNotConfiguredException ->
                                    current.copy(detailEnrichmentLoading = false)
                                else ->
                                    current.copy(detailEnrichmentLoading = false, detailEnrichmentFailed = true)
                            }
                        },
                    )
                }
            }
            refresh.join()
            observe.join()
        }
    }

    /** Force-reloads enrichment for the open detail after a failed attempt. */
    fun retryDetailEnrichment() {
        val media = state.value.selectedDetail?.preview ?: return
        startDetailEnrichment(media, force = true)
    }

    /**
     * Credential changes (artwork TMDB key, integration credentials, enabled
     * rating sources) change what the edge would return; the 12h cache would
     * otherwise keep serving stale empty sections (SHR-ARC-05). Drops the
     * cache and force-refreshes the open detail so sections recover at once
     * (SHR-PROD-04). Absent when the build has no cloud.
     */
    private suspend fun invalidateDetailEnrichment() {
        container.detailEnrichmentRepository?.let { repository ->
            runCatching { repository.invalidate() }
        }
        state.value.selectedDetail?.preview?.let { startDetailEnrichment(it, force = true) }
    }

    fun refreshArtworkKeyStatus() = viewModelScope.launch {
        val userId = (state.value.account as? AccountState.SignedIn)?.userId ?: return@launch
        refreshArtworkKeyStatus(userId)
    }

    private suspend fun refreshArtworkKeyStatus(userId: String) {
        mutableState.update { it.copy(artworkKeyStatusLoading = true) }
        val result = container.cloudSyncGateway.artworkProviderStatuses(userId)
        mutableState.update { current ->
            result.fold(
                onSuccess = { providers ->
                    current.copy(
                        artworkProviders = providers.sortedWith(compareBy({ it.sortOrder }, { it.provider.value })),
                        artworkKeyStatusLoading = false,
                        artworkProviderCatalogError = null,
                    )
                },
                onFailure = {
                    current.copy(
                        artworkKeyStatusLoading = false,
                        message = "Artwork providers could not be loaded. Try again.",
                        artworkProviderCatalogError = "Artwork providers could not be loaded. Try again.",
                    )
                },
            )
        }
    }

    fun saveArtworkKey(provider: ArtworkProviderId, apiKey: String) = viewModelScope.launch {
        val userId = (state.value.account as? AccountState.SignedIn)?.userId ?: return@launch
        val displayName = state.value.artworkProviders.firstOrNull { it.provider == provider }?.displayName ?: provider.value
        if (apiKey.trim().isBlank()) {
            showMessage("Paste a $displayName API key first.")
            return@launch
        }
        val result = container.cloudSyncGateway.saveArtworkKey(userId, provider, apiKey.trim())
        if (result.isSuccess) invalidateDetailEnrichment()
        result
            .onSuccess {
                mutableState.update { current ->
                    current.copy(
                        artworkProviders = current.artworkProviders.map {
                            if (it.provider == provider) it.copy(configured = true) else it
                        },
                        lastArtworkLookupFailures = current.lastArtworkLookupFailures - provider,
                    )
                }
                showMessage("$displayName artwork key saved.")
            }
            .onFailure { error ->
                showMessage(
                    when (error) {
                        is ArtworkKeyInvalidException ->
                            "The key was rejected by the provider. Check it and try again."
                        else -> "Could not save the $displayName artwork key. Try again."
                    },
                )
            }
    }

    fun deleteArtworkKey(provider: ArtworkProviderId) = viewModelScope.launch {
        val userId = (state.value.account as? AccountState.SignedIn)?.userId ?: return@launch
        val displayName = state.value.artworkProviders.firstOrNull { it.provider == provider }?.displayName ?: provider.value
        val result = container.cloudSyncGateway.deleteArtworkKey(userId, provider)
        if (result.isSuccess) invalidateDetailEnrichment()
        result
            .onSuccess {
                mutableState.update { current ->
                    current.copy(
                        artworkProviders = current.artworkProviders.map {
                            if (it.provider == provider) it.copy(configured = false) else it
                        },
                        lastArtworkLookupFailures = current.lastArtworkLookupFailures - provider,
                    )
                }
                showMessage("$displayName artwork key removed.")
            }
            .onFailure { showMessage("Could not remove the $displayName artwork key. Try again.") }
    }

    // ── Integrations (Settings) ──────────────────────────────────────────
    // Credentials travel to the encrypted server-side store and are never
    // returned; the client only ever sees connection state (SHR-PROD-06).

    fun refreshIntegrations() = viewModelScope.launch {
        mutableState.update { it.copy(integrationsLoading = true) }
        val userId = (state.value.account as? AccountState.SignedIn)?.userId
        if (userId == null) {
            mutableState.update { it.copy(integrations = emptyList(), integrationsLoading = false) }
            return@launch
        }
        container.integrationsGateway.statuses(userId)
            .onSuccess { statuses ->
                mutableState.update {
                    it.copy(integrations = statuses, integrationsLoading = false, integrationsFailed = false)
                }
            }
            .onFailure { error ->
                mutableState.update {
                    it.copy(
                        integrationsLoading = false,
                        integrationsFailed = error !is CloudNotConfiguredException,
                    )
                }
            }
    }

    fun saveIntegrationCredential(integration: String, credential: String) = viewModelScope.launch {
        val userId = (state.value.account as? AccountState.SignedIn)?.userId
        if (userId == null) {
            showMessage("Sign in to connect integrations.")
            return@launch
        }
        if (credential.isBlank()) {
            showMessage("Paste an API key first.")
            return@launch
        }
        val result = container.integrationsGateway.saveCredential(userId, integration, credential.trim())
        if (result.isSuccess) {
            invalidateDetailEnrichment()
            container.seekPreviewRepository.invalidate()
        }
        result
            .onSuccess {
                showMessage("Integration connected.")
                refreshIntegrations()
            }
            .onFailure { error ->
                showMessage(
                    when (error) {
                        is IntegrationInvalidCredentialException ->
                            "The key was rejected by the provider. Check it and try again."
                        is CloudNotConfiguredException ->
                            "Cloud services aren't configured for this build."
                        else -> "Could not save the key. Try again."
                    },
                )
            }
    }

    fun setIntegrationSources(integration: String, sources: List<String>) = viewModelScope.launch {
        val userId = (state.value.account as? AccountState.SignedIn)?.userId ?: return@launch
        val result = container.integrationsGateway.setEnabledSources(userId, integration, sources)
        if (result.isSuccess) invalidateDetailEnrichment()
        result
            .onSuccess { refreshIntegrations() }
            .onFailure { error ->
                if (error !is CloudNotConfiguredException) {
                    showMessage("Could not update the rating sources. Try again.")
                }
            }
    }

    fun removeIntegration(integration: String) = viewModelScope.launch {
        val userId = (state.value.account as? AccountState.SignedIn)?.userId ?: return@launch
        val result = container.integrationsGateway.removeCredential(userId, integration)
        if (result.isSuccess) {
            invalidateDetailEnrichment()
            container.seekPreviewRepository.invalidate()
        }
        result
            .onSuccess {
                showMessage("Integration removed.")
                refreshIntegrations()
            }
            .onFailure { error ->
                if (error !is CloudNotConfiguredException) {
                    showMessage("Could not remove the integration. Try again.")
                }
            }
    }

    fun openArtworkProviderKeyPage(providerId: ArtworkProviderId) {
        val entry = state.value.artworkProviders.firstOrNull { it.provider == providerId }
        val uri = entry?.keyPageUrl?.let { runCatching { URI(it) }.getOrNull() }
        val safe = uri?.takeIf {
            it.scheme.equals("https", ignoreCase = true) && !it.host.isNullOrBlank()
        }?.toString()
        mutableState.update {
            it.copy(
                configurationUrl = safe,
                message = if (safe == null) "The provider key page is unavailable." else it.message,
            )
        }
    }

    fun openArtworkEditor(media: MediaPreview) {
        val current = state.value
        val userId = (current.account as? AccountState.SignedIn)?.userId
        if (userId == null) {
            showMessage("Sign in to edit artwork.")
            return
        }
        val existing = current.artworkOverrides.firstOrNull { it.mediaKey == media.stableKey }
        val resolvedMedia = ArtworkResolver(
            current.artworkOverrides.associateBy { it.mediaKey },
        ).resolve(media).media
        viewModelScope.launch {
            val providerStatuses = if (current.artworkProviders.isNotEmpty()) {
                current.artworkProviders
            } else {
                val result = container.cloudSyncGateway.artworkProviderStatuses(userId)
                when {
                    result.isSuccess -> result.getOrNull()
                    result.exceptionOrNull() is CloudNotConfiguredException -> {
                        showMessage(ARTWORK_KEYS_NOT_CONFIGURED_MESSAGE)
                        return@launch
                    }
                    else -> null
                }
            }
            if (providerStatuses != null && providerStatuses.none { it.configured }) {
                showMessage(ARTWORK_KEYS_NOT_CONFIGURED_MESSAGE)
                return@launch
            }
            mutableState.update {
                it.copy(
                    artworkEditor = ArtworkEditorState(
                        media = resolvedMedia,
                        selectedPoster = existing?.poster,
                        selectedBackdrop = existing?.backdrop,
                        selectedLogo = existing?.logo,
                    ),
                )
            }
            val result = container.cloudSyncGateway.artworkCandidates(
                userId = userId,
                mediaKey = media.stableKey,
                name = media.name,
                releaseYear = media.releaseYear,
                mediaType = media.type,
            )
            mutableState.update { state ->
                val editor = state.artworkEditor?.takeIf { it.media.stableKey == media.stableKey }
                    ?: return@update state
                result.fold(
                    onSuccess = { candidates ->
                        val now = System.currentTimeMillis()
                        val failures = state.lastArtworkLookupFailures.toMutableMap()
                        candidates.providerResults.forEach { providerResult ->
                            if (providerResult.status == ArtworkLookupStatus.SUCCESS) {
                                failures.remove(providerResult.provider)
                            } else {
                                failures[providerResult.provider] = now
                            }
                        }
                        state.copy(
                            artworkEditor = editor.copy(
                                candidates = candidates,
                                loading = false,
                                error = null,
                            ),
                            lastArtworkLookupFailures = failures,
                        )
                    },
                    onFailure = { error ->
                        val keysMissing = error is ArtworkKeysNotConfiguredException ||
                            error is CloudNotConfiguredException
                        state.copy(
                            message = if (keysMissing) {
                                ARTWORK_KEYS_NOT_CONFIGURED_MESSAGE
                            } else {
                                state.message
                            },
                            artworkEditor = editor.copy(
                                loading = false,
                                error = if (keysMissing) {
                                    ARTWORK_KEYS_NOT_CONFIGURED_EDITOR_ERROR
                                } else {
                                    "Artwork lookup failed. Try again."
                                },
                            ),
                        )
                    },
                )
            }
        }
    }

    fun closeArtworkEditor() {
        mutableState.update { it.copy(artworkEditor = null) }
    }

    fun selectArtworkProvider(provider: ArtworkProviderId?) {
        mutableState.update { it.copy(artworkEditor = it.artworkEditor?.copy(providerFilter = provider)) }
    }

    fun selectArtworkPoster(asset: ArtworkAsset?) {
        mutableState.update { it.copy(artworkEditor = it.artworkEditor?.copy(selectedPoster = asset)) }
    }

    fun selectArtworkBackdrop(asset: ArtworkAsset?) {
        mutableState.update { it.copy(artworkEditor = it.artworkEditor?.copy(selectedBackdrop = asset)) }
    }

    fun selectArtworkLogo(asset: ArtworkAsset?) {
        mutableState.update { it.copy(artworkEditor = it.artworkEditor?.copy(selectedLogo = asset)) }
    }

    fun saveArtworkSelection() = viewModelScope.launch {
        val editor = state.value.artworkEditor ?: return@launch
        val profileId = state.value.activeProfileId ?: return@launch
        if (
            editor.selectedPoster == null &&
            editor.selectedBackdrop == null &&
            editor.selectedLogo == null
        ) {
            showMessage("Choose a poster, backdrop, or logo first.")
            return@launch
        }
        val override = ArtworkOverride(
            profileId = profileId,
            mediaKey = editor.media.stableKey,
            poster = editor.selectedPoster,
            backdrop = editor.selectedBackdrop,
            logo = editor.selectedLogo,
            updatedAtEpochMillis = System.currentTimeMillis(),
        )
        val userId = (state.value.account as? AccountState.SignedIn)?.userId ?: return@launch
        container.cloudSyncGateway.saveArtworkOverride(userId, override)
            .onSuccess {
                container.accountSync.rememberArtworkOverride(override)
                mutableState.update { current ->
                    current.copy(
                        artworkOverrides = (current.artworkOverrides.filterNot { it.mediaKey == override.mediaKey } + override),
                        artworkEditor = null,
                    )
                }
                showMessage("Artwork updated.")
            }
            .onFailure { showMessage("Could not save artwork. Try again.") }
    }

    /** Whether the cloud's TMDB lookups exist; cast also needs [AppUiState.tmdbKeyInAccount]. */
    val personPagesAvailable: Boolean get() = container.personCreditsRepository.available

    /** Opens a cast or crew member's titles above the current details page (MOB-SRCH-01). */
    fun openPerson(credit: com.lamphaus.core.model.PersonCredit) {
        val personId = credit.personId ?: return
        val origin = state.value.selectedDetail?.preview ?: return
        mutableState.update {
            it.copy(personPage = PersonPageState(personId, credit.name, credit.profileUrl, origin))
        }
        loadPerson(personId)
    }

    fun retryPerson() {
        val page = state.value.personPage ?: return
        mutableState.update { it.copy(personPage = page.copy(loading = true, failed = false)) }
        loadPerson(page.personId)
    }

    private fun loadPerson(personId: String) {
        personJob?.cancel()
        personJob = viewModelScope.launch {
            val result = container.personCreditsRepository.filmography(personId)
            mutableState.update { current ->
                val page = current.personPage?.takeIf { it.personId == personId } ?: return@update current
                current.copy(
                    personPage = result.fold(
                        onSuccess = { filmography ->
                            page.copy(
                                filmography = filmography,
                                name = filmography.name.ifBlank { page.name },
                                profileUrl = filmography.profileUrl ?: page.profileUrl,
                                loading = false,
                                failed = false,
                            )
                        },
                        onFailure = { page.copy(loading = false, failed = true) },
                    ),
                )
            }
        }
    }

    /** Back from the person page: its origin details page is still underneath. */
    fun closePerson() {
        personJob?.cancel()
        mutableState.update { it.copy(personPage = null) }
    }

    /** Opens one of the person's titles; Back returns to the person page. */
    fun openPersonTitle(media: MediaPreview) {
        mutableState.update { current ->
            current.copy(personPage = current.personPage?.copy(showingTitle = true))
        }
        loadDetail(media)
    }

    /** Back from a title opened from the person page: show the person again over its origin. */
    fun returnToPerson() {
        val page = state.value.personPage ?: return
        mutableState.update { it.copy(personPage = page.copy(showingTitle = false)) }
        loadDetail(page.origin)
    }

    fun clearDetail() {
        detailJob?.cancel()
        enrichmentJob?.cancel()
        mutableState.update {
            it.copy(
                selectedDetail = null,
                personPage = null,
                refreshing = false,
                detailEnrichment = null,
                detailEnrichmentLoading = false,
                detailEnrichmentFailed = false,
            )
        }
    }

    /** The route can change between visits (a receiver switched on), so each list re-reads it. */
    private fun refreshPlaybackCapabilities() {
        if (!state.value.sourceFit) return
        viewModelScope.launch {
            val capabilities = container.playbackCapabilityProbe.capabilities()
            mutableState.update { it.copy(playbackCapabilities = capabilities) }
        }
    }

    /** Loads every compatible stream provider. This intentionally does not select or launch a source. */
    fun openSources(media: MediaPreview, episode: Episode? = null, startFromBeginning: Boolean = false) {
        sourceJob?.cancel()
        refreshPlaybackCapabilities()
        sourceJob = viewModelScope.launch {
            // Stress titles go through the real source picker so long, slow
            // source lists can be measured; other fixtures auto-play.
            val stressSourceTitle = BuildConfig.BENCHMARK_STRESS &&
                media.id.startsWith(FixtureProviderClient.STRESS_ID_PREFIX)
            if (media.id.startsWith("fixture:") && !stressSourceTitle) {
                if (BuildConfig.BENCHMARK_FIXTURES) {
                    val uri = container.benchmarkMediaUri()
                    mutableState.update {
                        it.copy(playbackRequest = PlaybackRequest(
                            mediaKey = media.stableKey,
                            videoId = episode?.id ?: media.id,
                            title = media.name,
                            preview = media,
                            source = PlaybackSource(uri = uri, mimeType = "video/mp4"),
                        ))
                    }
                    return@launch
                }
                showMessage("Fixture artwork has no media source. Install a stream add-on to play content.")
                return@launch
            }
            val videoId = episode?.id ?: media.id
            mutableState.update {
                it.copy(
                    refreshing = true,
                    sourcePicker = SourcePickerState(
                        media = media,
                        episode = episode,
                        startFromBeginning = startFromBeginning,
                    ),
                )
            }
            val embedded = episode?.streams.orEmpty().ifEmpty {
                if (episode == null) state.value.selectedDetail?.embeddedStreams.orEmpty() else emptyList()
            }
            if (embedded.isNotEmpty()) {
                val providerNames = state.value.providers.associate { it.id to it.displayName }
                mutableState.update {
                    it.copy(
                        refreshing = false,
                        sourcePicker = SourcePickerState(
                            media = media,
                            episode = episode,
                            startFromBeginning = startFromBeginning,
                            sources = embedded,
                            providerLabels = embedded.associate { source ->
                                source.providerId to (providerNames[source.providerId] ?: source.providerId)
                            },
                            loading = false,
                        ),
                    )
                }
                return@launch
            }
            PerfTrace.spanSuspend(PerfTrace.SOURCE_RESOLUTION) {
                val enabledProviders = state.value.providers
                    .filter(ProviderSubscription::enabled)
                    .sortedBy(ProviderSubscription::sortOrder)
                if (enabledProviders.isEmpty()) {
                    mutableState.update { it.copy(refreshing = false, sourcePicker = null) }
                    showMessage("Install a stream add-on to play this title.")
                    return@launch
                }
                // Each add-on's sources appear as soon as it answers, merged in
                // add-on order; the slowest add-on no longer gates the list.
                val providerOrder = enabledProviders.map(ProviderSubscription::id)
                val labels = enabledProviders.associate { it.id to it.displayName }
                val outcomes = mutableMapOf<String, SourceProviderOutcome>()
                fun publishSources() {
                    val sources = mergeSourcesInProviderOrder(providerOrder, outcomes)
                    val pending = providerOrder.count { it !in outcomes }
                    val failures = outcomes.mapNotNull { (id, outcome) ->
                        (outcome as? SourceProviderOutcome.Failed)?.let { id to it.message }
                    }.toMap()
                    mutableState.update { current ->
                        current.copy(
                            refreshing = pending > 0,
                            sourcePicker = current.sourcePicker?.copy(
                                sources = sources,
                                providerLabels = labels,
                                failures = failures,
                                pendingProviderCount = pending,
                                loading = pending > 0 && sources.isEmpty(),
                            ),
                        )
                    }
                }
                publishSources()
                supervisorScope {
                    enabledProviders.forEach { subscription ->
                        launch {
                            val manifest = container.providerClient.manifest(subscription.manifestUrl)
                            val outcome = when {
                                manifest !is ProviderResult.Success -> SourceProviderOutcome.Failed(
                                    "${subscription.displayName} is unavailable.",
                                    supportsStreams = false,
                                )
                                !container.providerAggregator.supports(manifest.value, "stream", media.rawType, videoId) ->
                                    SourceProviderOutcome.Unsupported
                                else -> when (
                                    val result = container.providerClient.streams(
                                        subscription.manifestUrl,
                                        subscription.id,
                                        media.rawType,
                                        videoId,
                                    )
                                ) {
                                    is ProviderResult.Success -> SourceProviderOutcome.Streams(result.value)
                                    is ProviderResult.Failure -> SourceProviderOutcome.Failed(
                                        result.safeMessage,
                                        supportsStreams = true,
                                    )
                                }
                            }
                            outcomes[subscription.id] = outcome
                            publishSources()
                        }
                    }
                }
                val anySupported = outcomes.values.any { outcome ->
                    outcome is SourceProviderOutcome.Streams ||
                        (outcome is SourceProviderOutcome.Failed && outcome.supportsStreams)
                }
                if (!anySupported) {
                    showMessage("No installed add-on supports sources for this title.")
                }
            }
        }
    }

    fun selectSourceProvider(providerId: String?) = mutableState.update {
        it.copy(sourcePicker = it.sourcePicker?.selectProvider(providerId))
    }

    /** Resolves one explicit source. Direct HTTPS is internal; everything else is handed off explicitly. */
    fun playSource(source: StreamCandidate) {
        val picker = state.value.sourcePicker ?: return
        sourceJob?.cancel()
        sourceJob = viewModelScope.launch {
            when (val resolution = resolveSource(source, BuildConfig.DEBUG)) {
                is SourceResolution.Internal -> {
                    mutableState.update { it.copy(sourcePicker = it.sourcePicker?.copy(loading = true)) }
                    val videoId = picker.episode?.id ?: picker.media.id
                    // Add-on subtitles are fetched by the player while it opens,
                    // so picking a source responds at once.
                    val existingProgress = state.value.progress.firstOrNull { it.videoId == videoId }
                    val start = when {
                        picker.startFromBeginning -> 0
                        // Completed content restarts from the beginning; the
                        // completed badge itself survives until Mark unwatched.
                        existingProgress?.completed == true -> 0
                        else -> existingProgress?.positionMillis ?: 0
                    }
                    val episode = picker.episode
                    val episodeQueue = state.value.selectedDetail
                        ?.takeIf { it.preview.stableKey == picker.media.stableKey }
                        ?.episodes
                        .orEmpty()
                        .playbackQueueAround(episode)
                        .map { queued ->
                            // Stills stay: the next-episode card shows them. Only the
                            // long synopses are dropped to keep the launch data small.
                            queued.copy(
                                overview = null,
                                streams = queued.streams
                                    .filter(StreamCandidate::isPlayableInternally)
                                    .take(8)
                                    .map(StreamCandidate::compactForPlaybackQueue),
                            )
                        }
                    val episodeLabel = episode?.let { ep ->
                        listOfNotNull(
                            ep.season?.let { season -> "S$season" },
                            ep.episode?.let { number -> "E$number" },
                            ep.title.takeIf { it.isNotBlank() },
                        ).joinToString(" · ")
                    }
                    mutableState.update { current ->
                        if (current.sourcePicker?.media?.stableKey != picker.media.stableKey) current
                        else current.copy(
                            playbackRequest = PlaybackRequest(
                                mediaKey = picker.media.stableKey,
                                videoId = videoId,
                                title = picker.media.name,
                                subtitle = episodeLabel,
                                artworkUrl = picker.media.backgroundUrl ?: picker.media.posterUrl,
                                preview = picker.media,
                                source = PlaybackSource(
                                    uri = resolution.url,
                                    mimeType = source.mimeType ?: resolution.url.inferMimeType(),
                                    headers = source.headers,
                                    subtitles = source.subtitles,
                                ),
                                startPositionMillis = start,
                                episode = episode,
                                nextEpisode = episodeQueue.nextEpisodeAfter(episode),
                                episodeQueue = episodeQueue,
                                sourceProviderId = source.providerId,
                                sourceBingeGroup = source.bingeGroup,
                                sourceLabel = source.closenessLabel(),
                                addonSubtitles = AddonSubtitleLookup(
                                    videoId = videoId,
                                    videoHash = source.videoHash,
                                    videoSize = source.videoSize,
                                    filename = source.filename,
                                ),
                            ),
                            sourcePicker = null,
                        )
                    }
                }
                is SourceResolution.External -> mutableState.update { it.copy(externalPlaybackUrl = resolution.uri) }
                is SourceResolution.Unsupported -> showMessage(resolution.message)
            }
        }
    }

    fun closeSourcePicker() {
        sourceJob?.cancel()
        mutableState.update { it.copy(sourcePicker = null, refreshing = false) }
    }

    fun playbackLaunchHandled() = mutableState.update { it.copy(playbackRequest = null, externalPlaybackUrl = null) }

    fun configurationLaunchHandled() = mutableState.update { it.copy(configurationUrl = null) }

    private var pairingPollJob: Job? = null

    fun createPairingSession() {
        pairingPollJob?.cancel()
        pairingPollJob = viewModelScope.launch {
            CloudLog.i("tv.pairing creating session…")
            container.pairingGateway.createPairingSession(PAIRING_DEVICE_LABEL, container.pairingDeviceKey).onSuccess { session ->
                mutableState.update { it.copy(pairingSession = session) }
                pollForDeviceGrant(session)
            }.onFailure {
                CloudLog.e("tv.pairing createPairingSession failed — QR unavailable", it)
                showMessage(it.message ?: "Pairing is temporarily unavailable.")
            }
        }
    }

    /**
     * F3 "pairing sticks" guardrails: network errors never break the loop —
     * we simply poll again. Only a granted grant completes sign-in; a
     * terminal Expired/Consumed answer regenerates a fresh QR immediately
     * instead of polling a dead session until the local timer expires.
     */
    private suspend fun pollForDeviceGrant(session: PairingSession) {
        val supabase = container.supabase ?: return
        while (currentCoroutineContext().isActive) {
            delay(PAIRING_POLL_MILLIS)
            if (state.value.account is AccountState.SignedIn) return
            val remaining = session.expiresAtEpochMillis - System.currentTimeMillis()
            if (remaining <= 0) {
                CloudLog.i("tv.pairing session=${session.id} expired — regenerating QR")
                createPairingSession()
                return
            }
            when (val grant = container.pairingGateway.exchangeDeviceGrant(session.id).getOrNull()) {
                is DeviceGrant.Granted -> {
                    CloudLog.i("tv.pairing GRANT received for device=${grant.deviceId} — signing in")
                    completeDeviceSignIn(supabase, grant)
                    return
                }
                DeviceGrant.Expired -> {
                    CloudLog.i("tv.pairing session=${session.id} expired server-side — regenerating QR")
                    createPairingSession()
                    return
                }
                DeviceGrant.Consumed -> {
                    CloudLog.i("tv.pairing session=${session.id} consumed — regenerating QR")
                    showMessage("That pairing code was already used. Scan the fresh code to try again.")
                    createPairingSession()
                    return
                }
                DeviceGrant.Pending, null -> CloudLog.d(
                    "tv.pairing pending (session expires in ${remaining / 1000}s)",
                ) // keep polling through hiccups
            }
        }
    }

    /**
     * Consumes the single-use grant immediately: verifyEmailOtp mints the
     * TV's own GoTrue session (persisted by the SDK; refresh tokens never
     * expire by default). Persisting the device ID is enough — the lifecycle
     * collector is the SINGLE writer for register_device_session (it retries
     * with backoff), binding devices.auth_session_id so revocation can later
     * kill exactly this TV (F6).
     */
    private suspend fun completeDeviceSignIn(supabase: SupabaseClient, grant: DeviceGrant.Granted) {
        runCatching<Unit> {
            CloudLog.i("tv.pairing exchanging OTP for a TV session (email=${CloudLog.sanitize("""{"email":"${grant.email}"}""")})")
            supabase.auth.verifyEmailOtp(OtpType.Email.MAGIC_LINK, grant.email, grant.otp)
            CloudLog.i("tv.pairing OTP verified — TV session minted, binding device…")
            container.preferences.setPairingDeviceId(grant.deviceId)
            CloudLog.i("tv.pairing device=${grant.deviceId} pairing session persisted")
        }.onFailure {
            CloudLog.e("tv.pairing sign-in after grant failed (device=${grant.deviceId})", it)
            showMessage("The TV was claimed, but signing in failed. Refresh the QR and try again.")
        }
    }

    fun claimPairingSession(code: String) = viewModelScope.launch {
        container.pairingGateway.claimPairingSession(code.trim()).onSuccess {
            CloudLog.i("mobile.pairing claim succeeded (code=$code) — TV will sign in on its next poll")
            showMessage("TV paired successfully.")
        }.onFailure {
            CloudLog.e("mobile.pairing claim failed (code=$code)", it)
            showMessage(it.message ?: "The pairing code is invalid or expired.")
        }
    }

    private var devicesLoadedOnce = false

    fun loadDevices() {
        if (devicesLoadedOnce && state.value.pairedDevices.isNotEmpty()) return
        viewModelScope.launch {
            container.pairingGateway.listDevices().onSuccess { devices ->
                devicesLoadedOnce = true
                mutableState.update { it.copy(pairedDevices = devices) }
            }.onFailure {
                CloudLog.w("settings.devices load failed — leaving section empty", it)
            }
        }
    }

    fun revokeDevice(deviceId: String, label: String) = viewModelScope.launch {
        container.pairingGateway.revokeDevice(deviceId).onSuccess {
            CloudLog.i("settings.devices revoke succeeded (device=$deviceId)")
            mutableState.update { current ->
                current.copy(pairedDevices = current.pairedDevices.filterNot { it.id == deviceId })
            }
            showMessage("$label disconnected. It will return to its pairing screen.")
        }.onFailure {
            CloudLog.e("settings.devices revoke failed (device=$deviceId)", it)
            showMessage(it.message ?: "Disconnecting failed. Try again.")
        }
    }

    fun deleteAccount() = viewModelScope.launch {
        container.accountGateway.deleteAccount().onSuccess {
            CloudLog.i("settings.account deleted — wiping local cache, session cleared")
            // Cloud rows are gone (cascade); without this the stale Room data
            // would suppress createInitialProfile for the next registration
            // and leak the old account's content into it via seeding.
            container.libraryRepository.clearLocalAccountData()
            container.preferences.clearPersonalHistory()
            container.viewingLogRepository.clear()
            container.preferences.setActiveProfile(null)
            container.preferences.setPairingDeviceId(null)
            container.preferences.setLocalDataOwner(null)
            devicesLoadedOnce = false
            mutableState.update(AppUiState::clearAccountData)
            showMessage("Your account and all cloud data were deleted.")
        }.onFailure {
            CloudLog.e("settings.account delete failed", it)
            showMessage(it.message ?: "Account deletion failed. Try again.")
        }
    }

    fun setTheme(theme: ThemePreference) = viewModelScope.launch {
        container.preferences.setTheme(theme)
        pushSyncedSettings()
    }

    fun setDynamicColor(enabled: Boolean) = viewModelScope.launch {
        container.preferences.setDynamicColor(enabled)
        pushSyncedSettings()
    }

    fun setBackgroundArtworkEnabled(enabled: Boolean) = viewModelScope.launch {
        container.preferences.setBackgroundArtwork(enabled)
    }

    fun setTvHomeLayout(layout: TvHomeLayout) = viewModelScope.launch {
        container.preferences.setTvHomeLayout(layout.name)
    }

    fun setTvNavigationStyle(style: TvNavigationStyle) = viewModelScope.launch {
        container.preferences.setTvNavigationStyle(style.name)
    }

    fun setTvBlackBackground(enabled: Boolean) = viewModelScope.launch {
        container.preferences.setTvBlackBackground(enabled)
    }

    fun setTvPageTransitions(enabled: Boolean) = viewModelScope.launch {
        container.preferences.setTvPageTransitions(enabled)
    }

    /** Device-local TV opt-in for the idle ambient (TV-AMB-01). */
    fun setTvIdleAmbient(enabled: Boolean) = viewModelScope.launch {
        container.preferences.setTvIdleAmbient(enabled)
    }

    fun setTvIdleAmbientMinutes(minutes: Int) = viewModelScope.launch {
        container.preferences.setTvIdleAmbientMinutes(minutes)
    }

    fun setTrailersEnabled(enabled: Boolean) = viewModelScope.launch {
        container.preferences.setTrailers(enabled)
    }

    /** Home and Discover reload through the catalog refresh fingerprint. */
    fun setHideUnreleased(enabled: Boolean) = viewModelScope.launch {
        container.preferences.setHideUnreleased(enabled)
    }

    fun setSourceFit(enabled: Boolean) = viewModelScope.launch {
        container.preferences.setSourceFit(enabled)
    }

    fun setSeriesRecap(enabled: Boolean) = viewModelScope.launch {
        container.preferences.setSeriesRecap(enabled)
    }

    fun setPickedForYou(enabled: Boolean) = viewModelScope.launch {
        container.preferences.setPickedForYou(enabled)
    }

    fun setFitsTonight(enabled: Boolean) = viewModelScope.launch {
        container.preferences.setFitsTonight(enabled)
    }

    fun setGoogleTvHome(enabled: Boolean) = viewModelScope.launch {
        container.preferences.setGoogleTvHome(enabled)
    }

    /**
     * Opens the title behind a Google TV home card (TV-HOME-01). A cold launch
     * waits briefly for progress to load; the title comes from the progress
     * snapshot the card was published from.
     */
    fun openWatchNext(mediaKey: String) {
        viewModelScope.launch {
            val media = withTimeoutOrNull(WATCH_NEXT_OPEN_WAIT_MILLIS) {
                state.map { current ->
                    current.progress.firstOrNull { it.mediaKey == mediaKey }?.preview
                        ?: current.upNext.firstOrNull { it.media.stableKey == mediaKey }?.media
                }.filterNotNull().first()
            } ?: return@launch
            loadDetail(media)
        }
    }

    /**
     * Opens a title from a notification or widget link (MOB-NOT-05). Only
     * titles this profile already follows open, found in Library, Continue
     * Watching, or up next, so a crafted link cannot inject arbitrary
     * metadata; anything else is ignored.
     */
    fun openFollowedTitle(mediaKey: String) {
        viewModelScope.launch {
            val media = withTimeoutOrNull(WATCH_NEXT_OPEN_WAIT_MILLIS) {
                state.map { current ->
                    current.library.firstOrNull { it.mediaKey == mediaKey }?.preview
                        ?: current.progress.firstOrNull { it.mediaKey == mediaKey }?.preview
                        ?: current.upNext.firstOrNull { it.media.stableKey == mediaKey }?.media
                }.filterNotNull().first()
            } ?: return@launch
            clearDetail()
            loadDetail(media)
        }
    }

    /** Device-local opt-in for new-episode notifications (SHR-PROD-16). */
    fun setNewEpisodeAlerts(enabled: Boolean) = viewModelScope.launch {
        container.preferences.setNewEpisodeAlerts(enabled)
    }

    /** "Not now" on the new-episode invitation: it never shows again (MOB-NOT-02). */
    fun dismissNewEpisodePrompt() = viewModelScope.launch {
        container.preferences.answerNewEpisodePrompt()
    }

    fun setBedtimeMinutes(minutes: Int) = viewModelScope.launch {
        container.preferences.setBedtimeMinutes(minutes)
    }

    /**
     * A playable trailer for [media], at most [maxHeight] tall. Trailer ids
     * come from the catalog item, then the loaded detail, then the first
     * provider whose metadata names any; the repository resolves the stream.
     * [refresh] is a viewer's retry and skips the cached result.
     */
    suspend fun trailerSource(media: MediaPreview, maxHeight: Int, refresh: Boolean = false): TrailerSource? {
        val ids = trailerIds(media)
        if (ids.isEmpty()) return null
        return container.trailerRepository.source(ids, maxHeight, refresh)
    }

    /** A resolved stream that failed to play is extracted afresh next time. */
    fun forgetTrailerSource(source: TrailerSource) = container.trailerRepository.forget(source)

    private suspend fun trailerIds(media: MediaPreview): List<String> {
        media.trailerYtIds.takeIf { it.isNotEmpty() }?.let { return it }
        val detail = state.value.selectedDetail?.takeIf { it.preview.stableKey == media.stableKey }
            ?: recentlyLoadedDetails[media.stableKey]
        detail?.preview?.trailerYtIds?.takeIf { it.isNotEmpty() }?.let { return it }
        if (media.id.startsWith("fixture:")) return emptyList()
        trailerIdsByKey[media.stableKey]?.let { return it }
        val ids = providerMeta(media) { it.preview.trailerYtIds.isNotEmpty() }?.preview?.trailerYtIds.orEmpty()
        if (ids.isNotEmpty()) trailerIdsByKey[media.stableKey] = ids
        return ids
    }

    /** The first provider metadata for [media] that satisfies [wanted] (see ProviderMetadataRepository). */
    private suspend fun providerMeta(media: MediaPreview, wanted: (MediaDetail) -> Boolean): MediaDetail? =
        container.providerMetadataRepository.findMeta(media, wanted)

    /** A series' episodes: the loaded detail, else provider metadata (kept for a few hours). */
    private suspend fun seriesEpisodes(media: MediaPreview): List<Episode> {
        (state.value.selectedDetail?.takeIf { it.preview.stableKey == media.stableKey }
            ?: recentlyLoadedDetails[media.stableKey])
            ?.episodes?.takeIf { it.isNotEmpty() }?.let { return it }
        return container.providerMetadataRepository.getSeriesEpisodes(media)
    }

    /**
     * Continue Watching "up next" (Nuvio): for each series the viewer recently
     * finished an episode of, the episode after it, counting down when it has
     * not aired yet. Rebuilt whenever progress or dismissals change.
     */
    private fun observeUpNext() = viewModelScope.launch {
        // Home's first rows take the add-on connections first (QA-08).
        state.first { !it.initialContentLoading }
        state.map { it.progress to it.upNextDismissed }
            .distinctUntilChanged()
            .collectLatest { (progress, dismissed) ->
                // Progress lands in bursts (sync, playback pulses); settle first.
                delay(UP_NEXT_SETTLE_MILLIS)
                val items = computeUpNext(progress, dismissed, System.currentTimeMillis(), ::seriesEpisodes)
                mutableState.update { it.copy(upNext = items) }
            }
    }

    fun setKenBurnsEnabled(enabled: Boolean) = viewModelScope.launch {
        container.preferences.setKenBurnsEnabled(enabled)
        pushSyncedSettings()
    }

    fun changeArtworkKeyStorageMode(enabled: Boolean) = viewModelScope.launch {
        val userId = (state.value.account as? AccountState.SignedIn)?.userId
        if (userId == null) {
            showMessage("Sign in before changing artwork key storage.")
            return@launch
        }
        if (state.value.artworkStorageModeChanging) return@launch

        mutableState.update { it.copy(artworkStorageModeChanging = true) }
        val result = container.artworkStorageModeGateway.changeLocalOnlyMode(userId, enabled)
        result.fold(
            onSuccess = {
                mutableState.update { current ->
                    current.copy(
                        artworkStorageModeChanging = false,
                        artworkProviders = current.artworkProviders.map { it.copy(configured = false) },
                        lastArtworkLookupFailures = emptyMap(),
                    )
                }
                refreshArtworkKeyStatus(userId)
                showMessage(
                    if (enabled) {
                        "Local-only artwork keys enabled. Add your keys on this device."
                    } else {
                        "Local-only artwork keys disabled. Add keys for cloud artwork lookups."
                    },
                )
            },
            onFailure = {
                mutableState.update {
                    it.copy(
                        artworkStorageModeChanging = false,
                        message = "Could not switch artwork key storage. Some keys may already have been deleted; check your provider settings and try again.",
                    )
                }
            },
        )
    }

    fun setDiagnostics(consent: DiagnosticsConsent) = viewModelScope.launch {
        container.preferences.setDiagnostics(consent.copy(updatedAtEpochMillis = System.currentTimeMillis()))
        // Diagnostics backends are being replaced alongside the Supabase migration;
        // consent is persisted now and honored by whichever provider lands next.
        pushSyncedSettings()
    }

    fun setSpoilerProtection(settings: SpoilerProtectionSettings) = viewModelScope.launch {
        container.preferences.setSpoilerProtection(settings)
        pushSyncedSettings()
    }

    fun setPlaybackSettings(settings: PlaybackSettings) = viewModelScope.launch {
        container.preferences.setPlaybackSettings(settings)
    }

    // Frame-rate hint applies live via applyDeviceConfigToSession; audio output,
    // decoder priority, downmix, and Dolby Vision rebuild the idle session player
    // when the next playback connects (LamphausPlaybackService).
    fun setDevicePlaybackConfig(config: DevicePlaybackConfig) = viewModelScope.launch {
        container.preferences.setDevicePlayback(config)
    }

    fun setProfilePlaybackPreferences(preferences: ProfilePlaybackPreferences) = viewModelScope.launch {
        val profileId = state.value.activeProfileId ?: return@launch
        val saved = preferences.copy(updatedAtEpochMillis = System.currentTimeMillis())
        container.playbackPreferencesRepository.saveProfilePreferences(profileId, saved)
        mutableState.update { current ->
            if (current.activeProfileId == profileId) current.copy(profilePlaybackPreferences = saved) else current
        }
    }



    fun dismissMessage() = mutableState.update { it.copy(message = null, messageAction = null) }

    /** The snackbar's action was chosen (MOB-CMP-05). */
    fun performMessageAction(action: MessageAction) {
        when (action) {
            is MessageAction.RestoreRecap -> viewModelScope.launch { container.preferences.setRecapDismissedMonth(null) }
        }
    }

    /**
     * Last month's private recap for the active profile (SHR-PROD-17), from
     * the device-local viewing log and finished progress. Rebuilt when the
     * profile, the setting, a dismissal, the log, or progress changes.
     */
    private fun observeMonthlyRecap() = viewModelScope.launch {
        state.map { Triple(it.activeProfileId, it.engagement.monthlyRecap, it.engagement.recapDismissedMonth) }
            .distinctUntilChanged()
            .flatMapLatest { (profileId, enabled, dismissed) ->
                if (profileId == null || !enabled) {
                    flowOf(null)
                } else {
                    val zone = java.time.ZoneId.systemDefault()
                    val lastMonth = java.time.YearMonth.now(zone).minusMonths(1)
                    combine(
                        container.viewingLogRepository.getMonthStream(profileId, lastMonth),
                        state.map { it.progress }.distinctUntilChanged(),
                    ) { watched, progress ->
                        com.lamphaus.core.model.monthlyRecap(System.currentTimeMillis(), zone, watched, progress, dismissed)
                    }
                }
            }
            .collectLatest { recap -> mutableState.update { it.copy(monthlyRecap = recap) } }
    }

    /** Hides last month's recap, with Undo in the snackbar (MOB-CMP-05). */
    fun dismissRecap(month: String, message: String) = viewModelScope.launch {
        container.preferences.setRecapDismissedMonth(month)
        mutableState.update { it.copy(message = message, messageAction = MessageAction.RestoreRecap(month)) }
    }

    /** Device-local: Settings → Browsing → Monthly recap (SHR-PROD-17). */
    fun setMonthlyRecap(enabled: Boolean) = viewModelScope.launch {
        container.preferences.setMonthlyRecap(enabled)
    }

    private fun requestProviderConfiguration(address: String, providerName: String) {
        val configurationUrl = address.providerConfigurationUrl()
        if (configurationUrl == null) {
            showMessage("$providerName needs browser setup, but its configuration page is invalid.")
            return
        }
        mutableState.update {
            it.copy(
                configurationUrl = configurationUrl,
                message = "Finish $providerName setup in the browser, then choose Install.",
            )
        }
    }

    private fun refreshCatalogs(force: Boolean = false) {
        val current = state.value
        val account = current.account as? AccountState.SignedIn
        if (account == null) {
            homeLog("refresh skipped: account signed out")
            refreshJob?.cancel()
            refreshJob = null
            cancelHomeCatalogWindows()
            homeCatalogGeneration++
            homeCatalogLoader = null
            catalogRefreshGate.reset()
            mutableState.update { it.copy(homeCatalogBatch = HomeCatalogBatchState()) }
            homeLog("refresh cleared generation=$homeCatalogGeneration")
            return
        }
        val fingerprint = CatalogRefreshFingerprint(
            userId = account.userId,
            childFilterEnabled = current.activeProfile?.let { profile ->
                profile.kind == ProfileKind.CHILD && profile.hideUnrated
            } == true,
            providers = current.providers
                .map { provider ->
                    CatalogProviderFingerprint(
                        id = provider.id,
                        manifestUrl = provider.manifestUrl,
                        displayName = provider.displayName,
                        enabled = provider.enabled,
                        sortOrder = provider.sortOrder,
                    )
                }
                .sortedWith(compareBy<CatalogProviderFingerprint> { it.sortOrder }.thenBy { it.id }),
            hideUnreleased = current.hideUnreleased,
        )
        if (!catalogRefreshGate.shouldStart(fingerprint, force)) {
            homeLog("refresh skipped: fingerprint unchanged")
            return
        }

        refreshJob?.cancel()
        cancelHomeCatalogWindows()
        homeCatalogGeneration++
        homeFirstUsableRowMarked = false
        val generation = homeCatalogGeneration
        homeCatalogLoader = null
        homeLog(
            "refresh started force=$force generation=$generation providers=${current.providers.size} " +
                "previousSections=${current.sections.size}",
        )
        refreshJob = viewModelScope.launch {
            if (current.providers.isEmpty()) {
                homeLog("refresh providerless branch")
                if (builtInAddonsJob?.isActive == true) {
                    currentCoroutineContext().ensureActive()
                    mutableState.update { it.copy(refreshing = true) }
                    return@launch
                }
                val preview = if ((BuildConfig.DEBUG || BuildConfig.BENCHMARK_FIXTURES) && account.userId == "local-development") {
                    listOf(
                        CatalogSection(
                            id = "preview",
                            providerId = "local-fixture",
                            title = "Preview library",
                            providerName = "Local fixture",
                            items = PreviewMedia.items,
                        ),
                    )
                } else {
                    emptyList()
                }
                currentCoroutineContext().ensureActive()
                mutableState.update {
                    it.copy(
                        sections = mergeCatalogRefresh(current.sections, preview),
                        homeCatalogBatch = HomeCatalogBatchState(),
                        initialContentLoading = false,
                        refreshing = false,
                    )
                }
                homeLog("refresh providerless published sections=${preview.size}")
                return@launch
            }

            val loader = HomeCatalogLoader(
                providerClient = container.providerClient,
                providers = current.providers,
                currentYear = Calendar.getInstance().get(Calendar.YEAR),
                logger = ::homeLog,
                hideUnreleased = fingerprint.hideUnreleased,
            )
            homeCatalogLoader = loader
            mutableState.update {
                it.copy(
                    refreshing = true,
                    homeCatalogBatch = HomeCatalogBatchState(loadingMore = true),
                )
            }
            homeLog("initial Home window requested generation=$generation")
            homeWindowsInFlight++
            try {
                val window = requestHomeCatalogWindow(
                    loader = loader,
                    generation = generation,
                    childFilterEnabled = fingerprint.childFilterEnabled,
                    append = false,
                )
                finishHomeCatalogWindow(generation, window)
                homeLog(
                    "initial Home window complete sections=${window.sections.size} " +
                        "consumed=${window.consumedTargetCount} hasMore=${window.hasMore}",
                )
            } catch (error: CancellationException) {
                throw error
            } catch (error: Throwable) {
                markHomeCatalogFailure("initial Home window failed", generation, error)
            } finally {
                endHomeCatalogWindow(generation)
            }
        }
    }

    fun loadMoreHomeCatalogSections() {
        val current = state.value
        val batchState = current.homeCatalogBatch
        val loader = homeCatalogLoader
        if (
            !batchState.hasMore ||
            batchState.loadMoreFailed ||
            loader == null ||
            homeWindowsInFlight >= HOME_CATALOG_MAX_WINDOWS_IN_FLIGHT
        ) {
            homeLog(
                "window load ignored hasMore=${batchState.hasMore} inFlight=$homeWindowsInFlight " +
                    "failed=${batchState.loadMoreFailed} loader=${loader != null}",
            )
            return
        }
        val generation = homeCatalogGeneration
        val childFilterEnabled = current.activeProfile?.let { profile ->
            profile.kind == ProfileKind.CHILD && profile.hideUnrated
        } == true
        homeWindowsInFlight++
        mutableState.update { it.copy(homeCatalogBatch = it.homeCatalogBatch.copy(loadingMore = true)) }
        homeLog(
            "Home window load started generation=$generation consumed=${batchState.consumedTargetCount}",
        )
        launchHomeCatalogWindow(generation) {
            try {
                val window = requestHomeCatalogWindow(
                    loader = loader,
                    generation = generation,
                    childFilterEnabled = childFilterEnabled,
                    append = true,
                )
                finishHomeCatalogWindow(generation, window)
                homeLog(
                    "Home window load complete sections=${window.sections.size} " +
                        "consumed=${window.consumedTargetCount} hasMore=${window.hasMore}",
                )
            } catch (error: CancellationException) {
                throw error
            } catch (error: Throwable) {
                markHomeCatalogFailure("Home window load failed", generation, error)
            }
        }
    }

    fun retryHomeCatalogSections() {
        val current = state.value
        val batchState = current.homeCatalogBatch
        val loader = homeCatalogLoader
        if (!batchState.loadMoreFailed || loader == null) return

        val generation = homeCatalogGeneration
        val childFilterEnabled = current.activeProfile?.let { profile ->
            profile.kind == ProfileKind.CHILD && profile.hideUnrated
        } == true
        val append = batchState.consumedTargetCount > 0
        mutableState.update {
            it.copy(
                homeCatalogBatch = it.homeCatalogBatch.copy(
                    loadingMore = true,
                    loadMoreFailed = false,
                ),
            )
        }
        homeLog(
            "Home window retry started generation=$generation consumed=${batchState.consumedTargetCount}",
        )
        homeWindowsInFlight++
        launchHomeCatalogWindow(generation) {
            try {
                val window = requestHomeCatalogWindow(
                    loader = loader,
                    generation = generation,
                    childFilterEnabled = childFilterEnabled,
                    append = append,
                )
                finishHomeCatalogWindow(generation, window)
                homeLog(
                    "Home window retry complete consumed=${window.consumedTargetCount} hasMore=${window.hasMore}",
                )
            } catch (error: CancellationException) {
                throw error
            } catch (error: Throwable) {
                markHomeCatalogFailure("Home window retry failed", generation, error)
            }
        }
    }

    private suspend fun requestHomeCatalogWindow(
        loader: HomeCatalogLoader,
        generation: Long,
        childFilterEnabled: Boolean,
        append: Boolean,
    ): HomeCatalogWindow = PerfTrace.spanSuspend(PerfTrace.HOME_WINDOW_LOAD) {
        loader.loadNextWindow(
            childFilterEnabled = childFilterEnabled,
            onPrepared = prepared@{ window ->
                if (generation != homeCatalogGeneration) return@prepared
                if (append) {
                    // Appended rows stay pending until they settle in order, so
                    // no skeleton row appears and later vanishes (TV-CNT-02).
                    homePendingRows = homePendingRows + window.sections.map { section ->
                        PendingHomeRow(section.id, section.takeUnless(CatalogSection::initialLoading))
                    }
                    publishSettledHomeRows(window)
                    homeLog(
                        "Home window prepared append=true sections=${window.sections.size} " +
                            "consumed=${window.consumedTargetCount} pending=${homePendingRows.size}",
                    )
                    return@prepared
                }
                mutableState.update { current ->
                    val sections = mergeCatalogRefresh(current.sections, window.sections)
                    current.copy(
                        sections = sections,
                        homeCatalogBatch = current.homeCatalogBatch.copy(
                            consumedTargetCount = window.consumedTargetCount,
                            hasMore = window.hasMore,
                            loadingMore = window.sections.any(CatalogSection::initialLoading),
                            loadMoreFailed = false,
                        ),
                        initialContentLoading = false,
                    )
                }
                homeLog(
                    "Home window prepared append=$append sections=${window.sections.size} " +
                        "consumed=${window.consumedTargetCount} hasMore=${window.hasMore}",
                )
            },
            onResolved = resolved@{ section ->
                if (generation != homeCatalogGeneration) return@resolved
                if (homePendingRows.any { it.id == section.id }) {
                    homePendingRows = homePendingRows.map { row ->
                        if (row.id == section.id) row.copy(resolved = section) else row
                    }
                    publishSettledHomeRows(window = null)
                } else mutableState.update { current ->
                    val index = current.sections.indexOfFirst { it.id == section.id }
                    if (index < 0) return@update current
                    val currentSection = current.sections[index]
                    val merged = mergeCatalogRefresh(listOf(currentSection), listOf(section)).single()
                    val sections = current.sections.toMutableList()
                    sections[index] = merged
                    current.copy(sections = sections)
                }
                if (section.items.isNotEmpty() && !homeFirstUsableRowMarked) {
                    homeFirstUsableRowMarked = true
                    PerfTrace.mark(PerfTrace.HOME_FIRST_USABLE_ROW)
                }
                homeLog("Home section resolved id=${section.id}")
            },
        )
    }

    private fun finishHomeCatalogWindow(
        generation: Long,
        window: HomeCatalogWindow,
    ) {
        if (generation != homeCatalogGeneration) return
        mutableState.update {
            val batch = it.homeCatalogBatch
            // Windows overlap, so only the furthest-reaching one decides hasMore.
            val newest = window.consumedTargetCount >= batch.consumedTargetCount
            it.copy(
                homeCatalogBatch = batch.copy(
                    consumedTargetCount = maxOf(batch.consumedTargetCount, window.consumedTargetCount),
                    hasMore = if (newest) window.hasMore else batch.hasMore,
                    loadMoreFailed = false,
                ),
                initialContentLoading = false,
            )
        }
    }

    /** Appends the settled prefix of pending rows and publishes pending/loading state. */
    private fun publishSettledHomeRows(window: HomeCatalogWindow?) {
        val reveal = revealSettledHomeRows(homePendingRows)
        homePendingRows = reveal.remaining
        mutableState.update { current ->
            val batch = current.homeCatalogBatch
            current.copy(
                sections = if (reveal.revealed.isEmpty()) {
                    current.sections
                } else {
                    appendHomeCatalogBatch(current.sections, reveal.revealed)
                },
                homeCatalogBatch = batch.copy(
                    consumedTargetCount = window?.let { maxOf(batch.consumedTargetCount, it.consumedTargetCount) }
                        ?: batch.consumedTargetCount,
                    hasMore = window?.takeIf { it.consumedTargetCount >= batch.consumedTargetCount }?.hasMore
                        ?: batch.hasMore,
                    loadingMore = homeWindowsInFlight > 0 || homePendingRows.isNotEmpty(),
                    pendingRowCount = homePendingRows.size,
                ),
                initialContentLoading = false,
            )
        }
    }

    private fun launchHomeCatalogWindow(generation: Long, block: suspend () -> Unit) {
        lateinit var job: Job
        job = viewModelScope.launch {
            try {
                block()
            } finally {
                homeCatalogWindowJobs.remove(job)
                endHomeCatalogWindow(generation)
            }
        }
        homeCatalogWindowJobs += job
    }

    /** Called when any Home window ends, successfully or not. */
    private fun endHomeCatalogWindow(generation: Long) {
        if (generation != homeCatalogGeneration) return
        homeWindowsInFlight = (homeWindowsInFlight - 1).coerceAtLeast(0)
        mutableState.update {
            it.copy(
                homeCatalogBatch = it.homeCatalogBatch.copy(
                    loadingMore = homeWindowsInFlight > 0 || homePendingRows.isNotEmpty(),
                    pendingRowCount = homePendingRows.size,
                ),
                refreshing = if (homeWindowsInFlight == 0) false else it.refreshing,
            )
        }
    }

    private fun cancelHomeCatalogWindows() {
        homeCatalogWindowJobs.toList().forEach(Job::cancel)
        homeCatalogWindowJobs.clear()
        homeWindowsInFlight = 0
        homePendingRows = emptyList()
    }

    private fun markHomeCatalogFailure(
        message: String,
        generation: Long,
        error: Throwable,
    ) {
        Log.e(HOME_CATALOG_LOG_TAG, "$message generation=$generation", error)
        if (generation != homeCatalogGeneration) return
        mutableState.update {
            it.copy(
                homeCatalogBatch = it.homeCatalogBatch.copy(loadMoreFailed = true),
                initialContentLoading = false,
            )
        }
    }

    private fun filterForProfile(
        items: List<MediaPreview>,
        childFilterEnabled: Boolean = state.value.activeProfile?.let { profile ->
            profile.kind == ProfileKind.CHILD && profile.hideUnrated
        } == true,
        hideUnreleased: Boolean = state.value.hideUnreleased,
    ): List<MediaPreview> = items
        .let { if (childFilterEnabled) it.filter { item -> !item.contentRating.isNullOrBlank() } else it }
        .let { if (hideUnreleased) it.filterNot { item -> item.isUnreleased() } else it }


    private suspend fun saveProvider(
        address: String,
        manifest: ProviderManifest,
        sortOrder: Int,
        displayName: String = manifest.name,
    ) {
        val canonicalAddress = address.canonicalProviderAddress()
        val existingId = state.value.providers.firstOrNull { it.manifestUrl.canonicalProviderAddress() == canonicalAddress }?.id
        val installationId = existingId
            ?: builtInAddonFor(manifest.id, canonicalAddress)?.id
            ?: stableInstallationId(manifest.id, canonicalAddress)
        val provider = ProviderSubscription(
            id = installationId,
            manifestUrl = canonicalAddress,
            displayName = displayName,
            sortOrder = sortOrder,
            updatedAtEpochMillis = System.currentTimeMillis(),
        )
        container.libraryRepository.saveProvider(provider)
        (state.value.account as? AccountState.SignedIn)?.userId?.let {
            container.cloudSyncGateway.saveProvider(it, provider).onFailure { error ->
                CloudLog.w("provider.install not synced (${provider.id}) — converges next session", error)
            }
        }
    }

    private fun stableInstallationId(manifestId: String, address: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(address.trim().toByteArray())
            .joinToString("") { "%02x".format(it) }
        val safeManifestId = manifestId
            .filter { it.isLetterOrDigit() || it == '.' || it == '_' || it == '-' }
            .take(80)
            .ifBlank { "provider" }
        return "$safeManifestId@${digest.take(12)}"
    }

    private fun ensureBuiltInAddons(providers: List<ProviderSubscription>) {
        if (BuildConfig.BENCHMARK_FIXTURES) return
        val developmentSources = providers.filter { BuildConfig.DEBUG && it.id == DEVELOPMENT_SOURCE_ID }
        val currentBuiltIns = BUILT_IN_ADDONS.associateWith { addon ->
            providers.firstOrNull { provider ->
                provider.id == addon.id || provider.manifestUrl == addon.manifestUrl
            }
        }
        val normalized = currentBuiltIns.all { (addon, provider) ->
            provider?.id == addon.id &&
                provider.manifestUrl == addon.manifestUrl &&
                provider.displayName == addon.displayName &&
                provider.sortOrder == addon.sortOrder &&
                provider.enabled
        }
        if (developmentSources.isEmpty() && normalized) return
        if (builtInAddonsJob?.isActive == true) return
        builtInAddonsJob = viewModelScope.launch {
            developmentSources.forEach { container.libraryRepository.removeProvider(it.id) }
            val now = System.currentTimeMillis()
            currentBuiltIns.forEach { (addon, existing) ->
                if (existing != null && existing.id != addon.id) {
                    container.libraryRepository.removeProvider(existing.id)
                }
                container.libraryRepository.saveProvider(addon.subscription(now))
            }
        }
    }

    // Runs inside the snapshot collector's collectLatest block, and each save
    // below emits a new snapshot. Without NonCancellable the first save
    // cancelled the rest: fixture add-ons stopped after one, and the cloud
    // profile save and active-profile write could be skipped.
    private suspend fun createInitialProfile() = withContext(NonCancellable) {
        val now = System.currentTimeMillis()
        val profile = Profile(UUID.randomUUID().toString(), "Home", "moon", ProfileKind.ADULT, updatedAtEpochMillis = now)
        container.libraryRepository.saveProfile(profile, null)
        if (BuildConfig.BENCHMARK_FIXTURES) {
            val providerCount = if (BuildConfig.BENCHMARK_STRESS) {
                FixtureProviderClient.STRESS_PROVIDER_COUNT
            } else {
                1
            }
            repeat(providerCount) { index ->
                container.libraryRepository.saveProvider(
                    ProviderSubscription(
                        id = if (index == 0 && providerCount == 1) {
                            FixtureProviderClient.PROVIDER_ID
                        } else {
                            FixtureProviderClient.stressProviderId(index)
                        },
                        manifestUrl = if (index == 0 && providerCount == 1) {
                            FixtureProviderClient.FIXTURE_MANIFEST_URL
                        } else {
                            FixtureProviderClient.stressProviderManifestUrl(index)
                        },
                        displayName = if (providerCount == 1) "Local fixture" else "Local fixture ${index + 1}",
                        sortOrder = index,
                        updatedAtEpochMillis = now,
                    ),
                )
            }
            if (BuildConfig.BENCHMARK_STRESS) {
                // Library/progress scale scenario: 10k synthetic entries so the
                // matrix can measure decode, row rendering, and Continue
                // Watching at scale. Preview snapshots reuse the fixture rows.
                repeat(FixtureProviderClient.STRESS_LIBRARY_ROWS) { index ->
                    val media = FixtureProviderClient.fixtureStressItem(0, index)
                    container.libraryRepository.saveLibrary(LibraryEntry(profile.id, media.stableKey, media, now, now))
                }
            } else {
                PreviewMedia.items.forEach { media ->
                    container.libraryRepository.saveLibrary(LibraryEntry(profile.id, media.stableKey, media, now, now))
                }
            }
        }
        (state.value.account as? AccountState.SignedIn)?.userId?.let { container.cloudSyncGateway.saveProfile(it, profile) }
        container.preferences.setActiveProfile(profile.id)
    }

    private fun showMessage(message: String) = mutableState.update { it.copy(message = message) }

    /**
     * Add-ons ride Edge Functions (deny-all table → no realtime). An empty
     * cloud gets seeded from local installs — mirroring the profiles seeding
     * rule — while a non-empty cloud is authoritative: locally-unknown ids
     * mean the add-on was removed on another device. False when the list
     * could not be fetched.
     */
    private suspend fun syncProviders(userId: String): Boolean {
        val cloudProviders = container.cloudSyncGateway.providers(userId).getOrElse { error ->
            CloudLog.w("providers.pull failed — keeping local add-ons", error)
            return false
        }
        if (cloudProviders.isEmpty()) {
            localSyncableProviders().forEach { provider ->
                container.cloudSyncGateway.saveProvider(userId, provider).onFailure {
                    CloudLog.w("provider.seed failed (${provider.id})", it)
                }
            }
            return true
        }
        cloudProviders.forEach { container.libraryRepository.saveProvider(it) }
        return true
    }

    /**
     * Add-ons and artwork keys are encrypted behind Edge Functions, so this
     * device fetches them only when a pull reported that they changed, or
     * when it never fetched them for this account, never merely because it
     * launched. A failed fetch stays due until the next launch or change.
     */
    private suspend fun keepAccountProvidersCurrent(userId: String) {
        container.accountSync.providerChanges.collect {
            val staleAt = container.accountSync.staleProvidersAt(userId) ?: return@collect
            val fetched = coroutineScope {
                val providers = async { syncProviders(userId) }
                // Quiet: Settings reports artwork-key failures itself.
                val statuses = async {
                    container.cloudSyncGateway.artworkProviderStatuses(userId)
                        .onSuccess { showArtworkStatuses(userId, it) }
                        .isSuccess
                }
                providers.await() && statuses.await()
            }
            if (fetched) container.accountSync.providersFetched(userId, staleAt)
        }
    }

    /**
     * Which of the viewer's own keys are saved decides key-backed UI such as
     * tappable cast. It starts from the status this device last saw, and
     * every change to it is kept for the next launch.
     */
    private suspend fun keepArtworkStatuses(userId: String) {
        container.accountSync.artworkStatuses(userId)?.let { showArtworkStatuses(userId, it, onlyIfNone = true) }
        state
            .map { current ->
                current.artworkProviders.takeIf { (current.account as? AccountState.SignedIn)?.userId == userId }
            }
            .distinctUntilChanged()
            .drop(1)
            .collect { providers ->
                if (!providers.isNullOrEmpty()) container.accountSync.rememberArtworkStatuses(userId, providers)
            }
    }

    private fun showArtworkStatuses(
        userId: String,
        providers: List<ArtworkProviderStatus>,
        onlyIfNone: Boolean = false,
    ) = mutableState.update { current ->
        when {
            (current.account as? AccountState.SignedIn)?.userId != userId -> current
            onlyIfNone && current.artworkProviders.isNotEmpty() -> current
            else -> current.copy(
                artworkProviders = providers.sortedWith(compareBy({ it.sortOrder }, { it.provider.value })),
            )
        }
    }

    /** Real installed add-ons only: the built-in catalog and debug sources never sync. */
    private suspend fun localSyncableProviders(): List<ProviderSubscription> =
        container.libraryRepository.providers().first().filter { provider ->
            provider.sortOrder >= 0 && provider.id != DEVELOPMENT_SOURCE_ID
        }

    /** Mirrors a local settings change into the account row. */
    private fun pushSyncedSettings() = viewModelScope.launch {
        val userId = (state.value.account as? AccountState.SignedIn)?.userId ?: return@launch
        container.accountSync.pushSettings(userId)
    }

    private fun startCloudSync(userId: String) {
        if (!BuildConfig.CLOUD_CONFIGURED) return
        // One sync session per signed-in identity. Its startup work finishes
        // (later pulls come from screens and signals), so a finished job
        // must not restart it: every account-state emission would rerun it,
        // and re-saving add-ons emits again. After sign-out → sign-in (or a
        // deleted account's successor) the identity differs, so a new
        // session starts for the new user, including empty-cloud seeding.
        if (cloudSyncUserId == userId) return
        cloudSyncJob?.cancel()
        cloudSyncUserId = userId
        cloudSyncJob = viewModelScope.launch {
            launch { keepArtworkStatuses(userId) }
            launch {
                // The first pull decides how the account boots on this device,
                // so it retries until it lands (a failure is never an empty
                // account): non-empty → its rows are adopted and nothing is
                // minted locally; empty → seed from local data, or — when this
                // device has nothing either — create the account's first
                // profile. (Creation used to run before this probe on every
                // clean sign-in, so a freshly paired TV minted a duplicate
                // "Home" alongside the account's real profiles.)
                var attempt = 0
                var outcome: AccountSync.Outcome? = null
                while (outcome == null) {
                    outcome = container.accountSync.pull(userId, AccountSync.Reason.SIGN_IN)
                    if (outcome == null) delay(((++attempt).coerceAtMost(30)) * 1_000L)
                }
                // After the first pull, which notes whether add-ons or artwork
                // keys changed, so a fresh sign-in fetches them once.
                launch { keepAccountProvidersCurrent(userId) }
                if (outcome.profileCount == 0) seedEmptyAccount(userId)
                // Where other devices' changes reach this one: a push, or the
                // live signal while on screen. Registered every session, so an
                // installation in use never ages out of the account.
                container.accountSync.registerSignals(userId)
            }
            startScreenSync(userId, pullNow = false)
        }
    }

    /**
     * Leaving an account must leave nothing behind. Room rows used to survive
     * sign-out/unpair, so the next sign-in showed stale local profiles UNION the
     * account's real cloud ones ("why do I see more than 2 profiles?") — and
     * synced settings would leak into a successor account too. Everything
     * re-arrives from the cloud on the next sign-in.
     */
    private suspend fun forgetLocalAccountData(providers: List<ProviderSubscription>) {
        container.libraryRepository.clearLocalAccountData()
        container.preferences.clearSyncedSettings()
        container.streamBadgeRepository.remove()
        container.preferences.clearPersonalHistory()
        container.viewingLogRepository.clear()
        // Provider metadata is scoped to the previous account's
        // configuration/auth; drop it with the rows (PERF-04).
        providers.forEach { container.providerClient.invalidateProvider(it.manifestUrl) }
    }

    /**
     * Makes sure the device's own data belongs to [userId] before it syncs;
     * true when another account's data was cleared (SHR-PROD-06). Runs to
     * completion even when a newer account state arrives, so a clear is never
     * left half done. The TV's pairing binding is the new account's and stays.
     */
    private suspend fun claimLocalData(userId: String, providers: List<ProviderSubscription>): Boolean {
        val claim = localDataClaim(container.preferences.localDataOwner(), userId)
        if (claim == LocalDataClaim.KEEP) return false
        withContext(NonCancellable) {
            if (claim == LocalDataClaim.WIPE) {
                CloudLog.i("account.local data belonged to another account — cleared before sync")
                forgetLocalAccountData(providers)
            }
            container.preferences.setLocalDataOwner(userId)
        }
        return claim == LocalDataClaim.WIPE
    }

    /** An account without profiles gets this device's, or its first one. */
    private suspend fun seedEmptyAccount(userId: String) {
        // Legacy local installs may hold placeholder ids (e.g. "primary")
        // that cannot exist in Postgres; keep them out of cloud sync.
        val localProfiles = container.libraryRepository.profiles().first()
            .filter { isCloudBackedId(it.id) }
        if (localProfiles.isEmpty()) {
            createInitialProfile()
            return
        }
        localProfiles.forEach { profile ->
            container.cloudSyncGateway.saveProfile(userId, profile)
        }
        localProfiles.forEach { profile ->
            container.libraryRepository.library(profile.id).first()
                .forEach { container.cloudSyncGateway.saveLibrary(userId, it) }
            container.libraryRepository.progress(profile.id).first()
                .forEach { container.cloudSyncGateway.saveProgress(userId, it) }
            container.libraryRepository.reactions(profile.id).first()
                .forEach { container.cloudSyncGateway.saveReaction(userId, it) }
        }
    }

    /** A screen started: catch up, and listen for changes while it shows. */
    fun onScreenStarted() {
        screenStarted = true
        cloudSyncUserId?.let { startScreenSync(it, pullNow = true) }
    }

    /** No screen shows: playback, another app, or the screen is off. */
    fun onScreenStopped() {
        screenStarted = false
        screenSyncJob?.cancel()
        screenSyncJob = null
    }

    /** Catches up after something covered the page, such as the TV ambient. */
    fun refreshCloudSync() {
        val userId = cloudSyncUserId ?: return
        viewModelScope.launch { container.accountSync.pull(userId, AccountSync.Reason.SCREEN) }
    }

    /**
     * While a screen shows: catch up when the network returns, and — on a
     * device without push — listen for the account's live signal. Nothing
     * holds a connection while the app is in the background or playing.
     */
    private fun startScreenSync(userId: String, pullNow: Boolean) {
        screenSyncJob?.cancel()
        screenSyncJob = null
        if (!screenStarted) return
        screenSyncJob = viewModelScope.launch {
            if (pullNow) launch { container.accountSync.pull(userId, AccountSync.Reason.SCREEN) }
            launch {
                container.networkReturns.collect {
                    container.accountSync.pull(userId, AccountSync.Reason.NETWORK)
                }
            }
            launch {
                container.accountSync.signalMode.collectLatest { mode ->
                    if (mode != AccountSync.SignalMode.LIVE) return@collectLatest
                    container.accountSync.liveSignals(userId)
                        .retryWhen { throwable, attempt ->
                            if (throwable is CancellationException) throw throwable
                            CloudLog.w("sync.live signal lost; reconnecting", throwable)
                            delay(((attempt + 1).coerceAtMost(30)) * 1_000L)
                            true
                        }
                        .collect { container.accountSync.pull(userId, AccountSync.Reason.SIGNAL) }
                }
            }
        }
    }

    /** Placeholder ids from legacy local installs cannot exist in Postgres. */
    private fun isCloudBackedId(id: String) = runCatching { UUID.fromString(id) }.isSuccess
    private fun Throwable.safeAuthMessage(): String = when {
        message?.contains("network", ignoreCase = true) == true -> "Check your connection and try again."
        else -> "Sign-in could not be completed. Try again."
    }
    private data class Snapshot(
        val account: AccountState,
        val profiles: List<Profile>,
        val providers: List<ProviderSubscription>,
        val activeProfileId: String?,
        val theme: ThemePreference,
        val dynamicColor: Boolean,
        val kenBurnsEnabled: Boolean,
        val localOnlyArtworkKeys: Boolean,
        val backgroundArtwork: Boolean?,
        val tvHomeLayout: String?,
        val tvNavigationStyle: String?,
        val tvBlackBackground: Boolean,
        val tvPageTransitions: Boolean,
        val trailers: Boolean?,
        val hideUnreleased: Boolean,
        val sourceFit: Boolean,
        val seriesRecap: Boolean,
        val fitsTonight: Boolean,
        val pickedForYou: Boolean,
        val bedtimeMinutes: Int,
        val googleTvHome: Boolean,
        val upNextDismissed: Set<String>,
        val engagement: EngagementSettings,
        val diagnostics: DiagnosticsConsent,
        val spoilerProtection: SpoilerProtectionSettings,
        val playbackSettings: PlaybackSettings,
        val devicePlaybackConfig: DevicePlaybackConfig,
    )

    companion object {
        private const val MAX_DISCOVERED_PROVIDERS = 50
        private const val WATCH_NEXT_OPEN_WAIT_MILLIS = 10_000L
        private const val UP_NEXT_SETTLE_MILLIS = 800L
        private const val PAIRING_POLL_MILLIS = 3_000L
        private const val PAIRING_DEVICE_LABEL = "Living room TV"
        private const val DEVELOPMENT_SOURCE_ID = "lamphaus.dev.source"

        fun factory(container: AppContainer): ViewModelProvider.Factory = object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T = AppViewModel(container) as T
        }
    }
}


private fun String.canonicalProviderAddress(): String {
    val uri = runCatching { URI(trim()) }.getOrNull() ?: return trim()
    val transport = if (!uri.scheme.equals("http", ignoreCase = true) && !uri.scheme.equals("https", ignoreCase = true) && uri.host != null) {
        URI("https", null, uri.host, uri.port, uri.path, uri.query, null)
    } else uri
    if (transport.host == null) return trim()
    val path = transport.path.orEmpty()
    val manifestPath = if (path.endsWith("/manifest.json")) path else path.trimEnd('/') + "/manifest.json"
    return URI(transport.scheme, null, transport.host, transport.port, manifestPath, transport.query, null).toString()
}

private fun String.providerConfigurationUrl(): String? {
    val uri = runCatching { URI(canonicalProviderAddress()) }.getOrNull() ?: return null
    if (!uri.scheme.equals("https", ignoreCase = true) || uri.host == null) return null
    val manifestPath = uri.path.orEmpty()
    val configurationPath = if (manifestPath.endsWith("/manifest.json")) {
        manifestPath.removeSuffix("/manifest.json") + "/configure"
    } else {
        manifestPath.trimEnd('/') + "/configure"
    }
    return URI("https", null, uri.host, uri.port, configurationPath, null, null).toString()
}

private fun StreamCandidate.compactForPlaybackQueue() = StreamCandidate(
    providerId = providerId,
    name = name,
    title = title,
    url = url,
    mimeType = mimeType,
    bingeGroup = bingeGroup,
    headers = headers,
    subtitles = subtitles,
)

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

internal fun MediaDetail.merge(other: MediaDetail): MediaDetail = MediaDetail(
    preview = preview.merge(other.preview),
    runtimeMinutes = runtimeMinutes ?: other.runtimeMinutes,
    cast = (cast + other.cast).distinct(),
    directors = (directors + other.directors).distinct(),
    episodes = (episodes + other.episodes)
        .groupBy(Episode::id)
        .values
        .map { versions -> versions.reduce(Episode::merge) },
    embeddedStreams = (embeddedStreams + other.embeddedStreams).distinctBy(::sourceIdentity),
)

internal fun Episode.merge(other: Episode): Episode = copy(
    title = title.ifBlank { other.title },
    season = season ?: other.season,
    episode = episode ?: other.episode,
    overview = overview ?: other.overview,
    thumbnailUrl = thumbnailUrl ?: other.thumbnailUrl,
    releasedAtEpochMillis = releasedAtEpochMillis ?: other.releasedAtEpochMillis,
    streams = (streams + other.streams).distinctBy(::sourceIdentity),
)

internal fun MediaPreview.merge(other: MediaPreview): MediaPreview = copy(
    posterUrl = posterUrl ?: other.posterUrl,
    backgroundUrl = backgroundUrl ?: other.backgroundUrl,
    logoUrl = logoUrl ?: other.logoUrl,
    description = description ?: other.description,
    releaseYear = releaseYear ?: other.releaseYear,
    genres = (genres + other.genres).distinct(),
    contentRating = contentRating ?: other.contentRating,
    rating = rating ?: other.rating,
    ratingSource = ratingSource ?: other.ratingSource,
    providerIds = providerIds + other.providerIds,
    posterShape = posterShape ?: other.posterShape,
    trailerYtIds = (trailerYtIds + other.trailerYtIds).distinct(),
    releasedAtEpochMillis = releasedAtEpochMillis ?: other.releasedAtEpochMillis,
)

private fun sourceIdentity(source: StreamCandidate): String = listOfNotNull(
    source.providerId,
    source.url,
    source.externalUrl,
    source.infoHash,
    source.fileIndex?.toString(),
    source.ytId,
    source.nzbUrl,
    source.archiveFiles.firstOrNull()?.url,
).joinToString("|")

/**
 * The active profile, emitted only when it changes. Without the de-duplication
 * every UI state update re-ran the per-profile Room queries, cancelling them
 * before they emitted while Home loaded, so Continue Watching arrived seconds
 * late (QA-08).
 */
private fun StateFlow<AppUiState>.mapActiveProfileId() = map { it.activeProfileId }.distinctUntilChanged()
