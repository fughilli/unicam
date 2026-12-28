package dev.unicam.ui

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
import androidx.compose.ui.semantics.selected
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

/** Photo or video, with the current one lit. */
@Composable
fun ModeSwitch(photo: Boolean, enabled: Boolean, onChange: (Boolean) -> Unit) {
    Row(Modifier.clip(RoundedCornerShape(22.dp)).background(Color(0x33FFFFFF))) {
        for ((mode, icon, label) in listOf(Triple(true, Icons.Photo, "Photo mode"), Triple(false, Icons.Video, "Video mode"))) {
            val on = mode == photo
            Box(
                Modifier.size(38.dp, 44.dp).clip(RoundedCornerShape(22.dp)).background(if (on) Color(0xFFFFC857) else Color.Transparent)
                    .clickable(enabled = enabled, role = Role.Tab) { onChange(mode) }.semantics { contentDescription = label; selected = on }, Alignment.Center,
            ) { Image(icon, null, Modifier.size(22.dp).upright(), colorFilter = ColorFilter.tint(if (on) Color.Black else Color.White), alpha = if (enabled) 1f else 0.4f) }
        }
    }
}
