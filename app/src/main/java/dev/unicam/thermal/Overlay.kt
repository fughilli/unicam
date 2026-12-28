package dev.unicam.thermal

import kotlin.math.abs
import kotlin.math.sqrt

/** Distances over the picture from the phone's laser rangefinder: an 8×8 grid, in 1/metres, rows and columns as in the sensor image. */
class ZoneField(val diopters: FloatArray) {
    /** At a view direction; the outermost zones stand in for everything beyond them. */
    fun at(rayX: Double, rayY: Double): Double {
        val x = ((rayX / HALF + 1) * N / 2 - 0.5).coerceIn(0.0, N - 1.0); val y = ((rayY / HALF + 1) * N / 2 - 0.5).coerceIn(0.0, N - 1.0)
        val i = x.toInt().coerceAtMost(N - 2); val j = y.toInt().coerceAtMost(N - 2)
        val a = x - i; val b = y - j; val k = j * N + i
        return (diopters[k] * (1 - a) + diopters[k + 1] * a) * (1 - b) + (diopters[k + N] * (1 - a) + diopters[k + N + 1] * a) * b
    }

    /** Moves part of the way to [next]: noise averages out, while something that really moved is followed at once. */
    fun towards(next: ZoneField) = ZoneField(FloatArray(N * N) { i ->
        val d = next.diopters[i] - diopters[i]
        diopters[i] + d * if (abs(d) > 0.15f + 0.15f * diopters[i]) 0.6f else 0.15f
    })

    companion object {
        const val N = 8
        /** Tangent of half the grid's field of view, estimated from views where a knee and a hand filled known zones. */
        const val HALF = 0.38

        /** Whether a zone, in millimetres, holds a reading at all. */
        fun seen(mm: Float) = mm.isFinite() && mm > 0

        /** Typical distance in the middle of the laser's square grid of [zones], in the same unit; null if too few saw anything. */
        fun middle(zones: FloatArray): Float? {
            val n = sqrt(zones.size.toDouble()).toInt()
            if (n < 4 || n * n != zones.size) return null
            val mid = n / 4 until n - n / 4
            val good = mid.flatMap { y -> mid.map { zones[y * n + it] } }.filter { it in 50f..8000f }.sorted()
            return if (good.size * 2 > mid.count() * mid.count()) good[good.size / 2] else null
        }

        /** From millimetres. Null when too much of the grid saw nothing. */
        fun of(mm: FloatArray): ZoneField? {
            if (mm.size != N * N) return null
            val d = FloatArray(N * N) { if (mm[it] in 100f..2995f) 1000 / mm[it] else Float.NaN }
            fun around(i: Int, of: FloatArray) = buildList {
                for (y in maxOf(i / N - 1, 0)..minOf(i / N + 1, N - 1)) for (x in maxOf(i % N - 1, 0)..minOf(i % N + 1, N - 1))
                    if (y * N + x != i && !of[y * N + x].isNaN()) add(of[y * N + x])
            }
            // A zone unlike every zone around it is a misreading: anything real spans more than one.
            val clean = FloatArray(N * N) { i -> d[i].takeIf { v -> !v.isNaN() && around(i, d).count { abs(it - v) < 0.1f + 0.15f * v } >= 2 } ?: Float.NaN }
            if (clean.count { !it.isNaN() } < N * N * 5 / 8) return null
            var filled = clean
            while (filled.any { it.isNaN() }) {
                val from = filled
                filled = FloatArray(N * N) { i -> if (!from[i].isNaN()) from[i] else around(i, from).sorted().let { if (it.isEmpty()) Float.NaN else it[it.size / 2] } }
            }
            return ZoneField(filled)
        }
    }
}

/**
 * Takes the phone camera's picture (0..1, sensor orientation) to thermal pixels. The lenses are far apart, so the match
 * depends on distance: [shift] is how far things move per 1/metre. The distance is [diopters] everywhere, or, with a
 * [field], that of the field plus [diopters].
 */
class Overlay(val far: Mat3, val shift: DoubleArray, private val rays: Mat3, val field: ZoneField?, val diopters: Double) {
    private val back = far.inverse()
    /** Scale and start that take the picture's 0..1 to the grid's 0..1. */
    val gridX = floatArrayOf((rays.m[0] / ZoneField.HALF / 2).toFloat(), ((rays.m[2] / ZoneField.HALF + 1) / 2).toFloat())
    val gridY = floatArrayOf((rays.m[4] / ZoneField.HALF / 2).toFloat(), ((rays.m[5] / ZoneField.HALF + 1) / 2).toFloat())

    fun depth(u: Double, v: Double): Double {
        if (field == null) return diopters
        val (x, y) = rays.map(u, v) ?: return diopters
        return (field.at(x, y) + diopters).coerceAtLeast(0.0)
    }

    fun map(u: Double, v: Double): Pair<Double, Double>? {
        val d = depth(u, v); val m = far.m
        val w = m[6] * u + m[7] * v + m[8] - d * shift[2]
        if (w <= 1e-9) return null
        return (m[0] * u + m[1] * v + m[2] - d * shift[0]) / w to (m[3] * u + m[4] * v + m[5] - d * shift[1]) / w
    }

    /** Where a thermal pixel would be if it were [d] 1/metres away. */
    private fun unmap(x: Double, y: Double, d: Double): Pair<Double, Double>? {
        val b = back.m
        fun row(r: Int, a: Double, c: Double, e: Double) = b[r * 3] * a + b[r * 3 + 1] * c + b[r * 3 + 2] * e
        val scale = (1 - d * row(2, shift[0], shift[1], shift[2])) / row(2, x, y, 1.0)
        if (scale <= 1e-9) return null
        return scale * row(0, x, y, 1.0) + d * row(0, shift[0], shift[1], shift[2]) to scale * row(1, x, y, 1.0) + d * row(1, shift[0], shift[1], shift[2])
    }

    /** Where a thermal pixel lies in the picture: the nearest surface that it can be on. */
    fun unmap(x: Double, y: Double): Pair<Double, Double>? {
        if (field == null) return unmap(x, y, diopters)
        val top = field.diopters.max() + diopters + 0.01
        if (top <= 0) return unmap(x, y, 0.0)
        var lastD = top; var lastGap: Double? = null
        for (i in 0..STEPS) {
            val d = top * (STEPS - i) / STEPS
            val at = unmap(x, y, d) ?: continue
            val gap = depth(at.first, at.second) - d
            val before = lastGap
            if (gap >= 0) return unmap(x, y, if (before == null) d else lastD + (d - lastD) * before / (before - gap))
            lastD = d; lastGap = gap
        }
        return unmap(x, y, 0.0)
    }

    private companion object { const val STEPS = 48 }
}
