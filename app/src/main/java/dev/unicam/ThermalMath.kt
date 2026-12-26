package dev.unicam

import kotlinx.serialization.Serializable
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tan

/** Row-major 3×3 matrix acting on image points (x, y, 1). */
class Mat3(val m: DoubleArray) {
    operator fun times(o: Mat3) = Mat3(DoubleArray(9) { i -> (0..2).sumOf { m[i / 3 * 3 + it] * o.m[it * 3 + i % 3] } })

    /** Null when the point is behind the camera. */
    fun map(x: Double, y: Double): Pair<Double, Double>? {
        val w = m[6] * x + m[7] * y + m[8]
        if (w <= 1e-9) return null
        return (m[0] * x + m[1] * y + m[2]) / w to (m[3] * x + m[4] * y + m[5]) / w
    }

    fun inverse(): Mat3 {
        val (a, b, c) = m; val d = m[3]; val e = m[4]; val f = m[5]; val g = m[6]; val h = m[7]; val i = m[8]
        val det = a * (e * i - f * h) - b * (d * i - f * g) + c * (d * h - e * g)
        return Mat3(doubleArrayOf(e * i - f * h, c * h - b * i, b * f - c * e, f * g - d * i, a * i - c * g, c * d - a * f,
            d * h - e * g, b * g - a * h, a * e - b * d).also { for (k in it.indices) it[k] /= det })
    }

    /** Column-major, as OpenGL wants it. */
    fun gl() = FloatArray(9) { m[it % 3 * 3 + it / 3].toFloat() }

    companion object {
        fun of(vararg v: Double) = Mat3(v)
        /** The affine map taking (0,0), (1,0), (0,1) to these three points. */
        fun affine(o: Pair<Double, Double>, x: Pair<Double, Double>, y: Pair<Double, Double>) =
            of(x.first - o.first, y.first - o.first, o.first, x.second - o.second, y.second - o.second, o.second, 0.0, 0.0, 1.0)
    }
}

/**
 * Where the thermal module sits and points, seen from the phone camera. Axes follow the camera's sensor image: x right,
 * y down, z out of the lens. [turn] counts quarter turns between the two pictures; the small angles come on top.
 */
@Serializable
data class ThermalPose(
    val turn: Int = 0,
    val rx: Double = 0.0, val ry: Double = 0.0, val rz: Double = 0.0, // radians
    val cx: Double = 0.0, val cy: Double = 0.0, val cz: Double = 0.0, // metres
    /** Thermal focal length in thermal pixels. */
    val focal: Double = ThermalGeometry.FOCAL,
    /** How many tapped points this was solved from; 0 is only a guess from the phone's shape. */
    val points: Int = 0,
    val errorPx: Double = 0.0,
    val byHand: Boolean = false,
    val auto: Boolean = false,
    /** Solved with laser distances. Poses solved with focus distances carry their error as a tilt. */
    val ranged: Boolean = false,
)

/** One object seen by both cameras: [rayX], [rayY] is the phone camera's view direction at unit depth. */
data class AlignPoint(val rayX: Double, val rayY: Double, val thermalX: Double, val thermalY: Double, val diopters: Double)

object ThermalGeometry {
    const val W = 160
    const val H = 120
    /**
     * Measured by lining up real scenes: about 41°×32°, clearly narrower than the published 56°×42°.
     */
    const val FOCAL = 212.0
    /** USB port to rear camera on a Pixel 10 Pro Fold, roughly. */
    private const val PORT_DISTANCE = 0.13

    /** The module hangs below the camera, and "below" on the phone is a direction in the sensor image. */
    fun guess(sensorOrientation: Int, turn: Int): ThermalPose {
        val a = sensorOrientation * PI / 180
        return ThermalPose(turn = turn, cx = PORT_DISTANCE * sin(a), cy = PORT_DISTANCE * cos(a))
    }

    private fun rotation(p: ThermalPose): Mat3 {
        val (cx, sx) = cos(p.rx) to sin(p.rx); val (cy, sy) = cos(p.ry) to sin(p.ry)
        val z = p.rz + p.turn * PI / 2; val (cz, sz) = cos(z) to sin(z)
        return Mat3.of(1.0, 0.0, 0.0, 0.0, cx, -sx, 0.0, sx, cx) * Mat3.of(cy, 0.0, sy, 0.0, 1.0, 0.0, -sy, 0.0, cy) *
            Mat3.of(cz, -sz, 0.0, sz, cz, 0.0, 0.0, 0.0, 1.0)
    }

