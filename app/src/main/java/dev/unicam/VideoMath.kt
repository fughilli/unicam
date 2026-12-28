package dev.unicam

import kotlin.math.ln
import kotlin.math.pow
import kotlin.math.roundToInt

object VideoMath {
    fun autoBitrateMbps(w: Int, h: Int, fps: Int, codec: Codec, hdr: Boolean): Int {
        val bitsPerPixel = if (codec == Codec.AVC) 0.24 else 0.18
        // Bitrate need grows slower than frame rate, because neighbouring frames are more alike.
        val fpsScale = 30 * (fps / 30.0).pow(0.65)
        return (w.toDouble() * h * fpsScale * bitsPerPixel * (if (hdr) 1.2 else 1.0) / 1e6).roundToInt().coerceAtLeast(4)
    }

    /**
     * Camera2 tonemap curve (in,out pairs) that lifts shadows and rolls off highlights to leave room for grading.
     * [flatness] 0..1 goes from a mild to a strong log shape.
     */
    fun flatCurve(flatness: Float, points: Int): FloatArray {
        val k = 8.0 * 60.0.pow(flatness.coerceIn(0f, 1f).toDouble())
        val lift = 0.06 * flatness
        return FloatArray(points * 2) { i ->
            // Points are packed towards black, where the curve bends hardest.
            val x = (i / 2 / (points - 1.0)).pow(2.0)
            if (i % 2 == 0) x.toFloat() else (lift + (1 - lift) * ln(1 + k * x) / ln(1 + k)).toFloat().coerceIn(0f, 1f)
        }
    }

    /** Approximate white-balance gains [R, G, B] that neutralise a light of [kelvin]; only used without native CCT support. */
    fun gainsForKelvin(kelvin: Int, tint: Int): FloatArray {
        val t = kelvin / 100.0
        val r = if (t <= 66) 255.0 else 329.7 * (t - 60).pow(-0.1332)
        val g = if (t <= 66) 99.47 * ln(t) - 161.12 else 288.12 * (t - 60).pow(-0.0755)
        val b = if (t >= 66) 255.0 else if (t <= 19) 1.0 else 138.52 * ln(t - 10) - 305.04
        // Typical sensors see green about twice as strongly as red or blue in daylight.
        val rg = 2.0 * (g / r.coerceIn(1.0, 255.0)).pow(1.4)
        val bg = 1.8 * (g / b.coerceIn(1.0, 255.0)).pow(1.1)
        val greenGain = 1.0 - tint / 200.0
        val min = minOf(rg, bg, greenGain)
        return floatArrayOf((rg / min).toFloat(), (greenGain / min).toFloat(), (bg / min).toFloat())
            .also { for (i in it.indices) it[i] = it[i].coerceIn(1f, 8f) }
    }

    /** Maps a tap in the preview (0..1, as displayed) to the sensor's own orientation (0..1). */
    fun viewToSensor(x: Float, y: Float, sensorOrientation: Int, displayDegrees: Int, front: Boolean): Pair<Float, Float> {
        val vx = if (front) 1 - x else x
        val rot = ((if (front) sensorOrientation + displayDegrees else sensorOrientation - displayDegrees) + 360) % 360
        return uprightToSensor(vx, y, rot)
    }

    /** The other way round. */
    fun sensorToView(u: Float, v: Float, sensorOrientation: Int, displayDegrees: Int, front: Boolean): Pair<Float, Float> {
        val rot = ((if (front) sensorOrientation + displayDegrees else sensorOrientation - displayDegrees) + 360) % 360
        val (x, y) = sensorToUpright(u, v, rot)
        return (if (front) 1 - x else x) to y
    }

    /** [rot] is the clockwise turn that makes the sensor's picture upright. All positions are 0..1. */
    fun uprightToSensor(x: Float, y: Float, rot: Int): Pair<Float, Float> = when (rot) {
        90 -> y to 1 - x
        180 -> 1 - x to 1 - y
        270 -> 1 - y to x
        else -> x to y
    }

    fun sensorToUpright(u: Float, v: Float, rot: Int) = uprightToSensor(u, v, (360 - rot) % 360)

    /** Position in the thermal picture for one in the camera's, when they differ by quarter turns only. */
    fun turned(u: Float, v: Float, turn: Int) = uprightToSensor(u, v, (4 - turn % 4) % 4 * 90)

    fun recordingRotation(sensorOrientation: Int, deviceDegrees: Int, front: Boolean): Int =
        ((if (front) sensorOrientation - deviceDegrees else sensorOrientation + deviceDegrees) + 360) % 360
}
