package com.lamphaus.app.player

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.lamphaus.core.model.Reaction
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

/** SHR-PROD-20: rating a movie while its credits roll. */
class CreditsRatingTest {
    @get:Rule
    val compose = createComposeRule()

    private var inCredits by mutableStateOf(false)
    private var reaction by mutableStateOf<Reaction?>(null)
    private var controls by mutableStateOf(false)

    @Test
    fun SHR_PROD_20_asksInTheCreditsWithoutTakingFocusThenLeavesUntilTheChromeReturns() {
        show()
        compose.onNodeWithText(QUESTION).assertDoesNotExist()
        compose.runOnUiThread { inCredits = true }
        compose.mainClock.advanceTimeBy(1_000)
        compose.onNodeWithText(QUESTION).assertIsDisplayed()
        compose.onNode(isFocused()).assertDoesNotExist()

        compose.mainClock.advanceTimeBy(21_000)
        compose.onNodeWithText(QUESTION).assertDoesNotExist()
        compose.runOnUiThread { controls = true }
        compose.mainClock.advanceTimeBy(1_000)
        compose.onNodeWithText(QUESTION).assertIsDisplayed()
    }

    @Test
    fun SHR_PROD_20_anAnswerShowsBrieflyThenLeaves() {
        inCredits = true
        show()
        compose.mainClock.advanceTimeBy(1_000)
        compose.onNodeWithText("Loved it").performClick()
        compose.mainClock.advanceTimeBy(300)
        assertEquals(Reaction.LOVED, reaction)
        compose.onNodeWithText("Loved it").assertIsOn()
        compose.mainClock.advanceTimeBy(3_000)
        compose.onNodeWithText(QUESTION).assertDoesNotExist()
    }

    @Test
    fun SHR_PROD_20_aRatedMovieIsNotAskedAbout() {
        inCredits = true
        reaction = Reaction.NOT_FOR_ME
        show()
        compose.mainClock.advanceTimeBy(1_000)
        compose.onNodeWithText(QUESTION).assertDoesNotExist()
    }

    private fun show() {
        compose.mainClock.autoAdvance = false
        compose.setContent {
            CreditsRating(
                inCredits = inCredits,
                reaction = reaction,
                controlsVisible = controls,
                isTelevision = false,
                reducedMotion = true,
                onReact = { reaction = it },
                onFocusChanged = {},
            )
        }
    }

    private companion object {
        const val QUESTION = "Did you like it?"
    }
}
