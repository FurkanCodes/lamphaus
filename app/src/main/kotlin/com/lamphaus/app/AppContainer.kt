package com.lamphaus.app

import kotlinx.coroutines.flow.first
import android.annotation.SuppressLint
import android.content.Context
import android.provider.Settings
import androidx.room.Room
import com.lamphaus.core.data.cloud.ArtworkStorageModeGateway
import com.lamphaus.core.data.cloud.LocalArtworkClient
import com.lamphaus.core.data.cloud.AccountGateway
import com.lamphaus.core.data.cloud.LocalAccountGateway
import com.lamphaus.core.data.cloud.LocalPairingGateway
import com.lamphaus.core.data.cloud.SupabaseAccountGateway
import com.lamphaus.core.data.cloud.SupabasePairingGateway
import com.lamphaus.core.data.cloud.SupabaseCloudSyncGateway
import com.lamphaus.core.data.cloud.SupabaseSessionRecovery
import com.lamphaus.core.data.cloud.SupabaseIntegrationsGateway
import com.lamphaus.core.data.cloud.IntegrationsGateway
import com.lamphaus.core.data.cloud.LocalIntegrationsGateway
import com.lamphaus.core.data.cloud.SupabaseDetailEnrichmentRemoteDataSource
import com.lamphaus.core.data.cloud.LocalCloudSyncGateway
import com.lamphaus.core.data.cloud.CloudSyncGateway
import com.lamphaus.core.data.cloud.PairingGateway
import io.github.jan.supabase.SupabaseClient
import io.github.jan.supabase.annotations.SupabaseInternal
import io.github.jan.supabase.auth.Auth
import io.github.jan.supabase.createSupabaseClient
import io.github.jan.supabase.functions.Functions
import io.github.jan.supabase.postgrest.Postgrest
import io.github.jan.supabase.realtime.Realtime
import io.ktor.client.plugins.defaultRequest
import io.ktor.client.request.header
import com.lamphaus.app.sync.AccountSync
import com.lamphaus.app.sync.FirebaseSyncPush
import com.lamphaus.app.sync.PreferenceAccountProviderState
import com.lamphaus.app.sync.PreferenceSettingsSync
import com.lamphaus.app.sync.PreferenceSyncCursors
import com.lamphaus.app.sync.networkReturns
import com.lamphaus.core.data.cloud.AccountState
import kotlinx.coroutines.flow.Flow
import com.lamphaus.core.data.local.LamphausDatabase
import com.lamphaus.core.data.preferences.UserPreferences
import com.lamphaus.core.data.playback.IntroDbSkipRepository
import com.lamphaus.core.data.playback.SeekPreviewRepository
import com.lamphaus.core.data.cloud.SupabaseSeekPreviewRemoteSource
import com.lamphaus.core.data.repository.LibraryRepository
import com.lamphaus.core.data.repository.RoomLibraryRepository
import com.lamphaus.core.data.repository.DefaultDetailEnrichmentRepository
import com.lamphaus.core.data.repository.DefaultPlaybackPreferencesRepository
import com.lamphaus.core.data.repository.PlaybackPreferencesRepository
import com.lamphaus.core.player.Media3EngineFactory
import com.lamphaus.core.data.repository.DetailEnrichmentRepository
import com.lamphaus.core.data.security.AndroidKeystoreStringCipher
import com.lamphaus.core.provider.HttpProviderClient
import com.lamphaus.core.data.security.LocalArtworkKeyStore
import com.lamphaus.core.provider.ProviderAggregator
import com.lamphaus.core.provider.ProviderClient
import com.lamphaus.core.provider.ProviderUrlPolicy
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json

class AppContainer(context: Context) {
    private val applicationContext = context.applicationContext

    /** Only test APKs carry this generated clip; no production session or network is involved. */
    suspend fun benchmarkMediaUri(): String = kotlinx.coroutines.withContext(Dispatchers.IO) {
        check(BuildConfig.BENCHMARK_FIXTURES)
        val clip = java.io.File(applicationContext.filesDir, com.lamphaus.app.player.BENCHMARK_CLIP_FILE_NAME)
        if (!clip.exists()) {
            applicationContext.assets.open("benchmark.mp4").use { input ->
                clip.outputStream().use(input::copyTo)
            }
        }
        android.net.Uri.fromFile(clip).toString()
    }

