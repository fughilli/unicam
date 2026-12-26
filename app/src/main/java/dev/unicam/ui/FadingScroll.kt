package dev.unicam.ui

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.unit.dp
import kotlin.math.abs

/** Scrolls, and fades out at each edge that has more behind it. The fade shrinks to nothing as that end is reached. */
@Composable
fun Modifier.fadingScroll(vertical: Boolean): Modifier {
    val state = rememberScrollState()
    // On a layer of its own, so that only this content fades and not what is behind it.
    val faded = graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }.drawWithContent {
        drawContent()
        val length = if (vertical) size.height else size.width
        val most = minOf(36.dp.toPx(), length / 4)
        fun at(p: Float) = if (vertical) Offset(0f, p) else Offset(p, 0f)
        fun fade(edge: Float, inward: Float) = drawRect(
            Brush.linearGradient(listOf(Color.Transparent, Color.Black), at(edge), at(edge + inward)),
            at(minOf(edge, edge + inward)), if (vertical) Size(size.width, abs(inward)) else Size(abs(inward), size.height),
            blendMode = BlendMode.DstIn)
        val before = minOf(most, state.value.toFloat())
        val after = if (state.maxValue == Int.MAX_VALUE) 0f else minOf(most, (state.maxValue - state.value).toFloat())
        if (before > 0) fade(0f, before)
        if (after > 0) fade(length, -after)
    }
    return if (vertical) faded.verticalScroll(state) else faded.horizontalScroll(state)
}
