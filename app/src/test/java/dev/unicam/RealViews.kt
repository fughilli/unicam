package dev.unicam

import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.DataInputStream
import java.io.File

/** Runs alignment on views saved by the app. Runs only when UNICAM_REAL names their folder. */
class RealViews {
    private fun load(f: File) = DataInputStream(f.inputStream().buffered()).use { i ->
        val w = i.readInt(); val h = i.readInt(); val d = i.readDouble(); val rays = Mat3(DoubleArray(9) { i.readDouble() })
        val luma = FloatArray(w * h) { i.readUnsignedByte().toFloat() }
        val celsius = FloatArray(160 * 120) { i.readFloat() }
        val zones = if (i.available() >= 256) FloatArray(64) { i.readFloat() } else null
        ViewPair(luma, w, h, celsius, d, rays, zones, zones?.let(ZoneField::of))
    }

    @Test fun solve() {
        val dir = System.getenv("UNICAM_REAL"); assumeTrue(dir != null)
        val pairs = File(dir!!).listFiles()!!.filter { it.name.endsWith(".bin") }.sorted().map(::load)
        val views = pairs.map { AutoAlign.View(it) }
        val g = ThermalGeometry.guess(90, 0)
        val out = StringBuilder()
        fun List<Double>.show() = sorted().joinToString(" ") { "%.1f".format(it) }
        run {
            val t0 = System.nanoTime(); val full = AutoAlign.solve(views, g); val ms = (System.nanoTime() - t0) / 1000000
            fun off(p: ThermalPose) = (-10..10).minOf { AutoAlign.gap(p, full.pose, 0.5, 0.5 + it * 0.05) }
            out.append("full ${ms}ms: score %.3f halves %.1f sure ${full.sure} ${full.pose}\n".format(full.score, full.disagreement))
            for (mixed in listOf(false, true)) {
                val sets = (0 until 8).map { k ->
                    val r = kotlin.random.Random(k); val order = pairs.indices.shuffled(r).take(10)
                    AutoAlign.solve(if (!mixed) order.map { views[it] } else order.mapIndexed { n, i -> val o = pairs[order[(n + 1) % order.size]]
                        AutoAlign.View(ViewPair(pairs[i].luma, 320, 180, o.celsius, pairs[i].diopters, pairs[i].rays)) }, g)
                }
                out.append("   mixed=$mixed vs full ${sets.map { off(it.pose) }.show()} | halves ${sets.map { it.disagreement }.show()} | score ${sets.map { it.score * 100 }.show()} | sure=${sets.count { it.sure }}\n")
            }
            out.append("   depth: " + pairs.indices.joinToString(" ") { "%.2f>%s".format(pairs[it].diopters, AutoAlign.depth(views[it], full.pose, pairs[it].diopters)?.let { "%.2f".format(it) }) } + "\n")
        }
        File("$dir.txt").writeText(out.toString())
    }
}
