package dev.unicam.thermal

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import dev.unicam.Settings
import dev.unicam.VideoMath

/** Temperatures and the colour scale, drawn into the picture so that video and photos carry them. */
class ThermalHud {
    private var front: Bitmap? = null
    private var back: Bitmap? = null
    private val lock = Any()
    @Volatile var version = 0
        private set
    private var frontRotation = 90

    /** Runs [use] with the newest labels, which stay unchanged meanwhile. */
    fun with(use: (Bitmap, rotation: Int) -> Unit) = synchronized(lock) { front?.let { use(it, frontRotation) } }

    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply { typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD) }
    private val shape = Paint(Paint.ANTI_ALIAS_FLAG)

    /**
     * [rot] is the clockwise turn from the sensor image to upright. With [box], only that is outlined and its hot spot
     * marked, as when lining up; otherwise everything goes where [shown] puts it. Colours run from [low] to [high].
     */
    fun paint(img: ThermalImage, s: Settings, rot: Int, spots: List<Spot>, box: Pair<RectF, Mat3>?, shown: Overlay?, low: Float, high: Float) {
        val long = 1080 * maxOf(s.width, s.height) / minOf(s.width, s.height)
        val w = if (rot % 180 != 0) 1080 else long
        val h = if (rot % 180 != 0) long else 1080
        val b = back?.takeIf { it.width == w && it.height == h } ?: Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val c = Canvas(b)
        c.drawColor(0, PorterDuff.Mode.CLEAR)
        // Thermal pixels to label pixels, by way of the camera picture or the inset.
        val inInset = box?.second?.inverse()
        fun place(x: Double, y: Double): Pair<Float, Float>? {
            val (a, d) = (if (inInset != null) inInset.map(x, y) else shown?.unmap(x, y)) ?: return null
            val (px, py) = if (box != null) a.toFloat() to d.toFloat() else VideoMath.sensorToUpright(a.toFloat(), d.toFloat(), rot)
            return if (px in 0f..1f && py in 0f..1f) px * w to py * h else null
        }
        if (box != null) {
            shape.style = Paint.Style.STROKE; shape.strokeWidth = 4f; shape.color = Color.WHITE
            c.drawRect(box.first.left * w, box.first.top * h, box.first.right * w, box.first.bottom * h, shape)
            (img.hotBlob() as? ThermalImage.Blob.Found)?.let { f -> place(f.x, f.y)?.let { marker(c, it, 0xFF7CE38B.toInt(), null) } }
        } else if (s.thermalMode != ThermalMode.OFF) {
            if (s.showExtremes) for ((i, color) in listOf(img.cold to 0xFF7FC8FF.toInt(), img.hot to 0xFFFF6B5E.toInt()))
                place(i % img.w + 0.5, i / img.w + 0.5)?.let { marker(c, it, color, Thermal.degrees(img.celsius[i], s.fahrenheit)) }
            for (p in spots) place(p.x, p.y)?.let { marker(c, it, Color.WHITE, "${p.id}  ${Thermal.degrees(img.at(p.x, p.y), s.fahrenheit)}") }
            scaleBar(c, w, h, s, low, high)
        }
        synchronized(lock) { back = front; front = b; frontRotation = rot; version++ }
    }

    private fun marker(c: Canvas, at: Pair<Float, Float>, color: Int, label: String?) {
        val (x, y) = at
        for ((ink, width) in listOf(0xB0000000.toInt() to 9f, color to 4f)) {
            shape.style = Paint.Style.STROKE; shape.color = ink; shape.strokeWidth = width
            c.drawLine(x - 26, y, x - 8, y, shape); c.drawLine(x + 8, y, x + 26, y, shape)
            c.drawLine(x, y - 26, x, y - 8, shape); c.drawLine(x, y + 8, x, y + 26, shape)
        }
        if (label == null) return
        text.textSize = 38f
        val tw = text.measureText(label)
        // Keep the label on the picture near its edges.
        val left = if (x + 34 + tw + 20 > c.width) x - 34 - tw - 20 else x + 34
        val top = (y - 28).coerceIn(4f, c.height - 60f)
        tag(c, label, left, top, tw, color)
    }

    private fun tag(c: Canvas, label: String, left: Float, top: Float, tw: Float, color: Int) {
        shape.style = Paint.Style.FILL; shape.color = 0xA0000000.toInt()
        c.drawRoundRect(left, top, left + tw + 20, top + 54, 12f, 12f, shape)
        text.color = color
        c.drawText(label, left + 10, top + 41, text)
    }

    private fun scaleBar(c: Canvas, w: Int, h: Int, s: Settings, low: Float, high: Float) {
        // On the left, clear of the app's buttons.
        val bar = RectF(20f, h * 0.36f, 44f, h * 0.64f)
        shape.style = Paint.Style.FILL; shape.color = Color.BLACK
        c.drawRect(bar.left - 3, bar.top - 3, bar.right + 3, bar.bottom + 3, shape)
        shape.shader = LinearGradient(0f, bar.bottom, 0f, bar.top, s.palette.colors, null, Shader.TileMode.CLAMP)
        c.drawRect(bar, shape)
        shape.shader = null
        text.textSize = 34f
        for ((t, top) in listOf(high to bar.top - 64, low to bar.bottom + 10)) {
            val label = Thermal.degrees(t, s.fahrenheit)
            val tw = text.measureText(label)
            tag(c, label, 26f, top, tw, Color.WHITE)
        }
    }
}
