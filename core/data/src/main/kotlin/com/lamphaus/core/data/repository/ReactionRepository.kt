package com.lamphaus.core.data.repository

import com.lamphaus.core.data.cloud.CloudSyncGateway
import com.lamphaus.core.model.MediaPreview
import com.lamphaus.core.model.Reaction
import com.lamphaus.core.model.TitleReaction
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * "Loved it" and "Not for me" (SHR-PROD-20), from menus, details, and the
 * player. Saved on the device first, then uploaded when signed in.
 */
class ReactionRepository(
    private val library: LibraryRepository,
    private val gateway: CloudSyncGateway,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    /** What [toggle] left behind: the title's reaction now, and whether the account has it too. */
    data class Outcome(val reaction: Reaction?, val synced: Boolean)

    private val local = Mutex()
    private val upload = Mutex()

    fun reactions(profileId: String): Flow<List<TitleReaction>> = library.reactions(profileId)

    /** Sets [reaction], replacing the other one; choosing the same one again clears it. */
    suspend fun toggle(profileId: String, userId: String?, media: MediaPreview, reaction: Reaction): Outcome {
        val now = local.withLock {
            if (current(profileId, media)?.reaction == reaction) {
                library.removeReaction(profileId, media.stableKey)
                null
            } else {
                library.saveReaction(TitleReaction(profileId, media.stableKey, media, reaction, clock()))
                reaction
            }
        }
        if (userId == null) return Outcome(now, synced = true)
        // The device never waits for the network. Each upload sends what is
        // saved by then, so quick changes always end with the latest one.
        val result = upload.withLock {
            current(profileId, media)?.let { gateway.saveReaction(userId, it) }
                ?: gateway.deleteReaction(userId, profileId, media.stableKey)
        }
        return Outcome(now, result.isSuccess)
    }

    private suspend fun current(profileId: String, media: MediaPreview): TitleReaction? =
        library.reactions(profileId).first().firstOrNull { it.mediaKey == media.stableKey }
}
