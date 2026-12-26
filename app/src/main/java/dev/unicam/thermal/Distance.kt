package dev.unicam.thermal

import kotlin.math.abs

/** How far away the scene is, from the laser rangefinder, the lens position and the shift between the two pictures. In 1/metres. */
class Distance {
    /** From the laser if it has one, else the lens position. */
    @Volatile var measured = 0f
        private set
    /** The laser's readings in millimetres, when [measured] came from them. */
    @Volatile var zones: FloatArray? = null
        private set
    /** Distance over the picture, smoothed; null while the laser sees too little. */
    @Volatile var field: ZoneField? = null
        private set
    /** Added to all of [field]: makes up for small errors in the alignment and the laser. */
    @Volatile var offset = 0f
        private set
    /** One distance for the whole picture. */
    @Volatile var single = 0f
        private set
    /** Where the distance comes from, in words. */
    @Volatile var source = ""
        private set

    @Volatile private var wantedOffset = 0f
    private class Match(val diopters: Float, val measured: Float, val at: Long)
    @Volatile private var match: Match? = null

    /** Called for every camera frame, so the overlay glides rather than jumps to a new distance. */
    fun onFrame(lens: Float, laser: FloatArray?) {
        val ranged = laser?.let(ZoneField::middle)
        zones = laser?.takeIf { ranged != null }
        val diopters = ranged?.let { 1000 / it } ?: lens
        measured = diopters
        val seen = laser?.let(ZoneField::of)
        field = seen?.let { field?.towards(it) ?: it }
        offset += (wantedOffset - offset) * 0.1f
        // A distance measured from the pictures beats the lens position, until the camera refocuses or it gets old.
        val m = match?.takeIf { System.nanoTime() - it.at < 3_000_000_000 && abs(it.measured - diopters) < 0.15f + 0.2f * diopters }
        single += ((m?.diopters ?: diopters) - single) * 0.2f
        source = when {
            seen != null -> "measured by the laser, separately for each part of the picture"
            m != null -> "measured from the two pictures"
            ranged != null -> "measured by the laser"
            else -> "from the camera's focus"
        }
    }

    /** One distance found by comparing the pictures. */
    fun onMatch(diopters: Double?) { if (diopters != null) match = Match(diopters.toFloat(), measured, System.nanoTime()) }
    /** What comparing the pictures says [field] is off by. */
    fun onOffset(found: Double?) { if (found != null) wantedOffset += (found.toFloat() - wantedOffset) * 0.5f }
    fun forgetMatch() { match = null; wantedOffset = 0f }
}
