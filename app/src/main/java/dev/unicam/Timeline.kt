package dev.unicam

/** Maps capture clock times to positions in the clip, cutting out pauses. Thread-safe. */
class Timeline(startNs: Long) {
    private class Segment(val start: Long, val outStart: Long, var end: Long = Long.MAX_VALUE)
    data class Position(val outNs: Long, val segment: Int)

    private val segments = mutableListOf(Segment(startNs, 0))
    var stopNs: Long? = null
        @Synchronized get
        private set

    val paused: Boolean @Synchronized get() = segments.last().end != Long.MAX_VALUE

    @Synchronized fun pause(ns: Long) { if (!paused) segments.last().end = maxOf(ns, segments.last().start) }

    @Synchronized fun resume(ns: Long) {
        if (!paused || stopNs != null) return
        val s = segments.last()
        segments += Segment(maxOf(ns, s.end), s.outStart + s.end - s.start)
    }

    @Synchronized fun stop(ns: Long) {
        if (stopNs != null) return
        pause(ns)
        stopNs = segments.last().end
    }

    @Synchronized fun map(ns: Long): Position? {
        for (i in segments.indices.reversed()) {
            val s = segments[i]
            if (ns >= s.start) return if (ns < s.end) Position(s.outStart + ns - s.start, i) else null
        }
        return null
    }

    @Synchronized fun elapsed(nowNs: Long): Long =
        segments.last().let { it.outStart + (minOf(nowNs, it.end) - it.start).coerceAtLeast(0) }
}

/**
 * Keeps an audio track continuous. Capture timestamps jitter and mics can drop out or be swapped mid-clip, so small
 * errors are eased away while real gaps are filled with silence and real overlaps are dropped.
 */
class AudioAligner(private val chunkNs: Long) {
    data class Step(val silentChunks: Int, val ptsNs: Long, val drop: Boolean)

    var nextNs = 0L
        private set

    /** Call for each chunk. Emit [Step.silentChunks] first (starting at [Step.ptsNs]), then the chunk unless dropped. */
    fun accept(outNs: Long): Step {
        val diff = outNs - nextNs
        val from: Long
        return when {
            diff > TOLERANCE_NS -> {
                val n = (diff / chunkNs).toInt()
                from = nextNs
                nextNs += (n + 1) * chunkNs
                Step(n, from, false)
            }
            diff < -TOLERANCE_NS -> Step(0, nextNs, true)
            else -> {
                nextNs += diff / 64
                from = nextNs
                nextNs += chunkNs
                Step(0, from, false)
            }
        }
    }

    private companion object { const val TOLERANCE_NS = 80_000_000L }
}
