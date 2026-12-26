package dev.unicam.thermal

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/** The same moment seen by both cameras. [luma] is the camera picture in sensor orientation, [rays] maps its 0..1 to view directions. */
class ViewPair(val luma: FloatArray, val w: Int, val h: Int, val heat: ThermalImage, val diopters: Double, val rays: Mat3,
    /** The laser rangefinder's zones in millimetres, if it gave [diopters]; the focus distance is much rougher. */
    val zones: FloatArray? = null, val field: ZoneField? = null)

/**
 * Finds the thermal module's pose from ordinary scenes. Brightness and heat seldom agree, but the outlines of things
 * show up in both, so this looks for the pose at which edges lie on edges running the same way, over several views.
 */
object AutoAlign {
    /** [disagreement]: how far apart, in thermal pixels, two solutions from separate halves of the views are. */
    class Result(val pose: ThermalPose, val score: Double, val disagreement: Double) { val sure get() = disagreement < 4 * pose.sensor.scale && score > 0.2 }

    /**
     * Edge strength and direction per pixel, as strength × (cos 2a, sin 2a). The doubled angle makes light-to-dark
     * equal dark-to-light, and makes unrelated edges cancel out rather than add up.
     */
    class Edges(val c: FloatArray, val s: FloatArray, val w: Int, val h: Int) {
        fun blurred(sigma: Double) = Edges(blur(c, w, h, sigma), blur(s, w, h, sigma), w, h)
    }

    fun edges(picture: FloatArray, w: Int, h: Int, sigma: Double, floor: Float): Edges {
        val p = blur(picture, w, h, sigma)
        val gx = FloatArray(w * h); val gy = FloatArray(w * h); val power = FloatArray(w * h)
        for (y in 1 until h - 1) for (x in 1 until w - 1) {
            val i = y * w + x
            gx[i] = p[i + 1] - p[i - 1]; gy[i] = p[i + w] - p[i - w]
            power[i] = gx[i] * gx[i] + gy[i] * gy[i]
        }
        // Judged against the surroundings, so one very hot or very bright thing does not decide everything.
        val around = blur(power, w, h, w / 16.0)
        val base = floor * floor + 0.25f * power.average().toFloat()
        val c = FloatArray(w * h); val s = FloatArray(w * h)
        for (i in power.indices) if (power[i] > 0) {
            val strength = power[i] / (power[i] + around[i] + base)
            c[i] = strength * (gx[i] * gx[i] - gy[i] * gy[i]) / power[i]
            s[i] = strength * 2 * gx[i] * gy[i] / power[i]
        }
        return Edges(c, s, w, h)
    }

    /** Edges of one view, at falling amounts of blur. */
    class View(p: ViewPair) {
        val diopters = p.diopters
        val ranged = p.zones != null
        val field = p.field
        val rays = p.rays
        val spread = if (ranged) 0.1 + 0.15 * diopters else 0.25 + 0.25 * diopters
        val toUv = p.rays.inverse()
        private val fine = p.heat.w / 160.0
        private val heat = edges(p.heat.celsius, p.heat.w, p.heat.h, fine, 0.08f)
        private val light = edges(p.luma, p.w, p.h, 1.5 * p.w / 320, 2f)
        private val scale = p.w / 320.0
        val levels = BLUR.map { b -> heat.blurred(b * fine) to light.blurred(b * 1.5 * scale) }
        /** How much there is to go by. */
        val detail = heat.c.indices.sumOf { hypot(heat.c[it], heat.s[it]).toDouble() } / heat.c.size
    }

    /** Edge agreement from -1 to 1 at one pose, with one distance for the whole view or one for each of [TILES]. */
    private fun agreement(v: View, level: Int, pose: ThermalPose, depths: DoubleArray, step: Int): Double {
        val sums = DoubleArray(5)
        for (tile in depths.indices) measure(v, level, pose, depths[tile], step, tile.takeIf { depths.size > 1 }, sums)
        return sums.score()
    }
    private fun agreement(v: View, level: Int, pose: ThermalPose, depth: Double, step: Int): Double =
        DoubleArray(5).also { measure(v, level, pose, depth, step, null, it) }.score()

