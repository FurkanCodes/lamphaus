package com.lamphaus.core.data.cloud

import com.lamphaus.core.data.preferences.SyncedSettings
import com.lamphaus.core.model.ArtworkCandidates
import com.lamphaus.core.model.ArtworkOverride
import com.lamphaus.core.model.ArtworkProviderId
import com.lamphaus.core.model.ArtworkProviderStatus
import com.lamphaus.core.model.LibraryEntry
import com.lamphaus.core.model.MediaPlaybackSelection
import com.lamphaus.core.model.ProfilePlaybackPreferences
import com.lamphaus.core.model.MediaType
import com.lamphaus.core.model.ProviderSubscription
import com.lamphaus.core.model.Profile
import com.lamphaus.core.model.TitleReaction
import com.lamphaus.core.model.WatchProgress
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow

class LocalCloudSyncGateway : CloudSyncGateway {
    override suspend fun pullChanges(userId: String, since: Long, allArtworkOverrides: Boolean) =
        Result.failure<CloudChanges>(CloudNotConfiguredException())
    override suspend fun registerSyncEndpoint(installationId: String, pushToken: String?, television: Boolean) =
        Result.success(Unit)
    override fun changeSignals(userId: String): Flow<Unit> = emptyFlow()
    override suspend fun saveProfile(userId: String, profile: Profile) = Result.success(Unit)
    override suspend fun saveLibrary(userId: String, entry: LibraryEntry) = Result.success(Unit)
    override suspend fun deleteLibraryEntry(userId: String, profileId: String, mediaKey: String) =
        Result.success(Unit)
    override suspend fun saveReaction(userId: String, reaction: TitleReaction) = Result.success(Unit)
    override suspend fun deleteReaction(userId: String, profileId: String, mediaKey: String) = Result.success(Unit)
    override suspend fun saveProgress(userId: String, progress: WatchProgress) = Result.success(Unit)
    override suspend fun deleteProgress(userId: String, profileId: String, videoId: String) =
        Result.success(Unit)
    override suspend fun saveSettings(userId: String, settings: SyncedSettings) = Result.success(Unit)
    override suspend fun saveProvider(userId: String, provider: ProviderSubscription) = Result.success(Unit)
    override suspend fun deleteProvider(userId: String, providerId: String) = Result.success(Unit)
    override suspend fun providers(userId: String) = Result.success(emptyList<ProviderSubscription>())
    override suspend fun saveArtworkOverride(userId: String, override: ArtworkOverride) = Result.success(Unit)
    override suspend fun deleteArtworkOverride(userId: String, profileId: String, mediaKey: String) = Result.success(Unit)
    override suspend fun artworkProviderStatuses(userId: String) =
        Result.failure<List<ArtworkProviderStatus>>(CloudNotConfiguredException())
    override suspend fun saveArtworkKey(userId: String, provider: ArtworkProviderId, apiKey: String) =
        Result.failure<Unit>(CloudNotConfiguredException())
    override suspend fun deleteArtworkKey(userId: String, provider: ArtworkProviderId) =
        Result.failure<Unit>(CloudNotConfiguredException())
    override suspend fun clearArtworkKeys(userId: String) = Result.success(Unit)
    override suspend fun artworkCandidates(
        userId: String,
        mediaKey: String,
        name: String,
        releaseYear: Int?,
        mediaType: MediaType,
    ) = Result.failure<ArtworkCandidates>(CloudNotConfiguredException())
    override suspend fun saveProfilePlaybackPrefs(userId: String, profileId: String, prefs: ProfilePlaybackPreferences) =
        Result.success(Unit)
    override suspend fun profilePlaybackPrefs(userId: String, profileId: String) =
        Result.success<ProfilePlaybackPreferences?>(null)
    override suspend fun saveMediaPlaybackSelection(
        userId: String,
        profileId: String,
        mediaKey: String,
        selection: MediaPlaybackSelection,
    ) = Result.success(Unit)
    override suspend fun deleteMediaPlaybackSelection(userId: String, profileId: String, mediaKey: String) =
        Result.success(Unit)
    override suspend fun mediaPlaybackSelections(userId: String, profileId: String) =
        Result.success(emptyMap<String, MediaPlaybackSelection>())
}
