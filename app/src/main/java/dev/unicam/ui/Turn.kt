package dev.unicam.ui

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.layout
import androidx.compose.ui.unit.Constraints

// The screen never rotates with the phone: every control keeps its place on it, and only what is read turns upright.

/** Degrees clockwise that make a pictogram upright for whoever holds the phone. */
val LocalTurn = compositionLocalOf<State<Float>> { mutableFloatStateOf(0f) }

/** Follows [turn], a multiple of 90, the short way round. */
@Composable
fun animateTurn(turn: Int): State<Float> {
    val last = remember { intArrayOf(turn) }
    last[0] += (turn - last[0]).mod(360).let { if (it > 180) it - 360 else it }
    return animateFloatAsState(last[0].toFloat(), tween(250), label = "turn")
}

/** Turns a pictogram in place. */
@Composable
fun Modifier.upright(): Modifier { val turn = LocalTurn.current; return graphicsLayer { rotationZ = turn.value } }

/** Lays the content out for a phone turned by [turn], a multiple of 90, within the same space. Fades it in after a turn. */
@Composable
fun Modifier.turned(turn: Int): Modifier {
    val seen = remember { intArrayOf(turn) }
    val shown = remember { Animatable(1f) }
    LaunchedEffect(turn) { if (seen[0] != turn) { seen[0] = turn; shown.snapTo(0f); shown.animateTo(1f, tween(250)) } }
    return layout { m, c ->
        val across = turn % 180 != 0
        val p = m.measure(if (across) Constraints(c.minHeight, c.maxHeight, c.minWidth, c.maxWidth) else c)
        val w = if (across) p.height else p.width
        val h = if (across) p.width else p.height
        layout(w, h) { p.placeWithLayer((w - p.width) / 2, (h - p.height) / 2) { rotationZ = turn.toFloat(); alpha = shown.value } }
    }
}