    /** Of dot product, both strengths, pixels seen by both, and all pixels. */
    private fun DoubleArray.score() =
        if (this[3] < this[4] * 0.3 || this[1] <= 0 || this[2] <= 0) 0.0 else this[0] / sqrt(this[1] * this[2]) * sqrt(this[3] / this[4])

    private fun measure(v: View, level: Int, pose: ThermalPose, diopters: Double, coarse: Int, tile: Int?, sums: DoubleArray) {
        val (t, l) = v.levels[level]
        val step = (coarse * t.w / 160.0).roundToInt().coerceAtLeast(1)
        val m = (v.toUv * ThermalGeometry.rayToThermal(pose, diopters).inverse()).m
        val z = 2 * (pose.rz + pose.turn * PI / 2)
        val cz = cos(z).toFloat(); val sz = sin(z).toFloat()
        var dot = 0.0; var tt = 0.0; var ll = 0.0; var seen = 0; var all = 0
        val tw = t.w / ACROSS; val th = t.h / DOWN
        val x0 = if (tile == null) 0 else tile % ACROSS * tw; val x1 = if (tile == null) t.w else x0 + tw
        val y0 = if (tile == null) 0 else tile / ACROSS * th; val y1 = if (tile == null) t.h else y0 + th
        var y = y0 + step / 2
        while (y < y1) {
            var x = x0 + step / 2
            while (x < x1) {
                all++
                val px = x + 0.5; val py = y + 0.5
                val d = m[6] * px + m[7] * py + m[8]
                val fx = (m[0] * px + m[1] * py + m[2]) / d * l.w - 0.5
                val fy = (m[3] * px + m[4] * py + m[5]) / d * l.h - 0.5
                if (fx >= 1 && fy >= 1 && fx < l.w - 2 && fy < l.h - 2) {
                    seen++
                    val ix = fx.toInt(); val iy = fy.toInt()
                    val ax = (fx - ix).toFloat(); val ay = (fy - iy).toFloat()
                    val j = iy * l.w + ix
                    fun at(a: FloatArray) = (a[j] * (1 - ax) + a[j + 1] * ax) * (1 - ay) + (a[j + l.w] * (1 - ax) + a[j + l.w + 1] * ax) * ay
                    val c0 = at(l.c); val s0 = at(l.s)
                    val c = c0 * cz - s0 * sz; val s = c0 * sz + s0 * cz
                    val i = y * t.w + x
                    dot += t.c[i] * c + t.s[i] * s
                    tt += t.c[i] * t.c[i] + t.s[i] * t.s[i]
                    ll += c * c + s * s
                }
                x += step
            }
            y += step
        }
        sums[0] += dot; sums[1] += tt; sums[2] += ll; sums[3] += seen.toDouble(); sums[4] += all.toDouble()
    }

