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

    private val mutex = Mutex()

    fun reactions(profileId: String): Flow<List<TitleReaction>> = library.reactions(profileId)

    /** Sets [reaction], replacing the other one; choosing the same one again clears it. */
    suspend fun toggle(profileId: String, userId: String?, media: MediaPreview, reaction: Reaction): Outcome =
        // One at a time, uploads included, so quick changes reach the account in order.
        mutex.withLock {
            val current = library.reactions(profileId).first().firstOrNull { it.mediaKey == media.stableKey }
            if (current?.reaction == reaction) {
                library.removeReaction(profileId, media.stableKey)
                val synced = userId == null || gateway.deleteReaction(userId, profileId, media.stableKey).isSuccess
                Outcome(null, synced)
            } else {
                val row = TitleReaction(profileId, media.stableKey, media, reaction, clock())
                library.saveReaction(row)
                Outcome(reaction, userId == null || gateway.saveReaction(userId, row).isSuccess)
            }
        }
}
