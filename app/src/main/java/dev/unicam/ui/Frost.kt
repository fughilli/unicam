package dev.unicam.ui

import android.graphics.Bitmap
import android.os.Handler
import android.os.Looper
import android.view.PixelCopy
import android.view.SurfaceView
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.BlurredEdgeTreatment
import androidx.compose.ui.draw.blur
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume
import kotlin.math.roundToInt

/** What the viewfinder shows, for [Frost] to blur. */
class Backdrop {
    var view by mutableStateOf<SurfaceView?>(null)
    /** Where the picture is on screen. */
    var bounds by mutableStateOf(Rect.Zero)
    var picture by mutableStateOf<ImageBitmap?>(null)
    /**
     * Clockwise turn that [picture] still needs. A camera drawing straight to the screen has its picture turned with the
     * display only as it is shown, so copies are upright for the phone's natural position instead.
     */
    var turn by mutableStateOf(0)
}

/**
 * Frosted glass over the viewfinder. The picture is on a layer of its own that Compose cannot blur, so small copies of
 * it are taken while the glass shows. [amount] is 0 for none to 1.
 */
@Composable
fun Frost(backdrop: Backdrop, amount: () -> Float, shape: Shape, modifier: Modifier) {
    val view = backdrop.view
    LaunchedEffect(view) {
        if (view == null) return@LaunchedEffect
        val main = Handler(Looper.getMainLooper())
        // The screen may still be drawing the last one while the next is filled.
        val ring = arrayOfNulls<Bitmap>(3)
        var n = 0
        while (true) {
            if (view.holder.surface.isValid && view.width > 0 && view.height > 0) {
                val scale = LONG_SIDE / maxOf(view.width, view.height)
                val w = (view.width * scale).roundToInt().coerceAtLeast(1); val h = (view.height * scale).roundToInt().coerceAtLeast(1)
                val b = ring[n]?.takeIf { it.width == w && it.height == h } ?: Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).also { ring[n] = it }
                val ok = suspendCancellableCoroutine { c ->
                    // Throws if the surface went away in the meantime.
                    runCatching { PixelCopy.request(view, b, { r -> if (c.isActive) c.resume(r == PixelCopy.SUCCESS) }, main) }
                        .onFailure { if (c.isActive) c.resume(false) }
                }
                if (ok) { backdrop.picture = b.asImageBitmap(); n = (n + 1) % ring.size }
            }
            delay(33)
        }
    }
    var at by remember { mutableStateOf(Offset.Zero) }
    Box(modifier.onGloballyPositioned { at = it.positionInRoot() }.graphicsLayer { alpha = amount().coerceIn(0f, 1f) }.clip(shape)) {
        Canvas(Modifier.fillMaxSize().blur(28.dp, BlurredEdgeTreatment.Rectangle)) {
            drawRect(Color.Black)
            val r = backdrop.bounds
            backdrop.picture?.let {
                val middle = r.center - at
                val (w, h) = if (backdrop.turn % 180 == 0) r.width to r.height else r.height to r.width
                rotate(backdrop.turn.toFloat(), middle) {
                    drawImage(it, dstOffset = IntOffset((middle.x - w / 2).roundToInt(), (middle.y - h / 2).roundToInt()),
                        dstSize = IntSize(w.roundToInt(), h.roundToInt()), filterQuality = FilterQuality.Medium)
                }
            }
        }
        // Dark enough for white text over a bright scene.
        Box(Modifier.fillMaxSize().background(Color(0x73000000)).background(Color(0x14FFFFFF)).border(1.dp, Color(0x26FFFFFF), shape))
    }
}

private const val LONG_SIDE = 192f