    /** The distance of each part of the view that fits its edges best, held weakly to the focus distance [near]. */
    private fun tileDepths(v: View, level: Int, pose: ThermalPose, step: Int): DoubleArray {
        val field = v.field ?: return tileDepths(v, level, pose, step, v.diopters)
        // The laser has a distance for each tile; what is left to find is how far it is off.
        val o = Overlay(ThermalGeometry.rayToThermal(pose, 0.0) * v.rays, ThermalGeometry.shift(pose), v.rays, field, 0.0)
        val near = DoubleArray(TILES) { k -> o.unmap((k % ACROSS + 0.5) * pose.sensor.width / ACROSS, (k / ACROSS + 0.5) * pose.sensor.height / DOWN)?.let { o.depth(it.first, it.second) } ?: v.diopters }
        val best = (-4..4).maxBy { i -> agreement(v, level, pose, DoubleArray(TILES) { (near[it] + i * 0.05).coerceAtLeast(0.0) }, step) - (i / 2.0) * (i / 2.0) * DEPTH_PRIOR }
        return DoubleArray(TILES) { (near[it] + best * 0.05).coerceAtLeast(0.0) }
    }
    private fun tileDepths(v: View, level: Int, pose: ThermalPose, step: Int, near: Double): DoubleArray {
        val sd = v.spread
        val tried = (-6..6).map { (near + it * sd / 3).coerceAtLeast(0.0) }.distinct()
        fun cost(d: Double) = ((d - near) / sd).let { it * it } * DEPTH_PRIOR
        val whole = tried.maxBy { agreement(v, level, pose, it, step) - cost(it) }
        if (level == 0) return DoubleArray(TILES) { whole }
        val sums = DoubleArray(5).also { measure(v, level, pose, whole, step, null, it) }
        val norm = sqrt(sums[1] * sums[2]).coerceAtLeast(1e-9)
        return DoubleArray(TILES) { k ->
            tried.maxBy { d -> DoubleArray(5).also { measure(v, level, pose, d, step, k, it) }[0] / norm - (cost(d) + ((d - whole) / sd).let { it * it } * DEPTH_PRIOR) / TILES }
        }
    }

    // Offsets from the guess: rx, ry, rz, ln(focal), cx, cy, each with the spread it may plausibly have.
    private val SPREAD = doubleArrayOf(0.12, 0.12, 0.05, 0.08, 0.015, 0.015)
    private fun shifted(g: ThermalPose, q: DoubleArray) =
        g.copy(rx = g.rx + q[0], ry = g.ry + q[1], rz = g.rz + q[2], focal = g.focal * exp(q[3]), cx = g.cx + q[4], cy = g.cy + q[5])
    private fun unlikely(q: DoubleArray) = PRIOR * q.indices.sumOf { (q[it] / SPREAD[it]) * (q[it] / SPREAD[it]) }

    private class Try(val q: DoubleArray, val score: Double)

    /** Every aim within reach, on blurred edges; returns the best few that are clearly apart. */
    private fun search(views: List<View>, guess: ThermalPose): List<DoubleArray> {
        val n = 13
        val found = ArrayList<Pair<DoubleArray, Double>>()
        for (f in doubleArrayOf(-0.08, 0.0, 0.08)) for (i in -n..n) for (j in -n..n) {
            val q = doubleArrayOf(i * REACH / n, j * REACH / n, 0.0, f, 0.0, 0.0)
            val p = shifted(guess, q)
            found += q to views.sumOf { agreement(it, 0, p, it.diopters, 5) } / views.size - unlikely(q)
        }
        val best = ArrayList<DoubleArray>()
        for ((q, _) in found.sortedByDescending { it.second }) {
            if (best.none { hypot(it[0] - q[0], it[1] - q[1]) < 0.05 }) best += q
            if (best.size == 5) break
        }
        return best
    }

    private fun refine(views: List<View>, guess: ThermalPose, start: DoubleArray, levels: IntRange): Try {
        val q = start.copyOf()
        var best = 0.0
        for (level in levels) {
            val step = if (level == BLUR.lastIndex) 2 else 3
            repeat(2) { round ->
                // Focus tells the distance only roughly, and of only one thing in view.
                val pose = shifted(guess, q)
                val depths = views.map { tileDepths(it, level, pose, step) }
                fun score(o: DoubleArray): Double { val p = shifted(guess, o); return views.indices.sumOf { agreement(views[it], level, p, depths[it], step) } / views.size - unlikely(o) }
                best = score(q)
                var size = (if (level == 0) 0.25 else if (level == 1) 0.12 else 0.06) / (round + 1)
                repeat(5) {
                    var moved = true; var turns = 0
                    while (moved && turns++ < 4) {
                        moved = false
                        for (k in q.indices) for (side in intArrayOf(-1, 1)) {
                            val o = q.copyOf(); o[k] += side * size * SPREAD[k]
                            val s = score(o)
                            if (s > best) { best = s; o.copyInto(q); moved = true }
                        }
                    }
                    size /= 2
                }
            }
        }
        return Try(q, best)
    }