    /**
     * Phone camera direction to thermal pixel, for things [diopters] (1/metres) away. The two lenses are far apart, so
     * the match depends on distance: only one depth lines up exactly at a time.
     */
    fun rayToThermal(p: ThermalPose, diopters: Double): Mat3 =
        Mat3.of(p.focal, 0.0, W / 2.0, 0.0, p.focal, H / 2.0, 0.0, 0.0, 1.0) * rotation(p) *
            Mat3.of(1.0, 0.0, -p.cx * diopters, 0.0, 1.0, -p.cy * diopters, 0.0, 0.0, 1.0 - p.cz * diopters)

    /**
     * Moves the overlay by hand: what lay at view direction [from] ends up at [to], enlarged by [scale] and turned
     * clockwise by [twist] radians around it. Far away only the aim matters, so a move there sets the angles. Close up it
     * sets the lens spacing instead, which leaves the match for far things alone.
     */
    fun nudge(p: ThermalPose, diopters: Double, from: Pair<Double, Double>, to: Pair<Double, Double>, scale: Double, twist: Double): ThermalPose {
        val goal = rayToThermal(p, diopters).map(from.first, from.second) ?: return p
        val near = diopters > NEAR
        fun moved(q: ThermalPose, a: Double, b: Double) =
            if (near) q.copy(cx = q.cx + a, cy = q.cy + b) else q.copy(rx = q.rx + a, ry = q.ry + b)
        fun miss(q: ThermalPose) = rayToThermal(q, diopters).map(to.first, to.second)?.let { it.first - goal.first to it.second - goal.second }
        var q = p.copy(focal = (p.focal / scale).coerceIn(FOCAL / 2, FOCAL * 2), rz = p.rz - twist, points = 0, errorPx = 0.0, byHand = true, auto = false)
        repeat(6) {
            val step = 1e-5
            val m = miss(q) ?: return p
            val a = miss(moved(q, step, 0.0)) ?: return p
            val b = miss(moved(q, 0.0, step)) ?: return p
            val (ax, ay) = (a.first - m.first) / step to (a.second - m.second) / step
            val (bx, by) = (b.first - m.first) / step to (b.second - m.second) / step
            val det = ax * by - bx * ay
            if (abs(det) < 1e-9) return p
            q = moved(q, (-m.first * by + bx * m.second) / det, (-ax * m.second + ay * m.first) / det)
        }
        return q
    }

    /** Typical distance in the middle of the laser's square grid of [zones], in the same unit; null if too few saw anything. */
    fun middleDistance(zones: FloatArray): Float? {
        val n = sqrt(zones.size.toDouble()).toInt()
        if (n < 4 || n * n != zones.size) return null
        val mid = n / 4 until n - n / 4
        val good = mid.flatMap { y -> mid.map { zones[y * n + it] } }.filter { it in 50f..8000f }.sorted()
        return if (good.size * 2 > mid.count() * mid.count()) good[good.size / 2] else null
    }

    /** Closer than 1/NEAR metres, a move by hand sets the lens spacing. */
    const val NEAR = 1.0

    /** [rayToThermal] split into its part for far things and the shift per 1/metre. */
    fun shift(p: ThermalPose): DoubleArray {
        val m = (Mat3.of(p.focal, 0.0, W / 2.0, 0.0, p.focal, H / 2.0, 0.0, 0.0, 1.0) * rotation(p)).m
        return DoubleArray(3) { m[it * 3] * p.cx + m[it * 3 + 1] * p.cy + m[it * 3 + 2] * p.cz }
    }

