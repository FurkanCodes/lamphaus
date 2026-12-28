package com.lamphaus.core.data.cloud

import com.lamphaus.core.data.preferences.SyncedSettings
import com.lamphaus.core.model.ArtworkCandidates
import com.lamphaus.core.model.MediaPlaybackSelection
import com.lamphaus.core.model.ProfilePlaybackPreferences
import com.lamphaus.core.model.ArtworkOverride
import com.lamphaus.core.model.ArtworkProviderId
import com.lamphaus.core.model.ArtworkProviderStatus
import com.lamphaus.core.model.LibraryEntry
import com.lamphaus.core.model.Profile
import com.lamphaus.core.model.ProviderSubscription
import com.lamphaus.core.model.TitleReaction
import com.lamphaus.core.model.WatchProgress
import kotlinx.coroutines.flow.Flow

interface CloudSyncGateway {
    /**
     * Everything the account changed after [since] (push-to-pull sync). A
     * [since] of 0, or one the cloud can no longer answer incrementally,
     * returns the whole account with [CloudChanges.full] set.
     * [allArtworkOverrides] asks for every override even in an incremental pull.
     */
    suspend fun pullChanges(userId: String, since: Long, allArtworkOverrides: Boolean): Result<CloudChanges>

    /**
     * Tells the cloud where to signal this installation after another device
     * changes the account: a Firebase Cloud Messaging [pushToken], or null for
     * a device that listens to [changeSignals] while on screen instead.
     */
    suspend fun registerSyncEndpoint(
        installationId: String,
        pushToken: String?,
        television: Boolean,
    ): Result<Unit>

    /**
     * Emits whenever another device changes the account, while collected.
     * Only devices without push collect it, and only while on screen.
     */
    fun changeSignals(userId: String): Flow<Unit>

    suspend fun saveProfile(userId: String, profile: Profile): Result<Unit>
    suspend fun saveLibrary(userId: String, entry: LibraryEntry): Result<Unit>
    suspend fun deleteLibraryEntry(userId: String, profileId: String, mediaKey: String): Result<Unit>
    suspend fun saveReaction(userId: String, reaction: TitleReaction): Result<Unit>
    suspend fun deleteReaction(userId: String, profileId: String, mediaKey: String): Result<Unit>
    suspend fun saveProgress(userId: String, progress: WatchProgress): Result<Unit>
    suspend fun deleteProgress(userId: String, profileId: String, videoId: String): Result<Unit>
    suspend fun saveSettings(userId: String, settings: SyncedSettings): Result<Unit>
    suspend fun saveProvider(userId: String, provider: ProviderSubscription): Result<Unit>
    suspend fun deleteProvider(userId: String, providerId: String): Result<Unit>
    suspend fun providers(userId: String): Result<List<ProviderSubscription>>

    // ── Artwork (BYOK metadata providers) ────────────────────────────────
    // API keys travel through encrypted server-side storage and are never
    // returned to the client; only provider configuration presence is exposed.

    suspend fun saveArtworkOverride(userId: String, override: ArtworkOverride): Result<Unit>
    suspend fun deleteArtworkOverride(userId: String, profileId: String, mediaKey: String): Result<Unit>

    suspend fun artworkProviderStatuses(userId: String): Result<List<ArtworkProviderStatus>>
    suspend fun saveArtworkKey(userId: String, provider: ArtworkProviderId, apiKey: String): Result<Unit>
    suspend fun deleteArtworkKey(userId: String, provider: ArtworkProviderId): Result<Unit>
    suspend fun clearArtworkKeys(userId: String): Result<Unit>
    suspend fun artworkCandidates(
        userId: String,
        mediaKey: String,
        name: String,
        releaseYear: Int?,
        mediaType: com.lamphaus.core.model.MediaType,
    ): Result<ArtworkCandidates>

    // ── Player V2 playback preferences (plan §5) ─────────────────────────
    // Profile defaults and semantic per-title choices sync; exact track ids,
    // URLs, timings, engine/frame-rate/resolution overrides stay device-local
    // and never reach this interface (SHR-PROD-06).

    suspend fun saveProfilePlaybackPrefs(
        userId: String,
        profileId: String,
        prefs: ProfilePlaybackPreferences,
    ): Result<Unit>

    suspend fun profilePlaybackPrefs(userId: String, profileId: String): Result<ProfilePlaybackPreferences?>

    suspend fun saveMediaPlaybackSelection(
        userId: String,
        profileId: String,
        mediaKey: String,
        selection: MediaPlaybackSelection,
    ): Result<Unit>

    suspend fun deleteMediaPlaybackSelection(userId: String, profileId: String, mediaKey: String): Result<Unit>

    suspend fun mediaPlaybackSelections(userId: String, profileId: String): Result<Map<String, MediaPlaybackSelection>>
}