    private fun best(views: List<View>, guess: ThermalPose): Try {
        val rough = search(views, guess).map { refine(views, guess, it, 0..1) }.sortedByDescending { it.score }.take(2)
        return rough.map { refine(views, guess, it.q, 2..BLUR.lastIndex) }.maxBy { it.score }
    }

    /**
     * Distance to the scene in 1/metres, from how far apart the two cameras see the same edges. Needs a good [pose].
     * Null when no distance stands out.
     */
    fun depth(v: View, pose: ThermalPose, hint: Double): Double? {
        val tried = (0..DEPTH_STEPS).map { it * NEAREST / DEPTH_STEPS }
        val fit = tried.map { d -> agreement(v, 1, pose, d, 3) * 0.5 + agreement(v, 2, pose, d, 2) * 0.5 }
        val total = tried.indices.map { fit[it] - 0.01 * ((tried[it] - hint) / (v.spread * 1.2)).let { x -> x * x } }
        val top = total.indices.maxBy { total[it] }
        // The runner-up has to be somewhere else, not the shoulder of the same peak.
        val rival = fit.indices.filter { abs(it - top) > 4 }.maxOf { fit[it] }
        if (fit[top] < 0.2 || fit[top] - rival < 0.05 || top == DEPTH_STEPS) return null
        if (top == 0) return 0.0
        val (l, m, r) = Triple(total[top - 1], total[top], total[top + 1])
        val bend = l - 2 * m + r
        return tried[top] + (if (bend < 0) 0.5 * (l - r) / bend else 0.0) * NEAREST / DEPTH_STEPS
    }

    /** Edge agreement with the laser's distances plus [offset]. Goes over the camera's pixels, as each has its own distance. */
    private fun agreement(v: View, level: Int, pose: ThermalPose, field: ZoneField, offset: Double, step: Int): Double {
        val (t, l) = v.levels[level]
        val o = Overlay(ThermalGeometry.rayToThermal(pose, 0.0) * v.rays, ThermalGeometry.shift(pose), v.rays, field, offset)
        val z = 2 * (pose.rz + pose.turn * PI / 2)
        val cz = cos(z).toFloat(); val sz = sin(z).toFloat()
        var dot = 0.0; var tt = 0.0; var ll = 0.0; var seen = 0
        for (y in step / 2 until l.h step step) for (x in step / 2 until l.w step step) {
            val (px, py) = o.map((x + 0.5) / l.w, (y + 0.5) / l.h) ?: continue
            val fx = px - 0.5; val fy = py - 0.5
            if (fx < 0 || fy < 0 || fx >= t.w - 1 || fy >= t.h - 1) continue
            seen++
            val ix = fx.toInt(); val iy = fy.toInt(); val ax = (fx - ix).toFloat(); val ay = (fy - iy).toFloat(); val j = iy * t.w + ix
            fun at(a: FloatArray) = (a[j] * (1 - ax) + a[j + 1] * ax) * (1 - ay) + (a[j + t.w] * (1 - ax) + a[j + t.w + 1] * ax) * ay
            val tc = at(t.c); val ts = at(t.s); val i = y * l.w + x
            val c = l.c[i] * cz - l.s[i] * sz; val s = l.c[i] * sz + l.s[i] * cz
            dot += tc * c + ts * s; tt += tc * tc + ts * ts; ll += c * c + s * s
        }
        val whole = t.w * t.h / (pose.focal * pose.focal) * v.toUv.m[0] * l.w * v.toUv.m[4] * l.h / (step * step)
        val part = (seen / whole).coerceAtMost(1.0)
        return if (part < 0.3 || tt <= 0 || ll <= 0) 0.0 else dot / sqrt(tt * ll) * sqrt(part)
    }

