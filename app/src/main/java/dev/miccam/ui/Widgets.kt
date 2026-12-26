package dev.miccam.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.layout.wrapContentHeight
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.exp
import kotlin.math.ln

val Dim = Color(0xB3FFFFFF)

@Composable
fun Chip(text: String, selected: Boolean, enabled: Boolean = true, onClick: () -> Unit) {
    val bg = if (selected) MaterialTheme.colorScheme.primary else Color(0x33FFFFFF)
    val fg = if (selected) Color.Black else Color.White
    Text(
        text, color = if (enabled) fg else fg.copy(alpha = 0.4f), fontSize = 14.sp, maxLines = 1,
        fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
        modifier = Modifier.clip(RoundedCornerShape(20.dp)).background(if (enabled) bg else bg.copy(alpha = 0.15f))
            .clickable(enabled = enabled, onClick = onClick).heightIn(min = 40.dp).wrapContentHeight().padding(horizontal = 14.dp),
    )
}

@Composable
fun <T> Choice(title: String, options: List<Pair<String, T>>, selected: T, enabled: Boolean = true, onPick: (T) -> Unit) {
    if (options.size < 2) return
    Column(Modifier.fillMaxWidth().padding(vertical = 6.dp)) {
        Text(title, color = Dim, fontSize = 13.sp, modifier = Modifier.padding(bottom = 6.dp))
        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            options.forEach { (label, v) -> Chip(label, v == selected, enabled) { onPick(v) } }
        }
    }
}

@Composable
fun Dial(
    title: String, value: Float, range: ClosedFloatingPointRange<Float>, shown: String,
    log: Boolean = false, enabled: Boolean = true, onChange: (Float) -> Unit,
) {
    if (range.endInclusive <= range.start) return
    fun fwd(v: Float) = if (log) ln(v) else v
    Column(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(title, color = Dim, fontSize = 13.sp)
            Spacer(Modifier.weight(1f))
            Text(shown, color = Color.White, fontSize = 14.sp, fontWeight = FontWeight.Medium)
        }
        Slider(
            value = fwd(value.coerceIn(range)), enabled = enabled,
            onValueChange = { onChange((if (log) exp(it) else it).coerceIn(range)) },
            valueRange = fwd(range.start)..fwd(range.endInclusive),
        )
    }
}

@Composable
fun Toggle(title: String, on: Boolean, enabled: Boolean = true, onChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().padding(vertical = 2.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(title, color = if (enabled) Color.White else Dim, fontSize = 15.sp, modifier = Modifier.weight(1f))
        Switch(checked = on, enabled = enabled, onCheckedChange = onChange)
    }
}

@Composable
fun Note(text: String, warning: Boolean = false) =
    Text(text, color = if (warning) Color(0xFFFFB4A9) else Dim, fontSize = 13.sp, lineHeight = 18.sp, modifier = Modifier.padding(vertical = 4.dp))

fun shutterLabel(ns: Long): String =
    if (ns >= 400_000_000) "%.1f s".format(ns / 1e9) else "1/${Math.round(1e9 / ns)}"

fun focusLabel(d: Float): String = when {
    d <= 0.01f -> "∞"
    d < 1f -> "%.1f m".format(1 / d)
    else -> "%.0f cm".format(100 / d)
}