    private val database = Room.databaseBuilder(
        context,
        LamphausDatabase::class.java,
        "lamphaus.db",
    )
        .addMigrations(*LamphausDatabase.ALL_MIGRATIONS)
        .fallbackToDestructiveMigrationOnDowngrade()
        .build()

    /**
     * Hardware-bound pairing identity (plan D3 refinement): ANDROID_ID is
     * stable per device + signing key and needs no permissions. Lets the
     * claim endpoint reuse ONE devices row per physical TV instead of
     * cloning a new row on every re-pair.
     */
    // ANDROID_ID is the deliberate choice here: it is stable per app-signing
    // key without permissions or Play services and is never used for ads or
    // analytics — exactly the non-identifier use case Google's data-ids
    // guidance permits for device binding.
    @SuppressLint("HardwareIds")
    val pairingDeviceKey: String? =
        Settings.Secure.getString(
            context.contentResolver,
            Settings.Secure.ANDROID_ID,
        )?.takeIf { it.length >= 8 }

    /**
     * This installation's identity for sync signals: a one-way hash of
     * ANDROID_ID, sent with every cloud request so the account skips
     * signalling the device that made a change (push-to-pull sync). A device
     * without ANDROID_ID gets one per process; it then also receives its own
     * signals, which cost one empty pull.
     */
    val syncInstallationId: String = pairingDeviceKey
        ?.let { key ->
            java.security.MessageDigest.getInstance("SHA-256")
                .digest("lamphaus-sync:$key".toByteArray())
                .joinToString("") { "%02x".format(it) }
                .take(32)
        }
        ?: java.util.UUID.randomUUID().toString().replace("-", "")

    val preferences = UserPreferences(context)
    val streamBadgeRepository = com.lamphaus.core.data.repository.StreamBadgeRepository(context)

    /** Android's own low-memory classification, used for lighter TV defaults. */
    val isLowRamDevice: Boolean =
        (applicationContext.getSystemService(android.content.Context.ACTIVITY_SERVICE) as? android.app.ActivityManager)
            ?.isLowRamDevice == true
    val skipRepository = IntroDbSkipRepository(userAgent = "Lamphaus/${BuildConfig.VERSION_NAME}")
    val playbackCapabilityProbe = com.lamphaus.core.player.PlaybackCapabilityProbe(context)

    /** Playback queued by a closing player (next episode, another source); see [launchPendingPlayback]. */
    val pendingPlayback = kotlinx.coroutines.flow.MutableStateFlow<com.lamphaus.core.model.PlaybackRequest?>(null)
    /** Built on first trailer request so app startup never pays for its HTTP client. */
    val trailerRepository by lazy { com.lamphaus.core.data.trailer.TrailerRepository() }

    /**
     * Application-lifetime scope for work that must outlive any single screen.
     * Watch-progress writes are launched from [com.lamphaus.app.player.PlayerActivity]
     * while it is stopping or already destroyed, where the activity's
     * lifecycleScope is cancelled before the write can land (mirrors NuvioTV's
     * singleton persistence scope).
     */
    val applicationScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** Publishes device-local player knobs to the playback service (plan §1). */
    init {
        applicationScope.launch {
            preferences.settings.map { it.devicePlayback }.collect { config ->
                Media3EngineFactory.deviceConfig = config
            }
        }
    }

    val libraryRepository: LibraryRepository = RoomLibraryRepository(
        database.dao(),
        AndroidKeystoreStringCipher(),
    )
    val providerClient: ProviderClient = if (BuildConfig.BENCHMARK_FIXTURES) {
        // Benchmark fixtures never touch the network; the deterministic local
        // catalog keeps Home/search/playback timings reproducible (PERF-02).
        FixtureProviderClient()
    } else {
        HttpProviderClient(
            ProviderUrlPolicy(allowDebugLocalhost = BuildConfig.DEBUG),
        )
    }
    val providerAggregator = ProviderAggregator(providerClient)

