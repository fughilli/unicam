package dev.miccam

import android.content.Context
import android.content.pm.ApplicationInfo
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import java.io.DataOutputStream
import java.io.File
import kotlin.math.sqrt

/** Tells when the phone is held still, and whether it has turned since the last view was kept. */
class Motion(context: Context) : SensorEventListener {
    private val sensors = context.getSystemService(SensorManager::class.java)
    private var last = 0L
    private var movedAt = 0L
    private val turned = FloatArray(3)
    private var first = true

    private val users = HashSet<Any>()

    fun start(user: Any) {
        if (!users.add(user) || users.size > 1) return
        last = 0; movedAt = System.nanoTime()
        sensors.getDefaultSensor(Sensor.TYPE_GYROSCOPE)?.let { sensors.registerListener(this, it, SensorManager.SENSOR_DELAY_GAME) }
    }
    fun stop(user: Any) { if (users.remove(user) && users.isEmpty()) sensors.unregisterListener(this) }
    /** The next still moment counts as a new view. */
    fun restart() { first = true; turned.fill(0f) }

    override fun onSensorChanged(e: SensorEvent) {
        val dt = if (last == 0L) 0f else (e.timestamp - last) / 1e9f
        last = e.timestamp
        for (i in 0..2) turned[i] += e.values[i] * dt
        if (size(e.values) > STILL) movedAt = System.nanoTime()
    }
    override fun onAccuracyChanged(s: Sensor?, accuracy: Int) = Unit

    /** Long enough for the slower thermal picture and the focus to have caught up. */
    fun still() = System.nanoTime() - movedAt > 350_000_000
    fun fresh() = still() && (first || size(turned) > NEW_VIEW)
    fun keep() { first = false; turned.fill(0f) }

    private fun size(v: FloatArray) = sqrt(v[0] * v[0] + v[1] * v[1] + v[2] * v[2])

    private companion object {
        const val STILL = 0.08f // rad/s
        const val NEW_VIEW = 0.15f // rad
    }
}

/** In debug builds, keeps the last run's views in the app's private storage so that a bad alignment can be looked into. */
class AlignDump(context: Context) {
    private val dir = File(context.filesDir, "align").takeIf { context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0 }
    private var n = 0
    init { dir?.run { deleteRecursively(); mkdirs() } }

    fun add(p: ViewPair) {
        val d = dir ?: return
        DataOutputStream(File(d, "%02d.bin".format(n++)).outputStream().buffered()).use { o ->
            o.writeInt(p.w); o.writeInt(p.h); o.writeDouble(p.diopters)
            p.rays.m.forEach(o::writeDouble)
            p.luma.forEach { o.writeByte(it.toInt()) }
            p.celsius.forEach(o::writeFloat)
            p.zones?.forEach(o::writeFloat)
        }
    }
}
