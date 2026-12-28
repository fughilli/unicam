package dev.unicam.ui

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.layout.offset
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.IntOffset
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.roundToInt
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.PathFillType
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.addPathNodes
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp

object Icons {
    private fun icon(path: String, line: Float = 0f) = ImageVector.Builder(defaultWidth = 24.dp, defaultHeight = 24.dp, viewportWidth = 24f, viewportHeight = 24f).run {
        val white = SolidColor(Color.White)
        if (line > 0) addPath(addPathNodes(path), stroke = white, strokeLineWidth = line, strokeLineCap = StrokeCap.Round, strokeLineJoin = StrokeJoin.Round)
        else addPath(addPathNodes(path), PathFillType.EvenOdd, fill = white)
        build()
    }

    val Photo = icon("M9,4L7.2,6H4A2,2 0 0 0 2,8V18A2,2 0 0 0 4,20H20A2,2 0 0 0 22,18V8A2,2 0 0 0 20,6H16.8L15,4ZM12,17.2A4.2,4.2 0 1 1 12,8.8A4.2,4.2 0 1 1 12,17.2Z")
    val Video = icon("M4,6H14.5A2,2 0 0 1 16.5,8V16A2,2 0 0 1 14.5,18H4A2,2 0 0 1 2,16V8A2,2 0 0 1 4,6ZM18,10.6L22,7.2V16.8L18,13.4Z")
    val Flip = icon("M4.5,11A7.7,7.7 0 0 1 18.3,7.4M18.8,3.2V7.8H14.2M19.5,13A7.7,7.7 0 0 1 5.7,16.6M5.2,20.8V16.2H9.8", 2f)
    val Pause = icon("M7,5H10V19H7ZM14,5H17V19H14Z")
    val Resume = icon("M8,5L19,12L8,19Z")
}

@Composable
fun IconButton(icon: ImageVector, label: String, enabled: Boolean = true, onClick: () -> Unit) {
    Box(
        Modifier.size(44.dp).clip(CircleShape).background(Color(0x33FFFFFF)).clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .semantics { contentDescription = label }, Alignment.Center,
    ) { Image(icon, null, Modifier.size(24.dp).upright(), alpha = if (enabled) 1f else 0.4f) }
}

/** Photo on the left, video on the right. A tap anywhere switches; the thumb can also be dragged, and snaps to an end. */
@Composable
fun ModeSwitch(photo: Boolean, enabled: Boolean, onChange: (Boolean) -> Unit) {
    val density = LocalDensity.current
    val travel = with(density) { 38.dp.toPx() }
    val flick = with(density) { 200.dp.toPx() }
    val scope = rememberCoroutineScope()
    val at = remember { Animatable(if (photo) 0f else 1f) }
    var video by remember { mutableStateOf(!photo) }
    var dragging by remember { mutableStateOf(false) }
    LaunchedEffect(photo) { video = !photo }
    LaunchedEffect(video, dragging) { if (!dragging) at.animateTo(if (video) 1f else 0f, spring(Spring.DampingRatioNoBouncy, 700f)) }
    fun set(to: Boolean) { video = to; if (to == photo) onChange(!to) }
    Box(
        Modifier.size(76.dp, 44.dp).clip(RoundedCornerShape(22.dp)).background(Color(0x33FFFFFF))
            .draggable(
                rememberDraggableState { by -> scope.launch(start = CoroutineStart.UNDISPATCHED) { at.snapTo((at.value + by / travel).coerceIn(0f, 1f)) } },
                Orientation.Horizontal, enabled,
                onDragStarted = { dragging = true },
                onDragStopped = { speed -> set(if (abs(speed) > flick) speed > 0 else at.value > 0.5f); dragging = false },
            )
            .clickable(enabled = enabled, role = Role.Switch, onClickLabel = if (video) "Switch to photos" else "Switch to video") { set(!video) }
            .semantics { contentDescription = if (video) "Video mode" else "Photo mode" },
    ) {
        Box(Modifier.offset { IntOffset((at.value * travel).roundToInt(), 0) }.size(38.dp, 44.dp).background(Color(0xFFFFC857), RoundedCornerShape(22.dp)))
        Row {
            for ((icon, end) in listOf(Icons.Photo to 0f, Icons.Video to 1f)) Box(Modifier.size(38.dp, 44.dp), Alignment.Center) {
                // Darkens as the thumb comes under it.
                val tint = lerp(Color.Black, Color.White, abs(at.value - end))
                Image(icon, null, Modifier.size(22.dp).upright(), colorFilter = ColorFilter.tint(tint), alpha = if (enabled) 1f else 0.4f)
            }
        }
    }
}