    /**
     * Provider metadata outside a details page: up-next episodes, trailers,
     * the new-episode check, and the widget read through one owner (SHR-ARC-04).
     */
    val providerMetadataRepository = com.lamphaus.core.data.repository.ProviderMetadataRepository(
        client = providerClient,
        aggregator = providerAggregator,
        providers = { libraryRepository.providers().first() },
    )

    /**
     * Shared Supabase client, present only when cloud credentials are provided via
     * Gradle properties (lamphaus.supabaseUrl / lamphaus.supabasePublishableKey).
     * Gateways migrate onto this client milestone by milestone (M2 auth, M3 sync,
     * M5 functions); until then Local gateways keep every surface functional.
     */
    val supabase: SupabaseClient? = if (BuildConfig.CLOUD_CONFIGURED) {
        createSupabaseClient(
            supabaseUrl = BuildConfig.SUPABASE_URL,
            supabaseKey = BuildConfig.SUPABASE_PUBLISHABLE_KEY,
        ) {
            install(Auth)
            install(Postgrest)
            install(Realtime)
            install(Functions)
            // The library's documented hook for custom Ktor configuration,
            // marked internal only because it reaches the raw HTTP client.
            @OptIn(SupabaseInternal::class)
            httpConfig {
                defaultRequest { header(SYNC_INSTALLATION_HEADER, syncInstallationId) }
            }
        }
    } else {
        null
    }
    private val sessionRecovery = supabase?.let(::SupabaseSessionRecovery)

    private val localAccount = LocalAccountGateway().apply {
        if (BuildConfig.BENCHMARK_FIXTURES) openDevelopmentSession()
    }
    val accountGateway: AccountGateway = if (supabase != null) {
        SupabaseAccountGateway(supabase, checkNotNull(sessionRecovery))
    } else {
        localAccount
    }
    val pairingGateway: PairingGateway = if (supabase != null) {
        SupabasePairingGateway(supabase, checkNotNull(sessionRecovery))
    } else {
        LocalPairingGateway()
    }
    private val baseCloudSyncGateway: CloudSyncGateway = if (supabase != null) {
        SupabaseCloudSyncGateway(supabase, checkNotNull(sessionRecovery))
    } else {
        LocalCloudSyncGateway()
    }
    val artworkStorageModeGateway = ArtworkStorageModeGateway(
        delegate = baseCloudSyncGateway,
        preferences = preferences,
        localKeys = LocalArtworkKeyStore(context),
        localArtwork = LocalArtworkClient(),
    )
    val cloudSyncGateway: CloudSyncGateway = artworkStorageModeGateway

    val reactionRepository = com.lamphaus.core.data.repository.ReactionRepository(libraryRepository, cloudSyncGateway)

    /** A localized message for state holders, which hold no Context (SHR-ARC-07, SHR-PROD-07). */
    fun text(@androidx.annotation.StringRes id: Int): String = applicationContext.getString(id)

    /** Push-to-pull account sync; application-scoped so a push can sync with no screen open. */
    val accountSync = AccountSync(
        gateway = cloudSyncGateway,
        libraryRepository = libraryRepository,
        cursors = PreferenceSyncCursors(preferences),
        providerState = PreferenceAccountProviderState(preferences),
        settings = PreferenceSettingsSync(cloudSyncGateway, preferences, streamBadgeRepository),
        pushTokens = FirebaseSyncPush(context),
        installationId = syncInstallationId,
        television = context.isTelevision(),
        signedInUserId = { (accountGateway.state.value as? AccountState.SignedIn)?.userId },
    )

    /** Emits when the network returns after a loss; collected only while a screen shows. */
    val networkReturns: Flow<Unit> = networkReturns(context)

    /**
     * Shared JSON instance for enrichment payloads: lenient so provider-shaped
     * variation in edge responses never breaks decoding.
     */
    private val enrichmentJson: Json = Json { ignoreUnknownKeys = true; isLenient = true }

