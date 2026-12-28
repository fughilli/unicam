package dev.unicam.ui

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Velocity
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.roundToInt

/** How far the controls are out, from 0 to 1. Follows a finger on the [Handle], and settles at an end otherwise. */
class Drawer(open: Boolean) {
    val position = Animatable(if (open) 1f else 0f).apply { updateBounds(0f, 1f) }
    var open by mutableStateOf(open)
    var dragging by mutableStateOf(false)
    /** Per second, as the finger let go. */
    var speed = 0f
    /** Whether any of it can be seen, or is about to be. */
    val showing by derivedStateOf { dragging || position.value > 0f }
}

@Composable
fun rememberDrawer(open: Boolean): Drawer {
    val drawer = remember { Drawer(open) }
    LaunchedEffect(open) { drawer.open = open }
    LaunchedEffect(drawer.open, drawer.dragging) {
        if (drawer.dragging) return@LaunchedEffect
        val speed = drawer.speed
        drawer.speed = 0f
        drawer.position.animateTo(if (drawer.open) 1f else 0f, spring(Spring.DampingRatioNoBouncy, 500f), speed)
    }
    return drawer
}

/**
 * Moves the drawer by dragging anywhere on this, including on lists inside it that cannot scroll any further. [travel]
 * is how many pixels the drawer moves between its two ends, and [turn] how far those lists are [turned].
 */
@Composable
fun Modifier.drags(drawer: Drawer, side: Boolean, turn: Int, travel: () -> Float, onOpen: (Boolean) -> Unit): Modifier {
    val scope = rememberCoroutineScope()
    val fling = with(LocalDensity.current) { 200.dp.toPx() }
    val range by rememberUpdatedState(travel)
    val report by rememberUpdatedState(onOpen)
    // Down and to the right both close it.
    fun move(by: Float) {
        val to = drawer.position.value - by / range().coerceAtLeast(1f)
        scope.launch(start = CoroutineStart.UNDISPATCHED) { drawer.position.snapTo(to.coerceIn(0f, 1f)) }
    }
    fun letGo(speed: Float) {
        drawer.speed = -speed / range().coerceAtLeast(1f)
        drawer.open = if (abs(speed) > fling) speed < 0 else drawer.position.value > 0.5f
        drawer.dragging = false
        report(drawer.open)
    }
    val lists = remember(drawer, side, turn) {
        object : NestedScrollConnection {
            // Lists report in their own directions. This is the closing one as they see it.
            val shut = when ((turn + if (side) 0 else 270) % 360) { 0 -> Offset(1f, 0f); 90 -> Offset(0f, -1f); 180 -> Offset(-1f, 0f); else -> Offset(0f, 1f) }
            fun along(o: Offset) = o.x * shut.x + o.y * shut.y
            fun only(v: Float) = shut * v
            override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
                // Once it is on the move, the drawer comes before the list.
                if (!drawer.dragging || source != NestedScrollSource.UserInput) return Offset.Zero
                move(along(available))
                return only(along(available))
            }
            override fun onPostScroll(consumed: Offset, available: Offset, source: NestedScrollSource): Offset {
                val by = along(available)
                if (by <= 0 || source != NestedScrollSource.UserInput) return Offset.Zero
                drawer.dragging = true
                move(by)
                return only(by)
            }
            override suspend fun onPreFling(available: Velocity): Velocity {
                if (!drawer.dragging) return Velocity.Zero
                letGo(along(Offset(available.x, available.y)))
                return available
            }
        }
    }
    return nestedScroll(lists).draggable(
        rememberDraggableState(::move), if (side) Orientation.Horizontal else Orientation.Vertical,
        onDragStarted = { drawer.dragging = true }, onDragStopped = { letGo(it) },
    )
}

/** Shows where to take hold of the drawer, and opens or closes it when tapped. */
@Composable
fun Handle(drawer: Drawer, side: Boolean, onOpen: (Boolean) -> Unit) {
    Canvas(
        (if (side) Modifier.width(HANDLE).fillMaxHeight() else Modifier.fillMaxWidth().height(HANDLE))
            .clickable(role = Role.Button) { drawer.open = !drawer.open; onOpen(drawer.open) }
            .semantics { contentDescription = if (drawer.open) "Hide controls" else "Show controls" }
    ) {
        // An arrow pointing the way it will go, flat halfway.
        val a = 11.dp.toPx(); val b = 5.dp.toPx() * (2 * drawer.position.value - 1)
        fun at(along: Float, out: Float) = center + if (side) Offset(out, along) else Offset(along, out)
        for (end in listOf(-a, a)) drawLine(Color.White, at(end, -b / 2), at(0f, b / 2), 3.dp.toPx(), StrokeCap.Round)
    }
}

val HANDLE = 28.dp

/** Shows the left [part] of the content, from 0 to 1, and takes up only that much width. */
fun Modifier.revealSide(part: () -> Float) = clipToBounds().layout { m, constraints ->
    val p = m.measure(constraints)
    layout((p.width * part().coerceIn(0f, 1f)).roundToInt(), p.height) { p.place(0, 0) }
}

/** Shows the top [part] of the content, from 0 to 1, and takes up only that much height. */
fun Modifier.reveal(part: () -> Float, onHeight: (Int) -> Unit = {}) = clipToBounds().layout { m, constraints ->
    val p = m.measure(constraints)
    onHeight(p.height)
    layout(p.width, (p.height * part().coerceIn(0f, 1f)).roundToInt()) { p.place(0, 0) }
}