    /** Fills the frame with the thermal picture alone. [aspect] is the frame's width / height in sensor orientation. */
    fun fit(aspect: Double, turn: Int, zoom: Double): Mat3 {
        val odd = turn % 2 != 0
        val s = maxOf((if (odd) H else W) / aspect, (if (odd) W else H).toDouble()) / zoom.coerceAtLeast(1.0)
        val frame = Mat3.of(aspect * s, 0.0, -aspect * s / 2, 0.0, s, -s / 2, 0.0, 0.0, 1.0)
        val a = (turn % 4) * 90
        val c = when (a) { 0 -> 1.0; 180 -> -1.0; else -> 0.0 }
        val n = when (a) { 90 -> 1.0; 270 -> -1.0; else -> 0.0 }
        return Mat3.of(c, -n, W / 2.0, n, c, H / 2.0, 0.0, 0.0, 1.0) * frame
    }

    /**
     * Least-squares pose from tapped points, starting from and weakly held to [guess]. Because of that hold, even one
     * point fixes the aim, and later ones at other distances sharpen position and focal length.
     */
    fun solve(points: List<AlignPoint>, guess: ThermalPose): ThermalPose {
        // rx, ry, rz, cx, cy, cz, ln(focal) as offsets from the guess, each with the spread it may plausibly have.
        val spread = doubleArrayOf(0.35, 0.35, 0.17, 0.04, 0.04, 0.02, 0.08)
        fun pose(q: DoubleArray) = guess.copy(rx = guess.rx + q[0], ry = guess.ry + q[1], rz = guess.rz + q[2],
            cx = guess.cx + q[3], cy = guess.cy + q[4], cz = guess.cz + q[5], focal = guess.focal * exp(q[6]))
        fun misses(p: ThermalPose) = points.flatMap { a ->
            val at = rayToThermal(p, a.diopters).map(a.rayX, a.rayY) ?: (1e3 to 1e3)
            listOf(at.first - a.thermalX, at.second - a.thermalY)
        }
        fun residuals(q: DoubleArray) = (misses(pose(q)).map { it / TAP_PX } + q.indices.map { q[it] / spread[it] }).toDoubleArray()

        var q = DoubleArray(7)
        var r = residuals(q)
        var damping = 1e-3
        repeat(60) {
            val jac = Array(7) { k ->
                val step = spread[k] * 1e-4
                val moved = residuals(q.copyOf().also { it[k] += step })
                DoubleArray(r.size) { (moved[it] - r[it]) / step }
            }
            val a = Array(7) { i -> DoubleArray(8) { j -> if (j < 7) r.indices.sumOf { jac[i][it] * jac[j][it] } else -r.indices.sumOf { jac[i][it] * r[it] } } }
            for (i in 0..6) a[i][i] *= 1 + damping
            val d = solveLinear(a)
            val next = DoubleArray(7) { q[it] + d[it] }
            val nr = residuals(next)
            if (nr.sumOf { it * it } < r.sumOf { it * it }) { q = next; r = nr; damping = maxOf(damping / 5, 1e-9) } else damping *= 5
        }
        val p = pose(q)
        val error = if (points.isEmpty()) 0.0 else sqrt(misses(p).sumOf { it * it } / points.size)
        return p.copy(points = points.size, errorPx = error)
    }

    private fun solveLinear(a: Array<DoubleArray>): DoubleArray {
        val n = a.size
        for (c in 0 until n) {
            val p = (c until n).maxBy { abs(a[it][c]) }
            val t = a[c]; a[c] = a[p]; a[p] = t
            for (r in 0 until n) if (r != c) {
                val f = a[r][c] / a[c][c]
                for (k in c..n) a[r][k] -= f * a[c][k]
            }
        }
        return DoubleArray(n) { a[it][n] / a[it][it] }
    }

    /** Expected error of a tap plus the thermal blob's centre, in thermal pixels. */
    private const val TAP_PX = 1.5
}

/** One thermal picture as degrees Celsius. */
class ThermalImage(val celsius: FloatArray, val w: Int, val h: Int) {
    var hot = 0; private set
    var cold = 0; private set
    init {
        for (i in celsius.indices) { if (celsius[i] > celsius[hot]) hot = i; if (celsius[i] < celsius[cold]) cold = i }
    }

    /** Mean of the 3×3 pixels around a point, or null outside the picture. */
    fun at(x: Double, y: Double): Float? {
        val px = kotlin.math.floor(x).toInt(); val py = kotlin.math.floor(y).toInt()
        if (px !in 0 until w || py !in 0 until h) return null
        var sum = 0f; var n = 0
        for (yy in maxOf(py - 1, 0)..minOf(py + 1, h - 1)) for (xx in maxOf(px - 1, 0)..minOf(px + 1, w - 1)) { sum += celsius[yy * w + xx]; n++ }
        return sum / n
    }

