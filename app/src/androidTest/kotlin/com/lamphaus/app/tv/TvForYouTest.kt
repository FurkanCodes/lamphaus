package com.lamphaus.app.tv

import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.pressKey
import com.lamphaus.app.ui.CatalogBrowseState
import com.lamphaus.app.ui.CatalogBrowseTarget
import com.lamphaus.app.ui.ForYouReason
import com.lamphaus.app.ui.ForYouRow
import com.lamphaus.app.ui.ForYouState
import com.lamphaus.app.ui.ForYouStatus
import com.lamphaus.core.model.MediaPreview
import com.lamphaus.core.model.MediaType
import com.lamphaus.core.model.ProviderCatalog
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

/** SHR-PROD-20 on TV: D-pad reach, focus after a rating, return, and the empty states. */
class TvForYouTest {
    @get:Rule
    val compose = createComposeRule()

    private var forYou by mutableStateOf(ForYouState(ForYouStatus.READY, listOf(row("picked", ForYouReason.Picked, 1..8), row("gems", ForYouReason.Gems, 11..18))))
    private var restoreKey by mutableStateOf<String?>(null)
    private val entry = FocusRequester()
    private var focusedMedia: String? = null
    private var retried = 0

    @Test
    fun TV_NAV_05_theStripReachesTheRowsAndTheRowsReachEachOther() {
        show()
        compose.onNodeWithText("For you").assertIsDisplayed()
        press(Key.DirectionDown)
        assertEquals("Movie 1", focusedMedia)
        press(Key.DirectionRight)
        assertEquals("Movie 2", focusedMedia)
        press(Key.DirectionDown)
        assertEquals("Movie 11", focusedMedia)
        press(Key.DirectionUp)
        press(Key.DirectionUp)
        compose.onNode(isFocused() and hasText("For you")).assertExists()
    }

    @Test
    fun SHR_PROD_20_aRatedMovieHandsFocusToTheNextOne() {
        show()
        press(Key.DirectionDown)
        press(Key.DirectionRight)
        assertEquals("Movie 2", focusedMedia)

        compose.runOnIdle { forYou = forYou.copy(rows = forYou.rows.map { r -> r.copy(items = r.items.filterNot { it.name == "Movie 2" }) }) }
        compose.waitForIdle()

        assertEquals("Movie 3", focusedMedia)
        press(Key.DirectionRight)
        assertEquals("Movie 4", focusedMedia)
    }

    @Test
    fun TV_FOC_01_aRowThatDisappearsHandsFocusToTheStrip() {
        show()
        press(Key.DirectionDown)
        press(Key.DirectionDown)
        assertEquals("Movie 11", focusedMedia)
        compose.runOnIdle { forYou = forYou.copy(rows = forYou.rows.take(1)) }
        compose.waitForIdle()
        compose.onNode(isFocused() and hasText("For you")).assertExists()
    }

    @Test
    fun SHR_PROD_20_choosingATypeKeepsFocusOnTheStripAndSwapsThePage() {
        show()
        press(Key.DirectionRight)
        press(Key.DirectionCenter)
        compose.onNodeWithText("Picked for you").assertDoesNotExist()
        compose.onNode(isFocused() and hasText("Movies")).assertExists()
        press(Key.DirectionLeft)
        press(Key.DirectionCenter)
        compose.onNodeWithText("Picked for you").assertIsDisplayed()
    }

    @Test
    fun TV_NAV_07_returnFindsTheCardOrTheStripWhenItIsGone() {
        restoreKey = "movie:tt12"
        show(focus = false)
        assertEquals("Movie 12", focusedMedia)
        compose.runOnIdle { restoreKey = "movie:watched" }
        compose.waitForIdle()
        compose.onNode(isFocused() and hasText("For you")).assertExists()
        assertEquals(null, restoreKey)
    }

    @Test
    fun SHR_PROD_04_aFailureSaysSoWithRetry() {
        show()
        compose.runOnIdle { forYou = ForYouState(ForYouStatus.FAILED) }
        press(Key.DirectionDown)
        press(Key.DirectionCenter)
        assertEquals(1, retried)
    }

    private fun show(focus: Boolean = true) {
        compose.setContent {
            LamphausTvTheme {
                Box {
                    val browse = remember {
                        CatalogBrowseState(targets = listOf(browseTarget()))
                    }
                    TvDiscover(
                        browse = browse,
                        forYou = forYou,
                        onRefreshForYou = { force -> if (force) retried++ },
                        hasEnabledProviders = true,
                        onPrepare = {},
                        onBrowseType = {},
                        onBrowseCatalog = {},
                        onBrowseGenre = {},
                        onLoadMore = {},
                        onRetry = {},
                        onMedia = {},
                        onFocused = { focusedMedia = it.name },
                        initialFocusRequester = entry,
                        restoreMediaKey = restoreKey,
                        onFocusRestored = { restoreKey = null },
                    )
                }
            }
        }
        if (focus) compose.runOnIdle { entry.requestFocus() }
        compose.waitForIdle()
    }

    private fun press(key: Key) {
        compose.onRoot().performKeyInput { pressKey(key) }
        compose.waitForIdle()
    }

    private fun browseTarget() = CatalogBrowseTarget("p", "Add-on", "https://example.com/manifest.json", ProviderCatalog(id = "top", type = "movie", name = "Popular"))

    private fun row(id: String, reason: ForYouReason, ids: IntRange) =
        ForYouRow(id, reason, ids.map { MediaPreview("tt$it", MediaType.MOVIE, "movie", "Movie $it") })
}
