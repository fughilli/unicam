package dev.unicam.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.unicam.CameraEngine
import dev.unicam.thermal.Mat3
import dev.unicam.thermal.ZoneField
import kotlin.math.ln
import kotlin.math.sqrt

/**
 * The laser rangefinder's zones as it reports them, over the part of the picture each one covers. Nothing is smoothed or
 * filled in: a zone without a reading stays empty. [camera] is the lens's matrix for this picture, and [toView] takes
 * the sensor's 0..1 to the view's.
 */
@Composable
fun DepthMap(engine: CameraEngine, camera: Mat3, turn: Int, toView: (Float, Float) -> Pair<Float, Float>) {
    val zones by engine.laser.collectAsStateWithLifecycle()
    val text = rememberTextMeasurer(cacheSize = 128)
    Canvas(Modifier.fillMaxSize()) {
        val mm = zones ?: return@Canvas
        val n = sqrt(mm.size.toDouble()).toInt()
        if (n < 2 || n * n != mm.size) return@Canvas
        fun corner(col: Int, row: Int): Offset? {
            val (u, v) = camera.map((col * 2.0 / n - 1) * ZoneField.HALF, (row * 2.0 / n - 1) * ZoneField.HALF) ?: return null
            val (x, y) = toView(u.toFloat(), v.toFloat())
            return Offset(x * size.width, y * size.height)
        }
        clipRect {
            for (row in 0 until n) for (col in 0 until n) {
                val d = mm[row * n + col]
                if (!ZoneField.seen(d)) continue
                val a = corner(col, row) ?: continue; val b = corner(col + 1, row + 1) ?: continue
                val cell = Rect(minOf(a.x, b.x), minOf(a.y, b.y), maxOf(a.x, b.x), maxOf(a.y, b.y)).deflate(0.5.dp.toPx())
                drawRect(distanceColor(d).copy(alpha = 0.4f), cell.topLeft, cell.size)
                if (minOf(cell.width, cell.height) < 30.dp.toPx()) continue
                val label = text.measure("%.2f".format(d / 1000), LABEL)
                rotate(turn.toFloat(), cell.center) {
                    drawText(label, topLeft = cell.center - Offset(label.size.width / 2f, label.size.height / 2f))
                }
            }
        }
    }
}

private val LABEL = TextStyle(color = Color.White, fontSize = 11.sp, shadow = Shadow(Color.Black, blurRadius = 6f))

/** Red at 10 cm through yellow and green to blue at 4 m, by ratio, so that near things differ as clearly as far ones. */
private fun distanceColor(mm: Float) = Color.hsv(240f * (ln(mm / 100) / ln(40f)).coerceIn(0f, 1f), 1f, 1f)
