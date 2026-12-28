package com.lamphaus.app.ui

import androidx.annotation.StringRes
import androidx.compose.ui.graphics.vector.ImageVector
import com.lamphaus.app.R
import com.lamphaus.app.ui.icons.LamphausIcons
import com.lamphaus.core.model.Reaction

/** The reaction's name, the label of its toggle wherever the state shows beside it. */
@get:StringRes
internal val Reaction.label: Int
    get() = when (this) {
        Reaction.LOVED -> R.string.reaction_loved
        Reaction.NOT_FOR_ME -> R.string.reaction_not_for_me
    }

/** What choosing it in a menu does: a reaction already set is cleared (SHR-PROD-02). */
@StringRes
internal fun Reaction.menuLabel(current: Reaction?): Int = when {
    this != current -> label
    this == Reaction.LOVED -> R.string.reaction_remove_loved
    else -> R.string.reaction_remove_not_for_me
}

internal fun Reaction.icon(selected: Boolean): ImageVector = when (this) {
    Reaction.LOVED -> if (selected) LamphausIcons.HeartSolid else LamphausIcons.Heart
    Reaction.NOT_FOR_ME -> if (selected) LamphausIcons.HandThumbDownSolid else LamphausIcons.HandThumbDown
}