    /**
     * Provider-neutral detail enrichment (TMDB + MDBList), cached in Room.
     * Null when this build has no cloud configured — the UI then simply never
     * shows enrichment sections instead of surfacing a permanent error.
     */
    val detailEnrichmentRepository: DetailEnrichmentRepository? = supabase?.let { client ->
        DefaultDetailEnrichmentRepository(
            dao = database.dao(),
            remote = SupabaseDetailEnrichmentRemoteDataSource(client, enrichmentJson),
            json = enrichmentJson,
        )
    }
    /** Private playing time per month, the monthly recap's source (SHR-PROD-17). */
    val viewingLogRepository = com.lamphaus.core.data.repository.ViewingLogRepository(context)

    /** A cast member's other titles (MOB-SRCH-01); lookups need the cloud's TMDB access. */
    val personCreditsRepository = com.lamphaus.core.data.repository.PersonCreditsRepository(
        remote = supabase?.let { com.lamphaus.core.data.cloud.SupabasePersonCreditsRemoteDataSource(it, enrichmentJson) },
    )
    /** For You's candidate movies (SHR-PROD-20); lookups need the cloud's TMDB access. */
    val recommendationRepository = com.lamphaus.core.data.repository.RecommendationRepository(
        dao = database.dao(),
        remote = supabase?.let { com.lamphaus.core.data.cloud.SupabaseRecommendationRemoteDataSource(it, enrichmentJson) },
        json = enrichmentJson,
    )
    val playbackPreferencesRepository: PlaybackPreferencesRepository =
        DefaultPlaybackPreferencesRepository(database.dao())
    /**
     * Seek previews from the account's Seekr integration (PLY-SEEK-01). The key
     * stays server-side; without a cloud there is never a lookup.
     */
    val seekPreviewRepository = SeekPreviewRepository(
        remote = supabase?.let { SupabaseSeekPreviewRemoteSource(it) },
    )
    val integrationsGateway: IntegrationsGateway = if (supabase != null) {
        SupabaseIntegrationsGateway(supabase, checkNotNull(sessionRecovery))
    } else {
        LocalIntegrationsGateway()
    }
    /**
     * Dedicated update stack (plan §4, SHR-ARC-02/14). Independent of account
     * sync and the large application ViewModel; application-scoped so checks
     * and reconciliation outlive any single screen.
     */
    /**
     * The device's playback journal and its opt-in delivery (SHR-PROD-18):
     * bad playbacks go to Sentry only while Performance metrics is on.
     */
    val playbackReports = com.lamphaus.core.data.diagnostics.PlaybackReportRepository(
        store = com.lamphaus.app.diagnostics.AppDiagnostics.store,
        gateway = if (com.lamphaus.app.diagnostics.SentryDiagnostics.configured) {
            com.lamphaus.app.diagnostics.SentryDiagnosticsGateway
        } else {
            com.lamphaus.core.data.cloud.LocalDiagnosticsGateway
        },
        consent = { preferences.settings.first().diagnostics },
        scope = applicationScope,
    )
    val updatePreferences = com.lamphaus.app.update.UpdatePreferences(context)
    val updateRepository = com.lamphaus.app.update.UpdateRepository(context, updatePreferences)
    val updateDownloader = com.lamphaus.app.update.UpdateDownloader(context, updatePreferences)
    val updateInstaller = com.lamphaus.app.update.UpdateInstaller(context)
    val updateCoordinator = com.lamphaus.app.update.UpdateCoordinator(
        context, updateRepository, updatePreferences, updateDownloader, updateInstaller,
    )
    private companion object {
        /** Read by the database's sync triggers (supabase/migrations/20261010120000_push_to_pull_sync.sql). */
        const val SYNC_INSTALLATION_HEADER = "x-lamphaus-installation"
    }

    fun openDevelopmentSession() {
        check(BuildConfig.DEBUG) { "Development sessions are disabled in this build." }
        localAccount.openDevelopmentSession()
    }
}
