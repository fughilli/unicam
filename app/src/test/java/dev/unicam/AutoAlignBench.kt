package dev.unicam

import dev.unicam.thermal.*
import dev.unicam.usb.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import kotlin.math.exp
import kotlin.random.Random

/** Accuracy on real visible/infrared photo pairs. Runs only when UNICAM_PAIRS names a file of 320×180 byte pictures, visible then infrared. */
class AutoAlignBench {
    @Test fun recoversKnownPoses() {
        val path = System.getenv("UNICAM_PAIRS"); assumeTrue(path != null)
        val bytes = File(path!!).readBytes(); val size = 320 * 180
        fun pic(i: Int) = FloatArray(size) { (bytes[i * size + it].toInt() and 255).toFloat() }
        val count = bytes.size / size / 2
        val rays = Mat3.of(0.55, 0.0, 0.5, 0.0, 0.55 * 16 / 9, 0.5, 0.0, 0.0, 1.0).inverse()
        val out = StringBuilder()
        for (sensor in listOf(Ix1Driver.SENSOR, ThermalSensor(256, 192, 340.0))) for ((n, match) in listOf(8 to true, 8 to false, 14 to true, 14 to false)) {
            val lines = (0 until 12).toList().parallelStream().map { trial ->
                val r = Random(trial * 100 + n + 7)
                fun u(s: Double) = (r.nextDouble() * 2 - 1) * s
                val guess = ThermalGeometry.guess(90, 0, sensor)
                val truth = guess.copy(rx = u(0.1), ry = u(0.1), rz = u(0.04), focal = guess.focal * exp(u(0.05)), cx = guess.cx + u(0.01), cy = guess.cy + u(0.01))
                val views = List(n) {
                    val i = r.nextInt(count); val ir = pic(2 * i + 1)
                    val d = 0.2 + r.nextDouble() * 0.8
                    val m = rays.inverse() * ThermalGeometry.rayToThermal(truth, d).inverse()
                    val heat = FloatArray(sensor.pixels) { k ->
                        val (a, b) = m.map(k % sensor.width + 0.5, k / sensor.width + 0.5)!!
                        val x = (a * 320 - 0.5).coerceIn(0.0, 318.99); val y = (b * 180 - 0.5).coerceIn(0.0, 178.99)
                        val j = y.toInt() * 320 + x.toInt(); val fx = (x % 1).toFloat(); val fy = (y % 1).toFloat()
                        20 + 0.06f * ((ir[j] * (1 - fx) + ir[j + 1] * fx) * (1 - fy) + (ir[j + 320] * (1 - fx) + ir[j + 321] * fx) * fy) + r.nextFloat() * 0.15f
                    }
                    AutoAlign.View(ViewPair(pic(2 * (if (match) i else (i + 1 + r.nextInt(count - 1)) % count)), 320, 180, ThermalImage(heat, sensor.width, sensor.height), d * exp(u(0.25)), rays))
                }
                val t = System.nanoTime()
                val got = AutoAlign.solve(views, guess)
                "${sensor.width} net=%.1f match=${match} sure=${got.sure} detail=%.3f n=%d err=%.1f before=%.1f halves=%.1f score=%.3f ms=%d".format((-10..10).minOf { AutoAlign.gap(truth, got.pose, 0.5, 0.5 + it * 0.05) }, views.minOf { it.detail }, n, AutoAlign.gap(truth, got.pose), AutoAlign.gap(truth, guess), got.disagreement, got.score, (System.nanoTime() - t) / 1000000)
            }.toList()
            lines.forEach { out.append(it).append('\n') }
        }
        File("$path.txt").writeText(out.toString())
    }

    @Test fun measuresDistance() {
        val path = System.getenv("UNICAM_PAIRS"); assumeTrue(path != null)
        val bytes = File(path!!).readBytes(); val size = 320 * 180
        fun pic(i: Int) = FloatArray(size) { (bytes[i * size + it].toInt() and 255).toFloat() }
        val count = bytes.size / size / 2
        val rays = Mat3.of(0.55, 0.0, 0.5, 0.0, 0.55 * 16 / 9, 0.5, 0.0, 0.0, 1.0).inverse()
        val lines = (0 until 600).toList().parallelStream().map { trial ->
            val r = Random(trial); fun u(s: Double) = (r.nextDouble() * 2 - 1) * s
            val truth = ThermalGeometry.guess(90, 0, Ix1Driver.SENSOR)
            // Off by about what alignment leaves behind.
            val pose = truth.copy(rx = u(0.008), ry = u(0.008))
            val i = r.nextInt(count); val ir = pic(2 * i + 1); val match = trial % 3 != 0
            val d = r.nextDouble() * 1.0
            val m = rays.inverse() * ThermalGeometry.rayToThermal(truth, d).inverse()
            val heat = FloatArray(160 * 120) { k ->
                val (a, b) = m.map(k % 160 + 0.5, k / 160 + 0.5)!!
                val x = (a * 320).toInt().coerceIn(0, 319); val y = (b * 180).toInt().coerceIn(0, 179)
                20 + 0.06f * ir[y * 320 + x] + r.nextFloat() * 0.15f
            }
            val hint = d * exp(u(0.5))
            val v = AutoAlign.View(ViewPair(pic(2 * if (match) i else (i + 1 + r.nextInt(count - 1)) % count), 320, 180, ThermalImage(heat, 160, 120), hint, rays))
            val got = AutoAlign.depth(v, pose, hint)
            "match=$match got=${got != null} err=%.3f hint=%.3f".format(if (got == null) 0.0 else kotlin.math.abs(got - d), kotlin.math.abs(hint - d))
        }.toList()
        File("$path.depth.txt").writeText(lines.joinToString("\n"))
    }
}
