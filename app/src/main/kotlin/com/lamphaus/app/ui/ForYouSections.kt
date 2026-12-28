package com.lamphaus.app.ui

import androidx.annotation.StringRes
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.res.stringResource
import com.lamphaus.app.R

/** For You's rows are generated (SHR-PROD-20), never a provider catalog. */
private const val FOR_YOU_SECTION_PREFIX = "lamphaus:for-you:"

/** The rows as catalog sections, so TV and mobile draw them with their own row components. */
@Composable
internal fun forYouSections(forYou: ForYouState): List<CatalogSection> = forYou.rows.map { it.toSection() }

/** Home's one row (SHR-PROD-20); null while there is nothing to show or the setting is off. */
@Composable
internal fun pickedForYouSection(state: AppUiState): CatalogSection? =
    if (!state.pickedForYou) null else state.forYou.rows.firstOrNull { it.reason == ForYouReason.Picked }?.toSection()

@Composable
private fun ForYouRow.toSection() = CatalogSection(
    id = FOR_YOU_SECTION_PREFIX + id,
    providerId = "",
    title = when (reason) {
        ForYouReason.Picked -> stringResource(R.string.for_you_picked)
        is ForYouReason.Because ->
            stringResource(if (reason.loved) R.string.for_you_because_loved else R.string.for_you_because_liked, reason.title)
        is ForYouReason.Director -> stringResource(R.string.for_you_director, reason.name)
        ForYouReason.Gems -> stringResource(R.string.for_you_gems)
    },
    providerName = stringResource(
        when (reason) {
            ForYouReason.Picked -> R.string.for_you_picked_source
            is ForYouReason.Because -> R.string.for_you_because_source
            is ForYouReason.Director -> R.string.for_you_director_source
            ForYouReason.Gems -> R.string.for_you_gems_source
        },
    ),
    items = items,
)

/** Discover opens on For You when it has something to show or is fetching it; otherwise on the add-ons. */
internal val ForYouState.opensDiscover: Boolean
    get() = status == ForYouStatus.READY || status == ForYouStatus.LOADING

/** What the page says instead of rows; null while loading or when there are rows. */
@StringRes
internal fun ForYouState.message(): Int? = when (status) {
    ForYouStatus.NEEDS_KEY -> R.string.for_you_needs_key
    ForYouStatus.NEEDS_TASTE -> R.string.for_you_needs_taste
    ForYouStatus.FAILED -> R.string.for_you_failed
    ForYouStatus.READY -> R.string.for_you_nothing_new.takeIf { rows.isEmpty() }
    ForYouStatus.UNAVAILABLE, ForYouStatus.LOADING -> null
}

/** Asks for new picks when a page showing them opens, and again once they become possible. */
@Composable
internal fun RefreshForYou(status: ForYouStatus, refresh: () -> Unit) {
    LaunchedEffect(status) { refresh() }
}