    /** What to add to the laser's distances to make edges meet, in 1/metres; null when no answer stands out. */
    fun offset(v: View, pose: ThermalPose): Double? {
        val field = v.field ?: return null
        val tried = (-16..16).map { it * 0.05 }
        val fit = tried.map { agreement(v, 1, pose, field, it, 3) * 0.5 + agreement(v, 2, pose, field, it, 2) * 0.5 }
        val top = tried.indices.maxBy { fit[it] - 0.01 * (tried[it] / 0.3) * (tried[it] / 0.3) }
        val rival = fit.indices.filter { abs(it - top) > 5 }.maxOf { fit[it] }
        return tried[top].takeIf { fit[top] >= 0.2 && fit[top] - rival >= 0.05 && top != 0 && top != tried.lastIndex }
    }

    /** How far apart two poses put things, in thermal pixels: the worst of the middle and corners at a usual distance. */
    fun gap(a: ThermalPose, b: ThermalPose, diopters: Double = 0.5, other: Double = diopters): Double {
        val back = ThermalGeometry.rayToThermal(a, diopters).inverse(); val to = ThermalGeometry.rayToThermal(b, other)
        return listOf(80.0 to 60.0, 30.0 to 20.0, 130.0 to 20.0, 30.0 to 100.0, 130.0 to 100.0).map { (x, y) -> x * a.sensor.width / 160 to y * a.sensor.height / 120 }.maxOf { (x, y) ->
            back.map(x, y)?.let { to.map(it.first, it.second) }?.let { hypot(it.first - x, it.second - y) } ?: 1e3
        }
    }

    fun solve(views: List<View>, guess: ThermalPose): Result {
        // Two halves that never saw each other's views can only agree if the scene really decided the answer.
        val (all, odd, even) = listOf(views, views.filterIndexed { i, _ -> i % 2 == 0 }, views.filterIndexed { i, _ -> i % 2 == 1 })
            .parallelStream().map { best(it, guess) }.toList()
        val halves = listOf(odd, even).map { shifted(guess, it.q) }
        // A slight tilt and a slightly different distance look the same, and depth() makes up for it while filming.
        val apart = (-10..10).minOf { gap(halves[0], halves[1], 0.5, 0.5 + it * 0.05) }
        return Result(shifted(guess, all.q).copy(points = 0, errorPx = apart, byHand = false, auto = true, ranged = views.count { it.ranged } * 2 > views.size), all.score, apart)
    }

    /** Separable Gaussian; pixels past the edge repeat the last one. */
    fun blur(a: FloatArray, w: Int, h: Int, sigma: Double): FloatArray {
        if (sigma < 0.3) return a
        val r = (sigma * 2.5).toInt().coerceAtLeast(1)
        val k = FloatArray(2 * r + 1) { exp(-(it - r) * (it - r) / (2 * sigma * sigma)).toFloat() }
        val sum = k.sum(); for (i in k.indices) k[i] /= sum
        val t = FloatArray(a.size); val out = FloatArray(a.size)
        for (y in 0 until h) for (x in 0 until w) {
            var v = 0f
            for (d in -r..r) v += k[d + r] * a[y * w + (x + d).coerceIn(0, w - 1)]
            t[y * w + x] = v
        }
        for (y in 0 until h) for (x in 0 until w) {
            var v = 0f
            for (d in -r..r) v += k[d + r] * t[(y + d).coerceIn(0, h - 1) * w + x]
            out[y * w + x] = v
        }
        return out
    }

    /** Blur of the edge maps in pixels of a 160 pixel wide sensor, from finding the rough place to settling the exact one. */
    private val BLUR = listOf(4.0, 2.0, 1.0)
    private const val REACH = 0.26
    private const val ACROSS = 4
    private const val DOWN = 3
    private const val TILES = ACROSS * DOWN
    private const val NEAREST = 4.0
    private const val DEPTH_STEPS = 60
    private const val PRIOR = 0.002
    private const val DEPTH_PRIOR = 0.01
}
