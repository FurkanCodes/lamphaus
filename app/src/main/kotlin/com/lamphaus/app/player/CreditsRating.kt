package com.lamphaus.app.player

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.lamphaus.app.R
import com.lamphaus.app.ui.icon
import com.lamphaus.app.ui.label
import com.lamphaus.core.model.Reaction
import kotlinx.coroutines.delay

private const val SHOWN_MILLIS = 20_000L
private const val ANSWERED_MILLIS = 1_500L

/**
 * "Did you like it?" while a movie's credits roll (SHR-PROD-20), because many
 * viewers leave before the end. It never takes focus: Select must keep
 * pausing or skipping, not rate by accident, so TV reaches it with Right from
 * Skip credits or through the chrome. It leaves by itself, comes back with
 * the chrome, and is not offered for a movie already rated.
 */
@Composable
internal fun CreditsRating(
    inCredits: Boolean,
    reaction: Reaction?,
    controlsVisible: Boolean,
    isTelevision: Boolean,
    reducedMotion: Boolean,
    onReact: (Reaction) -> Unit,
    onFocusChanged: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
) {
    var answered by remember { mutableStateOf(false) }
    var timedOut by remember { mutableStateOf(false) }
    var focused by remember { mutableStateOf(false) }
    LaunchedEffect(inCredits) {
        answered = false
        timedOut = false
    }
    LaunchedEffect(inCredits, reaction, answered, focused) {
        // An answer shows for a moment; the question waits while it has focus.
        if (!inCredits || (focused && !answered)) return@LaunchedEffect
        delay(if (answered) ANSWERED_MILLIS else SHOWN_MILLIS)
        timedOut = true
    }
    AnimatedVisibility(
        visible = inCredits && (reaction == null || answered) && (!timedOut || controlsVisible),
        enter = if (reducedMotion) EnterTransition.None else fadeIn(tween(220)),
        exit = if (reducedMotion) ExitTransition.None else fadeOut(tween(160)),
        modifier = modifier,
    ) {
        DisposableEffect(Unit) {
            onDispose {
                focused = false
                onFocusChanged(false)
            }
        }
        Column(
            Modifier
                .onFocusChanged {
                    focused = it.hasFocus
                    onFocusChanged(it.hasFocus)
                }
                .clip(RoundedCornerShape(12.dp))
                .background(Color(0xE3191919))
                .padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                stringResource(R.string.credits_rating_question),
                color = PlayerOnSurface,
                fontFamily = PlayerFont,
                fontWeight = FontWeight.SemiBold,
                fontSize = if (isTelevision) 15.sp else 14.sp,
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Reaction.entries.forEach { choice ->
                    ReactionButton(choice, selected = reaction == choice, isTelevision = isTelevision) {
                        answered = true
                        timedOut = false
                        onReact(choice)
                    }
                }
            }
        }
    }
}

@Composable
private fun ReactionButton(reaction: Reaction, selected: Boolean, isTelevision: Boolean, onClick: () -> Unit) {
    var focused by remember { mutableStateOf(false) }
    val shape = RoundedCornerShape(if (isTelevision) 4.dp else 8.dp)
    val content = if (focused) PlayerFocusedContent else PlayerOnSurface
    Row(
        Modifier
            .onFocusChanged { focused = it.isFocused }
            .clip(shape)
            .background(if (focused) PlayerFocused else Color.White.copy(alpha = if (selected) 0.24f else 0.10f))
            .then(if (focused && isTelevision) Modifier.border(3.dp, PlayerPrimary, shape) else Modifier)
            .toggleable(value = selected, role = Role.Switch, onValueChange = { onClick() })
            .heightIn(min = 48.dp)
            .padding(horizontal = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Icon(reaction.icon(selected), contentDescription = null, tint = content, modifier = Modifier.size(20.dp))
        Text(stringResource(reaction.label), color = content, fontFamily = PlayerFont, fontSize = if (isTelevision) 15.sp else 14.sp)
    }
}