    /** Low and high ends of the picture, ignoring the few most extreme pixels. */
    fun range(): Pair<Float, Float> {
        val s = celsius.sortedArray()
        return s[s.size / 200] to s[s.size - 1 - s.size / 200]
    }

    sealed interface Blob {
        data class Found(val x: Double, val y: Double) : Blob
        data class Problem(val why: String) : Blob
    }

    /** Centre of the one small thing that is clearly hotter than its surroundings. */
    fun hotBlob(): Blob {
        val median = celsius.sortedArray()[celsius.size / 2]
        val peak = celsius[hot]
        if (peak - median < 3f) return Blob.Problem("Nothing hot stands out. Use a mug, a light bulb or a fingertip against a cool background.")
        val level = (peak + median) / 2
        val seen = BooleanArray(celsius.size)
        val queue = ArrayDeque(listOf(hot)); seen[hot] = true
        var sx = 0.0; var sy = 0.0; var sum = 0.0; var count = 0; var edge = false
        while (queue.isNotEmpty()) {
            val i = queue.removeFirst()
            val x = i % w; val y = i / w
            val weight = (celsius[i] - level).toDouble()
            sx += weight * (x + 0.5); sy += weight * (y + 0.5); sum += weight; count++
            if (x == 0 || y == 0 || x == w - 1 || y == h - 1) { edge = true; continue }
            for (j in intArrayOf(i - 1, i + 1, i - w, i + w)) if (!seen[j] && celsius[j] > level) { seen[j] = true; queue += j }
        }
        return when {
            edge -> Blob.Problem("The hot object is cut off in the thermal picture. Move it nearer the middle.")
            count > w * h / 25 -> Blob.Problem("The hot area is too big to pin down. Move back or use something smaller.")
            else -> Blob.Found(sx / sum, sy / sum)
        }
    }
}

object Heat {
    private const val ZERO = 273.15

    /**
     * True surface temperature from what the camera reads, which includes heat reflected by surfaces that are not
     * perfect emitters. NaN if the settings cannot explain the reading.
     */
    fun correct(celsius: Double, emissivity: Double, reflected: Double): Double {
        if (emissivity >= 0.999) return celsius
        val x = ((celsius + ZERO).pow(4) - (1 - emissivity) * (reflected + ZERO).pow(4)) / emissivity
        return if (x > 0) x.pow(0.25) - ZERO else Double.NaN
    }

    fun celsius(raw: Int) = raw / 64.0 - ZERO

    /** Corrected temperature for every value the camera can send. */
    fun table(emissivity: Float, reflected: Float) = FloatArray(65536) {
        correct(celsius(it), emissivity.toDouble(), reflected.toDouble()).let { t -> if (t.isNaN()) -ZERO.toFloat() else t.toFloat() }
    }
}

enum class Palette(val label: String, private vararg val stops: Int) {
    IRON("Iron", 0x000014, 0x3B0A78, 0xA3158C, 0xE4512B, 0xFCA50A, 0xFFF6C8),
    INFERNO("Inferno", 0x000004, 0x420A68, 0x932667, 0xDD513A, 0xFCA50A, 0xFCFFA4),
    RAINBOW("Rainbow", 0x1A1A8C, 0x0070F0, 0x00C8C8, 0x30D030, 0xF0E020, 0xF07010, 0xD01010),
    WHITE_HOT("White hot", 0x000000, 0xFFFFFF),
    BLACK_HOT("Black hot", 0xFFFFFF, 0x000000);

    /** 256 opaque ARGB colours, cold to hot. */
    val colors: IntArray by lazy {
        IntArray(256) { i ->
            val p = i / 255f * (stops.size - 1)
            val k = p.toInt().coerceAtMost(stops.size - 2)
            fun ch(shift: Int): Int {
                val a = stops[k] shr shift and 255; val b = stops[k + 1] shr shift and 255
                return (a + (b - a) * (p - k)).toInt()
            }
            (255 shl 24) or (ch(16) shl 16) or (ch(8) shl 8) or ch(0)
        }
    }
}
