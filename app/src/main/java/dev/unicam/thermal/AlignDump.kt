package dev.unicam.thermal

import android.content.Context
import android.content.pm.ApplicationInfo
import java.io.DataOutputStream
import java.io.File

/** In debug builds, keeps the last run's views in the app's private storage so that a bad alignment can be looked into. */
class AlignDump(context: Context) {
    private val dir = File(context.filesDir, "align").takeIf { context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0 }
    private var n = 0
    init { dir?.run { deleteRecursively(); mkdirs() } }

    fun add(p: ViewPair) {
        val d = dir ?: return
        DataOutputStream(File(d, "%02d.bin".format(n++)).outputStream().buffered()).use { o ->
            o.writeInt(p.w); o.writeInt(p.h); o.writeInt(p.heat.w); o.writeInt(p.heat.h); o.writeDouble(p.diopters)
            p.rays.m.forEach(o::writeDouble)
            p.luma.forEach { o.writeByte(it.toInt()) }
            p.heat.celsius.forEach(o::writeFloat)
            p.zones?.forEach(o::writeFloat)
        }
    }
}
